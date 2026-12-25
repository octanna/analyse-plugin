package net.analyse.core.read;

import com.sun.net.httpserver.HttpServer;
import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.http.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ReadCacheTest {
    private HttpServer server;
    private Transport transport;
    private final List<String> paths = new CopyOnWriteArrayList<>();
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
            paths.add(path);
            Runnable hook = onRequest;
            if (hook != null) hook.run();
            String name = path.substring(path.lastIndexOf('/') + 1);
            int code = name.equals("nobody") ? 404 : name.equals("broken") ? 500 : status;
            String body = code != 200 ? "{\"error\":\"x\"}"
                    : "{\"player\":{\"name\":\"" + name + "\",\"sessions\":3,\"playSeconds\":60,\"statistics\":[{\"name\":\"Gems\",\"value\":" + value + ",\"rank\":2}]}}";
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
}
