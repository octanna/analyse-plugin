package com.useanalyse.core;

import com.sun.net.httpserver.HttpServer;
import com.useanalyse.core.http.Transport;
import com.useanalyse.core.model.AnalyseConfig;
import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.StatEvent;
import com.useanalyse.core.util.DebugLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** {@code log-level} in config.yml, and the promise that the API key is never logged. */
class DebugLogTest {
    private static final String KEY = "av_live_secret123";

    private final List<LogRecord> records = new CopyOnWriteArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000);
    private Logger console;
    private HttpServer server;
    private Dispatcher d;
    private volatile String answer = "";

    @BeforeEach
    void start() throws Exception {
        // Like a server console: INFO and up only.
        console = Logger.getAnonymousLogger();
        console.setUseParentHandlers(false);
        console.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { records.add(r); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] out = answer.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(401, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        d = new Dispatcher("paper", "test", "srv", new Sessions(), console, new Transport("test"), now::get);
    }

    @AfterEach
    void stop() {
        d.shutdown(500);
        server.stop(0);
    }

    private AnalyseConfig config(String key, String level) {
        AnalyseConfig c = new AnalyseConfig();
        c.setApiKey(key);
        c.setLogLevel(level);
        c.setEndpoint("http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/ingest");
        return c;
    }

    private void send() throws Exception {
        now.addAndGet(120_000);
        d.offer(new StatEvent(new IngestEvent.Player("u1", "p1"), "Gems", 1));
        d.submitTick().get();
    }

    private String logged() {
        StringBuilder sb = new StringBuilder();
        for (LogRecord r : records) {
            assertNull(r.getThrown(), "stack traces are passed on as text, with the key removed");
            sb.append(r.getMessage()).append('\n');
        }
        return sb.toString();
    }

    @Test
    void debugShowsWhyDataIsRejectedAndReloadSwitchesIt() throws Exception {
        answer = "{\"error\":\"unknown key\"}";
        d.configure(config(KEY, "INFO"));
        send();
        assertTrue(logged().contains("rejected the data (401)"));
        assertFalse(logged().contains("unknown key"));

        d.configure(config(KEY, "debug"));
        send();
        assertTrue(logged().contains("unknown key"));

        d.configure(config(KEY, "INFO"));
        records.clear();
        send();
        assertFalse(logged().contains("Debug:"));
    }

    @Test
    void aKeyInTheAnswerIsNotLogged() throws Exception {
        // The second copy sits across the point where long answers are cut.
        answer = KEY + "x".repeat(2048 - KEY.length() - 5) + KEY;
        d.configure(config(KEY, "DEBUG"));
        send();
        assertTrue(logged().contains("[api-key]"));
        assertFalse(logged().contains("av_li"));
    }

    @Test
    void aKeyThatCannotBeSentIsNotLogged() throws Exception {
        d.configure(config("av_live_\u0001secret", "DEBUG"));
        send();
        assertTrue(logged().contains("invalid character"));
        assertFalse(logged().contains("secret"));
    }

    @Test
    void stackTracesLoseTheKeyEvenAfterItChanged() {
        DebugLog log = new DebugLog(console);
        log.configure(config(KEY, "DEBUG"));
        log.configure(config("av_live_new", "DEBUG"));
        log.log(Level.FINE, "Sending failed.", new IllegalStateException("outer", new RuntimeException("Bearer " + KEY)));
        assertTrue(logged().contains("IllegalStateException"));
        assertTrue(logged().contains("Bearer [api-key]"));
        assertFalse(logged().contains(KEY));
    }
}
