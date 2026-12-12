package net.analyse.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class StatEvent extends IngestEvent {
    @JsonProperty("stat_name")
    public String statName;

    @JsonProperty("value")
    public Double value;

    public StatEvent() {}

    public StatEvent(Player player, String serverId, String statName, double value) {
        this.player = player;
        this.serverId = serverId;
        this.statName = statName;
        this.value = value;
    }
}
