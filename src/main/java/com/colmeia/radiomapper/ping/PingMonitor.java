package com.colmeia.radiomapper.ping;

import com.colmeia.radiomapper.util.Log;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Liga e desliga o ping de cada alvo, e guarda o que foi medido.
 *
 * <h3>Fica fora do .rmap, como o histórico</h3>
 * Pelo mesmo motivo do {@link com.colmeia.radiomapper.history.RadioHistory}: o
 * projeto diz o que a rede <b>é</b>, a série diz o que <b>aconteceu</b>. Um
 * .rmap que muda a cada segundo é um arquivo que ninguém consegue versionar
 * nem trocar com um colega. Vai para {@code ~/.radio-mapper/ping-history.json}.
 *
 * <h3>Atraso fixo, não taxa fixa</h3>
 * O agendamento é {@code scheduleWithFixedDelay}: a próxima medida só é marcada
 * depois que a anterior termina. Com taxa fixa, um alvo que começa a demorar
 * 3 s com intervalo de 1 s acumularia tarefas atrasadas até a fila estourar —
 * justamente o alvo problemático derrubaria o monitor inteiro.
 *
 * <h3>Gravação preguiçosa</h3>
 * Gravar o arquivo a cada amostra seria uma escrita por segundo por alvo. Em
 * vez disso, as amostras ficam em memória e um flush periódico grava o que
 * mudou. Parar um alvo ou fechar o programa também grava — o que se perde num
 * desligamento abrupto são, no pior caso, os últimos segundos.
 */
public final class PingMonitor {

    /** Quanto esperar por uma resposta antes de marcar perda. */
    public static final int TIMEOUT_MS = 2_000;

    public static final int MIN_INTERVALO_SEG = 1;
    public static final int MAX_INTERVALO_SEG = 3600;
    public static final int DEF_INTERVALO_SEG = 1;

    /** De quanto em quanto tempo o que mudou vai para o disco. */
    private static final int FLUSH_SEG = 20;

    private static final DateTimeFormatter CARIMBO =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /**
     * Declarado DEPOIS de {@link #MAPPER} de propósito.
     *
     * <p>Campos estáticos são inicializados na ordem em que aparecem no
     * arquivo. Com o {@code INSTANCE} declarado antes, o construtor rodava —
     * e chamava {@link #carregar()} — com o {@code MAPPER} ainda nulo. O
     * programa subia normalmente na primeira vez (sem arquivo para ler, o
     * carregamento nem toca no MAPPER) e só estourava na <b>segunda</b>
     * execução, quando já havia histórico. Mover a linha é a correção; este
     * comentário é para ninguém "organizar" os campos de volta.
     */
    public static final PingMonitor INSTANCE = new PingMonitor();

    private final Path arquivo = Paths.get(System.getProperty("user.home"),
            ".radio-mapper", "ping-history.json");

    private final Map<String, PingSerie> series = new LinkedHashMap<>();
    private final Map<String, ScheduledFuture<?>> emExecucao = new ConcurrentHashMap<>();
    private final List<Consumer<PingSerie>> ouvintes = new ArrayList<>();

    private final ScheduledExecutorService agenda = Executors.newScheduledThreadPool(4, r -> {
        Thread t = new Thread(r, "ping-monitor");
        // Daemon: uma série esquecida rodando não pode impedir o programa de fechar.
        t.setDaemon(true);
        return t;
    });

    private volatile boolean sujo;

    private PingMonitor() {
        carregar();
        agenda.scheduleWithFixedDelay(this::flush, FLUSH_SEG, FLUSH_SEG, TimeUnit.SECONDS);
    }

    // ---------------------------------------------------------------- alvos

    /** Acrescenta um alvo (ou devolve o que já existe para o mesmo host). */
    public synchronized PingSerie adicionar(PingAlvo alvo) {
        if (alvo == null || !alvo.isValido()) return null;

        for (PingSerie s : series.values()) {
            boolean mesmoHost = s.alvo.host.equalsIgnoreCase(alvo.host);
            boolean mesmaOrigem = s.alvo.origem == alvo.origem;
            if (mesmoHost && mesmaOrigem) return s;
        }

        PingSerie serie = new PingSerie(alvo);
        serie.metodo = Pinger.metodoDisponivel();
        series.put(alvo.id, serie);
        sujo = true;
        return serie;
    }

    public synchronized void remover(String alvoId) {
        parar(alvoId);
        if (series.remove(alvoId) != null) sujo = true;
    }

    public synchronized List<PingSerie> series() {
        return new ArrayList<>(series.values());
    }

    public synchronized PingSerie serie(String alvoId) {
        return series.get(alvoId);
    }

    // -------------------------------------------------------------- liga/desliga

    public boolean estaRodando(String alvoId) {
        ScheduledFuture<?> f = emExecucao.get(alvoId);
        return f != null && !f.isDone();
    }

    /** Começa a medir. Chamar de novo num alvo que já roda não duplica a tarefa. */
    public void iniciar(String alvoId, int intervaloSeg) {
        PingSerie serie = serie(alvoId);
        if (serie == null || estaRodando(alvoId)) return;

        int intervalo = Math.max(MIN_INTERVALO_SEG, Math.min(MAX_INTERVALO_SEG, intervaloSeg));
        serie.intervaloSeg = intervalo;
        serie.metodo = Pinger.metodoDisponivel();

        ScheduledFuture<?> f = agenda.scheduleWithFixedDelay(
                () -> medirUmaVez(serie), 0, intervalo, TimeUnit.SECONDS);
        emExecucao.put(alvoId, f);

        Log.info("Ping iniciado: %s a cada %ds", serie.alvo.getRotulo(), intervalo);
        avisar(serie);
    }

