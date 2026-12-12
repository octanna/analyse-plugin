package net.analyse.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class PlayerJoinEvent extends IngestEvent {
    @JsonProperty("referrer")
    public String referrer;

    @JsonProperty("is_new")
    public Boolean isNew;

    public PlayerJoinEvent() {}

    public PlayerJoinEvent(Player player, String serverId, String referrer, Boolean isNew) {
        this.player = player;
        this.serverId = serverId;
        this.referrer = referrer;
        this.isNew = isNew;
    }
}
