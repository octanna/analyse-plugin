package net.analyse.paper;

import net.analyse.core.model.CustomEvent;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.model.StatEvent;
import org.bukkit.entity.Player;

import java.util.Map;

/**
 * Public API for other plugins / console to fire custom stats.
 * Example from another plugin:
 *   AnalyseAPI.trackStat(player, "Gems", 63);
 *
 * Every method is safe on the main thread: tracking only queues the event,
 * and reads come from a cache refreshed in the background.
 */
public final class AnalyseAPI {
    private AnalyseAPI() {}

    public static void trackStat(Player player, String statName, double value) {
        var p = AnalysePaperPlugin.ready();
        if (p == null || player == null) return;
        p.offer(new StatEvent(p.toPlayer(player), statName, value));
    }

    public static void trackStat(String playerName, String uuid, String statName, double value) {
        var p = AnalysePaperPlugin.ready();
        if (p == null) return;
        p.offer(new StatEvent(new IngestEvent.Player(uuid, playerName), statName, value));
    }

    public static void trackCustomEvent(Player player, String eventName, Double value) {
        trackCustomEvent(player, eventName, value, null);
    }

    public static void trackCustomEvent(Player player, String eventName, Double value, Map<String, Object> props) {
        var p = AnalysePaperPlugin.ready();
        if (p == null || player == null) return;
        p.offer(new CustomEvent(p.toPlayer(player), eventName, value, props));
        p.flushSoon();
    }

    public static void trackCustomEvent(String playerName, String uuid, String eventName, Double value, Map<String, Object> props) {
        var p = AnalysePaperPlugin.ready();
        if (p == null) return;
        p.offer(new CustomEvent(new IngestEvent.Player(uuid, playerName), eventName, value, props));
        p.flushSoon();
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
        var p = AnalysePaperPlugin.ready();
        if (p == null || player == null || name == null) return 0;
        var cache = p.getReadCache();
        if (cache != null) return cache.statValue(player.getName(), name);
        var http = p.getHttpClient();
        if (http == null) return 0;
        String playerName = player.getName();
        Double cached = http.getCachedStat(playerName, name);
        if (http.isStatStale(playerName, name, STAT_CACHE_TTL_MS)) {
            // Fire-and-forget refresh on the worker pool; the stale (or
            // zero) value above is what this call returns.
            try {
                p.getDispatcher().worker().execute(() -> http.fetchStat(playerName, name));
            } catch (Exception ignored) {
                // Worker busy or plugin shutting down: the next call retries.
            }
        }
        return cached != null ? cached : 0;
    }

    /** Rank (1-based) of a player's latest stat value; 0 when unknown or unranked. Cached like {@link #getStat}. */
    public static int getStatRank(Player player, String name) {
        var p = AnalysePaperPlugin.ready();
        if (p == null || player == null || name == null) return 0;
        var cache = p.getReadCache();
        return cache == null ? 0 : cache.statRank(player.getName(), name);
    }

    /** Total playtime in seconds (closed sessions plus the online one); 0 when unknown. Cached like {@link #getStat}. */
    public static long getPlaySeconds(Player player) {
        var p = AnalysePaperPlugin.ready();
        if (p == null || player == null) return 0;
        var cache = p.getReadCache();
        return cache == null ? 0 : cache.playSeconds(player.getName());
    }

    /** Session count; 0 when unknown. Cached like {@link #getStat}. */
    public static long getSessions(Player player) {
        var p = AnalysePaperPlugin.ready();
        if (p == null || player == null) return 0;
        var cache = p.getReadCache();
        return cache == null ? 0 : cache.sessions(player.getName());
    }
}
