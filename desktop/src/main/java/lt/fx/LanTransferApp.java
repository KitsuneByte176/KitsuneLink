package lt.fx;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.image.Image;
import javafx.scene.control.Alert;
import javafx.stage.Stage;
import lt.UiLink;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class LanTransferApp extends Application {
    private EngineProcess engineProcess;
    private MainWindow mainWindow;
    private UiLink uiLink;
    /** Commands that arrive while the window is still starting. Touched on the FX thread only. */
    private final List<String> earlyCommands = new ArrayList<>();

    /** {@code --send file...} is how the file manager's "Send with KitsuneLink" hands over its selection. */
    private static List<Path> sendPaths(List<String> args) {
        List<Path> out = new ArrayList<>();
        if (args.isEmpty() || !args.get(0).equals("--send")) return out;
        for (String a : args.subList(1, args.size())) {
            try { out.add(Path.of(a).toAbsolutePath()); } catch (InvalidPathException ignored) { }
        }
        return out;
    }

    @Override public void start(Stage stage) {
        List<Path> toSend = sendPaths(getParameters().getRaw());
        Path home = EngineProcess.defaultHome();
        try {
            uiLink = UiLink.acquire(home, command -> Platform.runLater(() -> dispatch(command)));
        } catch (IOException ex) {
            uiLink = null; // run without the single-instance guard rather than not at all
        }
        boolean guardHeldByAnotherWindow = false;
        try {
            guardHeldByAnotherWindow = uiLink == null && java.nio.file.Files.exists(home.resolve("ui.guard"))
                    && UiLink.send(home, toSend.isEmpty() ? "SHOW" : UiLink.encodeSend(toSend), 16);
        } catch (RuntimeException ignored) { }
        if (guardHeldByAnotherWindow) { // KitsuneLink is already open: it has been told what to do
            Platform.exit();
            return;
        }

        engineProcess = new EngineProcess();
        try {
            EngineClient client = engineProcess.attachOrStart();
            mainWindow = new MainWindow(stage, client);
            Scene scene = new Scene(mainWindow.root(), 1240, 820);
            stage.setTitle("KitsuneLink");
            var appIcon = LanTransferApp.class.getResource("/lt/fx/kitsunelink.png");
            if (appIcon != null) stage.getIcons().add(new Image(appIcon.toExternalForm()));
            stage.setMinWidth(760);
            stage.setMinHeight(560);
            stage.setScene(scene);
            mainWindow.applyTheme(scene, mainWindow.savedTheme());
            Platform.setImplicitExit(false);
            stage.setOnCloseRequest(e -> {
                if (mainWindow.keepRunningInBackground()) {
                    e.consume();
                    stage.hide();
                } else {
                    e.consume();
                    mainWindow.quitCompletely();
                }
            });
            stage.show();
            mainWindow.startPolling();
            mainWindow.installContextMenuFirstRun();
            for (String command : earlyCommands) mainWindow.handleUiCommand(command);
            earlyCommands.clear();
            if (!toSend.isEmpty()) mainWindow.queueSend(toSend);
        } catch (Exception ex) {
            Alert alert = new Alert(Alert.AlertType.ERROR);
            alert.setTitle("KitsuneLink");
            alert.setHeaderText("Could not start KitsuneLink");
            alert.setContentText(ex.getMessage());
            alert.showAndWait();
            shutdown();
            Platform.exit();
        }
    }

    private void dispatch(String command) {
        if (mainWindow == null) earlyCommands.add(command);
        else mainWindow.handleUiCommand(command);
    }

    private void shutdown() {
        if (mainWindow != null) mainWindow.stopPolling();
        if (engineProcess != null) engineProcess.stop();
        if (uiLink != null) uiLink.close();
    }

    @Override public void stop() { shutdown(); }

    public static void main(String[] args) { launch(args); }
}
