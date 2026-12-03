package com.colmeia.radiomapper.ping;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Tudo o que foi medido de um alvo: as amostras recentes e o acumulado.
 *
 * <h3>Por que duas contabilidades</h3>
 * Guardar toda amostra para sempre faria o arquivo crescer sem fim — a cada
 * segundo, por alvo. Jogar as velhas fora, porém, apagaria o que o usuário
 * mais quer saber depois de uma semana: "quanta perda deu no total?".
 *
 * <p>Então são duas coisas separadas:
 * <ul>
 *   <li><b>A janela recente</b> ({@link #amostras}, no máximo
 *       {@value #MAX_AMOSTRAS}): é a que tem data e hora de cada medida, a que
 *       permite ver o pico das 03:12 e a que vai para o CSV.</li>
 *   <li><b>Os acumuladores</b> ({@link #totalEnviadas}, {@link #totalPerdidas},
 *       {@link #somaRtt}, {@link #minMs}, {@link #maxMs}): sobrevivem ao
 *       descarte. A média e a perda continuam valendo para a série inteira,
 *       desde o primeiro ping, mesmo depois de milhões de amostras.</li>
 * </ul>
 *
 * <h3>O jitter é da janela, não do total</h3>
 * Jitter precisa de amostras <b>consecutivas</b> para existir (é a variação de
 * uma para a seguinte). Não dá para acumular num contador sem guardar a ordem,
 * então ele é calculado sobre a janela recente — e a tela diz isso, para
 * ninguém comparar um jitter de 100 amostras com uma média de 90 mil.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class PingSerie {

    /** Teto de amostras detalhadas por alvo. A ~1/s, cobre as últimas ~33 min. */
    public static final int MAX_AMOSTRAS = 2000;

    /** Uma medida, com a hora em que saiu. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Amostra {
        public Instant em;
        /** RTT em ms, ou {@link Pinger#PERDA} quando não respondeu. */
        public double rttMs;
        /** O valor é teto: o real ficou abaixo da resolução do instrumento. */
        public boolean abaixoDaResolucao;

        public Amostra() {}

        public Amostra(Instant em, double rttMs, boolean abaixoDaResolucao) {
            this.em = em;
            this.rttMs = rttMs;
            this.abaixoDaResolucao = abaixoDaResolucao;
        }

        @JsonIgnore
        public boolean isPerda() { return rttMs < 0; }

        /** Como deve ser lido: {@code <1 ms} não é o mesmo que {@code 1,0 ms}. */
        @JsonIgnore
        public String getTexto() {
            if (isPerda()) return "perda";
            String n = String.format(java.util.Locale.forLanguageTag("pt-BR"),
                    rttMs < 10 ? "%.1f" : "%.0f", rttMs);
            return (abaixoDaResolucao ? "<" : "") + n + " ms";
        }
    }

    public PingAlvo alvo = new PingAlvo();
    public Pinger.Metodo metodo = Pinger.Metodo.ICMP_SO;
    public List<Amostra> amostras = new ArrayList<>();

    public long totalEnviadas;
    public long totalPerdidas;
    public double somaRtt;
    public double minMs = Double.NaN;
    public double maxMs = Double.NaN;

    public Instant primeiraEm;
    public Instant ultimaEm;

    /** Intervalo com que estava sendo medido, para o usuário lembrar depois. */
    public int intervaloSeg = 1;

    public PingSerie() {}

    public PingSerie(PingAlvo alvo) { this.alvo = alvo; }

    /**
     * Quantas amostras vieram com valor de teto (o {@code <1ms} do Windows).
     * Serve para a tela avisar que a média daquele alvo é um limite superior,
     * não uma medida.
     */
    public long abaixoDaResolucao;

    /** Registra uma medida e empurra a janela. */
    public synchronized void registrar(Instant quando, Pinger.Medida medida) {
        amostras.add(new Amostra(quando, medida.rttMs(), medida.abaixoDaResolucao()));
        while (amostras.size() > MAX_AMOSTRAS) amostras.remove(0);

        totalEnviadas++;
        if (primeiraEm == null) primeiraEm = quando;
        ultimaEm = quando;

        if (medida.isPerda()) {
            totalPerdidas++;
            return;
        }
        if (medida.abaixoDaResolucao()) abaixoDaResolucao++;

        double rttMs = medida.rttMs();
        somaRtt += rttMs;
        if (Double.isNaN(minMs) || rttMs < minMs) minMs = rttMs;
        if (Double.isNaN(maxMs) || rttMs > maxMs) maxMs = rttMs;
    }

    /** A série inteira ficou abaixo da resolução do instrumento? */
    @JsonIgnore
    public synchronized boolean isTudoAbaixoDaResolucao() {
        long ok = getRespondidas();
        return ok > 0 && abaixoDaResolucao == ok;
    }

    @JsonIgnore
    public synchronized long getRespondidas() { return totalEnviadas - totalPerdidas; }

    /** Média de toda a série, não só da janela. {@code NaN} se nunca respondeu. */
    @JsonIgnore
    public synchronized double getMediaMs() {
        long ok = getRespondidas();
        return ok > 0 ? somaRtt / ok : Double.NaN;
    }

    @JsonIgnore
    public synchronized double getPerdaPct() {
        return totalEnviadas > 0 ? (totalPerdidas * 100.0) / totalEnviadas : 0;
    }

    /**
     * Jitter como variação média entre amostras vizinhas (IPDV): a média de
     * {@code |rtt(n) - rtt(n-1)|} sobre a janela.
     *
     * <p>Perdas <b>quebram</b> o par em vez de contar como zero: uma queda não
     * é "variação nenhuma", e tratá-la como tal faria um alvo instável parecer
     * o mais estável de todos justamente quando está pior.
     */
    @JsonIgnore
    public synchronized double getJitterMs() {
        double soma = 0;
        int pares = 0;
        for (int i = 1; i < amostras.size(); i++) {
            double a = amostras.get(i - 1).rttMs;
            double b = amostras.get(i).rttMs;
            if (a < 0 || b < 0) continue;
            soma += Math.abs(b - a);
            pares++;
        }
        return pares > 0 ? soma / pares : Double.NaN;
    }

    /** A última medida, ou {@code NaN} se ainda não mediu nada. */
    @JsonIgnore
    public synchronized double getUltimaMs() {
        if (amostras.isEmpty()) return Double.NaN;
        return amostras.get(amostras.size() - 1).rttMs;
    }

    @JsonIgnore
    public synchronized List<Amostra> snapshotAmostras() {
        return new ArrayList<>(amostras);
    }

    public synchronized void limpar() {
        amostras.clear();
        totalEnviadas = 0;
        totalPerdidas = 0;
        somaRtt = 0;
        abaixoDaResolucao = 0;
        minMs = Double.NaN;
        maxMs = Double.NaN;
        primeiraEm = null;
        ultimaEm = null;
    }
}
