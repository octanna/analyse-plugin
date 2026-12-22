package net.analyse.core.update;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Checks GitHub Releases for a newer Analyse build.
 * Public repo octanna/analyse-plugin — no token required.
 * Never blocks the caller thread: platform adapters call this on an async scheduler.
 * Caches result until {@link #isStale()} to respect GitHub rate limits (60/hr/IP).
 */
public class UpdateChecker {
    private static final String RELEASES_URL = "https://api.github.com/repos/octanna/analyse-plugin/releases/latest";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final Logger log;
    private final String currentVersion;
    private final OkHttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    private final AtomicReference<ReleaseInfo> latest = new AtomicReference<>();
    private volatile Instant lastChecked;
    private volatile boolean checkFailed;

    public record ReleaseInfo(String tag, String version, String htmlUrl, String body, Instant publishedAt) {}

    public UpdateChecker(String currentVersion, Logger log) {
        this.currentVersion = currentVersion.startsWith("v") ? currentVersion.substring(1) : currentVersion;
        this.log = log;
        this.http = new OkHttpClient.Builder()
                .connectTimeout(TIMEOUT)
                .readTimeout(TIMEOUT)
                .build();
    }

    /** Returns true if a newer version is known, false otherwise. Safe to call on any thread. */
    public boolean isUpdateAvailable() {
        ReleaseInfo r = latest.get();
        if (r == null) return false;
        return compareVersions(r.version(), currentVersion) > 0;
    }

    public ReleaseInfo latestRelease() {
        return latest.get();
    }

    /** True if never checked or cache older than periodHours. */
    public boolean isStale(int periodHours) {
        if (lastChecked == null) return true;
        return Duration.between(lastChecked, Instant.now()).toHours() >= periodHours;
    }

    /**
     * Synchronous network fetch — caller must invoke off the main thread.
     * Updates {@link #latest} and returns isUpdateAvailable().
     */
    public boolean checkForUpdates() {
        Request req = new Request.Builder()
                .url(RELEASES_URL)
                .get()
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Analyse-plugin/" + currentVersion)
                .build();

        try (Response resp = http.newCall(req).execute()) {
            if (resp.code() == 404) {
                checkFailed = false;
                lastChecked = Instant.now();
                log.finest("Analyse update check: no release yet (404)");
                return false;
            }
            if (resp.code() == 403) {
                log.fine("Analyse update check rate-limited (403). Will retry next period.");
                checkFailed = true;
                return isUpdateAvailable();
            }
            if (!resp.isSuccessful()) {
                log.fine("Analyse update check: HTTP " + resp.code());
                checkFailed = true;
                return isUpdateAvailable();
            }
            if (resp.body() == null) {
                checkFailed = true;
                return isUpdateAvailable();
            }
            JsonNode root = mapper.readTree(resp.body().bytes());
            String tag = root.path("tag_name").asText("");
            if (tag.isBlank()) {
                checkFailed = true;
                return isUpdateAvailable();
            }
            String version = tag.startsWith("v") ? tag.substring(1) : tag;
            String htmlUrl = root.path("html_url").asText("");
            String body = root.path("body").asText("");
            String publishedAtRaw = root.path("published_at").asText("");
            Instant publishedAt = publishedAtRaw.isBlank() ? null : Instant.parse(publishedAtRaw);

            latest.set(new ReleaseInfo(tag, version, htmlUrl, body, publishedAt));
            lastChecked = Instant.now();
            checkFailed = false;

            if (isUpdateAvailable()) {
                log.info("Analyse update available: " + currentVersion + " -> " + version + " (" + htmlUrl + ")");
            } else {
                log.fine("Analyse up to date (" + currentVersion + ")");
            }
            return isUpdateAvailable();
        } catch (IOException e) {
            log.fine("Analyse update check failed: " + e.getMessage());
            checkFailed = true;
            return isUpdateAvailable();
        }
    }

    /** Semantic version compare: "1.2.3" vs "1.2.10" etc. Returns positive if a > b. */
    static int compareVersions(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int na = i < pa.length ? safeInt(pa[i]) : 0;
            int nb = i < pb.length ? safeInt(pb[i]) : 0;
            if (na != nb) return Integer.compare(na, nb);
        }
        return 0;
    }

    private static int safeInt(String s) {
        try {
            // strip non-numeric suffix like "-SNAPSHOT"
            String t = s.replaceAll("[^0-9].*$", "");
            return t.isEmpty() ? 0 : Integer.parseInt(t);
        } catch (Exception e) {
            return 0;
        }
    }

    public Instant lastCheckedAt() { return lastChecked; }
    public boolean checkFailed() { return checkFailed; }
    public String currentVersion() { return currentVersion; }
}
