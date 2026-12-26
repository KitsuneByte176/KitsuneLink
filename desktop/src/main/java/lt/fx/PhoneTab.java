package lt.fx;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.*;
import javafx.util.Duration;

import java.nio.file.Path;
import java.util.*;

/** Phone page: a QR code that opens a small web page on the phone for sending files and text to this PC. */
final class PhoneTab extends VBox {
    private final MainWindow win;
    private final Button startStop;
    private final Label status = DesktopTabs.muted("Phone access is off.");
    private final ImageView qr = new ImageView();
    private final ComboBox<String> addresses = new ComboBox<>();
    private final TextField link = new TextField();
    private final Label countdown = DesktopTabs.muted("");
    private final VBox pairing = new VBox(10);
    private boolean running;
    private long codeExpiresAt;

    PhoneTab(MainWindow win) {
        this.win = win;
        setSpacing(14);
        setPadding(new Insets(20, 22, 20, 22));
        getStyleClass().add("tab-page");

        Label intro = DesktopTabs.muted("Use the phone web page on the same Wi-Fi, or create a short-lived cross-network invitation for the native mobile app. "
                + "Cross-network invitations require your own reachable TLS rendezvous and relay services; the relay is optional and no KitsuneLink subscription is required. "
                + "Phone web access turns itself off after 30 idle minutes.");
        intro.setWrapText(true);

        startStop = DesktopTabs.button("Start phone access", this::toggle);

        qr.setFitWidth(260);
        qr.setFitHeight(260);
        qr.setPreserveRatio(true);
        link.setEditable(false);
        link.setPrefColumnCount(34);
        addresses.setOnAction(e -> showCode(addresses.getValue()));
        Label how = DesktopTabs.muted("Scan this with the phone's camera. The code works once and is valid for 10 minutes. "
                + "If you have several network connections, pick the one the phone is on.");
        how.setWrapText(true);
        HBox linkRow = new HBox(8, addresses, link);
        linkRow.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(link, Priority.ALWAYS);
        pairing.getChildren().addAll(qr, how, linkRow, countdown);
        pairing.setVisible(false);
        pairing.setManaged(false);

        HBox files = DesktopTabs.buttonRow(
                DesktopTabs.button("Send files to phone…", this::sendFiles),
                DesktopTabs.button("Open \"to phone\" folder", () -> post("/api/phone/open-share")),
                DesktopTabs.button("Open phone uploads", () -> post("/api/phone/open-uploads")),
                DesktopTabs.button("Clear \"to phone\" folder", this::clearShare));

        Button internetInvite = DesktopTabs.button("Create cross-network invitation…", this::createInternetInvite);
        getChildren().addAll(DesktopTabs.sectionTitle("Phone"), intro, startStop, internetInvite, status, pairing,
                new Separator(), DesktopTabs.sectionTitle("Files"),
                DesktopTabs.muted("Files you add here appear on the phone page. Files the phone sends are saved in a Phone folder inside your received-files folder."),
                files);

        Timeline tick = new Timeline(new KeyFrame(Duration.seconds(1), e -> updateCountdown()));
        tick.setCycleCount(Animation.INDEFINITE);
        tick.play();
    }

    void onState(Map<String, Object> state) {
        Map<String, Object> phone = UiSupport.map(state.get("phone"));
        running = UiSupport.bool(phone, "running");
        long sessions = UiSupport.num(phone, "sessions");
        startStop.setText(running ? "Stop phone access" : "Start phone access");
        status.setText(!running ? "Phone access is off."
                : sessions == 0 ? "Phone access is on. Waiting for a phone to scan the code."
                : sessions + (sessions == 1 ? " phone is connected." : " phones are connected."));
        if (!running) hidePairing();
    }

    private void toggle() {
        if (running) {
            win.async(() -> win.client.post("/api/phone/stop", Map.of()), r -> { hidePairing(); win.pollNow(); },
                    ex -> UiSupport.warn(win.stage(), "Phone access", MainWindow.shortError(ex)));
        } else {
            startStop.setDisable(true);
            win.async(() -> win.client.post("/api/phone/start", Map.of()), r -> { startStop.setDisable(false); presentCode(r); win.pollNow(); },
                    ex -> { startStop.setDisable(false); UiSupport.warn(win.stage(), "Phone access", MainWindow.shortError(ex)); });
        }
    }

