package lt.features;

import lt.Engine;
import lt.Feature;
import lt.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/** Periodically checks the public GitHub Releases endpoint; never downloads or installs code. */
public final class ReleaseUpdateFeature implements Feature {
    private static final URI RELEASE_API = URI.create("https://api.github.com/repos/KitsuneByte176/KitsuneLink/releases/latest");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final AtomicBoolean checking = new AtomicBoolean();
    private final Map<String, Object> state = new LinkedHashMap<>();
    private Engine engine;

    @Override public String id() { return "updates"; }
    @Override public String description() { return "Checks the latest stable GitHub release and reports available updates"; }

    @Override public void start(Engine engine) {
        this.engine = engine;
        synchronized (state) {
            state.put("status", "checking");
            state.put("available", false);
            state.put("currentVersion", Engine.VERSION);
            state.put("latestVersion", "");
            state.put("url", "");
            state.put("checkedAt", 0L);
            state.put("error", "");
        }
        engine.registerState("update", this::snapshot);
        engine.registerRoute("POST", "/api/update/check", r -> {
            check();
            return snapshot();
        });
        check();
        engine.scheduler.scheduleWithFixedDelay(this::check, 6, 6, java.util.concurrent.TimeUnit.HOURS);
    }

    private void check() {
        if (!checking.compareAndSet(false, true)) return;
        HttpRequest request = HttpRequest.newBuilder(RELEASE_API)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "KitsuneLink-Update-Checker")
                .GET().build();
        client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .whenComplete((response, failure) -> {
                    try {
                        synchronized (state) {
                            state.put("checkedAt", System.currentTimeMillis());
                            if (failure != null) {
                                state.put("status", "error");
                                state.put("error", safeMessage(failure));
                                return;
                            }
                            if (response.statusCode() != 200) {
                                state.put("status", "error");
                                state.put("error", "GitHub Releases returned HTTP " + response.statusCode());
                                return;
                            }
                            Map<String, Object> release = Json.parseObject(response.body());
                            String tag = Json.str(release, "tag_name", "");
                            String url = Json.str(release, "html_url", "");
                            if (tag.isBlank() || url.isBlank()) {
                                state.put("status", "error");
                                state.put("error", "GitHub returned an incomplete release record");
                                return;
                            }
                            boolean available = compareVersions(tag, Engine.VERSION) > 0;
                            state.put("status", "ok");
                            state.put("available", available);
                            state.put("currentVersion", Engine.VERSION);
                            state.put("latestVersion", tag);
                            state.put("url", url);
                            state.put("publishedAt", Json.str(release, "published_at", ""));
                            state.put("releaseName", Json.str(release, "name", tag));
                            state.put("error", "");
                        }
                    } catch (Exception parseFailure) {
                        synchronized (state) {
                            state.put("status", "error");
                            state.put("error", safeMessage(parseFailure));
                            state.put("checkedAt", System.currentTimeMillis());
                        }
                    } finally {
                        checking.set(false);
                    }
                });
    }

    static int compareVersions(String left, String right) {
        int[] a = versionParts(left), b = versionParts(right);
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return 0;
    }

    private static int[] versionParts(String value) {
        String normalized = value == null ? "" : value.trim().replaceFirst("^[vV]", "");
        String core = normalized.split("[-+]", 2)[0];
        String[] pieces = core.split("\\.");
        int[] result = new int[Math.min(4, pieces.length)];
        for (int i = 0; i < result.length; i++) {
            String digits = pieces[i].replaceAll("[^0-9].*$", "");
            try { result[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits); }
            catch (NumberFormatException ignored) { result[i] = 0; }
        }
        return result;
    }

    private static String safeMessage(Throwable failure) {
        Throwable value = failure;
        while (value.getCause() != null && value.getCause() != value) value = value.getCause();
        String message = value.getMessage();
        return message == null || message.isBlank() ? value.getClass().getSimpleName() : message.substring(0, Math.min(240, message.length()));
    }

    private Map<String, Object> snapshot() {
        synchronized (state) { return new LinkedHashMap<>(state); }
    }
}
