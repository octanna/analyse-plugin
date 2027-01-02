package com.useanalyse.core.read;

import com.useanalyse.core.http.IngestHttpClient;
import com.useanalyse.core.http.IngestHttpClient.Read;
import com.useanalyse.core.model.ReadLeaderboard;
import com.useanalyse.core.model.ReadPlayer;
import com.useanalyse.core.util.Caches;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * Stale-while-revalidate cache in front of the Server Read API, for
 * PlaceholderAPI expansions and AnalyseAPI reads. Scoreboard code runs on
 * the main thread and calls placeholders constantly, so reads here never
 * block: they return the last snapshot (null/0 until the first fetch
 * lands) and refresh it on an injected executor when it goes stale.
 * Stale keys wait in line, each at most once, for at most two workers.
 * Players are fetched up to 100 at a time, or one by one on a server too
 * old for that. A failure every key would share (bad key, plan, rate limit,
 * no answer) pauses all reads; an unknown player or stat backs off alone.
 */
public final class ReadCache {
    /** How long a snapshot stays fresh before the next read refreshes it. */
    public static final long TTL_MS = 60_000;
    /** Minimum gap between failed refresh attempts for the same key. */
    public static final long RETRY_BACKOFF_MS = 30_000;
    /** Leaderboards are always fetched whole (server cap) and sliced locally. */
    private static final int LEADERBOARD_FETCH_LIMIT = 100;
    /** Most snapshots kept per kind; the least recently fetched go first. */
    static final int MAX_PLAYERS = 5_000;
    static final int MAX_LEADERBOARDS = 1_000;
    /** Pause after a 401 or 403: only a new key or plan fixes those. */
    static final long REFUSED_PAUSE_MS = 60_000;
    /** Longest Retry-After we follow, so one odd header can't stop reads for hours. */
    static final long MAX_PAUSE_MS = 300_000;
    /** Pause after any other 5xx: long enough for an outage, short enough when one player's data is the cause. */
    static final long ERROR_PAUSE_MS = 5_000;
    /** Pause when the worker pool takes no more work. */
    static final long BUSY_PAUSE_MS = 1_000;
    private static final int MAX_WORKERS = 2;
    /** Most players in one request (the server's limit). */
    static final int BATCH = 100;
    /** Batches that time out are halved, down to this. */
    static final int MIN_BATCH = 10;
    /**
     * A player this old rides along with the next batch but doesn't start one.
     * Without it, players who joined at different times would each go stale,
     * and be fetched, on their own.
     */
    static final long RIDE_ALONG_MS = TTL_MS / 2;
    /** How long to use smaller batches, or none, after the server couldn't answer one. */
    static final long NO_BATCH_MS = 600_000;

    private volatile IngestHttpClient http;
    private final Executor refresher;
    private final LongSupplier clock;
    /** No read starts before this, on {@link #clock}. */
    private volatile long pausedUntil = Long.MIN_VALUE;
    /** Stale keys in the order they were asked for. Every key here is also in inFlight. */
    private final Queue<Refresh> waiting = new ConcurrentLinkedQueue<>();
    private final AtomicInteger workers = new AtomicInteger();
    /** Players are fetched one by one until this, on {@link #clock}. */
    private volatile long singlesUntil = Long.MIN_VALUE;
    /** Batches hold at most {@link #smallBatch} players until this, on {@link #clock}. */
    private volatile long smallUntil = Long.MIN_VALUE;
    private volatile int smallBatch = BATCH;
    /** Stats (lower-cased) whose rank was ever read: the only ranks worth asking for. */
    private final Set<String> rankStats = ConcurrentHashMap.newKeySet();

    private final ConcurrentMap<String, Entry<ReadPlayer>> players = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Entry<ReadLeaderboard>> leaderboards = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> retryAfter = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    private record Refresh(String flightKey, String key, String name, boolean isPlayer) {}