    private void createInternetInvite() {
        TextInputDialog rendezvous = new TextInputDialog("your-server.example:45458");
        rendezvous.setTitle("Cross-network invitation");
        rendezvous.setHeaderText("Rendezvous service");
        rendezvous.setContentText("Public TLS hostname:port (default port 45458):");
        Optional<String> rendezvousValue = rendezvous.showAndWait();
        if (rendezvousValue.isEmpty()) return;
        TextInputDialog relay = new TextInputDialog("your-server.example:45457");
        relay.setTitle("Cross-network invitation");
        relay.setHeaderText("Relay service");
        relay.setContentText("Public TLS hostname:port (default port 45457):");
        Optional<String> relayValue = relay.showAndWait();
        if (relayValue.isEmpty()) return;
        try {
            Map<String, Object> rv = parseEndpoint(rendezvousValue.get(), 45458);
            Map<String, Object> rl = parseEndpoint(relayValue.get(), 45457);
            win.async(() -> win.client.post("/api/network/invitation/create", Map.of(
                    "rendezvousHost", rv.get("host"), "rendezvousPort", rv.get("port"),
                    "relayHost", rl.get("host"), "relayPort", rl.get("port"))),
                    this::showInternetInvite,
                    ex -> UiSupport.warn(win.stage(), "Cross-network invitation", MainWindow.shortError(ex)));
        } catch (IllegalArgumentException invalid) {
            UiSupport.warn(win.stage(), "Cross-network invitation", invalid.getMessage());
        }
    }

