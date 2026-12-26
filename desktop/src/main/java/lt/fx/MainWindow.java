package lt.fx;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.input.*;
import javafx.scene.layout.*;
import javafx.stage.Stage;

import java.net.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class MainWindow {
    private final Stage stage;
    final EngineClient client;
    private final ExecutorService workers = Executors.newFixedThreadPool(RuntimeProfile.uiWorkerCount(), r -> {
        Thread t = new Thread(r, "kitsunelink-ui-worker"); t.setDaemon(true); return t;
    });
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "kitsunelink-state-poll"); t.setDaemon(true); return t;
    });
    private final AtomicBoolean polling = new AtomicBoolean();
    private final VBox root = new VBox(0);
    private final Label status = new Label("Connecting to your devices…");
    private final Label networkStatus = new Label("Connecting");
    private final VBox navigation = new VBox(5);
    private final java.util.List<Label> groupCaptions = new java.util.ArrayList<>();
    private final Label navCaption = new Label("WORKSPACE");
    private final Label localLabel = new Label("LOCAL NETWORK");
    private final Label privacy = new Label("Private · Encrypted");
    private final Separator navDivider = new Separator();
    private final Map<String, String> navGlyphs = new LinkedHashMap<>();
    private final StackPane pageHost = new StackPane();
    private final Map<String, javafx.scene.Node> pages = new LinkedHashMap<>();
    private final Map<String, Button> navButtons = new LinkedHashMap<>();
    private final Map<String, Integer> navBadges = new HashMap<>();
    private boolean compactNav;
    private String selectedPage = "Dashboard";
    private final DesktopTabs.DashboardTab dashboard;
    private final DesktopTabs.DevicesTab devices;
    private final DesktopTabs.TransfersTab transfers;
    private final DesktopTabs.BrowseTab browse;
    private final DesktopTabs.ClipboardTab clipboard;
    private final DesktopTabs.SharesTab shares;
    private final DesktopTabs.SyncTab sync;
    private final PhoneTab phone;
    private final DesktopTabs.SettingsTab settings;
    private final DesktopTabs.HistoryTab history;
    private final DesktopTabs.DiagnosticsTab diagnostics;
    private volatile long lastEngineRoundTripMs = -1;
    private Map<String, Object> latestState;
    private String themeChoice;
    private ScheduledFuture<?> pollingTask;
    private boolean engineFailureActive;
    private long engineFailureSince;

    public MainWindow(Stage stage, EngineClient client) {
        this.stage = stage;
        this.client = client;
        this.dashboard = new DesktopTabs.DashboardTab(this);
        this.devices = new DesktopTabs.DevicesTab(this);
        this.transfers = new DesktopTabs.TransfersTab(this);
        this.browse = new DesktopTabs.BrowseTab(this);
        this.clipboard = new DesktopTabs.ClipboardTab(this);
        this.shares = new DesktopTabs.SharesTab(this);
        this.sync = new DesktopTabs.SyncTab(this);
        this.phone = new PhoneTab(this);
        this.settings = new DesktopTabs.SettingsTab(this);
        this.history = new DesktopTabs.HistoryTab(this);
        this.diagnostics = new DesktopTabs.DiagnosticsTab(this);

        HBox header = new HBox(12);
        header.getStyleClass().add("app-header");
        header.setAlignment(Pos.CENTER_LEFT);
        header.setPadding(new Insets(18, 22, 16, 22));
        Label mark = new Label("⇄"); mark.getStyleClass().add("brand-mark");
        VBox branding = new VBox(2);
        Label title = new Label("KitsuneLink"); title.getStyleClass().add("app-title");
        Label subtitle = new Label("Private, encrypted transfers on your network"); subtitle.getStyleClass().add("subtitle");
        branding.getChildren().addAll(title, subtitle);
        Region spacer = new Region(); HBox.setHgrow(spacer, Priority.ALWAYS);
        networkStatus.getStyleClass().add("network-pill");
        Button sendFiles = new Button("＋  Send files");
        sendFiles.getStyleClass().add("primary-action");
        sendFiles.setTooltip(new Tooltip("Choose files to send to a trusted device"));
        sendFiles.setOnAction(e -> {
            List<Path> selected = UiSupport.chooseFiles(stage, "Choose files to send");
            if (!selected.isEmpty() && !devices.sendPaths(selected)) setStatus("Choose a trusted device before sending files");
        });
        header.getChildren().addAll(mark, branding, spacer, sendFiles, networkStatus);

        addPage("Dashboard", "◫", dashboard);
        addPage("Devices", "⌂", devices);
        addPage("Transfers", "⇅", transfers);
        addPage("Browse", "▤", browse);
        addPage("Clipboard", "▣", clipboard);
        addPage("Phone", "☎", phone);
        addPage("My shares", "◇", shares);
        addPage("Sync", "⟳", sync);
        addPage("History", "◷", history);
        addPage("Settings", "⚙", settings);
        addPage("Diagnostics", "▥", diagnostics);

        navigation.getStyleClass().add("sidebar");
        navigation.setPadding(new Insets(18, 12, 18, 12));
        navigation.setMinWidth(208);
        navigation.setPrefWidth(218);
        navCaption.getStyleClass().add("nav-caption");
        navigation.getChildren().add(navCaption);
        String[][] groups = {
            {null, "Dashboard", "Devices", "Transfers", "History"},
            {"TOOLS", "Browse", "Clipboard", "Phone", "My shares", "Sync"},
            {"SYSTEM", "Settings", "Diagnostics"}};
        for (String[] group : groups) {
            if (group[0] != null) {
                Label cap = new Label(group[0]); cap.getStyleClass().add("nav-caption");
                groupCaptions.add(cap);
                navigation.getChildren().add(cap);
            }
            for (int i = 1; i < group.length; i++) navigation.getChildren().add(navButtons.get(group[i]));
        }
        Region navSpacer = new Region(); VBox.setVgrow(navSpacer, Priority.ALWAYS);
        localLabel.getStyleClass().add("nav-caption");
        privacy.getStyleClass().add("sidebar-footnote");
        navigation.getChildren().addAll(navSpacer, navDivider, localLabel, privacy);
        pageHost.getStyleClass().add("page-host");
        pageHost.getChildren().setAll(pages.get("Dashboard"));
        HBox workspace = new HBox(0, navigation, pageHost);
        HBox.setHgrow(pageHost, Priority.ALWAYS);
        VBox.setVgrow(workspace, Priority.ALWAYS);

        HBox footer = new HBox(10, new Label("●"), status);
        footer.setAlignment(Pos.CENTER_LEFT);
        footer.setPadding(new Insets(9, 18, 9, 18));
        footer.getStyleClass().add("status-bar");

        root.getChildren().addAll(header, workspace, footer);
        root.getStyleClass().add("app-root");
        selectPage("Dashboard");
        stage.widthProperty().addListener((obs, oldWidth, newWidth) -> updateNavigation(newWidth.doubleValue()));
        updateNavigation(stage.getWidth());

        root.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.isControlDown() && !event.isAltDown() && !event.isShiftDown()) {
                String target = switch (event.getCode()) {
                    case DIGIT1, NUMPAD1 -> "Dashboard";
                    case DIGIT2, NUMPAD2 -> "Devices";
                    case DIGIT3, NUMPAD3 -> "Transfers";
                    case DIGIT4, NUMPAD4 -> "Browse";
                    case DIGIT5, NUMPAD5 -> "Clipboard";
                    case DIGIT6, NUMPAD6 -> "My shares";
                    case DIGIT7, NUMPAD7 -> "Sync";
                    case DIGIT8, NUMPAD8 -> "History";
                    case DIGIT9, NUMPAD9 -> "Settings";
                    case DIGIT0, NUMPAD0 -> "Diagnostics";
                    default -> null;
                };
                if (target != null) { selectPage(target); event.consume(); }
            }
        });

        root.setOnDragOver(event -> {
            if (event.getDragboard().hasFiles()) event.acceptTransferModes(TransferMode.COPY);
            event.consume();
        });
        root.setOnDragDropped(event -> {
            List<Path> paths = event.getDragboard().getFiles().stream().map(java.io.File::toPath).toList();
            boolean ok = !paths.isEmpty() && devices.sendPaths(paths);
            event.setDropCompleted(ok); event.consume();
        });
    }

    private void addPage(String name, String glyph, Parent content) {
        ScrollPane scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setFitToHeight(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        scroll.getStyleClass().add("page-scroll");
        pages.put(name, scroll);
        navGlyphs.put(name, glyph);
        Button b = new Button(glyph + "   " + name);
        b.getStyleClass().add("nav-button");
        b.setMaxWidth(Double.MAX_VALUE);
        b.setAlignment(Pos.CENTER_LEFT);
        b.setOnAction(e -> selectPage(name));
        b.setTooltip(new Tooltip(name));
        b.setAccessibleText(name);
        navButtons.put(name, b);
    }

    private void updateNavigation(double width) {
        boolean compact = width > 0 && width < 1040;
        navigation.setMinWidth(compact ? 68 : 208);
        navigation.setPrefWidth(compact ? 72 : 218);
        navCaption.setVisible(!compact); navCaption.setManaged(!compact);
        localLabel.setVisible(!compact); localLabel.setManaged(!compact);
        privacy.setVisible(!compact); privacy.setManaged(!compact);
        navDivider.setVisible(!compact); navDivider.setManaged(!compact);
        for (Label cap : groupCaptions) { cap.setVisible(!compact); cap.setManaged(!compact); }
        navButtons.forEach((name, button) -> {
            compactNav = compact;
            button.setText(navText(name));
            button.setAlignment(compact ? Pos.CENTER : Pos.CENTER_LEFT);
            button.setTooltip(new Tooltip(name));
        });
    }

    private void selectPage(String name) {
        selectedPage = name;
        pageHost.getChildren().setAll(pages.get(name));
        navButtons.forEach((key, button) -> {
            button.getStyleClass().remove("nav-button-selected");
            if (key.equals(name)) button.getStyleClass().add("nav-button-selected");
        });
        if ("History".equals(name)) history.refresh();
    }

    public Parent root() { return root; }
    Stage stage() { return stage; }
    Map<String, Object> latestState() { return latestState; }
    long lastEngineRoundTripMs() { return lastEngineRoundTripMs; }
    private static java.util.prefs.Preferences appearancePrefs() { return java.util.prefs.Preferences.userNodeForPackage(MainWindow.class); }
    public String savedTheme() { return appearancePrefs().get("theme", "system"); }
    public String savedAccent() { return appearancePrefs().get("accent", "#168F83"); }
    public boolean keepRunningInBackground() { return appearancePrefs().getBoolean("keepRunningInBackground", true); }
    public void setKeepRunningInBackground(boolean value) { appearancePrefs().putBoolean("keepRunningInBackground", value); }

    private String navText(String name) {
        int n = navBadges.getOrDefault(name, 0);
        String glyph = navGlyphs.getOrDefault(name, "");
        if (compactNav) return n > 0 ? glyph + " " + n : glyph;
        return glyph + "   " + name + (n > 0 ? "   (" + n + ")" : "");
    }

    /** Shows a small count next to a navigation entry (0 clears it). */
    void setBadge(String page, int count) {
        Platform.runLater(() -> {
            Button b = navButtons.get(page);
            if (b == null) return;
            navBadges.put(page, count);
            b.setText(navText(page));
        });
    }

    /** Make the window visible and in front (it may be hidden because the app keeps running in the background). */
    void bringToFront() {
        Platform.runLater(() -> {
            if (!stage.isShowing()) stage.show();
            stage.setIconified(false);
            stage.toFront();
            stage.requestFocus();
        });
    }

    private final List<Path> queuedSends = new ArrayList<>();
    private javafx.animation.PauseTransition sendDebounce;

    /**
     * Files handed over by the file manager's "Send with KitsuneLink". Explorer starts one launch per selected file,
     * so paths arriving within a moment of each other are gathered into one send.
     */
    void queueSend(List<Path> paths) {
        Platform.runLater(() -> {
            queuedSends.addAll(paths);
            if (sendDebounce == null) {
                sendDebounce = new javafx.animation.PauseTransition(javafx.util.Duration.millis(1200));
                sendDebounce.setOnFinished(e -> {
                    List<Path> batch = new ArrayList<>(queuedSends);
                    queuedSends.clear();
                    if (batch.isEmpty()) return;
                    bringToFront();
                    devices.sendPathsPickDevice(batch);
                });
            }
            sendDebounce.playFromStart();
        });
    }

    /** A command from another launch of the app or from the engine's tray menu (see lt.UiLink). */
    void handleUiCommand(String command) {
        if (command.equals("SHOW")) bringToFront();
        else if (command.equals("QUIT")) Platform.runLater(() -> { stopPolling(); Platform.exit(); });
        else if (command.startsWith("SEND ")) queueSend(lt.UiLink.decodeSend(command));
    }


    // ---- right-click "Send with KitsuneLink" ----
    private static java.util.prefs.Preferences prefs() { return java.util.prefs.Preferences.userNodeForPackage(MainWindow.class); }
    private static String launcherPath() { return System.getProperty("jpackage.app-path"); }

    /** Only the installed app has a launcher the file manager can call. */
    boolean contextMenuAvailable() { return launcherPath() != null && new lt.ContextMenu().supported(); }

    /** The first time the installed app runs, add the right-click entry (it can be removed in Settings). */
    void installContextMenuFirstRun() {
        if (!contextMenuAvailable() || prefs().getBoolean("contextMenuOffered", false)) return;
        prefs().putBoolean("contextMenuOffered", true);
        async(() -> new lt.ContextMenu().install(Path.of(launcherPath())),
                msg -> setStatus("Right-click menu: " + msg + ". You can turn this off in Settings."),
                ex -> setStatus("Could not add the right-click menu: " + shortError(ex)));
    }

    void queryContextMenu(Consumer<Boolean> result) {
        async(() -> new lt.ContextMenu().isInstalled(), result, ex -> result.accept(false));
    }

    void setContextMenu(boolean on, Consumer<Boolean> done) {
        async(() -> {
            lt.ContextMenu menu = new lt.ContextMenu();
            if (on) menu.install(Path.of(launcherPath())); else menu.remove();
            return menu.isInstalled();
        }, installed -> { setStatus(installed ? "Added \"Send with KitsuneLink\" to the right-click menu" : "Removed it from the right-click menu"); done.accept(installed); },
                ex -> { setStatus("Right-click menu: " + shortError(ex)); queryContextMenu(done); });
    }

    public void quitCompletely() {
        async(() -> client.post("/api/shutdown", Map.of()), result -> {
            stopPolling();
            Platform.exit();
        }, ex -> setStatus("Could not stop the engine: " + shortError(ex)));
    }

    public void applyTheme(Scene scene, String choice) { applyTheme(scene, choice, savedAccent()); }
    public void applyTheme(Scene scene, String choice, String accent) {
        themeChoice = Set.of("system", "light", "dark", "black", "fox").contains(choice) ? choice : "system";
        String safeAccent = accent != null && accent.matches("#[0-9a-fA-F]{6}") ? accent.toUpperCase(Locale.ROOT) : "#168F83";
        appearancePrefs().put("theme", themeChoice);
        appearancePrefs().put("accent", safeAccent);
        scene.getStylesheets().clear();
        String resolved = ThemeManager.resolve(themeChoice);
        String css = "/lt/fx/" + ("light".equals(resolved) ? "light.css" : "black".equals(resolved) ? "black.css" : "fox".equals(resolved) ? "fox.css" : "dark.css");
        String pal = "/lt/fx/pal-" + ("light".equals(resolved) ? "light" : "black".equals(resolved) ? "black" : "fox".equals(resolved) ? "fox" : "dark") + ".css";
        scene.getStylesheets().add(Objects.requireNonNull(getClass().getResource(css)).toExternalForm());
        scene.getStylesheets().add(Objects.requireNonNull(getClass().getResource(pal)).toExternalForm());
        scene.getStylesheets().add(Objects.requireNonNull(getClass().getResource("/lt/fx/design.css")).toExternalForm());
        String accentCss = ThemeManager.accentStylesheet(safeAccent);
        if (accentCss != null) scene.getStylesheets().add(accentCss);
    }
    public String themeChoice() { return themeChoice == null ? savedTheme() : themeChoice; }

    void setStatus(String message) {
        Platform.runLater(() -> status.setText(message == null ? "" : message));
    }
    void showTab(String name) { if (pages.containsKey(name)) selectPage(name); }
    void pollNow() {
        if (polling.compareAndSet(false, true)) fetchState();
    }
    void startPolling() {
        pollingTask = poller.scheduleWithFixedDelay(this::pollNow, 0, RuntimeProfile.pollIntervalMillis(), TimeUnit.MILLISECONDS);
    }
    void stopPolling() {
        if (pollingTask != null) pollingTask.cancel(true);
        poller.shutdownNow(); workers.shutdownNow();
    }

    private void fetchState() {
        workers.submit(() -> {
            try {
                long requestStarted = System.nanoTime();
                Map<String, Object> state = client.state();
                lastEngineRoundTripMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStarted);
                Platform.runLater(() -> {
                    latestState = state;
                    if (engineFailureActive) {
                        engineFailureActive = false;
                        engineFailureSince = 0;
                        status.setText("Connected");
                    }
                    int online = (int) UiSupport.maps(state.get("peers")).stream().filter(p -> UiSupport.bool(p, "online")).count();
                    networkStatus.setText(online + (online == 1 ? " device online" : " devices online"));
                    networkStatus.getStyleClass().removeAll("network-pill", "network-pill-error");
                    networkStatus.getStyleClass().add("network-pill");
                    dashboard.onState(state);
                    devices.onState(state);
                    transfers.onState(state);
                    browse.onState(state);
                    clipboard.onState(state);
                    shares.onState(state);
                    sync.onState(state);
                    phone.onState(state);
                    settings.onState(state);
                    history.onState(state);
                    diagnostics.onState(state);
                });
            } catch (Exception ex) {
                Platform.runLater(() -> {
                    networkStatus.setText("Engine unavailable");
                    networkStatus.getStyleClass().removeAll("network-pill", "network-pill-error");
                    networkStatus.getStyleClass().add("network-pill-error");
                    if (!engineFailureActive) { engineFailureActive = true; engineFailureSince = System.currentTimeMillis(); }
                    long failedFor = System.currentTimeMillis() - engineFailureSince;
                    status.setText("Lost contact with the engine. Retrying…" + (failedFor >= 30_000 ? " If it remains unavailable, try restarting KitsuneLink. " : " ") + shortError(ex));
                });
            } finally { polling.set(false); }
        });
    }

    <T> void async(Callable<T> work, Consumer<T> success) { async(work, success, ex -> setStatus(shortError(ex))); }
    <T> void async(Callable<T> work, Consumer<T> success, Consumer<Throwable> failure) {
        workers.submit(() -> {
            try {
                T result = work.call();
                if (success != null) Platform.runLater(() -> success.accept(result));
            } catch (Throwable ex) {
                if (failure != null) Platform.runLater(() -> failure.accept(ex));
            }
        });
    }
    static String shortError(Throwable ex) {
        Throwable e = ex;
        while ((e instanceof CompletionException || e instanceof ExecutionException) && e.getCause() != null) e = e.getCause();
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    static List<String> localAddresses() {
        List<String> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress a = addresses.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) result.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) { }
        return result.stream().distinct().toList();
    }
}
