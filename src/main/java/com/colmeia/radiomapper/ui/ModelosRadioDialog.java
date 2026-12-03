package com.colmeia.radiomapper.ui;

import com.colmeia.radiomapper.io.CatalogoModelos;
import com.colmeia.radiomapper.model.AltitudeMode;
import com.colmeia.radiomapper.model.ModeloRadio;
import com.colmeia.radiomapper.util.Log;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;

/**
 * Cadastro dos modelos de rádio — a configuração padrão que se repete em toda
 * a frota.
 *
 * <p>Serve para montar uma rede do zero sem redigitar os mesmos números em
 * cada torre: cadastre aqui "Setorial 120° 5,8 GHz" uma vez e, ao adicionar um
 * rádio, escolha o modelo no alto do diálogo do rádio.
 *
 * <p>Edita <b>cópias</b> e só grava no OK: Cancelar não deixa alteração
 * nenhuma no disco, nem a remoção de um modelo.
 */
public final class ModelosRadioDialog {

    private ModelosRadioDialog() {}

    /** @return true se o catálogo foi gravado (houve OK). */
    public static boolean show(Window owner) {
        // Cópias: a edição acontece fora do catálogo e só entra nele no OK.
        ObservableList<ModeloRadio> lista = FXCollections.observableArrayList();
        for (ModeloRadio m : CatalogoModelos.INSTANCE.todos()) {
            ModeloRadio c = m.copia(m.getNome());
            c.setId(m.getId());
            lista.add(c);
        }

        Dialog<ButtonType> dlg = new Dialog<>();
        if (owner != null) dlg.initOwner(owner);
        dlg.setTitle("Modelos de rádio");
        dlg.setHeaderText("Configuração padrão dos rádios, para cadastrar uma rede do zero");
        dlg.setResizable(true);
        dlg.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        // ---- Lista ----
        ListView<ModeloRadio> view = new ListView<>(lista);
        view.setPrefWidth(250);
        view.setPrefHeight(420);
        view.setCellFactory(v -> new ListCell<>() {
            @Override protected void updateItem(ModeloRadio m, boolean vazio) {
                super.updateItem(m, vazio);
                if (vazio || m == null) { setText(null); setGraphic(null); return; }
                Label nome = new Label(m.displayName());
                nome.setStyle("-fx-font-weight: bold;");
                Label res = new Label(m.resumo());
                res.setStyle("-fx-text-fill: #666; -fx-font-size: 11;");
                setText(null);
                setGraphic(new VBox(1, nome, res));
            }
        });

        Button novo = new Button("Novo");
        Button duplicar = new Button("Duplicar");
        Button remover = new Button("Remover");
        novo.setMaxWidth(Double.MAX_VALUE);
        duplicar.setMaxWidth(Double.MAX_VALUE);
        remover.setMaxWidth(Double.MAX_VALUE);
        HBox botoes = new HBox(6, novo, duplicar, remover);
        HBox.setHgrow(novo, Priority.ALWAYS);
        HBox.setHgrow(duplicar, Priority.ALWAYS);
        HBox.setHgrow(remover, Priority.ALWAYS);

        VBox esquerda = new VBox(6, view, botoes);
        VBox.setVgrow(view, Priority.ALWAYS);

        // ---- Formulário ----
        TextField nome = new TextField();
        nome.setPromptText("Setorial 120° 5,8 GHz");
        TextField obs = new TextField();
        obs.setPromptText("marca, modelo de catálogo, onde é usado");

        Spinner<Double> freq = Spinners.decimal(0, 90000, 0, 5);
        Spinner<Double> txPower = Spinners.decimal(-10, 40, 0, 1);
        // Negativo entra: ver Radio.GANHO_MIN_DBI.
        Spinner<Double> gain = Spinners.decimal(
                com.colmeia.radiomapper.model.Radio.GANHO_MIN_DBI,
                com.colmeia.radiomapper.model.Radio.GANHO_MAX_DBI, 0, 0.5);
        Spinner<Double> cableLoss = Spinners.decimal(0, 20, 0, 0.1);

        Spinner<Double> width = Spinners.decimal(0, 360, 0, 0.5);
        Spinner<Double> vWidth = Spinners.decimal(0, 180, 0, 0.5);
        Spinner<Double> tilt = Spinners.decimal(-90, 90, 0, 0.5);
        Spinner<Double> range = Spinners.decimal(0, 100_000, 0, 10);
        Spinner<Double> height = Spinners.decimal(-500, 9000, 0, 1);

        ComboBox<AltitudeMode> altMode = new ComboBox<>();
        altMode.getItems().setAll(AltitudeMode.values());
        altMode.setValue(AltitudeMode.ACIMA_DO_SOLO);
        altMode.setMaxWidth(Double.MAX_VALUE);
        Label heightLabel = new Label("Altura da antena (m):");

        CheckBox autoColor = new CheckBox("Cor automática (segue status do rádio)");
        ColorPicker color = new ColorPicker(Color.DEEPSKYBLUE);
        Slider opacity = new Slider(0, 1, 0.25);
        opacity.setPrefWidth(180);
        Label opacityPct = new Label();

        GridPane g = new GridPane();
        g.setHgap(8); g.setVgap(6); g.setPadding(new Insets(10));
        int r = 0;
        g.add(new Label("Nome:"), 0, r); g.add(nome, 1, r++);
        g.add(new Label("Observação:"), 0, r); g.add(obs, 1, r++);
        g.add(new Separator(), 0, r, 2, 1); r++;
        g.add(new Label("Frequência central (MHz):"), 0, r); g.add(freq, 1, r++);
        g.add(new Label("Potência TX (dBm):"), 0, r); g.add(txPower, 1, r++);
        g.add(new Label("Ganho da antena (dBi):"), 0, r); g.add(gain, 1, r++);
        g.add(new Label("Perda de cabo (dB):"), 0, r); g.add(cableLoss, 1, r++);
        g.add(new Separator(), 0, r, 2, 1); r++;
        g.add(new Label("Abertura horizontal (°):"), 0, r); g.add(width, 1, r++);
        g.add(new Label("Abertura vertical (°):"), 0, r); g.add(vWidth, 1, r++);
        g.add(new Label("Inclinação (°):"), 0, r); g.add(tilt, 1, r++);
        g.add(new Label("Alcance (metros):"), 0, r); g.add(range, 1, r++);
        g.add(new Label("A altura informada é:"), 0, r); g.add(altMode, 1, r++);
        g.add(heightLabel, 0, r); g.add(height, 1, r++);
        g.add(new Separator(), 0, r, 2, 1); r++;
        g.add(new Label("Cor do feixe:"), 0, r); g.add(new HBox(8, color, autoColor), 1, r++);
        g.add(new Label("Opacidade:"), 0, r); g.add(new HBox(8, opacity, opacityPct), 1, r++);

        Label ajuda = new Label(
                "O azimute NÃO entra no modelo: é o único número do feixe que muda em "
                + "cada instalação. Nome, host, MAC, acesso, fabricante e papel na rede "
                + "também ficam de fora — são do equipamento, não do tipo dele.\n"
                + "Salvo em " + CatalogoModelos.INSTANCE.arquivo() + ", fora do projeto: "
                + "vale para qualquer rede, inclusive uma nova em branco.");
        ajuda.setWrapText(true);
        ajuda.setMaxWidth(380);
        ajuda.setStyle("-fx-text-fill: #666; -fx-font-size: 11;");
        g.add(ajuda, 0, r, 2, 1); r++;

        VBox direita = new VBox(g);
        HBox raiz = new HBox(12, esquerda, direita);
        raiz.setPadding(new Insets(8));
        HBox.setHgrow(direita, Priority.ALWAYS);
        dlg.getDialogPane().setContent(raiz);

        // ---- Carregar e gravar o formulário ----
        // O flag impede que o preenchimento programático dispare os listeners
        // e escreva no modelo que acabou de ser selecionado.
        final boolean[] carregando = { false };

        Runnable aplicaModo = () -> {
            boolean abs = altMode.getValue() == AltitudeMode.ABSOLUTA;
            heightLabel.setText(abs ? "Altitude da antena (m):" : "Altura da antena (m):");
            // Mastro não desce abaixo do solo; cota absoluta pode, no litoral.
            Spinners.setRange(height, abs ? -500 : 0, 9000);
        };

        java.util.function.Consumer<ModeloRadio> carregar = m -> {
            carregando[0] = true;
            try {
                boolean tem = m != null;
                g.setDisable(!tem);
                if (!tem) { nome.setText(""); obs.setText(""); return; }
                nome.setText(m.getNome());
                obs.setText(m.getObservacao());
                freq.getValueFactory().setValue(m.getFrequencyMhz());
                txPower.getValueFactory().setValue(m.getTxPowerDbm());
                gain.getValueFactory().setValue(m.getAntennaGainDbi());
                cableLoss.getValueFactory().setValue(m.getCableLossDb());
                width.getValueFactory().setValue(m.getBeamWidthDeg());
                vWidth.getValueFactory().setValue(m.getBeamVerticalWidthDeg());
                tilt.getValueFactory().setValue(m.getBeamTiltDeg());
                range.getValueFactory().setValue(m.getBeamRangeM());
                altMode.setValue(m.getAltitudeMode());
                aplicaModo.run();
                height.getValueFactory().setValue(m.getAntennaHeightM());
                boolean auto = m.getBeamColor().isBlank();
                autoColor.setSelected(auto);
                color.setDisable(auto);
                try {
                    color.setValue(auto ? Color.DEEPSKYBLUE : Color.web(m.getBeamColor()));
                } catch (IllegalArgumentException ex) {
                    color.setValue(Color.DEEPSKYBLUE);
                }
                opacity.setValue(m.getBeamOpacity());
                opacityPct.setText(pct(m.getBeamOpacity()));
            } finally {
                carregando[0] = false;
            }
        };

        java.util.function.Consumer<ModeloRadio> gravarEm = m -> {
            if (m == null) return;
            m.setNome(nome.getText());
            m.setObservacao(obs.getText());
            m.setFrequencyMhz(Spinners.commit(freq, m.getFrequencyMhz()));
            m.setTxPowerDbm(Spinners.commit(txPower, m.getTxPowerDbm()));
            m.setAntennaGainDbi(Spinners.commit(gain, m.getAntennaGainDbi()));
            m.setCableLossDb(Spinners.commit(cableLoss, m.getCableLossDb()));
            m.setBeamWidthDeg(Spinners.commit(width, m.getBeamWidthDeg()));
            m.setBeamVerticalWidthDeg(Spinners.commit(vWidth, m.getBeamVerticalWidthDeg()));
            m.setBeamTiltDeg(Spinners.commit(tilt, m.getBeamTiltDeg()));
            m.setBeamRangeM(Spinners.commit(range, m.getBeamRangeM()));
            // Modo antes do valor: o getter da altura usa o modo para decidir
            // se corta negativo.
            m.setAltitudeMode(altMode.getValue());
            m.setAntennaHeightM(Spinners.commit(height, m.getAntennaHeightM()));
            m.setBeamColor(autoColor.isSelected() ? "" : toHex(color.getValue()));
            m.setBeamOpacity(opacity.getValue());
        };

        view.getSelectionModel().selectedItemProperty().addListener((o, antes, agora) -> {
            if (carregando[0]) return;
            // Troca de seleção é o momento de guardar o que estava na tela: o
            // formulário é um só e vai ser sobrescrito pelo modelo selecionado.
            if (antes != null) gravarEm.accept(antes);
            carregar.accept(agora);
            view.refresh();
        });

        // O nome é escrito ao vivo só para a lista acompanhar a digitação.
        nome.textProperty().addListener((o, a, b) -> {
            ModeloRadio m = view.getSelectionModel().getSelectedItem();
            if (carregando[0] || m == null) return;
            m.setNome(b);
            view.refresh();
        });
        altMode.valueProperty().addListener((o, a, b) -> { if (!carregando[0]) aplicaModo.run(); });
        autoColor.selectedProperty().addListener((o, a, b) -> color.setDisable(b));
        opacity.valueProperty().addListener((o, a, b) -> opacityPct.setText(pct(b.doubleValue())));

        novo.setOnAction(e -> {
            ModeloRadio m = new ModeloRadio();
            m.setNome("Novo modelo");
            lista.add(m);
            view.getSelectionModel().select(m);
            view.scrollTo(m);
            nome.requestFocus();
            nome.selectAll();
        });
        duplicar.setOnAction(e -> {
            ModeloRadio sel = view.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            gravarEm.accept(sel);                       // leva o que está na tela
            ModeloRadio c = sel.copia(sel.displayName() + " (cópia)");
            lista.add(c);
            view.getSelectionModel().select(c);
            view.scrollTo(c);
        });
        remover.setOnAction(e -> {
            ModeloRadio sel = view.getSelectionModel().getSelectedItem();
            if (sel == null) return;
            int i = lista.indexOf(sel);
            // Sem confirmação: nada foi gravado ainda, e Cancelar devolve tudo.
            carregando[0] = true;
            try { lista.remove(sel); } finally { carregando[0] = false; }
            if (!lista.isEmpty()) {
                view.getSelectionModel().select(Math.min(i, lista.size() - 1));
            } else {
                carregar.accept(null);
            }
        });

        Runnable estadoBotoes = () -> {
            boolean tem = view.getSelectionModel().getSelectedItem() != null;
            duplicar.setDisable(!tem);
            remover.setDisable(!tem);
        };
        view.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> estadoBotoes.run());

        if (!lista.isEmpty()) view.getSelectionModel().selectFirst();
        else carregar.accept(null);
        estadoBotoes.run();

        var resultado = dlg.showAndWait();
        if (resultado.isEmpty() || resultado.get() != ButtonType.OK) return false;

        // Grava o que ainda está na tela antes de fechar: o usuário pode ter
        // digitado no último campo e clicado direto em OK.
        gravarEm.accept(view.getSelectionModel().getSelectedItem());

        List<ModeloRadio> finais = new ArrayList<>(lista);
        CatalogoModelos.INSTANCE.substituir(finais);
        Log.info("Modelos de radio: %d cadastrado(s)", finais.size());
        return true;
    }

    private static String toHex(Color c) {
        if (c == null) return "";
        int rr = (int) Math.round(c.getRed()   * 255);
        int gg = (int) Math.round(c.getGreen() * 255);
        int bb = (int) Math.round(c.getBlue()  * 255);
        return String.format("#%02x%02x%02x", rr, gg, bb);
    }

    private static String pct(double v) {
        return String.format("%3d%%", (int) Math.round(v * 100));
    }
}
