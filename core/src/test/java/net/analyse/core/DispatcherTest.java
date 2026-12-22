package net.analyse.core;

import com.sun.net.httpserver.HttpServer;
import net.analyse.core.http.Transport;
import net.analyse.core.json.Json;
import net.analyse.core.model.AnalyseConfig;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.model.StatEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class DispatcherTest {
    record Req(String encoding, String auth, Object json) {}

    private HttpServer server;
    private final List<Req> requests = new CopyOnWriteArrayList<>();
    /** 202, 503, 401, "hang", or "nogzip" (an older server that can't read gzip). */
    private volatile String mode = "202";
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Sessions sessions = new Sessions();
    private Dispatcher d;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/api/v1/ingest", ex -> {
            byte[] raw = ex.getRequestBody().readAllBytes();
            String enc = ex.getRequestHeaders().getFirst("Content-Encoding");
            String m = mode;
            if (m.equals("hang")) {
                try { Thread.sleep(30_000); } catch (InterruptedException ignored) { }
            }
            int status;
            String resp;
            if (m.equals("nogzip") && "gzip".equals(enc)) {
                status = 400; resp = "{\"error\":\"invalid json\"}";
            } else {
                byte[] body = "gzip".equals(enc) ? new GZIPInputStream(new ByteArrayInputStream(raw)).readAllBytes() : raw;
                requests.add(new Req(enc, ex.getRequestHeaders().getFirst("Authorization"), Json.parse(new String(body, StandardCharsets.UTF_8))));
                status = m.equals("503") ? 503 : m.equals("401") ? 401 : 202;
                resp = status == 202 ? "{\"accepted\":1,\"dropped_custom_events\":2}" : "{\"error\":\"x\"}";
            }
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        d = new Dispatcher("paper", "0.3.0", "srv", sessions, Logger.getAnonymousLogger(),
                new Transport("test"), now::get);
        d.configure(config("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/ingest"));
    }

    @AfterEach
    void stop() {
        mode = "202";
        d.shutdown(500);
        server.stop(0);
    }

    private static AnalyseConfig config(String endpoint) {
        AnalyseConfig c = new AnalyseConfig();
        c.setApiKey("anl_test");
        c.setEndpoint(endpoint);
        return c;
    }

    private static StatEvent stat(int i) {
        return new StatEvent(new IngestEvent.Player("u" + i, "p" + i), "Gems", i);
    }

    @Test
    void firstBatchCarriesOnlineAndIsGzipped() {
        sessions.joined(new IngestEvent.Player("u1", "p1"), 0);
        for (int i = 0; i < 20; i++) d.offer(stat(i));
        d.tick();
        assertEquals(1, requests.size());
        Req r = requests.get(0);
        assertEquals("gzip", r.encoding());
        assertEquals("Bearer anl_test", r.auth());
        assertEquals(List.of("u1"), Json.list(r.json(), "online"));
        assertEquals(20, Json.list(r.json(), "events").size());
        assertEquals(2, d.http().getDroppedCustomEvents());
    }

    @Test
    void idleServersCheckInLessOftenAndOnlineIsPeriodic() {
        d.tick();
        assertEquals(1, requests.size());
        now.addAndGet(10_000);
        d.tick();
        assertEquals(1, requests.size(), "no events and heartbeat not due: no request");
        d.offer(stat(1));
        d.tick();
        assertEquals(2, requests.size(), "events go out every tick");
        assertNull(Json.path(requests.get(1).json(), "online"), "online omitted between reconciliations");
        now.addAndGet(25_000);
        d.tick();
        assertEquals(3, requests.size(), "idle heartbeat after 25 s");
        now.addAndGet(30_000);
        d.tick();
        assertEquals(4, requests.size());
        assertNotNull(Json.path(requests.get(3).json(), "online"), "online list again after 60 s");
    }

    @Test
    void outageKeepsOneBatchAndBacksOff() {
        mode = "503";
        for (int i = 0; i < 5; i++) d.offer(stat(i));
        d.tick();
        assertEquals(1, requests.size());
        String batchId = Json.str(requests.get(0).json(), "batch_id");
        assertTrue(d.isRetrying());
        // Ticks inside the backoff window send nothing.
        for (int i = 0; i < 10; i++) d.tick();
        assertEquals(1, requests.size());
        // Backoff grows and is capped at 60 s (+20% jitter).
        for (int f = 1; f < 20; f++) assertTrue(Dispatcher.backoff(f) <= 72_000);
        assertTrue(Dispatcher.backoff(1) >= 2_000);
        // New events wait in the queue while the old batch retries with the same id.
        d.offer(stat(99));
        now.addAndGet(3_000);
        d.tick();
        assertEquals(2, requests.size());
        assertEquals(batchId, Json.str(requests.get(1).json(), "batch_id"), "same id so the server can dedupe");
        assertEquals(5, Json.list(requests.get(1).json(), "events").size());
        mode = "202";
        now.addAndGet(120_000);
        d.tick();
        assertFalse(d.isRetrying());
        assertEquals(batchId, Json.str(requests.get(2).json(), "batch_id"));
        assertEquals(1, Json.list(requests.get(3).json(), "events").size(), "queued event follows right after");
        assertEquals(0, d.queue().size());
    }

    @Test
    void hungApiNeverGrowsThreads() throws Exception {
        mode = "hang";
        int before = analyseThreads();
        for (int i = 0; i < 200; i++) {
            d.offer(stat(i));
            d.flushSoon();
        }
        Thread.sleep(2_500);
        int during = analyseThreads();
        assertTrue(during - before <= 3, "flush + HTTP + selector threads at most, got " + (during - before));
        long t0 = System.nanoTime();
        d.shutdown(1_000);
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_500, "shutdown is capped");
    }

    @Test
    void fallsBackToPlainJsonForOlderServers() {
        mode = "nogzip";
        for (int i = 0; i < 20; i++) d.offer(stat(i));
        d.tick();
        assertEquals(1, requests.size());
        assertNull(requests.get(0).encoding());
        now.addAndGet(30_000);
        d.offer(stat(1));
        d.tick();
        assertNull(requests.get(1).encoding(), "stays uncompressed");
    }

    @Test
    void rejectedBatchIsDroppedNotRetried() {
        mode = "401";
        d.offer(stat(1));
        d.tick();
        assertEquals(1, requests.size());
        assertFalse(d.isRetrying());
        mode = "202";
        d.tick();
        assertEquals(1, requests.size(), "paused after a rejection");
        now.addAndGet(61_000);
        d.tick();
        assertEquals(2, requests.size());
        assertEquals(0, Json.list(requests.get(1).json(), "events").size());
    }

    @Test
    void insecureEndpointSendsNothing() {
        d.configure(config("http://example.com/api/v1/ingest"));
        d.offer(stat(1));
        d.tick();
        assertEquals(0, requests.size());
        assertEquals(0, d.queue().size(), "nothing held in memory");
        assertFalse(d.config().isConfigured());
    }

    @Test
    void backlogDrainsInBatches() {
        AnalyseConfig cfg = config("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/ingest");
        cfg.setMaxBatchSize(100);
        d.configure(cfg);
        for (int i = 0; i < 350; i++) d.offer(stat(i));
        d.tick();
        assertEquals(4, requests.size());
        assertEquals(100, Json.list(requests.get(0).json(), "events").size());
        assertEquals(50, Json.list(requests.get(3).json(), "events").size());
    }

    @Test
    void queueIsBounded() {
        for (int i = 0; i < Dispatcher.QUEUE_CAPACITY + 10; i++) d.offer(stat(i));
        assertEquals(Dispatcher.QUEUE_CAPACITY, d.queue().size());
        assertEquals(10, d.queue().droppedCount());
    }

    @Test
    void gzipRoundTrips() throws Exception {
        byte[] input = "{\"hello\":\"world world world world world\"}".repeat(50).getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 3; i++) {
            byte[] gz = d.gzip(input);
            assertArrayEquals(input, new GZIPInputStream(new ByteArrayInputStream(gz)).readAllBytes());
            assertTrue(gz.length < input.length / 5);
        }
    }

    private static int analyseThreads() {
        AtomicInteger n = new AtomicInteger();
        Thread.getAllStackTraces().keySet().forEach(t -> {
            if (t.isAlive() && (t.getName().startsWith("Analyse-") || t.getName().startsWith("HttpClient-"))) n.incrementAndGet();
        });
        return n.get();
    }
}
