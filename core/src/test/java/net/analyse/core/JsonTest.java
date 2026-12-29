package net.analyse.core;

import net.analyse.core.json.Json;
import net.analyse.core.model.BatchEnvelope;
import net.analyse.core.model.CustomEvent;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.model.PlayerJoinEvent;
import net.analyse.core.model.PlayerQuitEvent;
import net.analyse.core.model.StatEvent;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JsonTest {
    @Test
    void escapesStrings() {
        StringBuilder sb = new StringBuilder();
        Json.string(sb, "a\"b\\c\n\u0001\u2028é");
        assertEquals("\"a\\\"b\\\\c\\n\\u0001\\u2028é\"", sb.toString());
        assertEquals("a\"b\\c\n\u0001\u2028é", Json.parse(sb.toString()));
    }

    @Test
    void parsesNestedDocuments() {
        Object root = Json.parse("{\"player\":{\"name\":\"Steve\",\"statistics\":[{\"name\":\"Gems\",\"value\":63,\"rank\":2}]},\"x\":[true,false,null,-1.5e2]}");
        assertEquals("Steve", Json.str(Json.path(root, "player"), "name"));
        Object stat = Json.list(Json.path(root, "player"), "statistics").get(0);
        assertEquals(63, Json.num(stat, "value", 0));
        assertEquals(List.of(true, false, -150.0), Json.list(root, "x").stream().filter(java.util.Objects::nonNull).toList());
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":}"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("[1,2"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("\"\\u12\""));
    }

    @Test
    void batchMatchesTheIngestContract() throws Exception {
        IngestEvent.Player p = new IngestEvent.Player("uuid-1", "Steve");
        p.address = InetAddress.getByName("203.0.113.7");
        p.clientType = "java";
        p.protocolVersion = 775;
        PlayerJoinEvent join = PlayerJoinEvent.fromHost(p, "Play.Example.COM.:25565", "", true);
        join.occurredAtMs = 1_700_000_000_000L;
        PlayerJoinEvent byIp = PlayerJoinEvent.fromHost(p, "10.0.0.1", "", false);
        PlayerQuitEvent quit = new PlayerQuitEvent(p, 42L, "quit");
        StatEvent stat = new StatEvent(p, "Gems", 63);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("tier", "gold");
        props.put("n", 3);
        props.put("ok", true);
        CustomEvent custom = new CustomEvent(p, "dungeon_cleared", 1.5, props);

        BatchEnvelope env = new BatchEnvelope("b1", "srv", List.of(join, byIp, quit, stat, custom), "0.3.0", "paper");
        env.online = List.of("uuid-1");
        StringBuilder sb = new StringBuilder();
        env.writeJson(sb);
        Object doc = Json.parse(sb.toString());

        assertEquals("b1", Json.str(doc, "batch_id"));
        assertEquals("srv", Json.str(doc, "server_id"));
        assertEquals("paper", Json.str(doc, "plugin_type"));
        assertEquals(List.of("uuid-1"), Json.list(doc, "online"));
        List<Object> events = Json.list(doc, "events");
        Object j = events.get(0);
        assertEquals("player_join", Json.str(j, "type"));
        assertEquals("2023-11-14T22:13:20Z", Json.str(j, "occurred_at"));
        assertEquals("play.example.com", Json.str(j, "referrer"));
        assertNull(Json.path(j, "referrer_reason"));
        assertEquals(Boolean.TRUE, Json.path(j, "is_new"));
        assertEquals("203.0.113.7", Json.str(Json.path(j, "player"), "ip"));
        assertEquals("java", Json.str(Json.path(j, "player"), "client_type"));
        assertEquals(775, Json.num(Json.path(j, "player"), "protocol_version", -1));
        assertNull(Json.path(j, "player", "country_code"), "nulls are omitted");
        assertEquals("ip", Json.str(events.get(1), "referrer_reason"));
        assertNull(Json.path(events.get(1), "referrer"));
        assertEquals(42, Json.num(events.get(2), "session_seconds", -1));
        assertEquals("quit", Json.str(events.get(2), "reason"));
        assertEquals("Gems", Json.str(events.get(3), "stat_name"));
        assertEquals(63, Json.num(events.get(3), "value", -1));
        assertEquals(1.5, Json.num(events.get(4), "value", -1));
        assertEquals("gold", Json.str(Json.path(events.get(4), "props"), "tier"));
        assertEquals(Boolean.TRUE, Json.path(events.get(4), "props", "ok"));
    }

    @Test
    void omittedOnlineMeansNoField() {
        BatchEnvelope env = new BatchEnvelope("b2", "srv", List.of(), "0.3.0", "paper");
        StringBuilder sb = new StringBuilder();
        env.writeJson(sb);
        assertFalse(sb.toString().contains("online"));
        assertEquals(List.of(), Json.list(Json.parse(sb.toString()), "events"));
    }

    @Test
    void defaultReferrerFillsBareIps() {
        PlayerJoinEvent ev = PlayerJoinEvent.fromHost(new IngestEvent.Player("u", "n"), "1.2.3.4", " promo ", null);
        ev.resolveReferrer();
        assertEquals("promo", ev.referrer);
        assertNull(ev.referrerReason);
        PlayerJoinEvent none = PlayerJoinEvent.fromHost(new IngestEvent.Player("u", "n"), null, "", null);
        none.resolveReferrer();
        assertEquals("missing", none.referrerReason);
    }
}
