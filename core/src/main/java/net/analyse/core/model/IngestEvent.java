package net.analyse.core.model;

import net.analyse.core.json.Json;
import net.analyse.core.util.SkinHash;

import java.net.InetAddress;
import java.time.Instant;
import java.util.Map;

/**
 * One event in a batch. Events are created on game threads, so creating
 * one does no formatting at all: timestamps stay a {@code long}, addresses
 * stay an {@link InetAddress}, and everything is turned into JSON on the
 * flush thread by {@link #writeJson}.
 */
public abstract class IngestEvent {
    /** Wall-clock time the event happened, epoch millis. */
    public long occurredAtMs = System.currentTimeMillis();

    public Player player;

    public Map<String, String> meta;

    /** Wire name of the event type ("player_join", ...). */
    protected abstract String type();

    /** Type-specific fields. */
    protected abstract void writeFields(Json.Obj o);

    /** Serialises the event. Absent fields are omitted, which the server treats like null. */
    public final void writeJson(StringBuilder sb) {
        Json.Obj o = new Json.Obj(sb);
        o.str("type", type());
        o.str("occurred_at", Instant.ofEpochMilli(occurredAtMs).toString());
        if (player != null) player.writeJson(o.raw("player"));
        if (meta != null && !meta.isEmpty()) o.any("meta", meta);
        writeFields(o);
        o.end();
    }

    public static final class Player {
        public String uuid;
        public String name;
        /** Plugin-side country, normally null: the server looks it up from the IP. */
        public String countryCode;
        /** Raw IP, sent only so the dashboard can look up the country. Never stored. */
        public String ip;
        /** Same as {@link #ip}, formatted lazily on the flush thread. Ignored when {@code ip} is set. */
        public InetAddress address;
        /** "java" or "bedrock" (Bedrock via Geyser/Floodgate); null from older plugins. */
        public String clientType;
        /** The profile's raw "textures" value, set on joins. Only the skin hash is sent, decoded on the flush thread. */
        public String textures;
        /** Java protocol number of the client (its game version). */
        public Integer protocolVersion;

        public Player() {}

        public Player(String uuid, String name) {
            this.uuid = uuid;
            this.name = name;
        }

        void writeJson(StringBuilder sb) {
            String ipText = ip != null ? ip : address != null ? address.getHostAddress() : null;
            new Json.Obj(sb)
                .str("uuid", uuid)
                .str("name", name)
                .str("country_code", countryCode)
                .str("ip", ipText)
                .str("client_type", clientType)
                .str("skin", SkinHash.of(textures))
                .num("protocol_version", protocolVersion == null ? null : protocolVersion.longValue())
                .end();
        }
    }
}
