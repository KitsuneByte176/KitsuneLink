package lt.features;

import lt.Config;
import lt.Engine;
import lt.Feature;
import lt.Json;
import lt.net.SecureChannel;

import java.util.*;

/**
 * Send short texts (links, notes, a copied clipboard) to another paired device and keep a small history.
 *
 * Op other devices can call:  text {text}      -> {ok}
 * Window API:                 POST /api/text/send {peerId, text}
 *                             GET  /api/text/get?id=...          (full text of one item)
 *                             POST /api/text/delete {id}, POST /api/text/clear
 * State (GET /api/state):     "texts": newest-last list with a short preview of each item (not the full text,
 *                             because the window polls the state every second).
 *
 * The history lives in memory only: it is gone when the engine stops. Only devices that know this device's pairing
 * code can send text here, and received text is never executed or copied anywhere by the engine itself.
 */
public final class TextFeature implements Feature {
    static final int MAX_CHARS = 200_000;     // per item
    static final int MAX_ITEMS = 100;
    static final long MAX_TOTAL_CHARS = 4_000_000;
    static final int PREVIEW = 160;

    private static final class Msg {
        final String id = UUID.randomUUID().toString().substring(0, 8);
        final String dir, peerId, peerName, text;
        final long time = System.currentTimeMillis();

        Msg(String dir, String peerId, String peerName, String text) {
            this.dir = dir; this.peerId = peerId; this.peerName = peerName; this.text = text;
        }
    }

    private Engine e;
    private final List<Msg> msgs = new ArrayList<>(); // guarded by this

    @Override public String id() { return "text"; }

    @Override public String description() { return "Send text and clipboard contents to another device"; }

    @Override
    public void start(Engine engine) {
        this.e = engine;
        e.registerOp("text", this::opText);
        e.registerRoute("POST", "/api/text/send", this::apiSend);
        e.registerRoute("GET", "/api/text/get", r -> {
            Msg m = find(r.q("id"));
            if (m == null) throw new Engine.ApiError(404, "That item is gone");
            return Json.map("id", m.id, "text", m.text);
        });
        e.registerRoute("POST", "/api/text/delete", r -> {
            String id = Json.str(r.body, "id", "");
            synchronized (this) { msgs.removeIf(m -> m.id.equals(id)); }
            return Json.map("ok", true);
        });
        e.registerRoute("POST", "/api/text/clear", r -> {
            synchronized (this) { msgs.clear(); }
            return Json.map("ok", true);
        });
        e.registerState("texts", this::previews);
    }

    private synchronized Msg find(String id) {
        for (Msg m : msgs) if (m.id.equals(id)) return m;
        return null;
    }

    private synchronized List<Object> previews() {
        List<Object> l = new ArrayList<>();
        for (Msg m : msgs) {
            String p = m.text.length() > PREVIEW ? m.text.substring(0, PREVIEW) : m.text;
            l.add(Json.map("id", m.id, "dir", m.dir, "peerId", m.peerId, "peerName", m.peerName,
                    "time", m.time, "size", m.text.length(), "preview", p));
        }
        return l;
    }

    private synchronized void add(Msg m) {
        msgs.add(m);
        long total = 0;
        for (Msg x : msgs) total += x.text.length();
        while (!msgs.isEmpty() && (msgs.size() > MAX_ITEMS || total > MAX_TOTAL_CHARS)) {
            total -= msgs.remove(0).text.length();
        }
    }

    /** Text that arrived through the phone page (not over the secure channel). */
    public void receiveLocal(String sourceName, String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_CHARS) return;
        add(new Msg("in", "phone", Config.cleanName(sourceName, "Phone"), text));
    }

    // ---- another device sends us text ----
    private void opText(Engine.Session s, Map<String, Object> req) throws java.io.IOException {
        if (!e.cfg.peerPermission(s.ch.peerId, "allowClipboard")) {
            s.ch.sendJson(Json.map("ok", false, "error", "This device is not permitted to send text here"));
            return;
        }
        String text = Json.str(req, "text", "");
        if (text.isEmpty() || text.length() > MAX_CHARS) {
            s.ch.sendJson(Json.map("ok", false, "error", "The text is empty or longer than " + MAX_CHARS + " characters"));
            return;
        }
        SecureChannel ch = s.ch;
        add(new Msg("in", ch.peerId, Config.cleanName(ch.peerName == null ? "Unknown" : ch.peerName, "Unknown"), text));
        ch.sendJson(Json.map("ok", true));
    }

    // ---- we send text to another device ----
    private Object apiSend(Engine.Req r) throws Exception {
        String peerId = Json.str(r.body, "peerId", "");
        String text = Json.str(r.body, "text", "");
        if (text.isEmpty()) throw new Engine.ApiError(400, "There is no text to send");
        if (text.length() > MAX_CHARS) throw new Engine.ApiError(400, "That text is too long (limit " + MAX_CHARS + " characters)");
        var peer = e.peers.get(peerId);
        if (peer == null) throw new Engine.ApiError(404, "Unknown device");
        try (SecureChannel ch = e.open(peerId)) {
            ch.sendJson(Json.map("op", "text", "text", text));
            Map<String, Object> resp = ch.recvJson();
            if (!Json.bool(resp, "ok", false)) throw new Engine.ApiError(502, Json.str(resp, "error", "The other device refused"));
        }
        add(new Msg("out", peerId, peer.name, text));
        return Json.map("ok", true);
    }
}
