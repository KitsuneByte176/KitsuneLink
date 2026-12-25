package lt.fx;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.stage.Stage;

public final class LanTransferApp extends Application {
    private EngineProcess engineProcess;
    private MainWindow mainWindow;

    @Override public void start(Stage stage) {
        engineProcess = new EngineProcess();
        try {
            EngineClient client = engineProcess.attachOrStart();
            mainWindow = new MainWindow(stage, client);
            Scene scene = new Scene(mainWindow.root(), 1240, 820);
            stage.setTitle("KitsuneLink");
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

    private void shutdown() {
        if (mainWindow != null) mainWindow.stopPolling();
        if (engineProcess != null) engineProcess.stop();
    }

    @Override public void stop() { shutdown(); }

    public static void main(String[] args) { launch(args); }
}
