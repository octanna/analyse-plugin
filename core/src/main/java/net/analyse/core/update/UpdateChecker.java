package net.analyse.core.update;

import net.analyse.core.http.Endpoints;
import net.analyse.core.http.Transport;
import net.analyse.core.json.Json;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Checks useanalyse.com for a newer Analyse build and, on request, installs it.
 *
 * <p>The manifest ({@code GET /api/plugin/latest}) is public and is written by
 * the same deploy that builds the jars, so the version, download path and
 * SHA-256 always describe what {@code /api/download/<platform>} serves.</p>
 *
 * <p>Rules: HTTPS only (loopback http is allowed for tests), no redirects
 * (the shared client never follows them), downloads only from the manifest's
 * own origin, and a jar is written only after its SHA-256 matches. Every
 * network call is synchronous and must run off the main thread; failures are
 * logged at FINE and never thrown out of {@link #checkForUpdates()}.</p>
 */
public class UpdateChecker {
    public static final String DEFAULT_MANIFEST_URL = "https://useanalyse.com/api/plugin/latest";
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(120);
    /** Release jars are well under 1 MB; anything this big is not ours. */
    static final long MAX_JAR_BYTES = 32L * 1024 * 1024;

    private final Logger log;
    private final String currentVersion;
    private final String platform;
    private final String manifestUrl;
    private final Transport transport;

    private final AtomicReference<ReleaseInfo> latest = new AtomicReference<>();
    private final AtomicBoolean installing = new AtomicBoolean();
    private volatile Instant lastChecked;
    private volatile boolean checkFailed;

    /**
     * @param htmlUrl     page to read about the release
     * @param downloadUrl this platform's jar, or null if the manifest has none for it
     * @param sha256      lowercase hex SHA-256 of that jar, or null
     */
    public record ReleaseInfo(String version, String htmlUrl, String downloadUrl, String sha256) {}

    /** Thrown by {@link #install(Path)}; the message is short and safe to show an admin. */
    public static final class UpdateException extends IOException {
        public UpdateException(String message) { super(message); }
    }

    /**
     * @param platform one of {@code paper}, {@code folia}, {@code velocity}, {@code bungeecord}
     */
    public UpdateChecker(String currentVersion, String platform, Transport transport, Logger log) {
        this(currentVersion, platform, DEFAULT_MANIFEST_URL, transport, log);
    }

    UpdateChecker(String currentVersion, String platform, String manifestUrl, Transport transport, Logger log) {
        this.currentVersion = stripV(currentVersion);
        this.platform = Objects.requireNonNull(platform);
        this.manifestUrl = manifestUrl;
        this.transport = transport;
        this.log = log;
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
        return isStale(periodHours, Instant.now());
    }

    /*
     * A few minutes early counts: lastChecked is when the answer arrived, so
     * the next scheduled run comes slightly less than one period later.
     */
    boolean isStale(int periodHours, Instant now) {
        if (lastChecked == null) return true;
        return Duration.between(lastChecked, now).compareTo(Duration.ofHours(periodHours).minusMinutes(5)) >= 0;
    }

    /**
     * Synchronous network fetch; caller must invoke off the main thread.
     * Updates {@link #latestRelease()} and returns {@link #isUpdateAvailable()}.
     * Never throws.
     */
    public boolean checkForUpdates() {
        try {
            if (!Endpoints.isSecure(manifestUrl)) {
                log.fine("Couldn't check for updates: the address must start with https://.");
                checkFailed = true;
                return isUpdateAvailable();
            }
            HttpRequest req = HttpRequest.newBuilder(URI.create(manifestUrl))
                    .timeout(CHECK_TIMEOUT)
                    .header("Accept", "application/json")
                    .header("User-Agent", "Analyse-plugin/" + currentVersion + " (" + platform + ")")
                    .GET()
                    .build();
            HttpResponse<String> resp = transport.client().send(req, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code < 200 || code >= 300 || resp.body() == null) {
                log.fine("Couldn't check for updates: the API answered " + code + ".");
                checkFailed = true;
                return isUpdateAvailable();
            }
            ReleaseInfo info = parseManifest(resp.body(), manifestUrl, platform);
            if (info == null) {
                log.fine("Couldn't check for updates: the answer wasn't readable.");
                checkFailed = true;
                return isUpdateAvailable();
            }
            latest.set(info);
            lastChecked = Instant.now();
            checkFailed = false;

            if (isUpdateAvailable()) {
                log.info("Update available: " + currentVersion + " -> " + info.version()
                        + ". Run /analyse update to install it.");
            } else {
                log.fine("Version " + currentVersion + " is up to date.");
            }
            return isUpdateAvailable();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            checkFailed = true;
            return isUpdateAvailable();
        } catch (IOException | RuntimeException e) {
            log.fine("Couldn't check for updates: " + e);
            checkFailed = true;
            return isUpdateAvailable();
        }
    }

    /**
     * Reads the manifest. Returns null if it has no usable version. The
     * download URL is kept only when it is on the manifest's own origin, so a
     * tampered or misconfigured response cannot point the server elsewhere.
     */
    static ReleaseInfo parseManifest(String body, String manifestUrl, String platform) {
        Object root = Json.parse(body);
        String version = Json.str(root, "version");
        if (version == null || !version.trim().matches("v?\\d+(\\.\\d+){1,3}(-[0-9A-Za-z.]+)?")) return null;
        version = stripV(version.trim());
        String notes = Json.str(root, "notes_url");
        String htmlUrl = notes != null && Endpoints.isSecure(notes) ? notes : "";

        Object entry = Json.path(root, "platforms", platform);
        String downloadUrl = null;
        String sha = null;
        if (entry != null) {
            String rawSha = Json.str(entry, "sha256");
            String candidate = resolveSameOrigin(manifestUrl, Json.str(entry, "path"));
            if (candidate == null) candidate = resolveSameOrigin(manifestUrl, Json.str(entry, "url"));
            if (rawSha != null && rawSha.matches("[0-9a-fA-F]{64}") && candidate != null) {
                downloadUrl = candidate;
                sha = rawSha.toLowerCase(Locale.ROOT);
            }
        }
        return new ReleaseInfo(version, htmlUrl, downloadUrl, sha);
    }

    private static String resolveSameOrigin(String manifestUrl, String ref) {
        if (ref == null || ref.isBlank()) return null;
        try {
            URI base = new URI(manifestUrl);
            URI u = base.resolve(ref.trim());
            if (!Endpoints.isSecure(u.toString())) return null;
            if (!eq(base.getScheme(), u.getScheme()) || !eq(base.getHost(), u.getHost()) || base.getPort() != u.getPort()) return null;
            return u.toString();
        } catch (URISyntaxException | IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean eq(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    /**
     * Downloads the latest jar for this platform, checks its SHA-256, and
     * moves it over {@code target} (atomically where the file system allows).
     * Nothing at {@code target} changes unless the hash matches. Blocking:
     * call off the main thread. Only one install runs at a time.
     *
     * @return the version written
     */
    public String install(Path target) throws UpdateException {
        ReleaseInfo r = latest.get();
        if (r == null || !isUpdateAvailable()) throw new UpdateException("No newer version to install.");
        if (r.downloadUrl() == null || r.sha256() == null) throw new UpdateException("No download for " + platform + " yet.");
        if (!installing.compareAndSet(false, true)) throw new UpdateException("An update is already downloading.");
        Path tmp = null;
        try {
            Path dir = target.toAbsolutePath().getParent();
            Files.createDirectories(dir);
            tmp = Files.createTempFile(dir, ".analyse-", ".part");
            String got = download(r.downloadUrl(), tmp);
            if (!MessageDigest.isEqual(got.getBytes(), r.sha256().getBytes())) {
                log.warning("The update didn't pass its safety check, so it wasn't installed.");
                throw new UpdateException("The download didn't pass its safety check. Nothing was changed.");
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
            log.info("Version " + r.version() + " downloaded to " + target + ". Restart to finish updating.");
            return r.version();
        } catch (UpdateException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpdateException("Download interrupted.");
        } catch (IOException | RuntimeException e) {
            log.fine("Couldn't download the update: " + e);
            throw new UpdateException("Couldn't download the update.");
        } finally {
            if (tmp != null) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* best effort */ }
            }
            installing.set(false);
        }
    }

    /** Streams {@code url} into {@code dest}; returns the lowercase hex SHA-256 of what was written. */
    private String download(String url, Path dest) throws IOException, InterruptedException {
        if (!Endpoints.isSecure(url)) throw new UpdateException("The download link isn't secure, so nothing was downloaded.");
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(DOWNLOAD_TIMEOUT)
                .header("User-Agent", "Analyse-plugin/" + currentVersion + " (" + platform + ")")
                .GET()
                .build();
        HttpResponse<InputStream> resp = transport.client().send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            if (resp.statusCode() != 200) throw new UpdateException("Download failed (HTTP " + resp.statusCode() + ").");
            long declared = resp.headers().firstValueAsLong("content-length").orElse(-1);
            if (declared > MAX_JAR_BYTES) throw new UpdateException("Download is too large.");
            MessageDigest md = sha256();
            long total = 0;
            byte[] buf = new byte[16 * 1024];
            try (OutputStream out = Files.newOutputStream(dest)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_JAR_BYTES) throw new UpdateException("Download is too large.");
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(md.digest());
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The jar this class was loaded from, or null when not running from a jar. */
    public static Path ownJar(Class<?> anchor) {
        try {
            var src = anchor.getProtectionDomain().getCodeSource();
            if (src == null) return null;
            Path p = Path.of(src.getLocation().toURI());
            return Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar") ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String stripV(String v) {
        return v.startsWith("v") ? v.substring(1) : v;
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
    public String platform() { return platform; }
}
