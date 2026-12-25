package lt.features;

import lt.Config;
import lt.Engine;
import lt.Feature;
import lt.Platform;
import lt.UiLink;

import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;

/**
 * System tray icon and desktop notifications (all in Java, no extra libraries).
 *
 * Tray menu: open received files, copy pairing code, notifications on/off, quit.
 * Transfer history is shown by the JavaFX desktop. Without a tray (headless server, a desktop with no tray area)
 * notifications fall back to notify-send / osascript. Start the engine with --no-tray to turn the tray icon off.
 */
public final class TrayFeature implements Feature {
    private Engine e;
    private TrayIcon icon;

    @Override public String id() { return "tray"; }

    @Override public String description() { return "Tray icon and desktop notifications"; }

    @Override
    public void start(Engine engine) {
        this.e = engine;
        if (e.options.containsKey("no-tray")) return;
        System.setProperty("apple.awt.UIElement", "true"); // macOS: no Dock icon for the engine
        boolean tray = false;
        try {
            tray = !GraphicsEnvironment.isHeadless() && SystemTray.isSupported();
        } catch (Throwable ignored) { }
        if (!tray) {
            Engine.log("No system tray here; notifications use the desktop's own notifier if there is one");
            e.notifier = (title, text, error) -> Platform.notifyFallback(title, text);
            return;
        }
        EventQueue.invokeLater(this::build);
    }

    @Override
    public void stop() {
        if (icon != null) {
            try { SystemTray.getSystemTray().remove(icon); } catch (Throwable ignored) { }
        }
    }

    private void build() {
        try {
            Image img = makeIcon(64);
            PopupMenu menu = new PopupMenu();
            MenuItem title = new MenuItem("KitsuneLink - " + e.cfg.deviceName());
            title.setEnabled(false);
            menu.add(title);
            menu.addSeparator();

            MenuItem window = new MenuItem("Open KitsuneLink");
            window.addActionListener(ev -> openWindow());
            menu.add(window);

            MenuItem folder = new MenuItem("Open received files");
            folder.addActionListener(ev -> {
                try { java.nio.file.Files.createDirectories(e.cfg.downloadDir()); } catch (Exception ignored) { }
                Platform.open(e.cfg.downloadDir());
            });
            menu.add(folder);

            MenuItem code = new MenuItem("Copy my pairing code");
            code.addActionListener(ev -> Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new StringSelection(Config.formatCode(e.cfg.code())), null));
            menu.add(code);

            CheckboxMenuItem notes = new CheckboxMenuItem("Notifications", e.cfg.notifications());
            notes.addItemListener(ev -> e.cfg.setNotifications(notes.getState()));
            menu.add(notes);

            // The window owns the engine when it started it (--watch-stdin): quitting here would pull the rug from under it.
            if (!e.options.containsKey("watch-stdin")) {
                menu.addSeparator();
                MenuItem quit = new MenuItem("Quit KitsuneLink");
                quit.addActionListener(ev -> {
                    UiLink.send(e.cfg.home, "QUIT"); // close the window too, if it is open
                    System.exit(0);
                });
                menu.add(quit);
            }

            icon = new TrayIcon(img, "KitsuneLink", menu);
            icon.setImageAutoSize(true);
            icon.addActionListener(ev -> openWindow());
            SystemTray.getSystemTray().add(icon);

            e.notifier = (t, text, error) -> {
                // keep tray notifications short enough for every desktop
                String body = text.length() > 220 ? text.substring(0, 217) + "…" : text;
                icon.displayMessage(t, body, error ? TrayIcon.MessageType.ERROR : TrayIcon.MessageType.INFO);
            };
        } catch (Throwable t) {
            Engine.log("Tray icon could not be created (" + t + "); using plain notifications");
            e.notifier = (title, text, error) -> Platform.notifyFallback(title, text);
        }
    }

    /** Bring the window forward; if it is not running, start it with the launcher the window gave us. */
    private void openWindow() {
        if (UiLink.send(e.cfg.home, "SHOW")) return;
        String launcher = e.options.get("ui-command");
        if (launcher != null && !launcher.isBlank()) {
            try { new ProcessBuilder(launcher).inheritIO().start(); return; }
            catch (Exception ex) { Engine.log("Could not start the window: " + ex); }
        }
        Platform.open(e.cfg.downloadDir());
    }

    /** A blue rounded square with two arrows, drawn in code so no image files are needed. */
    private static Image makeIcon(int s) {
        BufferedImage im = new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = im.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0x2F6FDE));
        g.fill(new RoundRectangle2D.Double(2, 2, s - 4, s - 4, s * 0.28, s * 0.28));
        g.setColor(Color.WHITE);
        g.fill(arrow(s, true));
        g.fill(arrow(s, false));
        g.dispose();
        return im;
    }

    private static Path2D arrow(int s, boolean right) {
        double y = right ? s * 0.36 : s * 0.64, l = s * 0.22, r = s * 0.78, h = s * 0.07, hw = s * 0.13, hh = s * 0.14;
        Path2D p = new Path2D.Double();
        if (right) {
            p.moveTo(l, y - h); p.lineTo(r - hw, y - h); p.lineTo(r - hw, y - hh); p.lineTo(r, y);
            p.lineTo(r - hw, y + hh); p.lineTo(r - hw, y + h); p.lineTo(l, y + h);
        } else {
            p.moveTo(r, y - h); p.lineTo(l + hw, y - h); p.lineTo(l + hw, y - hh); p.lineTo(l, y);
            p.lineTo(l + hw, y + hh); p.lineTo(l + hw, y + h); p.lineTo(r, y + h);
        }
        p.closePath();
        return p;
    }
}