    private static Map<String, Object> parseEndpoint(String text, int defaultPort) {
        String value = text == null ? "" : text.trim();
        String host;
        int port = defaultPort;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close < 2) throw new IllegalArgumentException("Enter a valid [IPv6]:port endpoint.");
            host = value.substring(1, close);
            if (close + 1 < value.length()) {
                if (value.charAt(close + 1) != ':') throw new IllegalArgumentException("Expected :port after IPv6 address.");
                port = Integer.parseInt(value.substring(close + 2));
            }
        } else {
            int colon = value.lastIndexOf(':');
            if (colon > 0 && value.indexOf(':') == colon) {
                host = value.substring(0, colon);
                port = Integer.parseInt(value.substring(colon + 1));
            } else host = value;
        }
        if (host.isBlank() || host.length() > 253 || port < 1 || port > 65535)
            throw new IllegalArgumentException("Enter a valid hostname and port (1–65535).");
        return Map.of("host", host, "port", port);
    }

    private void showInternetInvite(Map<String, Object> result) {
        String invite = String.valueOf(result.getOrDefault("invitation", ""));
        if (invite.isBlank()) {
            UiSupport.warn(win.stage(), "Cross-network invitation", "The engine did not return an invitation.");
            return;
        }
        try {
            ImageView code = new ImageView(qrImage(invite, 320));
            code.setFitWidth(320); code.setFitHeight(320); code.setPreserveRatio(true);
            TextArea text = new TextArea(invite);
            text.setEditable(false); text.setWrapText(true); text.setPrefRowCount(4);
            String fingerprint = String.valueOf(result.getOrDefault("fingerprint", "Unavailable"));
            Label note = DesktopTabs.muted("Share this invitation with your phone. It expires in five minutes and contains no pairing code. Enter the desktop pairing code separately. Before approving on the phone, compare its displayed fingerprint with this desktop fingerprint:\\n" + fingerprint + "\\nKeep the invitation private.");
            Button copy = DesktopTabs.button("Copy invitation", () -> {
                ClipboardContent content = new ClipboardContent();
                content.putString(invite);
                Clipboard.getSystemClipboard().setContent(content);
            });
            VBox content = new VBox(10, code, note, text, copy);
            content.setAlignment(Pos.CENTER);
            content.setPadding(new Insets(12));
            Dialog<Void> dialog = new Dialog<>();
            dialog.setTitle("Cross-network invitation");
            dialog.getDialogPane().setContent(content);
            dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
            dialog.showAndWait();
            win.setStatus("Cross-network invitation created; it expires in five minutes.");
        } catch (WriterException failure) {
            UiSupport.warn(win.stage(), "Cross-network invitation", "Could not generate the QR code: " + failure.getMessage());
        }
    }

    private void presentCode(Map<String, Object> result) {
        List<String> urls = new ArrayList<>();
        Object raw = result.get("urls");
        if (raw instanceof List<?> list) for (Object o : list) urls.add(String.valueOf(o));
        if (urls.isEmpty()) {
            UiSupport.warn(win.stage(), "Phone access", "No local network address was found. Connect this PC to Wi-Fi or a network and try again.");
            return;
        }
        codeExpiresAt = System.currentTimeMillis() + UiSupport.num(result, "expiresInSeconds") * 1000;
        addresses.getItems().setAll(urls.stream().map(PhoneTab::hostOf).toList());
        addresses.setVisible(urls.size() > 1);
        addresses.setManaged(urls.size() > 1);
        urlsByHost.clear();
        for (String u : urls) urlsByHost.put(hostOf(u), u);
        addresses.setValue(hostOf(urls.get(0)));
        showCode(hostOf(urls.get(0)));
        pairing.setVisible(true);
        pairing.setManaged(true);
    }

    private final Map<String, String> urlsByHost = new LinkedHashMap<>();

    private static String hostOf(String url) {
        int s = url.indexOf("//") + 2, e = url.indexOf('/', s);
        return url.substring(s, e < 0 ? url.length() : e);
    }

    private void showCode(String host) {
        String url = urlsByHost.get(host);
        if (url == null) return;
        link.setText(url);
        try { qr.setImage(qrImage(url, 260)); }
        catch (WriterException ex) { UiSupport.warn(win.stage(), "Phone access", "Could not draw the code. Type the address into the phone instead."); }
    }

    private void hidePairing() {
        pairing.setVisible(false);
        pairing.setManaged(false);
        codeExpiresAt = 0;
    }

    private void updateCountdown() {
        if (!pairing.isVisible()) return;
        long left = (codeExpiresAt - System.currentTimeMillis()) / 1000;
        if (left <= 0) {
            countdown.setText("This code has expired. Press Stop and Start again for a new one.");
            qr.setImage(null);
            link.clear();
        } else {
            countdown.setText(String.format(Locale.ROOT, "Code valid for %d:%02d", left / 60, left % 60));
        }
    }

    private void sendFiles() {
        List<Path> paths = UiSupport.chooseFiles(win.stage(), "Choose files to put on the phone page");
        if (paths.isEmpty()) return;
        List<String> values = paths.stream().map(p -> p.toAbsolutePath().toString()).toList();
        win.async(() -> win.client.post("/api/phone/send-files", Map.of("paths", values)),
                r -> win.setStatus(UiSupport.num(r, "copied") + " file(s) are ready on the phone page"),
                ex -> UiSupport.warn(win.stage(), "Phone files", MainWindow.shortError(ex)));
    }

    private void clearShare() {
        if (!UiSupport.confirm(win.stage(), "Clear \"to phone\" folder", "Remove every file from the folder that the phone page lists? Your original files are not touched.")) return;
        win.async(() -> win.client.post("/api/phone/clear-share", Map.of()), r -> win.setStatus("The \"to phone\" folder is empty"),
                ex -> UiSupport.warn(win.stage(), "Phone files", MainWindow.shortError(ex)));
    }

    private void post(String endpoint) {
        win.async(() -> win.client.post(endpoint, Map.of()), r -> { }, ex -> UiSupport.warn(win.stage(), "Phone", MainWindow.shortError(ex)));
    }

    /** Black modules on a white background whatever the theme is, so every phone camera can read it. */
    static WritableImage qrImage(String text, int size) throws WriterException {
        BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, Map.of(EncodeHintType.MARGIN, 2));
        WritableImage img = new WritableImage(m.getWidth(), m.getHeight());
        PixelWriter pw = img.getPixelWriter();
        for (int y = 0; y < m.getHeight(); y++)
            for (int x = 0; x < m.getWidth(); x++)
                pw.setArgb(x, y, m.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
        return img;
    }
}
