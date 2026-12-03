package com.colmeia.radiomapper.ui;

import com.colmeia.radiomapper.discovery.TopologyBuilder;
import com.colmeia.radiomapper.geo.ElevationChain;
import com.colmeia.radiomapper.geo.GeoTiffReader;
import com.colmeia.radiomapper.geo.TerrainTiles;
import com.colmeia.radiomapper.geo.Mercator;
import com.colmeia.radiomapper.geo.PlyElevation;
import com.colmeia.radiomapper.geo.TileCache;
import com.colmeia.radiomapper.history.RadioHistory;
import com.colmeia.radiomapper.geo.TileSource;
import com.colmeia.radiomapper.io.AutoSaver;
import com.colmeia.radiomapper.io.FotoBlocos;
import com.colmeia.radiomapper.notify.NotificationService;
import com.colmeia.radiomapper.io.ProjectIO;
import com.colmeia.radiomapper.model.ImageLayer;
import com.colmeia.radiomapper.model.ImageOverlay;
import com.colmeia.radiomapper.model.NetworkPoint;
import com.colmeia.radiomapper.model.Project;
import com.colmeia.radiomapper.model.Radio;
import com.colmeia.radiomapper.model.RadioStatus;
import com.colmeia.radiomapper.model.Link;
import com.colmeia.radiomapper.ssh.SshSessionPool;
import com.colmeia.radiomapper.util.Log;
import com.colmeia.radiomapper.util.Settings;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.fxml.FXML;
import javafx.geometry.Point2D;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.io.File;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class MainController {

    @FXML private BorderPane root;
    @FXML private MapPane mapPane;
    @FXML private ListView<NetworkPoint> pointsList;
    @FXML private ListView<Radio> radiosList;
    @FXML private ListView<Radio> allRadiosList;
    @FXML private ListView<com.colmeia.radiomapper.model.Router> routersList;
    @FXML private ComboBox<String> allRadiosSort;
    @FXML private Label allRadiosSummary;
    @FXML private Label statusLabel;
    @FXML private CheckMenuItem autoSyncMenu;
    /**
     * Ãšnico controle de exibição que sobrou no menu: é um MODO de trabalho
     * transitório, não uma preferência. Tipo de mapa, feixes e opções da
     * sobreposição vivem em Ferramentas > Configurações.
     */
    @FXML private CheckMenuItem imageAdjustItem;
    @FXML private javafx.scene.control.Menu imageMenu;
    @FXML private javafx.scene.control.SeparatorMenuItem imageListStart;
    @FXML private javafx.scene.control.SeparatorMenuItem imageListEnd;

    /**
     * Qual imagem as a\u00e7\u00f5es do menu afetam.
     *
     * Com v\u00e1rias sobrepostas, "reencaixar a imagem" e "remover a imagem"
     * deixam de ter um alvo \u00f3bvio. A ativa \u00e9 a \u00faltima
     * carregada, ou a que o usu\u00e1rio arrastou por \u00faltimo \u2014
     * pegar uma imagem no mapa j\u00e1 diz qual \u00e9.
     */
    private String camadaAtivaId;

    /**
     * A janela 3D aberta, para alimenta-la enquanto o alcance e' recalculado.
     *
     * Uma so: abrir uma segunda substitui a referencia, e a antiga simplesmente
     * deixa de receber atualizacao -- continua na tela com o que tinha, que e'
     * melhor do que duas janelas disputando o mesmo desenho.
     */
    private Terrain3DView.Janela janela3D;

    private ImageLayer camadaAtiva() {
        ImageLayer l = project == null ? null : project.imageById(camadaAtivaId);
        if (l != null) return l;
        if (project == null || project.getImages().isEmpty()) return null;
        ImageLayer ultima = project.getImages().get(project.getImages().size() - 1);
        camadaAtivaId = ultima.getId();
        return ultima;
    }

    /** Repinta as camadas e refaz o menu que as lista. */
    private void atualizarCamadas() {
        camadaAtiva();                       // normaliza o id, se ficou orfao
        mapPane.applyLayers(project.getImages(), camadaAtivaId);
        syncImageMenu();
    }
    @FXML private CheckMenuItem sidePanelItem;
    @FXML private javafx.scene.layout.VBox sidePanel;
    @FXML private BeamProfilePane profilePane;

    private boolean fullMap;

    private final ObservableList<NetworkPoint> pointsObs = FXCollections.observableArrayList();
    private final ObservableList<Radio> radiosObs = FXCollections.observableArrayList();
    private final ObservableList<com.colmeia.radiomapper.model.Router> routersObs =
            FXCollections.observableArrayList();
    private final ObservableList<Radio> allRadiosObs = FXCollections.observableArrayList();

    private Project project = new Project();

    // auto-sync
    private final AtomicBoolean syncing = new AtomicBoolean();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "auto-sync");
                t.setDaemon(true);
                return t;
            });
    private ScheduledFuture<?> autoTask;

    private static final DateTimeFormatter HHMMSS = DateTimeFormatter.ofPattern("HH:mm:ss");

    /** Cadeia de altitude: PLY, depois GeoTIFF, depois o relevo global do mapa. */
    private final ElevationChain elevation = new ElevationChain();

    /** Grava o projeto sozinho; ver AutoSaver para como a mudanca e detectada. */
    private final AutoSaver autoSaver = new AutoSaver(
            () -> project,
            name -> setStatus("Salvo automaticamente em " + name
                    + " às " + LocalTime.now().format(HHMMSS) + "."));

    @FXML
    public void initialize() {
        // Projeto inicial ja com o mapa base e a area da ultima sessao. Se
        // houver lastProject, restoreSession() troca este por ele mais adiante.
        project = newProjectWithDefaults();
        mapPane.projectProperty().set(project);
        pointsList.setItems(pointsObs);
        radiosList.setItems(radiosObs);
        radiosList.setCellFactory(lv -> new RadioDoPontoCell());
        routersList.setItems(routersObs);
        // Roteador fora do ar precisa saltar da lista pelo mesmo motivo que um
        // radio: e o que se procura quando algo parou de funcionar.
        routersList.setCellFactory(v -> new ListCell<>() {
            @Override protected void updateItem(com.colmeia.radiomapper.model.Router rt, boolean vazio) {
                super.updateItem(rt, vazio);
                if (vazio || rt == null) { setText(null); setStyle(""); return; }
                setText(rt.displayName() + "  \u00b7  " + rt.getHost()
                        + (rt.getInterfaces().isEmpty() ? ""
                           : "  \u00b7  " + rt.getInterfaces().size() + " interfaces"));
                switch (rt.getStatus()) {
                    case DOWN -> setStyle("-fx-text-fill: white; -fx-background-color: #b00020; -fx-font-weight: bold;");
                    case UP   -> setStyle("-fx-text-fill: #2e7d32;");
                    default   -> setStyle("-fx-text-fill: gray;");
                }
            }
        });

        pointsList.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> {
            radiosObs.setAll(n == null ? List.of() : n.getRadios());
            routersObs.setAll(n == null ? List.of() : n.getRouters());
            mapPane.selectedPointProperty().set(n);
        });

        mapPane.selectedPointProperty().addListener((obs, o, n) -> {
            if (n != null) pointsList.getSelectionModel().select(n);
        });

        // Duplo clique na lista tambem localiza: e o gesto que se espera numa
        // lista de lugares, e evita ter que mirar no botao.
        pointsList.setOnMouseClicked(ev -> {
            if (ev.getClickCount() != 2) return;
            NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
            if (np != null) locatePoint(np);
        });

        // Clique direito nas duas listas: editar, abrir no navegador, estações.
        installRadioMenu(radiosList);
        installRadioMenu(allRadiosList);

        applySidePanelVisibility();

        // O intervalo de auto-sync e o limite de sinal agora moram na tela de
        // configuracoes (Ferramentas > Configuracoes...). Aqui so refletimos o
        // estado atual no menu.
        autoSyncMenu.setSelected(Settings.autoSync());

        // Feixes: o botao do painel flutuante e a fonte da verdade na tela, e
        // ele mesmo grava em Settings. Aqui so alinhamos com o valor salvo.
        mapPane.beamsVisibleProperty().set(Settings.beamsVisible());

        // Lista global de radios: items + sort + cell colorida
        allRadiosList.setItems(allRadiosObs);
        allRadiosList.setCellFactory(lv -> new AllRadiosCell());
        allRadiosSort.getItems().setAll("Nome", "IP/Host", "Status (offline 1º)", "Por ponto");
        allRadiosSort.getSelectionModel().select(0);
        allRadiosSort.valueProperty().addListener((o, a, b) -> refreshAllRadios());

        // duplo clique no item: abre edicao do radio
        allRadiosList.setOnMouseClicked(ev -> {
            if (ev.getClickCount() == 2) {
                Radio r = allRadiosList.getSelectionModel().getSelectedItem();
                if (r != null && editRadio(r, null)) {
                    refreshAllRadios();
                    radiosList.refresh();
                    mapPane.redraw();
                }
            }
        });

        // botao "Tela cheia" e F11: esconde toolbar/painel/status, mostrando so o mapa
        mapPane.setFullScreenAction(this::toggleFullMap);

        // botao direito no ponto: menu de contexto com acoes
        mapPane.setPointContextMenuFactory(this::buildPointContextMenu);

        // Arrastar a torre no perfil e' hipotese; aplicar e' que move o ponto
        // de verdade, com o mesmo caminho de refresh de um arrasto no mapa.
        profilePane.setOnRelocate((ponto, novoX, novoY) -> {
            ponto.setX(novoX);
            ponto.setY(novoY);
            refreshAll();
            mapPane.locate(novoX, novoY);
            // O comentario acima dizia "o mesmo caminho de refresh de um
            // arrasto no mapa", e tinha deixado de ser verdade: o arrasto no
            // mapa passou a limpar o cache, refazer a varredura na posicao
            // nova e remontar o 3D. Sem isto, mover pelo perfil deixava no
            // mapa uma cobertura presa ao lugar antigo -- pior que nao ter,
            // porque parece atual.
            limparCacheDeAlcance();
            reabrir3DemBreve();
            refazerAlcanceDe(ponto);
            setStatus("Ponto \"" + ponto.getName() + "\" movido pela an\u00e1lise do perfil.");
            Log.info("Ponto \"%s\" movido pelo perfil para %.6f, %.6f", ponto.getName(),
                    com.colmeia.radiomapper.geo.Mercator.latOfWorldY(novoY),
                    com.colmeia.radiomapper.geo.Mercator.lonOfWorldX(novoX));
        });

        // As marcas que so o perfil sabe calcular, situadas no mapa: para onde
        // a torre iria, e em que ponto do chao o morro entra na frente.
        profilePane.setMapHints(new BeamProfilePane.MapHints() {
            @Override public void torreEm(NetworkPoint ponto, double wx, double wy) {
                if (Double.isNaN(wx) || Double.isNaN(wy)) mapPane.clearGhostTower(ponto);
                else mapPane.setGhostTower(ponto, wx, wy);
            }
            @Override public void obstrucaoEm(double wx, double wy, double metros) {
                if (metros <= 0 || Double.isNaN(wx)) mapPane.clearObstruction();
                else mapPane.setObstruction(wx, wy, metros);
            }
        });

        // Botao "Ver em 3D" do painel de perfil: e' de la que se esta olhando
        // o enlace quando a duvida sobre o relevo aparece.
        profilePane.setOnOpen3D(this::abrirTerreno3D);

        // Clique na linha do enlace abre o perfil dele. O cursor de mao ja
        // prometia isso; faltava a acao.
        mapPane.setLinkClickAction(link -> {
            Radio a = project.findRadioById(link.getRadioAId()).orElse(null);
            Radio b = project.findRadioById(link.getRadioBId()).orElse(null);
            Radio alvo = a != null ? a : b;
            if (alvo == null) {
                setStatus("Este enlace aponta para um r\u00e1dio que n\u00e3o existe mais.");
                return;
            }
            NetworkPoint np = project.findPointOfRadio(alvo.getId()).orElse(null);
            if (np != null) selectRadioFromMap(np, alvo);
        });

        // Arrastar um ponto muda o caminho do enlace: sem isto o perfil
        // continuava mostrando o trajeto antigo ate ser reaberto.
        mapPane.setOnPointMoved(ponto -> {
            Radio sel = selectedRadio();
            if (sel != null) showProfile(sel);
            limparCacheDeAlcance();
            // O 3D foi montado em volta do ponto ANTIGO: a caixa de terreno, a
            // torre e o feixe saiam de onde ele estava. Trocar so as grades
            // nao resolve — e' preciso refazer a cena, o que se faz reabrindo
            // no mesmo angulo para nao custar a orientacao de quem olhava.
            reabrir3DemBreve();
            refazerAlcanceDe(ponto);
        });

        // botao direito sobre o feixe: editar / ocultar
        mapPane.setBeamContextMenuFactory(this::buildBeamContextMenu);

        // botao esquerdo sobre o feixe: seleciona o radio e abre o perfil
        mapPane.setBeamClickAction(this::selectRadioFromMap);

        // clique no mapa vazio: limpa a selecao e fecha o perfil de baixo
        mapPane.setBackgroundClickAction(() -> {
            radiosList.getSelectionModel().clearSelection();
            allRadiosList.getSelectionModel().clearSelection();
            mapPane.clearSelection();
            hideProfile();
        });

        // Selecao multipla de pontos: so avisa na barra de status quantos estao
        // marcados, para o usuario saber o que um arrasto vai mover.
        mapPane.setOnSelectionChanged(() -> {
            int n = mapPane.selectedPoints().size();
            if (n == 0) setStatus("Pronto.");
            else if (n == 1) setStatus("1 ponto selecionado â€” arraste para mover.");
            else setStatus(n + " pontos selecionados â€” arraste qualquer um para mover todos.");
        });

        // botao direito no mapa vazio: criar ponto aqui, navegar, trocar base
        mapPane.setMapContextMenuFactory(this::buildMapContextMenu);

        // Altitude sob o cursor. A cadeia ja nasce com o relevo global como
        // ultimo recurso; PLY e GeoTIFF entram na frente quando existirem.
        TerrainTiles.INSTANCE.setEnabled(Settings.terrainTilesEnabled());
        elevation.setTerrain(TerrainTiles.INSTANCE);
        mapPane.setElevationSource(elevation);

        // Perfil lateral: aparece ao selecionar um radio com feixe, nas duas
        // listas. So faz sentido com feixe definido, entao some sozinho.
        radiosList.getSelectionModel().selectedItemProperty()
                .addListener((o, a, b) -> showProfile(b));
        // Selecionar na lista geral leva as outras listas junto: a geral
        // mistura radios de todos os pontos, e so o nome do radio nao diz onde
        // ele esta. Sem isto, achar o equipamento na lista significava abrir
        // ponto por ponto ate encontrar.
        allRadiosList.getSelectionModel().selectedItemProperty()
                .addListener((o, a, b) -> {
                    showProfile(b);
                    revelarOndeEsta(b);
                });

        refreshAll();

        // Restaura o último projeto aberto e o estado do auto-sync.
        // Adiado para depois do initialize() para garantir que setStatus/Alert
        // tenham uma Scene válida (mainWindow() depende disso).
        Platform.runLater(() -> {
            restoreSession();
            autoSaver.start();   // depois de restaurar, para nao gravar por cima
        });
    }

    /**
     * Projeto vazio já com o mapa base e a área que o usuário vinha usando.
     * Um projeto carregado do disco traz os seus próprios valores e não passa
     * por aqui â€” o basemap define o sistema de coordenadas dos pontos, então
     * ele pertence ao projeto; isto é só o ponto de partida de um projeto novo.
     */
    private Project newProjectWithDefaults() {
        Project p = new Project();
        p.setBasemap(TileSource.parse(Settings.defaultBasemapName(), TileSource.NONE));
        p.setViewLat(Settings.lastViewLat());
        p.setViewLon(Settings.lastViewLon());
        p.setViewZoom(Settings.lastViewZoom());
        return p;
    }

    /** Carrega lastProject (se ainda existe no disco) e reativa auto-sync. */
    private void restoreSession() {
        String last = Settings.lastProject();
        File candidate = (last == null || last.isBlank()) ? null : new File(last);
        // Sem projeto escolhido, cai no workspace do auto-save: e ele que
        // guarda o trabalho de quem nunca clicou em "Salvar projeto".
        if ((candidate == null || !candidate.isFile())
                && java.nio.file.Files.isRegularFile(AutoSaver.WORKSPACE)) {
            candidate = AutoSaver.WORKSPACE.toFile();
        }

        if (Settings.restoreLastProject() && candidate != null) {
            File f = candidate;
            if (f.isFile()) {
                try {
                    project = ProjectIO.load(f);
                    refreshAll();
                    // Continua gravando onde estava: workspace segue workspace,
                    // arquivo escolhido segue o arquivo escolhido.
                    autoSaver.setTarget(f.toPath().equals(AutoSaver.WORKSPACE) ? null : f);
                    int totalRadios = project.getPoints().stream().mapToInt(p -> p.getRadios().size()).sum();
                    setStatus("Projeto restaurado: " + f.getName());
                    Log.info("Projeto restaurado: %s (%d pontos, %d rádios, %d links)",
                            f.getAbsolutePath(), project.getPoints().size(), totalRadios,
                            project.getLinks().size());
                    // Silencioso: se a imagem sumiu do disco, isso vai para o
                    // log, mas nao recebe o usuario com um erro na abertura.
                    loadProjectImageAsync(false);
                    loadProjectPlyAsync();
                } catch (Exception ex) {
                    Log.warn("Falha ao restaurar %s: %s", f.getAbsolutePath(), ex.getMessage());
                }
            } else {
                Log.info("Projeto anterior não encontrado: %s", last);
            }
        }
        if (Settings.autoSync()) {
            autoSyncMenu.setSelected(true);
            startAuto();
        }
    }

    /**
     * Menu do clique direito no mapa vazio. Recebe a coordenada de mundo
     * clicada, e é por isso que as ações são "aqui" â€” criar ponto, centralizar
     * e aproximar usam o lugar exato onde o cursor estava, não o centro da tela.
     */
    private ContextMenu buildMapContextMenu(Point2D world) {
        ContextMenu menu = new ContextMenu();
        boolean mapMode = project.isMapMode();

        MenuItem novo = new MenuItem("Criar ponto de rede aqui");
        novo.setOnAction(e -> createPointAt(world));

        MenuItem centralizar = new MenuItem("Centralizar aqui");
        centralizar.setOnAction(e -> mapPane.centerOnWorld(world.getX(), world.getY()));

        MenuItem aproximar = new MenuItem("Aproximar aqui");
        aproximar.setOnAction(e -> mapPane.zoomAtWorld(world.getX(), world.getY(), 2.0));

        MenuItem afastar = new MenuItem("Afastar");
        afastar.setOnAction(e -> mapPane.zoomAtWorld(world.getX(), world.getY(), 0.5));

        MenuItem enquadrar = new MenuItem("Enquadrar tudo");
        enquadrar.setOnAction(e -> mapPane.fitToView());

        menu.getItems().addAll(novo, new SeparatorMenuItem(),
                centralizar, aproximar, afastar, enquadrar);

        // Coordenada só existe de verdade em modo mapa; em modo imagem seria
        // um par de pixels, que não serve para colar em GPS nem em chamado.
        if (mapMode) {
            MenuItem copiar = new MenuItem("Copiar coordenadas");
            copiar.setOnAction(e -> {
                String txt = describePosition(world);
                ClipboardContent cc = new ClipboardContent();
                cc.putString(txt);
                Clipboard.getSystemClipboard().setContent(cc);
                setStatus("Coordenadas copiadas: " + txt);
            });
            MenuItem ir = new MenuItem("Ir para coordenadas...");
            ir.setOnAction(e -> onGoToCoords());
            menu.getItems().addAll(new SeparatorMenuItem(), copiar, ir);
        }

        Menu base = new Menu("Mapa base");
        for (TileSource s : TileSource.values()) {
            RadioMenuItem mi = new RadioMenuItem(s.label());
            mi.setSelected(s == project.getBasemap());
            mi.setOnAction(e -> applyBasemap(s));
            base.getItems().add(mi);
        }

        CheckMenuItem feixes = new CheckMenuItem("Feixes das antenas");
        feixes.setSelected(mapPane.beamsVisibleProperty().get());
        feixes.setOnAction(e -> mapPane.beamsVisibleProperty().set(feixes.isSelected()));

        menu.getItems().addAll(new SeparatorMenuItem(), base, feixes);

        // O lobo simulado e' desenhado por cima do feixe e NAO recebe clique
        // (e' mouse-transparent), entao o clique direito sobre ele cai aqui
        // quando o radio nao tem feixe cadastrado embaixo. Sem esta entrada,
        // tirar aquele lobo exigiria achar o item la' no menu "Exibir".
        if (mapPane.hasSimulatedBeams()) {
            int n = mapPane.simulatedBeamCount();
            MenuItem limpar = new MenuItem(n == 1
                    ? "Remover o alcance simulado do mapa"
                    : "Remover os " + n + " alcances simulados do mapa");
            limpar.setOnAction(e -> onClearSimulatedBeams());
            menu.getItems().addAll(new SeparatorMenuItem(), limpar);
        }
        return menu;
    }

    private ContextMenu buildPointContextMenu(NetworkPoint np) {
        ContextMenu menu = new ContextMenu();

        MenuItem details = new MenuItem("Detalhes / rádios...");
        details.setOnAction(e -> PointDetailsDialog.show(np,
                mapPane.getScene().getWindow(),
                () -> { radiosObs.setAll(np.getRadios()); mapPane.redraw(); },
                radio -> editRadio(radio, np),
                project));

        MenuItem coords = new MenuItem("Coordenadas...");
        coords.setOnAction(e -> showPointCoords(np));

        // Atalho de um clique, para o caso comum de so precisar mandar a
        // coordenada para alguem.
        MenuItem copiarCoord = new MenuItem("Copiar coordenadas");
        copiarCoord.setOnAction(e -> copyPointCoords(np));

        MenuItem moveTo = new MenuItem("Mover para coordenadas...");
        moveTo.setOnAction(e -> movePointToCoords(np));

        MenuItem rename = new MenuItem("Renomear ponto...");
        rename.setOnAction(e -> {
            TextInputDialog dlg = new TextInputDialog(np.getName());
            dlg.initOwner(mainWindow());
            dlg.setHeaderText("Novo nome");
            dlg.showAndWait().ifPresent(n -> {
                if (n.isBlank()) return;
                String old = np.getName();
                np.setName(n);
                pointsList.refresh();
                mapPane.redraw();
                Log.info("Ponto renomeado: \"%s\" -> \"%s\"", old, n);
            });
        });

        MenuItem addRadio = new MenuItem("Adicionar rádio...");
        addRadio.setOnAction(e -> {
            Radio r = new Radio();
            if (editRadio(r, np)) {
                np.getRadios().add(r);
                radiosObs.setAll(np.getRadios());
                refreshAllRadios();
                mapPane.redraw();
                Log.info("Rádio adicionado: %s @ %s no ponto \"%s\"",
                        r.getVendor(), r.getHost(), np.getName());
            }
        });

        MenuItem openAll = new MenuItem("Abrir todos no navegador");
        openAll.setOnAction(e -> {
            for (Radio r : np.getRadios()) openRadioInBrowser(r);
        });
        openAll.setDisable(np.getRadios().isEmpty());

        // Submenu "Conectados ao rádio": para cada rádio do ponto, abre um
        // diálogo com a lista de vizinhos retornada pelo próprio rádio.
        Menu connections = new Menu("Conectados ao rádio");
        if (np.getRadios().isEmpty()) {
            MenuItem empty = new MenuItem("(sem rádios neste ponto)");
            empty.setDisable(true);
            connections.getItems().add(empty);
        } else {
            for (Radio r : np.getRadios()) {
                String label = (r.getName() == null || r.getName().isBlank())
                        ? (r.getHost() == null || r.getHost().isBlank() ? "(sem nome)" : r.getHost())
                        : r.getName() + "  ·  " + r.getHost();
                MenuItem mi = new MenuItem(label);
                mi.setOnAction(e -> RadioConnectionsDialog.show(r, project, mainWindow()));
                connections.getItems().add(mi);
            }
        }

        // Submenu "APs ao alcance": a pergunta de quem CHEGA num lugar com um
        // equipamento na mao -- "daqui, o que eu pego?". Vale para qualquer
        // radio do ponto, mas foi feito pensando em dispositivo movel (tablet,
        // radio de veiculo) cadastrado como um ponto onde ele estaria.
        Menu alcance = new Menu("APs ao alcance");
        if (np.getRadios().isEmpty()) {
            MenuItem vazio = new MenuItem("(sem rádios neste ponto)");
            vazio.setDisable(true);
            alcance.getItems().add(vazio);
        } else {
            for (Radio r : np.getRadios()) {
                String label = (r.getName() == null || r.getName().isBlank())
                        ? (r.getHost() == null || r.getHost().isBlank()
                                ? "(sem nome)" : r.getHost())
                        : r.getName();
                MenuItem mi = new MenuItem(label);
                mi.setOnAction(e -> ApsAoAlcanceDialog.show(r, np, project,
                        elevation, mainWindow()));
                alcance.getItems().add(mi);
            }
        }

        MenuItem remove = new MenuItem("Remover ponto");
        remove.setOnAction(e -> {
            project.getPoints().remove(np);
            refreshAll();
            Log.warn("Ponto removido: %s (%d rádios)", np.getName(), np.getRadios().size());
        });

        menu.getItems().addAll(details, new SeparatorMenuItem(),
                coords, copiarCoord, moveTo,
                new SeparatorMenuItem(), rename, addRadio, connections, alcance, openAll,
                new SeparatorMenuItem(), remove);
        return menu;
    }

    private void openRadioInBrowser(Radio r) {
        if (r.getHost() == null || r.getHost().isBlank()) return;
        String scheme = (r.getVendor() == com.colmeia.radiomapper.model.RadioVendor.UBIQUITI_AIROS_6
                      || r.getVendor() == com.colmeia.radiomapper.model.RadioVendor.UBIQUITI_AIROS_8) ? "https" : "http";
        String url = scheme + "://" + r.getHost();
        try {
            java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
            Log.info("Abrindo no navegador: %s", url);
        } catch (Exception ex) {
            Log.warn("Falha ao abrir %s: %s", url, ex.getMessage());
        }
    }

    private void toggleFullMap() {
        fullMap = !fullMap;
        setChromeVisible(!fullMap);
        Log.info("Modo \"só mapa\": %s", fullMap ? "ligado" : "desligado");
    }

    private void setChromeVisible(boolean visible) {
        for (Node n : new Node[]{root.getTop(), root.getRight(), root.getBottom(), root.getLeft()}) {
            if (n == null) continue;
            n.setVisible(visible);
            n.setManaged(visible);
        }
        // Sair do modo "so o mapa" nao pode reabrir o painel lateral de quem
        // o tinha fechado: restaura a escolha do usuario, nao um padrao.
        if (visible) applySidePanelVisibility();
    }

    @FXML private void onToggleSidePanel() {
        Settings.setSidePanelVisible(sidePanelItem.isSelected());
        applySidePanelVisibility();
    }

    private void applySidePanelVisibility() {
        boolean on = Settings.sidePanelVisible();
        if (sidePanelItem != null) sidePanelItem.setSelected(on);
        if (sidePanel == null) return;
        // managed junto com visible: so esconder deixaria o espaco reservado,
        // e o mapa nao ganharia a largura.
        sidePanel.setVisible(on);
        sidePanel.setManaged(on);
    }

    private void refreshAll() {
        pointsObs.setAll(project.getPoints());
        mapPane.projectProperty().set(project);
        // Historico de quedas e por projeto: o do anterior nao vale mais.
        NotificationService.INSTANCE.reset();
        // Projeto carregado/novo pode trazer outro mapa base que o atual.
        mapPane.setBasemap(project.getBasemap());
        atualizarCamadas();
        NetworkPoint sel = pointsList.getSelectionModel().getSelectedItem();
        routersObs.setAll(sel == null ? List.of() : sel.getRouters());
        mapPane.redraw();
        mapPane.refreshSurvey();
        refreshAllRadios();
    }

    private void refreshAllRadios() {
        java.util.List<Radio> all = new java.util.ArrayList<>();
        for (NetworkPoint p : project.getPoints()) all.addAll(p.getRadios());

        java.util.Comparator<Radio> cmp;
        String sel = allRadiosSort == null ? "Nome" : allRadiosSort.getValue();
        if (sel == null) sel = "Nome";
        switch (sel) {
            case "IP/Host" -> cmp = (a, b) -> compareHost(a.getHost(), b.getHost());
            case "Status (offline 1º)" -> cmp = (a, b) -> {
                int sa = statusOrder(a.getStatus()), sb = statusOrder(b.getStatus());
                if (sa != sb) return sa - sb;
                return safe(a.getName()).compareToIgnoreCase(safe(b.getName()));
            };
            case "Por ponto" -> cmp = (a, b) -> {
                String pa = project.findPointOfRadio(a.getId()).map(NetworkPoint::getName).orElse("");
                String pb = project.findPointOfRadio(b.getId()).map(NetworkPoint::getName).orElse("");
                int c = pa.compareToIgnoreCase(pb);
                if (c != 0) return c;
                return safe(a.getName()).compareToIgnoreCase(safe(b.getName()));
            };
            default -> cmp = (a, b) -> safe(a.getName()).compareToIgnoreCase(safe(b.getName()));
        }
        all.sort(cmp);
        allRadiosObs.setAll(all);

        int up = 0, down = 0;
        for (Radio r : all) {
            if (r.getStatus() == RadioStatus.UP) up++;
            else if (r.getStatus() == RadioStatus.DOWN) down++;
        }
        if (allRadiosSummary != null) {
            allRadiosSummary.setText(String.format("(%d total · %d online · %d offline)",
                    all.size(), up, down));
        }
    }

    private static int statusOrder(RadioStatus s) {
        return switch (s) { case DOWN -> 0; case UNKNOWN -> 1; case UP -> 2; };
    }

    private static String safe(String s) { return s == null ? "" : s; }

    /** Ordena IPv4 numericamente; cai pra ordem lexicografica fora desse formato. */
    private static int compareHost(String a, String b) {
        a = safe(a); b = safe(b);
        String[] pa = a.split("\\."), pb = b.split("\\.");
        if (pa.length == 4 && pb.length == 4) {
            try {
                for (int i = 0; i < 4; i++) {
                    int diff = Integer.parseInt(pa[i].trim()) - Integer.parseInt(pb[i].trim());
                    if (diff != 0) return diff;
                }
                return 0;
            } catch (NumberFormatException ignored) {}
        }
        return a.compareToIgnoreCase(b);
    }

    /**
     * Linha da lista "Rádios do ponto": uma caixa de alerta e o nome do rádio.
     *
     * <h3>Por que a caixa fica aqui</h3>
     * Quem decide se um rádio merece alerta está olhando para o ponto — sabe
     * que aquela torre é crítica e que o cliente avulso ao lado não é. Antes
     * essa escolha só existia numa tela separada (Ferramentas ▸ Rádios
     * monitorados), longe do contexto que a justifica, e olhando para a lista
     * do ponto não havia como saber quais rádios iam mandar e-mail.
     *
     * <h3>onAction, e não um ouvinte da propriedade</h3>
     * {@code setSelected} durante a reciclagem da célula dispararia um ouvinte
     * de {@code selectedProperty} e gravaria no rádio errado — o ListView
     * reaproveita a mesma célula para itens diferentes ao rolar. O
     * {@code onAction} só dispara com clique de gente.
     */
    private class RadioDoPontoCell extends ListCell<Radio> {

        private final CheckBox alerta = new CheckBox();
        private final Label texto = new Label();
        private final HBox linha = new HBox(8, alerta, texto);

        RadioDoPontoCell() {
            linha.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            alerta.setTooltip(new Tooltip(
                    "Receber e-mail quando este rádio cair ou voltar"));
            alerta.setOnAction(e -> {
                Radio r = getItem();
                if (r == null) return;
                alternarAlerta(r, alerta.isSelected());
            });
        }

        @Override
        protected void updateItem(Radio r, boolean empty) {
            super.updateItem(r, empty);
            if (empty || r == null) {
                setText(null);
                setGraphic(null);
                return;
            }
            alerta.setSelected(r.isMonitored());
            texto.setText(r.toString());
            // Sem alerta o rádio não some da lista nem muda de cor de status;
            // só fica claro que ele não vai avisar ninguém.
            texto.setStyle(r.isMonitored() ? "" : "-fx-text-fill: #888;");
            setText(null);
            setGraphic(linha);
        }
    }

    /**
     * Liga ou desliga o alerta de um rádio, de qualquer tela.
     *
     * <p>Zera o estado do {@link NotificationService} pelo mesmo motivo que a
     * tela de rádios monitorados: um rádio que sai do alerta e volta depois
     * não pode carregar a contagem de quedas antiga, senão o primeiro
     * resultado ruim dispararia e-mail como se nada tivesse mudado.
     */
    void alternarAlerta(Radio r, boolean ligado) {
        if (r == null) return;
        r.setMonitored(ligado);
        NotificationService.INSTANCE.reset();
        radiosList.refresh();
        String nome = (r.getName() == null || r.getName().isBlank()) ? r.getHost() : r.getName();
        setStatus(ligado ? "Alerta por e-mail ligado para " + nome + "."
                         : "Alerta por e-mail desligado para " + nome + ".");
    }

    /** Linha da lista global: nome + IP + vendor + ponto; offline em vermelho. */
    private class AllRadiosCell extends ListCell<Radio> {
        @Override
        protected void updateItem(Radio r, boolean empty) {
            super.updateItem(r, empty);
            if (empty || r == null) {
                setText(null);
                setStyle("");
                return;
            }
            String point = project.findPointOfRadio(r.getId()).map(NetworkPoint::getName).orElse("â€”");
            String name = (r.getName() == null || r.getName().isBlank()) ? r.getHost() : r.getName();
            setText(String.format("%-15s  %s  ·  %s  ·  [%s]",
                    safe(r.getHost()), name, r.getVendor(), point));
            switch (r.getStatus()) {
                case DOWN -> setStyle("-fx-text-fill: white; -fx-background-color: #b00020; -fx-font-weight: bold;");
                case UP   -> setStyle("-fx-text-fill: #2e7d32;");
                default   -> setStyle("-fx-text-fill: gray;");
            }
        }
    }

    @FXML private void onNewProject() {
        // Guarda o workspace antes: sem isso, comecar um projeto novo apagaria
        // em silencio um trabalho que so existia no auto-save.
        autoSaver.backupWorkspaceBeforeReset();
        autoSaver.setTarget(null);
        project = newProjectWithDefaults();
        mapPane.limparImagens();
        // O levantamento pertencia ao projeto anterior: mante-lo faria o
        // relevo do projeto novo vir de uma area que ele nao conhece.
        plyElevation = null;
        elevation.setPly(null);
        mapPane.setSurveyFootprint(null, null);
        mapPane.clearSimulatedBeams();
        limparCacheDeAlcance();
        refreshAll();
        Settings.setLastProject("");
        setStatus("Novo projeto.");
        Log.info("Novo projeto criado");
    }

    /**
     * Enlaces desenhados a mao, para planejar o que ainda nao existe.
     *
     * O perfil e o link budget nunca precisaram de conexao â€” so de dois
     * radios com coordenada. O que faltava era poder dizer quais sao os dois
     * sem esperar que a descoberta os encontrasse.
     */
    @FXML private void onPlannedLinks() {
        if (PlannedLinkDialog.show(mainWindow(), project, elevation)) {
            refreshAll();
            setStatus("Enlaces planejados atualizados.");
        }
    }

    /**
     * Simula o alcance real do radio selecionado.
     *
     * O alcance do cadastro e so o raio do desenho; aqui ele vem da potencia,
     * das antenas das duas pontas e do relevo. Ver {@link BeamSimDialog}.
     */
    @FXML private void onSimulateBeam() {
        Radio r = selectedRadio();
        if (r == null) {
            // Barra de status passa despercebida quando o clique nao fez
            // nada visivel; aqui o nada precisa ser explicado.
            error("Nenhum r\u00e1dio selecionado",
                    "Escolha um r\u00e1dio na lista \"R\u00e1dios do ponto\" (ou clique "
                    + "no feixe dele no mapa) e use Alcance de novo.");
            return;
        }
        simulateBeamOf(r);
    }

    private void simulateBeamOf(Radio r) {
        NetworkPoint p = project.findPointOfRadio(r.getId()).orElse(null);
        if (p == null) return;
        if (!project.isMapMode()) {
            error("Sem mapa base", "A simula\u00e7\u00e3o de alcance precisa de um mapa base: "
                    + "sem ele as coordenadas dos pontos s\u00e3o pixels da imagem, e n\u00e3o h\u00e1 "
                    + "metro de ch\u00e3o para medir.");
            return;
        }
        // O retrato NAO e tirado aqui. A janela, ao abrir, simula o radio
        // COMO ELE ESTA SALVO e desenha esse lobo -- e isso nao e alteracao
        // de ninguem, e o estado atual. Tirar o retrato antes disso fazia
        // "voltar ao que estava" significar "sem lobo nenhum", e fechar
        // limpava o mapa. O retrato e tirado na primeira simulacao, logo
        // abaixo, que e justamente a do radio salvo.
        idDoRetrato = r.getId();
        retratoAntesDaHipotese = null;

        BeamSimDialog.show(mainWindow(), r, p, project, elevation, project.isMapMode(),
                simCache,
                (radioId, cobertura, comRelevo) -> {
                    mapPane.setSimulatedBeam(radioId, cobertura, comRelevo);
                    // A primeira simulacao e a do radio salvo: e ELA o estado
                    // para o qual um descarte tem de voltar.
                    if (idDoRetrato != null && retratoAntesDaHipotese == null) {
                        retratoAntesDaHipotese = retratar(idDoRetrato);
                    }
                    // O 3D mostra este mesmo alcance: se esta aberto, recebe o
                    // resultado na hora, sem perder o angulo nem o que esta
                    // marcado. Antes era preciso fechar e reabrir a cena.
                    atualizar3D();
                    setStatus(cobertura == null
                            ? "Alcance simulado removido do mapa."
                            : comRelevo
                              ? "Alcance simulado desenhado no mapa, cortado pelo relevo."
                              : "Alcance simulado desenhado \u2014 SEM relevo, s\u00f3 o limite de RF.");
                },
                ligado -> {
                    mapPane.setSimBeamQuality(ligado);
                    setStatus(ligado
                            ? "Alcance colorido por qualidade do sinal."
                            : "Alcance em cor \u00fanica.");
                },
                aplicado -> {
                    // Salvou: o que esta na tela passa a ser o estado bom, e e
                    // ele que um fechamento posterior deve preservar.
                    if (idDoRetrato != null) retratoAntesDaHipotese = retratar(idDoRetrato);
                    atualizar3D();
                    // Tudo que e' desenhado a partir do radio: o feixe no mapa,
                    // a pre-visualizacao de enlace e as listas. Sem isto, quem
                    // aplicava uma altura nova continuava vendo o perfil da
                    // altura antiga ate fechar e reabrir a janela.
                    mapPane.redrawBeams();
                    showProfile(aplicado);
                    radiosList.refresh();
                    refreshAllRadios();
                    setStatus("Par\u00e2metros salvos em "
                            + nomeDoRadio(aplicado) + ".");
                },
                this::hipoteseMudou);
    }

    /**
     * O radio em edicao na janela de alcance, antes de ser salvo.
     *
     * Enquanto ela esta aberta, tudo que desenha a partir deste radio desenha
     * a HIPOTESE: o cone no 3D, a pre-visualizacao de enlace e o lobo no mapa.
     * Sem isto o mapa seguia o ajuste e as outras duas telas continuavam no
     * radio gravado, e as tres discordavam entre si.
     */
    private Radio hipotese;

    /**
     * O que o mapa e o cache mostravam para aquele radio antes da hipotese.
     *
     * Fechar a janela e' descartar: nada entra no projeto sem o botao Salvar.
     * Para o descarte valer tambem no desenho, e preciso ter guardado o que
     * havia antes -- a varredura da hipotese sobrescreve o cache, que e de uma
     * posicao so por radio.
     */
    private record RetratoSim(com.colmeia.radiomapper.rf.BeamCoverage.Cobertura cobertura,
                              boolean comRelevo, String assinatura,
                              com.colmeia.radiomapper.rf.BeamCoverage.Result resultado,
                              com.colmeia.radiomapper.rf.BeamCoverage.Params parametros) {}

    private RetratoSim retratoAntesDaHipotese;

    /** Este radio, ou a hipotese aberta sobre ele. */
    private Radio comHipotese(Radio r) {
        return (hipotese != null && r != null && hipotese.getId().equals(r.getId()))
                ? hipotese : r;
    }

    /** Guarda o que esta desenhado para este radio, para poder desfazer. */
    private RetratoSim retratar(String id) {
        return new RetratoSim(mapPane.simulatedCoverage(id), mapPane.simulatedWithTerrain(id),
                simAssinatura.get(id), simResultado.get(id), simParametros.get(id));
    }

    /** Devolve o desenho e o cache ao estado do retrato. */
    private void restaurar(String id, RetratoSim ret) {
        if (ret == null) return;
        mapPane.setSimulatedBeam(id, ret.cobertura(), ret.comRelevo());
        if (ret.assinatura() == null) simAssinatura.remove(id); else simAssinatura.put(id, ret.assinatura());
        if (ret.resultado() == null) simResultado.remove(id); else simResultado.put(id, ret.resultado());
        if (ret.parametros() == null) simParametros.remove(id); else simParametros.put(id, ret.parametros());
    }

    /**
     * A janela de alcance avisou que a hipotese mudou, ou acabou.
     *
     * @param h a copia em edicao, ou null quando ela foi salva (virou o
     *          radio) ou descartada (a janela fechou)
     */
    private void hipoteseMudou(Radio h) {
        hipotese = h;
        if (h == null && idDoRetrato != null) {
            // Salvar tira um retrato novo, entao restaurar depois de salvar
            // repoe exatamente o que ja esta na tela. O restauro so muda
            // alguma coisa quando a janela fechou sem salvar -- que e
            // justamente quando tem de mudar.
            restaurar(idDoRetrato, retratoAntesDaHipotese);
            idDoRetrato = null;
            retratoAntesDaHipotese = null;
        }
        // So REFRESCA o que ja estava a vista. showProfile(null) cai em
        // hideProfile(), e como selectedRadio() pode nao ter ninguem
        // selecionado, um ajuste no alcance chegava a ESCONDER a
        // pre-visualizacao de enlace. Atualizar uma tela nunca pode faze-la
        // sumir.
        Radio alvo = selectedRadio();
        if (alvo == null && h != null) alvo = project.findRadioById(h.getId()).orElse(null);
        if (alvo != null && profilePane.isVisible()) showProfile(alvo);
        atualizar3D();
        mapPane.redraw();
    }

    /** De quem e o retrato guardado. */
    private String idDoRetrato;

    /**
     * Ultimo lobo calculado por radio.
     *
     * Reabrir a simulacao sem ter mudado nada devolvia o mesmo desenho depois
     * de varrer o terreno de novo â€” e a varredura e' a parte cara. O cache
     * some junto com o projeto: os ids sao unicos, mas guardar resultado de
     * uma rede que nao esta mais aberta so gastaria memoria.
     */
    private final java.util.Map<String, String> simAssinatura = new java.util.HashMap<>();
    private final java.util.Map<String, com.colmeia.radiomapper.rf.BeamCoverage.Result> simResultado =
            new java.util.HashMap<>();

    private final BeamSimDialog.Cache simCache = new BeamSimDialog.Cache() {
        @Override public com.colmeia.radiomapper.rf.BeamCoverage.Result get(String radioId, String assinatura) {
            return assinatura.equals(simAssinatura.get(radioId)) ? simResultado.get(radioId) : null;
        }
        @Override public void put(String radioId, String assinatura,
                                  com.colmeia.radiomapper.rf.BeamCoverage.Result r,
                                  com.colmeia.radiomapper.rf.BeamCoverage.Params prm) {
            simAssinatura.put(radioId, assinatura);
            simResultado.put(radioId, r);
            simParametros.put(radioId, prm);
        }
    };

    /**
     * Com que par\u00e2metros cada r\u00e1dio foi varrido pela \u00faltima vez.
     *
     * Sobrevive \u00e0 limpeza do cache de resultado de prop\u00f3sito: o
     * resultado envelhece quando a geometria muda, mas a PERGUNTA que se fez
     * continua valendo \u2014 mesma sensibilidade do outro lado, mesmo teto de
     * busca. \u00c9 o que permite refazer a varredura sozinho depois de
     * arrastar a torre, sem abrir janela nenhuma para reperguntar.
     */
    private final java.util.Map<String, com.colmeia.radiomapper.rf.BeamCoverage.Params>
            simParametros = new java.util.HashMap<>();

    private void limparCacheDeAlcance() {
        simAssinatura.clear();
        simResultado.clear();
    }

    /**
     * Refaz, na posi\u00e7\u00e3o nova, as varreduras que estavam desenhadas.
     *
     * <h3>Por que isto existe</h3>
     * O alcance simulado era um retrato tirado uma vez: ao arrastar a torre
     * ele saia do mapa e ficava um recado pedindo para simular de novo. Mas
     * arrastar a torre \u00e9 exatamente o gesto de quem est\u00e1 perguntando
     * "e se ela ficasse ali?" \u2014 e a resposta sumia bem na hora em que se
     * queria compar\u00e1-la. Medido neste projeto, a varredura custa 220 ms:
     * barato demais para cobrar do usu\u00e1rio um clique e a perda da
     * compara\u00e7\u00e3o.
     *
     * <h3>O que ele n\u00e3o faz</h3>
     * N\u00e3o inventa varredura para r\u00e1dio que n\u00e3o tinha nenhuma: quem
     * nunca pediu alcance continua sem alcance no mapa. E s\u00f3 refaz o que
     * tem par\u00e2metro guardado; sem ele, o desenho velho sai do mapa como
     * antes, porque mant\u00ea-lo no lugar antigo seria mentir.
     */
    private void refazerAlcanceDe(NetworkPoint np) {
        if (np == null || !project.isMapMode()) { tirarAlcanceDoMapa(); return; }

        java.util.List<Radio> refazer = new java.util.ArrayList<>();
        for (Radio r : np.getRadios()) {
            if (mapPane.simulatedCoverage(r.getId()) == null) continue;
            if (simParametros.get(r.getId()) == null) continue;
            refazer.add(r);
        }
        if (refazer.isEmpty()) { tirarAlcanceDoMapa(); return; }

        // O desenho antigo sai JA: ele esta preso ao lugar de onde a torre
        // saiu, e deixa-lo na tela enquanto a conta roda mostraria sinal
        // saindo de onde nao ha mais antena.
        for (Radio r : refazer) mapPane.setSimulatedBeam(r.getId(), null, true);
        setStatus("Ponto movido \u2014 refazendo o alcance na posi\u00e7\u00e3o nova...");

        double cx = np.getX(), cy = np.getY();
        double k = Mercator.groundScaleAt(Mercator.latOfWorldY(cy));
        double wpm = k <= 0 ? 1 : 1 / k;

        for (Radio r : refazer) {
            String id = r.getId();
            var prm = simParametros.get(id);
            Task<com.colmeia.radiomapper.rf.BeamCoverage.Result> t = new Task<>() {
                @Override protected com.colmeia.radiomapper.rf.BeamCoverage.Result call() {
                    if (prm.useTerrain()) {
                        double[] bb = com.colmeia.radiomapper.rf.BeamCoverage
                                .sweepBoundsWorld(r, prm, cx, cy, wpm);
                        if (bb != null) {
                            TerrainTiles.INSTANCE.prefetch(bb[0], bb[1], bb[2], bb[3], 20000);
                        }
                    }
                    return com.colmeia.radiomapper.rf.BeamCoverage
                            .simulate(r, cx, cy, elevation, wpm, prm);
                }
            };
            t.setOnSucceeded(ev -> {
                var res = t.getValue();
                // A torre pode ter sido arrastada de novo enquanto isto rodava:
                // ai este resultado e' de um lugar que ja nao vale, e quem
                // manda e' a varredura que veio depois.
                NetworkPoint agora = project.findPointOfRadio(id).orElse(null);
                if (agora == null || agora.getX() != cx || agora.getY() != cy) return;

                simAssinatura.put(id, com.colmeia.radiomapper.rf.BeamCoverage
                        .signature(r, prm, cx, cy));
                simResultado.put(id, res);
                mapPane.setSimulatedBeam(id, res.valid() ? res.cobertura() : null,
                        res.terrainUsed());
                atualizar3D();
                setStatus(res.valid()
                        ? "Alcance refeito na posi\u00e7\u00e3o nova: "
                          + MapPane.formatRange(alcanceDoFeixe(r).metros()) + "."
                        : "Na posi\u00e7\u00e3o nova este r\u00e1dio n\u00e3o alcan\u00e7a nada.");
            });
            t.setOnFailed(ev -> {
                mapPane.setSimulatedBeam(id, null, true);
                setStatus("N\u00e3o deu para refazer o alcance aqui \u2014 use Alcance.");
                Log.warn("Falha ao refazer alcance de %s: %s", id,
                        t.getException() == null ? "?" : t.getException().toString());
            });
            Thread th = new Thread(t, "alcance-" + id);
            th.setDaemon(true);
            th.start();
        }
    }

    /** Tira do mapa o alcance que ficou preso ao lugar antigo. */
    private void tirarAlcanceDoMapa() {
        if (!mapPane.hasSimulatedBeams()) return;
        mapPane.clearSimulatedBeams();
        atualizar3D();
        setStatus("Ponto movido \u2014 o alcance simulado saiu do mapa, "
                + "simule de novo na posi\u00e7\u00e3o nova.");
    }

    /**
     * Abre o terreno em 3D em volta do que estiver selecionado.
     *
     * Com um enlace selecionado, enquadra as duas pontas: e' o caso em que o
     * relevo no meio do caminho e a pergunta. Com um ponto so, um quadrado em
     * volta dele.
     */
    @FXML private void onTerrain3D() {
        if (!project.isMapMode()) {
            error("Sem mapa base", "O terreno 3D precisa de coordenada geogr\u00e1fica para "
                    + "consultar altitude. Escolha um mapa base em Exibir > Mapa base.");
            return;
        }
        if (!elevation.hasAny()) {
            error("Sem relevo", "Nenhuma fonte de altitude ativa. Carregue uma nuvem .PLY "
                    + "em Configura\u00e7\u00f5es, ou deixe o relevo do mapa ligado.");
            return;
        }
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        Radio r = selectedRadio();
        if (np == null && r != null) np = project.findPointOfRadio(r.getId()).orElse(null);
        if (np == null) {
            error("Nada selecionado", "Escolha um ponto de rede (ou um r\u00e1dio) para o "
                    + "terreno 3D saber que peda\u00e7o do mapa montar.");
            return;
        }

        // Um caminho so: o menu e o botao do perfil abrem a mesma janela, com
        // as mesmas coberturas, e a escolha do que mostrar acontece la dentro.
        abrirTerreno3D();
    }

    /**
     * Abre o terreno 3D pedido pelo painel de perfil.
     *
     * @param cobertura radios cujo alcance simulado deve tingir o relevo.
     *                  So entra quem ja foi simulado: recalcular aqui daria
     *                  outro resultado se algum parametro tivesse mudado, e o
     *                  3D passaria a discordar do mapa.
     */
    private void abrirTerreno3D() {
        Radio r = selectedRadio();
        NetworkPoint np = r == null ? null : project.findPointOfRadio(r.getId()).orElse(null);
        if (np == null) np = pointsList.getSelectionModel().getSelectedItem();
        if (np == null) return;

        if (!elevation.hasAny()) {
            error("Sem relevo", "Nenhuma fonte de altitude ativa. Carregue uma nuvem .PLY "
                    + "em Configura\u00e7\u00f5es, ou deixe o relevo do mapa ligado.");
            return;
        }

        NetworkPoint outroPonto = null;
        Radio outroRadio = null;
        if (r != null) {
            Link l = linkOf(r);
            if (l != null) {
                outroRadio = partnerOf(l, r);
                if (outroRadio != null) {
                    outroPonto = project.findPointOfRadio(outroRadio.getId()).orElse(null);
                }
            }
        }

        // Vao TODOS os que ja foram simulados; a janela 3D decide o que
        // mostrar. Perguntar aqui obrigava a fechar e reabrir so para comparar
        // um radio com o outro.
        java.util.List<Terrain3DView.Cobertura> coberturas = new java.util.ArrayList<>();
        for (Radio alvo : new Radio[] { r, outroRadio }) {
            if (alvo == null) continue;
            var grade = mapPane.simulatedCoverage(alvo.getId());
            if (grade == null || grade.vazia()) continue;
            coberturas.add(new Terrain3DView.Cobertura(nomeDoRadio(alvo), grade));
        }

        // A ortofoto do projeto tem prioridade sobre o mapa base: e' do mesmo
        // voo da nuvem, na resolucao do voo. O satelite fica de reserva para o
        // que ficou fora dela.
        janela3D = Terrain3DView.show(mainWindow(), elevation, np, r, outroPonto, outroRadio,
                coberturas.isEmpty() ? null : coberturas, project.getBasemap(),
                mapPane.currentOrtos(), project.getImages(), mapPane.surveyRings(),
                // paraSinal, e nao de(): no 3D o cone tem que ir ate onde o
                // sinal vai. O numero do cadastro serve ao setor do mapa, e
                // aqui daria um cone de 40 m numa antena que cobre 2,5 km.
                alcanceDoFeixe(r).metros(), alcanceDoFeixe(outroRadio).metros(),
                alcanceDoFeixe(r).origem().toString(),
                alcanceDoFeixe(outroRadio).origem().toString(),
                anguloDoTerreno3D);
    }

    private static String nomeDoRadio(Radio r) {
        if (r.getName() != null && !r.getName().isBlank()) return r.getName();
        return r.getHost() == null || r.getHost().isBlank() ? "r\u00e1dio" : r.getHost();
    }

    /**
     * Tira do mapa o alcance simulado de UM radio.
     *
     * Limpa tambem o retrato guardado dele: sem isso o proximo "simular"
     * devolveria o resultado do cache, e o usuario que acabou de tirar o lobo
     * da tela o veria voltar identico, sem conta nenhuma -- parecendo que o
     * programa ignorou a remocao.
     */
    private void removerAlcanceDe(Radio r) {
        if (r == null) return;
        mapPane.setSimulatedBeam(r.getId(), null);
        simAssinatura.remove(r.getId());
        simResultado.remove(r.getId());
        simParametros.remove(r.getId());
        atualizar3D();
        mapPane.redrawBeams();
        setStatus("Alcance simulado de " + nomeDoRadio(r) + " removido do mapa."
                + (mapPane.hasSimulatedBeams()
                        ? " Restam " + mapPane.simulatedBeamCount() + "." : ""));
        Log.info("Alcance simulado removido: %s", nomeDoRadio(r));
    }

    @FXML private void onClearSimulatedBeams() {
        limparCacheDeAlcance();
        if (!mapPane.hasSimulatedBeams()) {
            setStatus("N\u00e3o h\u00e1 alcance simulado no mapa.");
            return;
        }
        mapPane.clearSimulatedBeams();
        setStatus("Alcances simulados removidos.");
    }

    @FXML private void onZoomToSurvey() {
        if (!project.isMapMode()) {
            setStatus("A \u00e1rea do levantamento s\u00f3 aparece com um mapa base ativo.");
            return;
        }
        if (!mapPane.zoomToSurvey()) {
            setStatus("Nenhum levantamento carregado \u2014 use Configura\u00e7\u00f5es > Levantamento .PLY.");
            return;
        }
        mapPane.setSurveyVisible(true);
        setStatus("Mostrando a \u00e1rea coberta pelo levantamento.");
    }

    @FXML private void onShowLog() {
        LogViewerDialog.show(mapPane.getScene().getWindow());
    }

    // ------------------------ Menu: Ferramentas / Exibir / Ajuda ------------------------

    /** Liga os botões de carregar arquivo da tela de configurações. */
    private final SettingsDialog.Hooks settingsHooks = new SettingsDialog.Hooks() {
        @Override public void loadImage(Runnable onDone) {
            pickAndLoadImage(onDone);
        }
        @Override public String currentImagePath() {
            ImageLayer l = camadaAtiva();
            return l == null ? "" : l.getPath();
        }

        @Override public ImageLayer currentLayer() { return camadaAtiva(); }

        @Override public void refreshLayers() { atualizarCamadas(); }

        @Override public void reloadImages() { loadProjectImageAsync(false); }

        @Override public void loadPly(Runnable onDone) {
            double lat = project.isMapMode() ? mapPane.centerLat() : project.getViewLat();
            double lon = project.isMapMode() ? mapPane.centerLon() : project.getViewLon();
            PlyLoadDialog.show(mainWindow(), lat, lon, (pe, af) -> {
                adoptPly(pe, af);
                setStatus("Levantamento carregado: " + pe.file().getName()
                        + " (" + pe.pointsUsed() + " pontos).");
                onDone.run();
            });
        }
        @Override public void clearPly() {
            plyElevation = null;
            plyAfericao = null;
            elevation.setPly(null);
            mapPane.setSurveyFootprint(null, null);
            project.setPlyPath("");
            project.setPlyUtmZone(0);
            project.setPlyCellSizeM(0);
            setStatus("Levantamento removido â€” o relevo volta às fontes seguintes.");
        }
        @Override public com.colmeia.radiomapper.geo.PlyElevation currentPly() {
            return plyElevation;
        }
        @Override public com.colmeia.radiomapper.geo.PlyCheck.Resultado currentPlyCheck() {
            return plyAfericao;
        }
    };

    private PlyElevation plyElevation;

    /** O que a afericao contra o relevo de referencia achou, ou null. */
    private com.colmeia.radiomapper.geo.PlyCheck.Resultado plyAfericao;

    /**
     * Passa a usar este levantamento e anota no projeto como ele foi lido.
     *
     * O caminho sozinho não permite reabrir: sem o CRS e o fuso a releitura
     * teria que adivinhar, e adivinhar diferente colocaria o relevo em outro
     * lugar. Ver {@link #loadProjectPlyAsync}.
     */
    private void adoptPly(PlyElevation pe, com.colmeia.radiomapper.geo.PlyCheck.Resultado af) {
        plyElevation = pe;
        plyAfericao = af;
        elevation.setPly(pe);
        // Acerta a reserva na altura do levantamento: sem isto, cada vao da
        // nuvem vira um poco de dezenas de metros na emenda entre as duas.
        elevation.costurar(pe.worldBounds());
        project.setPlyPath(pe.file().getAbsolutePath());
        project.setPlyCrs(pe.crs());
        project.setPlyUtmZone(pe.utmZone());
        project.setPlyUtmSouth(pe.utmSouth());
        project.setPlyCellSizeM(pe.resolutionMeters());
        showSurveyFootprint(pe);
    }

    /**
     * Desenha no mapa ate onde o levantamento cobre.
     *
     * O contorno sai da propria grade carregada, entao nao ha leitura de
     * arquivo aqui: e percorrer a matriz que ja esta em memoria.
     */
    private void showSurveyFootprint(PlyElevation pe) {
        if (pe == null) {
            mapPane.setSurveyFootprint(null, null);
            return;
        }
        try {
            PlyElevation.Footprint fp = pe.footprint(SURVEY_FOOTPRINT_BLOCKS);
            mapPane.setSurveyFootprint(fp, pe.file().getName());
            Log.info("Area do levantamento %s: %.2f km2 em %d contorno(s), passo %.0f m",
                    pe.file().getName(), fp.areaM2() / 1e6, fp.rings().size(), fp.stepM());
        } catch (RuntimeException ex) {
            Log.warn("Nao consegui desenhar a area do levantamento: %s", ex.getMessage());
            mapPane.setSurveyFootprint(null, null);
        }
    }

    /**
     * Blocos no lado maior do contorno.
     *
     * Mais blocos deixam a borda mais fiel e o desenho mais pesado. Em 160 o
     * passo fica na casa da dezena de metros num voo de alguns quilometros â€”
     * abaixo do que se distingue no zoom em que se olha a area inteira.
     */
    private static final int SURVEY_FOOTPRINT_BLOCKS = 160;

    /**
     * Recarrega o levantamento apontado pelo projeto, se ainda existir.
     *
     * Em segundo plano e em silêncio: milhões de pontos levam alguns segundos
     * e a abertura do projeto não deve travar por causa disso. Falha vai para
     * o log e para a barra de status â€” o relevo simplesmente cai na próxima
     * fonte da cadeia, que é o comportamento correto quando o arquivo sumiu.
     */
    private void loadProjectPlyAsync() {
        plyElevation = null;
        elevation.setPly(null);
        mapPane.setSurveyFootprint(null, null);
        String path = project.getPlyPath();
        if (path == null || path.isBlank()) return;

        File f = new File(path);
        if (!f.isFile()) {
            Log.warn("Levantamento do projeto nao encontrado: %s", path);
            setStatus("Levantamento do projeto não encontrado: " + f.getName());
            return;
        }

        PlyElevation.Crs crs = project.getPlyCrs();
        int zona = project.getPlyUtmZone();
        boolean sul = project.isPlyUtmSouth();
        // Projeto gravado antes destes campos existirem: so tem o caminho.
        // Reler com o fuso errado seria pior do que nao reler, entao aqui o
        // arquivo tem que dizer onde fica.
        if (crs == PlyElevation.Crs.UTM && zona <= 0) {
            var det = detectPlyCrs(f);
            if (det == null) {
                Log.warn("Levantamento %s sem fuso gravado no projeto e sem CRS declarado "
                        + "no arquivo â€” carregue de novo pelas configuracoes.", f.getName());
                setStatus("Levantamento " + f.getName() + " precisa ser carregado de novo "
                        + "(o projeto não guarda o fuso).");
                return;
            }
            crs = det.crs(); zona = det.utmZone(); sul = det.south();
        }
        double cell = project.getPlyCellSizeM() > 0 ? project.getPlyCellSizeM() : 1.0;

        final PlyElevation.Crs fCrs = crs;
        final int fZona = zona;
        final boolean fSul = sul;
        setStatus("Carregando levantamento " + f.getName() + "...");
        Task<Object[]> t = new Task<>() {
            @Override protected Object[] call() throws Exception {
                PlyElevation pe = PlyElevation.load(f, fCrs, fZona, fSul, cell, 1);
                // Reabrir projeto nao passa pelo dialogo, entao a afericao
                // teria ficado de fora justamente no caminho mais usado. Ela
                // roda aqui tambem — so que sem modal: quem abre um projeto
                // nao quer ser interrogado, quer ver o mapa. O veredito vai
                // para a barra de status e para as configuracoes.
                com.colmeia.radiomapper.geo.PlyCheck.Resultado af = null;
                if (com.colmeia.radiomapper.geo.TerrainTiles.INSTANCE.isEnabled()) {
                    double[] b = pe.worldBounds();
                    com.colmeia.radiomapper.geo.TerrainTiles.INSTANCE
                            .prefetch(b[0], b[1], b[2], b[3], 30000);
                    af = com.colmeia.radiomapper.geo.PlyCheck.aferir(
                            pe, com.colmeia.radiomapper.geo.TerrainTiles.INSTANCE, 40);
                }
                return new Object[] { pe, af };
            }
        };
        t.setOnSucceeded(e -> {
            PlyElevation pe = (PlyElevation) t.getValue()[0];
            var af = (com.colmeia.radiomapper.geo.PlyCheck.Resultado) t.getValue()[1];
            adoptPly(pe, af);
            if (af != null && !af.aprovado()) {
                setStatus("Levantamento " + f.getName() + " carregado, mas " + af.veredito()
                        + " (discordancia de " + String.format("%.0f", af.rms())
                        + " m). Veja os numeros nas configuracoes.");
            } else {
                setStatus("Levantamento carregado: " + f.getName()
                        + " (" + pe.pointsUsed() + " pontos).");
            }
            mapPane.redraw();
        });
        t.setOnFailed(e -> {
            Throwable ex = t.getException();
            Log.warn("Falha ao recarregar levantamento %s: %s",
                    f.getName(), ex == null ? "?" : ex.getMessage());
            setStatus("Falha ao carregar o levantamento " + f.getName() + ".");
        });
        Thread th = new Thread(t, "ply-reload");
        th.setDaemon(true);
        th.start();
    }

    /** Le o CRS declarado pelo arquivo, para projetos antigos sem fuso gravado. */
    private static com.colmeia.radiomapper.geo.PlyGeoref.Detected detectPlyCrs(File f) {
        try {
            return com.colmeia.radiomapper.geo.PlyGeoref.detect(
                    f, com.colmeia.radiomapper.geo.PlyReader.peek(f));
        } catch (Exception ex) {
            return null;
        }
    }

    @FXML private void onSettings() {
        var out = SettingsDialog.show(mainWindow(), project, settingsHooks);
        if (!out.saved()) return;
        applySettings();
        // O mapa base vem como pedido, nao como fato: applyBasemap() e quem
        // sabe avisar que trocar reinterpreta as coordenadas dos pontos.
        if (out.basemap() != project.getBasemap()) applyBasemap(out.basemap());
        atualizarCamadas();
    }

    @FXML private void onMailSettings() {
        if (NotificationSettingsDialog.show(mainWindow(), project.getName())) {
            NotificationService.INSTANCE.reloadConfig();
            var cfg = NotificationService.INSTANCE.config();
            setStatus(cfg.isEnabled()
                    ? "Notificações por e-mail ativas (" + cfg.getRecipients().size() + " destinatário(s))."
                    : "Notificações por e-mail desativadas.");
        }
    }

    // ------------------------ Menu: Imagem de fundo ------------------------

    @FXML private void onToggleImageAdjust() {
        boolean on = imageAdjustItem.isSelected();
        mapPane.setOverlayAdjustMode(on);
        setStatus(on
                ? "Ajuste da imagem: arraste para mover, use os cantos para redimensionar."
                : "Ajuste da imagem encerrado.");
    }

    /**
     * Reaplica a georreferência sob demanda â€” útil quando a opção automática
     * está desligada, ou depois de mexer na imagem sem querer.
     */
    @FXML private void onApplyGeoreference() {
        if (!project.isMapMode()) {
            error("Sem mapa base", "Escolha um mapa base primeiro: sem ele não há "
                    + "sistema de coordenadas onde encaixar a imagem.");
            return;
        }
        ImageLayer camada = camadaAtiva();
        String p = camada == null ? "" : camada.getPath();
        if (p.isBlank()) {
            error("Sem imagem", "Este projeto não tem imagem de fundo carregada.");
            return;
        }
        File f = new File(p);
        if (!f.isFile()) {
            error("Arquivo não encontrado", "A imagem do projeto não está mais em: " + p);
            return;
        }
        // Ignora a preferência: aqui o usuário pediu explicitamente.
        boolean wasAuto = Settings.geotiffAuto();
        Settings.setGeotiffAuto(true);
        try {
            if (!applyGeoreference(f, camada)) {
                setStatus("A imagem não traz coordenadas utilizáveis â€” encaixe manual.");
            }
            syncImageMenu();
        } finally {
            Settings.setGeotiffAuto(wasAuto);
        }
    }

    /** Reencaixa a imagem sobre os pontos, para quando ela "se perde". */
    @FXML private void onResetImagePlacement() {
        if (!project.isMapMode()) {
            error("Sem mapa base", "O reenquadramento só existe com mapa base: "
                    + "sem ele a imagem é o próprio mapa e já ocupa tudo.");
            return;
        }
        ImageLayer camada = camadaAtiva();
        if (camada == null) {
            error("Sem imagem", "Este projeto n\u00e3o tem imagem de fundo carregada.");
            return;
        }
        camada.getOverlay().setWidth(0);   // marca como "nao posicionada"
        placeOverlayIfNeeded(camada);
        atualizarCamadas();
        // A mensagem vem de placeOverlayIfNeeded(), que sabe se usou os
        // pontos ou o centro da tela.
    }

    /**
     * Diz se um arquivo é foto aérea ou modelo de elevação. Já vem apontado
     * para a imagem do projeto, se houver â€” que é o caso mais comum de dúvida.
     */
    @FXML private void onInspectRaster() {
        ImageLayer camada = camadaAtiva();
        String p = camada == null ? "" : camada.getPath();
        File preset = (!p.isBlank() && new File(p).isFile()) ? new File(p) : null;
        RasterInfoDialog.show(mainWindow(), preset);
    }

    @FXML private void onRemoveImage() {
        ImageLayer camada = camadaAtiva();
        if (camada == null) {
            setStatus("Nenhuma imagem para remover.");
            return;
        }
        // Tira SO a camada ativa. Com varias carregadas, "remover a imagem"
        // apagando todas seria destruir trabalho que ninguem pediu para
        // destruir.
        String nome = camada.displayName();
        project.getImages().remove(camada);
        camadaAtivaId = null;
        atualizarCamadas();
        setStatus("Imagem removida: " + nome);
        Log.info("Imagem de fundo removida do projeto: %s", camada.getPath());
    }

    /** Alinha o check do modo de ajuste com o estado real do MapPane. */
    private void syncImageMenu() {
        imageAdjustItem.setSelected(mapPane.isOverlayAdjustMode());
        montarListaDeImagens();
    }

    /**
     * Refaz a lista de imagens dentro do menu.
     *
     * Uma entrada por camada, entre os dois separadores. A marca diz qual
     * est\u00e1 ativa — a que as demais a\u00e7\u00f5es do menu afetam — e a
     * caixa liga e desliga aquela imagem sem mexer nas outras.
     *
     * Vai no menu, e n\u00e3o num painel lateral, porque a lista muda pouco e
     * ocupar espa\u00e7o fixo na tela por causa dela sairia caro num mapa.
     */
    private void montarListaDeImagens() {
        if (imageMenu == null || imageListStart == null || imageListEnd == null) return;
        var itens = imageMenu.getItems();
        int ini = itens.indexOf(imageListStart);
        int fim = itens.indexOf(imageListEnd);
        if (ini < 0 || fim < 0 || fim <= ini) return;
        itens.remove(ini + 1, fim);

        var imagens = project.getImages();
        if (imagens.isEmpty()) {
            MenuItem vazio = new MenuItem("(nenhuma imagem carregada)");
            vazio.setDisable(true);
            itens.add(ini + 1, vazio);
            return;
        }

        String ativo = camadaAtiva() == null ? null : camadaAtiva().getId();
        int pos = ini + 1;
        // De tr\u00e1s para a frente: a de cima no mapa aparece em cima na
        // lista, que \u00e9 como se l\u00ea uma pilha.
        for (int i = imagens.size() - 1; i >= 0; i--) {
            ImageLayer l = imagens.get(i);
            CheckMenuItem it = new CheckMenuItem(
                    (l.getId().equals(ativo) ? "\u25cf  " : "\u25cb  ") + l.displayName());
            it.setSelected(l.getOverlay().isVisible());
            it.setOnAction(e -> {
                // Clicar escolhe a camada; a marca segue a visibilidade dela.
                boolean eraAtiva = l.getId().equals(camadaAtivaId);
                camadaAtivaId = l.getId();
                if (eraAtiva) l.getOverlay().setVisible(it.isSelected());
                atualizarCamadas();
                setStatus(l.displayName() + (l.getOverlay().isVisible()
                        ? " \u2014 ativa" : " \u2014 ativa (oculta)"));
            });
            itens.add(pos++, it);
        }
    }

    @FXML private void onImageToFront() { moverCamada(true); }

    @FXML private void onImageToBack() { moverCamada(false); }

    /** Muda a ordem de pintura da camada ativa. */
    private void moverCamada(boolean paraFrente) {
        ImageLayer l = camadaAtiva();
        if (l == null) { setStatus("Nenhuma imagem carregada."); return; }
        var imgs = project.getImages();
        int i = imgs.indexOf(l);
        int j = paraFrente ? imgs.size() - 1 : 0;
        if (i == j) {
            setStatus(l.displayName() + " j\u00e1 est\u00e1 "
                    + (paraFrente ? "na frente." : "atr\u00e1s."));
            return;
        }
        imgs.remove(i);
        imgs.add(j, l);
        atualizarCamadas();
        setStatus(l.displayName() + (paraFrente ? " veio para a frente."
                                                : " foi para tr\u00e1s."));
    }

    /**
     * Cadastro dos modelos de radio: a configuracao de RF e feixe que se repete
     * na frota, usada para montar uma rede do zero sem redigitar tudo.
     *
     * Fica em Ferramentas, e nao no menu de um radio, porque o catalogo e'
     * global -- ele precisa existir antes de o projeto ter qualquer radio.
     */
    @FXML private void onRadioModels() {
        if (ModelosRadioDialog.show(mainWindow())) {
            int n = com.colmeia.radiomapper.io.CatalogoModelos.INSTANCE.quantos();
            setStatus(n == 0 ? "Nenhum modelo de rádio cadastrado."
                    : n + (n == 1 ? " modelo de rádio cadastrado."
                                  : " modelos de rádio cadastrados."));
        }
    }

    @FXML private void onRadioHistory() {
        RadioHistoryDialog.show(mainWindow());
    }

    @FXML private void onPingMonitor() {
        PingMonitorDialog.show(mainWindow(), project);
    }

    /**
     * Batiza o projeto. Ate agora nao havia como: o nome nascia provisorio e
     * assim ficava, e era ele que saia no corpo do e-mail de alerta.
     */
    @FXML private void onProjectName() {
        String atual = project.getName() == null ? "" : project.getName();
        javafx.scene.control.TextInputDialog td = new javafx.scene.control.TextInputDialog(
                com.colmeia.radiomapper.model.Project.SEM_NOME.equals(atual) ? "" : atual);
        td.initOwner(mainWindow());
        td.setTitle("Nome do projeto");
        td.setHeaderText("Como esta rede se chama. E o que aparece nos e-mails de alerta.");
        td.setContentText("Nome:");
        td.showAndWait().ifPresent(novo -> {
            String limpo = novo.trim();
            project.setName(limpo.isEmpty()
                    ? com.colmeia.radiomapper.model.Project.SEM_NOME : limpo);
            setStatus("Projeto: " + project.getName());
        });
    }

    @FXML private void onMonitoredRadios() {
        if (MonitoredRadiosDialog.show(mainWindow(), project)) {
            // Rádio que saiu do monitoramento não deve carregar histórico de
            // quedas antigo se for remarcado depois.
            NotificationService.INSTANCE.reset();
            long on = project.getPoints().stream()
                    .flatMap(p -> p.getRadios().stream())
                    .filter(Radio::isMonitored).count();
            setStatus("Rádios monitorados: " + on + ".");
        }
    }

    /**
     * Reaplica na UI o que a tela de configuracoes gravou. Chamado so depois de
     * um OK â€” em Cancelar nada mudou, entao nada precisa ser refeito.
     */
    private void applySettings() {
        mapPane.beamsVisibleProperty().set(Settings.beamsVisible());

        // setSelected nao dispara onAction, entao o agendamento e explicito.
        autoSyncMenu.setSelected(Settings.autoSync());
        if (Settings.autoSync()) startAuto(); else stopAuto();

        // O limite de sinal muda a cor dos enlaces e a contagem de fracos.
        mapPane.redraw();
        refreshWeakStatus();
    }

    @FXML private void onExit() {
        Window w = mainWindow();
        if (w instanceof Stage s) s.close();  // dispara App.stop() -> shutdown()
        else Platform.exit();
    }

    /**
     * Troca o mapa base do projeto.
     *
     * Entrar ou sair do modo mapa muda o SIGNIFICADO de x/y dos pontos (pixels
     * da imagem vs metros de Mercator). Reinterpretar coordenadas em silêncio
     * jogaria os pontos para o outro lado do planeta, então quando há pontos
     * marcados o usuário decide explicitamente o que fazer com eles.
     */
    private void applyBasemap(TileSource s) {
        if (s == project.getBasemap()) return;

        boolean modeChange = s.isMap() != project.isMapMode();
        if (modeChange && !project.getPoints().isEmpty()) {
            ButtonType keep = new ButtonType("Manter (vou reposicionar)", ButtonBar.ButtonData.OTHER);
            ButtonType clear = new ButtonType("Apagar os pontos", ButtonBar.ButtonData.OTHER);
            ButtonType cancel = new ButtonType("Cancelar", ButtonBar.ButtonData.CANCEL_CLOSE);

            Alert a = new Alert(Alert.AlertType.WARNING);
            a.initOwner(mainWindow());
            a.setTitle("Mudar o modo do mapa");
            a.setHeaderText(s.isMap()
                    ? "Passar para mapa geográfico"
                    : "Voltar para somente imagem");
            a.setContentText(String.format(
                    "Este projeto tem %d ponto(s) com coordenadas em %s.\n\n"
                    + "No modo novo as coordenadas passam a ser %s, então os pontos "
                    + "existentes vão aparecer em lugares sem sentido até serem "
                    + "reposicionados.\n\nO que fazer com eles?",
                    project.getPoints().size(),
                    project.isMapMode() ? "metros de Mercator" : "pixels da imagem",
                    s.isMap() ? "metros de Mercator" : "pixels da imagem"));
            a.getButtonTypes().setAll(keep, clear, cancel);

            var choice = a.showAndWait();
            if (choice.isEmpty() || choice.get() == cancel) return;
            if (choice.get() == clear) {
                int n = project.getPoints().size();
                project.getPoints().clear();
                project.getLinks().clear();
                Log.warn("Mapa base alterado: %d ponto(s) apagados a pedido do usuario", n);
            }
        }

        project.setBasemap(s);
        // Vira a semente dos proximos projetos novos: sem isso, quem ainda nao
        // salvou um .rmap perderia a escolha toda vez que fechasse o programa.
        Settings.setDefaultBasemapName(s.name());
        mapPane.setBasemap(s);
        refreshAll();

        setStatus(s.isMap()
                ? "Mapa base: " + s.label() + "."
                : "Mapa base desligado (somente imagem).");
        Log.info("Mapa base: %s", s.name());
    }

    @FXML private void onGoToCoords() {
        if (!project.isMapMode()) {
            error("Sem mapa base", "Escolha um mapa base em Exibir > Mapa base "
                    + "antes de navegar por coordenadas.");
            return;
        }
        var t = GoToCoordDialog.show(mainWindow(),
                mapPane.centerLat(), mapPane.centerLon(), mapPane.currentZoom());
        if (t == null) return;
        mapPane.centerOn(t.lat(), t.lon(), t.zoom());
        setStatus(String.format(java.util.Locale.US,
                "Centralizado em %.6f, %.6f (zoom %d).", t.lat(), t.lon(), t.zoom()));
    }

    @FXML private void onFitView() { mapPane.fitToView(); }

    @FXML private void onZoomIn() { mapPane.zoomIn(); }

    @FXML private void onZoomOut() { mapPane.zoomOut(); }

    @FXML private void onToggleFullMap() { toggleFullMap(); }

    @FXML private void onAbout() {
        Alert a = new Alert(Alert.AlertType.INFORMATION);
        a.initOwner(mainWindow());
        a.setTitle("Sobre");
        a.setHeaderText("Radio Mapper");
        a.setContentText("Mapeador visual de pontos de rede WISP (Mikrotik / Ubiquiti).\n\n"
                + "Atalhos do mapa: +/- zoom, 0 centraliza, F11 mostra so o mapa,\n"
                + "botao direito arrasta (pan) e abre menus de contexto.");
        a.showAndWait();
    }

    @FXML private void onOpenImage() {
        pickAndLoadImage(null);
    }

    /** Escolhe e carrega a imagem de fundo. Compartilhado com a tela de configurações. */
    private void pickAndLoadImage(Runnable onDone) {
        FileChooser fc = new FileChooser();
        fc.setTitle("Abrir imagem de fundo");
        fc.getExtensionFilters().addAll(
                new FileChooser.ExtensionFilter("Imagens", "*.tif", "*.tiff", "*.png", "*.jpg", "*.jpeg", "*.bmp"),
                new FileChooser.ExtensionFilter("Todos", "*.*"));
        File f = fc.showOpenDialog(mapPane.getScene().getWindow());
        if (f == null) return;

        // Cada arquivo escolhido vira uma camada nova, empilhada por cima.
        // Antes, abrir a segunda imagem trocava o caminho da unica que havia
        // e a primeira sumia sem aviso.
        ImageLayer camada = new ImageLayer(f.getAbsolutePath());
        project.getImages().add(camada);
        camadaAtivaId = camada.getId();

        loadImageAsync(f, camada, true, fonte -> {
            setStatus("Imagem: " + f.getName()
                    + "  (" + fonte.largura() + "x" + fonte.altura() + ")");
            Log.info("Imagem carregada: %s (%dx%d)",
                    f.getAbsolutePath(), fonte.largura(), fonte.altura());
            if (onDone != null) onDone.run();
        });
    }

    /**
     * Abre a imagem SEM travar a interface.
     *
     * <p>O que roda na thread de fundo agora é só a ABERTURA: numa ortofoto
     * com pirâmide interna isso é a leitura dos cabeçalhos, questão de
     * milissegundos, porque os pixels passaram a vir por blocos conforme o
     * mapa os pede (ver {@code FotoBlocos}). Antes aqui se decodificava a
     * imagem inteira â€” os segundos de espera ao abrir um TIFF de voo.
     *
     * <p>O "aguarde" só aparece se a abertura passar de meio segundo, o que na
     * prática acontece apenas em arquivo sem pirâmide interna (PNG, JPG, TIFF
     * de uma resolução só), que ainda precisa ser lido de uma vez. Uma janela
     * modal piscando por 20 ms só atrapalharia.
     *
     * @param reportError false para carregamentos silenciosos (restaurar
     *                    sessão), onde um diálogo de erro seria intrusivo
     * @param onOk        roda na thread do JavaFX, com a imagem já aplicada
     */
    private void loadImageAsync(File f, ImageLayer camada, boolean reportError,
                                Consumer<FotoBlocos.Fonte> onOk) {
        BusyDialog busy = new BusyDialog(mainWindow(),
                "Abrindo " + f.getName() + "...");
        final boolean[] encerrado = { false };
        javafx.animation.PauseTransition espera =
                new javafx.animation.PauseTransition(javafx.util.Duration.millis(500));
        espera.setOnFinished(e -> { if (!encerrado[0]) busy.show(); });

        Task<FotoBlocos.Fonte> task = new Task<>() {
            @Override protected FotoBlocos.Fonte call() throws Exception {
                return FotoBlocos.abrir(f);
            }
        };

        Runnable fecharAviso = () -> {
            encerrado[0] = true;
            espera.stop();
            busy.close();
        };

        task.setOnSucceeded(ev -> {
            fecharAviso.run();
            FotoBlocos.Fonte fonte = task.getValue();
            mapPane.setLayerFonte(camada.getId(), fonte);
            if (!applyGeoreference(f, camada)) placeOverlayIfNeeded(camada);
            atualizarCamadas();
            if (onOk != null) onOk.accept(fonte);
        });

        task.setOnFailed(ev -> {
            fecharAviso.run();
            Throwable ex = task.getException();
            String msg = ex == null ? "erro desconhecido" : ex.getMessage();
            Log.error("Falha ao abrir imagem %s: %s", f.getAbsolutePath(), msg);
            if (reportError) error("Falha ao abrir imagem", msg);
        });

        Thread t = new Thread(task, "image-loader");
        t.setDaemon(true);
        t.start();
        espera.play();
    }

    /**
     * Primeira colocação da imagem sobre o mapa: centrada na área visível,
     * ocupando 60% da largura. Sem isso ela nasceria com tamanho zero, ou no
     * meio do Atlântico, e o usuário teria que caçá-la para poder ajustar.
     */
    /**
     * Mostra (ou esconde) o perfil lateral do feixe do rádio selecionado.
     *
     * Só faz sentido para rádio com feixe configurado: sem alcance e sem
     * abertura não há o que cortar contra o relevo. O painel é escondido com
     * managed=false para não ocupar espaço quando não tem conteúdo.
     */
    /**
     * Clique num feixe do mapa: seleciona o ponto e o rádio nas listas.
     *
     * Não chama showProfile() direto â€” selecionar na lista já dispara o
     * listener que abre o perfil, e assim o mapa e o painel lateral ficam
     * mostrando a mesma coisa, sem dois caminhos para o mesmo estado.
     */
    /**
     * Mostra onde o rádio escolhido na lista geral está: seleciona o ponto
     * dele, recarrega os rádios daquele ponto e marca o mesmo rádio ali.
     *
     * <h3>Por que não dispara de volta</h3>
     * Isto mexe em {@code pointsList} e {@code radiosList}, que têm seus
     * próprios ouvintes — mas nenhum deles escreve na lista geral, então a
     * cadeia termina aqui. Se um dia alguém ligar o caminho inverso, vai
     * precisar de guarda contra reentrância; hoje ela seria peso morto.
     */
    private void revelarOndeEsta(Radio r) {
        if (r == null) return;
        NetworkPoint np = project.findPointOfRadio(r.getId()).orElse(null);
        if (np == null) {
            // Nao deveria acontecer: a lista geral e montada varrendo os
            // pontos. Sobra o caso de um radio com id vazio ou repetido, em
            // que a busca por id erra o alvo. Avisar e melhor que o clique
            // simplesmente nao fazer nada.
            setStatus("Este rádio não está vinculado a nenhum ponto.");
            return;
        }
        selectRadioFromMap(np, r);
        pointsList.scrollTo(np);
        setStatus("Rádio em: " + np.getName());
    }

    private void selectRadioFromMap(NetworkPoint np, Radio r) {
        if (np == null || r == null) return;
        pointsList.getSelectionModel().select(np);
        radiosObs.setAll(np.getRadios());
        radiosList.getSelectionModel().select(r);
        radiosList.scrollTo(r);
    }

    private void showProfile(Radio r) {
        if (r == null) { hideProfile(); return; }
        // Com a janela de alcance aberta, o que se desenha e a hipotese.
        r = comHipotese(r);

        NetworkPoint p = project.findPointOfRadio(r.getId()).orElse(null);
        if (p == null) { hideProfile(); return; }

        // Enlace tem prioridade sobre feixe solto: se este radio esta ligado a
        // outro, o que interessa e o caminho entre os dois, nao o cone solto.
        Link enlace = linkOf(r);
        Radio outro = comHipotese(enlace == null ? null : partnerOf(enlace, r));
        if (outro != null) {
            NetworkPoint po = project.findPointOfRadio(outro.getId()).orElse(null);
            if (po != null) {
                profilePane.setVisible(true);
                profilePane.setManaged(true);
                // O sinal medido vai junto: comparar estimativa com leitura real
                // e o que torna a conta util em vez de academica.
                int s = enlace.getDisplaySignalDbm();
                profilePane.setPlanned(enlace.isPlanned());
                profilePane.showLink(r, p, outro, po, elevation, project.isMapMode(),
                        enlace.hasMeasurement() ? (double) s : null);
                return;
            }
        }

        // Um AP sem estacao associada continua sendo um AP: o feixe dele e'
        // o que se quer ver para decidir onde por a proxima estacao. Sem
        // alcance digitado, o numero vem da varredura (se ja houver) ou do
        // orcamento, e a tela diz de onde veio.
        var alc = com.colmeia.radiomapper.rf.BeamReach.de(
                r, simuladoDoRadio(r));
        if (!alc.vale()) { hideProfile(); return; }
        profilePane.setVisible(true);
        profilePane.setManaged(true);
        profilePane.showBeam(r, p, elevation, project.isMapMode(),
                alc.metros(), alc.origem().toString());
    }

    /**
     * Refaz a cena 3D depois de a geometria mudar, mantendo o ângulo.
     *
     * Só quando já havia uma janela aberta: abrir uma sozinha porque alguém
     * arrastou um ponto no mapa seria intrometido.
     */
    private void reabrir3D() {
        if (janela3D == null || !janela3D.aberta()) return;
        anguloDoTerreno3D = janela3D.angulo();
        janela3D.fechar();
        abrirTerreno3D();
        anguloDoTerreno3D = null;
    }

    /**
     * Remonta o 3D uma vez so, mesmo que varios pontos se mexam no mesmo gesto.
     *
     * Aplicar um deslocamento de enlace move as DUAS torres, uma chamada
     * depois da outra. Remontar a cena em cada uma fecharia e abriria a
     * janela duas vezes seguidas, piscando, para mostrar no fim exatamente o
     * mesmo resultado.
     */
    private void reabrir3DemBreve() {
        if (reabrir3DPendente) return;
        reabrir3DPendente = true;
        Platform.runLater(() -> { reabrir3DPendente = false; reabrir3D(); });
    }

    private boolean reabrir3DPendente;

    /** Angulo a restaurar na proxima abertura do 3D, ou null. */
    private double[] anguloDoTerreno3D;

    /**
     * Manda para a janela 3D o que ela mostra, recalculado.
     *
     * Monta a lista do zero a partir do que o mapa tem agora: e' a mesma fonte
     * que a abertura usa, entao as duas telas nao podem discordar sobre onde
     * ha sinal.
     */
    private void atualizar3D() {
        if (janela3D == null || !janela3D.aberta()) return;

        Radio r = comHipotese(selectedRadio());
        if (r == null) return;
        NetworkPoint np = project.findPointOfRadio(r.getId()).orElse(null);
        if (np == null) return;
        Link enlace = linkOf(r);
        Radio outro = comHipotese(enlace == null ? null : partnerOf(enlace, r));

        java.util.List<Terrain3DView.Cobertura> cobs = new java.util.ArrayList<>();
        for (Radio alvo : new Radio[] { r, outro }) {
            if (alvo == null) continue;
            var grade = mapPane.simulatedCoverage(alvo.getId());
            if (grade == null || grade.vazia()) continue;
            cobs.add(new Terrain3DView.Cobertura(nomeDoRadio(alvo), grade));
        }
        janela3D.atualizar(cobs,
                alcanceDoFeixe(r).metros(), alcanceDoFeixe(outro).metros(),
                alcanceDoFeixe(r).origem().toString(),
                alcanceDoFeixe(outro).origem().toString());
    }

    /** Ate onde o feixe 3D deste radio deve ir. */
    private com.colmeia.radiomapper.rf.BeamReach.Alcance alcanceDoFeixe(Radio r) {
        return com.colmeia.radiomapper.rf.BeamReach.paraSinal(r, simuladoDoRadio(r));
    }

    /** Alcance ja apurado pela varredura para este radio, ou null. */
    private Double simuladoDoRadio(Radio r) {
        if (r == null) return null;
        var cob = mapPane.simulatedCoverage(r.getId());
        if (cob == null || cob.vazia()) return null;
        double k = com.colmeia.radiomapper.geo.Mercator.groundScaleAt(
                com.colmeia.radiomapper.geo.Mercator.latOfWorldY(
                        (cob.minY() + cob.maxY()) / 2));
        return (cob.maxX() - cob.minX()) / 2 * (k <= 0 ? 1 : k);
    }

    private void hideProfile() {
        profilePane.clear();
        profilePane.setVisible(false);
        profilePane.setManaged(false);
    }

    /**
     * O rádio do outro lado de um enlace ativo, ou null.
     *
     * Enlaces obsoletos (stale) são ignorados: perfilar um caminho que não
     * existe mais só confundiria.
     */
    private Link linkOf(Radio r) {
        for (Link l : project.getLinks()) {
            if (l.isStale()) continue;
            if (r.getId().equals(l.getRadioAId()) || r.getId().equals(l.getRadioBId())) {
                if (partnerOf(l, r) != null) return l;
            }
        }
        return null;
    }

    private Radio partnerOf(Link l, Radio r) {
        String outroId = r.getId().equals(l.getRadioAId()) ? l.getRadioBId() : l.getRadioAId();
        return outroId == null ? null : project.findRadioById(outroId).orElse(null);
    }

    /** Recarrega TODAS as imagens do projeto que ainda existam no disco. */
    private void loadProjectImageAsync(boolean reportError) {
        mapPane.limparImagens();
        for (ImageLayer camada : new java.util.ArrayList<>(project.getImages())) {
            carregarCamada(camada, reportError);
        }
        atualizarCamadas();
    }

    private void carregarCamada(ImageLayer camada, boolean reportError) {
        String p = camada.getPath();
        if (p == null || p.isBlank()) return;
        File img = new File(p);
        if (!img.isFile()) {
            Log.warn("Imagem do projeto nao encontrada: %s", p);
            if (reportError) setStatus("Imagem do projeto não encontrada: " + p);
            return;
        }
        loadImageAsync(img, camada, reportError, null);
    }

    /**
     * Posiciona a imagem pelas coordenadas do próprio GeoTIFF.
     *
     * @return true se conseguiu â€” nesse caso quem chama NÃƒO deve cair no
     *         posicionamento manual centrado na tela
     */
    private boolean applyGeoreference(File f, ImageLayer camada) {
        if (!project.isMapMode() || !Settings.geotiffAuto() || camada == null) return false;

        // Fuso escolhido à mão numa carga anterior deste projeto: aplica direto,
        // sem perguntar de novo a cada abertura.
        // O fuso escolhido \u00e0 m\u00e3o fica na CAMADA: cada voo pode ter
        // sido entregue num CRS, e guardar um s\u00f3 no projeto fazia a
        // segunda imagem herdar o fuso da primeira.
        GeoTiffReader.UtmOverride override = camada.getUtmZone() > 0
                ? new GeoTiffReader.UtmOverride(camada.getUtmZone(), camada.isUtmSouth())
                : null;

        GeoTiffReader.Bounds b;
        try {
            var opt = GeoTiffReader.read(f, override);
            if (opt.isEmpty()) return false;       // imagem comum, sem georreferência
            b = opt.get();
        } catch (GeoTiffReader.NotGeoreferenced ex) {
            Log.warn("GeoTIFF nao utilizavel (%s): EPSG=%d â€” %s",
                    f.getName(), ex.epsg(), ex.getMessage());
            if (ex.modelBounds() != null) {
                Log.warn("  coordenadas cruas do arquivo: X %.2f..%.2f  Y %.2f..%.2f",
                        ex.modelBounds()[0], ex.modelBounds()[2],
                        ex.modelBounds()[1], ex.modelBounds()[3]);
            }

            // Se os números têm cara de UTM, o sistema pode ser informado à
            // mão â€” o catálogo EPSG é grande demais para enumerar, mas o fuso
            // o usuário sabe (ou confere pela latitude/longitude resultante).
            if (ex.looksLikeUtm()) {
                double hintLat = project.isMapMode() ? mapPane.centerLat() : project.getViewLat();
                double hintLon = project.isMapMode() ? mapPane.centerLon() : project.getViewLon();
                var escolhido = GeoTiffCrsDialog.show(mainWindow(), f.getName(), ex,
                        hintLat, hintLon);
                if (escolhido != null) {
                    camada.setUtmZone(escolhido.zone());
                    camada.setUtmSouth(escolhido.south());
                    Log.info("Fuso informado manualmente para %s: UTM %d%s",
                            f.getName(), escolhido.zone(), escolhido.south() ? "S" : "N");
                    return applyGeoreference(f, camada);   // tenta de novo com a escolha
                }
                return false;
            }

            Alert a = new Alert(Alert.AlertType.WARNING);
            a.initOwner(mainWindow());
            a.setTitle("Georreferência não utilizada");
            a.setHeaderText("A imagem tem coordenadas, mas não consegui aplicá-las");
            a.setContentText(ex.getMessage()
                    + "\n\nA imagem foi encaixada sobre os pontos para ajuste manual."
                    + "\n\nO detalhe técnico também foi registrado no log "
                    + "(Ferramentas > Log).");
            a.showAndWait();
            return false;
        }

        ImageOverlay o = camada.getOverlay();
        double wx1 = Mercator.worldX(b.minLon());
        double wx2 = Mercator.worldX(b.maxLon());
        // Y do mundo cresce para o sul: a latitude MAIOR vira o menor Y.
        double wy1 = Mercator.worldY(b.maxLat());
        double wy2 = Mercator.worldY(b.minLat());

        o.setX(Math.min(wx1, wx2));
        o.setY(Math.min(wy1, wy2));
        o.setWidth(Math.abs(wx2 - wx1));
        o.setHeight(Math.abs(wy2 - wy1));
        o.setVisible(true);
        o.setOpacity(Settings.imageDefaultOpacity());
        if (Settings.geotiffLockAfter()) o.setLocked(true);
        camada.setGeoreferenced(true);

        atualizarCamadas();
        // Leva a câmera até a imagem: não adianta posicionar certo se o
        // usuário continua olhando para o outro lado do planeta.
        mapPane.fitToWorldRect(o.getX(), o.getY(), o.getWidth(), o.getHeight());

        String msg = "Imagem posicionada pelo GeoTIFF (" + b.crs() + ").";
        setStatus(b.warning() == null ? msg : msg + " " + b.warning());
        Log.info("Imagem georreferenciada: %s, %s", f.getName(), b.crs());
        if (b.warning() != null) Log.warn("GeoTIFF: %s", b.warning());
        return true;
    }

    private void placeOverlayIfNeeded(ImageLayer camada) {
        if (!project.isMapMode() || camada == null) return;
        ImageOverlay o = camada.getOverlay();
        if (o.isPlaced()) return;

        double aspect = mapPane.imageAspectRatio();
        o.setOpacity(Settings.imageDefaultOpacity());

        // Prioridade: os EQUIPAMENTOS. Eles estão em coordenada real e não se
        // movem; a imagem sem georreferência é que vai até eles. Mover a
        // câmera até a imagem, como era antes, tirava os pontos de vista.
        var pts = project.getPoints();
        if (!pts.isEmpty()) {
            double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE;
            double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
            for (NetworkPoint np : pts) {
                minX = Math.min(minX, np.getX()); maxX = Math.max(maxX, np.getX());
                minY = Math.min(minY, np.getY()); maxY = Math.max(maxY, np.getY());
            }

            // Com margem, para os pontos das bordas não ficarem na quina da
            // imagem. Ponto único (ou todos juntos) não define extensão, então
            // cai num tamanho de bairro.
            double needW = Math.max((maxX - minX) * 1.3, 500);
            double needH = Math.max((maxY - minY) * 1.3, 500);

            // Mantém a proporção e garante que a imagem cubra todos os pontos.
            double w = (needW / needH > aspect) ? needW : needH * aspect;
            o.placeCentered((minX + maxX) / 2, (minY + maxY) / 2, w, aspect);

            Log.info("Imagem posicionada sobre os %d ponto(s) do projeto: "
                    + "%.0fx%.0f m em (%.0f, %.0f)",
                    pts.size(), o.getWidth(), o.getHeight(), o.getX(), o.getY());
            setStatus("Imagem encaixada sobre os pontos do projeto. "
                    + "Use Exibir > Imagem de fundo > Ajustar sobre o mapa para alinhar.");
            return;
        }

        // Sem pontos não há o que priorizar: centraliza na área visível.
        Point2D c = mapPane.viewCenterWorld();
        double span = mapPane.viewWorldWidth() * 0.6;
        if (span <= 0) return;
        o.placeCentered(c.getX(), c.getY(), span, aspect);
        Log.info("Imagem posicionada no centro da tela (projeto sem pontos): "
                + "%.0fx%.0f m em (%.0f, %.0f)",
                o.getWidth(), o.getHeight(), o.getX(), o.getY());
    }

    @FXML private void onLoadProject() {
        FileChooser fc = new FileChooser();
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Radio Mapper (*.rmap)", "*.rmap"));
        File f = fc.showOpenDialog(mapPane.getScene().getWindow());
        if (f == null) return;
        try {
            project = ProjectIO.load(f);
            refreshAll();
            Settings.setLastProject(f.getAbsolutePath());
            autoSaver.setTarget(f);
            int totalRadios = project.getPoints().stream().mapToInt(p -> p.getRadios().size()).sum();
            setStatus("Projeto carregado: " + f.getName());
            Log.info("Projeto carregado: %s (%d pontos, %d rádios, %d links)",
                    f.getAbsolutePath(), project.getPoints().size(), totalRadios, project.getLinks().size());
            loadProjectImageAsync(true);
            loadProjectPlyAsync();
        } catch (Exception ex) {
            Log.error("Falha ao carregar %s: %s", f.getAbsolutePath(), ex.getMessage());
            error("Falha ao carregar", ex.getMessage());
        }
    }

    @FXML private void onSaveProject() {
        FileChooser fc = new FileChooser();
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Radio Mapper (*.rmap)", "*.rmap"));
        File f = fc.showSaveDialog(mapPane.getScene().getWindow());
        if (f == null) return;
        try {
            captureView();
            ProjectIO.save(project, f);
            Settings.setLastProject(f.getAbsolutePath());
            autoSaver.setTarget(f);   // dali em diante o auto-save grava aqui
            setStatus("Salvo: " + f.getName());
            Log.info("Projeto salvo: %s", f.getAbsolutePath());
        } catch (Exception ex) {
            Log.error("Falha ao salvar %s: %s", f.getAbsolutePath(), ex.getMessage());
            error("Falha ao salvar", ex.getMessage());
        }
    }

    @FXML private void onAddPoint() {
        setStatus("Clique no mapa para posicionar o novo ponto (ESC cancela).");
        mapPane.enterPlacePointMode(this::createPointAt);
    }

    /**
     * Pergunta o nome e cria o ponto na coordenada informada. Serve tanto ao
     * modo "clique para posicionar" quanto ao "criar ponto aqui" do menu de
     * contexto â€” o segundo é um clique a menos para o mesmo resultado.
     */
    private void createPointAt(Point2D world) {
        TextInputDialog dlg = new TextInputDialog("Ponto " + (project.getPoints().size() + 1));
        dlg.initOwner(mainWindow());
        dlg.setHeaderText("Nome do ponto de rede");
        dlg.setContentText("Posição: " + describePosition(world));
        Optional<String> r = dlg.showAndWait();
        if (r.isEmpty() || r.get().isBlank()) {
            setStatus("Cancelado.");
            return;
        }
        NetworkPoint np = new NetworkPoint(r.get(), world.getX(), world.getY());
        project.getPoints().add(np);
        refreshAll();
        pointsList.getSelectionModel().select(np);
        setStatus(String.format("Ponto \"%s\" criado em %s.", r.get(), describePosition(world)));
        Log.info("Ponto criado: %s em %s", r.get(), describePosition(world));
    }

    /**
     * Posição em linguagem humana. Em modo mapa, metros de Mercator não dizem
     * nada a ninguém â€” o que se confere contra um GPS é latitude/longitude.
     */
    private String describePosition(Point2D world) {
        if (project.isMapMode()) {
            return String.format(java.util.Locale.US, "%.6f, %.6f",
                    Mercator.latOfWorldY(world.getY()), Mercator.lonOfWorldX(world.getX()));
        }
        return String.format("(%.0f, %.0f)", world.getX(), world.getY());
    }

    /** Arrasta o mapa até o ponto selecionado na lista. */
    @FXML private void onLocatePoint() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        if (np == null) {
            setStatus("Selecione um ponto na lista para localizá-lo.");
            return;
        }
        locatePoint(np);
    }

    /**
     * Move um ponto para uma coordenada digitada, em vez de arrastar.
     *
     * Arrastar é impreciso quando a coordenada veio de um GPS ou de um
     * relatório. Se o ponto faz parte de uma seleção múltipla, o grupo inteiro
     * anda junto, preservando o arranjo relativo entre eles.
     */
    /** Abre a tela de coordenadas do ponto: copiar de la, ou colar para mover. */
    private void showPointCoords(NetworkPoint np) {
        if (np == null) { setStatus("Selecione um ponto."); return; }
        boolean mapa = project.isMapMode();
        PointCoordDialog.show(mainWindow(), np, mapa, elevation, (um, dois) -> {
            if (mapa) aplicarCoordenada(np, um, dois);
            else aplicarPixels(np, um, dois);
        });
    }

    @FXML private void onPointCoords() {
        showPointCoords(pointsList.getSelectionModel().getSelectedItem());
    }

    /** Copia a coordenada do ponto sem abrir tela nenhuma. */
    private void copyPointCoords(NetworkPoint np) {
        if (np == null) return;
        // Sem mapa base a posicao ainda existe, so nao e geografica.
        String txt = project.isMapMode()
                ? PointCoordDialog.decimal(
                        Mercator.latOfWorldY(np.getY()), Mercator.lonOfWorldX(np.getX()))
                : String.format(java.util.Locale.US, "%.0f, %.0f", np.getX(), np.getY());
        ClipboardContent cc = new ClipboardContent();
        cc.putString(txt);
        Clipboard.getSystemClipboard().setContent(cc);
        setStatus("Coordenadas de \"" + np.getName() + "\" copiadas: " + txt);
    }

    /**
     * Leva o ponto para a coordenada informada.
     *
     * Passa pelo mesmo caminho do arrasto no mapa â€” inclusive avisando o
     * perfil â€”, senao o painel de baixo continuaria mostrando o trajeto antigo
     * depois de mover por coordenada.
     */
    private void aplicarCoordenada(NetworkPoint np, double lat, double lon) {
        double novoX = Mercator.worldX(lon);
        double novoY = Mercator.worldY(lat);
        np.setX(novoX);
        np.setY(novoY);
        refreshAll();
        mapPane.locate(novoX, novoY);
        Radio sel = selectedRadio();
        if (sel != null) showProfile(sel);
        limparCacheDeAlcance();
        reabrir3D();
        refazerAlcanceDe(np);
        setStatus(String.format(java.util.Locale.US,
                "\"%s\" movido para %.6f, %.6f.", np.getName(), lat, lon));
        Log.info("Ponto \"%s\" movido por coordenada para %.6f, %.6f", np.getName(), lat, lon);
    }

    /**
     * Leva o ponto para uma posicao em pixels â€” o caso sem mapa base.
     *
     * Nao mexe no perfil nem no alcance simulado porque nenhum dos dois roda
     * em modo imagem: sem coordenada geografica nao ha relevo para consultar.
     */
    private void aplicarPixels(NetworkPoint np, double x, double y) {
        np.setX(x);
        np.setY(y);
        refreshAll();
        mapPane.locate(x, y);
        setStatus(String.format(java.util.Locale.US,
                "\"%s\" movido para x=%.0f, y=%.0f.", np.getName(), x, y));
        Log.info("Ponto \"%s\" movido por pixel para %.0f, %.0f", np.getName(), x, y);
    }

    private void movePointToCoords(NetworkPoint np) {
        if (!project.isMapMode()) {
            error("Sem mapa base", "Mover por coordenada exige mapa base: sem ele as "
                    + "posições são pixels da imagem, não latitude e longitude.");
            return;
        }
        double lat = Mercator.latOfWorldY(np.getY());
        double lon = Mercator.lonOfWorldX(np.getX());
        var alvo = GoToCoordDialog.show(mainWindow(), lat, lon, mapPane.currentZoom());
        if (alvo == null) return;

        double novoX = Mercator.worldX(alvo.lon());
        double novoY = Mercator.worldY(alvo.lat());
        double dx = novoX - np.getX(), dy = novoY - np.getY();

        var sel = mapPane.selectedPoints();
        if (sel.size() > 1 && sel.contains(np)) {
            for (NetworkPoint outro : new java.util.ArrayList<>(sel)) {
                outro.setX(outro.getX() + dx);
                outro.setY(outro.getY() + dy);
            }
            setStatus(String.format("%d pontos movidos junto com \"%s\".", sel.size(), np.getName()));
        } else {
            np.setX(novoX);
            np.setY(novoY);
            setStatus(String.format(java.util.Locale.US,
                    "\"%s\" movido para %.6f, %.6f.", np.getName(), alvo.lat(), alvo.lon()));
        }

        refreshAll();
        mapPane.locate(novoX, novoY);
        Log.info("Ponto \"%s\" movido para %.6f, %.6f", np.getName(), alvo.lat(), alvo.lon());
    }

    private void locatePoint(NetworkPoint np) {
        mapPane.locate(np.getX(), np.getY());
        mapPane.selectedPointProperty().set(np);
        setStatus("Localizado: " + np.getName() + "  " + describePosition(
                new Point2D(np.getX(), np.getY())) + ".");
    }

    @FXML private void onRenamePoint() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        if (np == null) return;
        TextInputDialog dlg = new TextInputDialog(np.getName());
        dlg.initOwner(mainWindow());
        dlg.setHeaderText("Novo nome do ponto");
        dlg.showAndWait().ifPresent(n -> { np.setName(n); pointsList.refresh(); });
    }

    @FXML private void onRemovePoint() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        if (np == null) return;
        project.getPoints().remove(np);
        refreshAll();
        Log.warn("Ponto removido: %s (%d rádios)", np.getName(), np.getRadios().size());
    }

    @FXML private void onAddRadio() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        if (np == null) { setStatus("Selecione um ponto primeiro."); return; }
        Radio r = new Radio();
        if (editRadio(r, np)) {
            np.getRadios().add(r);
            radiosObs.setAll(np.getRadios());
            refreshAllRadios();
            mapPane.redraw();
            Log.info("Rádio adicionado: %s @ %s no ponto \"%s\"", r.getVendor(), r.getHost(), np.getName());
        }
    }

    @FXML private void onEditRadio() {
        Radio r = radiosList.getSelectionModel().getSelectedItem();
        if (r == null) return;
        if (editRadio(r, null)) {
            radiosList.refresh();
            refreshAllRadios();
            mapPane.redraw();
            Log.info("Rádio editado: %s @ %s", r.getVendor(), r.getHost());
        }
    }

    /**
     * Rádio selecionado, olhando primeiro a lista do ponto e depois a lista
     * geral. As duas estão na tela ao mesmo tempo, e o usuário pode ter
     * selecionado em qualquer uma delas.
     */
    private Radio selectedRadio() {
        Radio r = radiosList.getSelectionModel().getSelectedItem();
        return r != null ? r : allRadiosList.getSelectionModel().getSelectedItem();
    }

    @FXML private void onOpenRadioBrowser() {
        Radio r = selectedRadio();
        if (r == null) {
            setStatus("Selecione um rádio para abrir no navegador.");
            return;
        }
        if (r.getHost() == null || r.getHost().isBlank()) {
            setStatus("Este rádio não tem host/IP cadastrado.");
            return;
        }
        openRadioInBrowser(r);
    }

    /** Ações de rádio no clique direito, para as duas listas. */
    private ContextMenu buildRadioListMenu(Radio r) {
        ContextMenu menu = new ContextMenu();

        MenuItem edit = new MenuItem("Editar rádio...");
        edit.setOnAction(e -> {
            NetworkPoint at = project.findPointOfRadio(r.getId()).orElse(null);
            if (editRadio(r, at)) {
                refreshAllRadios();
                radiosList.refresh();
                mapPane.redraw();
            }
        });

        MenuItem browser = new MenuItem("Abrir no navegador");
        browser.setDisable(r.getHost() == null || r.getHost().isBlank());
        browser.setOnAction(e -> openRadioInBrowser(r));

        MenuItem stations = new MenuItem("Estações conectadas...");
        stations.setDisable(r.getHost() == null || r.getHost().isBlank());
        stations.setOnAction(e -> RadioConnectionsDialog.show(r, project, mainWindow()));

        menu.getItems().addAll(edit, browser, stations);
        return menu;
    }

    /** Liga o menu de contexto numa lista de rádios. */
    private void installRadioMenu(ListView<Radio> list) {
        list.setContextMenu(null);
        list.setOnContextMenuRequested(ev -> {
            Radio r = list.getSelectionModel().getSelectedItem();
            if (r == null) return;
            Menus.mostrar(buildRadioListMenu(r), list, ev.getScreenX(), ev.getScreenY());
            ev.consume();
        });
    }

    // ------------------------ Roteadores ------------------------

    @FXML private void onAddRouter() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        if (np == null) { setStatus("Selecione um ponto primeiro."); return; }
        var rt = new com.colmeia.radiomapper.model.Router();
        if (RouterDialog.show(mainWindow(), rt, np.getName())) {
            np.getRouters().add(rt);
            routersObs.setAll(np.getRouters());
            setStatus("Roteador adicionado: " + rt.displayName());
            Log.info("Roteador adicionado: %s @ %s no ponto \"%s\"",
                    rt.displayName(), rt.getHost(), np.getName());
        }
    }

    @FXML private void onEditRouter() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        var rt = routersList.getSelectionModel().getSelectedItem();
        if (rt == null) { setStatus("Selecione um roteador."); return; }
        if (RouterDialog.show(mainWindow(), rt, np == null ? "" : np.getName())) {
            routersList.refresh();
            setStatus("Roteador atualizado: " + rt.displayName());
        }
    }

    @FXML private void onRouterTraffic() {
        var rt = routersList.getSelectionModel().getSelectedItem();
        if (rt == null) { setStatus("Selecione um roteador."); return; }
        if (rt.getInterfaces().isEmpty()) {
            setStatus("Este roteador ainda n\u00e3o teve as interfaces lidas \u2014 "
                    + "abra Editar e use \"Ler interfaces\".");
            return;
        }
        TrafficMonitorDialog.show(mainWindow(), rt, rt.getInterfaces().get(0).getName());
    }

    @FXML private void onRemoveRouter() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        var rt = routersList.getSelectionModel().getSelectedItem();
        if (np == null || rt == null) return;
        np.getRouters().remove(rt);
        routersObs.setAll(np.getRouters());
        Log.warn("Roteador removido: %s @ %s do ponto \"%s\"",
                rt.displayName(), rt.getHost(), np.getName());
    }

    @FXML private void onRemoveRadio() {
        NetworkPoint np = pointsList.getSelectionModel().getSelectedItem();
        Radio r = radiosList.getSelectionModel().getSelectedItem();
        if (np == null || r == null) return;
        np.getRadios().remove(r);
        radiosObs.setAll(np.getRadios());
        refreshAllRadios();
        Log.warn("Rádio removido: %s @ %s do ponto \"%s\"", r.getVendor(), r.getHost(), np.getName());
    }

    @FXML private void onSync() {
        if (syncing.get()) { setStatus("Já sincronizando..."); return; }
        setStatus("Sincronizando rádios...");
        new Thread(this::syncOnce, "manual-sync").start();
    }

    @FXML private void onToggleAuto() {
        Settings.setAutoSync(autoSyncMenu.isSelected());
        if (autoSyncMenu.isSelected()) startAuto();
        else stopAuto();
    }

    private void startAuto() {
        stopAuto();
        int interval = Settings.autoSyncIntervalSec();
        autoTask = scheduler.scheduleWithFixedDelay(
                this::syncOnce, 0, interval, TimeUnit.SECONDS);
        setStatus("Auto-sincronização ligada (a cada " + interval + "s).");
    }

    private void stopAuto() {
        if (autoTask != null) { autoTask.cancel(false); autoTask = null; }
    }

    /** Executa uma rodada de sondagem na thread chamadora. Anti-overlap. */
    /**
     * Uma rodada de sondagem.
     *
     * Engole qualquer exceção de propósito: isto roda dentro de um
     * {@code scheduleWithFixedDelay}, que CANCELA a tarefa se ela lançar. Sem
     * esta rede, um erro isolado numa rodada desligava a auto-sincronização
     * em silêncio, e o usuário só descobriria quando percebesse que os status
     * pararam de atualizar.
     */
    private void syncOnce() {
        if (!syncing.compareAndSet(false, true)) return;
        try {
            syncOnceUnguarded();
        } catch (Throwable ex) {
            Log.error("Falha na sincronizacao: %s: %s",
                    ex.getClass().getSimpleName(), ex.getMessage());
        } finally {
            syncing.set(false);
        }
    }

    private void syncOnceUnguarded() {
        {
            TopologyBuilder.Result res = TopologyBuilder.refresh(project);

            // O historico vem ANTES da notificacao, e nao depende dela estar
            // ligada: e dele que sai "caiu as 03:12, estava online ha 4 dias".
            RadioHistory.INSTANCE.observe(project);

            // Avalia quedas/retornos aqui mesmo, ainda fora da thread do
            // JavaFX: o envio do e-mail pode demorar e nao pode travar a UI.
            NotificationService.INSTANCE.onSyncCompleted(project);

            int threshold = Settings.signalThresholdDbm();
            int weak = 0;
            for (Link l : project.getLinks()) {
                if (l.isStale()) continue;
                int s = l.getDisplaySignalDbm();
                if (s != 0 && s < threshold) weak++;
            }
            final int weakCount = weak;
            Platform.runLater(() -> {
                String base = String.format("[%s] %d rádios (%d down), %d enlaces ativos",
                        LocalTime.now().format(HHMMSS),
                        res.totalRadios, res.radiosDown, res.linksActive);
                if (res.linksStale > 0) {
                    base += String.format(", %d removidos", res.linksStale);
                }
                if (weakCount > 0) {
                    base += String.format(", %d fracos (< %d dBm)", weakCount, threshold);
                }
                setStatus(base + ".");
                mapPane.redraw();
                radiosList.refresh();
                pointsList.refresh();
                refreshAllRadios();
            });
        }
    }

    /**
     * Grava a visão atual no projeto, para reabrir onde o usuário parou.
     * Só faz sentido em modo mapa â€” em modo imagem o enquadramento vem da
     * própria imagem.
     */
    private void captureView() {
        if (!project.isMapMode()) return;
        double lat = mapPane.centerLat();
        double lon = mapPane.centerLon();
        int zoom = mapPane.currentZoom();
        project.setViewLat(lat);
        project.setViewLon(lon);
        project.setViewZoom(zoom);
        // Tambem nas preferencias: e o que faz um projeto NOVO abrir na regiao
        // onde se estava trabalhando, em vez de no centro do Brasil.
        Settings.setLastView(lat, lon, zoom);
    }

    /**
     * Chamado pelo App.stop() ao fechar a janela.
     *
     * Cada etapa é isolada: uma falha em qualquer uma delas não pode impedir
     * as seguintes. Antes, uma exceção aqui abortava o resto â€” sessões SSH
     * ficavam abertas, o histórico não era gravado e o arquivo de log nem
     * chegava a ser fechado.
     */
    public void shutdown() {
        step("gravar enquadramento", this::captureView);
        step("auto-save final", autoSaver::stop);
        step("parar auto-sync", () -> { stopAuto(); scheduler.shutdownNow(); });
        step("encerrar sondagem", TopologyBuilder::shutdown);
        step("fechar sessoes SSH", SshSessionPool.INSTANCE::closeAll);
        step("encerrar cache de tiles", TileCache.INSTANCE::shutdown);
        step("encerrar relevo", TerrainTiles.INSTANCE::shutdown);
        step("encerrar notificacoes", NotificationService.INSTANCE::shutdown);
        // Grava as ultimas amostras antes de morrer: o flush periodico pode
        // estar a ate 20s da ultima medida.
        step("encerrar monitor de ping", com.colmeia.radiomapper.ping.PingMonitor.INSTANCE::shutdown);
        step("gravar historico", RadioHistory.INSTANCE::flush);
    }

    private void step(String what, Runnable action) {
        try {
            action.run();
        } catch (Throwable ex) {
            Log.warn("Falha ao %s no encerramento: %s: %s",
                    what, ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private void setStatus(String s) { statusLabel.setText(s); }

    /** Atualiza a barra com a contagem de enlaces abaixo do limite atual. */
    private void refreshWeakStatus() {
        int threshold = Settings.signalThresholdDbm();
        int weak = 0, active = 0;
        for (Link l : project.getLinks()) {
            if (l.isStale()) continue;
            active++;
            int s = l.getDisplaySignalDbm();
            if (s != 0 && s < threshold) weak++;
        }
        setStatus(String.format("Limite: %d dBm â€” %d enlaces ativos, %d abaixo do limite.",
                threshold, active, weak));
    }

    private Window mainWindow() {
        return mapPane.getScene() == null ? null : mapPane.getScene().getWindow();
    }

    boolean editRadio(Radio r, NetworkPoint at) {
        return editRadio(r, at, false);
    }

    /**
     * Abre o RadioDialog com preview de feixe ativo: enquanto o usuário
     * mexe nos spinners/bússola, o feixe é redesenhado no mapa em tempo
     * real. Se o rádio ainda não estiver vinculado a um ponto (fluxo
     * "Adicionar rádio"), passe explicitamente o ponto destino em {@code at}.
     * Com {@code focusBeamTab=true} a aba "Feixe" já vem selecionada.
     */
    boolean editRadio(Radio r, NetworkPoint at, boolean focusBeamTab) {
        NetworkPoint pt = at != null ? at : project.findPointOfRadio(r.getId()).orElse(null);
        if (pt != null) mapPane.beginBeamPreview(r, pt);
        try {
            // pt vai explicito: num radio recem-criado ele ainda nao esta no
            // projeto, e so quem chamou sabe para qual ponto ele vai.
            return RadioDialog.show(r, mainWindow(), mapPane::redrawBeams, focusBeamTab, project, pt);
        } finally {
            mapPane.endBeamPreview();
        }
    }

    /** Menu de clique direito sobre o feixe. */
    private ContextMenu buildBeamContextMenu(NetworkPoint np, Radio r) {
        ContextMenu menu = new ContextMenu();

        String label = (r.getName() == null || r.getName().isBlank())
                ? (r.getHost() == null || r.getHost().isBlank() ? "(rádio)" : r.getHost())
                : r.getName();
        MenuItem header = new MenuItem(label + "  ·  feixe");
        header.setDisable(true);

        MenuItem editBeam = new MenuItem("Editar feixe...");
        editBeam.setOnAction(e -> {
            if (editRadio(r, np, true)) {
                radiosList.refresh();
                refreshAllRadios();
                mapPane.redraw();
            }
        });

        MenuItem hideBeam = new MenuItem("Ocultar este feixe");
        hideBeam.setOnAction(e -> {
            r.setBeamVisible(false);
            mapPane.redrawBeams();
            Log.info("Feixe ocultado: %s @ %s (ponto \"%s\")",
                    r.getVendor(), r.getHost(), np.getName());
        });

        MenuItem simular = new MenuItem("Simular alcance real...");
        simular.setOnAction(e -> simulateBeamOf(r));

        MenuItem planejar = new MenuItem("Planejar enlace a partir daqui...");
        planejar.setOnAction(e -> onPlannedLinks());

        // Tambem aqui, e nao so no menu do ponto: quem esta olhando o feixe de
        // um radio ja sabe de QUAL radio se trata, e ter de fechar o menu,
        // clicar no ponto e escolher o radio de novo numa lista e' pedir duas
        // vezes a mesma coisa.
        MenuItem alcance = new MenuItem("APs ao alcance deste rádio...");
        alcance.setOnAction(e -> ApsAoAlcanceDialog.show(r, np, project,
                elevation, mainWindow()));

        menu.getItems().addAll(header, new SeparatorMenuItem(), editBeam, hideBeam,
                new SeparatorMenuItem(), simular, planejar, alcance);

        // Tirar o lobo DESTE radio. Com varios simulados a tela vira uma
        // mancha so' e nao da' para dizer de quem e' cada um; a saida e' tirar
        // um de cada vez ate sobrar o que interessa. So' aparece se este radio
        // tiver lobo -- item morto em menu e' ruido.
        if (mapPane.simulatedCoverage(r.getId()) != null) {
            MenuItem tirarAlcance = new MenuItem("Remover o alcance simulado deste rádio");
            tirarAlcance.setOnAction(e -> removerAlcanceDe(r));
            menu.getItems().add(tirarAlcance);
        }
        return menu;
    }

    private void error(String header, String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR);
        a.initOwner(mainWindow());
        a.setHeaderText(header);
        a.setContentText(msg);
        a.showAndWait();
    }
}
