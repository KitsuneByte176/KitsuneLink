package lt.features;

import lt.Engine;
import lt.Feature;
import lt.Json;
import lt.Platform;

import java.nio.file.Paths;
import java.util.Map;

/** Window API for the saved transfer history (the data itself lives in lt.History). */
public final class HistoryFeature implements Feature {
    @Override public String id() { return "history"; }

    @Override public String description() { return "Transfer history that survives a restart"; }

    @Override
    public void start(Engine e) {
        e.registerRoute("GET", "/api/history", r -> Json.map("items", e.history.list()));

        e.registerRoute("POST", "/api/history/clear", r -> {
            e.history.clear();
            return Json.map("ok", true);
        });

        e.registerRoute("POST", "/api/history/delete", r -> {
            e.history.remove(Json.str(r.body, "id", ""));
            return Json.map("ok", true);
        });

        // Open the folder a received transfer was saved in.
        e.registerRoute("POST", "/api/history/open", r -> {
            Map<String, Object> m = e.history.get(Json.str(r.body, "id", ""));
            if (m == null) throw new Engine.ApiError(404, "That entry is gone");
            String dir = Json.str(m, "savedTo", "");
            if (dir.isEmpty() || !Platform.open(Paths.get(dir)))
                throw new Engine.ApiError(404, "That folder isn't there any more");
            return Json.map("ok", true);
        });
    }
}
