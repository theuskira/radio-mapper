package com.colmeia.radiomapper.rf;

import com.colmeia.radiomapper.geo.ElevationSource;
import com.colmeia.radiomapper.geo.Mercator;
import com.colmeia.radiomapper.model.NetworkPoint;
import com.colmeia.radiomapper.model.Project;
import com.colmeia.radiomapper.model.Radio;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * De quais APs este dispositivo consegue ouvir sinal, deste lugar — e com
 * quanto.
 *
 * <h3>A pergunta que isto responde</h3>
 * O {@link BeamCoverage} responde a pergunta de um AP ("até onde eu cubro?") e
 * o {@link StationAim} a de uma estação já associada ("como aponto para o
 * MEU ap?"). Falta a pergunta de quem chega num lugar com um equipamento na
 * mão: <i>"daqui, quais APs eu pego, e com que sinal?"</i>. É a pergunta de um
 * tablet, de um rádio de veículo, de um cliente novo que se quer atender — e
 * ela não é sobre um enlace, é sobre <b>todos</b> os candidatos de uma vez.
 *
 * <h3>Como cada candidato é julgado</h3>
 * Para cada rádio com papel de AP no projeto:
 *
 * <ol>
 *   <li><b>Faixa.</b> Um tablet em 2,4 GHz não ouve um setor em 5,8 GHz, por
 *       mais perto que esteja. O {@link LinkBudget} sozinho não sabe disso — ele
 *       usa a frequência de uma das pontas e calcula o percurso. Aqui a
 *       incompatibilidade de faixa é motivo de descarte, e é o primeiro
 *       filtro.</li>
 *   <li><b>Terreno.</b> Mesma convenção da varredura de cobertura: morro na
 *       frente encerra o assunto. Sem relevo carregado o teste não roda e a
 *       nota diz isso.</li>
 *   <li><b>Sinal.</b> {@link LinkBudget#compute} nas duas direções, com a perda
 *       por estar fora do eixo das DUAS antenas: a do AP (o dispositivo pode
 *       estar na borda do setor) e a do próprio dispositivo (que, sendo omni,
 *       não perde nada — mas um cliente direcional mal apontado perde).</li>
 * </ol>
 *
 * <h3>O que isto NÃO é</h3>
 * Vale o mesmo aviso do {@link LinkBudget}: espaço livre, sem difração, sem
 * vegetação, sem chuva e sem piso de ruído, com a antena aproximada pela
 * abertura de meia potência. Num pátio de mina com visada limpa a conta é boa;
 * dentro de galpão, entre pilhas de minério ou sob vegetação, ela é
 * <b>otimista</b> — e o quanto, ela não diz. O resultado é um limite superior:
 * onde isto diz que não pega, não pega mesmo.
 *
 * <p>Também não há interferência nem co-canal: dois APs na mesma frequência
 * aparecem como dois bons candidatos, quando na prática um atrapalha o outro.
 */
public final class ApsAoAlcance {

    private ApsAoAlcance() {}

    /** Quantos pontos do terreno olhar entre as duas antenas. */
    private static final int AMOSTRAS = 256;

    /** Raio efetivo da Terra (4/3), o mesmo do perfil e da varredura. */
    private static final double RAIO_EFETIVO_M = 6371000.0 * 4.0 / 3.0;

    /**
     * Faixas de rádio, para saber quem pode ouvir quem.
     *
     * São as bordas largas de cada banda, não os limites regulatórios de
     * canal: o que interessa aqui é só separar "é a mesma banda" de "não é".
     */
    public enum Faixa {
        MHZ_900("900 MHz", 820, 960),
        GHZ_2_4("2,4 GHz", 2300, 2600),
        GHZ_3_5("3,5 GHz", 3300, 3900),
        GHZ_5("5 GHz", 4900, 5925),
        GHZ_6("6 GHz", 5926, 7125),
        GHZ_11("11 GHz", 10000, 12000),
        GHZ_24("24 GHz", 23000, 26000),
        GHZ_60("60 GHz", 57000, 71000),
        /** Fora das faixas conhecidas: a comparação cai para proximidade. */
        OUTRA("outra", 0, 0);

        private final String rotulo;
        private final double min, max;

        Faixa(String rotulo, double min, double max) {
            this.rotulo = rotulo; this.min = min; this.max = max;
        }

        public String rotulo() { return rotulo; }

        @Override public String toString() { return rotulo; }

        public static Faixa de(double freqMhz) {
            for (Faixa f : values()) {
                if (f != OUTRA && freqMhz >= f.min && freqMhz <= f.max) return f;
            }
            return OUTRA;
        }
    }

    /**
     * Quanto duas frequências podem diferir, em MHz, e ainda serem tratadas
     * como a mesma faixa quando nenhuma delas cai numa faixa conhecida.
     */
    private static final double TOLERANCIA_OUTRA_MHZ = 100;

    /** Duas pontas se ouvem? */
    public static boolean mesmaFaixa(double freqA, double freqB) {
        if (freqA <= 0 || freqB <= 0) return true;      // sem dado: não dá para excluir
        Faixa fa = Faixa.de(freqA), fb = Faixa.de(freqB);
        if (fa == Faixa.OUTRA || fb == Faixa.OUTRA) {
            return Math.abs(freqA - freqB) <= TOLERANCIA_OUTRA_MHZ;
        }
        return fa == fb;
    }

    /**
     * Um AP que o dispositivo alcança.
     *
     * @param rssiDbm      o que o DISPOSITIVO recebe do AP — é o sinal que
     *                     aparece na tela do tablet
     * @param rssiNoApDbm  o que o AP recebe do dispositivo. Costuma ser o lado
     *                     ruim: tablet transmite com pouca potência e antena
     *                     pequena, então o enlace quebra na subida antes de
     *                     quebrar na descida
     * @param fresnelPct   pior cobertura da 1ª zona de Fresnel no caminho, em %
     *                     (NaN sem relevo ou sem frequência)
     * @param foraDoEixoDeg quanto o dispositivo está fora do eixo do setor do AP
     */
    public record Alcancado(Radio ap, NetworkPoint ondeAp, String nome,
                            double distanciaM, double azimuteDeg, double inclinacaoDeg,
                            double rssiDbm, double rssiNoApDbm,
                            double fresnelPct, boolean semRelevo,
                            double freqApMhz, Faixa faixa, boolean mesmoCanal,
                            double foraDoEixoDeg, boolean pontoAPonto) {

        /** "bom", "aceitável", "fraco"... — as mesmas palavras do perfil. */
        public String qualidade() { return LinkBudget.quality(rssiDbm); }
    }

    /** Um AP que ficou de fora, e por quê. O motivo importa tanto quanto a lista. */
    public record Descartado(String nome, String porque) {}

    /**
     * @param aoAlcance do melhor sinal para o pior
     * @param nota      o que o usuário precisa saber para ler a lista certo
     */
    public record Varredura(List<Alcancado> aoAlcance, List<Descartado> fora, String nota) {
        public boolean vazia() { return aoAlcance.isEmpty(); }
    }

    /**
     * Varre o projeto atrás de APs que este dispositivo ouça daqui.
     *
     * @param disp o dispositivo (tablet, rádio de veículo, cliente novo), com
     *             frequência, potência, ganho e altura já preenchidos
     * @param onde o ponto onde ele está
     * @param elev relevo; sem ele não há teste de visada nem Fresnel, e a nota
     *             avisa que a lista está otimista
     */
    public static Varredura varrer(Radio disp, NetworkPoint onde, Project project,
                                   ElevationSource elev) {
        List<Alcancado> achados = new ArrayList<>();
        List<Descartado> fora = new ArrayList<>();

        if (disp == null || onde == null || project == null) {
            return new Varredura(achados, fora, "Sem dispositivo ou sem ponto.");
        }
        if (disp.getFrequencyMhz() <= 0) {
            fora.add(new Descartado("(todos)",
                    "o dispositivo está sem frequência: não dá para saber que "
                    + "faixa ele escuta"));
        }
        if (disp.getTxPowerDbm() == 0) {
            fora.add(new Descartado("(subida)",
                    "o dispositivo está sem potência de transmissão: o sinal que "
                    + "o AP receberia dele não foi calculado"));
        }

        boolean algumSemRelevo = false;

        for (NetworkPoint p : project.getPoints()) {
            for (Radio ap : p.getRadios()) {
                if (ap == disp || ap.getId().equals(disp.getId())) continue;
                if (!ap.getRole().isAp()) continue;

                String nome = p.getName() + "  ·  " + nomeDe(ap);

                if (!mesmaFaixa(disp.getFrequencyMhz(), ap.getFrequencyMhz())) {
                    fora.add(new Descartado(nome, String.format(
                            "faixa diferente: %s contra %s",
                            Faixa.de(ap.getFrequencyMhz()).rotulo(),
                            Faixa.de(disp.getFrequencyMhz()).rotulo())));
                    continue;
                }
                if (ap.getFrequencyMhz() <= 0) {
                    fora.add(new Descartado(nome, "AP sem frequência no cadastro"));
                    continue;
                }

                double dx = p.getX() - onde.getX(), dy = p.getY() - onde.getY();
                double distMundo = Math.hypot(dx, dy);
                if (distMundo <= 0) {
                    fora.add(new Descartado(nome, "está no mesmo ponto do mapa"));
                    continue;
                }

                // Metro de chão não é unidade de mundo: em modo mapa o mundo
                // está em metros de Mercator, que esticam com 1/cos(latitude).
                double k = Mercator.groundScaleAt(
                        Mercator.latOfWorldY((onde.getY() + p.getY()) / 2));
                double distM = distMundo * (k <= 0 ? 1 : k);
                double mundoPorM = k <= 0 ? 1 : 1 / k;

                // Azimute compass: 0 = norte, crescendo para leste.
                double azimute = (Math.toDegrees(
                        Math.atan2(dx / distMundo, -dy / distMundo)) + 360) % 360;

                // ---- terreno entre as duas antenas ----
                double[] d = new double[AMOSTRAS];
                double[] solo = new double[AMOSTRAS];
                int semDado = 0;
                for (int i = 0; i < AMOSTRAS; i++) {
                    double dm = distM * i / (double) (AMOSTRAS - 1);
                    Double h = elev == null ? null
                            : elev.elevationAt(onde.getX() + dx / distMundo * dm * mundoPorM,
                                               onde.getY() + dy / distMundo * dm * mundoPorM);
                    d[i] = dm;
                    solo[i] = h == null ? Double.NaN : h;
                    if (h == null) semDado++;
                }
                boolean semRelevo = semDado == AMOSTRAS;
                algumSemRelevo |= semRelevo;

                double baseDisp = semRelevo ? 0 : maisProximoValido(solo, 0);
                double baseAp = semRelevo ? 0 : maisProximoValido(solo, AMOSTRAS - 1);
                double topoDisp = disp.antennaTopM(baseDisp);
                double topoAp = ap.antennaTopM(baseAp);

                if (!semRelevo) {
                    double sobra = folgaDaVisada(d, solo, distM, topoDisp, topoAp);
                    if (sobra < 0) {
                        fora.add(new Descartado(nome, String.format(
                                "terreno no caminho: falta %.0f m de altura para a visada "
                                + "(%.1f km daqui)", -sobra, distM / 1000)));
                        continue;
                    }
                }

                // ---- ângulos e sinal ----
                double angDispAp = StationAim.anguloAte(topoDisp, topoAp, distM);
                double angApDisp = StationAim.anguloAte(topoAp, topoDisp, distM);
                double foraEixoDisp = desvio(disp.getBeamAzimuthDeg(), azimute,
                                             disp.getBeamWidthDeg());
                double foraEixoAp = desvio(ap.getBeamAzimuthDeg(), (azimute + 180) % 360,
                                           ap.getBeamWidthDeg());

                LinkBudget.Result rb = LinkBudget.compute(disp, ap, distM,
                        angDispAp, angApDisp, foraEixoDisp, foraEixoAp);

                double fresnel = semRelevo ? Double.NaN
                        : StationAim.fresnelPior(d, solo, distM, topoDisp, topoAp,
                                                 ap.getFrequencyMhz());

                boolean mesmoCanal = Math.abs(disp.getFrequencyMhz()
                        - ap.getFrequencyMhz()) < 1e-9 && disp.getFrequencyMhz() > 0;

                achados.add(new Alcancado(ap, p, nome, distM,
                        arredondar(azimute, 1), arredondar(angDispAp, 1),
                        rb.rssiBtoA(), rb.rssiAtoB(), fresnel, semRelevo,
                        ap.getFrequencyMhz(), Faixa.de(ap.getFrequencyMhz()), mesmoCanal,
                        arredondar(foraEixoAp, 1), ap.getRole().isPointToPoint()));
            }
        }

        // Do melhor sinal para o pior: é a ordem em que a pergunta é feita.
        achados.sort(Comparator.comparingDouble(
                (Alcancado a) -> Double.isNaN(a.rssiDbm()) ? -999 : a.rssiDbm()).reversed());

        return new Varredura(achados, fora, nota(disp, achados, algumSemRelevo, elev));
    }

    /**
     * Quanto sobra entre o raio direto e o ponto mais alto do terreno, em
     * metros. Negativo = obstruído, e o módulo é o quanto falta.
     *
     * Visada GEOMÉTRICA, igual à da varredura de cobertura: não exige Fresnel
     * livre. Quem quer o veredito fino olha a coluna de Fresnel.
     */
    private static double folgaDaVisada(double[] d, double[] solo, double S,
                                        double topoA, double topoB) {
        double pior = Double.MAX_VALUE;
        for (int i = 1; i < d.length - 1; i++) {
            if (Double.isNaN(solo[i])) continue;
            double t = d[i] / S;
            // A curvatura da Terra "abaixa" o terreno distante: com raio 4/3,
            // o enlace enxerga um pouco além do horizonte geométrico.
            double raio = topoA * (1 - t) + topoB * t
                        + queda(S) * t - queda(d[i]);
            pior = Math.min(pior, raio - solo[i]);
        }
        return pior == Double.MAX_VALUE ? 0 : pior;
    }

    private static double queda(double d) { return (d * d) / (2 * RAIO_EFETIVO_M); }

    /**
     * Desvio angular entre para onde a antena aponta e para onde está o outro,
     * em graus (0 a 180). Antena omni não tem direção preferencial: devolve 0,
     * senão a parábola do {@link LinkBudget} cobraria perda de uma antena que
     * irradia igual para todo lado.
     */
    private static double desvio(double azimuteAntena, double azimuteAlvo, double abertura) {
        if (abertura <= 0 || abertura >= 360) return 0;
        double diff = Math.abs(((azimuteAlvo - azimuteAntena) % 360 + 540) % 360 - 180);
        return diff;
    }

    private static String nota(Radio disp, List<Alcancado> achados,
                               boolean semRelevo, ElevationSource elev) {
        StringBuilder sb = new StringBuilder();
        if (achados.isEmpty()) {
            sb.append("Nenhum AP alcança este ponto com os dados atuais. ");
        }
        if (elev == null || semRelevo) {
            sb.append("SEM RELEVO em pelo menos um caminho: a visada não foi testada "
                    + "e a lista está otimista — carregue o levantamento ou o GeoTIFF "
                    + "de elevação para o teste valer. ");
        }
        if (disp.getAntennaHeightM() == 0) {
            sb.append("A altura do dispositivo está em 0 m: para um equipamento na "
                    + "mão de alguém, 1,5 m é o valor honesto, e isso muda a visada. ");
        }
        if (disp.getBeamWidthDeg() > 0 && disp.getBeamWidthDeg() < 360) {
            sb.append(String.format(
                    "O dispositivo está cadastrado com antena direcional (%.0f°, "
                    + "apontada para %.0f°): a perda por desalinhamento entrou na "
                    + "conta. Equipamento de mão costuma ser omni — abertura 360. ",
                    disp.getBeamWidthDeg(), disp.getBeamAzimuthDeg()));
        }
        sb.append("Espaço livre e visada geométrica: sem difração, vegetação, chuva, "
                + "piso de ruído nem interferência entre APs do mesmo canal.");
        return sb.toString();
    }

    private static String nomeDe(Radio r) {
        String n = r.getName();
        if (n != null && !n.isBlank()) return n;
        return r.getHost() == null || r.getHost().isBlank() ? "rádio" : r.getHost();
    }

    private static double maisProximoValido(double[] v, int i) {
        for (int k = 0; k < v.length; k++) {
            int a = i - k, b = i + k;
            if (a >= 0 && !Double.isNaN(v[a])) return v[a];
            if (b < v.length && !Double.isNaN(v[b])) return v[b];
        }
        return 0;
    }

    private static double arredondar(double v, int casas) {
        double f = Math.pow(10, casas);
        return Math.round(v * f) / f;
    }
}
