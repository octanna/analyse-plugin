package net.analyse.core.read;

import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.model.ReadLeaderboard;
import net.analyse.core.model.ReadPlayer;
import net.analyse.core.util.Caches;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;

/**
 * Stale-while-revalidate cache in front of the Server Read API, for
 * PlaceholderAPI expansions and AnalyseAPI reads. Scoreboard code runs on
 * the main thread and calls placeholders constantly, so reads here never
 * block: they return the last snapshot (null/0 until the first fetch
 * lands) and refresh it on an injected executor when it goes stale.
 * Refreshes are single-flight per key and back off after a failure, so a
 * plan-gated (403) or unreachable API is polled at most every 30s per
 * player/stat instead of on every placeholder evaluation.
 */
public final class ReadCache {
    /** How long a snapshot stays fresh before the next read refreshes it. */
    public static final long TTL_MS = 60_000;
    /** Minimum gap between failed refresh attempts for the same key. */
    public static final long RETRY_BACKOFF_MS = 30_000;
    /** Leaderboards are always fetched whole (server cap) and sliced locally. */
    private static final int LEADERBOARD_FETCH_LIMIT = 100;
    /** Most snapshots kept per kind; the least recently fetched go first. */
    static final int MAX_ENTRIES = 1_000;

    private volatile IngestHttpClient http;
    private final Executor refresher;

    private final ConcurrentMap<String, Entry<ReadPlayer>> players = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Entry<ReadLeaderboard>> leaderboards = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> retryAfter = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    private static final class Entry<T> {
        final T value;
        final long fetchedAtMs;
        Entry(T value, long fetchedAtMs) {
            this.value = value;
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    public ReadCache(IngestHttpClient http, Executor refresher) {
        this.http = http;
        this.refresher = refresher;
    }

    /** Point the cache at a rebuilt client (config reload), keeping warm snapshots. */
    public void setClient(IngestHttpClient http) {
        this.http = http;
    }

    private static String key(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private boolean refreshDue(String flightKey, Entry<?> entry) {
        long now = System.currentTimeMillis();
        if (entry != null && now - entry.fetchedAtMs < TTL_MS) return false;
        Long backoff = retryAfter.get(flightKey);
        if (backoff != null && backoff > now) return false;
        return inFlight.add(flightKey);
    }

    private void backOff(String flightKey) {
        long now = System.currentTimeMillis();
        if (retryAfter.size() >= MAX_ENTRIES) retryAfter.values().removeIf(until -> until <= now);
        if (retryAfter.size() >= MAX_ENTRIES) retryAfter.clear();
        retryAfter.put(flightKey, now + RETRY_BACKOFF_MS);
    }

    /** Last player snapshot, or null until the first fetch lands. Triggers a refresh when stale. */
    public ReadPlayer player(String playerName) {
        if (playerName == null || playerName.isBlank()) return null;
        String k = key(playerName);
        Entry<ReadPlayer> entry = players.get(k);
        if (refreshDue("p:" + k, entry)) {
            String name = playerName;
            try {
                refresher.execute(() -> {
                    try {
                        ReadPlayer fresh = http == null ? null : http.fetchPlayer(name);
                        if (fresh != null) {
                            players.put(k, new Entry<>(fresh, System.currentTimeMillis()));
                            Caches.trim(players, MAX_ENTRIES, e -> e.fetchedAtMs);
                            retryAfter.remove("p:" + k);
                        } else {
                            backOff("p:" + k);
                        }
                    } finally {
                        inFlight.remove("p:" + k);
                    }
                });
            } catch (Exception e) {
                inFlight.remove("p:" + k);
            }
        }
        return entry == null ? null : entry.value;
    }

    /** Last leaderboard snapshot for a stat (case-insensitive), or null until fetched. */
    public ReadLeaderboard leaderboard(String statName) {
        if (statName == null || statName.isBlank()) return null;
        String k = key(statName);
        Entry<ReadLeaderboard> entry = leaderboards.get(k);
        if (refreshDue("l:" + k, entry)) {
            String stat = statName;
            try {
                refresher.execute(() -> {
                    try {
                        ReadLeaderboard fresh = http == null ? null : http.fetchLeaderboard(stat, LEADERBOARD_FETCH_LIMIT);
                        if (fresh != null) {
                            leaderboards.put(k, new Entry<>(fresh, System.currentTimeMillis()));
                            Caches.trim(leaderboards, MAX_ENTRIES, e -> e.fetchedAtMs);
                            retryAfter.remove("l:" + k);
                        } else {
                            backOff("l:" + k);
                        }
                    } finally {
                        inFlight.remove("l:" + k);
                    }
                });
            } catch (Exception e) {
                inFlight.remove("l:" + k);
            }
        }
        return entry == null ? null : entry.value;
    }

    /** Latest stat value for a player; 0 when unknown or not fetched yet. */
    public double statValue(String playerName, String statName) {
        ReadPlayer player = player(playerName);
        ReadPlayer.Statistic s = player == null ? null : player.stat(statName);
        return s == null ? 0 : s.value;
    }

    /** Rank (1-based) of a player's latest stat value; 0 when unknown/unranked. */
    public int statRank(String playerName, String statName) {
        ReadPlayer player = player(playerName);
        ReadPlayer.Statistic s = player == null ? null : player.stat(statName);
        return s == null ? 0 : s.rank;
    }

    /** Total playtime in seconds (closed sessions plus the open one); 0 when unknown. */
    public long playSeconds(String playerName) {
        ReadPlayer player = player(playerName);
        return player == null ? 0 : player.playSeconds;
    }

    /** Session count; 0 when unknown. */
    public long sessions(String playerName) {
        ReadPlayer player = player(playerName);
        return player == null ? 0 : player.sessions;
    }

    /** Leaderboard entry at a 1-based position, or null when unavailable/short. */
    public ReadLeaderboard.Entry leaderboardEntry(String statName, int position) {
        ReadLeaderboard board = leaderboard(statName);
        return board == null ? null : board.at(position);
    }

    /** "12h 34m" / "45m 12s" / "30s" — the dashboard's duration format. */
    public static String formatPlaytime(long seconds) {
        if (seconds <= 0) return "0s";
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        if (h > 0) return h + "h " + m + "m";
        if (m > 0) return m + "m " + s + "s";
        return s + "s";
    }

    /** Stat values are integers server-side; render those without a decimal tail. */
    public static String formatValue(double value) {
        if (value == Math.floor(value) && !Double.isInfinite(value)) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }
}
