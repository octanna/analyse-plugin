package net.analyse.core.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import net.analyse.core.model.BatchEnvelope;
import net.analyse.core.model.ReadLeaderboard;
import net.analyse.core.model.ReadPlayer;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Outbound HTTPS client — never opens inbound ports.
 * Retries 5xx / network errors with exponential backoff, drops 4xx immediately.
 */
public class IngestHttpClient {
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private final OkHttpClient client;
    private final ObjectMapper mapper;
    private final Logger log;
    private final String endpoint;
    private final String apiKey;
    private final String pluginType;
    private final String pluginVersion;

    /** Custom events the server dropped from the last accepted batch (Free plan). Surfaced by /analyse status. */
    private volatile int droppedCustomEvents = 0;

    /** Short-lived read-API cache behind AnalyseAPI.getStat (player|stat → value + fetch time). */
    private final ConcurrentMap<String, CachedStat> statCache = new ConcurrentHashMap<>();

    private static final class CachedStat {
        final double value;
        final long fetchedAtMs;
        CachedStat(double value, long fetchedAtMs) {
            this.value = value;
            this.fetchedAtMs = fetchedAtMs;
        }
    }

    public IngestHttpClient(String endpoint, String apiKey, String pluginType, String pluginVersion, Logger log) {
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.pluginType = pluginType;
        this.pluginVersion = pluginVersion;
        this.log = log;
        this.client = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(10))
                .readTimeout(Duration.ofSeconds(15))
                .writeTimeout(Duration.ofSeconds(15))
                .retryOnConnectionFailure(true)
                .build();
        this.mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
    }

    /** Custom events dropped by the server in the most recent accepted batch (0 when none / plan allows them). */
    public int getDroppedCustomEvents() {
        return droppedCustomEvents;
    }

    /** Carry the dropped-events notice across a client rebuild (link/reload) until the next batch refreshes it. */
    public void copyDroppedFrom(IngestHttpClient other) {
        if (other != null) this.droppedCustomEvents = other.droppedCustomEvents;
    }

    public boolean send(BatchEnvelope envelope) {
        if (apiKey == null || apiKey.isBlank()) {
            log.warning("Analyse: api-key not set, so no data is sent. Get one at https://useanalyse.com/dashboard/settings");
            return false;
        }
        envelope.pluginType = pluginType;
        envelope.pluginVersion = pluginVersion;

        int attempt = 0;
        while (true) {
            try {
                byte[] body = mapper.writeValueAsBytes(envelope);
                Request req = new Request.Builder()
                        .url(endpoint)
                        .post(RequestBody.create(body, JSON))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("X-Analyse-Plugin", pluginType + "/" + pluginVersion)
                        .header("Content-Type", "application/json")
                        .build();

                try (Response resp = client.newCall(req).execute()) {
                    int code = resp.code();
                    if (code >= 200 && code < 300) {
                        noteDroppedFromBody(resp.body() != null ? resp.body().string() : "");
                        if (log.isLoggable(Level.FINE)) {
                            log.fine("Analyse: sent batch " + envelope.batchId + " (" + envelope.events.size() + " events) -> " + code);
                        }
                        return true;
                    }
                    if (code >= 400 && code < 500) {
                        // 4xx: drop — config error, not retryable
                        String msg = resp.peekBody(2048).string();
                        log.warning("Analyse: the server rejected the data (" + code + "). Check your api-key.");
                        log.fine("Analyse ingest rejected (" + code + ") batch " + envelope.batchId + ": " + msg);
                        return false;
                    }
                    // 5xx: retry with backoff
                    if (attempt >= 3) {
                        log.warning("Analyse: couldn't send data (" + code + "). Will try again.");
                        log.fine("Analyse ingest failed after retries (" + code + ") batch " + envelope.batchId);
                        return false;
                    }
                }
            } catch (IOException e) {
                if (attempt >= 3) {
                    log.warning("Analyse: couldn't reach useanalyse.com. Will try again.");
                    log.fine("Analyse ingest network error batch " + envelope.batchId + ": " + e.getMessage());
                    return false;
                }
                log.finer("Analyse ingest retry " + attempt + ": " + e.getMessage());
            }

            attempt++;
            try {
                Thread.sleep(Math.min(1000L * (1L << attempt), 15000L));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** Read dropped_custom_events off an accepted-batch response so /analyse status can surface the Pro gate. */
    private void noteDroppedFromBody(String body) {
        int dropped = 0;
        try {
            if (body != null && !body.isBlank()) {
                JsonNode node = mapper.readTree(body).path("dropped_custom_events");
                if (node.isNumber()) dropped = Math.max(0, node.asInt());
            }
        } catch (Exception ignored) {
            dropped = 0;
        }
        int previous = this.droppedCustomEvents;
        this.droppedCustomEvents = dropped;
        if (dropped > 0 && previous == 0) {
            log.warning("Analyse: " + dropped + " custom event(s) dropped. Custom events require a Pro plan. Run /analyse status for details.");
        }
    }

    // ── Server Read API (AnalyseAPI.getStat cache) ───────────────────────

    private static String statKey(String playerName, String statName) {
        return playerName.toLowerCase() + "|" + statName.toLowerCase();
    }

    /** Last fetched value, or null when this player+stat was never fetched. */
    public Double getCachedStat(String playerName, String statName) {
        CachedStat hit = statCache.get(statKey(playerName, statName));
        return hit == null ? null : hit.value;
    }

    /** True when nothing is cached yet or the cached value is older than the TTL. */
    public boolean isStatStale(String playerName, String statName, long ttlMs) {
        CachedStat hit = statCache.get(statKey(playerName, statName));
        return hit == null || System.currentTimeMillis() - hit.fetchedAtMs > ttlMs;
    }

    private String readApiUrl(String playerName) {
        String base = endpoint == null ? "" : endpoint.trim();
        String suffix = "/api/v1/ingest";
        if (base.endsWith(suffix)) base = base.substring(0, base.length() - suffix.length());
        else base = base.replaceAll("/+$", "");
        String encoded = URLEncoder.encode(playerName, StandardCharsets.UTF_8).replace("+", "%20");
        return base + "/api/v1/server/player/" + encoded;
    }

    /**
     * Blocking fetch of one stat's latest value from the Server Read API
     * (GET /api/v1/server/player/&lt;name&gt;, same key as ingest). Call off the
     * main thread. Unknown player/stat and plan-gated reads cache 0 for the
     * TTL window instead of refetching on every call.
     */
    public boolean fetchStat(String playerName, String statName) {
        if (apiKey == null || apiKey.isBlank() || endpoint == null || endpoint.isBlank()) return false;
        Request req = new Request.Builder()
                .url(readApiUrl(playerName))
                .get()
                .header("Authorization", "Bearer " + apiKey)
                .header("X-Analyse-Plugin", pluginType + "/" + pluginVersion)
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                int code = resp.code();
                if (code == 404 || code == 403) {
                    statCache.put(statKey(playerName, statName), new CachedStat(0, System.currentTimeMillis()));
                }
                return false;
            }
            String body = resp.body() != null ? resp.body().string() : "";
            JsonNode stats = mapper.readTree(body).path("player").path("statistics");
            double value = 0;
            if (stats.isArray()) {
                for (JsonNode entry : stats) {
                    if (statName.equalsIgnoreCase(entry.path("name").asText())) {
                        value = entry.path("value").asDouble();
                        break;
                    }
                }
            }
            statCache.put(statKey(playerName, statName), new CachedStat(value, System.currentTimeMillis()));
            return true;
        } catch (IOException e) {
            log.finer("Analyse getStat fetch failed for " + playerName + ": " + e.getMessage());
            return false;
        } catch (Exception e) {
            log.finer("Analyse getStat parse failed for " + playerName + ": " + e.getMessage());
            return false;
        }
    }

    // ── Whole-snapshot reads (ReadCache) ────────────────────────────────

    private String readApiBase() {
        String base = endpoint == null ? "" : endpoint.trim();
        String suffix = "/api/v1/ingest";
        if (base.endsWith(suffix)) base = base.substring(0, base.length() - suffix.length());
        else base = base.replaceAll("/+$", "");
        return base;
    }

    private String encodePath(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Blocking GET against the Server Read API; null on any failure (403 plan gate, 404, network). Call off the main thread. */
    private JsonNode readApiGet(String path) {
        if (apiKey == null || apiKey.isBlank() || endpoint == null || endpoint.isBlank()) return null;
        Request req = new Request.Builder()
                .url(readApiBase() + path)
                .get()
                .header("Authorization", "Bearer " + apiKey)
                .header("X-Analyse-Plugin", pluginType + "/" + pluginVersion)
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                if (log.isLoggable(Level.FINE)) {
                    log.fine("Analyse read API " + path + " -> " + resp.code());
                }
                return null;
            }
            String body = resp.body() != null ? resp.body().string() : "";
            return body.isBlank() ? null : mapper.readTree(body);
        } catch (Exception e) {
            log.finer("Analyse read API fetch failed for " + path + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Full player snapshot (sessions, playtime, every stat with its rank)
     * in one request. Blocking — call off the main thread (ReadCache does).
     * Also warms the legacy per-stat cache fetchStat/getCachedStat read.
     */
    public ReadPlayer fetchPlayer(String playerName) {
        JsonNode root = readApiGet("/api/v1/server/player/" + encodePath(playerName));
        if (root == null) return null;
        JsonNode node = root.path("player");
        if (node.isMissingNode() || node.isNull()) return null;
        ReadPlayer player = new ReadPlayer();
        player.name = textOrNull(node, "name");
        player.uuid = textOrNull(node, "uuid");
        player.country = textOrNull(node, "country");
        player.referrer = textOrNull(node, "referrer");
        player.sessions = node.path("sessions").asLong(0);
        player.playSeconds = node.path("playSeconds").asLong(0);
        JsonNode stats = node.path("statistics");
        if (stats.isArray()) {
            for (JsonNode entry : stats) {
                ReadPlayer.Statistic s = new ReadPlayer.Statistic();
                s.name = entry.path("name").asText(null);
                s.value = entry.path("value").asDouble(0);
                s.rank = entry.path("rank").asInt(0);
                if (s.name != null) {
                    player.statistics.add(s);
                    statCache.put(statKey(playerName, s.name), new CachedStat(s.value, System.currentTimeMillis()));
                }
            }
        }
        return player;
    }

    /** Full leaderboard for one stat (latest value per player, best first). Blocking; off the main thread only. */
    public ReadLeaderboard fetchLeaderboard(String statName, int limit) {
        JsonNode root = readApiGet("/api/v1/server/leaderboard/" + encodePath(statName) + "?limit=" + Math.max(1, Math.min(100, limit)));
        if (root == null) return null;
        ReadLeaderboard board = new ReadLeaderboard();
        board.stat = textOrNull(root, "stat");
        board.players = root.path("players").asInt(0);
        JsonNode rows = root.path("leaderboard");
        if (rows.isArray()) {
            for (JsonNode entry : rows) {
                ReadLeaderboard.Entry e = new ReadLeaderboard.Entry();
                e.rank = entry.path("rank").asInt(0);
                e.name = textOrNull(entry, "name");
                e.uuid = textOrNull(entry, "uuid");
                e.value = entry.path("value").asDouble(0);
                board.leaderboard.add(e);
            }
        }
        return board;
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText(null);
    }
}