    public void parar(String alvoId) {
        ScheduledFuture<?> f = emExecucao.remove(alvoId);
        if (f != null) {
            f.cancel(false);
            PingSerie s = serie(alvoId);
            if (s != null) {
                Log.info("Ping parado: %s", s.alvo.getRotulo());
                avisar(s);
            }
            flush();
        }
    }

    public void iniciarTodos(int intervaloSeg) {
        for (PingSerie s : series()) iniciar(s.alvo.id, intervaloSeg);
    }

    public void pararTodos() {
        for (String id : new ArrayList<>(emExecucao.keySet())) parar(id);
    }

    public int quantosRodando() {
        int n = 0;
        for (ScheduledFuture<?> f : emExecucao.values()) if (!f.isDone()) n++;
        return n;
    }

    private void medirUmaVez(PingSerie serie) {
        try {
            Pinger.Medida m = Pinger.medir(serie.alvo.host, TIMEOUT_MS, serie.alvo.portaTcp);
            serie.registrar(Instant.now(), m);
            sujo = true;
            avisar(serie);
        } catch (RuntimeException e) {
            // Uma tarefa agendada que lança exceção é cancelada em silêncio pelo
            // executor — e o usuário veria o ping "parar sozinho" sem motivo.
            Log.warn("Falha medindo %s: %s", serie.alvo.host, e.toString());
        }
    }

    // ------------------------------------------------------------------ avisos

    public synchronized void addOuvinte(Consumer<PingSerie> o) { ouvintes.add(o); }

    public synchronized void removeOuvinte(Consumer<PingSerie> o) { ouvintes.remove(o); }

    private void avisar(PingSerie s) {
        List<Consumer<PingSerie>> copia;
        synchronized (this) { copia = new ArrayList<>(ouvintes); }
        for (Consumer<PingSerie> o : copia) {
            try {
                o.accept(s);
            } catch (RuntimeException e) {
                Log.warn("Ouvinte de ping falhou: %s", e.toString());
            }
        }
    }

    // ------------------------------------------------------------------- CSV

    /**
     * Exporta a janela detalhada de um alvo.
     *
     * <p>Separador ponto e vírgula e decimal com vírgula: é o que o Excel em
     * português abre com duplo clique, sem assistente de importação.
     */
    public void exportarCsv(PingSerie serie, File destino) throws IOException {
        if (serie == null || destino == null) return;
        try (PrintWriter w = new PrintWriter(destino, StandardCharsets.UTF_8)) {
            w.println("alvo;host;metodo;data_hora;latencia_ms;resultado");
            String alvo = serie.alvo.nome.replace(';', ',');
            String host = serie.alvo.host;
            String metodo = serie.metodo.getRotulo();
            for (PingSerie.Amostra a : serie.snapshotAmostras()) {
                String quando = a.em == null ? ""
                        : CARIMBO.format(LocalDateTime.ofInstant(a.em, ZoneId.systemDefault()));
                String valor = a.isPerda() ? ""
                        : String.format(java.util.Locale.forLanguageTag("pt-BR"), "%.2f", a.rttMs);
                // "teto" avisa, na própria planilha, que aquele número é um
                // limite superior e não a latência medida.
                String resultado = a.isPerda() ? "perda"
                        : (a.abaixoDaResolucao ? "ok (teto)" : "ok");
                w.printf("%s;%s;%s;%s;%s;%s%n", alvo, host, metodo, quando, valor, resultado);
            }
        }
    }

    // ---------------------------------------------------------------- arquivo

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class Envelope {
        public int version = 1;
        public Map<String, PingSerie> series = new LinkedHashMap<>();
    }

    private synchronized void carregar() {
        if (!Files.isRegularFile(arquivo)) return;
        try {
            Envelope e = MAPPER.readValue(arquivo.toFile(), Envelope.class);
            if (e != null && e.series != null) {
                series.putAll(e.series);
                Log.info("Historico de ping carregado: %d alvo(s)", series.size());
            }
        } catch (IOException ex) {
            Log.warn("Nao foi possivel ler %s: %s", arquivo, ex.toString());
        }
    }

    /** Grava se algo mudou. Silencioso de propósito: roda a cada 20 s. */
    public synchronized void flush() {
        if (!sujo) return;
        try {
            Files.createDirectories(arquivo.getParent());
            Envelope e = new Envelope();
            e.series.putAll(series);

            // Escreve ao lado e move por cima: um desligamento no meio da
            // gravação deixaria o .json truncado e o historico inteiro ilegivel.
            File tmp = new File(arquivo.toFile().getAbsolutePath() + ".tmp");
            MAPPER.writeValue(tmp, e);
            Files.move(tmp.toPath(), arquivo, StandardCopyOption.REPLACE_EXISTING);
            sujo = false;
        } catch (IOException ex) {
            Log.warn("Nao foi possivel gravar %s: %s", arquivo, ex.toString());
        }
    }

    public Path arquivo() { return arquivo; }

    public void shutdown() {
        pararTodos();
        flush();
        agenda.shutdownNow();
    }
}