    private static final class Entry<T> {
        final T value;
        final long fetchedAtMs;
        /** Already waiting to ride along, so the next reads needn't check again. */
        volatile boolean inLine;
        Entry(T value, long fetchedAtMs) {
            this.value = value;
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    public ReadCache(IngestHttpClient http, Executor refresher) {
        this(http, refresher, () -> System.nanoTime() / 1_000_000);
    }

    /** @param clock monotonic milliseconds; swappable in tests */
    ReadCache(IngestHttpClient http, Executor refresher, LongSupplier clock) {
        this.http = http;
        this.refresher = refresher;
        this.clock = clock;
    }

    /**
     * Point the cache at a rebuilt client (new key or config reload), keeping
     * warm snapshots. Reads start again at once: failures under the old
     * settings say nothing about the new ones.
     */
    public synchronized void setClient(IngestHttpClient http) {
        this.http = http;
        retryAfter.clear();
        pausedUntil = Long.MIN_VALUE;
        singlesUntil = Long.MIN_VALUE;
        smallUntil = Long.MIN_VALUE;
    }

    private static String key(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }

    private boolean paused() {
        return clock.getAsLong() < pausedUntil;
    }

    private boolean batching(long now) {
        return now >= singlesUntil;
    }

    private int batchSize(long now) {
        return now >= smallUntil ? BATCH : smallBatch;
    }

    /** Puts a stale key in line. Any thread; never blocks, never throws. */
    private void refreshIfStale(boolean isPlayer, String key, String name, Entry<?> entry) {
        long now = clock.getAsLong();
        if (now < pausedUntil) return;
        long age = entry == null ? TTL_MS : now - entry.fetchedAtMs;
        if (age >= TTL_MS) enqueue(isPlayer, key, name, now, true);
        else if (isPlayer && age >= RIDE_ALONG_MS && !entry.inLine && batching(now)) {
            entry.inLine = true;
            enqueue(true, key, name, now, false);
        }
    }

    private void enqueue(boolean isPlayer, String key, String name, long now, boolean start) {
        String flightKey = (isPlayer ? "p:" : "l:") + key;
        Long backoff = retryAfter.get(flightKey);
        if (backoff != null && backoff > now) return;
        if (inFlight.size() < MAX_PLAYERS && inFlight.add(flightKey)) {
            waiting.add(new Refresh(flightKey, key, name, isPlayer));
        }
        if (start) startWorker();
    }

    private void startWorker() {
        int n = workers.get();
        if (n < MAX_WORKERS && !waiting.isEmpty() && workers.compareAndSet(n, n + 1)) submitWorker();
    }

    private void submitWorker() {
        try {
            refresher.execute(this::work);
        } catch (RejectedExecutionException e) {
            // Pool full or shutting down. Waiting keys keep their place.
            workers.decrementAndGet();
            pauseFor(BUSY_PAUSE_MS);
        }
    }

    /**
     * One batch of players or one single refresh, then back to the end of the
     * pool's queue so other work (update checks) gets a turn.
     */
    private void work() {
        List<Refresh> players = new ArrayList<>();
        Refresh single = null;
        long now = clock.getAsLong();
        int max = batchSize(now);
        while (single == null && players.size() < max && now >= pausedUntil) {
            Refresh r = waiting.poll();
            if (r == null) break;
            if (r.isPlayer && batching(now)) players.add(r);
            else single = r;
        }
        if (players.isEmpty() && single == null) {
            workers.decrementAndGet();
            // A key may have arrived after the poll, while this worker still counted as busy.
            if (!paused()) startWorker();
            return;
        }
        if (!players.isEmpty()) run(players, () -> refreshBatch(players));
        if (single != null) {
            Refresh r = single;
            if (paused()) waiting.add(r);
            else run(List.of(r), () -> refresh(r));
        }
        submitWorker();
    }

    private void run(List<Refresh> refreshes, Runnable fetch) {
        try {
            fetch.run();
        } catch (RuntimeException e) {
            for (Refresh r : refreshes) backOff(r.flightKey);
        } finally {
            for (Refresh r : refreshes) inFlight.remove(r.flightKey);
        }
    }

    /** Leaves in {@code batch} what is done with; the rest is back in line. */
    private void refreshBatch(List<Refresh> batch) {
        IngestHttpClient client = http;
        Read<Map<String, ReadPlayer>> read = client == null ? null
                : client.fetchPlayers(batch.stream().map(Refresh::key).toList(), Set.copyOf(rankStats));
        if (read != null && read.value() != null) {
            for (Refresh r : batch) {
                ReadPlayer player = read.value().get(r.key);
                store(players, r.key, player, MAX_PLAYERS);
                if (player == null) backOff(r.flightKey);
                else retryAfter.remove(r.flightKey);
            }
            return;
        }
        synchronized (this) {
            if (client != http) return; // an answer to the old key
            long pause = client == null ? RETRY_BACKOFF_MS : pauseMs(read.status(), read.retryAfterMs());
            if (pause > 0) pauseFor(pause);
            if (read != null && timedOut(read.status())) {
                long now = clock.getAsLong();
                smallBatch = Math.max(MIN_BATCH, batchSize(now) / 2);
                smallUntil = now + NO_BATCH_MS;
            }
            // Not a failure single lookups would share: an older server (404 or 405), or trouble with batches only.
            if (pause == 0 || pause == ERROR_PAUSE_MS) singlesUntil = clock.getAsLong() + NO_BATCH_MS;
        }
        // Back in line for single lookups. After a pause the next reads do that.
        if (!paused()) {
            for (Refresh r : batch) waiting.add(r);
            batch.clear();
        }
    }

    private void refresh(Refresh r) {
        IngestHttpClient client = http;
        if (client == null) {
            backOff(r.flightKey);
            return;
        }
        Read<?> read;
        if (r.isPlayer) {
            Read<ReadPlayer> got = client.fetchPlayer(r.name);
            store(players, r.key, got.value(), MAX_PLAYERS);
            read = got;
        } else {
            Read<ReadLeaderboard> got = client.fetchLeaderboard(r.name, LEADERBOARD_FETCH_LIMIT);
            store(leaderboards, r.key, got.value(), MAX_LEADERBOARDS);
            read = got;
        }
        if (read.value() != null) {
            retryAfter.remove(r.flightKey);
            return;
        }
        long pause = pauseMs(read.status(), read.retryAfterMs());
        synchronized (this) {
            if (client != http) return; // an answer to the old key
            if (pause > 0) pauseFor(pause);
            if (pause == 0 || pause == ERROR_PAUSE_MS) backOff(r.flightKey);
        }
    }

    private <T> void store(ConcurrentMap<String, Entry<T>> snapshots, String key, T value, int max) {
        if (value == null) return;
        snapshots.put(key, new Entry<>(value, clock.getAsLong()));
        Caches.trim(snapshots, max, e -> e.fetchedAtMs);
    }

    /** The server may have been too slow for the size of the request. */
    private static boolean timedOut(int status) {
        return status == Read.NO_ANSWER || status == 408 || status == 504;
    }

    /** How long a failed read stops every read; 0 when the failure is about its own key only. */
    static long pauseMs(int status, long retryAfterMs) {
        return switch (status) {
            case 401, 403 -> REFUSED_PAUSE_MS;
            case Read.NO_ANSWER, 408, 429, 502, 503, 504 ->
                    retryAfterMs > 0 ? Math.min(retryAfterMs, MAX_PAUSE_MS) : RETRY_BACKOFF_MS;
            default -> status >= 500 ? ERROR_PAUSE_MS : 0;
        };
    }

    /** Never shortens a running pause: two workers can fail for different reasons. */
    private synchronized void pauseFor(long ms) {
        pausedUntil = Math.max(pausedUntil, clock.getAsLong() + ms);
    }

    private void backOff(String flightKey) {
        long now = clock.getAsLong();
        if (retryAfter.size() >= MAX_PLAYERS) retryAfter.values().removeIf(until -> until <= now);
        if (retryAfter.size() >= MAX_PLAYERS) retryAfter.clear();
        retryAfter.put(flightKey, now + RETRY_BACKOFF_MS);
    }

    /** Last player snapshot, or null until the first fetch lands. Triggers a refresh when stale. */
    public ReadPlayer player(String playerName) {
        if (playerName == null || playerName.isBlank()) return null;
        String k = key(playerName);
        Entry<ReadPlayer> entry = players.get(k);
        refreshIfStale(true, k, playerName, entry);
        return entry == null ? null : entry.value;
    }

    /** Last leaderboard snapshot for a stat (case-insensitive), or null until fetched. */
    public ReadLeaderboard leaderboard(String statName) {
        if (statName == null || statName.isBlank()) return null;
        String k = key(statName);
        Entry<ReadLeaderboard> entry = leaderboards.get(k);
        refreshIfStale(false, k, statName, entry);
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
        // Before the read, so a first lookup already asks for it.
        if (statName != null && !rankStats.contains(key(statName))) rankStats.add(key(statName));
        ReadPlayer player = player(playerName);
        ReadPlayer.Statistic s = player == null ? null : player.stat(statName);
        if (s == null) return 0;
        // Fetched before anyone asked for this rank: get it now, not when the snapshot goes stale.
        if (!s.rankKnown && !paused()) {
            rankStats.add(key(s.name));
            enqueue(true, key(playerName), playerName, clock.getAsLong(), true);
        }
        return s.rank;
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
