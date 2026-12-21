package net.analyse.bungeecord;

import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.model.AnalyseConfig;
import net.analyse.core.model.BatchEnvelope;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.queue.EventQueue;
import net.analyse.core.update.UpdateChecker;
import net.analyse.core.util.BedrockDetector;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Analyse for BungeeCord proxies — mirrors the Velocity adapter: proxy-level
 * PostLogin/Disconnect sessions, heartbeat {@code online[]} for the whole
 * network, same ingest contract. If backends also run Analyse, give them
 * separate server ids and group under this proxy via parent_server_id.
 */
public class AnalyseBungeePlugin extends Plugin {
    private AnalyseConfig config;
    private EventQueue queue;
    private IngestHttpClient http;
    private BungeePlayerListener listener;
    private String serverId;
    private final Map<String, Instant> joinTimes = new ConcurrentHashMap<>();
    private String pluginType = "bungeecord";
    private String pluginVersion = "0.2.0";
    private UpdateChecker updateChecker;
    private Logger log;

    @Override
    public void onEnable() {
        log = getLogger();
        pluginVersion = getDescription().getVersion();
        try {
            Files.createDirectories(getDataFolder().toPath());
        } catch (IOException ignored) {
        }
        ensureDefaultConfig();
        serverId = resolveServerId();
        loadConfig();

        queue = new EventQueue(10000, config.getMaxBatchSize(), log);
        http = new IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log);

        if (!config.isConfigured()) {
            log.warning("Analyse: api-key not set. Get one at https://useanalyse.com/dashboard/settings");
        }

        listener = new BungeePlayerListener(this);
        getProxy().getPluginManager().registerListener(this, listener);
        getProxy().getPluginManager().registerCommand(this, new AnalyseCommand(this));

        // flush scheduler — BungeeCord scheduler
        getProxy().getScheduler().schedule(this, this::flush,
                config.getBatchIntervalSeconds(), config.getBatchIntervalSeconds(), TimeUnit.SECONDS);

        // update checker — GitHub Releases (async)
        updateChecker = new UpdateChecker(pluginVersion, log);
        if (config.isUpdateCheckEnabled()) {
            getProxy().getScheduler().schedule(this, () -> updateChecker.checkForUpdates(), 5, TimeUnit.SECONDS);
            getProxy().getScheduler().schedule(this, () -> {
                if (updateChecker.isStale(config.getUpdateCheckPeriodHours())) updateChecker.checkForUpdates();
            }, config.getUpdateCheckPeriodHours(), config.getUpdateCheckPeriodHours(), TimeUnit.HOURS);
        }

