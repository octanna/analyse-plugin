package net.analyse.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class PlayerQuitEvent extends IngestEvent {
    @JsonProperty("session_seconds")
    public Long sessionSeconds;

    @JsonProperty("reason")
    public String reason;

    public PlayerQuitEvent() {}

    public PlayerQuitEvent(Player player, String serverId, Long sessionSeconds, String reason) {
        this.player = player;
        this.serverId = serverId;
        this.sessionSeconds = sessionSeconds;
        this.reason = reason;
    }
}
