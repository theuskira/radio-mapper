package com.colmeia.radiomapper.ui;

import com.colmeia.radiomapper.io.FotoBlocos;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Uma ortofoto no mapa, desenhada em <b>blocos</b> — so' o pedaco visivel,
 * na resolucao que o zoom esta' pedindo.
 *
 * <p>Ocupa o lugar que era de uma {@code ImageView} unica com a foto inteira
 * dentro, e mantem a mesma forma de posicionar ({@link #setX}, {@link #setY},
 * {@link #setFitWidth}, {@link #setFitHeight}): quem desenha continua so'
 * dizendo o retangulo de mundo que a foto ocupa.
 *
 * <p><b>Duas camadas de nitidez.</b> No fundo fica o nivel mais grosseiro
 * inteiro — um bloco so', que chega em milissegundos — esticado sobre todo o
 * retangulo, para a area aparecer completa de imediato ainda que borrada. Por
 * cima entram os blocos do nivel que a escala pede. Onde um bloco nitido ainda
 * nao chegou continua valendo o borrado de baixo, e o aviso de chegada traz a
 * tela de volta quando ele chega.
 *
 * <p>Os blocos do nivel anterior so' saem quando os do novo cobrem a tela
 * inteira, para o zoom nao piscar — mesma ideia do {@link TileLayer} com os
 * tiles do mapa base.
 */
public class FotoView extends Group {

    /**
     * Sobreposicao entre blocos vizinhos, para fechar a costura de 1 px.
     *
     * As bordas sao calculadas em ponto flutuante e esticadas pela
     * transformacao de zoom do mapa, entao duas bordas vizinhas caem em
     * subpixels diferentes e aparece uma linha clara entre os blocos. O preco
     * e' menos de um pixel de distorcao por bloco.
     */
    private static final double COSTURA = 1.004;

    /**
     * Teto de blocos no palco de uma vez. A conta real num monitor Full HD fica
     * na casa de algumas dezenas por nivel; isto so' evita que um estado
     * inesperado (escala degenerada, retangulo gigante) tente alocar milhares
     * de ImageViews.
     */
    private static final int MAX_BLOCOS = 400;

    private FotoBlocos.Fonte fonte;

    /** Retangulo que a foto ocupa, em coordenadas de mundo. */
    private double x, y, fitWidth, fitHeight;

    /** O nivel mais grosseiro, esticado por tras de tudo. */
    private final ImageView base = new ImageView();

    /** Blocos no palco, indexados por "nivel:bx:by". */
    private final Map<String, ImageView> vivos = new HashMap<>();

    /** Nivel que o ultimo {@link #atualizar} pediu. */
    private int nivelAtual = -1;

    /** Redesenho a pedir quando um bloco chega. */
    private Runnable aoChegar = () -> {};

    public FotoView() {
        base.setPreserveRatio(false);
        base.setSmooth(true);
        getChildren().add(base);
    }

    /** Quem avisar quando um bloco chegar (o mapa, para refazer a cobertura). */
    public void setAoChegar(Runnable r) {
        this.aoChegar = r == null ? () -> {} : r;
    }

    /** A fonte de blocos desta camada, ou null se ainda nao carregou. */
    public FotoBlocos.Fonte fonte() { return fonte; }

    public boolean temImagem() { return fonte != null; }

    /**
     * Troca a foto desta camada. A anterior e' fechada: o arquivo fica aberto
     * enquanto ela esta' na tela, e ninguem mais vai pedir bloco dela.
     */
    public void setFonte(FotoBlocos.Fonte nova) {
        if (fonte == nova) return;
        if (fonte != null) fonte.fechar();
        fonte = nova;
        limparBlocos();
        base.setImage(null);
        nivelAtual = -1;
    }

    // ── Posicionamento, no mesmo formato da ImageView que havia aqui ─────────

    public double getX() { return x; }

    public void setX(double v) {
        if (v == x) return;
        x = v;
        reposicionar();
    }

    public double getY() { return y; }

    public void setY(double v) {
        if (v == y) return;
        y = v;
        reposicionar();
    }

    public double getFitWidth() { return fitWidth; }

    public void setFitWidth(double v) {
        if (v == fitWidth) return;
        fitWidth = v;
        reposicionar();
    }

    public double getFitHeight() { return fitHeight; }

    public void setFitHeight(double v) {
        if (v == fitHeight) return;
        fitHeight = v;
        reposicionar();
    }

    // ── Cobertura ────────────────────────────────────────────────────────────

    /**
     * Recalcula quais blocos cobrem a parte visivel, pedindo os que faltam.
     *
     * @param escalaTela     pixels de tela por unidade de mundo
     * @param vx0 vy0 vx1 vy1 retangulo visivel, em coordenadas de mundo
     */
    public void atualizar(double escalaTela, double vx0, double vy0,
                          double vx1, double vy1) {
        if (fonte == null || fitWidth <= 0 || fitHeight <= 0 || escalaTela <= 0
                || !isVisible()) {
            return;
        }

        // Unidades de mundo por pixel pleno da foto.
        double mundoPorPxX = fitWidth / fonte.largura();
        double mundoPorPxY = fitHeight / fonte.altura();
        if (mundoPorPxX <= 0 || mundoPorPxY <= 0) return;

        // A base custa um bloco so' e e' o que impede a foto de sumir enquanto
        // o resto chega; vale a pena ter sempre.
        if (base.getImage() == null) {
            Image b = fonte.bloco(fonte.niveis() - 1, 0, 0, aoChegar);
            if (b != null) {
                base.setImage(b);
                posicionarBase();
            }
        }

        // O maior dos dois eixos: a foto e' esticada para o retangulo
        // georreferenciado, entao sua proporcao em tela nao e' exatamente a dos
        // seus pixels. Escolhendo pelo eixo mais ampliado, nenhum dos dois fica
        // com menos detalhe do que esta' mostrando.
        double pxPorPixel = Math.max(escalaTela * mundoPorPxX, escalaTela * mundoPorPxY);
        int nivel = fonte.nivelPara(pxPorPixel);
        nivelAtual = nivel;

        int esc = 1 << nivel;
        double ladoX = FotoBlocos.BLOCO * esc * mundoPorPxX;   // bloco em mundo
        double ladoY = FotoBlocos.BLOCO * esc * mundoPorPxY;
        if (ladoX <= 0 || ladoY <= 0) return;

        int bx0 = Math.max(0, (int) Math.floor((vx0 - x) / ladoX));
        int by0 = Math.max(0, (int) Math.floor((vy0 - y) / ladoY));
        int bx1 = Math.min(fonte.blocosX(nivel) - 1, (int) Math.floor((vx1 - x) / ladoX));
        int by1 = Math.min(fonte.blocosY(nivel) - 1, (int) Math.floor((vy1 - y) / ladoY));
        if (bx1 < bx0 || by1 < by0) return;            // foto fora da viewport

        long querem = (long) (bx1 - bx0 + 1) * (by1 - by0 + 1);
        if (querem > MAX_BLOCOS) return;               // estado degenerado

        Set<String> precisa = new HashSet<>();
        int faltando = 0;
        for (int by = by0; by <= by1; by++) {
            for (int bx = bx0; bx <= bx1; bx++) {
                String k = nivel + ":" + bx + ":" + by;
                precisa.add(k);
                if (vivos.containsKey(k)) continue;
                Image img = fonte.bloco(nivel, bx, by, aoChegar);
                if (img == null) { faltando++; continue; }
                colocar(k, img, nivel, bx, by);
            }
        }

        // Fora os blocos deste nivel que sairam de vista.
        vivos.entrySet().removeIf(e -> {
            if (!e.getKey().startsWith(nivel + ":")) return false;
            if (precisa.contains(e.getKey())) return false;
            getChildren().remove(e.getValue());
            return true;
        });

        if (faltando == 0) {
            descartarOutrosNiveis(nivel);
        } else {
            // Enquanto o nivel novo nao fecha, os do anterior seguram a imagem.
            // Os que estao fora da vista, porem, nao seguram nada.
            podarForaDaVista(nivel, vx0, vy0, vx1, vy1);
        }
    }

    /** Devolve os blocos ao cache e limpa o palco (ex.: ao trocar de foto). */
    public void limparBlocos() {
        getChildren().removeIf(n -> n != base);
        vivos.clear();
        nivelAtual = -1;
    }

    private void colocar(String chave, Image img, int nivel, int bx, int by) {
        ImageView iv = new ImageView(img);
        iv.setPreserveRatio(false);
        iv.setSmooth(true);
        vivos.put(chave, iv);
        getChildren().add(iv);      // novos por cima dos do nivel antigo
        posicionarBloco(chave, iv);
    }

    /** Reposiciona tudo depois de a foto ser movida ou redimensionada. */
    private void reposicionar() {
        posicionarBase();
        for (Map.Entry<String, ImageView> e : vivos.entrySet()) {
            posicionarBloco(e.getKey(), e.getValue());
        }
    }

    private void posicionarBase() {
        base.setX(x);
        base.setY(y);
        base.setFitWidth(fitWidth);
        base.setFitHeight(fitHeight);
    }

    private void posicionarBloco(String chave, ImageView iv) {
        if (fonte == null || iv.getImage() == null) return;
        int[] k = chaveDe(chave);
        if (k == null) return;
        int nivel = k[0], bx = k[1], by = k[2];
        int esc = 1 << nivel;
        double mundoPorPxX = fitWidth / fonte.largura();
        double mundoPorPxY = fitHeight / fonte.altura();
        double px = (double) bx * FotoBlocos.BLOCO * esc;
        double py = (double) by * FotoBlocos.BLOCO * esc;
        iv.setX(x + px * mundoPorPxX);
        iv.setY(y + py * mundoPorPxY);
        iv.setFitWidth(iv.getImage().getWidth() * esc * mundoPorPxX * COSTURA);
        iv.setFitHeight(iv.getImage().getHeight() * esc * mundoPorPxY * COSTURA);
    }

    /** Tira do palco os blocos de niveis que nao sao mais o atual. */
    private void descartarOutrosNiveis(int manter) {
        String prefixo = manter + ":";
        vivos.entrySet().removeIf(e -> {
            if (e.getKey().startsWith(prefixo)) return false;
            getChildren().remove(e.getValue());
            return true;
        });
        // Defesa contra vazamento: nada fora do mapa de controle deve sobrar.
        if (getChildren().size() > vivos.size() + 1) {
            Set<Node> ficam = new HashSet<>(vivos.values());
            ficam.add(base);
            getChildren().removeIf(n -> !ficam.contains(n));
        }
    }

    /** Tira os blocos de outros niveis que cairam fora da area visivel. */
    private void podarForaDaVista(int nivelCorrente, double vx0, double vy0,
                                  double vx1, double vy1) {
        vivos.entrySet().removeIf(e -> {
            if (e.getKey().startsWith(nivelCorrente + ":")) return false;
            ImageView iv = e.getValue();
            double bx1 = iv.getX() + iv.getFitWidth();
            double by1 = iv.getY() + iv.getFitHeight();
            if (bx1 >= vx0 && iv.getX() <= vx1 && by1 >= vy0 && iv.getY() <= vy1) {
                return false;
            }
            getChildren().remove(iv);
            return true;
        });
    }

    private static int[] chaveDe(String chave) {
        String[] p = chave.split(":");
        if (p.length != 3) return null;
        try {
            return new int[] { Integer.parseInt(p[0]), Integer.parseInt(p[1]),
                               Integer.parseInt(p[2]) };
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** Nivel que esta' sendo desenhado agora, ou -1. So' serve a diagnostico. */
    public int nivelAtual() { return nivelAtual; }
}
