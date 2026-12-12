package net.analyse.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

import java.time.Instant;
import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
    @JsonSubTypes.Type(value = PlayerJoinEvent.class, name = "player_join"),
    @JsonSubTypes.Type(value = PlayerQuitEvent.class, name = "player_quit"),
    @JsonSubTypes.Type(value = StatEvent.class, name = "stat"),
    @JsonSubTypes.Type(value = CustomEvent.class, name = "custom_event")
})
public abstract class IngestEvent {
    @JsonProperty("occurred_at")
    public Instant occurredAt = Instant.now();

    @JsonProperty("player")
    public Player player;

    @JsonProperty("server_id")
    public String serverId;

    @JsonProperty("meta")
    public Map<String, String> meta;

    public static class Player {
        @JsonProperty("uuid")
        public String uuid;
        @JsonProperty("name")
        public String name;
        @JsonProperty("hashed_ip")
        public String hashedIp;
        @JsonProperty("country_code")
        public String countryCode;
        /** Raw IP, sent only so the dashboard can look up the country. Never stored. */
        @JsonProperty("ip")
        public String ip;
        /** "java" or "bedrock" (Bedrock via Geyser/Floodgate); null from older plugins. */
        @JsonProperty("client_type")
        public String clientType;
    }
}
