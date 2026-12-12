package net.analyse.paper;

import net.analyse.core.model.CustomEvent;
import net.analyse.core.model.StatEvent;
import org.bukkit.entity.Player;

import java.time.Instant;
import java.util.Map;

/**
 * Public API for other plugins / console to fire custom stats.
 * Example from another plugin:
 *   AnalyseAPI.trackStat(player, "Gems", 63);
 */
public final class AnalyseAPI {
    private static AnalysePaperPlugin plugin;

    private AnalyseAPI() {}

    static void init(AnalysePaperPlugin p) {
        plugin = p;
    }

    public static void trackStat(Player player, String statName, double value) {
        if (plugin == null) return;
        var ev = new StatEvent();
        ev.player = plugin.toPlayer(player);
        ev.serverId = plugin.getServerId();
        ev.statName = statName;
        ev.value = value;
        ev.occurredAt = Instant.now();
        plugin.getQueue().offer(ev);
    }

    public static void trackStat(String playerName, String uuid, String statName, double value) {
        if (plugin == null) return;
        var ev = new StatEvent();
        var pl = new net.analyse.core.model.IngestEvent.Player();
        pl.uuid = uuid;
        pl.name = playerName;
        ev.player = pl;
        ev.serverId = plugin.getServerId();
        ev.statName = statName;
        ev.value = value;
        ev.occurredAt = Instant.now();
        plugin.getQueue().offer(ev);
    }

    public static void trackCustomEvent(Player player, String eventName, Double value) {
        trackCustomEvent(player, eventName, value, null);
    }

    public static void trackCustomEvent(Player player, String eventName, Double value, Map<String, Object> props) {
        if (plugin == null) return;
        var ev = new CustomEvent();
        ev.player = plugin.toPlayer(player);
        ev.serverId = plugin.getServerId();
        ev.eventName = eventName;
        ev.value = value;
        ev.props = props;
        ev.occurredAt = Instant.now();
        plugin.getQueue().offer(ev);
        plugin.flushSoon();
    }

    public static void trackCustomEvent(String playerName, String uuid, String eventName, Double value, Map<String, Object> props) {
        if (plugin == null) return;
        var ev = new CustomEvent();
        var pl = new net.analyse.core.model.IngestEvent.Player();
        pl.uuid = uuid;
        pl.name = playerName;
        ev.player = pl;
        ev.serverId = plugin.getServerId();
        ev.eventName = eventName;
        ev.value = value;
        ev.props = props;
        ev.occurredAt = Instant.now();
        plugin.getQueue().offer(ev);
        plugin.flushSoon();
    }

    /** For PlaceholderAPI and leaderboards. Returns 0 if unknown. */
    public static double getStat(Player player, String name) {
        // Stats are server-side aggregates — this method is a stub for API compat.
        // Real source is analyse.net Developer API: GET /api/v1/server/player/<name>
        return 0;
    }
}
