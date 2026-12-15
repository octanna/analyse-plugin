package net.analyse.paper;

import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.model.*;
import net.analyse.core.queue.EventQueue;
import net.analyse.core.read.ReadCache;
import net.analyse.core.util.BedrockDetector;
import net.analyse.paper.command.AnalyseCommand;
import net.analyse.paper.listener.PlayerListener;
import net.analyse.paper.placeholder.AnalyseExpansion;
import org.bukkit.event.EventPriority;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.UUID;
import java.util.logging.Logger;
import net.analyse.core.update.UpdateChecker;

public class AnalysePaperPlugin extends JavaPlugin {
    private static AnalysePaperPlugin INSTANCE;
    private AnalyseConfig config;
    private net.analyse.paper.listener.PlayerListener listener;
    private EventQueue queue;
    private IngestHttpClient http;
    private ReadCache readCache;
    private String serverId;
    private String pluginType = "paper";
    private String pluginVersion = "0.2.0";
    private final Logger log = getLogger();
    private UpdateChecker updateChecker;

    @Override
    public void onEnable() {
        INSTANCE = this;
        saveDefaultConfig();

        this.serverId = resolveServerId();
        loadConfig();

        if (!config.isConfigured()) {
            log.warning("Analyse: api-key not set. Get one at https://analyse.mechobliterate.com/dashboard/settings and put it in config.yml");
            log.warning("Analyse: events will be queued locally until configured. No data is sent until you set a key.");
        }

        queue = new EventQueue(10000, config.getMaxBatchSize(), log);
        http = new IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log);
        // Server Read API cache for AnalyseAPI + PlaceholderAPI. Refreshes run
        // as async Bukkit tasks; reads never block the main thread.
        readCache = new ReadCache(http, task -> {
            try {
                getServer().getScheduler().runTaskAsynchronously(this, task);
            } catch (Exception ignored) {
                // Shutting down — the next placeholder call retries.
            }
        });
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                new AnalyseExpansion(readCache, pluginVersion).register();
                log.info("Analyse: PlaceholderAPI expansion registered (%analyse_...%).");
            } catch (Exception e) {
                log.warning("Analyse: could not register the PlaceholderAPI expansion: " + e.getMessage());
            }
        }

        // listener
        listener = new PlayerListener(this);
        getServer().getPluginManager().registerEvents(listener, this);

        // command — Paper requires JavaPlugin#registerCommand (no YAML)
        registerCommand("analyse", new AnalyseCommand(this));

        // expose public API
        AnalyseAPI.init(this);

        // batch flush task — async so we never block main thread
        long ticks = config.getBatchIntervalSeconds() * 20L;
        getServer().getScheduler().runTaskTimerAsynchronously(this, this::flush, ticks, ticks);

        // update checker — GitHub Releases (async)
        updateChecker = new UpdateChecker(pluginVersion, log);
        if (config.isUpdateCheckEnabled()) {
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                updateChecker.checkForUpdates();
            });
            long periodTicks = Math.max(1, config.getUpdateCheckPeriodHours()) * 20L * 60 * 60;
            getServer().getScheduler().runTaskTimerAsynchronously(this, () -> {
                if (updateChecker.isStale(config.getUpdateCheckPeriodHours())) {
                    updateChecker.checkForUpdates();
                }
            }, periodTicks, periodTicks);
        }

        log.info("Analyse enabled (server-id=" + serverId + ", endpoint=" + config.getEndpoint() + ")");
    }

    @Override
    public void onDisable() {
        // Players still online at shutdown may not get a quit event before we're
        // disabled; close their sessions so they don't stay "online".
        if (listener != null && queue != null) {
            for (var p : getServer().getOnlinePlayers()) listener.recordQuit(p);
        }
        // Final flush off the main thread, capped at 3s so a slow endpoint can't stall shutdown.
        Thread last = new Thread(this::flush, "Analyse-Final-Flush");
        last.setDaemon(true);
        last.start();
        try { last.join(3000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        log.info("Analyse disabled. Queue size: " + queue.size() + ", dropped: " + queue.droppedCount());
        INSTANCE = null;
    }

    public UpdateChecker getUpdateChecker() { return updateChecker; }

    /** Debounced immediate flush for joins/quits so players appear in <2s. */
    private volatile long lastFlushSoon = 0;
    private volatile String pendingBatchId;
    private volatile int pendingBatchSize = -1;
    public void flushSoon() {
        long now = System.currentTimeMillis();
        if (now - lastFlushSoon < 1000) return;
        lastFlushSoon = now;
        getServer().getScheduler().runTaskAsynchronously(this, this::flush);
    }

    public void flush() {
        if (!config.isConfigured()) {
            // drain but drop to avoid unbounded memory; keep last batch for visibility
            queue.drain(10);
            return;
        }
        // Always send, even with no events: the online list is the heartbeat.
        java.util.List<IngestEvent> batch = queue.drain(0);
        // Reuse the batch id when retrying exactly the requeued events so
        // server-side idempotency can dedupe an ambiguous retry; a batch
        // with newer events gets a fresh id.
        String batchId = (pendingBatchId != null && batch.size() == pendingBatchSize)
            ? pendingBatchId : UUID.randomUUID().toString();
        BatchEnvelope env = new BatchEnvelope(batchId, serverId, batch, pluginVersion, pluginType);
        if (listener != null) env.online = new java.util.ArrayList<>(listener.onlineUuids());
        boolean ok = http.send(env);
        if (!ok) {
            pendingBatchId = batchId;
            pendingBatchSize = batch.size();
            if (log.isLoggable(java.util.logging.Level.FINE)) {
                log.fine("Analyse: batch " + batchId + " send failed, requeueing " + batch.size());
            }
            // requeue best-effort if we have space
            for (IngestEvent e : batch) queue.offer(e);
        } else {
            pendingBatchId = null;
            pendingBatchSize = -1;
        }
    }

    private String resolveServerId() {
        String id = "default";
        try {
            YamlConfiguration cfg = new YamlConfiguration();
            var f = getDataFolder().toPath().resolve("server-id.txt");
            if (Files.exists(f)) {
                id = Files.readString(f).trim();
                if (id.isBlank()) id = UUID.randomUUID().toString();
            } else {
                id = UUID.randomUUID().toString();
                Files.createDirectories(f.getParent());
                Files.writeString(f, id);
            }
        } catch (IOException ignored) {
            id = "default";
        }
        return id;
    }

    private void loadConfig() {
        try {
            var path = getDataFolder().toPath().resolve("config.yml");
            config = AnalyseConfigLoader.load(path, log);
            // Bukkit config as fallback overlay if present
            var bukkitCfg = getConfig();
            if (bukkitCfg.contains("api-key")) config.setApiKey(bukkitCfg.getString("api-key", config.getApiKey()));
            if (bukkitCfg.contains("endpoint")) config.setEndpoint(bukkitCfg.getString("endpoint", config.getEndpoint()));
            // sync back to file
            if (!Files.exists(path)) saveDefaultConfig();
        } catch (IOException e) {
            log.warning("Could not load config.yml: " + e.getMessage());
            config = new AnalyseConfig();
        }
    }

    public static AnalysePaperPlugin getInstance() { return INSTANCE; }
    public AnalyseConfig getAnalyseConfig() { return config; }
    public EventQueue getQueue() { return queue; }
    public IngestHttpClient getHttpClient() { return http; }
    public ReadCache getReadCache() { return readCache; }
    public String getServerId() { return serverId; }
    public String getPluginType() { return pluginType; }
    public String getPluginVersion() { return pluginVersion; }

    public void reloadAnalyseConfig() {
        loadConfig();
        queue = new EventQueue(10000, config.getMaxBatchSize(), log);
        var oldHttp = http;
        http = new IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log);
        http.copyDroppedFrom(oldHttp);
        if (readCache != null) readCache.setClient(http);
    }

    // helper for listeners
    public IngestEvent.Player toPlayer(org.bukkit.entity.Player p) {
        IngestEvent.Player pl = new IngestEvent.Player();
        pl.uuid = p.getUniqueId().toString();
        pl.name = p.getName();
        if (config.isSendIpForCountry() && p.getAddress() != null) {
            pl.ip = p.getAddress().getAddress().getHostAddress();
        }
        pl.countryCode = null; // resolved server-side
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
}
