package net.analyse.core;

import com.sun.net.httpserver.HttpServer;
import net.analyse.core.http.Transport;
import net.analyse.core.json.Json;
import net.analyse.core.model.AnalyseConfig;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.model.PlayerJoinEvent;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Hammers joins and quits from many "game threads" while the flush thread
 * builds batches nonstop, every batch carrying online[]. Every batch the
 * dispatcher sends is replayed, in order, through a model of the ingest
 * route's session rules. A session must be closed exactly once: by its
 * own quit, never by online[] reconciliation followed by a late quit (the
 * duplicate closed-session race).
 */
class SessionRaceTest {
    @Test
    void everySessionIsClosedExactlyOnce() throws Exception {
        List<Object> batches = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/ingest", ex -> {
            byte[] raw = ex.getRequestBody().readAllBytes();
            byte[] body = "gzip".equals(ex.getRequestHeaders().getFirst("Content-Encoding"))
                    ? new GZIPInputStream(new ByteArrayInputStream(raw)).readAllBytes() : raw;
            batches.add(Json.parse(new String(body, StandardCharsets.UTF_8)));
            byte[] out = "{\"accepted\":1}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(202, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();

        // Every tick is "a minute later", so every batch carries online[].
        AtomicLong clock = new AtomicLong();
        Sessions sessions = new Sessions();
        Dispatcher d = new Dispatcher("paper", "test", "srv", sessions, Logger.getAnonymousLogger(),
                new Transport("test"), () -> clock.addAndGet(61_000));
        AnalyseConfig cfg = new AnalyseConfig();
        cfg.setApiKey("anl_test");
        cfg.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/ingest");
        cfg.setMaxBatchSize(7); // small batches: many drain/snapshot boundaries
        d.configure(cfg);

        int threads = 8, playersPerThread = 6, rounds = 150;
        AtomicInteger joins = new AtomicInteger(), quitsWon = new AtomicInteger(), quitsLost = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        ExecutorService helpers = Executors.newFixedThreadPool(threads);

        Thread flusher = new Thread(() -> {
            while (!done.get()) {
                try { d.submitTick().get(); } catch (Exception e) { throw new RuntimeException(e); }
            }
        });
        flusher.start();

        CountDownLatch finished = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            int tid = t;
            new Thread(() -> {
                try {
                    for (int r = 0; r < rounds; r++) {
                        String uuid = "p" + tid + "-" + (r % playersPerThread);
                        IngestEvent.Player pl = new IngestEvent.Player(uuid, uuid);
                        sessions.joined(pl, System.currentTimeMillis());
                        d.offer(PlayerJoinEvent.fromHost(pl, "play.test", "", false));
                        joins.incrementAndGet();
                        if (ThreadLocalRandom.current().nextBoolean()) Thread.onSpinWait();
                        // Two threads race to close the same session (quit event vs shutdown sweep).
                        Future<Boolean> other = helpers.submit(() -> d.quit(uuid, () -> pl, "quit"));
                        boolean mine = d.quit(uuid, () -> pl, "quit");
                        boolean theirs = other.get();
                        assertNotEquals(mine, theirs, "exactly one caller closes the session");
                        quitsWon.incrementAndGet();
                        quitsLost.incrementAndGet();
                    }
                } catch (Throwable e) {
                    failures.add(e);
                } finally {
                    finished.countDown();
                }
            }, "game-" + t).start();
        }
        assertTrue(finished.await(60, TimeUnit.SECONDS));
        if (!failures.isEmpty()) throw new AssertionError("game thread failed", failures.get(0));
        done.set(true);
        flusher.join();
        // Drain whatever is left.
        for (int i = 0; i < 50 && (d.queue().size() > 0 || sessions.size() > 0); i++) d.submitTick().get();
        d.submitTick().get();
        d.shutdown(2_000);
        helpers.shutdownNow();
        server.stop(0);

        assertEquals(0, d.queue().size());
        assertEquals(0, sessions.size(), "every closed session left the online set");

        // Replay through the server's rules (app/api/v1/ingest/route.ts).
        Set<String> open = new HashSet<>();
        int quitClosed = 0, duplicateClosed = 0, reconciled = 0, staleOnJoin = 0, quitEvents = 0, joinEvents = 0;
        for (Object batch : batches) {
            for (Object ev : Json.list(batch, "events")) {
                String uuid = Json.str(Json.path(ev, "player"), "uuid");
                switch (Json.str(ev, "type")) {
                    case "player_join" -> {
                        joinEvents++;
                        if (!open.add(uuid)) staleOnJoin++;
                    }
                    case "player_quit" -> {
                        quitEvents++;
                        if (open.remove(uuid)) quitClosed++;
                        else duplicateClosed++; // the server would insert a second, back-dated closed session
                    }
                    default -> { }
                }
            }
            Object online = Json.path(batch, "online");
            if (online instanceof List<?> list) {
                Set<String> live = new HashSet<>();
                for (Object o : list) live.add((String) o);
                for (String u : new ArrayList<>(open)) {
                    if (!live.contains(u)) { open.remove(u); reconciled++; }
                }
            }
        }
        int expected = threads * rounds;
        assertEquals(expected, joins.get());
        assertEquals(expected, joinEvents);
        assertEquals(expected, quitsWon.get());
        assertEquals(expected, quitEvents, "one quit per session, never two");
        assertEquals(0, duplicateClosed, "no quit arrived for a session the server had already closed");
        assertEquals(0, reconciled, "online[] never dropped a player whose quit was still unsent");
        assertEquals(0, staleOnJoin);
        assertEquals(expected, quitClosed);
        assertTrue(open.isEmpty());
        assertTrue(batches.size() > 50, "the race window was exercised: " + batches.size() + " batches");
    }
}
