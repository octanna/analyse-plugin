package net.analyse.core.model;

import net.analyse.core.json.Json;

import java.util.Map;

public class CustomEvent extends IngestEvent {
    public String eventName;

    public Double value;

    public Map<String, Object> props;

    public CustomEvent() {}

    public CustomEvent(Player player, String eventName, Double value, Map<String, Object> props) {
        this.player = player;
        this.eventName = eventName;
        this.value = value;
        this.props = props;
    }

    @Override
    protected String type() {
        return "custom_event";
    }

    @Override
    protected void writeFields(Json.Obj o) {
        o.str("event_name", eventName);
        o.num("value", value);
        if (props != null && !props.isEmpty()) o.any("props", props);
    }
}
