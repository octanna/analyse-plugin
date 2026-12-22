package net.analyse.core.model;

import net.analyse.core.json.Json;

import java.util.List;

public class BatchEnvelope {
    public String batchId;

    /** The plugin's own server-id.txt. Accepted by the server for compatibility, not trusted. */
    public String serverId;

    public List<IngestEvent> events;

    public String pluginVersion;

    public String pluginType;

    /**
     * UUIDs online at send time. Doubles as a heartbeat so the dashboard can
     * close stale sessions. Null means "unchanged, skip reconciliation": joins
     * and quits in the events already carry every change, so the full list
     * only needs to go out periodically (see Dispatcher).
     */
    public List<String> online;

    public BatchEnvelope() {}

    public BatchEnvelope(String batchId, String serverId, List<IngestEvent> events, String pluginVersion, String pluginType) {
        this.batchId = batchId;
        this.serverId = serverId;
        this.events = events;
        this.pluginVersion = pluginVersion;
        this.pluginType = pluginType;
    }

    public void writeJson(StringBuilder sb) {
        Json.Obj o = new Json.Obj(sb);
        o.str("batch_id", batchId);
        o.str("server_id", serverId == null ? "" : serverId);
        o.str("plugin_version", pluginVersion);
        o.str("plugin_type", pluginType);
        StringBuilder ev = o.raw("events");
        ev.append('[');
        if (events != null) {
            for (int i = 0; i < events.size(); i++) {
                if (i > 0) ev.append(',');
                events.get(i).writeJson(ev);
            }
        }
        ev.append(']');
        if (online != null) o.any("online", online);
        o.end();
    }
}
