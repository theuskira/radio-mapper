package com.colmeia.radiomapper.ui;

import com.colmeia.radiomapper.geo.ElevationSource;
import com.colmeia.radiomapper.model.NetworkPoint;
import com.colmeia.radiomapper.model.Project;
import com.colmeia.radiomapper.model.Radio;
import com.colmeia.radiomapper.rf.ApsAoAlcance;
import com.colmeia.radiomapper.util.Log;
import javafx.beans.property.SimpleStringProperty;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.Locale;

/**
 * "Daqui, quais APs este dispositivo pega — e com quanto?"
 *
 * <p>A resposta do {@link ApsAoAlcance} posta numa tabela, do melhor sinal para
 * o pior, com <b>os dois sentidos</b>: o que o dispositivo ouve do AP e o que o
 * AP ouve do dispositivo. O segundo costuma ser o lado que quebra — tablet
 * transmite com pouca potência e antena pequena — e mostrar só o primeiro faria
 * um enlace impossível parecer bom.
 *
 * <p>Quem ficou de fora aparece junto, com o motivo. Uma lista de três APs sem
 * dizer que outros sete foram descartados por estarem em outra faixa esconde
 * justamente o que o usuário precisa saber para corrigir o cadastro.
 */
public final class ApsAoAlcanceDialog {

    private ApsAoAlcanceDialog() {}

    public static void show(Radio disp, NetworkPoint onde, Project project,
                            ElevationSource elev, Window owner) {
        if (disp == null || onde == null || project == null) return;

        Dialog<ButtonType> dlg = new Dialog<>();
        if (owner != null) dlg.initOwner(owner);
        dlg.setTitle("APs ao alcance");
        dlg.setHeaderText("O que " + nomeDe(disp) + " ouve de \"" + onde.getName() + "\"");
        dlg.setResizable(true);
        dlg.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);

        Label ficha = new Label(fichaDe(disp));
        ficha.setStyle("-fx-font-size: 11;");
        ficha.setWrapText(true);

        TableView<ApsAoAlcance.Alcancado> tabela = new TableView<>();
        tabela.setPlaceholder(new Label("Calculando..."));
        tabela.setPrefSize(820, 300);

        tabela.getColumns().add(coluna("Ponto · AP", 210,
                a -> a.nome()));
        tabela.getColumns().add(coluna("Frequência", 100,
                a -> num(a.freqApMhz(), 0) + " MHz"
                        + (a.mesmoCanal() ? " =" : "")));
        tabela.getColumns().add(coluna("Distância", 85,
                a -> a.distanciaM() >= 1000 ? num(a.distanciaM() / 1000, 2) + " km"
                                            : num(a.distanciaM(), 0) + " m"));
        tabela.getColumns().add(coluna("Azimute", 70,
                a -> num(a.azimuteDeg(), 0) + "°"));

        TableColumn<ApsAoAlcance.Alcancado, String> sinal = coluna("Recebe do AP", 120,
                a -> Double.isNaN(a.rssiDbm()) ? "—"
                        : num(a.rssiDbm(), 0) + " dBm  " + a.qualidade());
        // A cor é o que faz a tabela ser lida de relance; o texto fica para
        // quem precisa do número.
        sinal.setCellFactory(c -> new TableCell<>() {
            @Override protected void updateItem(String v, boolean vazio) {
                super.updateItem(v, vazio);
                setText(vazio ? null : v);
                if (vazio || getTableRow() == null || getTableRow().getItem() == null) {
                    setStyle("");
                    return;
                }
                double r = getTableRow().getItem().rssiDbm();
                setStyle("-fx-font-weight: bold; -fx-text-fill: " + cor(r) + ";");
            }
        });
        tabela.getColumns().add(sinal);

        tabela.getColumns().add(coluna("AP recebe dele", 120,
                a -> Double.isNaN(a.rssiNoApDbm()) ? "—"
                        : num(a.rssiNoApDbm(), 0) + " dBm  "
                          + com.colmeia.radiomapper.rf.LinkBudget.quality(a.rssiNoApDbm())));
        tabela.getColumns().add(coluna("Fresnel", 75,
                a -> Double.isNaN(a.fresnelPct()) ? "—" : num(a.fresnelPct(), 0) + "%"));
        tabela.getColumns().add(coluna("Observação", 190, ApsAoAlcanceDialog::observacao));

        TextArea fora = new TextArea();
        fora.setEditable(false);
        fora.setWrapText(true);
        fora.setPrefRowCount(5);
        TitledPane painelFora = new TitledPane("Não entraram na lista", fora);
        painelFora.setExpanded(false);

        Label nota = new Label();
        nota.setWrapText(true);
        nota.setMaxWidth(800);
        nota.setStyle("-fx-text-fill: #666; -fx-font-size: 11;");

