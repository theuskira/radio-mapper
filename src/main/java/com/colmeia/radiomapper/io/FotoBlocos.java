package com.colmeia.radiomapper.io;

import com.colmeia.radiomapper.util.Log;
import javafx.scene.image.Image;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.spi.IIORegistry;
import javax.imageio.stream.ImageInputStream;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A ortofoto servida em <b>blocos</b>, lidos do arquivo sob demanda — so' o
 * pedaco que esta' na tela, na resolucao que a tela esta' pedindo.
 *
 * <h3>Por que nao se le mais a foto inteira</h3>
 * Ate' aqui o programa decodificava a imagem toda, subamostrada, numa textura
 * so' ({@code ImageLoader.load}). Um ortomosaico de 13824x16896 virava 6 a 8
 * segundos de espera na abertura, varias centenas de MB de heap por voo — e,
 * pior, uma textura unica que o Prism tem de manter inteira na GPU, ainda que
 * so' um pedaco esteja visivel. Com dois ou tres voos sobrepostos a conta
 * estourava o pool de texturas e o mapa passava a reenviar tudo a cada quadro.
 *
 * <p>Em blocos, a abertura le' apenas os cabecalhos (milissegundos), e a
 * memoria passa a depender do <b>tamanho da janela</b>, nao do tamanho do
 * arquivo: um monitor Full HD mostra algumas dezenas de blocos de 512 px.
 *
 * <h3>E fica mais nitido, nao menos</h3>
 * A imagem unica tinha de caber num teto de memoria, entao era lida
 * subamostrada. O bloco e' lido na resolucao que o zoom pede: no zoom maximo
 * chegam os pixels plenos do arquivo, que antes nunca apareciam.
 *
 * <h3>De onde sai cada bloco</h3>
 * Ortomosaico de drone costuma trazer a propria piramide de reducoes — as
 * fotos deste projeto tem de 4 a 8 resolucoes internas, quase sempre em tiles
 * de 256x256. Cada nivel do desenho e' lido da resolucao interna mais
 * grosseira que ainda o serve, que e' o que faz a coisa andar: recortar 512 px
 * da resolucao plena obriga a decodificar faixas da largura inteira, enquanto
 * a mesma area vinda da reducao sai direto.
 *
 * <p>Arquivo sem piramide interna (PNG, JPG, TIFF de uma resolucao so') e'
 * lido uma vez, limitado pela qualidade escolhida em Configuracoes, e os
 * blocos saem dessa copia em memoria: a heap custa o mesmo de antes, mas a GPU
 * e o travamento no arrasto, nao.
 *
 * <h3>Threads</h3>
 * {@link Fonte#bloco} e' chamado da thread do JavaFX e <b>nunca bloqueia</b>:
 * devolve o que ja' esta' em memoria, ou {@code null} e um aviso para quando o
 * bloco chegar. Toda leitura acontece numa unica thread propria, que e' a unica
 * dona dos {@link ImageReader} — ImageIO nao e' thread-safe.
 */
public final class FotoBlocos {

    static {
        // Dentro do jar sombreado o ServicesResourceTransformer ja' junta os
        // META-INF/services, mas rodando a partir das classes soltas (NetBeans)
        // o leitor TIFF do TwelveMonkeys so' aparece com este registro.
        IIORegistry.getDefaultInstance().registerApplicationClasspathSpis();
    }

    /** Lado do bloco, em pixels do nivel. 512 px ARGB = 1 MB de textura. */
    public static final int BLOCO = 512;

    /**
     * Blocos mantidos em memoria (LRU), somando todas as camadas.
     *
     * Um monitor Full HD mostra ~24 blocos por nivel, e o desenho usa dois
     * niveis ao mesmo tempo (o grosseiro de base e o nitido por cima). Com
     * varios voos sobrepostos, 128 blocos — 128 MB — dao folga para nenhuma
     * camada expulsar os blocos da outra a cada arrasto. A foto inteira, antes,
     * custava sozinha mais do que isso.
     */
    private static final int MAX_BLOCOS = 128;

    /**
     * Pedidos represados. Quem chega entra na frente: durante um arrasto o que
     * importa e' o que esta' na tela agora, nao o que estava ha' meio segundo.
     * O excedente e' descartado pelo fim da fila.
     */
    private static final int MAX_FILA = 48;

    /**
     * Teto do lado da imagem montada para o terreno 3D.
     *
     * O 3D reamostra as ortofotos numa textura de no maximo 3072 px de lado
     * (ver {@code Terrain3DView.Qualidade}), entao passar disso seria carregar
     * pixel para jogar fora. Com este teto a leitura sai de uma reducao
     * interna e custa dezenas de MB, em vez das centenas que a foto inteira
     * custava — e so' quando a janela 3D abre.
     */
    public static final int TETO_TEXTURA_3D = 4096;

    private static final Map<String, Image> CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, Image>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Image> eldest) {
            return size() > MAX_BLOCOS;
        }
    });

    /**
     * Quem esta' esperando cada leitura em voo.
     *
     * Uma <b>lista</b> por chave, e nao so' a marca de "ja' pedi": o mapa e o
     * terreno 3D podem querer o mesmo bloco, e o segundo chega quando o
     * primeiro ja' pos o pedido na fila. Guardando so' o primeiro aviso, o
     * segundo esperaria para sempre. O teto por chave existe porque cada
     * redesenho repete o pedido enquanto o bloco nao chega; todos fazem a mesma
     * coisa (agendar um redesenho, que ja' e' coalescido), entao os primeiros
     * bastam.
     */
    private static final Map<String, List<Runnable>> AVISOS = new ConcurrentHashMap<>();
    private static final int MAX_AVISOS = 8;

    private static final AtomicInteger SERIAL = new AtomicInteger();

    private FotoBlocos() {}

    // ── Fila e thread de leitura ─────────────────────────────────────────────

    private static final class Pedido {
        final String chave;
        final Runnable tarefa;
        /** Blocos podem ser descartados quando a fila enche; o resto nao. */
        final boolean descartavel;

        Pedido(String chave, Runnable tarefa, boolean descartavel) {
            this.chave = chave;
            this.tarefa = tarefa;
            this.descartavel = descartavel;
        }
    }

    private static final LinkedBlockingDeque<Pedido> FILA = new LinkedBlockingDeque<>();
    private static Thread leitor;

    private static synchronized void garantirLeitor() {
        if (leitor != null) return;
        leitor = new Thread(() -> {
            while (true) {
                Pedido p;
                try {
                    p = FILA.takeFirst();
                } catch (InterruptedException ex) {
                    return;
                }
                try {
                    p.tarefa.run();
                } catch (Throwable ex) {
                    // Throwable: um OutOfMemoryError aqui mataria a thread e a
                    // foto pararia de carregar para sempre, em silencio.
                    Log.error("Foto em blocos: falha lendo %s: %s", p.chave, ex);
                } finally {
                    // Avisa sempre, inclusive na falha: quem espera precisa
                    // redesenhar de qualquer jeito para sair do borrado.
                    avisar(p.chave);
                }
            }
        }, "foto-blocos");
        leitor.setDaemon(true);
        leitor.start();
    }

    private static void submeter(Pedido p) {
        FILA.addFirst(p);
        aparar();
        garantirLeitor();
    }

    /** Descarta os pedidos de bloco mais velhos quando a fila passa do teto. */
    private static void aparar() {
        while (FILA.size() > MAX_FILA) {
            Pedido alvo = null;
            for (Iterator<Pedido> it = FILA.descendingIterator(); it.hasNext();) {
                Pedido p = it.next();
                if (p.descartavel) { alvo = p; break; }
            }
            if (alvo == null || !FILA.remove(alvo)) return;
            // Sem aviso: o pedido simplesmente nao aconteceu, e o proximo
            // desenho o refaz se o bloco ainda estiver na tela.
            AVISOS.remove(alvo.chave);
        }
    }

    /**
     * Registra interesse na chave. Devolve {@code true} para quem tem de
     * enfileirar a leitura — o primeiro; os demais so' entram na lista de
     * avisos da leitura que ja' esta' a caminho.
     */
    private static boolean pedir(String chave, Runnable aoChegar) {
        final boolean[] primeiro = { false };
        AVISOS.compute(chave, (k, lista) -> {
            if (lista == null) {
                primeiro[0] = true;
                lista = Collections.synchronizedList(new ArrayList<>(2));
            }
            if (aoChegar != null && lista.size() < MAX_AVISOS) lista.add(aoChegar);
            return lista;
        });
        return primeiro[0];
    }

    /** Chama na thread do JavaFX todos os avisos pendentes da chave. */
    private static void avisar(String chave) {
        List<Runnable> lista = AVISOS.remove(chave);
        if (lista == null || lista.isEmpty()) return;
        javafx.application.Platform.runLater(() -> {
            for (Runnable r : lista) {
                try {
                    r.run();
                } catch (Throwable ex) {
                    Log.error("Foto em blocos: aviso de %s falhou: %s", chave, ex);
                }
            }
        });
    }

    // ── Abertura ─────────────────────────────────────────────────────────────

    /**
     * Abre a foto e devolve a fonte de blocos.
     *
     * <p>Com piramide interna isto le' so' os cabecalhos e volta em
     * milissegundos. Sem piramide, faz a unica leitura completa (subamostrada
     * pela qualidade escolhida), que e' cara — por isso o metodo continua sendo
     * chamado de uma thread de fundo, nunca da do JavaFX.
     */
    public static Fonte abrir(File file) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException("Imagem nao encontrada: " + file);
        }
        List<String> candidatos = candidatos(file);
        if (candidatos.isEmpty()) {
            throw new IOException("Formato de imagem nao suportado: " + file.getName());
        }

        // Primeira escolha: um leitor que saiba recortar, servindo a foto em
        // blocos tirados direto do arquivo.
        for (String nome : candidatos) {
            ImageInputStream iis = null;
            ImageReader reader = null;
            try {
                iis = ImageIO.createImageInputStream(file);
                reader = iis == null ? null : leitorChamado(iis, nome);
                if (reader == null) { fecharQuieto(null, iis); continue; }
                if (!recorteConfiavel(reader, file)) {
                    fecharQuieto(reader, iis);
                    continue;
                }
                OrigemPiramide piramide = OrigemPiramide.tentar(reader, iis, file);
                if (piramide == null) { fecharQuieto(reader, iis); break; }
                Log.info("Foto %s: %dx%d, %d resolucoes no arquivo, lida em blocos de"
                        + " %d px por %s", file.getName(), piramide.largura(),
                        piramide.altura(), piramide.escalas.length, BLOCO,
                        curto(nome));
                return new Fonte(file, piramide);
            } catch (RuntimeException | IOException ex) {
                Log.info("Foto %s: %s nao serviu (%s)", file.getName(), curto(nome), ex);
                fecharQuieto(reader, iis);
            }
        }

        // Sem piramide utilizavel, ou sem leitor que recorte: uma leitura so',
        // com o mesmo teto de antes, e os blocos saem dela. A heap custa o
        // mesmo de sempre; a GPU e o engasgo no arrasto, nao.
        IOException ultimo = null;
        for (String nome : candidatos) {
            ImageInputStream iis = null;
            ImageReader reader = null;
            try {
                iis = ImageIO.createImageInputStream(file);
                reader = iis == null ? null : leitorChamado(iis, nome);
                if (reader == null) { fecharQuieto(null, iis); continue; }
                OrigemMemoria mem = OrigemMemoria.ler(reader, iis, file);
                Log.info("Foto %s: lida inteira em %dx%d por %s",
                        file.getName(), mem.largura(), mem.altura(), curto(nome));
                return new Fonte(file, mem);
            } catch (IOException ex) {
                ultimo = ex;
                fecharQuieto(reader, iis);
            } catch (RuntimeException ex) {
                ultimo = new IOException("Falha ao ler " + file.getName() + ": " + ex, ex);
                fecharQuieto(reader, iis);
            }
        }
        throw ultimo != null ? ultimo
                : new IOException("Nenhum leitor conseguiu abrir " + file.getName());
    }

    /** Os leitores que o ImageIO oferece para este arquivo, na ordem dele. */
    private static List<String> candidatos(File file) throws IOException {
        List<String> nomes = new ArrayList<>();
        try (ImageInputStream iis = ImageIO.createImageInputStream(file)) {
            if (iis == null) return nomes;
            for (Iterator<ImageReader> it = ImageIO.getImageReaders(iis); it.hasNext();) {
                ImageReader r = it.next();
                nomes.add(r.getClass().getName());
                r.dispose();
            }
        }
        return nomes;
    }

    private static ImageReader leitorChamado(ImageInputStream iis, String nome) {
        for (Iterator<ImageReader> it = ImageIO.getImageReaders(iis); it.hasNext();) {
            ImageReader r = it.next();
            if (r.getClass().getName().equals(nome)) {
                r.setInput(iis, false, true);
                return r;
            }
            r.dispose();
        }
        return null;
    }

    private static String curto(String nome) {
        int p = nome.lastIndexOf('.');
        String classe = p < 0 ? nome : nome.substring(p + 1);
        if (nome.startsWith("com.twelvemonkeys")) return "TwelveMonkeys";
        if (nome.startsWith("com.sun.imageio")) return "JDK";
        return classe;
    }

    /**
     * Este leitor recorta um pedaco do arquivo corretamente?
     *
     * <p>Nao e' pergunta retorica. Medido nas ortofotos deste projeto, o leitor
     * TIFF do TwelveMonkeys <b>erra o recorte horizontal</b> em arquivo LZW com
     * tiles — qualquer regiao mais estreita que a imagem morre em
     * {@code RasterFormatException: (x + width) is outside of Raster}, vinda do
     * {@code clipRowToRect} dele; so' a imagem inteira passa. Isso atinge 8 das
     * 11 ortofotos aqui. O leitor do proprio JDK devolve os mesmos pixels que a
     * leitura inteira em todas elas.
     *
     * <p>Por isso a escolha e' por <b>teste</b>, e nao por nome: um recorte
     * estreito de verdade, no nivel pleno, que e' onde o defeito aparece. Amarrar
     * a um leitor pelo nome quebraria no primeiro arquivo que so' o outro sabe
     * ler, e o TwelveMonkeys continua sendo o unico que le' varios TIFF antigos.
     *
     * <p>O teste custa a decodificacao de um tile (ou de uma faixa, em arquivo
     * guardado em faixas) — dezenas de milissegundos, uma vez por abertura.
     */
    private static boolean recorteConfiavel(ImageReader reader, File file) {
        try {
            int w = reader.getWidth(0);
            int h = reader.getHeight(0);
            int lado = 64;
            if (w <= lado * 2 || h <= lado * 2) return true;   // pequena demais para testar
            int x = Math.min(w - lado, Math.max(1, w / 3));
            int y = Math.min(h - lado, Math.max(1, h / 3));
            ImageReadParam p = reader.getDefaultReadParam();
            p.setSourceRegion(new Rectangle(x, y, lado, lado));
            BufferedImage bi = reader.read(0, p);
            if (bi == null || bi.getWidth() != lado || bi.getHeight() != lado) {
                Log.warn("Foto %s: %s devolveu recorte de tamanho errado; descartado",
                        file.getName(), curto(reader.getClass().getName()));
                return false;
            }
            return true;
        } catch (Throwable ex) {
            Log.info("Foto %s: %s nao recorta (%s); tentando outro leitor",
                    file.getName(), curto(reader.getClass().getName()), ex);
            return false;
        }
    }

    private static void fecharQuieto(ImageReader reader, ImageInputStream iis) {
        if (reader != null) {
            try { reader.dispose(); } catch (Exception ignored) { }
        }
        if (iis != null) {
            try { iis.close(); } catch (Exception ignored) { }
        }
    }

    // ── A foto aberta ────────────────────────────────────────────────────────

    /**
     * Uma foto aberta: suas dimensoes, seus niveis e seus blocos.
     *
     * <p>Nivel 0 e' a resolucao plena; o nivel {@code n} tem metade do lado do
     * nivel {@code n-1}. O ultimo nivel cabe num unico bloco — e' ele que o
     * mapa desenha esticado como base, para a area aparecer inteira (ainda que
     * borrada) enquanto os blocos nitidos chegam.
     */
    public static final class Fonte {

        private final Origem origem;
        private final File arquivo;
        /** Identidade no cache: posicoes sozinhas colidiriam entre fotos. */
        private final String id = "f" + SERIAL.incrementAndGet();
        /** Dimensoes em pixels do nivel 0 — o tamanho real do arquivo. */
        private final int largura;
        private final int altura;
        /** Quantidade de niveis: 0 (pleno) ate {@code niveis - 1} (um bloco so'). */
        private final int niveis;
        private volatile boolean fechada;

        Fonte(File arquivo, Origem origem) {
            this.arquivo = arquivo;
            this.origem = origem;
            this.largura = origem.largura();
            this.altura = origem.altura();
            int n = 1;
            while (ladoDe(largura, n - 1) > BLOCO || ladoDe(altura, n - 1) > BLOCO) n++;
            this.niveis = n;
        }

        private static int ladoDe(int pleno, int nivel) {
            return Math.max(1, (pleno + (1 << nivel) - 1) >> nivel);
        }

        public File arquivo() { return arquivo; }
        public int largura() { return largura; }
        public int altura() { return altura; }
        public int niveis() { return niveis; }

        /** Largura da foto no nivel dado, em pixels. */
        public int larguraNivel(int nivel) { return ladoDe(largura, nivel); }

        /** Altura da foto no nivel dado, em pixels. */
        public int alturaNivel(int nivel) { return ladoDe(altura, nivel); }

        /** Quantos blocos o nivel tem na horizontal. */
        public int blocosX(int nivel) { return (larguraNivel(nivel) + BLOCO - 1) / BLOCO; }

        /** Quantos blocos o nivel tem na vertical. */
        public int blocosY(int nivel) { return (alturaNivel(nivel) + BLOCO - 1) / BLOCO; }

        /**
         * Nivel cujos pixels saem com pelo menos um pixel de tela cada.
         *
         * @param escala pixels de tela por pixel pleno da foto
         */
        public int nivelPara(double escala) {
            if (escala <= 0 || Double.isNaN(escala)) return niveis - 1;
            int n = (int) Math.floor(-Math.log(escala) / Math.log(2));
            return Math.max(0, Math.min(niveis - 1, n));
        }

        /**
         * Bloco pronto para desenhar, ou {@code null} enquanto nao esta' em
         * memoria. Quando devolve {@code null}, agenda a leitura e chama
         * {@code aoChegar} na thread do JavaFX quando o bloco ficar pronto — a
         * tela so' precisa se redesenhar.
         */
        public Image bloco(int nivel, int bx, int by, Runnable aoChegar) {
            if (fechada || nivel < 0 || nivel >= niveis || bx < 0 || by < 0
                    || bx >= blocosX(nivel) || by >= blocosY(nivel)) {
                return null;
            }
            final String k = id + ":" + nivel + ":" + bx + ":" + by;
            Image pronto = CACHE.get(k);
            if (pronto != null) return pronto;
            if (!pedir(k, aoChegar)) return null;

            submeter(new Pedido(k, () -> {
                Image img = null;
                try {
                    if (!fechada) {
                        int x0 = bx * BLOCO, y0 = by * BLOCO;
                        int w = Math.min(BLOCO, larguraNivel(nivel) - x0);
                        int h = Math.min(BLOCO, alturaNivel(nivel) - y0);
                        BufferedImage bi = origem.ler(nivel, x0, y0, w, h);
                        img = bi == null ? null : paraFx(bi);
                    }
                } catch (Throwable ex) {
                    Log.error("Foto em blocos: bloco %s nao veio: %s", k, ex);
                }
                // Fechar no meio da leitura deixaria o bloco de uma foto que
                // nao esta' mais na tela ocupando lugar no cache.
                if (img != null && !fechada) CACHE.put(k, img);
            }, true));
            return null;
        }

        /**
         * A foto inteira numa imagem so', para o terreno 3D vesti-la no relevo.
         *
         * <p><b>Bloqueia</b> ate' a leitura acontecer, entao so' pode ser
         * chamada de uma thread de fundo — o 3D ja' monta a textura dentro de
         * um {@code Task}. Sai da reducao interna mais proxima de
         * {@link #TETO_TEXTURA_3D}, nao da resolucao plena: o 3D reamostra isto
         * para no maximo 3072 px de lado de qualquer jeito.
         *
         * <p>Nao fica guardada: a janela 3D ja' guarda a textura montada, e uma
         * segunda copia da foto inteira viva o tempo todo e' justamente o que
         * se quis tirar da frente.
         */
        public Image textura() {
            if (fechada) return null;
            final String chave = id + ":textura";
            final Image[] saida = { null };
            final CountDownLatch feito = new CountDownLatch(1);
            submeter(new Pedido(chave, () -> {
                try {
                    if (!fechada) {
                        BufferedImage bi = origem.inteira(TETO_TEXTURA_3D);
                        saida[0] = bi == null ? null : paraFx(bi);
                    }
                } catch (Throwable ex) {
                    Log.error("Foto em blocos: textura de %s nao veio: %s",
                            arquivo.getName(), ex);
                } finally {
                    feito.countDown();
                }
            }, false));
            try {
                // Teto generoso: uma leitura de resolucao plena num arquivo em
                // faixas pode levar alguns segundos, e voltar null faria o 3D
                // mostrar o terreno pelado sem dizer por que.
                if (!feito.await(120, TimeUnit.SECONDS)) {
                    Log.error("Foto em blocos: textura de %s demorou demais",
                            arquivo.getName());
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            return saida[0];
        }

        /** Libera os blocos desta foto e fecha o arquivo. */
        public void fechar() {
            if (fechada) return;
            fechada = true;
            final String prefixo = id + ":";
            synchronized (CACHE) {
                CACHE.keySet().removeIf(k -> k.startsWith(prefixo));
            }
            submeter(new Pedido(id + ":fechar", origem::fechar, false));
        }
    }

    // ── Leitura ──────────────────────────────────────────────────────────────

    /** De onde os blocos saem. Toda chamada acontece na thread de leitura. */
    private interface Origem {

        int largura();

        int altura();

        /**
         * Regiao da foto no nivel dado, em pixels <b>do nivel</b>. Devolve uma
         * imagem de {@code w x h} (ou menos, na borda).
         */
        BufferedImage ler(int nivel, int x0, int y0, int w, int h) throws Exception;

        /** A foto inteira, com o maior lado em torno de {@code teto} pixels. */
        BufferedImage inteira(int teto) throws Exception;

        void fechar();
    }

    /**
     * Fotos que trazem a propria piramide — o caso dos ortomosaicos de drone.
     *
     * <p>Cada bloco e' lido da resolucao interna mais grosseira que ainda o
     * serve. E' o que faz a coisa andar: recortar 512 px da resolucao plena de
     * um arquivo guardado em faixas obriga a decodificar dezenas de faixas da
     * largura inteira, enquanto a mesma area vinda da reducao sai direto.
     */
    private static final class OrigemPiramide implements Origem {

        private final ImageReader reader;
        private final ImageInputStream iis;
        private final int[] indices;
        private final int[] larguras;
        private final int[] alturas;
        /** Pixels plenos por pixel desta resolucao: 1, 2, 16, 64... */
        private final int[] escalas;

        private OrigemPiramide(ImageReader reader, ImageInputStream iis,
                int[] indices, int[] larguras, int[] alturas, int[] escalas) {
            this.reader = reader;
            this.iis = iis;
            this.indices = indices;
            this.larguras = larguras;
            this.alturas = alturas;
            this.escalas = escalas;
        }

        /**
         * Monta a piramide do arquivo, ou devolve {@code null} quando ele so'
         * tem uma resolucao (ou as reducoes nao sao potencias de 2, caso em que
         * os blocos nao se alinhariam entre os niveis).
         */
        static OrigemPiramide tentar(ImageReader reader, ImageInputStream iis, File f) {
            try {
                int n = reader.getNumImages(true);
                if (n <= 1) return null;
                int w0 = reader.getWidth(0);
                int h0 = reader.getHeight(0);
                int[] idx = new int[n], lar = new int[n], alt = new int[n], esc = new int[n];
                int usadas = 0;
                for (int i = 0; i < n; i++) {
                    int w = reader.getWidth(i), h = reader.getHeight(i);
                    int e = i == 0 ? 1 : (int) Math.round((double) w0 / Math.max(1, w));
                    boolean potenciaDe2 = e >= 1 && (e & (e - 1)) == 0;
                    // A reducao tem de bater nos dois eixos, senao a mesma
                    // coordenada cairia em lugares diferentes conforme o nivel.
                    boolean coerente = potenciaDe2
                            && Math.abs((long) w * e - w0) <= e
                            && Math.abs((long) h * e - h0) <= e;
                    if (!coerente) continue;
                    idx[usadas] = i;
                    lar[usadas] = w;
                    alt[usadas] = h;
                    esc[usadas] = e;
                    usadas++;
                }
                if (usadas <= 1) return null;
                return new OrigemPiramide(reader, iis,
                        Arrays.copyOf(idx, usadas), Arrays.copyOf(lar, usadas),
                        Arrays.copyOf(alt, usadas), Arrays.copyOf(esc, usadas));
            } catch (Exception ex) {
                Log.info("Foto %s sem piramide utilizavel (%s)", f.getName(), ex);
                return null;
            }
        }

        @Override public int largura() { return larguras[0]; }

        @Override public int altura() { return alturas[0]; }

        /** Resolucao interna mais grosseira que ainda serve o nivel pedido. */
        private int qualResolucao(int nivel) {
            long esc = 1L << nivel;
            int melhor = 0;
            for (int i = 0; i < escalas.length; i++) {
                if (escalas[i] <= esc && esc % escalas[i] == 0
                        && escalas[i] > escalas[melhor]) {
                    melhor = i;
                }
            }
            return melhor;
        }

        @Override
        public BufferedImage ler(int nivel, int x0, int y0, int w, int h) throws Exception {
            int r = qualResolucao(nivel);
            int sub = (1 << nivel) / escalas[r];
            int ix = x0 * sub, iy = y0 * sub;
            int iw = Math.min(w * sub, larguras[r] - ix);
            int ih = Math.min(h * sub, alturas[r] - iy);
            if (iw <= 0 || ih <= 0) return null;
            ImageReadParam p = reader.getDefaultReadParam();
            p.setSourceRegion(new Rectangle(ix, iy, iw, ih));
            if (sub > 1) {
                // Offset 0 e origem multipla do passo: os pixels amostrados
                // caem na mesma grade em todos os blocos, sem costura entre eles.
                p.setSourceSubsampling(sub, sub, 0, 0);
            }
            return reader.read(indices[r], p);
        }

        @Override
        public BufferedImage inteira(int teto) throws Exception {
            // A menor resolucao interna que ainda tem o teto pedido; nenhuma
            // tendo, a maior que existe.
            int alvo = 0;
            for (int i = 0; i < larguras.length; i++) {
                if (Math.max(larguras[i], alturas[i]) >= teto
                        && escalas[i] > escalas[alvo]) {
                    alvo = i;
                }
            }
            int lado = Math.max(larguras[alvo], alturas[alvo]);
            int sub = Math.max(1, (int) Math.ceil((double) lado / teto));
            ImageReadParam p = reader.getDefaultReadParam();
            if (sub > 1) p.setSourceSubsampling(sub, sub, 0, 0);
            return reader.read(indices[alvo], p);
        }

        @Override
        public void fechar() {
            fecharQuieto(reader, iis);
        }
    }

    /**
     * Fotos sem piramide interna (PNG, JPG, TIFF de uma resolucao so'): lidas
     * uma vez, com o teto de qualidade escolhido em Configuracoes, e os blocos
     * saem dessa copia. Nao economiza heap — economiza GPU, que e' o que fazia
     * o mapa engasgar no arrasto.
     */
    private static final class OrigemMemoria implements Origem {

        private final BufferedImage completa;

        private OrigemMemoria(BufferedImage completa) { this.completa = completa; }

        static OrigemMemoria ler(ImageReader reader, ImageInputStream iis, File f)
                throws IOException {
            try {
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                int teto = com.colmeia.radiomapper.util.Settings.imageQuality().lado();
                int sub = teto > 0
                        ? Math.max(1, (int) Math.ceil((double) Math.max(w, h) / teto)) : 1;
                ImageReadParam p = reader.getDefaultReadParam();
                if (sub > 1) p.setSourceSubsampling(sub, sub, 0, 0);
                BufferedImage bi = reader.read(0, p);
                if (bi == null) throw new IOException("Falha ao decodificar " + f.getName());
                return new OrigemMemoria(bi);
            } finally {
                fecharQuieto(reader, iis);
            }
        }

        @Override public int largura() { return completa.getWidth(); }

        @Override public int altura() { return completa.getHeight(); }

        @Override
        public BufferedImage ler(int nivel, int x0, int y0, int w, int h) {
            int passo = 1 << nivel;
            int sx = x0 * passo, sy = y0 * passo;
            int sw = Math.min(w * passo, completa.getWidth() - sx);
            int sh = Math.min(h * passo, completa.getHeight() - sy);
            if (sw <= 0 || sh <= 0) return null;
            int dw = (sw + passo - 1) / passo;
            int dh = (sh + passo - 1) / passo;
            BufferedImage out = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = out.createGraphics();
            g.setComposite(AlphaComposite.Src);
            g.drawImage(completa, 0, 0, dw, dh, sx, sy, sx + sw, sy + sh, null);
            g.dispose();
            return out;
        }

        @Override
        public BufferedImage inteira(int teto) {
            int lado = Math.max(completa.getWidth(), completa.getHeight());
            if (lado <= teto) return completa;
            int passo = (int) Math.ceil((double) lado / teto);
            int dw = Math.max(1, completa.getWidth() / passo);
            int dh = Math.max(1, completa.getHeight() / passo);
            BufferedImage out = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = out.createGraphics();
            g.setComposite(AlphaComposite.Src);
            g.drawImage(completa, 0, 0, dw, dh, 0, 0,
                    completa.getWidth(), completa.getHeight(), null);
            g.dispose();
            return out;
        }

        @Override
        public void fechar() {
            completa.flush();
        }
    }

    /**
     * Converte para imagem do JavaFX passando pelos lacos do AWT.
     *
     * <p>Nao usa {@code SwingFXUtils.toFXImage} de proposito: para qualquer
     * tipo que nao seja INT_ARGB ele redesenha tudo num BufferedImage novo e
     * so' depois copia, deixando tres copias vivas ao mesmo tempo. Num bloco e'
     * pouco, mas sao dezenas de blocos por tela.
     */
    private static Image paraFx(BufferedImage bi) {
        int w = bi.getWidth(), h = bi.getHeight();
        BufferedImage argb = bi;
        if (bi.getType() != BufferedImage.TYPE_INT_ARGB) {
            argb = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = argb.createGraphics();
            g.setComposite(AlphaComposite.Src);
            g.drawImage(bi, 0, 0, null);
            g.dispose();
        }
        int[] px = ((DataBufferInt) argb.getRaster().getDataBuffer()).getData();
        WritableImage fx = new WritableImage(w, h);
        PixelWriter escritor = fx.getPixelWriter();
        escritor.setPixels(0, 0, w, h, PixelFormat.getIntArgbInstance(), px, 0, w);
        return fx;
    }
}
