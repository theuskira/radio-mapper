package com.colmeia.radiomapper.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Locale;
import java.util.UUID;

/**
 * Configuração padrão de um tipo de rádio, para cadastrar uma rede do zero.
 *
 * <p>Numa rede nova quase tudo se repete: a mesma setorial de 120° em todas as
 * torres, a mesma frequência, o mesmo ganho de catálogo, a mesma altura de
 * instalação. O que muda de rádio para rádio é o que identifica <b>aquela</b>
 * unidade — nome, host, MAC — e para onde ela aponta. Este modelo guarda só a
 * primeira parte, e é aplicado num rádio novo para não redigitar o resto.
 *
 * <h3>O que NÃO entra aqui, de propósito</h3>
 * <ul>
 *   <li><b>Azimute</b>: é o único número do feixe que muda em cada instalação —
 *       duas setoriais iguais na mesma torre existem justamente para apontar
 *       para lados diferentes. Vir preenchido faria o mapa mentir.</li>
 *   <li><b>Nome, host, MAC, usuário e senha</b>: identificam o equipamento, não
 *       o tipo dele. (O acesso ficou fora por escolha explícita — se um dia
 *       fizer sentido repetir usuário e porta SSH da frota, é aqui que o campo
 *       entraria.)</li>
 *   <li><b>Fabricante e papel na rede</b>: pertencem ao rádio, não à antena.
 *       Um mesmo setorial serve de AP numa torre e de estação na outra.</li>
 * </ul>
 *
 * <h3>Onde fica salvo</h3>
 * Fora do projeto, em {@code ~/.radio-mapper/modelos-radio.json} — ver
 * {@link com.colmeia.radiomapper.io.CatalogoModelos}. O projeto descreve uma
 * rede; o modelo descreve o equipamento que você usa em todas elas, e precisa
 * existir justamente quando o projeto ainda está em branco.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ModeloRadio {

    private String id = UUID.randomUUID().toString();

    /** Como o modelo aparece na lista. Ex.: "Setorial 120° 5,8 GHz". */
    private String nome = "";

    /** Texto livre: marca, modelo de catálogo, onde é usado. */
    private String observacao = "";

    // ---- RF ----
    private double frequencyMhz = 0;
    private double txPowerDbm = 0;
    private double antennaGainDbi = 0;
    private double cableLossDb = 0;

    // ---- Feixe ----
    private double beamWidthDeg = 0;
    private double beamVerticalWidthDeg = 0;
    private double beamTiltDeg = 0;
    private double beamRangeM = 0;

    /** Altura/cota de instalação típica deste equipamento. */
    private double antennaHeightM = 0;
    private AltitudeMode altitudeMode = AltitudeMode.ACIMA_DO_SOLO;

    /** Hex (#rrggbb) ou vazio para a cor seguir o status do rádio. */
    private String beamColor = "";
    private double beamOpacity = 0.25;

    public ModeloRadio() {}

    public String getId() { return id; }
    public void setId(String v) { this.id = v == null || v.isBlank()
            ? UUID.randomUUID().toString() : v; }

    public String getNome() { return nome == null ? "" : nome; }
    public void setNome(String v) { this.nome = v == null ? "" : v; }

    public String getObservacao() { return observacao == null ? "" : observacao; }
    public void setObservacao(String v) { this.observacao = v == null ? "" : v; }

    public double getFrequencyMhz() { return Math.max(0, frequencyMhz); }
    public void setFrequencyMhz(double v) { this.frequencyMhz = v; }

    public double getTxPowerDbm() { return txPowerDbm; }
    public void setTxPowerDbm(double v) { this.txPowerDbm = v; }

    public double getAntennaGainDbi() { return antennaGainDbi; }
    public void setAntennaGainDbi(double v) { this.antennaGainDbi = v; }

    public double getCableLossDb() { return Math.max(0, cableLossDb); }
    public void setCableLossDb(double v) { this.cableLossDb = v; }

    public double getBeamWidthDeg() { return Math.max(0, Math.min(360, beamWidthDeg)); }
    public void setBeamWidthDeg(double v) { this.beamWidthDeg = v; }

    public double getBeamVerticalWidthDeg() {
        return Math.max(0, Math.min(180, beamVerticalWidthDeg));
    }
    public void setBeamVerticalWidthDeg(double v) { this.beamVerticalWidthDeg = v; }

    public double getBeamTiltDeg() { return Math.max(-90, Math.min(90, beamTiltDeg)); }
    public void setBeamTiltDeg(double v) { this.beamTiltDeg = v; }

    public double getBeamRangeM() { return Math.max(0, beamRangeM); }
    public void setBeamRangeM(double v) { this.beamRangeM = v; }

    /**
     * O número de altura como foi digitado — o significado sai de
     * {@link #getAltitudeMode()}, igual ao rádio.
     */
    public double getAntennaHeightM() {
        return altitudeMode == AltitudeMode.ABSOLUTA ? antennaHeightM
                                                     : Math.max(0, antennaHeightM);
    }
    public void setAntennaHeightM(double v) { this.antennaHeightM = v; }

    public AltitudeMode getAltitudeMode() {
        return altitudeMode == null ? AltitudeMode.ACIMA_DO_SOLO : altitudeMode;
    }
    public void setAltitudeMode(AltitudeMode m) {
        this.altitudeMode = m == null ? AltitudeMode.ACIMA_DO_SOLO : m;
    }

    public String getBeamColor() { return beamColor == null ? "" : beamColor; }
    public void setBeamColor(String v) { this.beamColor = v == null ? "" : v; }

    public double getBeamOpacity() {
        if (beamOpacity < 0) return 0.25;
        return Math.min(beamOpacity, 1.0);
    }
    public void setBeamOpacity(double v) { this.beamOpacity = v; }

    /**
     * Copia a configuração deste modelo para um rádio.
     *
     * <p>Sobrescreve <b>todos</b> os campos que o modelo cobre, inclusive os
     * que já tinham valor: quem escolhe um modelo está dizendo "este rádio é
     * deste tipo". O que o modelo não cobre (nome, host, MAC, acesso,
     * fabricante, papel e o azimute) fica como estava.
     */
    public void aplicarEm(Radio r) {
        if (r == null) return;
        r.setFrequencyMhz(getFrequencyMhz());
        r.setTxPowerDbm(getTxPowerDbm());
        r.setAntennaGainDbi(getAntennaGainDbi());
        r.setCableLossDb(getCableLossDb());
        r.setBeamWidthDeg(getBeamWidthDeg());
        r.setBeamVerticalWidthDeg(getBeamVerticalWidthDeg());
        r.setBeamTiltDeg(getBeamTiltDeg());
        r.setBeamRangeM(getBeamRangeM());
        // Modo antes do valor: o getter da altura usa o modo para decidir se
        // corta negativo.
        r.setAltitudeMode(getAltitudeMode());
        r.setAntennaHeightM(getAntennaHeightM());
        r.setBeamColor(getBeamColor());
        r.setBeamOpacity(getBeamOpacity());
    }

    /** Modelo tirado de um rádio já ajustado no campo. */
    public static ModeloRadio de(Radio r, String nome) {
        ModeloRadio m = new ModeloRadio();
        m.setNome(nome);
        if (r == null) return m;
        m.setFrequencyMhz(r.getFrequencyMhz());
        m.setTxPowerDbm(r.getTxPowerDbm());
        m.setAntennaGainDbi(r.getAntennaGainDbi());
        m.setCableLossDb(r.getCableLossDb());
        m.setBeamWidthDeg(r.getBeamWidthDeg());
        m.setBeamVerticalWidthDeg(r.getBeamVerticalWidthDeg());
        m.setBeamTiltDeg(r.getBeamTiltDeg());
        m.setBeamRangeM(r.getBeamRangeM());
        m.setAltitudeMode(r.getAltitudeMode());
        m.setAntennaHeightM(r.getAntennaHeightM());
        m.setBeamColor(r.getBeamColor());
        m.setBeamOpacity(r.getBeamOpacity());
        return m;
    }

    /** Cópia com id novo, para "Duplicar". */
    public ModeloRadio copia(String nomeNovo) {
        ModeloRadio m = new ModeloRadio();
        m.setNome(nomeNovo);
        m.setObservacao(getObservacao());
        m.setFrequencyMhz(getFrequencyMhz());
        m.setTxPowerDbm(getTxPowerDbm());
        m.setAntennaGainDbi(getAntennaGainDbi());
        m.setCableLossDb(getCableLossDb());
        m.setBeamWidthDeg(getBeamWidthDeg());
        m.setBeamVerticalWidthDeg(getBeamVerticalWidthDeg());
        m.setBeamTiltDeg(getBeamTiltDeg());
        m.setBeamRangeM(getBeamRangeM());
        m.setAltitudeMode(getAltitudeMode());
        m.setAntennaHeightM(getAntennaHeightM());
        m.setBeamColor(getBeamColor());
        m.setBeamOpacity(getBeamOpacity());
        return m;
    }

    /** Nome para quem ainda não nomeou o modelo. */
    @JsonIgnore
    public String displayName() {
        return getNome().isBlank() ? "(sem nome)" : getNome();
    }

    /**
     * Uma linha com o essencial, para a lista não exigir abrir cada modelo:
     * "5800 MHz · 120° · 1,5 km · 30 m".
     */
    @JsonIgnore
    public String resumo() {
        StringBuilder sb = new StringBuilder();
        if (getFrequencyMhz() > 0) sb.append(num(getFrequencyMhz())).append(" MHz");
        if (getBeamWidthDeg() > 0) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(num(getBeamWidthDeg())).append("°");
        }
        if (getBeamRangeM() > 0) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(getBeamRangeM() >= 1000
                    ? num(getBeamRangeM() / 1000) + " km"
                    : num(getBeamRangeM()) + " m");
        }
        if (getAntennaHeightM() != 0) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(num(getAntennaHeightM())).append(
                    getAltitudeMode() == AltitudeMode.ABSOLUTA ? " m (cota)" : " m de altura");
        }
        return sb.length() == 0 ? "(sem valores preenchidos)" : sb.toString();
    }

    /** Sem casas decimais à toa: 120 aparece "120"; 5,5 aparece "5,5". */
    private static String num(double v) {
        String s = String.format(Locale.US, "%.2f", v);
        if (s.contains(".")) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s.replace('.', ',');
    }

    @Override public String toString() { return displayName(); }
}
