package com.useanalyse.core;

import com.sun.net.httpserver.HttpServer;
import com.useanalyse.core.http.Transport;
import com.useanalyse.core.json.Json;
import com.useanalyse.core.model.AnalyseConfig;
import com.useanalyse.core.model.CustomEvent;
import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.model.StatEvent;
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
    /** Remote ports seen: one per connection. */
    private final java.util.Set<Integer> clients = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile Runnable onRequest;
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
            clients.add(ex.getRemoteAddress().getPort());
            Runnable hook = onRequest;
            if (hook != null) hook.run();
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
    void newlyLinkedKeyReportsPlayersAlreadyOnline() {
        AnalyseConfig unlinked = config("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/ingest");
        unlinked.setApiKey("");
        d.configure(unlinked);
        sessions.joined(new IngestEvent.Player("u1", "p1"), 5_000);
        d.tick();
        assertEquals(0, requests.size());

        unlinked.setApiKey("anl_test");
        d.configure(unlinked);
        d.tick();
        assertEquals(1, Json.list(requests.get(0).json(), "events").size());
        d.offer(stat(1));
        d.tick();
        assertEquals(1, Json.list(requests.get(1).json(), "events").size(), "the join goes once");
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
        assertEquals(21, Json.list(r.json(), "events").size(), "u1's join and the stats");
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
        assertNull(Json.path(requests.get(3).json(), "online"), "still not due");
        now.addAndGet(250_000);
        d.tick();
        assertNotNull(Json.path(requests.get(4).json(), "online"), "online list again after 5 minutes");
    }

    /** Anything the server may have missed is reconciled right away, not at the next 5 minute mark. */
    @Test
    void onlineListFollowsAnOutageARejectionAndAnOverflow() {
        d.tick();
        assertNotNull(Json.path(requests.get(0).json(), "online"));

        mode = "503";
        d.offer(stat(1));
        d.tick();
        mode = "202";
        now.addAndGet(10_000);
        d.offer(stat(2));
        d.tick(); // the held batch, unchanged, then the queued event
        assertNull(Json.path(requests.get(2).json(), "online"));
        assertNotNull(Json.path(requests.get(3).json(), "online"), "after an outage");

        mode = "401";
        d.offer(stat(3));
        d.tick();
        mode = "202";
        now.addAndGet(61_000);
        d.tick();
        assertNotNull(Json.path(requests.get(5).json(), "online"), "after a rejected batch");

        for (int i = 0; i < Dispatcher.QUEUE_CAPACITY + 1; i++) d.offer(stat(i));
        d.tick();
        assertNotNull(Json.path(requests.get(6).json(), "online"), "after dropped events");
        assertNull(Json.path(requests.get(7).json(), "online"), "once is enough");
    }

    /** Events that arrive while a request is in flight are not sent one by one behind it. */
    @Test
    void eventsArrivingMidRequestWaitForTheNextSend() {
        onRequest = () -> d.offer(stat(1000));
        d.offer(stat(1));
        d.tick();
        assertEquals(1, requests.size());
        assertEquals(1, d.queue().size(), "kept, not lost");
        onRequest = null;
        d.tick();
        assertEquals(2, requests.size());
        assertEquals(0, d.queue().size());
    }

    @Test
    void shutdownSendsEveryQuitAndOneOnlineList() {
        for (int i = 0; i < 450; i++) sessions.joined(new IngestEvent.Player("u" + i, "p" + i), 0);
        for (int i = 0; i < 450; i++) d.quit("u" + i, () -> null, "quit");
        d.shutdown(3_000);
        int quits = 0, lists = 0;
        for (Req r : requests) {
            quits += Json.list(r.json(), "events").size();
            if (Json.path(r.json(), "online") != null) lists++;
        }
        assertEquals(450, quits);
        assertEquals(1, lists);
        assertEquals(List.of(), Json.list(requests.get(requests.size() - 1).json(), "online"));
    }

    @Test
    void reloadUsesTheNewKeyAndKeepsTheDroppedNotice() {
        d.offer(stat(1));
        d.tick();
        AnalyseConfig cfg = config(d.config().getEndpoint());
        cfg.setApiKey("anl_new");
        d.configure(cfg);
        assertEquals(2, d.http().getDroppedCustomEvents());
        d.offer(stat(2));
        assertDoesNotThrow(() -> d.submitTick().get()); // after the reload's own flush-thread task
        assertEquals("Bearer anl_new", requests.get(1).auth());
        assertNotNull(Json.path(requests.get(1).json(), "online"), "a new key gets the online list");
    }

    /**
     * Real clock and schedule: the idle check-in comes at 25 s even when the
     * batch interval is longer, and reuses the first connection (the JDK drops
     * an idle one after 30 s, and a new TLS handshake costs more than the
     * request).
     */
    @Test
    void idleCheckInKeepsTheConnection() throws Exception {
        Dispatcher real = new Dispatcher("paper", "0.3.2", "srv", new Sessions(), Logger.getAnonymousLogger());
        AnalyseConfig cfg = config(d.config().getEndpoint());
        cfg.setBatchIntervalSeconds(300);
        real.configure(cfg);
        real.start();
        real.flushSoon();
        try {
            long until = System.nanoTime() + 32_000_000_000L;
            while (requests.size() < 2 && System.nanoTime() < until) Thread.sleep(100);
            assertEquals(2, requests.size());
            assertEquals(1, clients.size(), "same connection");
        } finally {
            real.shutdown(1_000);
        }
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
        for (int i = 0; i < 350; i++) d.offer(new CustomEvent(new IngestEvent.Player("u" + i, "p" + i), "buy", 1.0, null));
        d.tick();
        assertEquals(4, requests.size());
        assertEquals(100, Json.list(requests.get(0).json(), "events").size());
        assertEquals(50, Json.list(requests.get(3).json(), "events").size());
    }

    @Test
    void aStatsBacklogDrainsInBiggerBatchesUnlessTheOwnerLoweredTheLimit() {
        for (int i = 0; i < 2_500; i++) d.offer(stat(i));
        d.tick();
        assertEquals(List.of(1_000, 1_000, 500), sizes());

        requests.clear();
        for (int i = 0; i < 300; i++) d.offer(stat(i));
        join("a");
        d.tick();
        assertEquals(List.of(100, 201), sizes(), "a batch with a join keeps the normal size");

        requests.clear();
        AnalyseConfig cfg = config(d.config().getEndpoint());
        cfg.setMaxBatchSize(50);
        d.configure(cfg);
        for (int i = 0; i < 120; i++) d.offer(stat(i));
        assertDoesNotThrow(() -> d.submitTick().get());
        assertEquals(List.of(50, 50, 20), sizes());
    }

    @Test
    void joinsAndQuitsSurviveAnOutageThatFillsTheQueue() {
        for (int i = 0; i < 300; i++) join("p" + i);
        d.tick();
        d.tick();
        requests.clear();
        mode = "503";
        d.offer(stat(0));
        d.tick(); // held for the whole outage
        for (int i = 0; i < Dispatcher.QUEUE_CAPACITY; i++) d.offer(stat(i));
        for (int i = 0; i < 300; i++) {
            assertTrue(quit("p" + i));
            join("p" + i);
        }
        for (int i = 0; i < 500; i++) d.offer(stat(i));
        assertEquals(Dispatcher.QUEUE_CAPACITY, d.queue().size());
        assertEquals(1_100, d.queue().droppedCount());

        requests.clear();
        mode = "202";
        now.addAndGet(120_000);
        for (int i = 0; i < 12; i++) d.tick();
        assertEquals(0, d.queue().size());
        assertEquals(300, count("player_quit"));
        assertEquals(300, count("player_join"));
        assertEquals(1 + Dispatcher.QUEUE_CAPACITY - 600, count("stat"));
        assertQuitsAndJoinsAlternate();
    }

    /** The held batch keeps its id and events, whatever is queued or reloaded behind it. */
    @Test
    void aHeldStatsBatchIsSentAgainUnchanged() {
        mode = "503";
        for (int i = 0; i < 700; i++) d.offer(stat(i));
        d.tick();
        join("late");
        for (int i = 0; i < 700; i++) d.offer(stat(i));
        AnalyseConfig cfg = config(d.config().getEndpoint());
        cfg.setApiKey("anl_new");
        d.configure(cfg);
        mode = "202";
        assertDoesNotThrow(() -> d.submitTick().get());
        assertEquals(700, sizes().get(0));
        assertEquals(requests.get(0).json(), requests.get(1).json());
        assertEquals(2, count("player_join"), "the new key hears who is online");
        assertEquals(700 + 700 + 700, count("stat"), "the held batch twice, the rest once");
    }

    @Test
    void shutdownSendsJoinsAndQuitsBeforeAFullQueueOfStats() {
        for (int i = 0; i < 1_500; i++) sessions.joined(new IngestEvent.Player("p" + i, "p" + i), 0);
        for (int i = 0; i < Dispatcher.QUEUE_CAPACITY; i++) d.offer(stat(i));
        join("new");
        for (int i = 0; i < 1_500; i++) quit("p" + i);
        quit("new");
        d.shutdown(3_000);
        assertEquals(1_501, count("player_quit"), "more than ten batches of them");
        assertEquals(1, count("player_join"));
        List<Integer> lists = new java.util.ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            Object json = requests.get(i).json();
            boolean session = Json.list(json, "events").stream().anyMatch(e -> Json.str(e, "type").startsWith("player_"));
            assertEquals(i < 16, session, "request " + i);
            if (session) assertEquals(100, Json.list(json, "events").size());
            if (Json.path(json, "online") != null) lists.add(i);
        }
        assertEquals(List.of(15), lists, "once, with the last quit");
        assertEquals(List.of(), Json.list(requests.get(15).json(), "online"));
        assertTrue(count("stat") > 8_000);
    }

    /** Stopping in the middle of a stats backlog: only the request already on its way goes ahead of the quits. */
    @Test
    void shutdownDoesNotWaitForABacklogBeingSent() throws Exception {
        java.util.concurrent.CountDownLatch busy = new java.util.concurrent.CountDownLatch(1);
        onRequest = () -> {
            busy.countDown();
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
        };
        sessions.joined(new IngestEvent.Player("p", "p"), 0);
        for (int i = 0; i < 5_000; i++) d.offer(stat(i));
        d.submitTick();
        assertTrue(busy.await(5, java.util.concurrent.TimeUnit.SECONDS));
        quit("p");
        d.shutdown(3_000);
        assertEquals("player_quit", Json.str(Json.list(requests.get(1).json(), "events").get(0), "type"));
    }

    @Test
    void shutdownTriesOnceWhileTheSiteIsDown() {
        mode = "503";
        for (int i = 0; i < 300; i++) sessions.joined(new IngestEvent.Player("p" + i, "p" + i), 0);
        for (int i = 0; i < 300; i++) quit("p" + i);
        d.shutdown(3_000);
        assertEquals(1, requests.size());
    }

    private void join(String uuid) {
        IngestEvent.Player p = new IngestEvent.Player(uuid, uuid);
        sessions.joined(p, 0);
        d.offer(PlayerJoinEvent.fromHost(p, "play.test", "", false));
    }

    private boolean quit(String uuid) {
        return d.quit(uuid, () -> null, "quit");
    }

    private List<Integer> sizes() {
        return requests.stream().map(r -> Json.list(r.json(), "events").size()).toList();
    }

    private long count(String type) {
        return requests.stream().flatMap(r -> Json.list(r.json(), "events").stream())
                .filter(e -> type.equals(Json.str(e, "type"))).count();
    }

    /** Everyone was online: each player's events must be a quit, then the join that followed it. */
    private void assertQuitsAndJoinsAlternate() {
        java.util.Set<String> left = new java.util.HashSet<>();
        for (Req r : requests) {
            for (Object e : Json.list(r.json(), "events")) {
                String uuid = Json.str(Json.path(e, "player"), "uuid");
                if ("player_quit".equals(Json.str(e, "type"))) assertTrue(left.add(uuid), uuid);
                if ("player_join".equals(Json.str(e, "type"))) assertTrue(left.remove(uuid), uuid);
            }
        }
        assertEquals(java.util.Set.of(), left);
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

    @Test
    void reloadStartsAndStopsUpdateChecks() throws Exception {
        var checks = new java.util.concurrent.LinkedBlockingQueue<Integer>();
        d.updateCheckDelayMs = 200;
        AnalyseConfig off = new AnalyseConfig();
        off.setUpdateCheckEnabled(false);
        d.configure(off);
        d.scheduleUpdateChecks(checks::add);
        assertNull(checks.poll(600, java.util.concurrent.TimeUnit.MILLISECONDS), "off at start");

        d.configure(new AnalyseConfig());
        assertEquals(24, checks.poll(5, java.util.concurrent.TimeUnit.SECONDS), "turned on by a reload");

        AnalyseConfig sixHourly = new AnalyseConfig();
        sixHourly.setUpdateCheckPeriodHours(6);
        d.configure(sixHourly);
        d.configure(off); // before the re-timed check is due
        assertNull(checks.poll(600, java.util.concurrent.TimeUnit.MILLISECONDS), "turned off by a reload");
    }

    @Test
    void aRefusedKeyIsRemembered() {
        mode = "401";
        d.tick();
        assertEquals(true, d.http().isKeyRejected());
    }
}
