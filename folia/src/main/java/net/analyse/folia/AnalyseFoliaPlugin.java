package net.analyse.folia;

import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.model.*;
import net.analyse.core.queue.EventQueue;
import net.analyse.core.util.BedrockDetector;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import net.analyse.core.update.UpdateChecker;

/**
 * Folia-aware Analyse plugin. Folia forbids global Bukkit scheduler —
 * we use a dedicated ScheduledExecutorService for network flushing so we never touch region threads.
 * Join/quit handlers are region-safe (only queue offers).
 */
public class AnalyseFoliaPlugin extends JavaPlugin {
    private static AnalyseFoliaPlugin INSTANCE;
    private AnalyseConfig config;
    private EventQueue queue;
    private IngestHttpClient http;
    private FoliaPlayerListener listener;
    private String serverId;
    private String pluginType = "folia";
    private String pluginVersion = "0.2.0";
    private Logger log;
    private Map<String, Instant> joinTimes = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;
    private UpdateChecker updateChecker;

    @Override
    public void onEnable() {
        INSTANCE = this;
        log = getLogger();
        saveDefaultConfig();
        pluginVersion = getPluginMeta().getVersion();
        serverId = resolveServerId();
        loadConfig();

        if (!config.isConfigured()) {
            log.warning("Analyse: api-key not set. Get one at https://useanalyse.com/dashboard/settings");
        }

        queue = new EventQueue(10000, config.getMaxBatchSize(), log);
        http = new IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log);

        listener = new FoliaPlayerListener(this);
        getServer().getPluginManager().registerEvents(listener, this);

        registerCommand("analyse", new AnalyseCommand(this));

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "Analyse-Folia-Flusher"));
        scheduler.scheduleAtFixedRate(this::flush, config.getBatchIntervalSeconds(), config.getBatchIntervalSeconds(), TimeUnit.SECONDS);

        // update checker — GitHub Releases
        updateChecker = new UpdateChecker(pluginVersion, log);
        if (config.isUpdateCheckEnabled()) {
            scheduler.schedule(() -> updateChecker.checkForUpdates(), 2, TimeUnit.SECONDS);
            scheduler.scheduleAtFixedRate(() -> {
                if (updateChecker.isStale(config.getUpdateCheckPeriodHours())) updateChecker.checkForUpdates();
            }, config.getUpdateCheckPeriodHours(), config.getUpdateCheckPeriodHours(), TimeUnit.HOURS);
        }

        log.info("Analyse enabled");
        log.fine("Analyse server-id=" + serverId);
    }

    @Override
    public void onDisable() {
        if (scheduler != null) scheduler.shutdownNow();
        // Folia disables plugins before kicking players, so their quit events never
        // reach us. Close everyone's session now so they don't stay "online".
        if (listener != null && queue != null) {
            for (var p : getServer().getOnlinePlayers()) listener.recordQuit(p);
        }
        // Final flush off the main thread, capped at 3s so a slow or unreachable
        // endpoint (retries back off up to 15s) can never stall server shutdown.
        Thread last = new Thread(this::flush, "Analyse-Final-Flush");
        last.setDaemon(true);
        last.start();
        try { last.join(3000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        log.info("Analyse Folia disabled");
        INSTANCE = null;
    }

    private volatile long lastFlushSoon = 0;
    private volatile String pendingBatchId;
    private volatile int pendingBatchSize = -1;
    public void flushSoon() {
        long now = System.currentTimeMillis();
        if (now - lastFlushSoon < 1000) return;
        lastFlushSoon = now;
        if (scheduler != null) scheduler.execute(this::flush);
    }

    public void flush() {
        try {
            if (!config.isConfigured()) { queue.drain(10); return; }
            // Always send, even with no events: the online list is the heartbeat.
            var batch = queue.drain(0);
            String bid = (pendingBatchId != null && batch.size() == pendingBatchSize)
                ? pendingBatchId : UUID.randomUUID().toString();
            var env = new BatchEnvelope(bid, serverId, batch, pluginVersion, pluginType);
            env.online = new java.util.ArrayList<>(joinTimes.keySet());
            boolean ok = http.send(env);
            if (!ok) {
                pendingBatchId = bid;
                pendingBatchSize = batch.size();
                for (var e : batch) queue.offer(e);
            } else {
                pendingBatchId = null;
                pendingBatchSize = -1;
            }
        } catch (Exception e) {
            log.warning("Analyse Folia flush failed: " + e.getMessage());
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
            Files.createDirectories(f.getParent());
            Files.writeString(f, id);
            return id;
        } catch (IOException e) {
            return "default";
        }
    }

    private void loadConfig() {
        try {
            var p = getDataFolder().toPath().resolve("config.yml");
            config = AnalyseConfigLoader.load(p, log);
        } catch (IOException e) {
            config = new AnalyseConfig();
        }
    }

    public void reloadConfig() {
        loadConfig();
        queue = new EventQueue(10000, config.getMaxBatchSize(), log);
        var oldHttp = http;
        http = new IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log);
        http.copyDroppedFrom(oldHttp);
    }

    public static AnalyseFoliaPlugin getInstance() { return INSTANCE; }
    public AnalyseConfig getAnalyseConfig() { return config; }
    public EventQueue getQueue() { return queue; }
    public IngestHttpClient getHttpClient() { return http; }
    public String getServerId() { return serverId; }
    public String getPluginVersion() { return pluginVersion; }
    public UpdateChecker getUpdateChecker() { return updateChecker; }
    public void reloadAnalyseConfig() { loadConfig(); queue = new net.analyse.core.queue.EventQueue(10000, config.getMaxBatchSize(), log); var oldHttp = http; http = new net.analyse.core.http.IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log); http.copyDroppedFrom(oldHttp); }

    public IngestEvent.Player toPlayer(org.bukkit.entity.Player p) {
        var pl = new IngestEvent.Player();
        pl.uuid = p.getUniqueId().toString();
        pl.name = p.getName();
        if (config.isSendIpForCountry() && p.getAddress() != null) {
            pl.ip = p.getAddress().getAddress().getHostAddress();
        }
        pl.clientType = BedrockDetector.clientType(p.getUniqueId(), p.getName(),
            () -> bukkitPluginLoader("Geyser-Spigot", "Geyser"),
            () -> bukkitPluginLoader("floodgate", "Floodgate"));
        return pl;
    }

    /** Classloader of another Bukkit plugin (isolated loaders: our own cannot see Geyser/Floodgate classes). */
    private ClassLoader bukkitPluginLoader(String... names) {
        for (String n : names) {
            var bp = getServer().getPluginManager().getPlugin(n);
            if (bp != null) return bp.getClass().getClassLoader();
        }
        return null;
    }

    public Map<String, Instant> joinTimes() { return joinTimes; }
}
