package com.useanalyse.core.http;

import com.useanalyse.core.json.Json;
import com.useanalyse.core.model.ReadLeaderboard;
import com.useanalyse.core.model.ReadPlayer;
import com.useanalyse.core.util.Caches;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Outbound HTTPS client: never opens inbound ports. One attempt per call:
 * retries and backoff belong to the caller ({@link com.useanalyse.core.Dispatcher}),
 * so a dead API can never park a thread in a sleep loop.
 *
 * <p>Every request that carries the API key checks {@link Endpoints#isSecure}
 * first, so a mistyped {@code http://} endpoint never sends the key in clear
 * text.</p>
 */
public class IngestHttpClient {
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /** Result of one ingest POST. */
    public enum Outcome {
        /** 2xx: the batch landed (or was a duplicate of one that did). */
        OK,
        /** Network error, timeout, 5xx, 408 or 429: try the same batch again later. */
        RETRY,
        /** Other 4xx (bad key, invalid batch): retrying cannot help, drop it. */
        REJECTED,
        /** The server could not read a gzip body (older API): resend uncompressed. */
        NO_GZIP
    }

    private final Transport transport;
    private final Logger log;
    private final String endpoint;
    /** The endpoint parsed once; null when the key must not be sent there. */
    private final URI endpointUri;
    private final String apiKey;

    /** Custom events the server dropped from the last accepted batch (Free plan). Surfaced by /analyse status. */
    private volatile int droppedCustomEvents = 0;
    /** Rejection warnings are logged once per client, not once per batch. */
    private volatile boolean warnedRejected;
    private volatile boolean keyRejected;
    private volatile boolean warnedInsecure;
    private volatile boolean warnedBadKey;

    /** Short-lived read-API cache behind AnalyseAPI.getStat (player|stat → value + fetch time). */
    private final ConcurrentMap<String, CachedStat> statCache = new ConcurrentHashMap<>();

    private record CachedStat(double value, long fetchedAtMs) {}

    static final int MAX_CACHED_STATS = 5_000;

    private void cacheStat(String key, CachedStat stat) {
        statCache.put(key, stat);
        Caches.trim(statCache, MAX_CACHED_STATS, CachedStat::fetchedAtMs);
    }

    public IngestHttpClient(Transport transport, String endpoint, String apiKey, Logger log) {
        this.transport = transport;
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.apiKey = apiKey;
        this.log = log;
        this.endpointUri = Endpoints.isSecure(this.endpoint) ? URI.create(this.endpoint) : null;
    }

    /** Custom events dropped by the server in the most recent accepted batch (0 when none / plan allows them). */
    public int getDroppedCustomEvents() {
        return droppedCustomEvents;
    }

    /** Carry the dropped-events notice across a client rebuild (link/reload) until the next batch refreshes it. */
    public void copyDroppedFrom(IngestHttpClient other) {
        if (other != null) this.droppedCustomEvents = other.droppedCustomEvents;
    }

    /** True while the last answer to a batch said the key is not accepted. */
    public boolean isKeyRejected() {
        return keyRejected;
    }

    public String endpoint() {
        return endpoint;
    }

    private boolean hasKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    /**
     * False (warned once) when the key holds a space or another character no
     * key has. The JDK would refuse it with an error that quotes the key.
     */
    private boolean keyUsable() {
        if (apiKey.chars().allMatch(c -> c > 0x20 && c < 0x7f)) return true;
        if (!warnedBadKey) {
            warnedBadKey = true;
            log.warning("The api-key contains a space or an invalid character, so nothing is sent. Copy it again from https://useanalyse.com/dashboard/settings");
        }
        return false;
    }

    /** True when a key-bearing request to {@code url} is allowed; warns once when it is not. */
    private boolean secure(String url) {
        if (Endpoints.isSecure(url)) return true;
        if (!warnedInsecure) {
            warnedInsecure = true;
            log.warning("The endpoint must start with https://, so nothing is sent. Check endpoint in config.yml.");
        }
        return false;
    }

    private HttpRequest.Builder request(URI uri) {
        return HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("User-Agent", transport.userAgent());
    }

    /**
     * One POST of an already-serialised batch. {@code gzip} says whether
     * {@code body} is gzip-compressed (sent with {@code Content-Encoding: gzip}).
     */
    public Outcome sendBatch(byte[] body, int length, boolean gzip, String batchId, int eventCount) {
        if (!hasKey()) {
            log.warning("No API key, so nothing is sent. Get one at https://useanalyse.com/dashboard/settings and run /analyse link <api-key>");
            return Outcome.REJECTED;
        }
        if (!keyUsable()) return Outcome.REJECTED;
        if (endpointUri == null) {
            secure(endpoint); // warns once
            return Outcome.REJECTED;
        }
        HttpRequest.Builder req = request(endpointUri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body, 0, length));
        if (gzip) req.header("Content-Encoding", "gzip");
        HttpResponse<String> resp;
        try {
            resp = transport.client().send(req.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            log.fine("Couldn't send data: " + e);
            return Outcome.RETRY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.RETRY;
        } catch (RuntimeException e) {
            // Closed transport during shutdown, or a malformed URL.
            log.fine("Couldn't send data: " + e);
            return Outcome.RETRY;
        }
        int code = resp.statusCode();
        if (code >= 200 && code < 300) {
            warnedRejected = false;
            keyRejected = false;
            noteDroppedFromBody(resp.body());
            if (log.isLoggable(Level.FINE)) {
                log.fine("Data sent (" + eventCount + " events).");
            }
            return Outcome.OK;
        }
        if (gzip && (code == 415 || (code == 400 && resp.body() != null && resp.body().contains("invalid json")))) {
            return Outcome.NO_GZIP;
        }
        if (code == 408 || code == 429 || code >= 500) {
            log.fine("The API answered " + code + ". Will try again.");
            return Outcome.RETRY;
        }
        keyRejected = code == 401 || code == 403;
        if (!warnedRejected) {
            warnedRejected = true;
            log.warning("Analyse rejected the data (" + code + "). " + (code == 401 || code == 403
                    ? "Check your api-key."
                    : "Set log-level to DEBUG in config.yml to see why."));
        }
        if (log.isLoggable(Level.FINE)) {
            // Remove the key before shortening, so no part of it is left at the cut.
            String msg = resp.body() == null ? "" : resp.body().replace(apiKey, "[api-key]");
            log.fine("Analyse rejected the data (" + code + "): " + (msg.length() > 2048 ? msg.substring(0, 2048) : msg));
        }
        return Outcome.REJECTED;
    }

    /** Read dropped_custom_events off an accepted-batch response so /analyse status can surface the Pro gate. */
    private void noteDroppedFromBody(String body) {
        int dropped = 0;
        if (body != null && body.contains("\"dropped_custom_events\"")) {
            try {
                dropped = (int) Math.max(0, Json.num(Json.parse(body), "dropped_custom_events", 0));
            } catch (RuntimeException ignored) {
                dropped = 0;
            }
        }
        int previous = this.droppedCustomEvents;
        this.droppedCustomEvents = dropped;
        if (dropped > 0 && previous == 0) {
            log.warning(dropped + " custom event(s) dropped. Custom events require a Pro plan. Run /analyse status for details.");
        }
    }

    // ── Server Read API (AnalyseAPI.getStat cache) ───────────────────────

    private static String statKey(String playerName, String statName) {
        return playerName.toLowerCase(java.util.Locale.ROOT) + "|" + statName.toLowerCase(java.util.Locale.ROOT);
    }

    /** Last fetched value, or null when this player+stat was never fetched. */
    public Double getCachedStat(String playerName, String statName) {
        CachedStat hit = statCache.get(statKey(playerName, statName));
        return hit == null ? null : hit.value();
    }

    /** True when nothing is cached yet or the cached value is older than the TTL. */
    public boolean isStatStale(String playerName, String statName, long ttlMs) {
        CachedStat hit = statCache.get(statKey(playerName, statName));
        return hit == null || System.currentTimeMillis() - hit.fetchedAtMs() > ttlMs;
    }

    private static String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** One read: the value, or null with the status and Retry-After (0 when absent) that say why. */
    public record Read<T>(int status, long retryAfterMs, T value) {
        /** Timed out, unreachable, or not sent because the key or endpoint can't be used. */
        public static final int NO_ANSWER = 0;

        <R> Read<R> with(R other) {
            return new Read<>(status, retryAfterMs, other);
        }
    }

    /** Retry-After in seconds, as our API sends it; 0 when absent or in the date form. */
    private static long retryAfterMs(HttpResponse<?> resp) {
        try {
            long seconds = Long.parseLong(resp.headers().firstValue("Retry-After").orElse("0").trim());
            return Math.max(0, Math.min(86_400, seconds)) * 1_000;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Blocking GET against the Server Read API; the value is null without a 2xx JSON body. Call off the main thread. */
    private Read<Object> readApiGet(String path) {
        Read<Object> unanswered = new Read<>(Read.NO_ANSWER, 0, null);
        if (!hasKey() || endpoint.isEmpty() || !keyUsable()) return unanswered;
        String url = Endpoints.base(endpoint) + path;
        if (!secure(url)) return unanswered;
        int code = Read.NO_ANSWER;
        try {
            HttpResponse<String> resp = transport.client().send(request(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
            code = resp.statusCode();
            if (code < 200 || code >= 300) {
                log.fine("Couldn't read stats: the API answered " + code + ".");
                return new Read<>(code, retryAfterMs(resp), null);
            }
            String body = resp.body();
            return new Read<>(code, 0, body == null || body.isBlank() ? null : Json.parse(body));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unanswered;
        } catch (Exception e) {
            log.fine("Couldn't read stats: " + e);
            return new Read<>(code, 0, null); // 2xx when only the body was unreadable
        }
    }

    /**
     * Blocking fetch of one stat's latest value from the Server Read API
     * (GET /api/v1/server/player/&lt;name&gt;, same key as ingest). Call off the
     * main thread. Unknown player/stat and plan-gated reads cache 0 for the
     * TTL window instead of refetching on every call.
     */
    public boolean fetchStat(String playerName, String statName) {
        Read<Object> r = readApiGet("/api/v1/server/player/" + encodePath(playerName));
        if (r.status() == 404 || r.status() == 403) {
            cacheStat(statKey(playerName, statName), new CachedStat(0, System.currentTimeMillis()));
            return false;
        }
        if (r.value() == null) return false;
        double value = 0;
        for (Object entry : Json.list(Json.path(r.value(), "player"), "statistics")) {
            if (statName.equalsIgnoreCase(Json.str(entry, "name"))) {
                value = Json.num(entry, "value", 0);
                break;
            }
        }
        cacheStat(statKey(playerName, statName), new CachedStat(value, System.currentTimeMillis()));
        return true;
    }

    // ── Whole-snapshot reads (ReadCache) ────────────────────────────────

    /**
     * Full player snapshot (sessions, playtime, every stat with its rank)
     * in one request. Blocking — call off the main thread (ReadCache does).
     * Also warms the legacy per-stat cache fetchStat/getCachedStat read.
     */
    public Read<ReadPlayer> fetchPlayer(String playerName) {
        Read<Object> r = readApiGet("/api/v1/server/player/" + encodePath(playerName));
        Object node = r.value() == null ? null : Json.path(r.value(), "player");
        if (node == null) return r.with(null);
        ReadPlayer player = readPlayer(node, null);
        long now = System.currentTimeMillis();
        for (ReadPlayer.Statistic s : player.statistics) {
            cacheStat(statKey(playerName, s.name), new CachedStat(s.value, now));
        }
        return r.with(player);
    }

    /** Longest rank list put in a URL; past it, every rank is asked for instead. */
    private static final int MAX_RANK_QUERY = 4_000;

    /**
     * Snapshots of up to 100 players in one request, by lower-cased name.
     * Players the server doesn't know are missing from the map. Only the
     * ranks of {@code rankStats} are fetched. Older servers answer 404 or
     * 405. Blocking; off the main thread only.
     *
     * @param rankStats lower-cased; must not change during the call
     */
    public Read<Map<String, ReadPlayer>> fetchPlayers(Collection<String> names, Set<String> rankStats) {
        StringBuilder query = new StringBuilder();
        for (String name : names) query.append(query.isEmpty() ? "?name=" : "&name=").append(encodePath(name));
        StringBuilder ranks = new StringBuilder();
        for (String stat : rankStats) ranks.append("&rank=").append(encodePath(stat));
        boolean all = ranks.length() > MAX_RANK_QUERY || rankStats.size() > 100;
        Read<Object> r = readApiGet("/api/v1/server/player" + query + (all ? "&ranks=all" : ranks));
        if (!(r.value() instanceof Map<?, ?> body) || !(body.get("players") instanceof List<?> list)) return r.with(null);
        Map<String, ReadPlayer> players = new HashMap<>();
        for (Object node : list) {
            ReadPlayer player = readPlayer(node, all ? null : rankStats);
            if (player.name != null) players.put(player.name.toLowerCase(Locale.ROOT), player);
        }
        return r.with(players);
    }

    /** @param rankStats the stats whose rank was asked for, lower-cased; null for all */
    private static ReadPlayer readPlayer(Object node, Set<String> rankStats) {
        ReadPlayer player = new ReadPlayer();
        player.name = Json.str(node, "name");
        player.uuid = Json.str(node, "uuid");
        player.country = Json.str(node, "country");
        player.referrer = Json.str(node, "referrer");
        player.sessions = (long) Json.num(node, "sessions", 0);
        player.playSeconds = (long) Json.num(node, "playSeconds", 0);
        for (Object entry : Json.list(node, "statistics")) {
            ReadPlayer.Statistic s = new ReadPlayer.Statistic();
            s.name = Json.str(entry, "name");
            s.value = Json.num(entry, "value", 0);
            s.rank = (int) Json.num(entry, "rank", 0);
            if (s.name == null) continue;
            s.rankKnown = rankStats == null || rankStats.contains(s.name.toLowerCase(Locale.ROOT));
            player.statistics.add(s);
        }
        return player;
    }

    /** Full leaderboard for one stat (latest value per player, best first). Blocking; off the main thread only. */
    public Read<ReadLeaderboard> fetchLeaderboard(String statName, int limit) {
        Read<Object> r = readApiGet("/api/v1/server/leaderboard/" + encodePath(statName) + "?limit=" + Math.max(1, Math.min(100, limit)));
        if (r.value() == null) return r.with(null);
        Object root = r.value();
        ReadLeaderboard board = new ReadLeaderboard();
        board.stat = Json.str(root, "stat");
        board.players = (int) Json.num(root, "players", 0);
        List<Object> rows = Json.list(root, "leaderboard");
        for (Object entry : rows) {
            ReadLeaderboard.Entry e = new ReadLeaderboard.Entry();
            e.rank = (int) Json.num(entry, "rank", 0);
            e.name = Json.str(entry, "name");
            e.uuid = Json.str(entry, "uuid");
            e.value = Json.num(entry, "value", 0);
            board.leaderboard.add(e);
        }
        return r.with(board);
    }
}
