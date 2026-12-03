package com.colmeia.radiomapper.ssh;

import com.colmeia.radiomapper.model.Radio;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Gateway residencial de firmware ODM (Shoreline SH-3000WF e parentes), lido
 * por HTTP.
 *
 * <h3>Por que este probe não usa SSH</h3>
 * Os outros {@link RadioProbe} entram por SSH porque Mikrotik e Ubiquiti têm
 * shell. Este equipamento não tem: o que ele oferece é a própria interface web,
 * e as páginas de status já trazem os dados prontos em JSON embutido no HTML —
 * nem é preciso raspar tabela. Por isso este probe mora no pacote {@code ssh}
 * mas fala HTTP: o pacote guarda a <b>interface</b> de sondagem, e o nome dele
 * ficou histórico.
 *
 * <h3>De onde sai cada número</h3>
 * <ul>
 *   <li>{@code /wlstatbl.html&id=1} — a tabela de clientes associados. Traz, por
 *       estação: MAC, RSSI em dBm, SNR, taxa de transmissão em Mbps e contadores
 *       de pacotes. Vem tudo num array {@code "AssDe"}, com os campos nomeados no
 *       padrão TR-098 ({@code InternetGatewayDevice.LANDevice.1.WLANConfiguration.N.AssociatedDevice.M.})
 *       e as extensões de fabricante com prefixo {@code X_}.</li>
 *   <li>{@code /status_lan.html} — a tabela de hosts DHCP, array {@code "LanDHCP"}.
 *       Serve só para dar <b>nome e IP</b> à estação, casando pelo MAC. Se a
 *       leitura falhar, as estações voltam sem nome em vez de a sondagem inteira
 *       falhar: o sinal é o que importa, o nome é enfeite.</li>
 * </ul>
 *
 * <h3>O &amp;id= não é erro de digitação</h3>
 * A própria interface do aparelho monta a URL com {@code &} no lugar do
 * {@code ?}. O firmware responde a isso e devolve <b>0 bytes</b> se trocarmos
 * para {@code ?id=}. O parâmetro também não filtra nada: a resposta traz as
 * estações de todos os rádios (2,4 GHz e 5 GHz) de qualquer jeito.
 *
 * <h3>O que NÃO dá para preencher</h3>
 * O aparelho conta <b>pacotes</b> ({@code txpk}/{@code rxpk}), não bytes. Como
 * {@link NeighborInfo} usa os contadores de bytes para calcular vazão entre duas
 * amostras, enfiar pacote nesse campo daria um número de throughput inventado —
 * então eles vão zerados de propósito. Pelo mesmo motivo {@code rxMbps} é zero:
 * o firmware só informa a taxa de um lado.
 *
 * <h3>Autenticação: as duas páginas não são iguais nisso</h3>
 * Nenhuma credencial é enviada, e para a tabela de clientes isso basta —
 * {@code wlstatbl.html} responde com os dados <b>sem login</b>. Medido: ela
 * continuou entregando as estações depois que a sessão do navegador já havia
 * expirado, enquanto {@code status_lan.html} passou a devolver a tela de login
 * no mesmo instante. Ou seja, o nome vindo do DHCP só aparece enquanto houver
 * sessão aberta na interface web a partir desta máquina; o sinal aparece sempre.
 *
 * <p>A recusa não vem como 401 nem 404: o firmware responde <b>HTTP 200</b> com
 * um corpo curto que manda o navegador para {@code login.html}. Engolir isso
 * como "nenhuma estação" seria o pior erro possível aqui — um AP cheio de
 * clientes apareceria como vazio. Por isso {@link #pedeLogin} reconhece esse
 * corpo e a sondagem falha com mensagem clara.
 */
public class ShorelineHttpProbe implements RadioProbe {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Tempo de paciência com o aparelho; ele responde em dezenas de ms numa LAN. */
    private static final Duration TIMEOUT = Duration.ofSeconds(8);

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Override
    public List<NeighborInfo> probe(Radio radio) throws IOException {
        String base = baseUrl(radio);

        List<NeighborInfo> estacoes = parseAssociados(get(base + "/wlstatbl.html&id=1"));
        if (estacoes.isEmpty()) return estacoes;

        // O nome é opcional: se a tabela DHCP não vier, as estações ficam sem ele.
        Map<String, String[]> dhcp;
        try {
            dhcp = parseLeases(get(base + "/status_lan.html"));
        } catch (IOException naoVeio) {
            return estacoes;
        }
        if (dhcp.isEmpty()) return estacoes;

        List<NeighborInfo> comNome = new ArrayList<>(estacoes.size());
        for (NeighborInfo e : estacoes) {
            String[] nomeIp = dhcp.get(e.mac);
            if (nomeIp == null) {
                comNome.add(e);
            } else {
                comNome.add(new NeighborInfo(e.mac, e.signalDbm, e.txMbps, e.rxMbps,
                        e.txBytes, e.rxBytes, nomeIp[0], nomeIp[1]));
            }
        }
        return comNome;
    }

    /**
     * O host pode vir com porta ({@code 192.168.0.1:8080}); sem ela assume-se 80.
     * A porta de SSH do rádio é ignorada aqui de propósito — não é por ali que
     * este aparelho fala.
     */
    static String baseUrl(Radio radio) {
        String host = radio.getHost() == null ? "" : radio.getHost().trim();
        if (host.startsWith("http://") || host.startsWith("https://")) {
            return host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
        }
        return "http://" + host;
    }

    private static String get(String url) throws IOException {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> resp = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IOException("HTTP " + resp.statusCode() + " em " + url);
            }
            String corpo = resp.body();
            if (pedeLogin(corpo)) {
                throw new IOException("O aparelho pediu login nesta pagina ("
                        + url + "): sessao expirada ou pagina protegida.");
            }
            return corpo;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Sondagem interrompida", e);
        } catch (IllegalArgumentException e) {
            throw new IOException("Endereço inválido: " + url, e);
        }
    }

    /**
     * A resposta é a tela de login disfarçada de 200?
     *
     * <p>O corpo que o firmware devolve é um {@code <script>} com
     * {@code parent.location='login.html'} mais um bloco escondido de texto de
     * enchimento — o próprio comentário dentro dele explica que é para passar
     * de 512 bytes e o IE11 não trocar a página por um 404 genérico. Procuramos
     * o redirecionamento, não o tamanho, que é justamente o que eles inflaram.
     */
    static boolean pedeLogin(String corpo) {
        if (corpo == null) return false;
        return corpo.contains("location='login.html'")
            || corpo.contains("location=\"login.html\"");
    }

    /** As estações associadas, do array {@code "AssDe"} de {@code wlstatbl.html}. */
    static List<NeighborInfo> parseAssociados(String html) {
        List<NeighborInfo> out = new ArrayList<>();
        String json = recortarArray(html, "AssDe");
        if (json == null) return out;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!root.isArray()) return out;
            for (JsonNode n : root) {
                String mac = n.path("AssociatedDeviceMACAddress").asText("");
                if (mac.isBlank()) continue;
                int rssi = (int) Math.round(n.path("X_CUSTOM_WLAN_RSSI").asDouble(0));
                long txMbps = n.path("X_CUSTOM_WLAN_ClientTxRate").asLong(0);
                // txBytes/rxBytes ficam em zero: o aparelho conta pacotes, não bytes.
                out.add(new NeighborInfo(mac, rssi, txMbps, 0L, 0L, 0L, "", ""));
            }
        } catch (IOException malFormado) {
            return out;
        }
        return out;
    }

    /**
     * MAC (minúsculo) para {@code [hostname, ip]}, do array {@code "LanDHCP"} de
     * {@code status_lan.html}.
     *
     * <p>Entram só as concessões <b>ativas</b>: a tabela guarda o histórico inteiro
     * de quem já pegou IP, e um aparelho desligado há semanas continua lá. Usar uma
     * linha velha daria ao MAC um IP que hoje pertence a outro.
     */
    static Map<String, String[]> parseLeases(String html) {
        Map<String, String[]> out = new HashMap<>();
        String json = recortarArray(html, "LanDHCP");
        if (json == null) return out;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!root.isArray()) return out;
            for (JsonNode n : root) {
                String mac = n.path("MACAddress").asText("");
                if (mac.isBlank()) continue;
                if (!"1".equals(n.path("Active").asText(""))) continue;
                out.put(mac.toLowerCase(), new String[]{
                        n.path("HostName").asText(""),
                        n.path("IPAddress").asText("")
                });
            }
        } catch (IOException malFormado) {
            return out;
        }
        return out;
    }

    /**
     * Recorta do HTML o array JSON que vem depois de {@code "chave":}.
     *
     * <p>O firmware não tem endpoint de dados: ele injeta o JSON dentro de um
     * {@code <script>} na página. Então localizamos a chave e contamos colchetes
     * até fechar o array, respeitando o que está dentro de aspas — assim um
     * {@code ]} num nome de host não corta o recorte no meio.
     *
     * @return o texto do array, ou {@code null} se a chave não estiver na página
     *         (interface mudou, veio tela de login, ou o host não é este firmware).
     */
    static String recortarArray(String html, String chave) {
        if (html == null) return null;
        int k = html.indexOf('"' + chave + '"');
        if (k < 0) return null;
        int ini = html.indexOf('[', k);
        if (ini < 0) return null;

        int profundidade = 0;
        boolean emTexto = false;
        boolean escapado = false;
        for (int i = ini; i < html.length(); i++) {
            char c = html.charAt(i);
            if (emTexto) {
                if (escapado)        escapado = false;
                else if (c == '\\')  escapado = true;
                else if (c == '"')   emTexto = false;
                continue;
            }
            if (c == '"')      emTexto = true;
            else if (c == '[') profundidade++;
            else if (c == ']') {
                profundidade--;
                if (profundidade == 0) return html.substring(ini, i + 1);
            }
        }
        return null;
    }
}
