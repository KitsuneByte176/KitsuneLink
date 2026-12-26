package lt.fx;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.*;
import javafx.scene.media.Media;
import javafx.scene.media.MediaPlayer;
import javafx.scene.media.MediaView;
import javafx.scene.text.Font;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.awt.Desktop;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.charset.StandardCharsets;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.function.Function;
import java.util.prefs.Preferences;

/** JavaFX tabs for the KitsuneLink desktop client. The engine and wire protocol remain unchanged. */
final class DesktopTabs {
    private DesktopTabs() {}

    static Label sectionTitle(String value) {
        Label l = new Label(value); l.getStyleClass().add("section-title"); return l;
    }
    static Label muted(String value) {
        Label l = new Label(value); l.getStyleClass().add("muted"); l.setWrapText(true); return l;
    }
    static Button button(String label, Runnable action) {
        Button b = new Button(label); b.setOnAction(e -> action.run()); return b;
    }
    static HBox buttonRow(Node... nodes) {
        HBox row = new HBox(9, nodes); row.setAlignment(Pos.CENTER_LEFT); return row;
    }
    private static VBox page(Node... nodes) {
        VBox box = new VBox(14, nodes); box.setPadding(new Insets(20, 22, 20, 22)); box.getStyleClass().add("tab-page"); return box;
    }
    private static TableColumn<Map<String, Object>, String> mapColumn(String title,
            Function<Map<String, Object>, String> value, double width) {
        TableColumn<Map<String, Object>, String> c = new TableColumn<>(title);
        c.setCellValueFactory(data -> new ReadOnlyStringWrapper(value.apply(data.getValue())));
        c.setPrefWidth(width); return c;
    }
    static Map<String, Object> body(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) result.put(String.valueOf(pairs[i]), pairs[i + 1]);
        return result;
    }
    private static void openPath(Path path) {
        try {
            if (Desktop.isDesktopSupported()) Desktop.getDesktop().open(path.toFile());
            else new ProcessBuilder(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "explorer" : "xdg-open", path.toString()).start();
        } catch (Exception ex) { throw new RuntimeException("Couldn't open " + path + ": " + ex.getMessage(), ex); }
    }
    private static void openUrl(String url) {
        try {
            if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI.create(url));
            else throw new IOException("Desktop browser integration is unavailable.");
        } catch (Exception ex) { throw new RuntimeException("Couldn't open the link: " + ex.getMessage(), ex); }
    }
    private static String statusText(Map<String, Object> t) {
        String s = UiSupport.str(t, "status"), direction = UiSupport.str(t, "direction");
        boolean sending = direction.equals("send");
        return switch (s) {
            case "pending" -> "Starting…";
            case "queued" -> UiSupport.num(t, "queuePos") > 1 ? "Queued — " + (UiSupport.num(t, "queuePos") - 1) + " ahead of it" : "Queued — next up";
            case "connecting" -> "Connecting…";
            case "scanning" -> "Preparing files…";
            case "retrying" -> "Connection lost. Trying again (" + UiSupport.str(t, "error", "…") + ")";
            case "waiting" -> sending ? "Waiting for the other device to accept…" : "Waiting for you to accept…";
            case "running" -> {
                long total = UiSupport.num(t, "total"), done = UiSupport.num(t, "done");
                String text = sending ? "Sending" : "Receiving";
                double speed = UiSupport.decimal(t, "speed");
                if (total > 0) text += " " + (100 * done / total) + "%";
                if (speed > 0 && total > done) text += " · " + UiSupport.eta((total - done) / speed) + " left";
                yield text;
            }
            case "done" -> "Done";
            case "failed" -> "Failed: " + UiSupport.str(t, "error", "unknown error");
            case "declined" -> "Declined" + (UiSupport.str(t, "error").isBlank() ? "" : " (" + UiSupport.str(t, "error") + ")");
            case "cancelled" -> "Cancelled";
            default -> s;
        };
    }

    // ---------------------------------------------------------------- Dashboard
    static final class DashboardTab extends VBox {
        private final MainWindow win;
        private final Label onlineValue = new Label("0");
        private final Label pairedValue = new Label("0");
        private final Label activeValue = new Label("0");
        private final Label syncValue = new Label("0");
        private record ActivityItem(String text, String destination) {}
        private final ListView<ActivityItem> live = new ListView<>();
        private final ListView<String> recent = new ListView<>();
        private final Label liveSummary = muted("Waiting for engine status…");
        private final Label completedMetric = new Label("0");
        private final Label bytesMetric = new Label("0 B");
        private final Label speedRecordMetric = new Label("—");
        private long lastHistoryRefresh;
        private int mascotClicks;

        DashboardTab(MainWindow win) {
            this.win = win;
            setSpacing(14); setPadding(new Insets(22, 24, 22, 24)); getStyleClass().add("tab-page");
            Label heading = sectionTitle(greeting()); heading.getStyleClass().add("page-title");
            Label intro = muted("Everything on your local network, at a glance — devices, transfers and sync.");

            FlowPane metrics = new FlowPane(14, 14);
            metrics.getStyleClass().add("metric-grid");
            metrics.setPrefWrapLength(920);
            metrics.getChildren().addAll(
                    metric("ONLINE DEVICES", onlineValue, "Currently reachable"),
                    metric("PAIRED DEVICES", pairedValue, "Trusted by this device"),
                    metric("ACTIVE TRANSFERS", activeValue, "Sending or receiving"),
                    metric("SYNC JOBS", syncValue, "Configured jobs"),
                    metric("COMPLETED TRANSFERS", completedMetric, "Saved in transfer history"),
                    metric("DATA TRANSFERRED", bytesMetric, "Across saved history"),
                    metric("PERSONAL SPEED RECORD", speedRecordMetric, "Best recorded average")); 
            metrics.widthProperty().addListener((o, old, width) -> metrics.setPrefWrapLength(Math.max(320, width.doubleValue())));

            HBox actions = buttonRow(
                    button("＋  Choose a device", () -> win.showTab("Devices")),
                    button("Browse shared files", () -> win.showTab("Browse")),
                    button("View transfers", () -> win.showTab("Transfers")),
                    button("Set up sync", () -> win.showTab("Sync")));
            actions.getStyleClass().add("quick-actions");

            live.setPlaceholder(muted("No active transfers or sync activity right now."));
            live.setAccessibleText("Live activity. Select an item and press Enter to open its workspace.");
            live.setFocusTraversable(true);
            live.setCellFactory(view -> new ListCell<>() {
                @Override protected void updateItem(ActivityItem item, boolean empty) {
                    super.updateItem(item, empty);
                    setText(empty || item == null ? null : item.text());
                }
            });
            live.setPrefHeight(170);
            recent.setPlaceholder(muted("Completed transfers will appear here."));
            recent.setAccessibleText("Recent transfers. Select an item and press Enter to open transfer history.");
            recent.setFocusTraversable(true);
            recent.setPrefHeight(175);
            live.setOnMouseClicked(event -> {
                if (event.getClickCount() == 2) openSelectedActivity();
            });
            live.setOnKeyPressed(event -> {
                if (event.getCode() == KeyCode.ENTER || event.getCode() == KeyCode.SPACE) {
                    openSelectedActivity();
                    event.consume();
                }
            });
            recent.setOnMouseClicked(event -> {
                if (event.getClickCount() == 2) openSelectedHistory();
            });
            recent.setOnKeyPressed(event -> {
                if ((event.getCode() == KeyCode.ENTER || event.getCode() == KeyCode.SPACE)
                        && recent.getSelectionModel().getSelectedIndex() >= 0) {
                    openSelectedHistory();
                    event.consume();
                }
            });
            VBox.setVgrow(live, Priority.ALWAYS);
            VBox.setVgrow(recent, Priority.ALWAYS);
            HBox liveHeading = buttonRow(sectionTitle("Live activity"), new Region());
            HBox.setHgrow(liveHeading.getChildren().get(1), Priority.ALWAYS);
            liveHeading.getChildren().add(button("View transfers", () -> win.showTab("Transfers")));
            HBox recentHeading = buttonRow(sectionTitle("Recent transfers"), new Region());
            HBox.setHgrow(recentHeading.getChildren().get(1), Priority.ALWAYS);
            recentHeading.getChildren().add(button("View history", () -> win.showTab("History")));
            VBox heroCopy = new VBox(7, heading, intro);
            Label mascot = new Label("🦊");
            mascot.setStyle("-fx-font-size: 44px; -fx-padding: 10px 16px; -fx-background-radius: 20px; -fx-background-color: rgba(255,255,255,0.10);");
            mascot.setTooltip(new Tooltip("A little KitsuneLink secret…"));
            mascot.setOnMouseClicked(event -> {
                mascotClicks++;
                if (mascotClicks >= 7) {
                    Preferences.userNodeForPackage(MainWindow.class).putBoolean("foxThemeUnlocked", true);
                    win.setStatus("Secret fox theme unlocked! Open Settings → Appearance.");
                    mascotClicks = 0;
                }
            });
            javafx.animation.RotateTransition foxWiggle = new javafx.animation.RotateTransition(Duration.seconds(2.8), mascot);
            foxWiggle.setFromAngle(-4); foxWiggle.setToAngle(4); foxWiggle.setAutoReverse(true);
            foxWiggle.setCycleCount(javafx.animation.Animation.INDEFINITE); if (!RuntimeProfile.lowResource()) foxWiggle.play();
            HBox hero = new HBox(16, mascot, heroCopy);
            hero.setAlignment(Pos.CENTER_LEFT);
            hero.getStyleClass().add("dashboard-hero");
            VBox livePanel = new VBox(10, liveHeading, liveSummary, live);
            livePanel.getStyleClass().add("surface-card");
            VBox recentPanel = new VBox(10, recentHeading, recent);
            recentPanel.getStyleClass().add("surface-card");
            FlowPane activityPanels = new FlowPane(14, 14);
            activityPanels.setAlignment(Pos.TOP_LEFT);
            activityPanels.setPrefWrapLength(900);
            activityPanels.getChildren().addAll(livePanel, recentPanel);
            activityPanels.widthProperty().addListener((obs, oldWidth, width) ->
                    activityPanels.setPrefWrapLength(Math.max(280, width.doubleValue())));
            for (VBox panel : List.of(livePanel, recentPanel)) {
                panel.setMinWidth(260);
                panel.setPrefWidth(420);
                panel.setMaxWidth(640);
            }
            getChildren().addAll(hero, metrics, actions, activityPanels);
        }

        private static String greeting() {
            int h = java.time.LocalTime.now().getHour();
            return h < 5 ? "Working late?" : h < 12 ? "Good morning" : h < 18 ? "Good afternoon" : "Good evening";
        }

        private void openSelectedActivity() {
            ActivityItem selected = live.getSelectionModel().getSelectedItem();
            if (selected != null) win.showTab(selected.destination());
        }

        private void openSelectedHistory() {
            if (recent.getSelectionModel().getSelectedIndex() >= 0) win.showTab("History");
        }

        private VBox metric(String title, Label value, String hint) {
            Label caption = new Label(title); caption.getStyleClass().add("metric-caption");
            value.getStyleClass().add("metric-value");
            Label detail = muted(hint);
            VBox card = new VBox(7, caption, value, detail);
            card.getStyleClass().addAll("metric-card", "surface-card");
            card.setMinWidth(180); card.setPrefWidth(210); card.setMaxWidth(Double.MAX_VALUE);
            return card;
        }

        void onState(Map<String, Object> state) {
            List<Map<String, Object>> peers = UiSupport.maps(state.get("peers"));
            long online = peers.stream().filter(p -> UiSupport.bool(p, "online") && !UiSupport.bool(p, "blocked")).count();
            long paired = peers.stream().filter(p -> UiSupport.bool(p, "hasCode") && !UiSupport.bool(p, "blocked")).count();
            List<Map<String, Object>> transfers = UiSupport.maps(state.get("transfers"));
            List<Map<String, Object>> activeTransfers = transfers.stream()
                    .filter(t -> !Set.of("done", "failed", "declined", "cancelled").contains(UiSupport.str(t, "status")))
                    .toList();
            long active = activeTransfers.size() + UiSupport.maps(state.get("incoming")).size();
            List<Map<String, Object>> jobs = UiSupport.maps(state.get("syncJobs"));
            onlineValue.setText(Long.toString(online));
            pairedValue.setText(Long.toString(paired));
            activeValue.setText(Long.toString(active));
            syncValue.setText(Long.toString(jobs.size()));

            List<ActivityItem> activity = new ArrayList<>();
            for (Map<String, Object> incoming : UiSupport.maps(state.get("incoming")).stream().limit(8).toList()) {
                String label = UiSupport.str(incoming, "label", "Incoming files");
                String peer = UiSupport.str(incoming, "peerName", "Device");
                activity.add(new ActivityItem("↓  Incoming request  " + label + "  ·  " + peer + "  ·  Awaiting approval", "Transfers"));
            }
            for (Map<String, Object> t : activeTransfers.stream().limit(8).toList()) {
                String direction = UiSupport.str(t, "direction").equals("send") ? "Sending" : "Receiving";
                String label = UiSupport.str(t, "label", "Transfer");
                String peer = UiSupport.str(t, "peerName", "Device");
                activity.add(new ActivityItem("⇄  " + direction + "  " + label + "  ·  " + peer + "  ·  " + statusText(t), "Transfers"));
            }
            for (Map<String, Object> job : jobs.stream().limit(6).toList()) {
                String name = UiSupport.str(job, "name", UiSupport.str(job, "remoteRootName", "Sync folder"));
                String peer = UiSupport.str(job, "peerName", "Device");
                String status = UiSupport.str(job, "status", UiSupport.bool(job, "paused") ? "Paused" : "Scheduled");
                activity.add(new ActivityItem("⟳  Sync  " + name + "  ·  " + peer + "  ·  " + status, "Sync"));
            }
            live.getItems().setAll(activity);
            long incomingCount = UiSupport.maps(state.get("incoming")).size();
            liveSummary.setText(activity.isEmpty()
                    ? "Everything is quiet. Start a transfer or configure a sync job to see live activity here."
                    : incomingCount + " incoming request(s) · " + activeTransfers.size() + " active transfer(s) · " + jobs.size() + " sync job(s) · Double-click an item to open its workspace.");
            if (System.currentTimeMillis() - lastHistoryRefresh > 8000) refreshHistory();
        }

        private void refreshHistory() {
            lastHistoryRefresh = System.currentTimeMillis();
            win.async(() -> win.client.get("/api/history"), result -> {
                List<Map<String, Object>> items = UiSupport.maps(result.get("items"));
                List<String> rows = items.stream().limit(8).map(item -> {
                    String direction = UiSupport.str(item, "direction").equals("send") ? "Sent" : "Received";
                    String label = UiSupport.str(item, "label", "Transfer");
                    String peer = UiSupport.str(item, "peerName", "Device");
                    String status = UiSupport.str(item, "status", "finished");
                    String when = UiSupport.when(UiSupport.num(item, "finished"));
                    return when + "   ·   " + direction + " " + label + "   ·   " + peer + "   ·   " + status;
                }).toList();
                recent.getItems().setAll(rows);
                List<Map<String, Object>> completed = items.stream()
                        .filter(item -> "done".equalsIgnoreCase(UiSupport.str(item, "status"))).toList();
                completedMetric.setText(Integer.toString(completed.size()));
                long transferred = completed.stream().mapToLong(item -> UiSupport.num(item, "total")).sum();
                bytesMetric.setText(UiSupport.size(transferred));
                double measuredBest = completed.stream().mapToDouble(item -> UiSupport.decimal(item, "avgSpeed")).max().orElse(0);
                Preferences prefs = Preferences.userNodeForPackage(MainWindow.class);
                double record = Math.max(prefs.getDouble("stats.bestSpeedBytesPerSecond", 0), measuredBest);
                if (record > prefs.getDouble("stats.bestSpeedBytesPerSecond", 0))
                    prefs.putDouble("stats.bestSpeedBytesPerSecond", record);
                speedRecordMetric.setText(record > 0 ? UiSupport.speed(record) : "—");
            }, ex -> win.setStatus("Recent activity unavailable: " + MainWindow.shortError(ex)));
        }
    }

    // ---------------------------------------------------------------- Diagnostics (M6)
    static final class DiagnosticsTab extends VBox {
        private final MainWindow win;
        private final Preferences preferences = Preferences.userNodeForPackage(MainWindow.class);
        private final CheckBox enabled = new CheckBox("Enable local diagnostic collection");
        private final Label transferSummary = muted("Diagnostics are paused.");
        private final Label syncSummary = muted("Diagnostics are paused.");
        private final Label deviceSummary = muted("Diagnostics are paused.");
        private final Label networkSummary = muted("Diagnostics are paused.");
        private final ComboBox<Map<String, Object>> qualityPeer = new ComboBox<>();
        private final ChoiceBox<Integer> qualitySamples = new ChoiceBox<>(FXCollections.observableArrayList(3, 5, 10));
        private final Label qualityResult = muted("No peer-quality measurement run yet.");
        private final Label speedTestResult = muted("No encrypted throughput test run yet.");
        private final Label performanceSummary = muted("Diagnostics are paused.");
        private final Label engineRuntimeSummary = muted("Engine runtime diagnostics are paused.");
        private final Label updated = muted("Not yet updated");
        private Map<String, Object> latest = Map.of();
        private List<Map<String, Object>> history = List.of();
        private long lastHistoryFetch;
        private List<Map<String, Object>> runtimeSamples = List.of();

        DiagnosticsTab(MainWindow win) {
            this.win = win;
            setSpacing(14); setPadding(new Insets(22, 24, 22, 24)); getStyleClass().add("tab-page");
            enabled.setSelected(preferences.getBoolean("diagnostics.local.enabled", false));
            enabled.setOnAction(e -> {
                preferences.putBoolean("diagnostics.local.enabled", enabled.isSelected());
                boolean requested = enabled.isSelected();
                win.async(() -> win.client.post("/api/diagnostics/runtime-history", Map.of("enabled", requested)),
                        result -> { if (requested) refreshHistory(); else { history = List.of(); render(); } },
                        ex -> win.setStatus("Could not update engine diagnostic collection: " + MainWindow.shortError(ex)));
                render();
            });
            qualityPeer.setMaxWidth(Double.MAX_VALUE);
            qualityPeer.setConverter(new javafx.util.StringConverter<>() {
                @Override public String toString(Map<String, Object> peer) {
                    return peer == null ? "Select an online paired device" : UiSupport.str(peer, "displayName", UiSupport.str(peer, "name", "Device"));
                }
                @Override public Map<String, Object> fromString(String value) { return null; }
            });
            qualitySamples.setValue(5);
            Button measurePeer = button("Measure peer quality / ping", this::measurePeerQuality);
            measurePeer.disableProperty().bind(qualityPeer.valueProperty().isNull());
            Button speedTest = button("Run encrypted speed test", this::runSpeedTest);
            speedTest.disableProperty().bind(qualityPeer.valueProperty().isNull());
            Button poke = button("Send a friendly poke", this::sendPoke);
            poke.disableProperty().bind(qualityPeer.valueProperty().isNull());
            Button export = button("Export diagnostic report…", this::exportReport);
            export.disableProperty().bind(enabled.selectedProperty().not());
            HBox controls = buttonRow(enabled, new Region(), export);
            HBox.setHgrow(controls.getChildren().get(1), Priority.ALWAYS);
            getChildren().addAll(sectionTitle("Analytics & diagnostics"),
                    muted("Local-only health and usage summaries. Nothing is sent automatically."),
                    controls, new Separator(), sectionTitle("Transfer analytics"), transferSummary,
                    sectionTitle("Sync analytics"), syncSummary,
                    sectionTitle("Device activity"), deviceSummary,
                    sectionTitle("Network diagnostics"), networkSummary,
                    new Label("Authenticated peer connection quality"), buttonRow(qualityPeer, qualitySamples, measurePeer), qualityResult,
                    buttonRow(speedTest, poke), speedTestResult,
                    sectionTitle("Engine runtime"), engineRuntimeSummary,
                    sectionTitle("Desktop performance"), performanceSummary, updated);
            render();
        }

        void onState(Map<String, Object> state) {
            latest = state == null ? Map.of() : state;
            List<Map<String, Object>> eligiblePeers = UiSupport.maps(latest.get("peers")).stream()
                    .filter(peer -> UiSupport.bool(peer, "online") && UiSupport.bool(peer, "hasCode") && !UiSupport.bool(peer, "blocked"))
                    .toList();
            String selectedId = qualityPeer.getValue() == null ? "" : UiSupport.str(qualityPeer.getValue(), "id");
            qualityPeer.getItems().setAll(eligiblePeers);
            qualityPeer.setValue(eligiblePeers.stream().filter(peer -> UiSupport.str(peer, "id").equals(selectedId)).findFirst().orElse(null));
            if (!enabled.isSelected()) { render(); return; }
            if (System.currentTimeMillis() - lastHistoryFetch > 30000) refreshHistory();
            render();
        }

        private void refreshHistory() {
            lastHistoryFetch = System.currentTimeMillis();
            win.async(() -> UiSupport.maps(win.client.get("/api/history").get("items")), rows -> {
                history = rows;
                render();
            }, ex -> win.setStatus("Diagnostic history unavailable: " + MainWindow.shortError(ex)));
            win.async(() -> UiSupport.maps(win.client.get("/api/diagnostics/runtime-history").get("samples")), rows -> {
                runtimeSamples = rows;
                render();
            }, ex -> win.setStatus("Runtime history unavailable: " + MainWindow.shortError(ex)));
        }

        private void render() {
            if (!enabled.isSelected()) {
                transferSummary.setText("Paused — enable local diagnostic collection to calculate transfer totals and success rates.");
                syncSummary.setText("Paused — no sync statistics are collected for this view.");
                deviceSummary.setText("Paused — device activity summaries are not being calculated.");
                networkSummary.setText("Paused — connection measurements are not being retained.");
                engineRuntimeSummary.setText("Paused — engine worker and route metrics are not displayed.");
                performanceSummary.setText("Paused — process resource metrics are not displayed.");
                updated.setText("Local diagnostics disabled. No diagnostic report can be exported.");
                return;
            }
            List<Map<String,Object>> transfers = UiSupport.maps(latest.get("transfers"));
            long completed = history.stream().filter(x -> Set.of("done", "completed", "success").contains(UiSupport.str(x,"status").toLowerCase(Locale.ROOT))).count();
            long failed = history.stream().filter(x -> Set.of("failed", "error", "declined", "cancelled").contains(UiSupport.str(x,"status").toLowerCase(Locale.ROOT))).count();
            long bytes = history.stream().mapToLong(x -> UiSupport.num(x,"bytes")).sum();
            if (bytes == 0) bytes = history.stream().mapToLong(x -> UiSupport.num(x,"total")).sum();
            long known = completed + failed;
            String rate = known == 0 ? "n/a" : String.format(Locale.ROOT, "%.1f%%", 100.0 * completed / known);
            double liveSpeed = transfers.stream().mapToDouble(x -> UiSupport.decimal(x,"speed")).sum();
            transferSummary.setText("Saved records: " + history.size() + " · Successful: " + completed + " · Failed: " + failed
                    + " · Success rate: " + rate + " · Recorded bytes: " + UiSupport.size(bytes)
                    + " · Current throughput: " + UiSupport.speed(liveSpeed));

            List<Map<String,Object>> jobs = UiSupport.maps(latest.get("syncJobs"));
            long files = jobs.stream().mapToLong(x -> UiSupport.num(x,"filesTransferred")).sum();
            long syncBytes = jobs.stream().mapToLong(x -> UiSupport.num(x,"bytesTransferred")).sum();
            long conflicts = jobs.stream().mapToLong(x -> UiSupport.num(x,"conflicts")).sum();
            long syncErrors = jobs.stream().filter(x -> "Failed".equalsIgnoreCase(UiSupport.str(x,"status"))).count();
            syncSummary.setText("Jobs: " + jobs.size() + " · Files transferred in latest runs: " + files + " · Bytes in latest runs: "
                    + UiSupport.size(syncBytes) + " · Conflicts: " + conflicts + " · Failed jobs: " + syncErrors);

            List<Map<String,Object>> peers = UiSupport.maps(latest.get("peers"));
            long online = peers.stream().filter(x -> UiSupport.bool(x,"online") && !UiSupport.bool(x,"blocked")).count();
            long paired = peers.stream().filter(x -> UiSupport.bool(x,"hasCode") && !UiSupport.bool(x,"blocked")).count();
            long recent = peers.stream().filter(x -> UiSupport.num(x,"lastSeen") > System.currentTimeMillis()-86400000L).count();
            deviceSummary.setText("Known devices: " + peers.size() + " · Paired and not blocked: " + paired
                    + " · Online now: " + online + " · Seen in the last 24 hours: " + recent);

            long latency = win.lastEngineRoundTripMs();
            networkSummary.setText("Loopback engine API round trip: " + (latency < 0 ? "not measured" : latency + " ms")
                    + " · Online peer ratio: " + (peers.isEmpty() ? "n/a" : String.format(Locale.ROOT,"%.1f%%",100.0*online/peers.size()))
                    + " · Failed historical transfers: " + failed);

            Map<String,Object> engineMetrics = UiSupport.map(latest.get("runtimeDiagnostics"));
            if (engineMetrics.isEmpty()) {
                engineRuntimeSummary.setText("Engine runtime metrics unavailable. Update the engine to a build that exposes runtimeDiagnostics.");
            } else {
                engineRuntimeSummary.setText("Engine uptime: " + UiSupport.eta(UiSupport.num(engineMetrics,"uptimeMillis") / 1000.0)
                        + " · Known/online peers: " + UiSupport.num(engineMetrics,"knownPeerCount") + " / " + UiSupport.num(engineMetrics,"onlinePeerCount")
                        + " · Features/routes/operations: " + UiSupport.num(engineMetrics,"registeredFeatureCount") + " / "
                        + UiSupport.num(engineMetrics,"registeredRouteCount") + " / " + UiSupport.num(engineMetrics,"registeredOperationCount")
                        + " · Workers active/size/queued: " + UiSupport.num(engineMetrics,"workerPoolActive") + " / "
                        + UiSupport.num(engineMetrics,"workerPoolSize") + " / " + UiSupport.num(engineMetrics,"workerPoolQueued")
                        + " · Scheduler: " + UiSupport.num(engineMetrics,"schedulerPoolSize"));
            }

            Runtime runtime = Runtime.getRuntime();
            long used = runtime.totalMemory() - runtime.freeMemory();
            long max = runtime.maxMemory();
            long uptime = ManagementFactory.getRuntimeMXBean().getUptime();
            String cpu = "n/a";
            java.lang.management.OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
            if (osBean instanceof com.sun.management.OperatingSystemMXBean extended) {
                double load = extended.getProcessCpuLoad();
                if (load >= 0) cpu = String.format(Locale.ROOT, "%.1f%%", load * 100.0);
            }
            String diskFree = "n/a";
            try {
                String downloadDir = UiSupport.str(UiSupport.map(latest.get("self")), "downloadDir");
                if (!downloadDir.isBlank()) diskFree = UiSupport.size(Files.getFileStore(Path.of(downloadDir)).getUsableSpace());
            } catch (Exception ignored) { }
            performanceSummary.setText("Desktop JVM memory: " + UiSupport.size(used) + " used / " + UiSupport.size(max)
                    + " max · Process CPU: " + cpu + " · Free space at download location: " + diskFree
                    + " · Available processors: " + runtime.availableProcessors()
                    + " · JVM uptime: " + UiSupport.eta(uptime / 1000.0)
                    + " · OS: " + System.getProperty("os.name", "unknown") + " " + System.getProperty("os.version", ""));
            updated.setText("Updated " + UiSupport.when(System.currentTimeMillis()) + " · Metrics remain on this device.");
        }

        private void measurePeerQuality() {
            Map<String, Object> selected = qualityPeer.getValue();
            if (selected == null) return;
            String peerId = UiSupport.str(selected, "id");
            int samples = qualitySamples.getValue() == null ? 5 : qualitySamples.getValue();
            qualityResult.setText("Measuring authenticated encrypted-channel latency…");
            win.async(() -> win.client.post("/api/diagnostics/peer-quality", Map.of("peerId", peerId, "samples", samples)), result -> {
                Map<String, Object> handshake = UiSupport.map(result.get("handshakeMillis"));
                Map<String, Object> roundTrip = UiSupport.map(result.get("roundTripMillis"));
                qualityResult.setText("Successful samples: " + UiSupport.num(result, "succeeded") + "/" + UiSupport.num(result, "attempted")
                        + " · Handshake min/median/max: " + qualityValue(handshake, "min") + "/" + qualityValue(handshake, "median") + "/" + qualityValue(handshake, "max") + " ms"
                        + " · Encrypted request/response min/median/max: " + qualityValue(roundTrip, "min") + "/" + qualityValue(roundTrip, "median") + "/" + qualityValue(roundTrip, "max") + " ms"
                        + " · Includes network and remote processing time.");
            }, ex -> {
                qualityResult.setText("Peer-quality measurement failed: " + MainWindow.shortError(ex));
                win.setStatus("Peer-quality measurement failed: " + MainWindow.shortError(ex));
            });
        }

        private void runSpeedTest() {
            Map<String, Object> selected = qualityPeer.getValue();
            if (selected == null) return;
            String peerId = UiSupport.str(selected, "id");
            speedTestResult.setText("Sending a 4 MiB encrypted test payload…");
            win.async(() -> win.client.post("/api/network/speed-test", Map.of("peerId", peerId, "bytes", 4L << 20)), result -> {
                speedTestResult.setText("Encrypted upload throughput to " + UiSupport.str(result, "peer") + ": "
                        + String.format(Locale.ROOT, "%.2f MiB/s", UiSupport.decimal(result, "mibPerSecond"))
                        + " · " + String.format(Locale.ROOT, "%.0f ms", UiSupport.decimal(result, "elapsedMillis"))
                        + " · Includes connection setup and remote processing.");
            }, ex -> speedTestResult.setText("Speed test failed: " + MainWindow.shortError(ex)));
        }

        private void sendPoke() {
            Map<String, Object> selected = qualityPeer.getValue();
            if (selected == null) return;
            String peerId = UiSupport.str(selected, "id");
            String name = UiSupport.str(selected, "displayName", UiSupport.str(selected, "name"));
            if (!UiSupport.confirm(win.stage(), "Send a friendly poke", "Send a KitsuneLink notification to " + name + "?")) return;
            win.async(() -> win.client.post("/api/network/poke", Map.of("peerId", peerId)),
                    result -> win.setStatus("Friendly poke sent to " + name),
                    ex -> UiSupport.warn(win.stage(), "Friendly poke", MainWindow.shortError(ex)));
        }

        private String qualityValue(Map<String, Object> stats, String key) {
            long value = UiSupport.num(stats, key);
            return value < 0 ? "n/a" : Long.toString(value);
        }

        private void exportReport() {
            if (!enabled.isSelected()) return;
            Path destination = UiSupport.chooseSave(win.stage(), "Export diagnostic report", "kitsunelink-diagnostics.txt");
            if (destination == null) return;
            try {
                List<Map<String,Object>> peers = UiSupport.maps(latest.get("peers"));
                List<Map<String,Object>> jobs = UiSupport.maps(latest.get("syncJobs"));
                long completed = history.stream().filter(x -> Set.of("done", "completed", "success").contains(UiSupport.str(x,"status").toLowerCase(Locale.ROOT))).count();
                long failed = history.stream().filter(x -> Set.of("failed", "error", "declined", "cancelled").contains(UiSupport.str(x,"status").toLowerCase(Locale.ROOT))).count();
                long syncConflicts = jobs.stream().mapToLong(x -> UiSupport.num(x,"conflicts")).sum();
                long syncFiles = jobs.stream().mapToLong(x -> UiSupport.num(x,"filesTransferred")).sum();
                long syncBytes = jobs.stream().mapToLong(x -> UiSupport.num(x,"bytesTransferred")).sum();
                long syncFailed = jobs.stream().filter(x -> "Failed".equalsIgnoreCase(UiSupport.str(x,"status"))).count();
                long transferBytes = history.stream().mapToLong(x -> {
                    long value = UiSupport.num(x, "bytes");
                    return value > 0 ? value : UiSupport.num(x, "total");
                }).sum();
                long known = completed + failed;
                String successRate = known == 0 ? "n/a" : String.format(Locale.ROOT, "%.1f%%", 100.0 * completed / known);
                double currentThroughput = UiSupport.maps(latest.get("transfers")).stream()
                        .mapToDouble(x -> UiSupport.decimal(x, "speed")).sum();
                Runtime runtime = Runtime.getRuntime();
                long usedMemory = runtime.totalMemory() - runtime.freeMemory();
                long jvmUptime = ManagementFactory.getRuntimeMXBean().getUptime();
                String processCpu = "unavailable";
                java.lang.management.OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
                if (osBean instanceof com.sun.management.OperatingSystemMXBean extended) {
                    double load = extended.getProcessCpuLoad();
                    if (load >= 0) processCpu = String.format(Locale.ROOT, "%.1f%%", load * 100.0);
                }
                String usableDisk = "unavailable";
                try {
                    String downloadDir = UiSupport.str(UiSupport.map(latest.get("self")), "downloadDir");
                    if (!downloadDir.isBlank()) usableDisk = UiSupport.size(Files.getFileStore(Path.of(downloadDir)).getUsableSpace());
                } catch (Exception ignored) { }
                Map<String,Object> engineMetrics = UiSupport.map(latest.get("runtimeDiagnostics"));
                String engineRuntimeReport = engineMetrics.isEmpty() ? "Unavailable" :
                        "Uptime ms: " + UiSupport.num(engineMetrics,"uptimeMillis")
                        + "\nKnown/online peers: " + UiSupport.num(engineMetrics,"knownPeerCount") + "/" + UiSupport.num(engineMetrics,"onlinePeerCount")
                        + "\nFeatures/routes/operations: " + UiSupport.num(engineMetrics,"registeredFeatureCount") + "/"
                        + UiSupport.num(engineMetrics,"registeredRouteCount") + "/" + UiSupport.num(engineMetrics,"registeredOperationCount")
                        + "\nWorkers active/size/queued: " + UiSupport.num(engineMetrics,"workerPoolActive") + "/"
                        + UiSupport.num(engineMetrics,"workerPoolSize") + "/" + UiSupport.num(engineMetrics,"workerPoolQueued")
                        + "\nScheduler pool size: " + UiSupport.num(engineMetrics,"schedulerPoolSize");
                String report = "KitsuneLink diagnostic report\nGenerated: " + UiSupport.when(System.currentTimeMillis())
                        + "\nPrivacy: local aggregated metrics only; device names, IDs, addresses, file paths, transfer labels, tokens and raw error text are excluded."
                        + "\n\nApplication\nOS: " + System.getProperty("os.name", "unknown") + " " + System.getProperty("os.version", "")
                        + "\nJava: " + System.getProperty("java.version", "unknown") + "\nProcessors: " + runtime.availableProcessors()
                        + "\nJVM memory used/max: " + UiSupport.size(runtime.totalMemory()-runtime.freeMemory()) + " / " + UiSupport.size(runtime.maxMemory())
                        + "\n\nTransfers\nSaved records: " + history.size() + "\nSuccessful: " + completed + "\nUnsuccessful (failed/declined/cancelled): " + failed
                        + "\nSuccess rate: " + successRate + "\nRecorded bytes: " + UiSupport.size(transferBytes)
                        + "\nCurrent aggregate throughput: " + UiSupport.speed(currentThroughput)
                        + "\n\nDevices\nKnown: " + peers.size() + "\nOnline: " + peers.stream().filter(x -> UiSupport.bool(x,"online") && !UiSupport.bool(x,"blocked")).count()
                        + "\n\nSync\nJobs: " + jobs.size() + "\nFiles transferred in latest runs: " + syncFiles
                        + "\nBytes transferred in latest runs: " + UiSupport.size(syncBytes) + "\nConflicts in latest runs: " + syncConflicts + "\nFailed jobs: " + syncFailed
                        + "\n\nNetwork\nLoopback engine API round trip: " + (win.lastEngineRoundTripMs() < 0 ? "not measured" : win.lastEngineRoundTripMs()+" ms")
                        + "\n\nEngine runtime\n" + engineRuntimeReport
                        + "\n\nDesktop performance\nJVM memory used/max: " + UiSupport.size(usedMemory) + " / " + UiSupport.size(runtime.maxMemory())
                        + "\nProcess CPU: " + processCpu + "\nUsable space at configured download location: " + usableDisk
                        + "\nJVM uptime: " + UiSupport.eta(jvmUptime / 1000.0) + "\n";
                Path absolute = destination.toAbsolutePath();
                Path parent = absolute.getParent();
                if (parent != null) Files.createDirectories(parent);
                Path temp = Files.createTempFile(parent, "kitsunelink-diagnostics-", ".tmp");
                try {
                    Files.writeString(temp, report, StandardCharsets.UTF_8);
                    try {
                        Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally { Files.deleteIfExists(temp); }
                win.setStatus("Diagnostic report exported.");
            } catch (Exception ex) { UiSupport.warn(win.stage(), "Export failed", MainWindow.shortError(ex)); }
        }
    }

    // ---------------------------------------------------------------- Devices
    static final class DevicesTab extends VBox {
        private final MainWindow win;
        private final TableView<Map<String, Object>> table = new TableView<>();
        private final ObservableList<Map<String, Object>> peerItems = FXCollections.observableArrayList();
        private final FilteredList<Map<String, Object>> filteredPeers = new FilteredList<>(peerItems, p -> true);
        private final TextField deviceSearch = new TextField();
        private final ChoiceBox<String> deviceFilter = new ChoiceBox<>(FXCollections.observableArrayList(
                "All devices", "Online", "Offline", "Favourites", "Paired", "Needs pairing", "Revoked"));
        private final Label deviceName = new Label("This device");
        private final Label address = muted("");
        private final Label code = new Label("-----");
        private final Label oneTimeCode = muted("No temporary pairing code generated");
        private final Button generateOneTimeCode = button("Generate 5-minute one-time code", this::generateOneTimeCode);
        private final Label emptyHint = muted("No other devices found yet. Keep KitsuneLink open on both PCs and connect them to the same Wi-Fi/network. If discovery is blocked, use Add by IP.");
        private List<Map<String, Object>> peers = List.of();
        private String peerSignature = "";

        DevicesTab(MainWindow win) {
            this.win = win;
            setSpacing(16); setPadding(new Insets(20, 22, 20, 22)); getStyleClass().add("tab-page");

            HBox identity = new HBox(24); identity.getStyleClass().add("identity-card"); identity.setPadding(new Insets(18));
            VBox info = new VBox(7, sectionTitle("This device"), deviceName, address); HBox.setHgrow(info, Priority.ALWAYS);
            VBox pairing = new VBox(8);
            Label cap = new Label("Your pairing code"); cap.getStyleClass().add("muted");
            code.getStyleClass().add("pairing-code"); code.setFont(Font.font("Monospaced", 24));
            HBox codeButtons = buttonRow(button("Copy code", () -> { UiSupport.copy(code.getText()); win.setStatus("Pairing code copied"); }),
                    button("New code", this::newCode));
            oneTimeCode.setWrapText(true);
            pairing.getChildren().addAll(cap, code, codeButtons, oneTimeCode, generateOneTimeCode);
            identity.getChildren().addAll(info, pairing);

            Label otherLabel = sectionTitle("Devices on your network");
            table.getStyleClass().add("data-table");
            table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
            table.getColumns().addAll(
                    mapColumn("Device", p -> UiSupport.str(p, "icon", "💻") + "  " + (UiSupport.bool(p, "favorite") ? "★ " : "") + UiSupport.str(p, "displayName", UiSupport.str(p, "name")), 200),
                    mapColumn("Platform", p -> UiSupport.str(p, "platform", "Unknown"), 95),
                    mapColumn("Address", p -> UiSupport.str(p, "host") + ":" + UiSupport.num(p, "port"), 160),
                    mapColumn("Status", p -> UiSupport.bool(p, "blocked") ? "Revoked" : UiSupport.bool(p, "online") ? "● Online" : "○ Offline", 110),
                    mapColumn("Pairing", p -> UiSupport.bool(p, "hasCode") ? "Paired" : "Needs code", 120),
                    mapColumn("Group", p -> UiSupport.str(p, "group", ""), 100),
                    mapColumn("Last seen", p -> UiSupport.when(UiSupport.num(p, "lastSeen")), 155));
            table.setItems(filteredPeers);
            table.setPlaceholder(new Label("No devices match this filter"));
            deviceSearch.setPromptText("Search devices, platforms, addresses, groups…");
            deviceSearch.setPrefWidth(320);
            deviceFilter.setValue("All devices");
            deviceSearch.textProperty().addListener((o, old, value) -> applyDeviceFilter());
            deviceFilter.getSelectionModel().selectedItemProperty().addListener((o, old, value) -> applyDeviceFilter());
            HBox filterRow = buttonRow(deviceSearch, deviceFilter);
            VBox.setVgrow(table, Priority.ALWAYS);
            emptyHint.setMaxWidth(Double.MAX_VALUE);
            HBox actions = buttonRow(
                    button("Send files…", this::sendFiles), button("Send folder…", this::sendFolder), button("Send to all paired…", this::sendToAll),
                    button("Enter pairing code…", this::enterCode), button("Device profile…", this::editProfile), button("Activity…", this::showActivity),
                    button("Add by IP…", this::addByIp), button("Revoke access", this::revoke), button("Forget", this::forget));
            Label tip = muted("Tip: select a device, then drag files or folders onto the window to send them.");
            getChildren().addAll(identity, otherLabel, filterRow, table, emptyHint, actions, tip);
        }

        void onState(Map<String, Object> state) {
            Map<String, Object> me = (Map<String, Object>) state.getOrDefault("self", Map.of());
            deviceName.setText(UiSupport.str(me, "name", "This device"));
            List<String> ips = MainWindow.localAddresses();
            address.setText(ips.isEmpty() ? "" : "LAN address: " + String.join("  ·  ", ips.stream().map(ip -> ip + ":" + UiSupport.num(me, "tcpPort")).toList()));
            code.setText(UiSupport.str(me, "code", "-----"));
            String temporary = UiSupport.str(me, "oneTimeCode", "");
            long temporaryExpiry = UiSupport.num(me, "oneTimeCodeExpiresAt");
            String reservedBy = UiSupport.str(me, "oneTimeCodeReservedBy", "");
            oneTimeCode.setText(temporary.isBlank() || temporaryExpiry <= System.currentTimeMillis()
                    ? "No active one-time code"
                    : "One-time code: " + temporary + "  ·  expires " + UiSupport.when(temporaryExpiry)
                    + (reservedBy.isBlank() ? "" : "\nReserved for device " + reservedBy.substring(0, Math.min(8, reservedBy.length())) + " until pairing is confirmed."));
            List<Map<String, Object>> list = UiSupport.maps(state.get("peers"));
            String selectedFilter = deviceFilter.getValue();
            List<String> filters = new ArrayList<>(List.of("All devices", "Online", "Offline", "Favourites", "Paired", "Needs pairing", "Revoked"));
            list.stream().map(p -> UiSupport.str(p, "group").trim()).filter(g -> !g.isEmpty()).distinct()
                    .sorted(String.CASE_INSENSITIVE_ORDER).map(g -> "Group: " + g).forEach(filters::add);
            if (!deviceFilter.getItems().equals(filters)) deviceFilter.getItems().setAll(filters);
            if (selectedFilter != null && filters.contains(selectedFilter)) deviceFilter.setValue(selectedFilter);
            else deviceFilter.setValue("All devices");
            String sig = list.stream().map(p -> UiSupport.str(p, "id") + "|" + UiSupport.str(p, "name") + "|" + UiSupport.str(p, "displayName") + "|" + UiSupport.str(p, "group") + "|" + UiSupport.bool(p, "favorite") + "|" + UiSupport.bool(p, "autoAccept") + "|" + UiSupport.bool(p, "allowReceive") + "|" + UiSupport.bool(p, "allowBrowse") + "|" + UiSupport.bool(p, "allowDownload") + "|" + UiSupport.bool(p, "allowUpload") + "|" + UiSupport.bool(p, "allowClipboard") + "|" + UiSupport.bool(p, "allowSyncDelete") + "|" + UiSupport.bool(p, "blocked") + "|" + UiSupport.str(p, "host") + "|" + UiSupport.str(p, "platform") + "|" + UiSupport.bool(p, "online") + "|" + UiSupport.bool(p, "hasCode") + "|" + UiSupport.num(p, "lastSeen")).reduce("", (a, b) -> a + ";" + b);
            if (!sig.equals(peerSignature)) {
                String keep = selectedPeer() == null ? null : UiSupport.str(selectedPeer(), "id");
                peerSignature = sig; peers = list;
                peerItems.setAll(list);
                applyDeviceFilter();
                if (keep != null) filteredPeers.stream().filter(p -> keep.equals(UiSupport.str(p, "id"))).findFirst().ifPresent(table.getSelectionModel()::select);
            }
            emptyHint.setVisible(list.isEmpty()); emptyHint.setManaged(list.isEmpty());
        }

        private void applyDeviceFilter() {
            String query = deviceSearch.getText() == null ? "" : deviceSearch.getText().trim().toLowerCase(Locale.ROOT);
            String mode = deviceFilter.getValue() == null ? "All devices" : deviceFilter.getValue();
            filteredPeers.setPredicate(peer -> {
                boolean statusMatch = switch (mode) {
                    case "Online" -> UiSupport.bool(peer, "online") && !UiSupport.bool(peer, "blocked");
                    case "Offline" -> !UiSupport.bool(peer, "online") && !UiSupport.bool(peer, "blocked");
                    case "Favourites" -> UiSupport.bool(peer, "favorite");
                    case "Paired" -> UiSupport.bool(peer, "hasCode") && !UiSupport.bool(peer, "blocked");
                    case "Needs pairing" -> !UiSupport.bool(peer, "hasCode") && !UiSupport.bool(peer, "blocked");
                    case "Revoked" -> UiSupport.bool(peer, "blocked");
                    default -> mode.startsWith("Group: ") && UiSupport.str(peer, "group").equalsIgnoreCase(mode.substring(7));
                };
                if (!statusMatch) return false;
                if (query.isEmpty()) return true;
                return List.of("displayName", "name", "platform", "host", "group", "id").stream()
                        .map(key -> UiSupport.str(peer, key).toLowerCase(Locale.ROOT))
                        .anyMatch(value -> value.contains(query));
            });
        }

        private String formatBytes(long value) {
            if (value < 1024) return value + " B";
            double n = value; String[] units = {"KB", "MB", "GB", "TB"}; int i = -1;
            while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
            return String.format(Locale.ROOT, n >= 100 ? "%.0f %s" : "%.1f %s", n, units[i]);
        }

        Map<String, Object> selectedPeer() { return table.getSelectionModel().getSelectedItem(); }
        /** Used by the file manager's "Send with KitsuneLink": ask which online device to send to. */
        void sendPathsPickDevice(List<Path> paths) {
            if (paths == null || paths.isEmpty()) return;
            Map<String, Object> st = win.latestState();
            List<Map<String, Object>> online = UiSupport.maps(st == null ? null : st.get("peers")).stream()
                    .filter(p -> UiSupport.bool(p, "online") && !UiSupport.bool(p, "blocked")).toList();
            if (online.isEmpty()) { UiSupport.info(win.stage(), "Send with KitsuneLink", "No other devices are online right now. Make sure the other PC is running KitsuneLink on the same network."); return; }
            Map<String, Object> peer = online.get(0);
            if (online.size() > 1) {
                List<String> labels = online.stream().map(p -> UiSupport.str(p, "displayName", UiSupport.str(p, "name"))).toList();
                ChoiceDialog<String> dialog = new ChoiceDialog<>(labels.get(0), labels);
                dialog.initOwner(win.stage()); dialog.setTitle("Send with KitsuneLink");
                dialog.setHeaderText("Send " + paths.size() + (paths.size() == 1 ? " item" : " items") + " to which device?");
                Optional<String> chosen = dialog.showAndWait();
                if (chosen.isEmpty()) return;
                peer = online.get(labels.indexOf(chosen.get()));
            }
            sendPathsTo(peer, paths);
        }
        boolean sendPaths(List<Path> paths) {
            Map<String, Object> peer = selectedPeer();
            if (peer == null) { UiSupport.info(win.stage(), "Send files", "Select a device in the Devices tab first."); win.showTab("Devices"); return false; }
            return sendPathsTo(peer, paths);
        }
        private boolean sendPathsTo(Map<String, Object> peer, List<Path> paths) {
            if (paths == null || paths.isEmpty()) return false;
            if (!UiSupport.bool(peer, "hasCode")) {
                String entered = promptCode(peer);
                if (entered == null || entered.isBlank()) return false;
                String peerId = UiSupport.str(peer, "id");
                win.async(() -> win.client.post("/api/peers/code", body("id", peerId, "code", entered)),
                        result -> sendNow(peer, paths), ex -> UiSupport.warn(win.stage(), "Pairing code", MainWindow.shortError(ex)));
                return true;
            }
            sendNow(peer, paths);
            return true;
        }
        private void sendToAll() {
            ChoiceDialog<String> kind = new ChoiceDialog<>("Files", List.of("Files", "Folder"));
            kind.initOwner(win.stage()); kind.setTitle("Send to all paired devices");
            kind.setHeaderText("Choose what to send");
            Optional<String> selectedKind = kind.showAndWait();
            if (selectedKind.isEmpty()) return;
            List<Path> paths;
            if (selectedKind.get().equals("Folder")) {
                Path folder = UiSupport.chooseFolder(win.stage(), "Choose a folder to send to all paired devices", null);
                paths = folder == null ? List.of() : List.of(folder);
            } else paths = UiSupport.chooseFiles(win.stage(), "Choose files to send to all paired devices");
            if (paths.isEmpty()) return;
            List<Map<String, Object>> targets = peers.stream()
                    .filter(p -> UiSupport.bool(p, "online") && UiSupport.bool(p, "hasCode") && !UiSupport.bool(p, "blocked")).toList();
            if (targets.isEmpty()) {
                UiSupport.info(win.stage(), "Send to all", "No paired devices are online. Pair devices and make sure KitsuneLink is running on them.");
                return;
            }
            if (!UiSupport.confirm(win.stage(), "Send to all paired devices",
                    "Send " + paths.size() + (paths.size() == 1 ? " item" : " items") + " to " + targets.size() + " online paired devices? This creates a separate transfer for each device."))
                return;
            List<String> values = paths.stream().map(p -> p.toAbsolutePath().toString()).toList();
            win.async(() -> win.client.post("/api/send/all", body("paths", values)),
                    result -> {
                        win.setStatus("Queued for " + UiSupport.num(result, "queued") + " paired devices");
                        win.showTab("Transfers"); win.pollNow();
                    }, ex -> UiSupport.warn(win.stage(), "Send to all", MainWindow.shortError(ex)));
        }

        private void sendFiles() {
            Map<String, Object> peer = requirePeer(); if (peer == null) return;
            List<Path> paths = UiSupport.chooseFiles(win.stage(), "Choose files to send to " + UiSupport.str(peer, "name"));
            if (!paths.isEmpty()) sendPaths(paths);
        }
        private void sendFolder() {
            Map<String, Object> peer = requirePeer(); if (peer == null) return;
            Path folder = UiSupport.chooseFolder(win.stage(), "Choose a folder to send to " + UiSupport.str(peer, "name"), null);
            if (folder != null) sendPaths(List.of(folder));
        }
        private Map<String, Object> requirePeer() {
            Map<String, Object> p = selectedPeer();
            if (p == null) UiSupport.info(win.stage(), "Devices", "Select a device in the list first.");
            return p;
        }
        private String promptCode(Map<String, Object> peer) {
            String name = UiSupport.str(peer, "name");
            return UiSupport.input(win.stage(), "Pairing code", "Enter the code shown on " + name + " (Devices tab, top right):", "");
        }
        private boolean askCode(Map<String, Object> peer) {
            String value = promptCode(peer);
            if (value == null || value.isBlank()) return false;
            String name = UiSupport.str(peer, "name");
            win.async(() -> win.client.post("/api/peers/code", body("id", UiSupport.str(peer, "id"), "code", value)),
                    result -> { win.setStatus(UiSupport.bool(result, "verified") ? "Paired with " + name : "Code saved; that device is offline, so it could not be checked yet."); win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Pairing code", MainWindow.shortError(ex)));
            return true;
        }
        private void sendNow(Map<String, Object> peer, List<Path> paths) {
            List<String> values = paths.stream().map(p -> p.toAbsolutePath().toString()).toList();
            String peerId = UiSupport.str(peer, "id");
            win.async(() -> win.client.post("/api/send", body("peerId", peerId, "paths", values)),
                    result -> { win.setStatus("Transfer queued for " + UiSupport.str(peer, "name")); win.showTab("Transfers"); win.pollNow(); },
                    ex -> {
                        if (ex instanceof EngineClient.ApiException api && api.status() == 409) {
                            if (askCode(peer)) win.setStatus("Pairing code submitted. Try sending again after the device is paired.");
                        } else UiSupport.warn(win.stage(), "Send", MainWindow.shortError(ex));
                    });
        }
        private void enterCode() { Map<String, Object> p = requirePeer(); if (p != null) askCode(p); }
        private void addByIp() {
            String value = UiSupport.input(win.stage(), "Add device by IP", "Enter its address (for example 192.168.1.20 or 192.168.1.20:45455):", "");
            if (value == null || value.isBlank()) return;
            String host = value.trim(); int port = 45455;
            int colon = host.lastIndexOf(':');
            if (colon > 0 && host.indexOf(':') == colon) {
                try { port = Integer.parseInt(host.substring(colon + 1)); host = host.substring(0, colon); }
                catch (NumberFormatException ignored) { }
            }
            int finalPort = port; String finalHost = host;
            win.async(() -> win.client.post("/api/peers/probe", body("host", finalHost, "port", finalPort)),
                    peer -> { win.setStatus("Found " + UiSupport.str(peer, "name")); win.pollNow(); if (!UiSupport.bool(peer, "hasCode")) askCode(peer); },
                    ex -> UiSupport.warn(win.stage(), "Add device", MainWindow.shortError(ex)));
        }
        private void editProfile() {
            Map<String, Object> peer = requirePeer(); if (peer == null) return;
            Dialog<ButtonType> dialog = new Dialog<>();
            dialog.initOwner(win.stage());
            dialog.setTitle("Device profile");
            dialog.setHeaderText("Organise " + UiSupport.str(peer, "name"));
            ButtonType save = new ButtonType("Save profile", ButtonBar.ButtonData.OK_DONE);
            dialog.getDialogPane().getButtonTypes().addAll(save, ButtonType.CANCEL);
            TextField alias = new TextField(UiSupport.str(peer, "alias"));
            alias.setPromptText("Optional display name");
            TextField group = new TextField(UiSupport.str(peer, "group"));
            group.setPromptText("For example: Home, Work, Phone");
            ChoiceBox<String> deviceIcon = new ChoiceBox<>(FXCollections.observableArrayList("💻", "🖥️", "📱", "💼", "🏠", "🦊", "🎮", "📦", "✨"));
            deviceIcon.setValue(UiSupport.str(peer, "icon", "💻"));
            CheckBox favorite = new CheckBox("Add to favourites");
            favorite.setSelected(UiSupport.bool(peer, "favorite"));
            CheckBox allowReceive = new CheckBox("Allow this device to send files to me");
            allowReceive.setSelected(UiSupport.bool(peer, "allowReceive", true));
            CheckBox allowBrowse = new CheckBox("Allow this device to see shared files and folders");
            allowBrowse.setSelected(UiSupport.bool(peer, "allowBrowse", true));
            CheckBox allowDownload = new CheckBox("Allow this device to download shared files");
            allowDownload.setSelected(UiSupport.bool(peer, "allowDownload", UiSupport.bool(peer, "allowBrowse", true)));
            CheckBox allowUpload = new CheckBox("Allow this device to upload files through folder sync");
            allowUpload.setSelected(UiSupport.bool(peer, "allowUpload", UiSupport.bool(peer, "allowReceive", true)));
            CheckBox allowClipboard = new CheckBox("Allow this device to send me text and clipboard content");
            allowClipboard.setSelected(UiSupport.bool(peer, "allowClipboard", true));
            CheckBox allowSyncDelete = new CheckBox("Allow this device to delete files through folder sync");
            allowSyncDelete.setSelected(UiSupport.bool(peer, "allowSyncDelete"));
            allowSyncDelete.setDisable(!allowUpload.isSelected());
            CheckBox autoAccept = new CheckBox("Automatically accept transfers from this device");
            autoAccept.setSelected(UiSupport.bool(peer, "autoAccept"));
            autoAccept.setDisable(!UiSupport.bool(peer, "hasCode") || !allowReceive.isSelected());
            allowReceive.selectedProperty().addListener((obs, oldValue, selected) -> {
                autoAccept.setDisable(!UiSupport.bool(peer, "hasCode") || !selected);
                if (!selected) autoAccept.setSelected(false);
            });
            allowUpload.selectedProperty().addListener((obs, oldValue, selected) -> {
                if (!selected) allowSyncDelete.setSelected(false);
                allowSyncDelete.setDisable(!selected);
            });
            Label hint = muted(UiSupport.bool(peer, "hasCode")
                    ? "Permissions apply to this paired device only. Automatic acceptance is off by default."
                    : "Pair this device before enabling automatic acceptance.");
            String pinnedFingerprint = UiSupport.str(peer, "identityFingerprint");
            Label fingerprintStatus = muted(pinnedFingerprint.isBlank() ? "No identity fingerprint pinned yet."
                    : "Pinned SHA-256 fingerprint: " + pinnedFingerprint + "\n" +
                    (UiSupport.bool(peer, "identityFingerprintVerified") ? "Independently verified." : "TOFU pin: compare this fingerprint with the other device before trusting it."));
            Button verifyFingerprint = new Button("Verify fingerprint against other device…");
            verifyFingerprint.setDisable(pinnedFingerprint.isBlank() || UiSupport.bool(peer, "identityFingerprintVerified"));
            verifyFingerprint.setOnAction(event -> {
                String expected = UiSupport.input(win.stage(), "Verify device fingerprint",
                        "Compare the SHA-256 fingerprint shown on the other device, then enter it here:", pinnedFingerprint);
                if (expected == null || expected.isBlank()) return;
                win.async(() -> win.client.post("/api/peers/verify-fingerprint", body("id", UiSupport.str(peer, "id"), "fingerprint", expected)),
                        result -> { win.setStatus("Device fingerprint independently verified"); win.pollNow(); dialog.close(); },
                        ex -> UiSupport.warn(win.stage(), "Fingerprint verification", MainWindow.shortError(ex)));
            });
            VBox content = new VBox(10, new Label("Display name"), alias, new Label("Group"), group, new Label("Device icon"), deviceIcon, favorite,
                    new Separator(), sectionTitle("Device identity"), fingerprintStatus, verifyFingerprint,
                    new Separator(), sectionTitle("Permissions"), allowReceive, allowBrowse, allowDownload, allowUpload,
                    allowClipboard, allowSyncDelete, autoAccept, hint);
            content.setPadding(new Insets(12));
            dialog.getDialogPane().setContent(content);
            dialog.showAndWait().filter(save::equals).ifPresent(choice -> {
                String id = UiSupport.str(peer, "id");
                win.async(() -> win.client.post("/api/peers/profile", body("id", id,
                                "alias", alias.getText(), "group", group.getText(), "icon", deviceIcon.getValue(),
                                "favorite", favorite.isSelected(), "autoAccept", autoAccept.isSelected(),
                                "allowReceive", allowReceive.isSelected(), "allowBrowse", allowBrowse.isSelected(),
                                "allowDownload", allowDownload.isSelected(), "allowUpload", allowUpload.isSelected(),
                                "allowClipboard", allowClipboard.isSelected(), "allowSyncDelete", allowSyncDelete.isSelected())),
                        result -> { peerSignature = ""; win.setStatus("Device profile updated"); win.pollNow(); },
                        ex -> UiSupport.warn(win.stage(), "Device profile", MainWindow.shortError(ex)));
            });
        }

        private void showActivity() {
            Map<String, Object> peer = requirePeer(); if (peer == null) return;
            String id = UiSupport.str(peer, "id");
            String name = UiSupport.str(peer, "displayName", UiSupport.str(peer, "name"));
            win.async(() -> win.client.get("/api/peers/activity", Map.of("id", id)), result -> {
                long sent = UiSupport.num(result, "sent"), received = UiSupport.num(result, "received");
                StringBuilder report = new StringBuilder();
                report.append("Transfers sent: ").append(sent).append(" (").append(formatBytes(UiSupport.num(result, "sentBytes"))).append(")\n");
                report.append("Transfers received: ").append(received).append(" (").append(formatBytes(UiSupport.num(result, "receivedBytes"))).append(")\n");
                report.append("Successful: ").append(UiSupport.num(result, "successful"))
                        .append("   Failed or declined: ").append(UiSupport.num(result, "failed"));
                List<Map<String, Object>> items = UiSupport.maps(result.get("items"));
                report.append("\n\nRecent activity:");
                if (items.isEmpty()) report.append("\nNo transfer history for this device yet.");
                for (Map<String, Object> item : items) {
                    report.append("\n• ").append(UiSupport.str(item, "status"))
                            .append(" — ").append(UiSupport.str(item, "label"))
                            .append(" — ").append(formatBytes(UiSupport.num(item, "total")));
                }
                UiSupport.info(win.stage(), "Device activity — " + name, report.toString());
            }, ex -> UiSupport.warn(win.stage(), "Device activity", MainWindow.shortError(ex)));
        }

        private void revoke() {
            Map<String, Object> p = requirePeer(); if (p == null) return;
            String name = UiSupport.str(p, "displayName", UiSupport.str(p, "name"));
            if (!UiSupport.bool(p, "hasCode")) {
                UiSupport.info(win.stage(), "Revoke access", "This device has no saved pairing credential to revoke.");
                return;
            }
            if (!UiSupport.confirm(win.stage(), "Revoke device access",
                    "Revoke " + name + "'s saved pairing credential? It will no longer be able to connect until paired again. Its profile will be kept.")) return;
            win.async(() -> win.client.post("/api/peers/revoke", body("id", UiSupport.str(p, "id"))),
                    result -> { peerSignature = ""; win.setStatus("Device access revoked"); win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Revoke access", MainWindow.shortError(ex)));
        }

        private void forget() {
            Map<String, Object> p = requirePeer(); if (p == null) return;
            String name = UiSupport.str(p, "name");
            if (!UiSupport.confirm(win.stage(), "Forget device", "Forget " + name + " and its saved pairing code?")) return;
            win.async(() -> win.client.post("/api/peers/forget", body("id", UiSupport.str(p, "id"))),
                    result -> { peerSignature = ""; win.setStatus("Device forgotten"); win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Forget device", MainWindow.shortError(ex)));
        }
        private void generateOneTimeCode() {
            if (!UiSupport.confirm(win.stage(), "Generate one-time pairing code",
                    "This code can pair one new device once and expires after five minutes. At least one device must have encryption enabled so the persistent credential can be exchanged safely. It does not replace your normal pairing code. Continue?")) return;
            win.async(() -> win.client.post("/api/code/one-time", Map.of()), result -> {
                String value = UiSupport.str(result, "oneTimeCode");
                oneTimeCode.setText("One-time code: " + value + "  ·  expires in five minutes");
                UiSupport.copy(value);
                win.setStatus("One-time code generated and copied. It expires after five minutes or one confirmed pairing; encryption is required.");
                win.pollNow();
            }, ex -> UiSupport.warn(win.stage(), "One-time pairing code", MainWindow.shortError(ex)));
        }

        private void newCode() {
            if (!UiSupport.confirm(win.stage(), "New pairing code", "Make a new pairing code? Other devices that saved the old code will need to enter the new one.")) return;
            win.async(() -> win.client.post("/api/code/regenerate", Map.of()), result -> { win.setStatus("A new pairing code was created"); win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Pairing code", MainWindow.shortError(ex)));
        }
    }

    // ---------------------------------------------------------------- Transfers
    static final class TransfersTab extends VBox {
        private final MainWindow win;
        private final TableView<Map<String, Object>> table = new TableView<>();
        private final Set<String> asked = new HashSet<>();
        private final ArrayDeque<Map<String, Object>> pending = new ArrayDeque<>();
        private Alert current;
        private String currentId;
        private boolean currentExpired;
        private String ids = "";
        private String downloadDir = "";
        private final Preferences celebrationPrefs = Preferences.userNodeForPackage(MainWindow.class);
        private final Label celebration = new Label("🎉  Transfer complete!  ✨");
        private final Map<String, String> previousStatuses = new HashMap<>();
        private boolean transferStateInitialized;
        TransfersTab(MainWindow win) {
            this.win = win; setSpacing(14); setPadding(new Insets(20, 22, 20, 22)); getStyleClass().add("tab-page");
            table.getStyleClass().add("data-table");
            celebration.setStyle("-fx-font-size: 18px; -fx-font-weight: bold; -fx-text-fill: #f39a43;");
            celebration.setVisible(false); celebration.setManaged(false);
            table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
            table.getColumns().addAll(
                    mapColumn("Direction", t -> UiSupport.str(t, "direction").equals("send") ? "↑ Sending" : "↓ Receiving", 105),
                    mapColumn("Device", t -> UiSupport.str(t, "peerName"), 135),
                    mapColumn("What", t -> {
                        String label = UiSupport.str(t, "label", "…"); int files = (int) UiSupport.num(t, "files");
                        return files > 1 ? label + "  (" + UiSupport.num(t, "filesDone") + "/" + files + " files)" : label;
                    }, 180),
                    mapColumn("Progress", t -> {
                        long total = UiSupport.num(t, "total"), done = UiSupport.num(t, "done");
                        return UiSupport.str(t, "status").equals("done") ? "100%" : total > 0 ? (100 * done / total) + "%" : "—";
                    }, 90),
                    mapColumn("Size", t -> UiSupport.num(t, "total") > 0 ? UiSupport.size(UiSupport.num(t, "done")) + " / " + UiSupport.size(UiSupport.num(t, "total")) : "", 130),
                    mapColumn("Speed", t -> UiSupport.str(t, "status").equals("done") ? "avg " + UiSupport.speed(UiSupport.decimal(t, "avgSpeed")) : UiSupport.speed(UiSupport.decimal(t, "speed")), 100),
                    mapColumn("Duplicates", t -> UiSupport.num(t, "duplicates") > 0 ? UiSupport.num(t, "duplicates") + " already present" : "", 125),
                    mapColumn("Status", DesktopTabs::statusText, 220));
            table.setPlaceholder(muted("Transfers will appear here when you send or receive files."));
            VBox.setVgrow(table, Priority.ALWAYS);
            HBox actions = buttonRow(button("Cancel selected", this::cancel), button("Send next", this::sendNext), button("Retry / resume selected", this::retry),
                    button("Clear finished", this::clear), button("Open received files folder", this::openFolder));
            getChildren().addAll(sectionTitle("Current transfers"), celebration, table, actions);
        }
        void onState(Map<String, Object> state) {
            Map<String, Object> me = (Map<String, Object>) state.getOrDefault("self", Map.of());
            downloadDir = UiSupport.str(me, "downloadDir");
            List<Map<String, Object>> incoming = UiSupport.maps(state.get("incoming"));
            Set<String> live = new HashSet<>();
            for (Map<String, Object> inc : incoming) {
                String id = UiSupport.str(inc, "id");
                live.add(id);
                if (asked.add(id)) pending.addLast(inc);
            }
            pending.removeIf(inc -> !live.contains(UiSupport.str(inc, "id"))); // expired or decided elsewhere
            asked.retainAll(live);
            if (current != null && !live.contains(currentId)) { currentExpired = true; current.close(); }
            win.setBadge("Transfers", pending.size() + (current != null && !currentExpired ? 1 : 0));
            if (!pending.isEmpty() && current == null) Platform.runLater(this::showNextPrompt);
            List<Map<String, Object>> transfers = new ArrayList<>(UiSupport.maps(state.get("transfers")));
            for (Map<String, Object> transfer : transfers) {
                String id = UiSupport.str(transfer, "id"), status = UiSupport.str(transfer, "status");
                String previous = previousStatuses.put(id, status);
                if (transferStateInitialized && "done".equals(status) && !"done".equals(previous)) celebrateTransfer();
            }
            transferStateInitialized = true;
            Collections.reverse(transfers);
            String next = transfers.stream().map(t -> UiSupport.str(t, "id")).reduce("", (a, b) -> a + ";" + b);
            String keep = selectedId();
            ids = next;
            table.getItems().setAll(transfers);
            if (keep != null) transfers.stream().filter(t -> keep.equals(UiSupport.str(t, "id"))).findFirst().ifPresent(table.getSelectionModel()::select);
        }
        private void celebrateTransfer() {
            if (celebrationPrefs.getBoolean("transferSounds", true)) {
                try { java.awt.Toolkit.getDefaultToolkit().beep(); } catch (Exception ignored) { }
            }
            if (celebrationPrefs.getBoolean("transferConfetti", true)) {
                celebration.setVisible(true); celebration.setManaged(true); celebration.setOpacity(1);
                javafx.animation.FadeTransition fade = new javafx.animation.FadeTransition(Duration.seconds(2.2), celebration);
                fade.setFromValue(1); fade.setToValue(0);
                fade.setOnFinished(event -> { celebration.setVisible(false); celebration.setManaged(false); celebration.setOpacity(1); });
                fade.playFromStart();
            }
        }
        private String selectedId() { Map<String, Object> m = table.getSelectionModel().getSelectedItem(); return m == null ? null : UiSupport.str(m, "id"); }
        /** Shows one incoming-transfer question at a time; never switches tabs. */
        private void showNextPrompt() {
            if (current != null) return;
            Map<String, Object> inc = pending.pollFirst();
            if (inc == null) return;
            win.setBadge("Transfers", pending.size() + 1);
            win.bringToFront();
            try {
                prompt(inc);
            } finally {
                current = null; currentId = null; currentExpired = false;
                win.setBadge("Transfers", pending.size());
                if (!pending.isEmpty()) Platform.runLater(this::showNextPrompt);
            }
        }
        private void prompt(Map<String, Object> inc) {
            String peer = UiSupport.str(inc, "peerName");
            StringBuilder text = new StringBuilder(peer + " (" + UiSupport.str(inc, "host") + ") wants to send you:\n\n")
                    .append(UiSupport.str(inc, "label")).append("\n")
                    .append(UiSupport.num(inc, "count")).append(" file(s), ").append(UiSupport.size(UiSupport.num(inc, "total")))
                    .append("\n\nIt will be saved in: ").append(downloadDir);
            List<Object> top = (List<Object>) inc.getOrDefault("top", List.of());
            if (top.size() > 1) text.append("\n\nIncludes: ").append(String.join(", ", top.stream().limit(5).map(String::valueOf).toList()));
            Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
            alert.initOwner(win.stage()); alert.setTitle("Incoming files"); alert.setHeaderText("Incoming transfer from " + peer); alert.setContentText(text.toString());
            ButtonType accept = new ButtonType("Accept", ButtonBar.ButtonData.YES);
            ButtonType decline = new ButtonType("Decline", ButtonBar.ButtonData.NO);
            alert.getButtonTypes().setAll(accept, decline);
            current = alert; currentId = UiSupport.str(inc, "id"); currentExpired = false;
            boolean want = alert.showAndWait().orElse(decline) == accept;
            if (currentExpired) return; // the request ended while the question was open
            win.async(() -> win.client.post("/api/incoming/decide", body("id", UiSupport.str(inc, "id"), "accept", want)),
                    r -> win.pollNow(), ex -> win.setStatus(MainWindow.shortError(ex)));
        }
        private void sendNext() {
            String id = selectedId();
            if (id == null) { win.setStatus("Select a queued transfer first"); return; }
            win.async(() -> win.client.post("/api/transfers/first", body("id", id)), r -> win.pollNow(),
                    ex -> UiSupport.warn(win.stage(), "Queue", MainWindow.shortError(ex)));
        }
        private void cancel() {
            String id = selectedId(); if (id == null) { win.setStatus("Select a transfer first"); return; }
            win.async(() -> win.client.post("/api/transfers/cancel", body("id", id)), r -> win.pollNow());
        }
        private void retry() {
            String id = selectedId(); if (id == null) { win.setStatus("Select a failed or cancelled transfer first"); return; }
            win.async(() -> win.client.post("/api/transfers/retry", body("id", id)), r -> { ids = ""; win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Retry transfer", MainWindow.shortError(ex)));
        }
        private void clear() {
            win.async(() -> win.client.post("/api/transfers/clear", Map.of()), r -> { ids = ""; win.pollNow(); });
        }
        private void openFolder() {
            if (downloadDir.isBlank()) return;
            try { openPath(Path.of(downloadDir)); } catch (RuntimeException ex) { UiSupport.warn(win.stage(), "Open folder", ex.getMessage()); }
        }
    }

    // ---------------------------------------------------------------- Browse
    static final class BrowseTab extends VBox {
        private final MainWindow win;
        private final ComboBox<Map<String, Object>> peerCombo = new ComboBox<>();
        private final ListView<BrowseItem> list = new ListView<>();
        private final Label breadcrumb = new Label("");
        private final Label hint = muted("Choose a paired device that is online. That device must have shared something in its My shares tab.");
        private final Label pullLabel = muted("");
        private final Button cancelPull = new Button("Cancel download");
        private String peerId, peerName, share, path = "", pullId;
        private String peerSignature = "";
        private long requestSequence;
        private static final Set<String> IMAGE = Set.of(".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp");
        private static final Set<String> VIDEO = Set.of(".mp4", ".m4v", ".mkv", ".webm", ".mov", ".avi", ".wmv", ".flv");
        private static final Set<String> AUDIO = Set.of(".mp3", ".wav", ".flac", ".ogg", ".m4a", ".aac", ".opus");
        private static final Set<String> TEXT = Set.of(".txt", ".md", ".log", ".json", ".csv", ".xml", ".yml", ".yaml", ".ini", ".cfg", ".py", ".java", ".js", ".ts", ".c", ".h", ".cpp", ".cs", ".go", ".rs", ".sh", ".bat", ".sql", ".css", ".html", ".htm");
        BrowseTab(MainWindow win) {
            this.win = win; setSpacing(13); setPadding(new Insets(20, 22, 20, 22)); getStyleClass().add("tab-page");
            HBox top = buttonRow(new Label("Device:"), peerCombo, button("↑ Up", this::goUp), button("Refresh", this::load));
            peerCombo.setPrefWidth(280); peerCombo.setPromptText("Choose a device…");
            peerCombo.setCellFactory(v -> new ListCell<>() { @Override protected void updateItem(Map<String, Object> item, boolean empty) { super.updateItem(item, empty); setText(empty || item == null ? null : UiSupport.str(item, "name")); } });
            peerCombo.setButtonCell(new ListCell<>() { @Override protected void updateItem(Map<String, Object> item, boolean empty) { super.updateItem(item, empty); setText(empty || item == null ? "Choose a device…" : UiSupport.str(item, "name")); } });
            peerCombo.valueProperty().addListener((obs, old, value) -> {
                peerId = value == null ? null : UiSupport.str(value, "id");
                peerName = value == null ? "" : UiSupport.str(value, "name"); share = null; path = ""; load();
            });
            breadcrumb.getStyleClass().add("breadcrumb");
            list.setCellFactory(v -> new ListCell<>() { @Override protected void updateItem(BrowseItem item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) setText(null);
                else setText((item.type.equals("dir") || item.type.equals("share") ? "▰  " : "▤  ") + item.name + (item.type.equals("file") ? "    ·    " + UiSupport.size(item.size) : ""));
            }});
            list.setOnMouseClicked(event -> { if (event.getClickCount() == 2) openSelected(); });
            VBox.setVgrow(list, Priority.ALWAYS);
            hint.setMaxWidth(Double.MAX_VALUE);
            cancelPull.setVisible(false); cancelPull.setManaged(false); cancelPull.setOnAction(e -> cancelPull());
            HBox actions = buttonRow(button("Open / watch", this::openSelected), button("Save a copy…", this::saveSelected), button("Download folder…", this::downloadFolder), cancelPull);
            getChildren().addAll(sectionTitle("Browse shared files"), top, breadcrumb, list, hint, actions, pullLabel);
        }
        void onState(Map<String, Object> state) {
            List<Map<String, Object>> eligible = UiSupport.maps(state.get("peers")).stream().filter(p -> UiSupport.bool(p, "online") && UiSupport.bool(p, "hasCode")).toList();
            String sig = eligible.stream().map(p -> UiSupport.str(p, "id") + "|" + UiSupport.str(p, "name")).reduce("", (a, b) -> a + ";" + b);
            if (!sig.equals(peerSignature)) {
                String keep = peerId;
                peerSignature = sig;
                peerCombo.getItems().setAll(eligible);
                Map<String, Object> restored = eligible.stream()
                        .filter(p -> keep != null && keep.equals(UiSupport.str(p, "id")))
                        .findFirst().orElse(null);
                if (restored != null) {
                    peerCombo.setValue(restored);
                } else if (keep != null) {
                    peerCombo.getSelectionModel().clearSelection();
                    peerId = null; peerName = ""; share = null; path = "";
                    load();
                }
            }
            showPull(UiSupport.maps(state.get("pulls")));
        }
        private void load() {
            long request = ++requestSequence;
            list.getItems().clear();
            if (peerId == null) { breadcrumb.setText(""); hint.setVisible(true); hint.setManaged(true); return; }
            hint.setVisible(false); hint.setManaged(false); breadcrumb.setText("Loading…");
            String p = peerId, s = share, rel = path;
            win.async(() -> s == null ? win.client.get("/api/remote/shares", Map.of("peer", p))
                            : win.client.get("/api/remote/list", body("peer", p, "share", s, "path", rel)),
                    result -> {
                        if (request != requestSequence) return;
                        List<BrowseItem> items = new ArrayList<>();
                        if (s == null) {
                            for (Map<String, Object> item : UiSupport.maps(result.get("shares"))) items.add(new BrowseItem("share", UiSupport.str(item, "name"), 0));
                            breadcrumb.setText(peerName + (items.isEmpty() ? "  ·  nothing shared yet" : ""));
                        } else {
                            for (Map<String, Object> item : UiSupport.maps(result.get("items"))) {
                                boolean dir = UiSupport.bool(item, "dir");
                                items.add(new BrowseItem(dir ? "dir" : "file", UiSupport.str(item, "name"), UiSupport.num(item, "size")));
                            }
                            String trail = peerName + "  ›  " + share + (path.isBlank() ? "" : "  ›  " + path.replace("/", "  ›  "));
                            breadcrumb.setText(trail + (UiSupport.bool(result, "truncated") ? "  ·  list limited to 5,000 items" : ""));
                        }
                        list.getItems().setAll(items);
                    }, ex -> { if (request == requestSequence) breadcrumb.setText("Couldn't load: " + MainWindow.shortError(ex)); });
        }
        private String join(String name) { return path.isBlank() ? name : path + "/" + name; }
        private void openSelected() {
            BrowseItem item = list.getSelectionModel().getSelectedItem(); if (item == null) return;
            if (item.type.equals("share")) { share = item.name; path = ""; load(); }
            else if (item.type.equals("dir")) { path = join(item.name); load(); }
            else openRemoteFile(peerId, share, join(item.name), item.name, item.size);
        }
        private void goUp() {
            if (path != null && !path.isBlank()) { int i = path.lastIndexOf('/'); path = i < 0 ? "" : path.substring(0, i); }
            else if (share != null) share = null;
            load();
        }
        private void saveSelected() {
            BrowseItem item = list.getSelectionModel().getSelectedItem();
            if (item == null || !item.type.equals("file")) { win.setStatus("Select a file to save a copy of it"); return; }
            saveCopy(peerId, share, join(item.name), item.name);
        }
        private void saveCopy(String peer, String shareName, String remotePath, String fileName) {
            Path target = UiSupport.chooseSave(win.stage(), "Save a copy", fileName);
            if (target == null) return;
            win.setStatus("Saving " + fileName + "…");
            win.async(() -> { win.client.downloadTo(peer, shareName, remotePath, target, null); return target; },
                    dest -> win.setStatus("Saved " + dest), ex -> UiSupport.warn(win.stage(), "Save a copy", MainWindow.shortError(ex)));
        }
        private void downloadFolder() {
            if (peerId == null) { win.setStatus("Choose a device first"); return; }
            BrowseItem item = list.getSelectionModel().getSelectedItem();
            String targetShare, targetPath;
            if (item != null && item.type.equals("share")) { targetShare = item.name; targetPath = ""; }
            else if (item != null && item.type.equals("dir")) { targetShare = share; targetPath = join(item.name); }
            else if (share != null) { targetShare = share; targetPath = path; }
            else { win.setStatus("Open a shared folder, or select one, to download it"); return; }
            Path dest = UiSupport.chooseFolder(win.stage(), "Download into which folder?", null);
            if (dest == null) return;
            win.async(() -> win.client.post("/api/remote/pull", body("peerId", peerId, "share", targetShare, "path", targetPath, "dest", dest.toString())),
                    result -> { win.setStatus("Folder download started"); win.pollNow(); }, ex -> UiSupport.warn(win.stage(), "Download folder", MainWindow.shortError(ex)));
        }
        private void cancelPull() {
            if (pullId == null) return;
            String id = pullId;
            win.async(() -> win.client.post("/api/pulls/cancel", body("id", id)), result -> win.pollNow(), ex -> win.setStatus(MainWindow.shortError(ex)));
        }
        private void showPull(List<Map<String, Object>> pulls) {
            if (pulls.isEmpty()) { pullLabel.setText(""); pullId = null; cancelPull.setVisible(false); cancelPull.setManaged(false); return; }
            Map<String, Object> p = pulls.get(0); pullId = UiSupport.str(p, "id");
            boolean active = !UiSupport.bool(p, "finished"); cancelPull.setVisible(active); cancelPull.setManaged(active);
            String status = UiSupport.str(p, "status");
            String text;
            if (status.equals("Downloading")) {
                long done = UiSupport.num(p, "doneBytes"), total = UiSupport.num(p, "bytes");
                int pct = total > 0 ? (int) (100 * done / total) : 100;
                text = "Downloading " + UiSupport.str(p, "name") + " from " + UiSupport.str(p, "peer") + ": " + UiSupport.num(p, "doneFiles") + "/" + UiSupport.num(p, "files") + " files, " + UiSupport.size(done) + " of " + UiSupport.size(total) + " (" + pct + "%)";
            } else if (status.equals("Scanning")) text = "Scanning " + UiSupport.str(p, "name") + " (" + UiSupport.num(p, "files") + " files found)…";
            else if (status.equals("Done")) text = "Downloaded " + UiSupport.str(p, "name") + " (" + UiSupport.num(p, "files") + " files) to " + UiSupport.str(p, "dest");
            else if (status.equals("Failed")) text = "Download failed: " + UiSupport.str(p, "error");
            else text = "Download " + status.toLowerCase(Locale.ROOT);
            pullLabel.setText(text);
        }
        private void openRemoteFile(String peer, String shareName, String remotePath, String name, long size) {
            String lower = name.toLowerCase(Locale.ROOT); int dot = lower.lastIndexOf('.'); String ext = dot >= 0 ? lower.substring(dot) : "";
            if (IMAGE.contains(ext) && size <= 40_000_000) {
                win.setStatus("Loading " + name + "…");
                win.async(() -> win.client.fetchBytes(peer, shareName, remotePath, 40_000_000), bytes -> showImage(name, bytes),
                        ex -> UiSupport.warn(win.stage(), "Open", MainWindow.shortError(ex)));
            } else if (VIDEO.contains(ext) || AUDIO.contains(ext)) {
                showMedia(win.client.fileUrl(peer, shareName, remotePath), name, VIDEO.contains(ext));
            } else if (TEXT.contains(ext) && size <= 2_000_000) {
                win.async(() -> win.client.fetchBytes(peer, shareName, remotePath, 2_000_000), bytes -> showText(name, bytes),
                        ex -> UiSupport.warn(win.stage(), "Open", MainWindow.shortError(ex)));
            } else {
                Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
                alert.initOwner(win.stage()); alert.setTitle(name); alert.setHeaderText(name + "  ·  " + UiSupport.size(size));
                alert.setContentText("This file type cannot be previewed in the window.");
                ButtonType save = new ButtonType("Save a copy…", ButtonBar.ButtonData.YES);
                ButtonType external = new ButtonType("Open in default app", ButtonBar.ButtonData.OTHER);
                alert.getButtonTypes().setAll(save, external, ButtonType.CANCEL);
                ButtonType chosen = alert.showAndWait().orElse(ButtonType.CANCEL);
                if (chosen == save) saveCopy(peer, shareName, remotePath, name);
                else if (chosen == external) { try { openUrl(win.client.fileUrl(peer, shareName, remotePath)); } catch (RuntimeException ex) { UiSupport.warn(win.stage(), "Open", ex.getMessage()); } }
            }
        }
        private void showImage(String name, byte[] bytes) {
            Image image = new Image(new ByteArrayInputStream(bytes));
            if (image.isError()) { UiSupport.warn(win.stage(), "Open", "Couldn't read " + name + " as an image."); return; }
            ImageView view = new ImageView(image); view.setPreserveRatio(true); view.setFitWidth(1200); view.setFitHeight(850);
            ScrollPane scroll = new ScrollPane(view); scroll.setFitToWidth(true); scroll.setFitToHeight(true);
            Stage stage = new Stage(); stage.initOwner(win.stage()); stage.setTitle(name); stage.setScene(new Scene(new StackPane(scroll), Math.min(1100, image.getWidth() + 40), Math.min(780, image.getHeight() + 40))); stage.show();
        }
        private void showText(String name, byte[] bytes) {
            TextArea area = new TextArea(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)); area.setEditable(false); area.setWrapText(false);
            VBox layout = new VBox(area); VBox.setVgrow(area, Priority.ALWAYS);
            Stage stage = new Stage(); stage.initOwner(win.stage()); stage.setTitle(name); stage.setScene(new Scene(layout, 850, 600)); stage.show();
        }
        private void showMedia(String url, String name, boolean video) {
            try {
                Media media = new Media(url);
                MediaPlayer player = new MediaPlayer(media);
                Stage stage = new Stage(); stage.initOwner(win.stage()); stage.setTitle(name);
                VBox layout = new VBox(10); layout.setPadding(new Insets(12));
                MediaView view = new MediaView(player); view.setPreserveRatio(true); view.setFitWidth(880); view.setFitHeight(500);
                if (video) { StackPane screen = new StackPane(view); screen.setMinSize(640, 360); VBox.setVgrow(screen, Priority.ALWAYS); layout.getChildren().add(screen); }
                else { Label audioTitle = new Label("♫   " + name); audioTitle.setStyle("-fx-font-size: 20px; -fx-padding: 35px;"); audioTitle.setAlignment(Pos.CENTER); layout.getChildren().add(audioTitle); }
                Slider seek = new Slider(0, 1, 0); Label timeLabel = new Label("0:00 / 0:00"); Button play = new Button("Pause"); Slider volume = new Slider(0, 1, 0.8); volume.setPrefWidth(110);
                HBox controls = new HBox(10, play, seek, timeLabel, new Label("Volume"), volume); controls.setAlignment(Pos.CENTER_LEFT); HBox.setHgrow(seek, Priority.ALWAYS);
                layout.getChildren().add(controls);
                play.setOnAction(e -> { if (player.getStatus() == MediaPlayer.Status.PLAYING) player.pause(); else player.play(); });
                volume.valueProperty().bindBidirectional(player.volumeProperty());
                seek.setOnMouseReleased(e -> { if (player.getTotalDuration() != null) player.seek(player.getTotalDuration().multiply(seek.getValue())); });
                player.currentTimeProperty().addListener((obs, old, now) -> {
                    Duration total = player.getTotalDuration();
                    if (total != null && total.toMillis() > 0 && !seek.isValueChanging()) seek.setValue(now.toMillis() / total.toMillis());
                    timeLabel.setText(time(now) + " / " + time(total));
                });
                player.setOnReady(() -> { player.play(); if (player.getTotalDuration() != null) timeLabel.setText("0:00 / " + time(player.getTotalDuration())); });
                player.setOnPlaying(() -> play.setText("Pause"));
                player.setOnPaused(() -> play.setText("Play"));
                player.setOnStopped(() -> play.setText("Play"));
                player.setOnError(() -> UiSupport.warn(stage, "Playback", "This media format could not be played inside the app. Use Open elsewhere."));
                Button elsewhere = new Button("Open elsewhere"); elsewhere.setOnAction(e -> { try { openUrl(url); } catch (RuntimeException ex) { UiSupport.warn(stage, "Open elsewhere", ex.getMessage()); } }); controls.getChildren().add(elsewhere);
                stage.setScene(new Scene(layout, video ? 920 : 640, video ? 600 : 240));
                stage.setOnHidden(e -> player.dispose()); stage.show();
            } catch (Exception ex) {
                try { openUrl(url); } catch (RuntimeException ignored) { UiSupport.warn(win.stage(), "Playback", "This media type is not supported by this JavaFX runtime: " + MainWindow.shortError(ex)); }
            }
        }
        private String time(Duration d) {
            if (d == null || d.isUnknown() || d.isIndefinite()) return "0:00";
            long seconds = Math.max(0, (long) d.toSeconds()); return (seconds / 60) + ":" + String.format(Locale.ROOT, "%02d", seconds % 60);
        }
        private record BrowseItem(String type, String name, long size) {}
    }

    // ---------------------------------------------------------------- Clipboard
    static final class ClipboardTab extends VBox {
        private final MainWindow win;
        private final ComboBox<Map<String, Object>> peer = new ComboBox<>();
        private final TextArea sendBox = new TextArea();
        private final ListView<Map<String, Object>> list = new ListView<>();
        private final TextArea view = new TextArea();
        private final CheckBox autoCopy = new CheckBox("Copy incoming text to my clipboard automatically");
        private final CheckBox autoSend = new CheckBox("Automatically send clipboard changes to the selected device");
        private String lastAutoSent = null;
        private boolean copyingIncoming = false;
        private final Preferences prefs = Preferences.userNodeForPackage(ClipboardTab.class);
        private final Set<String> seen = new HashSet<>();
        private boolean firstState = true;
        private String peerSig = "", ids = "", shownId;
        ClipboardTab(MainWindow win) {
            this.win = win; setSpacing(14); setPadding(new Insets(20, 22, 20, 22)); getStyleClass().add("tab-page");
            peer.setPrefWidth(250); peer.setCellFactory(v -> new ListCell<>() { @Override protected void updateItem(Map<String, Object> item, boolean empty) { super.updateItem(item, empty); setText(empty || item == null ? null : UiSupport.str(item, "name")); } });
            peer.setButtonCell(new ListCell<>() { @Override protected void updateItem(Map<String, Object> item, boolean empty) { super.updateItem(item, empty); setText(empty || item == null ? "Choose a device…" : UiSupport.str(item, "name")); } });
            Button sendClipboard = button("Send my clipboard", this::sendClipboard);
            Button sendTyped = button("Send text below", this::sendTyped);
            sendBox.setPromptText("Type or paste text to send to the other device…"); sendBox.setPrefRowCount(4); sendBox.setWrapText(true);
            autoCopy.setSelected(prefs.getBoolean("autocopy", false)); autoCopy.selectedProperty().addListener((o, a, b) -> prefs.putBoolean("autocopy", b));
            autoSend.setSelected(prefs.getBoolean("autosend", false)); autoSend.selectedProperty().addListener((o, a, b) -> {
                prefs.putBoolean("autosend", b);
                if (b) lastAutoSent = Clipboard.getSystemClipboard().getString();
            });
            HBox sendRow = buttonRow(new Label("Send to:"), peer, sendClipboard, sendTyped);
            view.setEditable(false); view.setWrapText(true);
            list.setCellFactory(v -> new ListCell<>() { @Override protected void updateItem(Map<String, Object> item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) setText(null);
                else setText((UiSupport.str(item, "dir").equals("in") ? "↓ from " : "↑ to ") + UiSupport.str(item, "peerName") + "  ·  " + UiSupport.when(UiSupport.num(item, "time")) + "\n" + UiSupport.str(item, "preview").replace("\n", " ↵ "));
            }});
            list.getSelectionModel().selectedItemProperty().addListener((o, old, item) -> showSelected(item));
            SplitPane split = new SplitPane(list, view); split.setOrientation(Orientation.HORIZONTAL); split.setDividerPositions(0.36); VBox.setVgrow(split, Priority.ALWAYS);
            HBox historyActions = buttonRow(button("Copy", () -> { if (!view.getText().isEmpty()) { UiSupport.copy(view.getText()); win.setStatus("Copied"); } }),
                    button("Delete", this::deleteSelected), button("Clear all", this::clearAll));
            getChildren().addAll(sectionTitle("Send text between paired devices"), sendRow, sendBox, autoCopy, autoSend,
                    sectionTitle("Recent clipboard messages"), split, historyActions,
                    muted("Texts are kept in memory only and disappear when KitsuneLink closes. Only paired devices can send you text."));
        }
        void onState(Map<String, Object> state) {
            List<Map<String, Object>> peers = UiSupport.maps(state.get("peers")).stream().filter(p -> UiSupport.bool(p, "online") && UiSupport.bool(p, "hasCode")).toList();
            String sig = peers.stream().map(p -> UiSupport.str(p, "id") + "|" + UiSupport.str(p, "name")).reduce("", (a, b) -> a + ";" + b);
            if (!sig.equals(peerSig)) {
                String keep = peer.getValue() == null ? null : UiSupport.str(peer.getValue(), "id"); peerSig = sig; peer.getItems().setAll(peers);
                if (keep != null) peers.stream().filter(p -> keep.equals(UiSupport.str(p, "id"))).findFirst().ifPresent(peer::setValue);
                if (peers.isEmpty()) peer.setPromptText("No paired device online");
            }
            List<Map<String, Object>> texts = UiSupport.maps(state.get("texts"));
            if (firstState) {
                texts.forEach(t -> seen.add(UiSupport.str(t, "id")));
                lastAutoSent = Clipboard.getSystemClipboard().getString();
                firstState = false;
            } else {
                for (Map<String, Object> t : texts) {
                    String id = UiSupport.str(t, "id");
                    if (seen.add(id) && UiSupport.str(t, "dir").equals("in")) {
                        win.setStatus("Text received from " + UiSupport.str(t, "peerName"));
                        if (autoCopy.isSelected()) {
                            copyingIncoming = true;
                            win.async(() -> win.client.get("/api/text/get", Map.of("id", id)), result -> {
                                String received = UiSupport.str(result, "text");
                                lastAutoSent = received;
                                UiSupport.copy(received);
                                copyingIncoming = false;
                            }, ex -> copyingIncoming = false);
                        }
                    }
                }
            }
            if (autoSend.isSelected() && !copyingIncoming && peer.getValue() != null) {
                String clipboard = Clipboard.getSystemClipboard().getString();
                if (clipboard != null && !clipboard.isBlank() && clipboard.length() <= 200_000 && !clipboard.equals(lastAutoSent)) {
                    lastAutoSent = clipboard;
                    String peerId = UiSupport.str(peer.getValue(), "id");
                    String peerName = UiSupport.str(peer.getValue(), "name");
                    win.async(() -> win.client.post("/api/text/send", body("peerId", peerId, "text", clipboard)),
                            result -> win.setStatus("Clipboard synced to " + peerName),
                            ex -> win.setStatus("Clipboard sync failed: " + MainWindow.shortError(ex)));
                }
            }
            String next = texts.stream().map(t -> UiSupport.str(t, "id")).reduce("", (a, b) -> a + ";" + b);
            if (!next.equals(ids)) {
                ids = next; String keep = shownId;
                List<Map<String, Object>> reversed = new ArrayList<>(texts); Collections.reverse(reversed); list.getItems().setAll(reversed);
                if (keep != null) reversed.stream().filter(t -> keep.equals(UiSupport.str(t, "id"))).findFirst().ifPresent(list.getSelectionModel()::select);
            }
        }
        private void showSelected(Map<String, Object> item) {
            if (item == null) return;
            shownId = UiSupport.str(item, "id"); String id = shownId;
            win.async(() -> win.client.get("/api/text/get", Map.of("id", id)), result -> { if (id.equals(shownId)) view.setText(UiSupport.str(result, "text")); },
                    ex -> win.setStatus(MainWindow.shortError(ex)));
        }
        private void send(String text) {
            Map<String, Object> p = peer.getValue();
            if (p == null) { win.setStatus("Choose a paired device first"); return; }
            if (text == null || text.isBlank()) { win.setStatus("There is nothing to send"); return; }
            if (text.length() > 200_000) { UiSupport.warn(win.stage(), "Send text", "The limit is 200,000 characters per message."); return; }
            String id = UiSupport.str(p, "id"), name = UiSupport.str(p, "name");
            win.async(() -> win.client.post("/api/text/send", body("peerId", id, "text", text)), result -> {
                win.setStatus("Sent to " + name); sendBox.clear(); win.pollNow();
            }, ex -> UiSupport.warn(win.stage(), "Send text", MainWindow.shortError(ex)));
        }
        private void sendClipboard() { send(Clipboard.getSystemClipboard().getString()); }
        private void sendTyped() { send(sendBox.getText()); }
        private void deleteSelected() {
            if (shownId == null) return; String id = shownId;
            win.async(() -> win.client.post("/api/text/delete", body("id", id)), result -> { shownId = null; view.clear(); ids = ""; win.pollNow(); });
        }
        private void clearAll() {
            if (!UiSupport.confirm(win.stage(), "Clear clipboard history", "Remove all text messages from this session?")) return;
            win.async(() -> win.client.post("/api/text/clear", Map.of()), result -> { shownId = null; view.clear(); ids = ""; win.pollNow(); });
        }
    }

    // ---------------------------------------------------------------- Shares
    static final class SharesTab extends VBox {
        private final MainWindow win;
        private final ListView<Map<String, Object>> list = new ListView<>();
        private String signature = "";
        private List<Map<String, Object>> knownPeers = List.of();
        SharesTab(MainWindow win) {
            this.win = win; setSpacing(14); setPadding(new Insets(20, 22, 20, 22)); getStyleClass().add("tab-page");
            list.setCellFactory(v -> new ListCell<>() { @Override protected void updateItem(Map<String, Object> s, boolean empty) {
                super.updateItem(s, empty);
                if (empty || s == null) setText(null);
                else setText((UiSupport.str(s, "kind").equals("folder") ? "▰ Folder  " : "▤ File  ") + UiSupport.str(s, "name") + "   —   " + UiSupport.str(s, "path") + (UiSupport.bool(s, "expired") ? "   (EXPIRED)" : UiSupport.num(s, "expiresAt") > 0 ? "   (temporary)" : "") + (UiSupport.bool(s, "exists", true) ? "" : "   (missing!)"));
            }});
            VBox.setVgrow(list, Priority.ALWAYS);
            getChildren().addAll(sectionTitle("Your shared items"), muted("Share folders or files so paired devices can browse, view and stream them without copying. Sharing is read-only: other devices cannot change or delete your files."), list,
                    buttonRow(button("Share a folder…", this::addFolder), button("Share a file…", this::addFiles), button("Device access…", this::editAccess), button("Stop sharing selected", this::remove)));
        }
        void onState(Map<String, Object> state) {
            knownPeers = UiSupport.maps(state.get("peers"));
            List<Map<String, Object>> shares = UiSupport.maps(state.get("shares"));
            String next = shares.stream().map(s -> UiSupport.str(s, "name") + "|" + UiSupport.str(s, "path") + "|" + UiSupport.bool(s, "exists") + "|" + UiSupport.num(s, "expiresAt") + "|" + UiSupport.bool(s, "expired") + "|" + String.valueOf(s.getOrDefault("allowedPeers", List.of()))).reduce("", (a, b) -> a + ";" + b);
            if (!next.equals(signature)) {
                String keep = list.getSelectionModel().getSelectedItem() == null ? null : UiSupport.str(list.getSelectionModel().getSelectedItem(), "name");
                signature = next; list.getItems().setAll(shares);
                if (keep != null) shares.stream().filter(s -> keep.equals(UiSupport.str(s, "name"))).findFirst().ifPresent(list.getSelectionModel()::select);
            }
        }
        private void editAccess() {
            Map<String, Object> share = list.getSelectionModel().getSelectedItem();
            if (share == null) { UiSupport.info(win.stage(), "Device access", "Select a shared item first."); return; }
            String name = UiSupport.str(share, "name");
            List<String> current = new ArrayList<>();
            for (Object value : (List<?>) share.getOrDefault("allowedPeers", List.of())) if (value instanceof String id) current.add(id);
            Dialog<ButtonType> dialog = new Dialog<>(); dialog.initOwner(win.stage());
            dialog.setTitle("Shared item access"); dialog.setHeaderText("Choose which paired devices can access “" + name + "”");
            ButtonType save = new ButtonType("Save access", ButtonBar.ButtonData.OK_DONE);
            dialog.getDialogPane().getButtonTypes().addAll(save, ButtonType.CANCEL);
            List<CheckBox> checks = new ArrayList<>(); VBox content = new VBox(9);
            content.getChildren().add(muted("Select devices to restrict access. Leaving every device unchecked means all paired devices can access this item."));
            for (Map<String,Object> peer : knownPeers) {
                if (!UiSupport.bool(peer, "hasCode") || UiSupport.bool(peer, "blocked")) continue;
                String id = UiSupport.str(peer, "id");
                CheckBox check = new CheckBox(UiSupport.str(peer, "displayName", UiSupport.str(peer, "name")) + "  ·  " + id);
                check.setSelected(current.contains(id)); check.setUserData(id); checks.add(check); content.getChildren().add(check);
            }
            if (checks.isEmpty()) content.getChildren().add(muted("No paired devices are available. Pair a device before restricting this share."));
            content.setPadding(new Insets(12)); dialog.getDialogPane().setContent(content);
            dialog.showAndWait().filter(save::equals).ifPresent(choice -> {
                List<String> allowed = checks.stream().filter(CheckBox::isSelected).map(c -> String.valueOf(c.getUserData())).toList();
                win.async(() -> win.client.post("/api/shares/permissions", body("name", name, "allowedPeers", allowed)),
                        result -> { signature = ""; win.setStatus(allowed.isEmpty() ? "Share available to all paired devices" : "Share access restrictions saved"); win.pollNow(); },
                        ex -> UiSupport.warn(win.stage(), "Share access", MainWindow.shortError(ex)));
            });
        }

        private void addFolder() {
            Path path = UiSupport.chooseFolder(win.stage(), "Choose a folder to share", null); if (path != null) add(path);
        }
        private void addFiles() {
            for (Path path : UiSupport.chooseFiles(win.stage(), "Choose files to share")) add(path);
        }
        private void add(Path path) {
            ChoiceDialog<String> duration = new ChoiceDialog<>("No expiry", List.of("No expiry", "1 hour", "8 hours", "24 hours", "7 days"));
            duration.initOwner(win.stage()); duration.setTitle("Share duration");
            duration.setHeaderText("Choose how long this item should remain shared");
            Optional<String> chosen = duration.showAndWait(); if (chosen.isEmpty()) return;
            long seconds = switch (chosen.get()) {
                case "1 hour" -> 3600L; case "8 hours" -> 8L * 3600;
                case "24 hours" -> 24L * 3600; case "7 days" -> 7L * 24 * 3600;
                default -> 0L;
            };
            win.async(() -> win.client.post("/api/shares/add", body("path", path.toAbsolutePath().toString(), "expiresInSeconds", seconds)),
                    result -> { win.setStatus("Shared " + path.getFileName() + (seconds == 0 ? "" : " temporarily")); signature = ""; win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Share", MainWindow.shortError(ex)));
        }
        private void remove() {
            Map<String, Object> item = list.getSelectionModel().getSelectedItem(); if (item == null) return;
            String name = UiSupport.str(item, "name");
            if (!UiSupport.confirm(win.stage(), "Stop sharing", "Remove " + name + " from your shared items? The original file will not be deleted.")) return;
            win.async(() -> win.client.post("/api/shares/remove", body("name", name)), result -> { signature = ""; win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Stop sharing", MainWindow.shortError(ex)));
        }
    }

    // ---------------------------------------------------------------- Sync
    static final class SyncTab extends VBox {
        private final MainWindow win;
        private final TableView<Map<String,Object>> roots = new TableView<>();
        private final TableView<Map<String,Object>> jobs = new TableView<>();
        private String rootSignature="", jobSignature="";
        SyncTab(MainWindow win) {
            this.win=win; setSpacing(14); setPadding(new Insets(20,22,20,22)); getStyleClass().add("tab-page");
            roots.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
            roots.getColumns().addAll(mapColumn("Registered folder",r->UiSupport.str(r,"name"),180),mapColumn("Local path",r->UiSupport.str(r,"path"),440));
            roots.setPrefHeight(135); roots.setPlaceholder(new Label("No local sync roots registered"));
            jobs.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
            jobs.getColumns().addAll(mapColumn("Device",j->UiSupport.str(j,"peerName",UiSupport.str(j,"peerId")),135),mapColumn("Remote folder",j->UiSupport.str(j,"remoteRootName"),135),mapColumn("Mode",j->UiSupport.str(j,"mode"),85),mapColumn("Status",j->UiSupport.str(j,"status")+(UiSupport.str(j,"error").isBlank()?"":" — "+UiSupport.str(j,"error")),230),mapColumn("Files",j->UiSupport.num(j,"filesTransferred")+"",65),mapColumn("Conflicts",j->UiSupport.num(j,"conflicts")+"",75),mapColumn("Last sync",j->UiSupport.when(UiSupport.num(j,"lastRun")),130));
            jobs.setPlaceholder(new Label("No sync jobs configured")); VBox.setVgrow(jobs,Priority.ALWAYS);
            getChildren().addAll(sectionTitle("Folder synchronisation"),muted("Register a folder on this device so paired devices can synchronise with it. Then create a job against a registered folder on the other device. Two-way sync preserves simultaneous edits as conflict copies. Deletion propagation is off by default and requires permission on the receiving device."),sectionTitle("Local sync roots"),roots,buttonRow(button("Register folder…",this::addRoot),button("Remove selected root",this::removeRoot)),new Separator(),sectionTitle("Sync jobs"),jobs,buttonRow(button("Create sync job…",this::createJob),button("Run now",this::run),button("Pause / resume",this::togglePause),button("Remove job",this::removeJob)));
        }
        void onState(Map<String,Object> state) {
            List<Map<String,Object>> r=UiSupport.maps(state.get("syncRoots")); String rs=r.stream().map(x->UiSupport.str(x,"id")+"|"+UiSupport.str(x,"name")+"|"+UiSupport.str(x,"path")).reduce("",(a,b)->a+";"+b);
            if(!rs.equals(rootSignature)){rootSignature=rs;roots.getItems().setAll(r);}
            List<Map<String,Object>> j=UiSupport.maps(state.get("syncJobs")); String js=j.stream().map(x->UiSupport.str(x,"id")+"|"+UiSupport.str(x,"status")+"|"+UiSupport.str(x,"error")+"|"+UiSupport.num(x,"filesTransferred")+"|"+UiSupport.num(x,"conflicts")+"|"+UiSupport.num(x,"lastRun")+"|"+UiSupport.bool(x,"paused")).reduce("",(a,b)->a+";"+b);
            if(!js.equals(jobSignature)){String keep=jobs.getSelectionModel().getSelectedItem()==null?null:UiSupport.str(jobs.getSelectionModel().getSelectedItem(),"id");jobSignature=js;jobs.getItems().setAll(j);if(keep!=null)j.stream().filter(x->keep.equals(UiSupport.str(x,"id"))).findFirst().ifPresent(jobs.getSelectionModel()::select);}
        }
        private void addRoot(){Path p=UiSupport.chooseFolder(win.stage(),"Choose a local sync folder",null);if(p==null)return;win.async(()->win.client.post("/api/sync/roots/add",body("path",p.toString())),r->{rootSignature="";win.setStatus("Registered sync folder "+p.getFileName());win.pollNow();},ex->UiSupport.warn(win.stage(),"Sync root",MainWindow.shortError(ex)));}
        private void removeRoot(){Map<String,Object>r=roots.getSelectionModel().getSelectedItem();if(r==null)return;if(!UiSupport.confirm(win.stage(),"Remove sync root","Remove this folder from the sync-root registry? Files on disk will not be deleted."))return;win.async(()->win.client.post("/api/sync/roots/remove",body("id",UiSupport.str(r,"id"))),x->{rootSignature="";win.pollNow();},ex->UiSupport.warn(win.stage(),"Remove sync root",MainWindow.shortError(ex)));}
        private void createJob(){
            List<Map<String,Object>> peers=UiSupport.maps(win.latestState()==null?null:win.latestState().get("peers")).stream().filter(p->UiSupport.bool(p,"hasCode")&&!UiSupport.bool(p,"blocked")).toList();
            if(peers.isEmpty()){UiSupport.info(win.stage(),"Create sync job","Pair with another device first.");return;}
            List<String> labels=peers.stream().map(p->UiSupport.str(p,"displayName",UiSupport.str(p,"name"))+"  ["+UiSupport.str(p,"id")+"]").toList();
            ChoiceDialog<String> pd=new ChoiceDialog<>(labels.get(0),labels);pd.initOwner(win.stage());pd.setTitle("Sync device");pd.setHeaderText("Choose a paired device");Optional<String> selected=pd.showAndWait();if(selected.isEmpty())return;
            Map<String,Object> peer=peers.get(labels.indexOf(selected.get()));String peerId=UiSupport.str(peer,"id");
            win.async(()->win.client.post("/api/sync/remote-roots",body("peerId",peerId)),remote->{
                List<Map<String,Object>> rr=UiSupport.maps(remote.get("roots"));if(rr.isEmpty()){UiSupport.info(win.stage(),"Remote sync roots","Register a folder on the other device first, in its Sync tab.");return;}
                List<String> names=rr.stream().map(x->UiSupport.str(x,"name")+"  ["+UiSupport.str(x,"id")+"]").toList();ChoiceDialog<String> rd=new ChoiceDialog<>(names.get(0),names);rd.initOwner(win.stage());rd.setTitle("Remote folder");rd.setHeaderText("Choose the folder on the other device");Optional<String> rootChoice=rd.showAndWait();if(rootChoice.isEmpty())return;
                Map<String,Object> remoteRoot=rr.get(names.indexOf(rootChoice.get()));Path local=UiSupport.chooseFolder(win.stage(),"Choose the local folder to synchronise",null);if(local==null)return;
                ChoiceDialog<String> md=new ChoiceDialog<>("two-way",List.of("two-way","pull","push"));md.initOwner(win.stage());md.setTitle("Sync direction");md.setHeaderText("Choose synchronisation direction");Optional<String> mode=md.showAndWait();if(mode.isEmpty())return;
                String intervalText=UiSupport.input(win.stage(),"Sync interval","How often should the remote folder be reconciled? Enter 30–86400 seconds (default 300):","300");if(intervalText==null)return;long interval;try{interval=Long.parseLong(intervalText.trim());if(interval<30||interval>86400)throw new NumberFormatException();}catch(NumberFormatException ex){UiSupport.warn(win.stage(),"Sync interval","Enter a whole number from 30 to 86400 seconds.");return;}
                String exclusionText=UiSupport.input(win.stage(),"Excluded file patterns","Comma-separated glob patterns. Leave blank to include all names (internal staging files remain excluded):","*.tmp,*.part,.DS_Store,Thumbs.db");if(exclusionText==null)return;
                List<String> exclusions=Arrays.stream(exclusionText.split(",")).map(String::trim).filter(x->!x.isEmpty()).toList();
                CheckBox deletes=new CheckBox("Propagate deletions (requires permission on the other device)");Alert confirm=new Alert(Alert.AlertType.CONFIRMATION);confirm.initOwner(win.stage());confirm.setTitle("Deletion policy");confirm.setHeaderText("Choose how deleted files are handled");confirm.getDialogPane().setContent(deletes);if(confirm.showAndWait().filter(ButtonType.OK::equals).isEmpty())return;
                Map<String,Object> request=body("peerId",peerId,"remoteRootId",UiSupport.str(remoteRoot,"id"),"remoteRootName",UiSupport.str(remoteRoot,"name"),"localRoot",local.toString(),"mode",mode.get(),"intervalSeconds",interval,"exclusions",exclusions,"propagateDeletes",deletes.isSelected());
                win.async(()->win.client.post("/api/sync/jobs/create",request),created->{jobSignature="";win.setStatus("Sync job created");win.pollNow();},ex->UiSupport.warn(win.stage(),"Create sync job",MainWindow.shortError(ex)));
            },ex->UiSupport.warn(win.stage(),"Remote sync roots",MainWindow.shortError(ex)));
        }
        private Map<String,Object> selected(){Map<String,Object>j=jobs.getSelectionModel().getSelectedItem();if(j==null)UiSupport.info(win.stage(),"Sync jobs","Select a sync job first.");return j;}
        private void run(){Map<String,Object>j=selected();if(j==null)return;win.async(()->win.client.post("/api/sync/jobs/run",body("id",UiSupport.str(j,"id"))),r->{jobSignature="";win.pollNow();},ex->UiSupport.warn(win.stage(),"Run sync",MainWindow.shortError(ex)));}
        private void togglePause(){Map<String,Object>j=selected();if(j==null)return;boolean paused=UiSupport.bool(j,"paused")||"Paused".equals(UiSupport.str(j,"status"));String route=paused?"/api/sync/jobs/resume":"/api/sync/jobs/pause";win.async(()->win.client.post(route,body("id",UiSupport.str(j,"id"))),r->{jobSignature="";win.pollNow();},ex->UiSupport.warn(win.stage(),"Sync job",MainWindow.shortError(ex)));}
        private void removeJob(){Map<String,Object>j=selected();if(j==null)return;if(!UiSupport.confirm(win.stage(),"Remove sync job","Remove this job? The synchronised folders and files will remain on disk."))return;win.async(()->win.client.post("/api/sync/jobs/remove",body("id",UiSupport.str(j,"id"))),r->{jobSignature="";win.pollNow();},ex->UiSupport.warn(win.stage(),"Remove sync job",MainWindow.shortError(ex)));}
    }

    // ---------------------------------------------------------------- Settings
    static final class SettingsTab extends VBox {
        private final MainWindow win;
        private final TextField name = new TextField();
        private final TextField folder = new TextField();
        private final CheckBox encryption = new CheckBox("Encrypt transfers (recommended)");
        private final CheckBox notifications = new CheckBox("Desktop notifications");
        private final CheckBox transferSounds = new CheckBox("Play a sound when a transfer finishes");
        private final CheckBox transferConfetti = new CheckBox("Show a small celebration when a transfer finishes");
        private final CheckBox keepRunning = new CheckBox("Keep running in the background when the window is closed");
        private final ComboBox<String> theme = new ComboBox<>();
        private final ColorPicker accent = new ColorPicker(javafx.scene.paint.Color.web("#168F83"));
        private final TextField speed = new TextField();
        private final ComboBox<Integer> parallel = new ComboBox<>();
        private final ComboBox<String> receiveOrganization = new ComboBox<>();
        private final CheckBox bandwidthSchedule = new CheckBox("Enable scheduled bandwidth limit");
        private final TextField scheduleStart = new TextField("22:00");
        private final TextField scheduleEnd = new TextField("07:00");
        private final TextField scheduleSpeed = new TextField("0.5");
        private final Label updateInfo = new Label("Checking GitHub for updates…");
        private final Label info = muted("");
        private Map<String, Object> state;
        private boolean loaded;
        SettingsTab(MainWindow win) {
            this.win = win; setSpacing(16); setPadding(new Insets(20, 22, 20, 22)); getStyleClass().add("tab-page");
            GridPane form = new GridPane(); form.setHgap(16); form.setVgap(14); form.setMaxWidth(800);
            ColumnConstraints labelCol = new ColumnConstraints(); labelCol.setMinWidth(205);
            ColumnConstraints valueCol = new ColumnConstraints(); valueCol.setHgrow(Priority.ALWAYS);
            form.getColumnConstraints().addAll(labelCol, valueCol);
            name.setPrefColumnCount(36); folder.setPrefColumnCount(36);
            Button browse = button("Browse…", () -> { Path p = UiSupport.chooseFolder(win.stage(), "Choose where received files are saved", folder.getText()); if (p != null) folder.setText(p.toString()); });
            HBox pathRow = new HBox(8, folder, browse); HBox.setHgrow(folder, Priority.ALWAYS);
            theme.getItems().addAll("System", "Light", "Dark", "Black");
            if (Preferences.userNodeForPackage(MainWindow.class).getBoolean("foxThemeUnlocked", false)) theme.getItems().add("Fox");
            theme.setValue("System");
            theme.valueProperty().addListener((o, a, b) -> applyAppearance());
            accent.setTooltip(new Tooltip("Choose your own interface accent colour"));
            accent.setOnAction(e -> applyAppearance());
            Button resetAccent = button("Reset accent", () -> { accent.setValue(javafx.scene.paint.Color.web("#168F83")); applyAppearance(); });
            HBox appearance = new HBox(10, theme, accent, resetAccent); appearance.setAlignment(Pos.CENTER_LEFT);
            form.addRow(0, new Label("This device's name"), name);
            form.addRow(1, new Label("Save received files in"), pathRow);
            form.addRow(2, new Label("Encryption"), encryption);
            form.addRow(3, new Label("Automatic acceptance"), muted("Configure this separately for each paired device in Devices → Device profile."));
            form.addRow(4, new Label("Notifications"), notifications);
            transferSounds.setSelected(Preferences.userNodeForPackage(MainWindow.class).getBoolean("transferSounds", true));
            transferConfetti.setSelected(Preferences.userNodeForPackage(MainWindow.class).getBoolean("transferConfetti", true));
            form.addRow(14, new Label("Transfer celebrations"), new VBox(5, transferSounds, transferConfetti));
            speed.setPromptText("0 = unlimited"); speed.setPrefColumnCount(8);
            parallel.getItems().addAll(1, 2, 3, 4, 5, 6, 7, 8); parallel.setValue(2);
            form.addRow(5, new Label("Speed limit (MB/s)"), new HBox(10, speed, muted("What this PC sends and downloads. 0 = no limit.")));
            form.addRow(6, new Label("Sends at the same time"), new HBox(10, parallel, muted("Extra transfers wait in the queue.")));
            receiveOrganization.getItems().addAll("By sender", "By file type", "One folder");
            receiveOrganization.setValue("By sender");
            form.addRow(7, new Label("Organize received files"), new VBox(4, receiveOrganization,
                    muted("By sender keeps the existing layout. By file type sorts into Images, Videos, Audio, Documents, Archives and Other.")));
            form.addRow(8, new Label("Appearance"), appearance);
            form.addRow(9, new Label("Accent colour"), muted("Choose any colour. It updates highlights, buttons, focus rings and progress indicators, and is saved on this PC."));
            form.addRow(10, new Label("Background operation"), keepRunning);
            keepRunning.setSelected(win.keepRunningInBackground());
            keepRunning.selectedProperty().addListener((o, a, b) -> win.setKeepRunningInBackground(b));
            CheckBox rightClick = new CheckBox("Show \"Send with KitsuneLink\" in the file manager's right-click menu");
            if (win.contextMenuAvailable()) {
                rightClick.setDisable(true);
                win.queryContextMenu(installed -> { rightClick.setSelected(installed); rightClick.setDisable(false); });
                rightClick.setOnAction(e -> { rightClick.setDisable(true); win.setContextMenu(rightClick.isSelected(), now -> { rightClick.setSelected(now); rightClick.setDisable(false); }); });
            } else {
                rightClick.setDisable(true);
                rightClick.setTooltip(new Tooltip("Available in the installed app (not when running from source)"));
            }
            form.addRow(11, new Label("Bandwidth schedule"), new VBox(5, bandwidthSchedule,
                    new HBox(8, muted("From"), scheduleStart, muted("until"), scheduleEnd, muted("local time")),
                    new HBox(8, muted("Limit (MB/s)"), scheduleSpeed),
                    muted("Repeats daily, including overnight windows. Outside this window the normal speed limit applies.")));
            form.addRow(12, new Label("Right-click menu"), rightClick);
            Button checkUpdates = button("Check now", this::checkUpdates);
            updateInfo.setWrapText(true);
            form.addRow(13, new Label("Software updates"), new VBox(5, updateInfo, checkUpdates));
            Button wake = button("Wake a device on the network…", () -> {
                String mac = UiSupport.input(win.stage(), "Wake-on-LAN", "Enter the sleeping device's wired or Wi-Fi MAC address:", "");
                if (mac == null || mac.isBlank()) return;
                String broadcast = UiSupport.input(win.stage(), "Wake-on-LAN", "Broadcast address (usually 255.255.255.255):", "255.255.255.255");
                if (broadcast == null || broadcast.isBlank()) return;
                win.async(() -> win.client.post("/api/network/wake", body("mac", mac.trim(), "broadcast", broadcast.trim())),
                        result -> win.setStatus("Wake-on-LAN packet sent"), ex -> UiSupport.warn(win.stage(), "Wake-on-LAN", MainWindow.shortError(ex)));
            });
            Button quit = button("Quit KitsuneLink completely", win::quitCompletely);
            VBox note = new VBox(5, sectionTitle("Security"), muted("Encryption protects files while they travel across Wi-Fi. A transfer is encrypted if either device has encryption enabled. Turning it off may be slightly faster, but files are readable to anyone who can observe the network."));
            HBox actions = buttonRow(button("Save settings", this::save), button("Undo changes", this::reload));
            getChildren().addAll(sectionTitle("Preferences"), form, note, actions, wake, quit, new Separator(), info);
        }
        void onState(Map<String, Object> state) {
            this.state = state;
            if (Preferences.userNodeForPackage(MainWindow.class).getBoolean("foxThemeUnlocked", false)
                    && !theme.getItems().contains("Fox")) theme.getItems().add("Fox");
            Map<String, Object> update = (Map<String, Object>) state.getOrDefault("update", Map.of());
            String updateStatus = UiSupport.str(update, "status", "checking");
            if (updateStatus.equals("checking")) updateInfo.setText("Checking GitHub Releases for a newer stable version…");
            else if (updateStatus.equals("error")) updateInfo.setText("Update check unavailable: " + UiSupport.str(update, "error"));
            else if (UiSupport.bool(update, "available")) updateInfo.setText("Update available: " + UiSupport.str(update, "releaseName", UiSupport.str(update, "latestVersion")) + " (" + UiSupport.str(update, "latestVersion") + ")\n" + UiSupport.str(update, "url"));
            else updateInfo.setText("You're running the latest release (" + UiSupport.str(update, "currentVersion", "unknown") + ").");
            Map<String, Object> me = (Map<String, Object>) state.getOrDefault("self", Map.of());
            info.setText("KitsuneLink " + UiSupport.str(me, "version") + "\nOther devices connect to this PC on TCP port " + UiSupport.num(me, "tcpPort") + "; discovery uses UDP port " + UiSupport.num(me, "discoveryPort") + ".\n\nFeatures loaded: " + String.join(", ", ((List<Object>) state.getOrDefault("features", List.of())).stream().map(String::valueOf).toList()));
            if (!loaded) reload();
        }
        private void checkUpdates() {
            updateInfo.setText("Checking GitHub Releases…");
            win.async(() -> win.client.post("/api/update/check", Map.of()), result -> {
                String status = UiSupport.str(result, "status", "checking");
                if (status.equals("error")) updateInfo.setText("Update check unavailable: " + UiSupport.str(result, "error"));
                else if (UiSupport.bool(result, "available")) updateInfo.setText("Update available: " + UiSupport.str(result, "latestVersion") + "\n" + UiSupport.str(result, "url"));
                else updateInfo.setText("You're running the latest release (" + UiSupport.str(result, "currentVersion", "unknown") + ").");
            }, ex -> updateInfo.setText("Update check unavailable: " + MainWindow.shortError(ex)));
        }
        private void reload() {
            if (state == null) return;
            Map<String, Object> me = (Map<String, Object>) state.getOrDefault("self", Map.of());
            name.setText(UiSupport.str(me, "name")); folder.setText(UiSupport.str(me, "downloadDir"));
            encryption.setSelected(UiSupport.bool(me, "encryption")); notifications.setSelected(UiSupport.bool(me, "notifications", true));
            long kb = UiSupport.num(me, "speedLimitKB"); speed.setText(kb <= 0 ? "0" : String.format(Locale.ROOT, "%.2f", kb / 1024.0).replaceAll("\\.?0+$", ""));
            long mc = UiSupport.num(me, "maxConcurrent"); parallel.setValue((int) (mc < 1 ? 2 : mc));
            receiveOrganization.setValue(switch (UiSupport.str(me, "receiveOrganization", "sender")) {
                case "type" -> "By file type"; case "flat" -> "One folder"; default -> "By sender";
            });
            bandwidthSchedule.setSelected(UiSupport.bool(me, "bandwidthScheduleEnabled"));
            scheduleStart.setText(UiSupport.str(me, "bandwidthScheduleStart", "22:00"));
            scheduleEnd.setText(UiSupport.str(me, "bandwidthScheduleEnd", "07:00"));
            long scheduledKB = UiSupport.num(me, "bandwidthScheduleLimitKB");
            scheduleSpeed.setText(String.format(Locale.ROOT, "%.2f", scheduledKB / 1024.0).replaceAll("\\.?0+$", ""));
            try { accent.setValue(javafx.scene.paint.Color.web(win.savedAccent())); } catch (IllegalArgumentException ignored) { accent.setValue(javafx.scene.paint.Color.web("#168F83")); }
            theme.setValue(switch (win.themeChoice()) { case "dark" -> "Dark"; case "black" -> "Black"; case "light" -> "Light"; case "fox" -> "Fox"; default -> "System"; });
            loaded = true;
        }
        private void applyAppearance() {
            if (win.stage().getScene() == null) return;
            String choice = theme.getValue() == null ? "system" : theme.getValue().toLowerCase(Locale.ROOT);
            javafx.scene.paint.Color c = accent.getValue() == null ? javafx.scene.paint.Color.web("#168F83") : accent.getValue();
            String hex = String.format(Locale.ROOT, "#%02X%02X%02X", Math.round(c.getRed()*255), Math.round(c.getGreen()*255), Math.round(c.getBlue()*255));
            win.applyTheme(win.stage().getScene(), choice, hex);
        }
        private void save() {
            Preferences.userNodeForPackage(MainWindow.class).putBoolean("transferSounds", transferSounds.isSelected());
            Preferences.userNodeForPackage(MainWindow.class).putBoolean("transferConfetti", transferConfetti.isSelected());
            if (state != null && UiSupport.bool((Map<String, Object>) state.get("self"), "encryption") && !encryption.isSelected()) {
                if (!UiSupport.confirm(win.stage(), "Turn off encryption?", "Without encryption, anyone on your network could read files you send and receive. Turn it off anyway?")) { encryption.setSelected(true); return; }
            }
            double mbps;
            try { mbps = speed.getText().isBlank() ? 0 : Double.parseDouble(speed.getText().trim().replace(',', '.')); if (mbps < 0) throw new NumberFormatException(); }
            catch (NumberFormatException nfe) { UiSupport.warn(win.stage(), "Settings", "Speed limit must be a number like 5 or 0.5 (0 = unlimited)."); return; }
            String organization = switch (receiveOrganization.getValue() == null ? "By sender" : receiveOrganization.getValue()) {
                case "By file type" -> "type"; case "One folder" -> "flat"; default -> "sender";
            };
            double scheduledMbps;
            try {
                scheduledMbps = scheduleSpeed.getText().isBlank() ? 0.5 : Double.parseDouble(scheduleSpeed.getText().trim().replace(',', '.'));
                java.time.LocalTime a = java.time.LocalTime.parse(scheduleStart.getText().trim());
                java.time.LocalTime b = java.time.LocalTime.parse(scheduleEnd.getText().trim());
                if (scheduledMbps <= 0 || a.equals(b)) throw new IllegalArgumentException();
            } catch (RuntimeException bad) {
                UiSupport.warn(win.stage(), "Bandwidth schedule", "Enter valid 24-hour times (HH:mm), different start/end times, and a speed above 0 MB/s.");
                return;
            }
            Map<String, Object> data = body("speedLimitKB", Math.round(mbps * 1024), "maxConcurrent", parallel.getValue() == null ? 2 : parallel.getValue(), "receiveOrganization", organization,
                    "bandwidthScheduleEnabled", bandwidthSchedule.isSelected(), "bandwidthScheduleStart", scheduleStart.getText().trim(),
                    "bandwidthScheduleEnd", scheduleEnd.getText().trim(), "bandwidthScheduleLimitKB", Math.round(scheduledMbps * 1024),
                    "name", name.getText(), "downloadDir", folder.getText(), "encryption", encryption.isSelected(),
                    "notifications", notifications.isSelected());
            win.async(() -> win.client.post("/api/settings", data), result -> { win.setStatus("Settings saved"); win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Settings", MainWindow.shortError(ex)));
        }
    }

    // ---------------------------------------------------------------- History
    static final class HistoryTab extends VBox {
        private final MainWindow win;
        private final TableView<Map<String, Object>> table = new TableView<>();
        private long lastRefresh;
        private String signature = "";
        HistoryTab(MainWindow win) {
            this.win = win; setSpacing(14); setPadding(new Insets(20, 22, 20, 22)); getStyleClass().add("tab-page");
            table.getStyleClass().add("data-table");
            table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
            table.getColumns().addAll(
                    mapColumn("When", t -> UiSupport.when(UiSupport.num(t, "finished")), 150),
                    mapColumn("Direction", t -> UiSupport.str(t, "direction").equals("send") ? "Sent" : "Received", 90),
                    mapColumn("Device", t -> UiSupport.str(t, "peerName"), 145),
                    mapColumn("What", t -> UiSupport.str(t, "label") + (UiSupport.num(t, "files") > 1 ? "  (" + UiSupport.num(t, "files") + " files)" : ""), 190),
                    mapColumn("Size", t -> UiSupport.size(UiSupport.num(t, "total")), 90),
                    mapColumn("Result", t -> {
                        String s = UiSupport.str(t, "status"), err = UiSupport.str(t, "error");
                        return switch (s) { case "done" -> "Done"; case "declined" -> "Declined"; case "cancelled" -> "Cancelled"; default -> err.isBlank() ? "Failed" : "Failed: " + err; };
                    }, 190));
            table.setPlaceholder(muted("Completed transfers will be saved here. The latest 500 entries are kept.")); VBox.setVgrow(table, Priority.ALWAYS);
            getChildren().addAll(sectionTitle("Transfer history"), table,
                    buttonRow(button("Open received folder", this::openFolder), button("Remove entry", this::remove), button("Clear all…", this::clear)));
        }
        void onState(Map<String, Object> state) {
            if (System.currentTimeMillis() - lastRefresh > 5000) refresh();
        }
        void refresh() {
            lastRefresh = System.currentTimeMillis();
            win.async(() -> win.client.get("/api/history"), result -> {
                List<Map<String, Object>> items = UiSupport.maps(result.get("items"));
                String next = items.stream().map(m -> UiSupport.str(m, "id")).reduce("", (a, b) -> a + ";" + b);
                if (!next.equals(signature)) { String keep = selectedId(); signature = next; table.getItems().setAll(items); if (keep != null) items.stream().filter(m -> keep.equals(UiSupport.str(m, "id"))).findFirst().ifPresent(table.getSelectionModel()::select); }
            }, ex -> win.setStatus("History unavailable: " + MainWindow.shortError(ex)));
        }
        private String selectedId() { Map<String, Object> m = table.getSelectionModel().getSelectedItem(); return m == null ? null : UiSupport.str(m, "id"); }
        private void openFolder() {
            String id = selectedId(); if (id == null) { win.setStatus("Select a history entry first"); return; }
            win.async(() -> win.client.post("/api/history/open", body("id", id)), result -> win.setStatus("Opened received folder"), ex -> UiSupport.warn(win.stage(), "Open folder", MainWindow.shortError(ex)));
        }
        private void remove() {
            String id = selectedId(); if (id == null) return;
            win.async(() -> win.client.post("/api/history/delete", body("id", id)), result -> { signature = ""; refresh(); });
        }
        private void clear() {
            if (!UiSupport.confirm(win.stage(), "Clear transfer history", "Remove the whole transfer history? Your files will not be touched.")) return;
            win.async(() -> win.client.post("/api/history/clear", Map.of()), result -> { signature = ""; refresh(); });
        }
    }
}
