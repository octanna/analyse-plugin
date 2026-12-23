package net.analyse.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import net.analyse.core.Dispatcher;
import net.analyse.core.Sessions;
import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.config.ConfigFile;
import net.analyse.core.model.*;
import net.analyse.core.queue.EventQueue;
import net.analyse.core.util.BedrockDetector;
import net.analyse.core.util.Referrers;
import net.analyse.core.util.ServerIds;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import net.analyse.core.update.UpdateChecker;
import net.analyse.core.ui.Chat;
import net.kyori.adventure.text.minimessage.MiniMessage;

@Plugin(id = "analyse", name = "Analyse", version = "0.3.2",
        description = "Player analytics for Velocity proxies. Tracks sessions without opening ports.",
        authors = {"Analyse"}, url = "https://useanalyse.com")
public class AnalyseVelocityPlugin {
    private final ProxyServer proxy;
    private final Logger log;
    private final Path dataDirectory;

    private AnalyseConfig config;
    private Dispatcher dispatcher;
    private String serverId;
    private final Sessions sessions = new Sessions();
    private String pluginType = "velocity";
    private String pluginVersion = "0.3.2";
    private volatile UpdateChecker updateChecker;

    @Inject
    public AnalyseVelocityPlugin(ProxyServer proxy, Logger log, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.log = log;
        this.dataDirectory = dataDirectory;
    }

