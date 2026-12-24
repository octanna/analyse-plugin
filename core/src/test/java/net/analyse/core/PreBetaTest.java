package net.analyse.core;

import net.analyse.core.model.AnalyseConfig;
import net.analyse.core.model.CustomEvent;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.model.StatEvent;
import net.analyse.core.ui.Chat;
import net.analyse.core.util.Caches;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class PreBetaTest {
    private final List<String> logged = new ArrayList<>();
    private final Sessions sessions = new Sessions();
    private final Dispatcher d = new Dispatcher("paper", "0", "srv", sessions, logger());
    private final IngestEvent.Player steve = new IngestEvent.Player("u1", "Steve");

    private Logger logger() {
        Logger log = Logger.getAnonymousLogger();
        log.setUseParentHandlers(false);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { logged.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        return log;
    }

    @AfterEach
    void stop() {
        d.shutdown(100);
    }

    @Test
    void badStatsAreSkippedWithAWarningNamingThem() {
        assertFalse(d.offer(new StatEvent(steve, "Gems", Double.NaN)));
        assertFalse(d.offer(new StatEvent(steve, "Coins", Double.POSITIVE_INFINITY)));
        assertFalse(d.offer(new StatEvent(steve, null, 1)));
        assertFalse(d.offer(new StatEvent(steve, "x".repeat(129), 1)));
        assertFalse(d.offer(new StatEvent(new IngestEvent.Player("u1", null), "Gems", 1)));
        assertTrue(d.offer(new StatEvent(steve, "x".repeat(128), 1)));
        assertEquals(1, d.queue().size());
        assertTrue(logged.get(0).contains("\"Gems\""));
        assertTrue(logged.get(1).contains("\"Coins\""));
    }

    @Test
    void theSameWarningIsLoggedOnce() {
        for (int i = 0; i < 50; i++) d.offer(new StatEvent(steve, "Gems", Double.NaN));
        assertEquals(1, logged.size());
    }

    @Test
    void badPropsAreRemovedAndTheEventIsKept() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("map", Map.of("a", 1));
        props.put("list", List.of(1));
        props.put("array", new int[] {1});
        props.put("nan", Double.NaN);
        props.put("long", "x".repeat(2049));
        props.put("k".repeat(129), 1);
        props.put("ok", "x".repeat(2048));
        for (int i = 0; i < 120; i++) props.put("p" + i, i);
        CustomEvent e = new CustomEvent(steve, "buy", Double.NaN, props);
        assertTrue(d.offer(e));
        assertNull(e.value);
        assertEquals(100, e.props.size());
        assertTrue(e.props.containsKey("ok"));
        for (String bad : List.of("map", "list", "array", "nan", "long")) {
            assertFalse(e.props.containsKey(bad), bad);
            assertTrue(logged.stream().anyMatch(m -> m.contains("\"" + bad + "\"")), bad);
        }
    }

    @Test
    void propsAreCopiedOnTheCallersThread() {
        List<Object> inner = new ArrayList<>(List.of("a"));
        Map<String, Object> props = new HashMap<>();
        props.put("list", inner);
        props.put("n", 1);
        CustomEvent e = new CustomEvent(steve, "buy", null, props);
        props.put("later", 2);
        inner.add("b");
        assertEquals(Map.of("list", List.of("a"), "n", 1), e.props);

        Map<String, Object> self = new HashMap<>();
        self.put("self", self);
        assertTrue(d.offer(new CustomEvent(steve, "loop", null, self)));
    }

    @Test
    void disconnectWithoutASessionIsNotAVisit() {
        assertFalse(d.quitIfOnline("u1", () -> steve, "proxy_disconnect"));
        assertEquals(0, d.queue().size());
        assertEquals(0, sessions.size());
        sessions.joined(steve, System.currentTimeMillis());
        assertTrue(d.quitIfOnline("u1", () -> steve, "proxy_disconnect"));
        assertFalse(d.quitIfOnline("u1", () -> steve, "proxy_disconnect"));
        assertEquals(1, d.queue().size());
    }

    @Test
    void httpEndpointIsReportedAsAnEndpointProblem() {
        AnalyseConfig cfg = new AnalyseConfig();
        cfg.setApiKey("anl_test");
        cfg.setEndpoint("http://example.com/api/v1/ingest");
        d.configure(cfg);
        assertEquals(1, logged.size());
        assertTrue(logged.get(0).contains("endpoint"));
        assertTrue(cfg.hasApiKey());
    }

    @Test
    void trimRemovesTheOldest() {
        Map<String, Long> map = new HashMap<>(Map.of("a", 3L, "b", 1L, "c", 2L));
        Caches.trim(map, 2, v -> v);
        assertEquals(Map.of("a", 3L, "c", 2L), map);
    }

    @Test
    void helpListsReferrer() {
        assertTrue(Chat.help("1").contains("/analyse referrer"));
    }
}
