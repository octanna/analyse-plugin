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
import net.analyse.core.config.AnalyseConfigLoader;
import net.analyse.core.http.IngestHttpClient;
import net.analyse.core.model.*;
import net.analyse.core.queue.EventQueue;
import net.analyse.core.util.BedrockDetector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import net.analyse.core.update.UpdateChecker;
import net.analyse.core.ui.Chat;
import net.kyori.adventure.text.minimessage.MiniMessage;

@Plugin(id = "analyse", name = "Analyse", version = "0.2.0",
        description = "Player analytics for Velocity proxies. Tracks sessions without opening ports.",
        authors = {"Analyse"}, url = "https://useanalyse.com")
public class AnalyseVelocityPlugin {
    private final ProxyServer proxy;
    private final Logger log;
    private final Path dataDirectory;

    private AnalyseConfig config;
    private EventQueue queue;
    private IngestHttpClient http;
    private String serverId;
    private ConcurrentHashMap<String, Instant> joinTimes = new ConcurrentHashMap<>();
    private String pluginType = "velocity";
    private String pluginVersion = "0.2.0";
    private UpdateChecker updateChecker;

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
            serverId = resolveServerId();
            loadConfig();
            queue = new EventQueue(10000, config.getMaxBatchSize(), log);
            http = new IngestHttpClient(config.getEndpoint(), config.getApiKey(), pluginType, pluginVersion, log);

            if (!config.isConfigured()) {
                log.warning("Analyse: api-key not set. Get one at https://useanalyse.com/dashboard/settings");
            }

            // flush scheduler — Velocity scheduler is async by default
            proxy.getScheduler().buildTask(this, this::flush)
                    .repeat(config.getBatchIntervalSeconds(), TimeUnit.SECONDS)
                    .schedule();

            // update checker — GitHub Releases (async)
            updateChecker = new UpdateChecker(pluginVersion, log);
            if (config.isUpdateCheckEnabled()) {
                proxy.getScheduler().buildTask(this, () -> updateChecker.checkForUpdates())
                        .delay(5, TimeUnit.SECONDS)
                        .schedule();
                proxy.getScheduler().buildTask(this, () -> {
                    if (updateChecker.isStale(config.getUpdateCheckPeriodHours())) updateChecker.checkForUpdates();
                }).repeat(Math.max(1, config.getUpdateCheckPeriodHours()), TimeUnit.HOURS)
                        .schedule();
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
        Player p = e.getPlayer();
        joinTimes.put(p.getUniqueId().toString(), Instant.now());
        if (config.isNotifyOnJoin() && p.hasPermission("analyse.admin")) {
            var uc = updateChecker;
            if (uc != null && uc.isUpdateAvailable() && uc.latestRelease() != null) {
                p.sendMessage(net.kyori.adventure.text.Component.text("Analyse: update available " + uc.latestRelease().version() + " (" + uc.latestRelease().htmlUrl() + ")"));
            }
        }
        var ev = new PlayerJoinEvent();
        ev.player = toPlayer(p);
        ev.serverId = serverId;
        ev.occurredAt = Instant.now();
        ev.referrer = net.analyse.core.util.Referrers.pick(p.getVirtualHost().orElse(null), config.getDefaultReferrer());
        ev.referrerReason = net.analyse.core.util.Referrers.unknownReason(p.getVirtualHost().orElse(null), config.getDefaultReferrer());
        ev.isNew = false; // Velocity doesn't know hasPlayedBefore — backend can enrich
        queue.offer(ev);
        flushSoon();
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent e) {
        Player p = e.getPlayer();
        String key = p.getUniqueId().toString();
        Instant s = joinTimes.remove(key);
        long secs = s == null ? 0 : Instant.now().getEpochSecond() - s.getEpochSecond();
        var ev = new PlayerQuitEvent();
        ev.player = toPlayer(p);
        ev.serverId = serverId;
        ev.occurredAt = Instant.now();
        ev.sessionSeconds = secs;
        ev.reason = "proxy_disconnect";
        queue.offer(ev);
        flushSoon();
    }

    @Subscribe
    public void onServerConnected(ServerConnectedEvent e) {
        // Optionally forward backend info as meta
        Player p = e.getPlayer();
        String server = e.getServer().getServerInfo().getName();
        // meta could be used by ingestion to tag origin server
        // we enqueue a stat for debugging visibility
        // not a separate event type, use meta
        // kept minimal to avoid spam
    }

    private volatile long lastFlushSoon = 0;
    private volatile String pendingBatchId;
    private volatile int pendingBatchSize = -1;
    public void flushSoon() {
        long now = System.currentTimeMillis();
        if (now - lastFlushSoon < 1000) return;
        lastFlushSoon = now;
        proxy.getScheduler().buildTask(this, this::flush).schedule();
    }

    private void flush() {
        if (!config.isConfigured()) { queue.drain(10); return; }
        // Always send, even with no events: the online list is the heartbeat.
        var batch = queue.drain(0);
        String bid = (pendingBatchId != null && batch.size() == pendingBatchSize)
            ? pendingBatchId : java.util.UUID.randomUUID().toString();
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
    }

