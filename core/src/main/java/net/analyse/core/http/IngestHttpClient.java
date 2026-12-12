package net.analyse.core.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import net.analyse.core.model.BatchEnvelope;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.time.Duration;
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

    public boolean send(BatchEnvelope envelope) {
        if (apiKey == null || apiKey.isBlank()) {
            log.warning("Analyse: no api-key set — events queued but not sent. Get one at https://analyse.mechobliterate.com/dashboard/settings");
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
                        if (log.isLoggable(Level.FINE)) {
                            log.fine("Analyse: sent batch " + envelope.batchId + " (" + envelope.events.size() + " events) -> " + code);
                        }
                        return true;
                    }
                    if (code >= 400 && code < 500) {
                        // 4xx: drop — config error, not retryable
                        String msg = resp.peekBody(2048).string();
                        log.warning("Analyse ingest rejected (" + code + ") batch " + envelope.batchId + ": " + msg);
                        return false;
                    }
                    // 5xx: retry with backoff
                    if (attempt >= 3) {
                        log.warning("Analyse ingest failed after retries (" + code + ") batch " + envelope.batchId);
                        return false;
                    }
                }
            } catch (IOException e) {
                if (attempt >= 3) {
                    log.warning("Analyse ingest network error batch " + envelope.batchId + ": " + e.getMessage());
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
}
