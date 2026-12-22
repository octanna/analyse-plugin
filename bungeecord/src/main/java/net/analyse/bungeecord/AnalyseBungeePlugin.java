package net.analyse.bungeecord;

import net.analyse.core.Dispatcher;
import net.analyse.core.Sessions;
import net.analyse.core.config.AnalyseConfigLoader;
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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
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
    private Dispatcher dispatcher;
    private BungeePlayerListener listener;
    private String serverId;
    private final Sessions sessions = new Sessions();
    private String pluginType = "bungeecord";
    private String pluginVersion = "0.3.1";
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
        serverId = ServerIds.resolve(getDataFolder().toPath(), "bungeecord-default");
        loadConfig();

        dispatcher = new Dispatcher(pluginType, pluginVersion, serverId, sessions, log);
        dispatcher.configure(config);
        dispatcher.start();

        if (!config.isConfigured()) {
            log.warning("Analyse: api-key not set. Get one at https://useanalyse.com/dashboard/settings");
        }

        listener = new BungeePlayerListener(this);
        getProxy().getPluginManager().registerListener(this, listener);
        getProxy().getPluginManager().registerCommand(this, new AnalyseCommand(this));

        // update checker — GitHub Releases, on the plugin's worker pool
        updateChecker = new UpdateChecker(pluginVersion, "bungeecord", dispatcher.transport(), log);
        if (config.isUpdateCheckEnabled()) {
            long hours = config.getUpdateCheckPeriodHours();
            dispatcher.scheduleBackground(() -> {
                if (updateChecker.isStale((int) hours)) updateChecker.checkForUpdates();
            }, 5, TimeUnit.HOURS.toSeconds(hours), TimeUnit.SECONDS);
        }

        log.info("Analyse enabled");
        log.fine("Analyse server-id=" + serverId);
    }

    @Override
    public void onDisable() {
        // Close open sessions so players don't stay "online" after a restart.
        if (listener != null) {
            for (var p : getProxy().getPlayers()) listener.recordQuit(p);
        }
        // Final send, capped at 3s so a slow endpoint can't stall shutdown.
        if (dispatcher != null) {
            dispatcher.shutdown(3000);
            log.info("Analyse BungeeCord disabled. Queue size: " + dispatcher.queue().size() + ", dropped: " + dispatcher.queue().droppedCount());
        } else {
            log.info("Analyse BungeeCord disabled.");
        }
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
        if (dispatcher != null) dispatcher.configure(config);
    }

    IngestEvent.Player toPlayer(ProxiedPlayer p) {
        var pl = new IngestEvent.Player(p.getUniqueId().toString(), p.getName());
        if (config.isSendIpForCountry() && p.getAddress() != null) {
            pl.address = p.getAddress().getAddress();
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
    public EventQueue getQueue() { return dispatcher == null ? null : dispatcher.queue(); }
    public IngestHttpClient getHttpClient() { return dispatcher == null ? null : dispatcher.http(); }
    public Dispatcher getDispatcher() { return dispatcher; }
    public Sessions getSessions() { return sessions; }
    public String getServerId() { return serverId; }
    public String getPluginType() { return pluginType; }
    public String getPluginVersion() { return pluginVersion; }
    public UpdateChecker getUpdateChecker() { return updateChecker; }

    /** BungeeCord has no update folder: {@code /analyse update} replaces this jar; it loads on restart. */
    public java.nio.file.Path updateTarget() { return UpdateChecker.ownJar(getClass()); }
}
