package com.useanalyse.core.read;

import com.sun.net.httpserver.HttpServer;
import com.useanalyse.core.http.IngestHttpClient;
import com.useanalyse.core.http.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ReadCacheTest {
    private HttpServer server;
    private Transport transport;
    /** Lookups of one player or leaderboard. */
    private final List<String> paths = new CopyOnWriteArrayList<>();
    /** Query strings of lookups of several players. */
    private final List<String> batches = new CopyOnWriteArrayList<>();
    /** What a batch lookup gets: 404 is a server from before they existed. */
    private volatile int batchStatus = 404;
    /** Batches of more players than this get a 504, as from a server too slow for them. */
    private volatile int batchLimit = 100;
    private volatile int status = 200;
    private volatile String retryAfter;
    private volatile int value = 7;
    private volatile Runnable onRequest;
    private final AtomicLong now = new AtomicLong(1_000_000);
    /** Work the cache handed to the pool; run() plays the worker thread. */
    private final Queue<Runnable> pool = new ArrayDeque<>();
    private ReadCache cache;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/server/", ex -> {
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getQuery();
            boolean batch = path.endsWith("/server/player");
            if (batch) batches.add(query);
            else paths.add(path);
            Runnable hook = onRequest;
            if (hook != null && !batch) hook.run();
            String name = path.substring(path.lastIndexOf('/') + 1);
            int code = batch ? (namesIn(query) > batchLimit ? 504 : batchStatus) : name.equals("nobody") ? 404 : name.equals("broken") ? 500 : status;
            String body = "{\"error\":\"x\"}";
            if (code == 200 && batch) {
                body = Arrays.stream(query.split("&")).filter(p -> p.startsWith("name=")).map(p -> p.substring(5))
                        .filter(n -> !n.equals("nobody")).map(n -> player(n, query.contains("rank=gems")))
                        .collect(Collectors.joining(",", "{\"players\":[", "]}"));
            } else if (code == 200) {
                body = path.contains("/leaderboard/") ? "{\"stat\":\"Gems\",\"players\":1,\"leaderboard\":[]}" : "{\"player\":" + player(name, true) + "}";
            }
            if (retryAfter != null) ex.getResponseHeaders().set("Retry-After", retryAfter);
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        transport = new Transport("test");
        cache = new ReadCache(client("old-key"), pool::add, now::get);
    }

    @AfterEach
    void stop() {
        transport.close();
        server.stop(0);
    }

    private static long namesIn(String query) {
        return Arrays.stream(query.split("&")).filter(p -> p.startsWith("name=")).count();
    }

    private String player(String name, boolean rank) {
        return "{\"name\":\"" + name + "\",\"sessions\":3,\"playSeconds\":60,\"statistics\":[{\"name\":\"Gems\",\"value\":" + value + (rank ? ",\"rank\":2" : "") + "}]}";
    }

    private IngestHttpClient client(String key) {
        return new IngestHttpClient(transport, "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/ingest", key, Logger.getAnonymousLogger());
    }

    private void run() {
        for (Runnable r; (r = pool.poll()) != null; ) r.run();
    }

    private void readAll(int players) {
        for (int i = 0; i < players; i++) cache.statValue("p" + i, "Gems");
    }

    @Test
    void readsReturnTheLastValueAndRefreshOncePerMinute() {
        assertEquals(0, cache.statValue("Steve", "gems"));
        assertEquals(0, cache.statValue("steve", "gems"));
        assertTrue(paths.isEmpty(), "nothing is fetched on the calling thread");
        run();
        assertEquals(1, paths.size());
        assertEquals(7, cache.statValue("STEVE", "Gems"));
        assertEquals(2, cache.statRank("Steve", "gems"));
        value = 8;
        now.addAndGet(ReadCache.TTL_MS);
        assertEquals(7, cache.statValue("Steve", "gems"));
        run();
        assertEquals(8, cache.statValue("Steve", "gems"));
        assertEquals(2, paths.size());
    }

    @Test
    void aRefusedKeyPausesEveryPlayerAndKeepsOldValues() {
        for (int code : new int[]{401, 403}) {
            cache = new ReadCache(client("k"), pool::add, now::get);
            status = 200;
            cache.statValue("Steve", "Gems");
            run();
            now.addAndGet(ReadCache.TTL_MS);
            status = code;
            paths.clear();
            readAll(500);
            assertEquals(7, cache.statValue("Steve", "Gems"));
            run();
            assertEquals(1, paths.size(), "one answer covers all 500");
            now.addAndGet(ReadCache.REFUSED_PAUSE_MS - 1);
            readAll(500);
            run();
            assertEquals(1, paths.size());
            assertEquals(7, cache.statValue("Steve", "Gems"));
            now.addAndGet(1);
            status = 200;
            readAll(500);
            run();
            assertEquals(502, paths.size(), "everyone, Steve included, once the pause is over");
        }
    }

    @Test
    void rateLimitsFollowRetryAfter() {
        status = 429;
        retryAfter = "12";
        readAll(10);
        run();
        now.addAndGet(11_999);
        readAll(10);
        run();
        assertEquals(1, paths.size());
        now.addAndGet(1);
        readAll(10);
        run();
        assertEquals(2, paths.size());
    }

    @Test
    void pauseLengths() {
        assertEquals(60_000, ReadCache.pauseMs(403, 0));
        assertEquals(30_000, ReadCache.pauseMs(429, 0));
        assertEquals(5_000, ReadCache.pauseMs(503, 5_000));
        assertEquals(ReadCache.MAX_PAUSE_MS, ReadCache.pauseMs(429, 86_400_000));
        assertEquals(30_000, ReadCache.pauseMs(IngestHttpClient.Read.NO_ANSWER, 0));
        assertEquals(0, ReadCache.pauseMs(404, 0));
        assertEquals(5_000, ReadCache.pauseMs(500, 0));
        assertEquals(0, ReadCache.pauseMs(200, 0), "an unreadable body is not an outage");
    }

    @Test
    void anUnreachableApiPausesEveryone() {
        server.stop(0);
        AtomicInteger runs = new AtomicInteger();
        cache = new ReadCache(client("k"), r -> { runs.incrementAndGet(); pool.add(r); }, now::get);
        readAll(100);
        run();
        int after = runs.get();
        now.addAndGet(29_999);
        readAll(100);
        assertEquals(after, runs.get());
        now.addAndGet(1);
        readAll(100);
        assertTrue(runs.get() > after);
    }

    @Test
    void anUnknownPlayerOnlyBacksOffAlone() {
        cache.player("nobody");
        cache.player("Steve");
        run();
        assertEquals(2, paths.size());
        assertNotNull(cache.player("Steve"));
        now.addAndGet(ReadCache.RETRY_BACKOFF_MS - 1);
        cache.player("nobody");
        cache.player("Alex");
        run();
        assertEquals(3, paths.size(), "Alex only");
        now.addAndGet(1);
        cache.player("nobody");
        run();
        assertEquals(4, paths.size());
    }

    @Test
    void onePlayerThatAlwaysFailsDoesNotHoldUpTheRest() {
        cache.player("broken");
        cache.player("Steve");
        run();
        assertEquals(1, paths.size());
        now.addAndGet(ReadCache.ERROR_PAUSE_MS);
        cache.player("broken");
        cache.player("Steve");
        run();
        assertEquals(2, paths.size(), "Steve goes ahead while the failing player backs off");
        assertNotNull(cache.player("Steve"));
    }

    @Test
    void aNewKeyEndsThePauseAndTheBackoff() {
        cache.player("nobody");
        run();
        status = 403;
        cache.player("Steve");
        run();
        assertEquals(2, paths.size());
        status = 200;
        cache.setClient(client("new-key"));
        cache.player("Steve");
        cache.player("nobody");
        run();
        assertEquals(4, paths.size());
        assertNotNull(cache.player("Steve"));
    }

    @Test
    void aLateAnswerToTheOldKeyDoesNotPauseTheNewOne() {
        status = 403;
        onRequest = () -> {
            onRequest = null;
            cache.setClient(client("new-key"));
        };
        cache.player("Steve");
        run();
        status = 200;
        cache.player("Steve");
        run();
        assertNotNull(cache.player("Steve"));
    }

    @Test
    void aFullPoolIsAskedOncePerSecondAndNeverThrows() {
        AtomicInteger asked = new AtomicInteger();
        cache = new ReadCache(client("k"), r -> {
            asked.incrementAndGet();
            throw new RejectedExecutionException();
        }, now::get);
        for (int tick = 0; tick < 20; tick++) {
            readAll(500);
            now.addAndGet(50);
        }
        assertEquals(1, asked.get());
        readAll(500);
        assertEquals(2, asked.get());
    }

    @Test
    void atMostTwoTasksWaitInThePoolAndEveryoneGetsATurn() {
        readAll(1_200);
        assertEquals(2, pool.size());
        run();
        assertEquals(1_200, paths.size());
        for (int i = 0; i < 1_200; i++) assertNotNull(cache.player("p" + i), "p" + i);
        assertTrue(pool.isEmpty(), "1,200 players fit in the cache");
    }

    // ── Batches (servers that can look several players up at once) ──

    @Test
    void playersAreFetchedAHundredAtATime() {
        batchStatus = 200;
        readAll(250);
        cache.leaderboard("Gems");
        run();
        assertEquals(3, batches.size());
        assertEquals(List.of("/api/v1/server/leaderboard/Gems"), paths);
        for (int i = 0; i < 250; i++) assertEquals(7, cache.statValue("P" + i, "gems"));
        assertEquals(3, cache.sessions("p1"));
        assertNotNull(cache.leaderboard("gems"));
    }

    @Test
    void playersWhoJoinedAtDifferentTimesEndUpInOneBatch() {
        batchStatus = 200;
        for (int second = 0; second < 240; second++) {
            readAll(Math.min(60, second + 1));
            run();
            if (second == 119) batches.clear();
            now.addAndGet(1_000);
        }
        assertTrue(batches.size() <= 4, batches.size() + " requests in two minutes for 60 players");
        for (int i = 0; i < 60; i++) assertNotNull(cache.player("p" + i));
    }

    @Test
    void anUnknownPlayerInABatchBacksOffAlone() {
        batchStatus = 200;
        cache.player("nobody");
        cache.player("Steve");
        run();
        assertNotNull(cache.player("Steve"));
        assertNull(cache.player("nobody"));
        run();
        assertEquals(1, batches.size());
        now.addAndGet(ReadCache.RETRY_BACKOFF_MS);
        cache.player("nobody");
        run();
        assertEquals(2, batches.size());
    }

    @Test
    void ranksAreOnlyAskedForOnceSomethingShowsThem() {
        batchStatus = 200;
        cache.statValue("Steve", "Gems");
        run();
        assertEquals("name=steve", batches.get(0));
        assertEquals(0, cache.statRank("Steve", "Gems"));
        run();
        assertEquals(2, cache.statRank("Steve", "Gems"), "fetched at once, not a minute later");
        assertEquals("name=steve&rank=gems", batches.get(1));
        cache.statRank("Steve", "gems");
        run();
        assertEquals(2, batches.size());
    }

    @Test
    void anOlderServerGetsSingleLookups() {
        for (int code : new int[]{404, 405, 400}) {
            cache = new ReadCache(client("k"), pool::add, now::get);
            batches.clear();
            paths.clear();
            batchStatus = code;
            readAll(150);
            run();
            assertEquals(1, batches.size());
            assertEquals(150, paths.size());
            assertEquals(2, cache.statRank("p149", "Gems"));
            batchStatus = 200;
            now.addAndGet(ReadCache.NO_BATCH_MS);
            readAll(150);
            run();
            assertEquals(3, batches.size(), "the server was updated");
            assertEquals(150, paths.size());
        }
    }

    @Test
    void aNewKeyTriesBatchesAgain() {
        cache.player("Steve");
        run();
        batchStatus = 200;
        cache.setClient(client("new-key"));
        cache.player("Alex");
        run();
        assertNotNull(cache.player("Alex"));
        assertEquals(2, batches.size());
    }

    @Test
    void aRefusedBatchPausesInsteadOfFallingBack() {
        batchStatus = 200;
        cache.player("Steve");
        run();
        batches.clear();
        now.addAndGet(ReadCache.TTL_MS);
        batchStatus = 403;
        readAll(500);
        assertNotNull(cache.player("Steve"));
        run();
        readAll(500);
        run();
        assertEquals(1, batches.size());
        assertTrue(paths.isEmpty());
        assertNotNull(cache.player("Steve"), "the last value stays");
    }

    @Test
    void batchesThatTimeOutAreHalvedForAWhile() {
        batchStatus = 200;
        batchLimit = 30;
        for (int round = 0; round < 3; round++) {
            readAll(200);
            run();
            now.addAndGet(ReadCache.RETRY_BACKOFF_MS);
        }
        assertEquals(List.of(100L, 50L), batches.subList(0, 2).stream().map(ReadCacheTest::namesIn).toList());
        for (int i = 0; i < 200; i++) assertNotNull(cache.player("p" + i), "p" + i);
        assertEquals(10, batches.size(), "then eight batches of 25");
        assertTrue(paths.isEmpty());
        batchLimit = 100;
        batches.clear();
        now.addAndGet(ReadCache.NO_BATCH_MS);
        readAll(200);
        run();
        assertEquals(List.of(100L, 100L), batches.stream().map(ReadCacheTest::namesIn).toList());
    }

    @Test
    void ifOnlyBatchesFailSingleLookupsTakeOver() {
        batchStatus = 500;
        cache.player("Steve");
        run();
        assertTrue(paths.isEmpty());
        now.addAndGet(ReadCache.ERROR_PAUSE_MS);
        cache.player("Steve");
        run();
        assertNotNull(cache.player("Steve"));
        assertEquals(1, batches.size());
    }
}
