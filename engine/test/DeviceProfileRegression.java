import lt.Config;
import lt.Engine;
import lt.Json;
import lt.Peers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** M2 device profile, favourite/group and per-device auto-accept regression. */
public final class DeviceProfileRegression {
    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("kitsunelink-device-profile");
        Config cfg = new Config(home);
        String peerId = "peer-device-001";
        cfg.rememberPeer(peerId, "Office Laptop", "127.0.0.1", 45455, false);
        cfg.setPeerCode(peerId, "ABCDEFGHJK");

        Engine engine = new Engine(cfg, 0, 0, 0, Map.of());
        try {
            engine.start(List.of());
            Peers.Peer peer = engine.peers.get(peerId);
            if (peer == null) throw new AssertionError("remembered peer was not loaded");

            Engine.Req req = new Engine.Req();
            req.method = "POST";
            req.path = "/api/peers/profile";
            req.body = Json.map("id", peerId, "alias", "Workstation", "group", "Work",
                    "favorite", true, "autoAccept", true, "icon", "🦊");
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) engine.routes.get("POST /api/peers/profile").handle(req);
            if (!"Workstation".equals(result.get("displayName"))) throw new AssertionError("display alias not applied");
            if (!"Work".equals(result.get("group")) || !Boolean.TRUE.equals(result.get("favorite")) || !"🦊".equals(result.get("icon")))
                throw new AssertionError("group/favourite profile not applied");
            engine.history.add(Json.map("id", "history-1", "peerId", peerId, "peerName", "Workstation",
                    "direction", "send", "status", "done", "label", "report.pdf", "total", 2048L));
            Engine.Req activityReq = new Engine.Req(); activityReq.method = "GET";
            activityReq.query.put("id", peerId);
            @SuppressWarnings("unchecked") Map<String, Object> activity = (Map<String, Object>) engine.routes.get("GET /api/peers/activity").handle(activityReq);
            if (Json.num(activity, "sent", 0) != 1 || Json.num(activity, "sentBytes", 0) != 2048
                    || Json.num(activity, "successful", 0) != 1)
                throw new AssertionError("per-device activity summary is incorrect: " + activity);
            if (!Boolean.TRUE.equals(result.get("autoAccept")) || !cfg.peerAutoAccept(peerId))
                throw new AssertionError("per-device auto-accept not saved");
            Engine.Req groupsReq = new Engine.Req(); groupsReq.method = "GET";
            @SuppressWarnings("unchecked") Map<String, Object> groupsResult = (Map<String, Object>) engine.routes.get("GET /api/peers/groups").handle(groupsReq);
            @SuppressWarnings("unchecked") List<Map<String, Object>> groups = (List<Map<String, Object>>) groupsResult.get("groups");
            Map<String, Object> workGroup = groups.stream().filter(g -> "Work".equals(g.get("name"))).findFirst()
                    .orElseThrow(() -> new AssertionError("device group summary missing"));
            if (Json.num(workGroup, "devices", 0) != 1 || Json.num(workGroup, "online", 0) != 0
                    || Json.num(workGroup, "favourites", 0) != 1)
                throw new AssertionError("device group summary counts are incorrect: " + workGroup);
            if (!Boolean.TRUE.equals(result.get("allowReceive")) || !Boolean.TRUE.equals(result.get("allowBrowse"))
                    || !Boolean.TRUE.equals(result.get("allowClipboard")) || !Boolean.FALSE.equals(result.get("allowSyncDelete")))
                throw new AssertionError("default device permissions were not exposed");
            cfg.updatePeerPermissions(peerId, false, false, true, true);
            if (cfg.peerPermission(peerId, "allowReceive") || cfg.peerPermission(peerId, "allowBrowse")
                    || !cfg.peerPermission(peerId, "allowClipboard") || !cfg.peerPermission(peerId, "allowSyncDelete") || cfg.peerAutoAccept(peerId))
                throw new AssertionError("permission changes did not apply or disable auto-accept");
            cfg.updatePeerPermissions(peerId, true, true, true, false);
            cfg.updatePeerProfile(peerId, "Workstation", "Work", true, true);
            if (!"🦊".equals(cfg.peerProfile(peerId).get("icon"))) throw new AssertionError("legacy profile update erased custom icon");

            Config reloaded = new Config(home);
            Map<String, Object> profile = reloaded.peerProfile(peerId);
            if (!"Workstation".equals(profile.get("alias")) || !"Work".equals(profile.get("group"))
                    || !Boolean.TRUE.equals(profile.get("favorite")) || !"🦊".equals(profile.get("icon")) || !Boolean.TRUE.equals(profile.get("autoAccept"))
                    || !Boolean.TRUE.equals(profile.get("allowReceive")) || !Boolean.TRUE.equals(profile.get("allowBrowse")) || !Boolean.FALSE.equals(profile.get("allowSyncDelete")))
                throw new AssertionError("device profile did not survive restart");

            cfg.clearPeerCode(peerId);
            if (cfg.peerCode(peerId) != null || cfg.peerAutoAccept(peerId) || !cfg.peerBlocked(peerId))
                throw new AssertionError("revoking pairing did not clear credentials, disable auto-accept and block inbound access");
            if (!Boolean.TRUE.equals(engine.peerInfo(peer).get("blocked")))
                throw new AssertionError("revoked status was not exposed to the device-management UI");
            Map<String, Object> afterRevoke = cfg.peerProfile(peerId);
            if (!"Workstation".equals(afterRevoke.get("alias")) || !"🦊".equals(afterRevoke.get("icon")) || !Boolean.TRUE.equals(afterRevoke.get("favorite")))
                throw new AssertionError("revocation unexpectedly erased the device profile");
            Config reloadedAfterRevoke = new Config(home);
            if (!reloadedAfterRevoke.peerBlocked(peerId)) throw new AssertionError("revocation block did not survive restart");
            reloadedAfterRevoke.setPeerCode(peerId, "ABCDEFGHJK");
            if (reloadedAfterRevoke.peerBlocked(peerId)) throw new AssertionError("re-pairing did not restore device access");
            System.out.println("Device profile, favourite, group, per-device auto-accept and revocation regression checks passed");
        } finally {
            engine.stop();
        }
    }
}