    @com.velocitypowered.api.event.Subscribe
    public void onProxyInitialize(com.velocitypowered.api.event.proxy.ProxyInitializeEvent e) {
        try {
            Files.createDirectories(dataDirectory);
            pluginVersion = proxy.getPluginManager().fromInstance(this)
                    .flatMap(c -> c.getDescription().getVersion()).orElse(pluginVersion);
            serverId = ServerIds.resolve(dataDirectory, "velocity-default");
            ensureDefaultConfig();
            loadConfig();
            dispatcher = new Dispatcher(pluginType, pluginVersion, serverId, sessions, log);
            dispatcher.configure(config);
            dispatcher.start();

            if (!config.isConfigured()) {
                log.warning("Analyse: api-key not set. Get one at https://useanalyse.com/dashboard/settings");
            }


            if (config.isUpdateCheckEnabled()) {
                long hours = config.getUpdateCheckPeriodHours();
                dispatcher.scheduleBackground(() -> {
                    if (getUpdateChecker().isStale((int) hours)) getUpdateChecker().checkForUpdates();
                }, 5, TimeUnit.HOURS.toSeconds(hours), TimeUnit.SECONDS);
            }

            proxy.getCommandManager().register("analyse", new AnalyseCommand(this));
            log.info("Analyse enabled");
            log.fine("Analyse server-id=" + serverId);
        } catch (IOException ex) {
            log.severe("Analyse Velocity failed to init: " + ex.getMessage());
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent e) {
        if (dispatcher == null) return;
        Player p = e.getPlayer();
        long now = System.currentTimeMillis();
        var pl = toPlayer(p);
        sessions.joined(pl, now);
        var uc = updateChecker;
        if (uc != null && uc.isUpdateAvailable() && config.isNotifyOnJoin() && uc.latestRelease() != null && p.hasPermission("analyse.admin")) {
            p.sendMessage(net.kyori.adventure.text.Component.text("Analyse: update available " + uc.latestRelease().version() + " (" + uc.latestRelease().htmlUrl() + ")"));
        }
        // Velocity doesn't know hasPlayedBefore; the backend can enrich.
        var ev = PlayerJoinEvent.fromHost(pl, Referrers.hostOf(p.getVirtualHost().orElse(null)), config.getDefaultReferrer(), false);
        ev.occurredAtMs = now;
        dispatcher.offer(ev);
        dispatcher.flushSoon();
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent e) {
        recordQuit(e.getPlayer());
    }

    private void recordQuit(Player p) {
        if (dispatcher == null) return;
        dispatcher.quit(p.getUniqueId().toString(), () -> toPlayer(p), "proxy_disconnect");
    }

    @Subscribe
    public void onProxyShutdown(com.velocitypowered.api.event.proxy.ProxyShutdownEvent e) {
        if (dispatcher == null) return;
        for (Player p : proxy.getAllPlayers()) recordQuit(p);
        // Final send capped at 3s so a slow endpoint can't stall shutdown.
        dispatcher.shutdown(3000);
    }

    public void flushSoon() {
        if (dispatcher != null) dispatcher.flushSoon();
    }

    /** Re-reads config.yml and applies it. Queued events are kept. */
    void reload() throws IOException {
        loadConfig();
        if (dispatcher != null) dispatcher.configure(config);
    }

    private void loadConfig() throws IOException {
        config = AnalyseConfigLoader.load(configFile(), log);
    }

    private Path configFile() {
        return dataDirectory.resolve("config.yml");
    }

    /** Velocity does not extract jar resources: copy the default config once. */
    private void ensureDefaultConfig() {
        try {
            ConfigFile.writeDefault(configFile(), getClass().getResourceAsStream("/config.yml"));
        } catch (IOException e) {
            log.warning("Analyse: could not write the default config.yml: " + e.getMessage());
        }
    }

    /** Saves one config.yml value. False (and logged) when the file could not be written. */
    boolean saveConfigValue(String key, String value) {
        try {
            ConfigFile.set(configFile(), key, value);
            return true;
        } catch (IOException e) {
            log.warning("Analyse: could not save " + key + " to config.yml: " + e);
            return false;
        }
    }

    IngestEvent.Player toPlayer(Player p) {
        var pl = new IngestEvent.Player(p.getUniqueId().toString(), p.getUsername());
        if (config.isSendIpForCountry() && p.getRemoteAddress() != null) {
            pl.address = p.getRemoteAddress().getAddress();
        }
        pl.clientType = BedrockDetector.clientType(p.getUniqueId(), p.getUsername(),
            () -> velocityPluginLoader("geyser", "geyser-velocity"),
            () -> velocityPluginLoader("floodgate"));
        return pl;
    }

    /** Classloader of another Velocity plugin (isolated loaders: our own cannot see Geyser/Floodgate classes). */
    private ClassLoader velocityPluginLoader(String... ids) {
        for (String id : ids) {
            var c = proxy.getPluginManager().getPlugin(id);
            if (c.isPresent()) {
                var inst = c.get().getInstance();
                if (inst.isPresent() && inst.get() != null) return inst.get().getClass().getClassLoader();
                return c.get().getClass().getClassLoader();
            }
        }
        return null;
    }

    public AnalyseVelocityPlugin getInstance() { return this; }
    public AnalyseConfig getConfig() { return config; }
    public EventQueue getQueue() { return dispatcher == null ? null : dispatcher.queue(); }
    public String getServerId() { return serverId; }
    public ProxyServer getProxy() { return proxy; }

    /** Built on first use (the first check or a command), so enable doesn't load it. */
    public synchronized UpdateChecker getUpdateChecker() {
        if (updateChecker == null && dispatcher != null) {
            updateChecker = new UpdateChecker(pluginVersion, "velocity", dispatcher.transport(), log);
        }
        return updateChecker;
    }

    /** For join handlers: the checker if a check has run, else null. Never builds or waits. */
    public UpdateChecker updateCheckerIfLoaded() { return updateChecker; }

    private static class AnalyseCommand implements SimpleCommand {
        private final AnalyseVelocityPlugin plugin;
        AnalyseCommand(AnalyseVelocityPlugin plugin) { this.plugin = plugin; }

        @Override
        public void execute(Invocation invocation) {
            var src = invocation.source();
            var args = invocation.arguments();
            if (args.length == 0) {
                for (String line : Chat.helpLines(plugin.pluginVersion)) src.sendMessage(MiniMessage.miniMessage().deserialize(line));
                return;
            }
            String sub = args[0].toLowerCase();
            if (sub.equals("status")) {
                var q = plugin.getQueue();
                var cfg = plugin.getConfig();
                if (q == null) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Analyse didn't start. Check the console for errors."));
                    return;
                }
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.statusLine(cfg.isConfigured(), q.droppedCount())));
                var http = plugin.dispatcher.http();
                if (http != null && http.getDroppedCustomEvents() > 0) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.customEventsRequirePro(http.getDroppedCustomEvents())));
                }
                var uc = plugin.getUpdateChecker();
                if (uc != null && uc.isUpdateAvailable() && uc.latestRelease() != null) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.updateAvailable(uc.currentVersion(), uc.latestRelease().version(), uc.latestRelease().htmlUrl())));
                } else if (uc != null) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.upToDate(uc.currentVersion())));
                } else {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Update checker disabled"));
                }
            } else if (sub.equals("update")) {
                if (!invocation.source().hasPermission("analyse.admin")) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.denied())); return; }
                var uc = plugin.getUpdateChecker();
                if (uc == null) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Update checker disabled."));
                    return;
                }
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.checking()));
                try { plugin.dispatcher.worker().execute(() -> net.analyse.core.update.UpdateCommand.run(
                        uc, UpdateChecker.ownJar(AnalyseVelocityPlugin.class), msg -> src.sendMessage(MiniMessage.miniMessage().deserialize(msg)))); } catch (java.util.concurrent.RejectedExecutionException ex) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Busy, try again in a moment.")); }
                return;
            } else if (sub.equals("link")) {
                if (!invocation.source().hasPermission("analyse.admin")) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.denied())); return; }
                if (args.length < 2) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse link <api-key>"))); return; }
                boolean saved = plugin.saveConfigValue("api-key", args[1]);
                plugin.getConfig().setApiKey(args[1]);
                plugin.dispatcher.configure(plugin.getConfig());
                src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.linked()));
                if (!saved) src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.notSaved()));
                plugin.flushSoon();
            } else if (sub.equals("referrer")) {
                if (!invocation.source().hasPermission("analyse.admin")) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.denied())); return; }
                if (args.length < 2) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse referrer <code>"))); return; }
                boolean saved = plugin.saveConfigValue("default-referrer", args[1]);
                plugin.getConfig().setDefaultReferrer(args[1]);
                src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.WHITE + "Default referrer → " + Chat.BLUE_LIGHT + args[1]));
                if (!saved) src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.notSaved()));
            } else if (sub.equals("event")) {
                if (args.length < 2) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse event <name> [value] [player]")));
                    return;
                }
                String eventName = args[1];
                Double value = null;
                String playerName = null;
                int idx = 2;
                if (idx < args.length) {
                    try {
                        value = Double.parseDouble(args[idx]);
                        idx++;
                    } catch (NumberFormatException ignored) {
                        playerName = args[idx];
                        idx++;
                    }
                }
                if (idx < args.length) {
                    if (playerName != null) {
                        src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse event <name> [value] [player]")));
                        return;
                    }
                    playerName = args[idx];
                    idx++;
                }
                if (idx < args.length) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse event <name> [value] [player]")));
                    return;
                }
                Player target = null;
                if (playerName != null) {
                    var found = plugin.proxy.getPlayer(playerName);
                    if (found.isEmpty()) {
                        src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Player not found: " + Chat.WHITE + playerName));
                        return;
                    }
                    target = found.get();
                } else if (src instanceof Player p) {
                    target = p;
                } else {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse event <name> [value] <player> (console must name a player)")));
                    return;
                }
                plugin.dispatcher.offer(new CustomEvent(plugin.toPlayer(target), eventName, value, null));
                plugin.flushSoon();
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.GREEN + "✓ " + Chat.WHITE + "Event " + Chat.BLUE_LIGHT + eventName + (value != null ? " " + Chat.GREY + "=" + value : "") + Chat.WHITE + " → " + target.getUsername()));
            } else if (sub.equals("reload")) {
                try {
                    plugin.reload();
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.reloaded()));
                } catch (IOException e) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Reload failed: " + e.getMessage()));
                }
            } else {
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Unknown subcommand. " + Chat.GREY + "Try " + Chat.BLUE_LIGHT + "/analyse <status|link|update|reload|event>"));
            }
        }

        @Override
        public java.util.List<String> suggest(Invocation invocation) {
            var args = invocation.arguments();
            if (args.length <= 1) {
                return java.util.List.of("event", "link", "referrer", "reload", "status", "update");
            }
            if (args.length >= 3 && args[0].equalsIgnoreCase("event")) {
                return plugin.proxy.getAllPlayers().stream().map(Player::getUsername).toList();
            }
            return java.util.List.of();
        }

        @Override
        public boolean hasPermission(Invocation invocation) {
            return invocation.source().hasPermission("analyse.admin");
        }
    }
}
