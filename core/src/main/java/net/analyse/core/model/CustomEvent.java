package net.analyse.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class CustomEvent extends IngestEvent {
    @JsonProperty("event_name")
    public String eventName;

    @JsonProperty("value")
    public Double value;

    @JsonProperty("props")
    public Map<String, Object> props;

    public CustomEvent() {}

    public CustomEvent(Player player, String serverId, String eventName, Double value, Map<String, Object> props) {
        this.player = player;
        this.serverId = serverId;
        this.eventName = eventName;
        this.value = value;
        this.props = props;
    }
}
