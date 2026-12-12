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

    /** How long a fetched stat stays fresh before the next call refreshes it in the background. */
    private static final long STAT_CACHE_TTL_MS = 30_000;

    /**
     * Latest value of a stat for a player, for PlaceholderAPI and leaderboards.
     *
     * Reads are served from a short cache fed by the Server Read API
     * (GET /api/v1/server/player/&lt;name&gt;, Pro/Network plans) so this never
     * blocks the main thread: a missing or stale entry returns the last
     * known value (0 until the first fetch lands) and refreshes
     * asynchronously. Unknown players/stats read as 0.
     */
    public static double getStat(Player player, String name) {
        if (plugin == null || player == null || name == null) return 0;
        var cache = plugin.getReadCache();
        if (cache != null) return cache.statValue(player.getName(), name);
        var http = plugin.getHttpClient();
        if (http == null) return 0;
        String playerName = player.getName();
        Double cached = http.getCachedStat(playerName, name);
        if (http.isStatStale(playerName, name, STAT_CACHE_TTL_MS)) {
            // Fire-and-forget refresh off the main thread; the stale (or
            // zero) value above is what this call returns.
            try {
                plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> http.fetchStat(playerName, name));
            } catch (Exception ignored) {
                // Plugin shutting down — next call retries the refresh.
            }
        }
        return cached != null ? cached : 0;
    }

    /** Rank (1-based) of a player's latest stat value; 0 when unknown or unranked. Cached like {@link #getStat}. */
    public static int getStatRank(Player player, String name) {
        if (plugin == null || player == null || name == null) return 0;
        var cache = plugin.getReadCache();
        return cache == null ? 0 : cache.statRank(player.getName(), name);
    }

    /** Total playtime in seconds (closed sessions plus the online one); 0 when unknown. Cached like {@link #getStat}. */
    public static long getPlaySeconds(Player player) {
        if (plugin == null || player == null) return 0;
        var cache = plugin.getReadCache();
        return cache == null ? 0 : cache.playSeconds(player.getName());
    }

    /** Session count; 0 when unknown. Cached like {@link #getStat}. */
    public static long getSessions(Player player) {
        if (plugin == null || player == null) return 0;
        var cache = plugin.getReadCache();
        return cache == null ? 0 : cache.sessions(player.getName());
    }
}
