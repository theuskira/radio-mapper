package com.colmeia.radiomapper.ui;

import com.colmeia.radiomapper.model.NetworkPoint;
import com.colmeia.radiomapper.model.Project;
import com.colmeia.radiomapper.model.Radio;
import com.colmeia.radiomapper.ping.PingAlvo;
import com.colmeia.radiomapper.ping.PingMonitor;
import com.colmeia.radiomapper.ping.PingSerie;
import com.colmeia.radiomapper.ping.Pinger;
import com.colmeia.radiomapper.util.Log;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Window;
import javafx.util.Duration;

import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Liga e desliga o ping de cada alvo e mostra o que está sendo medido.
 *
 * <h3>Janela solta</h3>
 * Abre em {@link Modality#NONE}, como a simulação de alcance: o ping é coisa
 * que se deixa rodando enquanto se mexe no mapa. Uma janela modal obrigaria a
 * escolher entre medir e trabalhar.
 *
 * <h3>Fechar não para o ping</h3>
 * De propósito. O monitor é do programa, não da janela — quem ligou um alvo
 * para acompanhar a madrugada não quer que um clique no X apague a série. Para
 * parar existem os botões, e o rodapé avisa quantos continuam rodando.
 *
 * <h3>Atualização por relógio, não por amostra</h3>
 * Dez alvos a cada segundo dariam dez repinturas por segundo, cada uma
 * recalculando média e jitter. Em vez disso, um {@link Timeline} repinta a
 * cada meio segundo o que mudou. O olho não percebe a diferença e a UI não
 * engasga.
 */
public final class PingMonitorDialog {

    private PingMonitorDialog() {}

    private static final DateTimeFormatter CARIMBO =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");
    private static final Locale BR = Locale.forLanguageTag("pt-BR");

    public static void show(Window owner, Project project) {
        PingMonitor monitor = PingMonitor.INSTANCE;

        Dialog<ButtonType> dlg = new Dialog<>();
        if (owner != null) dlg.initOwner(owner);
        dlg.initModality(Modality.NONE);
        dlg.setTitle("Monitor de ping");
        dlg.setResizable(true);
        dlg.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);

        // ------------------------------------------------------- tabela de alvos
        TableView<PingSerie> alvos = new TableView<>();
        alvos.setPlaceholder(new Label("Nenhum alvo. Use \"Adicionar rádios\" ou \"Adicionar endereço\"."));
        alvos.setPrefSize(760, 260);
        alvos.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);

        alvos.getColumns().add(col("Alvo", 230, s -> s.alvo.getRotulo()));
        alvos.getColumns().add(col("Origem", 110, s -> s.alvo.origem.getRotulo()));

        TableColumn<PingSerie, String> cEstado = col("Estado", 80,
                s -> monitor.estaRodando(s.alvo.id) ? "medindo" : "parado");
        cEstado.setCellFactory(c -> new TableCell<>() {
            @Override protected void updateItem(String v, boolean vazio) {
                super.updateItem(v, vazio);
                setText(vazio ? null : v);
                setStyle(vazio || v == null ? ""
                        : "medindo".equals(v) ? "-fx-text-fill: #2e7d32; -fx-font-weight: bold;"
                                              : "-fx-text-fill: #777;");
            }
        });
        alvos.getColumns().add(cEstado);

        TableColumn<PingSerie, String> cUltima = col("Última", 85, PingMonitorDialog::ultimaDe);
        cUltima.setCellFactory(c -> new TableCell<>() {
            @Override protected void updateItem(String v, boolean vazio) {
                super.updateItem(v, vazio);
                setText(vazio ? null : v);
                // Perda em vermelho: é o que precisa saltar aos olhos numa
                // tabela com dez alvos rolando.
                setStyle(vazio || v == null ? ""
                        : v.startsWith("perda") ? "-fx-text-fill: #b00020; -fx-font-weight: bold;" : "");
            }
        });
        alvos.getColumns().add(cUltima);

        alvos.getColumns().add(col("Média", 85, s -> ms(s.getMediaMs(), s.isTudoAbaixoDaResolucao())));
        alvos.getColumns().add(col("Mín", 70, s -> ms(s.minMs, s.isTudoAbaixoDaResolucao())));
        alvos.getColumns().add(col("Máx", 70, s -> ms(s.maxMs, false)));
        alvos.getColumns().add(col("Jitter", 70, s -> ms(s.getJitterMs(), false)));

        TableColumn<PingSerie, String> cPerda = col("Perda", 80,
                s -> s.totalEnviadas == 0 ? "—"
                        : String.format(BR, "%.1f%%", s.getPerdaPct()));
        cPerda.setCellFactory(c -> new TableCell<>() {
            @Override protected void updateItem(String v, boolean vazio) {
                super.updateItem(v, vazio);
                setText(vazio ? null : v);
                boolean ruim = v != null && !"—".equals(v) && !v.startsWith("0,0");
                setStyle(ruim ? "-fx-text-fill: #b00020; -fx-font-weight: bold;" : "");
            }
        });
        alvos.getColumns().add(cPerda);

        alvos.getColumns().add(col("Amostras", 80, s -> String.valueOf(s.totalEnviadas)));
        alvos.getColumns().add(col("Desde", 140, s -> quando(s.primeiraEm)));

        alvos.setItems(FXCollections.observableArrayList(monitor.series()));

        // --------------------------------------------------- tabela de amostras
        TableView<PingSerie.Amostra> amostras = new TableView<>();
        amostras.setPlaceholder(new Label("Selecione um alvo para ver as medidas."));
        amostras.setPrefSize(340, 260);

        TableColumn<PingSerie.Amostra, String> cQuando = new TableColumn<>("Data e hora");
        cQuando.setPrefWidth(170);
        cQuando.setCellValueFactory(d -> new SimpleStringProperty(quando(d.getValue().em)));
        amostras.getColumns().add(cQuando);

        TableColumn<PingSerie.Amostra, String> cValor = new TableColumn<>("Latência");
        cValor.setPrefWidth(110);
        cValor.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().getTexto()));
        cValor.setCellFactory(c -> new TableCell<>() {
            @Override protected void updateItem(String v, boolean vazio) {
                super.updateItem(v, vazio);
                setText(vazio ? null : v);
                setStyle(vazio || v == null ? ""
                        : "perda".equals(v) ? "-fx-text-fill: #b00020; -fx-font-weight: bold;" : "");
            }
        });
        amostras.getColumns().add(cValor);

        // ------------------------------------------------------------- controles
        Spinner<Integer> intervalo = new Spinner<>(
                PingMonitor.MIN_INTERVALO_SEG, PingMonitor.MAX_INTERVALO_SEG,
                PingMonitor.DEF_INTERVALO_SEG);
        intervalo.setPrefWidth(80);
        intervalo.setEditable(true);

        Button bRadios = new Button("Adicionar rádios...");
        Button bEndereco = new Button("Adicionar endereço...");
        Button bIniciar = new Button("Iniciar");
        Button bParar = new Button("Parar");
        Button bTodos = new Button("Iniciar todos");
        Button bNenhum = new Button("Parar todos");
        Button bRemover = new Button("Remover");
        Button bCsv = new Button("Exportar CSV...");
        Button bLimpar = new Button("Limpar série");

        Runnable recarregar = () -> {
            List<PingSerie> sel = new ArrayList<>(alvos.getSelectionModel().getSelectedItems());
            alvos.setItems(FXCollections.observableArrayList(monitor.series()));
            for (PingSerie s : sel) alvos.getSelectionModel().select(s);
        };

        bRadios.setOnAction(e -> {
            List<PingAlvo> novos = escolherRadios(dlg.getDialogPane().getScene().getWindow(), project);
            for (PingAlvo a : novos) monitor.adicionar(a);
            recarregar.run();
        });

        bEndereco.setOnAction(e -> {
            TextInputDialog td = new TextInputDialog();
            td.initOwner(dlg.getDialogPane().getScene().getWindow());
            td.setTitle("Adicionar endereço");
            td.setHeaderText("IP ou nome do host");
            td.setContentText("Endereço:");
            td.showAndWait().ifPresent(texto -> {
                // Vários de uma vez: colar uma lista é o caso comum.
                for (String parte : texto.split("[;,\\s]+")) {
                    if (!parte.isBlank()) monitor.adicionar(PingAlvo.manual(parte.trim(), parte.trim()));
                }
                recarregar.run();
            });
        });

        bIniciar.setOnAction(e -> {
            for (PingSerie s : alvos.getSelectionModel().getSelectedItems()) {
                monitor.iniciar(s.alvo.id, intervalo.getValue());
            }
            alvos.refresh();
        });

        bParar.setOnAction(e -> {
            for (PingSerie s : alvos.getSelectionModel().getSelectedItems()) {
                monitor.parar(s.alvo.id);
            }
            alvos.refresh();
        });

        bTodos.setOnAction(e -> { monitor.iniciarTodos(intervalo.getValue()); alvos.refresh(); });
        bNenhum.setOnAction(e -> { monitor.pararTodos(); alvos.refresh(); });

        bRemover.setOnAction(e -> {
            List<PingSerie> sel = new ArrayList<>(alvos.getSelectionModel().getSelectedItems());
            if (sel.isEmpty()) return;
            Alert a = new Alert(Alert.AlertType.CONFIRMATION,
                    "Remover " + sel.size() + " alvo(s)? As medidas já gravadas vão junto.",
                    ButtonType.OK, ButtonType.CANCEL);
            a.initOwner(dlg.getDialogPane().getScene().getWindow());
            a.setHeaderText(null);
            if (a.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
            for (PingSerie s : sel) monitor.remover(s.alvo.id);
            recarregar.run();
            amostras.setItems(FXCollections.observableArrayList());
        });

        bLimpar.setOnAction(e -> {
            for (PingSerie s : alvos.getSelectionModel().getSelectedItems()) s.limpar();
            monitor.flush();
            alvos.refresh();
            amostras.setItems(FXCollections.observableArrayList());
        });

        bCsv.setOnAction(e -> {
            PingSerie s = alvos.getSelectionModel().getSelectedItem();
            if (s == null) return;
            FileChooser fc = new FileChooser();
            fc.setTitle("Exportar medidas");
            fc.setInitialFileName("ping-" + s.alvo.host.replaceAll("[^A-Za-z0-9._-]", "_") + ".csv");
            fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("CSV", "*.csv"));
            File destino = fc.showSaveDialog(dlg.getDialogPane().getScene().getWindow());
            if (destino == null) return;
            try {
                monitor.exportarCsv(s, destino);
            } catch (IOException ex) {
                Log.warn("Falha exportando CSV: %s", ex.toString());
                Alert a = new Alert(Alert.AlertType.ERROR, "Não deu para gravar: " + ex.getMessage());
                a.initOwner(dlg.getDialogPane().getScene().getWindow());
                a.setHeaderText(null);
                a.showAndWait();
            }
        });

        // ------------------------------------------------------------- montagem
        HBox barra1 = new HBox(6, bRadios, bEndereco, new Separator(javafx.geometry.Orientation.VERTICAL),
                new Label("Intervalo (s):"), intervalo,
                bIniciar, bParar, bTodos, bNenhum);
        barra1.setPadding(new Insets(0, 0, 6, 0));

        HBox barra2 = new HBox(6, bRemover, bLimpar, bCsv);
        barra2.setPadding(new Insets(6, 0, 0, 0));

        SplitPane divisor = new SplitPane(alvos, amostras);
        divisor.setDividerPositions(0.68);
        VBox.setVgrow(divisor, Priority.ALWAYS);

        Label rodape = new Label();
        rodape.setStyle("-fx-text-fill: #666; -fx-font-size: 11;");
        rodape.setWrapText(true);

        VBox raiz = new VBox(barra1, divisor, barra2, rodape);
        raiz.setPadding(new Insets(10));
        dlg.getDialogPane().setContent(raiz);

        // --------------------------------------------------------- vida da tela
        final PingSerie[] selecionada = { null };
        final int[] contagem = { -1 };

        Runnable repintar = () -> {
            alvos.refresh();

            PingSerie s = alvos.getSelectionModel().getSelectedItem();
            if (s != selecionada[0]) {
                selecionada[0] = s;
                contagem[0] = -1;
            }
            if (s != null) {
                List<PingSerie.Amostra> lista = s.snapshotAmostras();
                // Só reconstrói quando chegou amostra nova; senão a seleção e a
                // rolagem do usuário seriam perdidas duas vezes por segundo.
                if (lista.size() != contagem[0]) {
                    contagem[0] = lista.size();
                    lista.sort(Comparator.comparing((PingSerie.Amostra a) ->
                            a.em == null ? java.time.Instant.EPOCH : a.em).reversed());
                    amostras.setItems(FXCollections.observableArrayList(lista));
                }
            }

            int rodando = monitor.quantosRodando();
            rodape.setText(resumo(monitor, rodando));
        };

        Timeline relogio = new Timeline(new KeyFrame(Duration.millis(500), e -> repintar.run()));
        relogio.setCycleCount(Animation.INDEFINITE);
        relogio.play();

        alvos.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> repintar.run());

        dlg.setOnHidden(e -> relogio.stop());
        repintar.run();
        dlg.show();
    }

    // ------------------------------------------------------------------ apoio

    /** Lista os rádios do projeto para escolher quais entram no monitor. */
    private static List<PingAlvo> escolherRadios(Window owner, Project project) {
        List<PingAlvo> escolhidos = new ArrayList<>();
        if (project == null) return escolhidos;

        record Item(String rotulo, PingAlvo alvo) {
            @Override public String toString() { return rotulo; }
        }

        List<Item> itens = new ArrayList<>();
        for (NetworkPoint p : project.getPoints()) {
            for (Radio r : p.getRadios()) {
                if (r.getHost() == null || r.getHost().isBlank()) continue;
                String nome = (r.getName() == null || r.getName().isBlank()) ? r.getHost() : r.getName();
                itens.add(new Item(p.getName() + " · " + nome + "  (" + r.getHost() + ")",
                        PingAlvo.deRadio(r.getId(), nome, r.getHost(), r.getSshPort())));
            }
        }
        if (itens.isEmpty()) {
            Alert a = new Alert(Alert.AlertType.INFORMATION,
                    "Nenhum rádio do projeto tem host preenchido.");
            a.initOwner(owner);
            a.setHeaderText(null);
            a.showAndWait();
            return escolhidos;
        }

        ListView<Item> lista = new ListView<>(FXCollections.observableArrayList(itens));
        lista.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        lista.setPrefSize(460, 320);

        Dialog<ButtonType> d = new Dialog<>();
        d.initOwner(owner);
        d.setTitle("Adicionar rádios");
        d.setHeaderText("Segure Ctrl para marcar vários.");
        d.getDialogPane().setContent(lista);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        if (d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) {
            for (Item i : lista.getSelectionModel().getSelectedItems()) escolhidos.add(i.alvo());
        }
        return escolhidos;
    }

    private static String resumo(PingMonitor monitor, int rodando) {
        StringBuilder sb = new StringBuilder();
        sb.append(rodando == 0 ? "Nenhum alvo medindo."
                : rodando + (rodando == 1 ? " alvo medindo." : " alvos medindo."));
        sb.append("  Fechar esta janela não para o ping.");
        sb.append("  Método: ").append(Pinger.metodoDisponivel().getRotulo()).append('.');
        if (Pinger.metodoDisponivel() == Pinger.Metodo.ICMP_SO) {
            sb.append("  O ping do Windows não mede abaixo de 1 ms: valores com \"<\" são teto, não medida.");
        }
        sb.append("  Medidas em ").append(monitor.arquivo());
        return sb.toString();
    }

    private static String ultimaDe(PingSerie s) {
        List<PingSerie.Amostra> a = s.snapshotAmostras();
        return a.isEmpty() ? "—" : a.get(a.size() - 1).getTexto();
    }

    private static String ms(double v, boolean teto) {
        if (Double.isNaN(v)) return "—";
        return (teto ? "<" : "") + String.format(BR, v < 10 ? "%.1f" : "%.0f", v) + " ms";
    }

    private static String quando(java.time.Instant i) {
        return i == null ? "—" : CARIMBO.format(LocalDateTime.ofInstant(i, ZoneId.systemDefault()));
    }

    private static TableColumn<PingSerie, String> col(String titulo, int largura,
                                                      java.util.function.Function<PingSerie, String> f) {
        TableColumn<PingSerie, String> c = new TableColumn<>(titulo);
        c.setPrefWidth(largura);
        c.setCellValueFactory(d -> new SimpleStringProperty(f.apply(d.getValue())));
        return c;
    }
}
