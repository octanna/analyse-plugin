package net.analyse.core.model;

import net.analyse.core.json.Json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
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
        this.props = props == null ? null : copyMap(props, 0);
    }

    /*
     * A snapshot taken on the caller's thread: the flush thread reads it later,
     * while the caller may still be changing its own map.
     */
    private static Map<String, Object> copyMap(Map<?, ?> source, int depth) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : source.entrySet()) {
            String key = e.getKey() == null ? null : String.valueOf(e.getKey());
            out.put(key, copy(e.getValue(), depth + 1));
        }
        return out;
    }

    private static Object copy(Object v, int depth) {
        if (v == null || v instanceof String || v instanceof Boolean || v instanceof Integer
                || v instanceof Long || v instanceof Short || v instanceof Byte) return v;
        if (v instanceof Number n) return n.doubleValue();
        boolean nested = v instanceof Map<?, ?> || v instanceof Iterable<?> || v.getClass().isArray();
        if (!nested) return String.valueOf(v);
        if (depth >= 8) return List.of(); // also ends a map that contains itself
        if (v instanceof Map<?, ?> m) return copyMap(m, depth);
        Iterable<?> items = v instanceof Iterable<?> it ? it : v instanceof Object[] a ? Arrays.asList(a) : List.of();
        List<Object> out = new ArrayList<>();
        for (Object item : items) out.add(copy(item, depth + 1));
        return out;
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
