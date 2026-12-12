package net.analyse.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public class BatchEnvelope {
    @JsonProperty("batch_id")
    public String batchId;

    @JsonProperty("server_id")
    public String serverId;

    @JsonProperty("events")
    public List<IngestEvent> events;

    @JsonProperty("plugin_version")
    public String pluginVersion;

    @JsonProperty("plugin_type")
    public String pluginType;

    /** UUIDs online at send time. Doubles as a heartbeat so the dashboard can close stale sessions. */
    @JsonProperty("online")
    public List<String> online;

    public BatchEnvelope() {}

    public BatchEnvelope(String batchId, String serverId, List<IngestEvent> events, String pluginVersion, String pluginType) {
        this.batchId = batchId;
        this.serverId = serverId;
        this.events = events;
        this.pluginVersion = pluginVersion;
        this.pluginType = pluginType;
    }
}