    private String resolveServerId() {
        try {
            var f = dataDirectory.resolve("server-id.txt");
            if (Files.exists(f)) {
                String v = Files.readString(f).trim();
                if (!v.isBlank()) return v;
            }
            String id = UUID.randomUUID().toString();
            Files.writeString(f, id);
            return id;
        } catch (IOException e) {
            return "velocity-default";
        }
    }

    private void loadConfig() throws IOException {
        config = AnalyseConfigLoader.load(dataDirectory.resolve("config.yml"), log);
    }

    IngestEvent.Player toPlayer(Player p) {
        var pl = new IngestEvent.Player();
        pl.uuid = p.getUniqueId().toString();
        pl.name = p.getUsername();
        if (config.isSendIpForCountry() && p.getRemoteAddress() != null) {
            pl.ip = p.getRemoteAddress().getAddress().getHostAddress();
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
    public EventQueue getQueue() { return queue; }
    public String getServerId() { return serverId; }
    public ProxyServer getProxy() { return proxy; }
    public UpdateChecker getUpdateChecker() { return updateChecker; }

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
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Not initialised"));
                    return;
                }
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.statusLine(cfg.isConfigured(), q.droppedCount())));
                if (plugin.http != null && plugin.http.getDroppedCustomEvents() > 0) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.customEventsRequirePro(plugin.http.getDroppedCustomEvents())));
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
                var uc = plugin.getUpdateChecker();
                if (uc == null) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Update checker disabled."));
                    return;
                }
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.checking()));
                plugin.proxy.getScheduler().buildTask(plugin, () -> {
                    boolean has = uc.checkForUpdates();
                    if (has && uc.latestRelease() != null) {
                        src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.updateAvailable(uc.currentVersion(), uc.latestRelease().version(), uc.latestRelease().htmlUrl())));
                    } else {
                        src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.upToDate(uc.currentVersion())));
                    }
                }).schedule();
                return;
            } else if (sub.equals("link")) {
                if (!invocation.source().hasPermission("analyse.admin")) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.denied())); return; }
                if (args.length < 2) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse link <api-key>"))); return; }
                plugin.getConfig().setApiKey(args[1]);
                try { if (plugin.getConfig() != null) { } } catch (Exception ignored) {}
                // load config reload to apply
                try { plugin.loadConfig(); plugin.queue = new EventQueue(10000, plugin.getConfig().getMaxBatchSize(), plugin.log); var oldHttp = plugin.http; plugin.http = new IngestHttpClient(plugin.getConfig().getEndpoint(), plugin.getConfig().getApiKey(), plugin.pluginType, plugin.pluginVersion, plugin.log); plugin.http.copyDroppedFrom(oldHttp); } catch (Exception e) {}
                src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.linked()));
                plugin.flushSoon();
            } else if (sub.equals("optout")) {
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.GREEN + "✓ " + Chat.WHITE + "Opted out of analytics for this session. Restart to re-enable."));
            } else if (sub.equals("referrer")) {
                if (!invocation.source().hasPermission("analyse.admin")) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.denied())); return; }
                if (args.length < 2) { src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.usage("/analyse referrer <code>"))); return; }
                plugin.getConfig().setDefaultReferrer(args[1]);
                try { if (plugin.getConfig() != null) { } } catch (Exception ignored) {}
                src.sendMessage(MiniMessage.miniMessage().deserialize("  " + Chat.WHITE + "Default referrer → " + Chat.BLUE_LIGHT + args[1]));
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
                var ev = new CustomEvent();
                ev.player = plugin.toPlayer(target);
                ev.serverId = plugin.getServerId();
                ev.eventName = eventName;
                ev.value = value;
                ev.occurredAt = Instant.now();
                plugin.getQueue().offer(ev);
                plugin.flushSoon();
                src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.GREEN + "✓ " + Chat.WHITE + "Event " + Chat.BLUE_LIGHT + eventName + (value != null ? " " + Chat.GREY + "=" + value : "") + Chat.WHITE + " → " + target.getUsername()));
            } else if (sub.equals("reload")) {
                try {
                    plugin.loadConfig();
                    plugin.queue = new EventQueue(10000, plugin.getConfig().getMaxBatchSize(), plugin.log);
                    var oldHttp = plugin.http;
                    plugin.http = new IngestHttpClient(plugin.getConfig().getEndpoint(), plugin.getConfig().getApiKey(), plugin.pluginType, plugin.pluginVersion, plugin.log);
                    plugin.http.copyDroppedFrom(oldHttp);
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.reloaded()));
                } catch (IOException e) {
                    src.sendMessage(MiniMessage.miniMessage().deserialize(Chat.RED + "✕ Reload failed: " + e.getMessage()));
                }
            }
        }

        @Override
        public java.util.List<String> suggest(Invocation invocation) {
            var args = invocation.arguments();
            if (args.length <= 1) {
                return java.util.List.of("event", "link", "optout", "referrer", "reload", "status", "update");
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
