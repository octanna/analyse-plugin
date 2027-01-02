package net.analyse.paper;

import net.analyse.core.Dispatcher;
import net.analyse.core.Sessions;
import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.config.ConfigFile;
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
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.logging.Logger;

/**
 * Paper/Purpur adapter. Everything here is a thin shim over core:
 * game-thread handlers only build a small event and queue it; sending,
 * serialising and every network call happen on the Dispatcher's own
 * thread, never on the main thread or the Bukkit async pool.
 */
public class AnalysePaperPlugin extends JavaPlugin {
    private static AnalysePaperPlugin INSTANCE;
    /** Set while the plugin can take events; read by AnalyseAPI from any thread. */
    private static volatile AnalysePaperPlugin ready;
    private final String pluginType = "paper";
    private final Logger log = getLogger();
    private final Sessions sessions = new Sessions();
    private AnalyseConfig config;
    private PlayerListener listener;
    private Dispatcher dispatcher;
    private volatile ReadCache readCache;
    private volatile UpdateChecker updateChecker;
    private String serverId;
    private String pluginVersion = "0.3.6";

    @Override
    public void onEnable() {
        INSTANCE = this;
        saveDefaultConfig();
        this.pluginVersion = getPluginMeta().getVersion();
        this.serverId = ServerIds.resolve(getDataFolder().toPath(), "default");
        this.config = readConfig();

        if (!config.hasApiKey()) {
            log.warning("No API key, so nothing is sent. Get one at https://useanalyse.com/dashboard/settings and run /analyse link <api-key>");
        }

        // The HTTP client and TLS stack are built lazily on the flush thread,
        // so none of that cost lands in enable.
        dispatcher = new Dispatcher(pluginType, pluginVersion, serverId, sessions, log);
        dispatcher.configure(config);
        dispatcher.start();

        if (getServer().getPluginManager().getPlugin("PlaceholderAPI") != null) {
            try {
                new AnalyseExpansion(getReadCache(), pluginVersion).register();
                log.info("PlaceholderAPI placeholders are ready.");
            } catch (Throwable e) {
                log.warning("Couldn't set up the PlaceholderAPI placeholders: " + e.getMessage());
            }
        }

        listener = new PlayerListener(this);
        getServer().getPluginManager().registerEvents(listener, this);
        // Enabled while players are online (PlugMan, reload): track them from now.
        for (var p : getServer().getOnlinePlayers()) sessions.joined(toPlayer(p), System.currentTimeMillis());

        // Paper plugins have no YAML commands, and JavaPlugin#registerCommand only exists from 1.21.4,
        // so register through the lifecycle event. The command itself loads on first use.
        BasicCommand analyse = new BasicCommand() {
            private BasicCommand command;

            private synchronized BasicCommand command() {
                if (command == null) command = new AnalyseCommand(AnalysePaperPlugin.this);
                return command;
            }

            @Override
            public void execute(CommandSourceStack source, String[] args) { command().execute(source, args); }

            @Override
            public Collection<String> suggest(CommandSourceStack source, String[] args) { return command().suggest(source, args); }
        };
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,
                event -> event.registrar().register("analyse", analyse));

        dispatcher.scheduleUpdateChecks(hours -> {
            if (getUpdateChecker().isStale(hours)) getUpdateChecker().checkForUpdates();
        });

        ready = this;
        log.info("Enabled");
        dispatcher.log().fine("Server ID: " + serverId);
    }

    @Override
    public void onDisable() {
        ready = null;
        // Players still online at shutdown may not get a quit event before we're
        // disabled; close their sessions so they don't stay "online".
        if (listener != null) {
            for (var p : getServer().getOnlinePlayers()) listener.recordQuit(p);
        }
        if (dispatcher != null) {
            // Final send off the main thread, capped at 3s so a slow endpoint can't stall shutdown.
            dispatcher.shutdown(3000);
            log.info("Disabled");
        }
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

    /**
     * Re-reads config.yml and applies it. Queued events are kept. False (and logged) when the file
     * could not be read: the current settings stay, so a bad save never drops the API key.
     */
    public boolean reloadAnalyseConfig() {
        try {
            config = AnalyseConfigLoader.load(getDataFolder().toPath().resolve("config.yml"), log);
        } catch (IOException e) {
            log.warning("Could not reload config.yml, keeping the current settings: " + e);
            return false;
        }
        dispatcher.configure(config);
        if (readCache != null) readCache.setClient(dispatcher.http());
        return true;
    }

    /** Saves one config.yml value. False (and logged) when the file could not be written. */
    public boolean saveConfigValue(String key, String value) {
        try {
            ConfigFile.set(getDataFolder().toPath().resolve("config.yml"), key, value);
            return true;
        } catch (IOException e) {
            log.warning("Could not save " + key + " to config.yml: " + e);
            return false;
        }
    }

    /** Applies a value changed in memory, even when it could not be saved. */
    public void applyConfig() {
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
        pl.protocolVersion = p.getProtocolVersion();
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

    /** The enabled plugin, or null before enable finishes and after disable. */
    static AnalysePaperPlugin ready() { return ready; }
    public static AnalysePaperPlugin getInstance() { return INSTANCE; }
    public AnalyseConfig getAnalyseConfig() { return config; }
    public EventQueue getQueue() { return dispatcher.queue(); }
    public IngestHttpClient getHttpClient() { return dispatcher == null ? null : dispatcher.http(); }
    public Dispatcher getDispatcher() { return dispatcher; }

    /**
     * Server Read API cache for AnalyseAPI and PlaceholderAPI, built on first
     * use. Refreshes run on the bounded worker pool; reads never block the
     * main thread.
     */
    public ReadCache getReadCache() {
        ReadCache c = readCache;
        if (c != null || dispatcher == null) return c;
        synchronized (this) {
            if (readCache == null) readCache = new ReadCache(dispatcher.http(), dispatcher.worker());
            return readCache;
        }
    }

    public Sessions getSessions() { return sessions; }

    /** Built on first use (the first check or a command), so enable doesn't load it. */
    public synchronized UpdateChecker getUpdateChecker() {
        if (updateChecker == null && dispatcher != null) {
            updateChecker = new UpdateChecker(pluginVersion, "paper", dispatcher.transport(), dispatcher.log());
        }
        return updateChecker;
    }

    /** For join handlers: the checker if a check has run, else null. Never builds or waits. */
    public UpdateChecker updateCheckerIfLoaded() { return updateChecker; }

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