        log.info("Analyse enabled");
        log.fine("Analyse server-id=" + serverId);
    }

    @Override
    public void onDisable() {
        // Close open sessions so players don't stay "online" after a restart.
        if (listener != null && queue != null) {
            for (var p : getProxy().getPlayers()) listener.recordQuit(p);
        }
        // Final flush, capped at 3s so a slow endpoint can't stall shutdown.
        Thread last = new Thread(this::flush, "Analyse-Final-Flush");
        last.setDaemon(true);
        last.start();
        try { last.join(3000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        if (queue != null) log.info("Analyse BungeeCord disabled. Queue size: " + queue.size() + ", dropped: " + queue.droppedCount());
        else log.info("Analyse BungeeCord disabled.");
    }

    private volatile long lastFlushSoon = 0;
    private volatile String pendingBatchId;
    private volatile int pendingBatchSize = -1;

    /** Debounced immediate flush for joins/quits so players appear in <2s. */
    public void flushSoon() {
        long now = System.currentTimeMillis();
        if (now - lastFlushSoon < 1000) return;
        lastFlushSoon = now;
        getProxy().getScheduler().schedule(this, this::flush, 0L, TimeUnit.SECONDS);
    }

    public void flush() {
        if (config == null || !config.isConfigured()) {
            if (queue != null) queue.drain(10);
            return;
        }
        // Always send, even with no events: the online list is the heartbeat.
        var batch = queue.drain(0);
        String bid = (pendingBatchId != null && batch.size() == pendingBatchSize)
            ? pendingBatchId : UUID.randomUUID().toString();
        var env = new BatchEnvelope(bid, serverId, batch, pluginVersion, pluginType);
        env.online = new ArrayList<>(joinTimes.keySet());
        boolean ok = http.send(env);
        if (!ok) {
            pendingBatchId = bid;
            pendingBatchSize = batch.size();
            for (var e : batch) queue.offer(e);
        } else {
            pendingBatchId = null;
            pendingBatchSize = -1;
        }
    }

    private String resolveServerId() {
        try {
            var f = getDataFolder().toPath().resolve("server-id.txt");
            if (Files.exists(f)) {
                String v = Files.readString(f).trim();
                if (!v.isBlank()) return v;
            }
            String id = UUID.randomUUID().toString();
            Files.writeString(f, id);
            return id;
        } catch (IOException e) {
            return "bungeecord-default";
        }
    }

    private void loadConfig() {
        try {
            config = AnalyseConfigLoader.load(getDataFolder().toPath().resolve("config.yml"), log);
        } catch (IOException e) {
            log.warning("Could not load config.yml: " + e.getMessage());
            config = new AnalyseConfig();
        }
    }

    /** BungeeCord does not extract jar resources to the data folder — copy the default config once. */
    private void ensureDefaultConfig() {
        try {
            var f = getDataFolder().toPath().resolve("config.yml");
            if (Files.exists(f)) return;
            try (InputStream in = getResourceAsStream("config.yml")) {
                if (in != null) Files.copy(in, f);
            }
        } catch (IOException ignored) {
        }
    }

    /** Rewrites the {@code api-key:} line so {@code /analyse link} survives a restart. */
    void saveApiKey(String key) {
        try {
            var f = getDataFolder().toPath().resolve("config.yml");
            var lines = Files.exists(f) ? Files.readAllLines(f) : new ArrayList<String>();
            boolean done = false;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).startsWith("api-key:")) {
                    lines.set(i, "api-key: \"" + key + "\"");
                    done = true;
                    break;
                }
            }
            if (!done) lines.add(0, "api-key: \"" + key + "\"");
            Files.write(f, lines, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    public void reloadAnalyseConfig() {
        loadConfig();
        queue = new EventQueue(10000, config.getMaxBatchSize(), log);
        var oldHttp = http;
        http = new IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log);
        http.copyDroppedFrom(oldHttp);
    }

    IngestEvent.Player toPlayer(ProxiedPlayer p) {
        var pl = new IngestEvent.Player();
        pl.uuid = p.getUniqueId().toString();
        pl.name = p.getName();
        if (config.isSendIpForCountry() && p.getAddress() != null) {
            pl.ip = p.getAddress().getAddress().getHostAddress();
        }
        pl.clientType = BedrockDetector.clientType(p.getUniqueId(), p.getName(),
            () -> bungeePluginLoader("Geyser-BungeeCord", "Geyser"),
            () -> bungeePluginLoader("floodgate", "Floodgate"));
        return pl;
    }

    /** Classloader of another BungeeCord plugin (isolated loaders: our own cannot see Geyser/Floodgate classes). */
    private ClassLoader bungeePluginLoader(String... names) {
        for (String n : names) {
            var bp = getProxy().getPluginManager().getPlugin(n);
            if (bp != null) return bp.getClass().getClassLoader();
        }
        return null;
    }

    /** MiniMessage line → legacy chat, matching the other adapters' coloured output. */
    static void send(CommandSender sender, String miniMessage) {
        var component = MiniMessage.miniMessage().deserialize(miniMessage);
        String legacy = LegacyComponentSerializer.legacySection().serialize(component);
        sender.sendMessage(TextComponent.fromLegacyText(legacy));
    }

    public AnalyseConfig getAnalyseConfig() { return config; }
    public EventQueue getQueue() { return queue; }
    public IngestHttpClient getHttpClient() { return http; }
    public String getServerId() { return serverId; }
    public String getPluginType() { return pluginType; }
    public String getPluginVersion() { return pluginVersion; }
    public UpdateChecker getUpdateChecker() { return updateChecker; }
    public Map<String, Instant> joinTimes() { return joinTimes; }
}