        ProgressIndicator girando = new ProgressIndicator();
        girando.setPrefSize(16, 16);
        Label calculando = new Label("Varrendo os APs do projeto e o relevo no caminho...");
        calculando.setStyle("-fx-text-fill: #666; -fx-font-size: 11;");
        HBox espera = new HBox(8, girando, calculando);

        VBox raiz = new VBox(8, ficha, tabela, painelFora, nota, espera);
        raiz.setPadding(new Insets(10));
        VBox.setVgrow(tabela, Priority.ALWAYS);
        dlg.getDialogPane().setContent(raiz);

        // O relevo pode vir de disco ou da rede: fora da thread do JavaFX.
        Task<ApsAoAlcance.Varredura> tarefa = new Task<>() {
            @Override protected ApsAoAlcance.Varredura call() {
                return ApsAoAlcance.varrer(disp, onde, project, elev);
            }
        };
        tarefa.setOnSucceeded(e -> {
            ApsAoAlcance.Varredura v = tarefa.getValue();
            tabela.getItems().setAll(v.aoAlcance());
            tabela.setPlaceholder(new Label("Nenhum AP alcança este ponto."));
            StringBuilder sb = new StringBuilder();
            for (ApsAoAlcance.Descartado d : v.fora()) {
                sb.append(d.nome()).append(" — ").append(d.porque()).append('\n');
            }
            fora.setText(sb.length() == 0 ? "(nenhum)" : sb.toString());
            painelFora.setText("Não entraram na lista (" + v.fora().size() + ")");
            nota.setText(v.nota());
            espera.setVisible(false);
            espera.setManaged(false);
            Log.info("APs ao alcance de %s em \"%s\": %d alcancado(s), %d fora",
                    nomeDe(disp), onde.getName(), v.aoAlcance().size(), v.fora().size());
        });
        tarefa.setOnFailed(e -> {
            Throwable ex = tarefa.getException();
            nota.setText("Falhou: " + (ex == null ? "motivo desconhecido" : ex.getMessage()));
            espera.setVisible(false);
            espera.setManaged(false);
            Log.warn("Varredura de APs falhou: %s", ex == null ? "?" : ex.toString());
        });
        Thread t = new Thread(tarefa, "aps-ao-alcance");
        t.setDaemon(true);
        t.start();

        dlg.showAndWait();
    }

    private static TableColumn<ApsAoAlcance.Alcancado, String> coluna(
            String titulo, double largura,
            java.util.function.Function<ApsAoAlcance.Alcancado, String> valor) {
        TableColumn<ApsAoAlcance.Alcancado, String> c = new TableColumn<>(titulo);
        c.setPrefWidth(largura);
        c.setCellValueFactory(d -> new SimpleStringProperty(valor.apply(d.getValue())));
        return c;
    }

    /** O que mais importa saber sobre aquela linha, em poucas palavras. */
    private static String observacao(ApsAoAlcance.Alcancado a) {
        StringBuilder sb = new StringBuilder();
        if (a.pontoAPonto()) {
            sb.append("AP de ponto a ponto: na prática não aceita cliente avulso");
        }
        if (a.foraDoEixoDeg() > 0) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(String.format(Locale.US, "%.0f° fora do eixo do setor",
                    a.foraDoEixoDeg()));
        }
        if (a.semRelevo()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append("sem relevo no caminho");
        }
        return sb.toString();
    }

    private static String cor(double rssi) {
        if (Double.isNaN(rssi)) return "#666";
        if (rssi >= -65) return "#2e7d32";      // bom ou melhor
        if (rssi >= -75) return "#b26a00";      // aceitável
        return "#b00020";                        // fraco ou inviável
    }

    private static String fichaDe(Radio r) {
        StringBuilder sb = new StringBuilder("Dispositivo: ");
        sb.append(r.getFrequencyMhz() > 0 ? num(r.getFrequencyMhz(), 0) + " MHz"
                                          : "frequência não informada");
        sb.append("  ·  ").append(num(r.getTxPowerDbm(), 0)).append(" dBm");
        sb.append("  ·  antena ").append(num(r.getAntennaGainDbi(), 1)).append(" dBi");
        sb.append(r.getBeamWidthDeg() >= 360 || r.getBeamWidthDeg() <= 0
                ? " (omni)" : " (" + num(r.getBeamWidthDeg(), 0) + "°)");
        sb.append("  ·  ").append(num(r.getAntennaHeightM(), 1)).append(
                r.isAbsoluteAltitude() ? " m de cota" : " m do chão");
        return sb.toString();
    }

    private static String nomeDe(Radio r) {
        String n = r.getName();
        if (n != null && !n.isBlank()) return n;
        return r.getHost() == null || r.getHost().isBlank() ? "o dispositivo" : r.getHost();
    }

    private static String num(double v, int casas) {
        return String.format(Locale.US, "%." + casas + "f", v).replace('.', ',');
    }
}
