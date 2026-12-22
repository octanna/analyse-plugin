package net.analyse.paper;

import net.analyse.core.Dispatcher;
import net.analyse.core.Sessions;
import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.model.AnalyseConfig;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.queue.EventQueue;
import net.analyse.core.read.ReadCache;
import net.analyse.core.update.UpdateChecker;
import net.analyse.core.util.BedrockDetector;
import net.analyse.core.util.ServerIds;
import net.analyse.paper.command.AnalyseCommand;
import net.analyse.paper.listener.PlayerListener;
import net.analyse.paper.placeholder.AnalyseExpansion;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Paper/Spigot/Purpur adapter. Everything here is a thin shim over core:
 * game-thread handlers only build a small event and queue it; sending,
 * serialising and every network call happen on the Dispatcher's own
 * thread, never on the main thread or the Bukkit async pool.
 */
public class AnalysePaperPlugin extends JavaPlugin {
    private static AnalysePaperPlugin INSTANCE;
    private final String pluginType = "paper";
    private final Logger log = getLogger();
    private final Sessions sessions = new Sessions();
    private AnalyseConfig config;
    private PlayerListener listener;
    private Dispatcher dispatcher;
    private ReadCache readCache;
    private UpdateChecker updateChecker;
    private String serverId;
    private String pluginVersion = "0.3.1";

    @Override
    public void onEnable() {
        INSTANCE = this;
        saveDefaultConfig();
        this.pluginVersion = getPluginMeta().getVersion();
        this.serverId = ServerIds.resolve(getDataFolder().toPath(), "default");
        this.config = readConfig();

        if (!config.isConfigured()) {
            log.warning("Analyse: api-key not set, so no data is sent. Get a key at https://useanalyse.com/dashboard/settings and put it in config.yml.");
        }

        // The HTTP client and TLS stack are built lazily on the flush thread,
        // so none of that cost lands in enable.
        dispatcher = new Dispatcher(pluginType, pluginVersion, serverId, sessions, log);
        dispatcher.configure(config);
        dispatcher.start();

        // Server Read API cache for AnalyseAPI + PlaceholderAPI. Refreshes run
        // on the bounded worker pool; reads never block the main thread.
        readCache = new ReadCache(dispatcher.http(), dispatcher.worker());
        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                new AnalyseExpansion(readCache, pluginVersion).register();
                log.info("Analyse: PlaceholderAPI expansion registered (%analyse_...%).");
            } catch (Throwable e) {
                log.warning("Analyse: could not register the PlaceholderAPI expansion: " + e.getMessage());
            }
        }

        listener = new PlayerListener(this);
        getServer().getPluginManager().registerEvents(listener, this);

        // command — Paper requires JavaPlugin#registerCommand (no YAML)
        registerCommand("analyse", new AnalyseCommand(this));

        AnalyseAPI.init(this);

        updateChecker = new UpdateChecker(pluginVersion, "paper", dispatcher.transport(), log);
        if (config.isUpdateCheckEnabled()) {
            long hours = config.getUpdateCheckPeriodHours();
            dispatcher.scheduleBackground(() -> {
                if (updateChecker.isStale((int) hours)) updateChecker.checkForUpdates();
            }, 5, TimeUnit.HOURS.toSeconds(hours), TimeUnit.SECONDS);
        }

        log.info("Analyse enabled");
        log.fine("Analyse server-id=" + serverId + ", endpoint=" + config.getEndpoint());
    }

    @Override
    public void onDisable() {
        // Players still online at shutdown may not get a quit event before we're
        // disabled; close their sessions so they don't stay "online".
        if (listener != null) {
            for (var p : getServer().getOnlinePlayers()) listener.recordQuit(p);
        }
        if (dispatcher != null) {
            // Final send off the main thread, capped at 3s so a slow endpoint can't stall shutdown.
            dispatcher.shutdown(3000);
            log.info("Analyse disabled. Queue size: " + dispatcher.queue().size() + ", dropped: " + dispatcher.queue().droppedCount());
        }
        AnalyseAPI.init(null);
        INSTANCE = null;
    }

    private AnalyseConfig readConfig() {
        try {
            return AnalyseConfigLoader.load(getDataFolder().toPath().resolve("config.yml"), log);
        } catch (IOException e) {
            log.warning("Could not load config.yml: " + e.getMessage());
            return new AnalyseConfig();
        }
    }

    /** Re-reads config.yml and applies it. Queued events are kept. */
    public void reloadAnalyseConfig() {
        config = readConfig();
        dispatcher.configure(config);
        if (readCache != null) readCache.setClient(dispatcher.http());
    }

    /** Queues an event. Cheap enough for the main thread. */
    public void offer(IngestEvent event) {
        if (dispatcher != null) dispatcher.offer(event);
    }

    /** Sends within about a second, coalescing bursts of joins and quits into one request. */
    public void flushSoon() {
        if (dispatcher != null) dispatcher.flushSoon();
    }

    /** Player block for an event. Cheap: no string formatting, cached Geyser/Floodgate lookups. */
    public IngestEvent.Player toPlayer(org.bukkit.entity.Player p) {
        var uuid = p.getUniqueId();
        IngestEvent.Player pl = new IngestEvent.Player(uuid.toString(), p.getName());
        if (config.isSendIpForCountry()) {
            InetSocketAddress addr = p.getAddress();
            if (addr != null) pl.address = addr.getAddress(); // formatted on the flush thread
        }
        pl.clientType = BedrockDetector.clientType(uuid, p.getName(),
            () -> bukkitPluginLoader("Geyser-Spigot", "Geyser"),
            () -> bukkitPluginLoader("floodgate", "Floodgate"));
        return pl;
    }

    /** Classloader of another Bukkit plugin (isolated loaders: our own cannot see Geyser/Floodgate classes). */
    private ClassLoader bukkitPluginLoader(String... names) {
        for (String n : names) {
            Plugin bp = getServer().getPluginManager().getPlugin(n);
            if (bp != null) return bp.getClass().getClassLoader();
        }
        return null;
    }

    public static AnalysePaperPlugin getInstance() { return INSTANCE; }
    public AnalyseConfig getAnalyseConfig() { return config; }
    public EventQueue getQueue() { return dispatcher.queue(); }
    public IngestHttpClient getHttpClient() { return dispatcher == null ? null : dispatcher.http(); }
    public Dispatcher getDispatcher() { return dispatcher; }
    public ReadCache getReadCache() { return readCache; }
    public Sessions getSessions() { return sessions; }
    public UpdateChecker getUpdateChecker() { return updateChecker; }

    /**
     * Where {@code /analyse update} writes the new jar: the server's update
     * folder, under this jar's file name, which the server swaps in on the next
     * start. The running jar is never touched.
     */
    public java.nio.file.Path updateTarget() {
        java.nio.file.Path jar = UpdateChecker.ownJar(getClass());
        if (jar == null) return null;
        return getServer().getUpdateFolderFile().toPath().resolve(jar.getFileName().toString());
    }
    public String getServerId() { return serverId; }
    public String getPluginType() { return pluginType; }
    public String getPluginVersion() { return pluginVersion; }
}
