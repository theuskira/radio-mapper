package com.colmeia.radiomapper.ping;

import com.colmeia.radiomapper.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mede <b>uma</b> ida e volta até um host, em milissegundos.
 *
 * <h3>Por que não usa o que já existe no projeto</h3>
 * O {@link com.colmeia.radiomapper.ssh.PingProbe} responde "responde ou não" —
 * {@code InetAddress.isReachable} devolve booleano, e o próprio comentário dele
 * admite que no Windows costuma falhar sem privilégio elevado. Para latência
 * precisamos do número, não do sim/não, e precisamos que ele seja confiável.
 *
 * <h3>Por que chamar o ping do sistema</h3>
 * Java puro não abre socket ICMP sem privilégio. O {@code ping} do sistema
 * operacional já roda com a permissão necessária, e o RTT que ele imprime é o
 * mesmo que o técnico vê quando abre o prompt — o que importa quando alguém
 * questionar o número que o programa mostrou.
 *
 * <h3>Quando o ICMP não é opção</h3>
 * Se o executável não puder sequer ser iniciado, caímos para um TCP connect
 * cronometrado. Isso <b>não é a mesma grandeza</b>: mede o aperto de mão TCP,
 * que inclui o processamento do servidor, e tipicamente dá maior que o ICMP.
 * Por isso o método fica registrado na série ({@link PingSerie#metodo}) e
 * aparece na tela: misturar as duas medidas no mesmo gráfico sem avisar seria
 * inventar uma variação que não existiu na rede.
 */
public final class Pinger {

    private Pinger() {}

    /** Como a medida foi tirada. Fica gravado junto com os números. */
    public enum Metodo {
        ICMP_SO("ICMP (ping do sistema)"),
        TCP("TCP connect (ICMP indisponível)");

        private final String rotulo;
        Metodo(String rotulo) { this.rotulo = rotulo; }
        public String getRotulo() { return rotulo; }
        @Override public String toString() { return rotulo; }
    }

    /** Devolvido quando o host não respondeu dentro do tempo. */
    public static final double PERDA = -1;

    /**
     * Uma medida e o que se sabe sobre a precisão dela.
     *
     * <h3>Por que isto não é só um double</h3>
     * O {@code ping} do Windows não imprime casa decimal: abaixo de um
     * milissegundo ele escreve {@code tempo<1ms}. Numa LAN isso é a regra, não
     * a exceção — todo rádio no mesmo switch responde abaixo de 1 ms. Guardar
     * esses casos como "1,0 ms" faria a tela mostrar <b>jitter zero e latência
     * constante</b> para qualquer alvo local: pareceria uma rede perfeita
     * quando na verdade é um instrumento sem resolução.
     *
     * <p>Então o teto medido vem em {@link #rttMs} (nunca afirmamos ter sido
     * mais rápido do que a ferramenta garante) e o {@link #abaixoDaResolucao}
     * diz que o número real está em algum ponto abaixo dele. A tela mostra
     * {@code <1 ms}, e não um valor inventado.
     */
    public record Medida(double rttMs, boolean abaixoDaResolucao) {
        public boolean isPerda() { return rttMs < 0; }
        public static Medida perda() { return new Medida(PERDA, false); }
    }

    /**
     * Captura {@code tempo=14ms}, {@code time=14.2 ms}, {@code tiempo<1ms}.
     *
     * <p>O rótulo muda com o idioma do Windows, e o separador decimal muda com
     * a região — por isso as alternativas e o {@code [.,]}. O operador é
     * capturado junto porque {@code <1ms} não é igual a {@code =1ms}.
     */
    private static final Pattern RTT = Pattern.compile(
            "(?:tempo|time|tiempo|temps|zeit)\\s*([=<])\\s*([0-9]+(?:[.,][0-9]+)?)\\s*ms",
            Pattern.CASE_INSENSITIVE);

    private static volatile Metodo metodoDetectado;

    /**
     * Qual método vale nesta máquina. Detectado uma vez e reaproveitado: sair
     * testando a cada amostra custaria um processo a mais por medida.
     */
    public static Metodo metodoDisponivel() {
        Metodo m = metodoDetectado;
        if (m == null) {
            synchronized (Pinger.class) {
                if (metodoDetectado == null) {
                    metodoDetectado = detectar();
                    Log.info("Ping: medindo por %s", metodoDetectado.getRotulo());
                }
                m = metodoDetectado;
            }
        }
        return m;
    }

    private static Metodo detectar() {
        try {
            Process p = new ProcessBuilder(comando("127.0.0.1", 1000))
                    .redirectErrorStream(true).start();
            boolean terminou = p.waitFor(5, TimeUnit.SECONDS);
            if (!terminou) p.destroyForcibly();
            return Metodo.ICMP_SO;
        } catch (IOException | InterruptedException semPing) {
            if (semPing instanceof InterruptedException) Thread.currentThread().interrupt();
            return Metodo.TCP;
        }
    }

    /**
     * Uma medida.
     *
     * @param host     IP ou nome
     * @param timeoutMs quanto esperar antes de considerar perda
     * @param portaTcp  porta usada só quando o método é {@link Metodo#TCP}
     * @return o RTT em ms, ou {@link #PERDA} se não respondeu
     */
    public static Medida medir(String host, int timeoutMs, int portaTcp) {
        if (host == null || host.isBlank()) return Medida.perda();
        return metodoDisponivel() == Metodo.ICMP_SO
                ? medirIcmp(host.trim(), timeoutMs)
                : medirTcp(host.trim(), timeoutMs, portaTcp);
    }

    private static Medida medirIcmp(String host, int timeoutMs) {
        Process p = null;
        try {
            p = new ProcessBuilder(comando(host, timeoutMs))
                    .redirectErrorStream(true).start();

            StringBuilder saida = new StringBuilder();
            // O ping do Windows escreve no code page do console, não em UTF-8.
            // Ler com o charset padrão da JVM acerta o acento de "Esgotado",
            // e os números — que é o que interessa — são ASCII de qualquer jeito.
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), Charset.defaultCharset()))) {
                String linha;
                while ((linha = r.readLine()) != null) saida.append(linha).append('\n');
            }

            // Margem sobre o timeout pedido: o processo ainda precisa imprimir
            // e encerrar depois de desistir.
            if (!p.waitFor(timeoutMs + 3000L, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return Medida.perda();
            }

            Matcher m = RTT.matcher(saida);
            if (!m.find()) return Medida.perda();

            boolean menorQue = "<".equals(m.group(1));
            double valor = Double.parseDouble(m.group(2).replace(',', '.'));
            return new Medida(valor, menorQue);

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return Medida.perda();
        } catch (NumberFormatException forenseEstranha) {
            return Medida.perda();
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
    }

    /**
     * Plano B: cronometra um TCP connect. Mede coisa diferente do ICMP — ver o
     * cabeçalho da classe.
     */
    private static Medida medirTcp(String host, int timeoutMs, int portaTcp) {
        int porta = portaTcp > 0 ? portaTcp : 22;
        long t0 = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, porta), timeoutMs);
            // Aqui o relógio é o nosso, com resolução de nanossegundo: não há
            // o teto de 1 ms que o ping do Windows impõe.
            return new Medida((System.nanoTime() - t0) / 1_000_000.0, false);
        } catch (IOException naoRespondeu) {
            return Medida.perda();
        }
    }

    /** Uma única sonda, com o timeout no formato que cada sistema espera. */
    private static List<String> comando(String host, int timeoutMs) {
        List<String> c = new ArrayList<>();
        c.add("ping");
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            c.add("-n"); c.add("1");
            c.add("-w"); c.add(String.valueOf(Math.max(1, timeoutMs)));
        } else {
            c.add("-c"); c.add("1");
            // Em Linux/macOS o -W é em segundos, e zero desligaria a espera.
            c.add("-W"); c.add(String.valueOf(Math.max(1, timeoutMs / 1000)));
        }
        c.add(host);
        return c;
    }

    /** Resolve o nome só para mostrar na tela; não falha a medida. */
    public static String resolver(String host) {
        try {
            return InetAddress.getByName(host).getHostAddress();
        } catch (IOException naoResolveu) {
            return "";
        }
    }
}
