package net.analyse.folia;

import net.analyse.core.Dispatcher;
import net.analyse.core.Sessions;
import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.config.ConfigFile;
import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.model.AnalyseConfig;
import net.analyse.core.model.IngestEvent;
import net.analyse.core.queue.EventQueue;
import net.analyse.core.update.UpdateChecker;
import net.analyse.core.util.BedrockDetector;
import net.analyse.core.util.ServerIds;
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
 * Folia-aware Analyse plugin. Folia forbids the global Bukkit scheduler, so
 * all sending runs on the Dispatcher's own thread and never touches a region
 * thread. Join/quit handlers only queue events, which is region-safe.
 */
public class AnalyseFoliaPlugin extends JavaPlugin {
    private static AnalyseFoliaPlugin INSTANCE;
    private final String pluginType = "folia";
    private final Sessions sessions = new Sessions();
    private AnalyseConfig config;
    private FoliaPlayerListener listener;
    private Dispatcher dispatcher;
    private volatile UpdateChecker updateChecker;
    private String serverId;
    private String pluginVersion = "0.3.6";
    private Logger log;

    @Override
    public void onEnable() {
        INSTANCE = this;
        log = getLogger();
        saveDefaultConfig();
        pluginVersion = getPluginMeta().getVersion();
        serverId = ServerIds.resolve(getDataFolder().toPath(), "default");
        config = readConfig();

        if (!config.hasApiKey()) {
            log.warning("No API key, so nothing is sent. Get one at https://useanalyse.com/dashboard/settings and run /analyse link <api-key>");
        }

        dispatcher = new Dispatcher(pluginType, pluginVersion, serverId, sessions, log);
        dispatcher.configure(config);
        dispatcher.start();

        listener = new FoliaPlayerListener(this);
        getServer().getPluginManager().registerEvents(listener, this);
        // Enabled while players are online (PlugMan, reload): track them from now.
        for (var p : getServer().getOnlinePlayers()) sessions.joined(toPlayer(p), System.currentTimeMillis());
        // Paper plugins have no YAML commands, and JavaPlugin#registerCommand only exists from 1.21.4,
        // so register through the lifecycle event. The command itself loads on first use.
        BasicCommand analyse = new BasicCommand() {
            private BasicCommand command;

            private synchronized BasicCommand command() {
                if (command == null) command = new AnalyseCommand(AnalyseFoliaPlugin.this);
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

        log.info("Enabled");
        dispatcher.log().fine("Server ID: " + serverId);
    }

    @Override
    public void onDisable() {
        // Folia disables plugins before kicking players, so their quit events never
        // reach us. Close everyone's session now so they don't stay "online".
        if (listener != null) {
            for (var p : getServer().getOnlinePlayers()) listener.recordQuit(p);
        }
        // Final send capped at 3s so a slow or unreachable endpoint can never stall shutdown.
        if (dispatcher != null) dispatcher.shutdown(3000);
        log.info("Disabled");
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
        if (dispatcher != null) dispatcher.configure(config);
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
        if (dispatcher != null) dispatcher.configure(config);
    }

    public void offer(IngestEvent event) {
        if (dispatcher != null) dispatcher.offer(event);
    }

    public void flushSoon() {
        if (dispatcher != null) dispatcher.flushSoon();
    }

    public IngestEvent.Player toPlayer(org.bukkit.entity.Player p) {
        var uuid = p.getUniqueId();
        var pl = new IngestEvent.Player(uuid.toString(), p.getName());
        if (config.isSendIpForCountry()) {
            InetSocketAddress addr = p.getAddress();
            if (addr != null) pl.address = addr.getAddress();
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

    public static AnalyseFoliaPlugin getInstance() { return INSTANCE; }
    public AnalyseConfig getAnalyseConfig() { return config; }
    public EventQueue getQueue() { return dispatcher.queue(); }
    public IngestHttpClient getHttpClient() { return dispatcher == null ? null : dispatcher.http(); }
    public Dispatcher getDispatcher() { return dispatcher; }
    public Sessions getSessions() { return sessions; }
    public String getServerId() { return serverId; }
    public String getPluginVersion() { return pluginVersion; }

    /** Built on first use (the first check or a command), so enable doesn't load it. */
    public synchronized UpdateChecker getUpdateChecker() {
        if (updateChecker == null && dispatcher != null) {
            updateChecker = new UpdateChecker(pluginVersion, "folia", dispatcher.transport(), dispatcher.log());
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
}
