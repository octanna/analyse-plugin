package net.analyse.bungeecord;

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
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.chat.TextComponent;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * Analyse for BungeeCord proxies — mirrors the Velocity adapter: proxy-level
 * PostLogin/Disconnect sessions, heartbeat {@code online[]} for the whole
 * network, same ingest contract. If backends also run Analyse, give them
 * separate server ids and group under this proxy via parent_server_id.
 */
public class AnalyseBungeePlugin extends Plugin {
    private AnalyseConfig config;
    private Dispatcher dispatcher;
    private BungeePlayerListener listener;
    private String serverId;
    private final Sessions sessions = new Sessions();
    private String pluginType = "bungeecord";
    private String pluginVersion = "0.3.6";
    private volatile UpdateChecker updateChecker;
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
        serverId = ServerIds.resolve(getDataFolder().toPath(), "bungeecord-default");
        loadConfig();

        dispatcher = new Dispatcher(pluginType, pluginVersion, serverId, sessions, log);
        dispatcher.configure(config);
        dispatcher.start();

        if (!config.hasApiKey()) {
            log.warning("No API key, so nothing is sent. Get one at https://useanalyse.com/dashboard/settings and run /analyse link <api-key>");
        }

        listener = new BungeePlayerListener(this);
        getProxy().getPluginManager().registerListener(this, listener);
        // Enabled while players are online (PlugMan, reload): track them from now.
        for (var p : getProxy().getPlayers()) sessions.joined(toPlayer(p), System.currentTimeMillis());
        getProxy().getPluginManager().registerCommand(this, new AnalyseCommand(this));


        dispatcher.scheduleUpdateChecks(hours -> {
            if (getUpdateChecker().isStale(hours)) getUpdateChecker().checkForUpdates();
        });

        log.info("Enabled");
        dispatcher.log().fine("Server ID: " + serverId);
    }

    @Override
    public void onDisable() {
        // Close open sessions so players don't stay "online" after a restart.
        if (listener != null) {
            for (var p : getProxy().getPlayers()) listener.recordQuit(p);
        }
        // Final send, capped at 3s so a slow endpoint can't stall shutdown.
        if (dispatcher != null) dispatcher.shutdown(3000);
        log.info("Disabled");
    }

    public void offer(IngestEvent event) {
        if (dispatcher != null) dispatcher.offer(event);
    }

    /** Sends within about a second, coalescing bursts of joins and quits. */
    public void flushSoon() {
        if (dispatcher != null) dispatcher.flushSoon();
    }

    private void loadConfig() {
        try {
            config = AnalyseConfigLoader.load(getDataFolder().toPath().resolve("config.yml"), log);
        } catch (IOException e) {
            log.warning("Could not load config.yml: " + e.getMessage());
            config = new AnalyseConfig();
        }
    }

    private Path configFile() {
        return getDataFolder().toPath().resolve("config.yml");
    }

    /** BungeeCord does not extract jar resources: copy the default config once. */
    private void ensureDefaultConfig() {
        try {
            ConfigFile.writeDefault(configFile(), getResourceAsStream("config.yml"));
        } catch (IOException e) {
            log.warning("Could not write the default config.yml: " + e.getMessage());
        }
    }

    /** Saves one config.yml value. False (and logged) when the file could not be written. */
    boolean saveConfigValue(String key, String value) {
        try {
            ConfigFile.set(configFile(), key, value);
            return true;
        } catch (IOException e) {
            log.warning("Could not save " + key + " to config.yml: " + e);
            return false;
        }
    }

    /**
     * Re-reads config.yml and applies it. Queued events are kept. False (and logged) when the file
     * could not be read: the current settings stay, so a bad save never drops the API key.
     */
    public boolean reloadAnalyseConfig() {
        try {
            config = AnalyseConfigLoader.load(configFile(), log);
        } catch (IOException e) {
            log.warning("Could not reload config.yml, keeping the current settings: " + e);
            return false;
        }
        if (dispatcher != null) dispatcher.configure(config);
        return true;
    }

    IngestEvent.Player toPlayer(ProxiedPlayer p) {
        var pl = new IngestEvent.Player(p.getUniqueId().toString(), p.getName());
        if (config.isSendIpForCountry() && p.getAddress() != null) {
            pl.address = p.getAddress().getAddress();
        }
        pl.protocolVersion = p.getPendingConnection().getVersion();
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
        String legacy = LegacyComponentSerializer.builder().character('§')
                .hexColors().useUnusualXRepeatedCharacterHexFormat().build().serialize(component);
        sender.sendMessage(TextComponent.fromLegacyText(legacy));
    }

    public AnalyseConfig getAnalyseConfig() { return config; }
    public EventQueue getQueue() { return dispatcher == null ? null : dispatcher.queue(); }
    public IngestHttpClient getHttpClient() { return dispatcher == null ? null : dispatcher.http(); }
    public Dispatcher getDispatcher() { return dispatcher; }
    public Sessions getSessions() { return sessions; }
    public String getPluginVersion() { return pluginVersion; }

    /** Built on first use (the first check or a command), so enable doesn't load it. */
    public synchronized UpdateChecker getUpdateChecker() {
        if (updateChecker == null && dispatcher != null) {
            updateChecker = new UpdateChecker(pluginVersion, "bungeecord", dispatcher.transport(), dispatcher.log());
        }
        return updateChecker;
    }

    /** For join handlers: the checker if a check has run, else null. Never builds or waits. */
    public UpdateChecker updateCheckerIfLoaded() { return updateChecker; }

    /** BungeeCord has no update folder: {@code /analyse update} replaces this jar; it loads on restart. */
    public java.nio.file.Path updateTarget() { return UpdateChecker.ownJar(getClass()); }
}
