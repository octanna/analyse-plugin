package net.analyse.core.update;

import com.sun.net.httpserver.HttpServer;
import net.analyse.core.http.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class UpdateCheckerTest {
    private static final Logger LOG = Logger.getLogger("test");
    private static final byte[] JAR = "PK\u0003\u0004 fake analyse 0.3.1 jar".getBytes(StandardCharsets.ISO_8859_1);

    private HttpServer server;
    private Transport transport;
    private String base;
    private volatile String manifest;
    private volatile byte[] jarBody = JAR;
    private final AtomicInteger downloads = new AtomicInteger();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/plugin/latest", ex -> {
            byte[] b = manifest.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("content-type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/api/download/", ex -> {
            downloads.incrementAndGet();
            ex.sendResponseHeaders(200, jarBody.length);
            ex.getResponseBody().write(jarBody);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        transport = new Transport("test");
    }

    @AfterEach
    void stop() {
        transport.close();
        server.stop(0);
    }

    private static String sha(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private String manifestFor(String version, String sha256) {
        return "{\"version\":\"" + version + "\",\"notes_url\":\"https://useanalyse.com/docs/installation\","
                + "\"platforms\":{\"paper\":{\"path\":\"/api/download/paper\",\"url\":\"https://useanalyse.com/api/download/paper\",\"sha256\":\"" + sha256 + "\"}}}";
    }

    private UpdateChecker checker(String current) {
        return new UpdateChecker(current, "paper", base + "/api/plugin/latest", transport, LOG);
    }

    @Test
    void comparesVersions() {
        assertTrue(UpdateChecker.compareVersions("0.3.1", "0.3.0") > 0);
        assertTrue(UpdateChecker.compareVersions("0.3.10", "0.3.9") > 0);
        assertEquals(0, UpdateChecker.compareVersions("0.3.1", "0.3.1"));
        assertTrue(UpdateChecker.compareVersions("0.3.0", "0.3.1") < 0);
    }

    @Test
    void oldBuildSeesNewerVersionAndItsDownload() throws Exception {
        manifest = manifestFor("0.3.1", sha(JAR));
        UpdateChecker uc = checker("0.3.0");
        assertTrue(uc.checkForUpdates());
        var r = uc.latestRelease();
        assertEquals("0.3.1", r.version());
        assertEquals("https://useanalyse.com/docs/installation", r.htmlUrl());
        // path wins and is resolved against the manifest's own origin
        assertEquals(base + "/api/download/paper", r.downloadUrl());
        assertEquals(sha(JAR), r.sha256());
        assertFalse(uc.isStale(24));
        // The next daily run lands a moment under 24 hours after the last answer.
        assertTrue(uc.isStale(24, java.time.Instant.now().plus(java.time.Duration.ofHours(24).minusSeconds(10))));
        assertFalse(uc.isStale(24, java.time.Instant.now().plus(java.time.Duration.ofHours(23))));
    }

    @Test
    void sameVersionIsUpToDate() throws Exception {
        manifest = manifestFor("0.3.1", sha(JAR));
        UpdateChecker uc = checker("0.3.1");
        assertFalse(uc.checkForUpdates());
        assertNotNull(uc.latestRelease());
        assertThrows(UpdateChecker.UpdateException.class, () -> uc.install(Path.of("unused.jar")));
    }

    @Test
    void installWritesVerifiedJar(@TempDir Path dir) throws Exception {
        manifest = manifestFor("0.3.1", sha(JAR));
        Path target = dir.resolve("update").resolve("analyse-paper.jar");
        UpdateChecker uc = checker("0.3.0");
        assertTrue(uc.checkForUpdates());
        assertEquals("0.3.1", uc.install(target));
        assertArrayEquals(JAR, Files.readAllBytes(target));
        try (var s = Files.list(target.getParent())) {
            assertEquals(1, s.count(), "no temp files left behind");
        }
    }

    @Test
    void checksumMismatchLeavesTargetUntouched(@TempDir Path dir) throws Exception {
        manifest = manifestFor("0.3.1", sha(JAR));
        jarBody = "tampered".getBytes(StandardCharsets.UTF_8);
        Path target = dir.resolve("analyse-paper.jar");
        Files.writeString(target, "current jar");
        UpdateChecker uc = checker("0.3.0");
        assertTrue(uc.checkForUpdates());
        var e = assertThrows(UpdateChecker.UpdateException.class, () -> uc.install(target));
        assertTrue(e.getMessage().contains("safety check"));
        assertEquals("current jar", Files.readString(target));
        try (var s = Files.list(dir)) {
            assertEquals(1, s.count(), "temp file removed");
        }
    }

    @Test
    void statusSaysUpToDateOnlyAfterACheckThatWorked() throws Exception {
        UpdateChecker uc = checker("0.3.1");
        String before = UpdateCommand.statusLine(uc);
        assertTrue(before.contains("0.3.1"));
        assertFalse(before.contains("Up to date") || before.contains("Couldn't"));

        manifest = manifestFor("0.3.1", sha(JAR));
        uc.checkForUpdates();
        assertTrue(UpdateCommand.statusLine(uc).contains("Up to date"));

        manifest = "not json";
        uc.checkForUpdates();
        assertTrue(UpdateCommand.statusLine(uc).contains("Couldn't check for updates"));
        assertFalse(UpdateCommand.statusLine(uc).contains("Up to date"));
        var said = new java.util.ArrayList<String>();
        UpdateCommand.run(uc, null, said::add);
        assertEquals(1, said.size());
        assertTrue(said.get(0).contains("Couldn't check for updates"));
    }

    @Test
    void refusesPlainHttpManifest() {
        UpdateChecker uc = new UpdateChecker("0.3.0", "paper", "http://useanalyse.com/api/plugin/latest", transport, LOG);
        assertFalse(uc.checkForUpdates());
        assertNull(uc.latestRelease());
        assertTrue(uc.checkFailed());
    }

    @Test
    void ignoresDownloadsOnAnotherOriginOrOverHttp() throws Exception {
        String hash = sha(JAR);
        String m = "{\"version\":\"0.3.1\",\"platforms\":{\"paper\":{\"url\":\"https://evil.example/x.jar\",\"sha256\":\"" + hash + "\"}}}";
        var r = UpdateChecker.parseManifest(m, "https://useanalyse.com/api/plugin/latest", "paper");
        assertNull(r.downloadUrl());
        m = "{\"version\":\"0.3.1\",\"platforms\":{\"paper\":{\"url\":\"http://useanalyse.com/api/download/paper\",\"sha256\":\"" + hash + "\"}}}";
        r = UpdateChecker.parseManifest(m, "https://useanalyse.com/api/plugin/latest", "paper");
        assertNull(r.downloadUrl());
        m = "{\"version\":\"0.3.1\",\"platforms\":{\"paper\":{\"path\":\"/api/download/paper\",\"sha256\":\"" + hash + "\"}}}";
        r = UpdateChecker.parseManifest(m, "https://useanalyse.com/api/plugin/latest", "paper");
        assertEquals("https://useanalyse.com/api/download/paper", r.downloadUrl());
    }

    @Test
    void missingPlatformOrBadHashMeansNoDownload() throws Exception {
        var r = UpdateChecker.parseManifest(manifestFor("0.3.1", "nothex"), "https://useanalyse.com/api/plugin/latest", "paper");
        assertNull(r.downloadUrl());
        r = UpdateChecker.parseManifest(manifestFor("0.3.1", sha(JAR)), "https://useanalyse.com/api/plugin/latest", "velocity");
        assertEquals("0.3.1", r.version());
        assertNull(r.downloadUrl());
        assertNull(UpdateChecker.parseManifest("{\"version\":\"latest\"}", "https://useanalyse.com/api/plugin/latest", "paper"));
    }

    @Test
    void failsQuietlyWhenUnreachable() {
        server.stop(0);
        UpdateChecker uc = checker("0.3.0");
        assertFalse(uc.checkForUpdates());
        assertTrue(uc.checkFailed());
        assertTrue(uc.isStale(24));
    }

    @Test
    void parsesLiveShapeFromSite() throws Exception {
        // Exactly what lib/plugin-release.ts buildLatestPlugin() returns.
        String hash = sha(JAR);
        String live = "{\"version\":\"0.3.1\",\"notes_url\":\"https://useanalyse.com/docs/installation\",\"platforms\":{"
                + "\"paper\":{\"path\":\"/api/download/paper\",\"url\":\"https://useanalyse.com/api/download/paper\",\"sha256\":\"" + hash + "\"},"
                + "\"bungeecord\":{\"path\":\"/api/download/bungeecord\",\"url\":\"https://useanalyse.com/api/download/bungeecord\",\"sha256\":\"" + hash + "\"}}}";
        var r = UpdateChecker.parseManifest(live, UpdateChecker.DEFAULT_MANIFEST_URL, "bungeecord");
        assertEquals("https://useanalyse.com/api/download/bungeecord", r.downloadUrl());
        assertEquals(0, downloads.get());
    }
}
