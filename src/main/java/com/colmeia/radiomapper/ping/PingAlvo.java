package com.colmeia.radiomapper.ping;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/**
 * Quem está sendo pingado.
 *
 * <h3>Dois tipos de alvo, de propósito</h3>
 * Um alvo pode vir de um rádio do projeto ou ser um IP digitado à mão. O
 * segundo existe porque metade do diagnóstico de um enlace ruim está em pingar
 * o que <b>não</b> é rádio: o gateway, o DNS, o roteador da operadora. Sem
 * isso, o técnico vê "o rádio oscila" sem conseguir separar a rede do rádio.
 *
 * <h3>Por que guarda o host e não só o id do rádio</h3>
 * O alvo que veio de um rádio copia o host no momento em que é criado. Se o
 * cadastro do rádio mudar de IP depois, a série antiga continua sendo o que foi
 * medido <b>daquele</b> endereço — reescrever o host faria o histórico mentir
 * sobre o que estava sendo pingado às 3 da manhã.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class PingAlvo {

    public enum Origem {
        RADIO("rádio do projeto"),
        MANUAL("endereço avulso");

        private final String rotulo;
        Origem(String rotulo) { this.rotulo = rotulo; }
        public String getRotulo() { return rotulo; }
        @Override public String toString() { return rotulo; }
    }

    public String id = UUID.randomUUID().toString();
    public String nome = "";
    public String host = "";
    public Origem origem = Origem.MANUAL;

    /** Qual rádio originou este alvo; vazio quando digitado à mão. */
    public String radioId = "";

    /** Só usada se o ICMP não estiver disponível e a medida cair para TCP. */
    public int portaTcp = 22;

    public PingAlvo() {}

    public static PingAlvo manual(String host, String nome) {
        PingAlvo a = new PingAlvo();
        a.host = host == null ? "" : host.trim();
        a.nome = (nome == null || nome.isBlank()) ? a.host : nome.trim();
        a.origem = Origem.MANUAL;
        return a;
    }

    public static PingAlvo deRadio(String radioId, String nome, String host, int portaTcp) {
        PingAlvo a = new PingAlvo();
        a.radioId = radioId == null ? "" : radioId;
        a.host = host == null ? "" : host.trim();
        a.nome = (nome == null || nome.isBlank()) ? a.host : nome.trim();
        a.origem = Origem.RADIO;
        a.portaTcp = portaTcp > 0 ? portaTcp : 22;
        return a;
    }

    /** Como aparece na tabela: o nome, com o host junto quando diferem. */
    @JsonIgnore
    public String getRotulo() {
        if (host.isBlank()) return nome;
        return nome.equalsIgnoreCase(host) ? host : nome + " (" + host + ")";
    }

    @JsonIgnore
    public boolean isValido() { return !host.isBlank(); }
}
