package net.analyse.bungeecord;

import net.analyse.core.model.PlayerJoinEvent;
import net.analyse.core.model.PlayerQuitEvent;
import net.analyse.core.ui.Chat;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.event.PlayerDisconnectEvent;
import net.md_5.bungee.api.event.PostLoginEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.event.EventHandler;

import java.time.Instant;

public class BungeePlayerListener implements Listener {
    private final AnalyseBungeePlugin plugin;

    public BungeePlayerListener(AnalyseBungeePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPostLogin(PostLoginEvent e) {
        ProxiedPlayer p = e.getPlayer();
        plugin.joinTimes().put(p.getUniqueId().toString(), Instant.now());
        if (plugin.getAnalyseConfig().isNotifyOnJoin() && p.hasPermission("analyse.admin")) {
            var uc = plugin.getUpdateChecker();
            if (uc != null && uc.isUpdateAvailable() && uc.latestRelease() != null) {
                var r = uc.latestRelease();
                AnalyseBungeePlugin.send(p, Chat.updateAvailable(plugin.getPluginVersion(), r.version(), r.htmlUrl()));
            }
        }
        var ev = new PlayerJoinEvent();
        ev.player = plugin.toPlayer(p);
        ev.serverId = plugin.getServerId();
        ev.occurredAt = Instant.now();
        ev.referrer = net.analyse.core.util.Referrers.pick(p.getPendingConnection().getVirtualHost(), plugin.getAnalyseConfig().getDefaultReferrer());
        ev.referrerReason = net.analyse.core.util.Referrers.unknownReason(p.getPendingConnection().getVirtualHost(), plugin.getAnalyseConfig().getDefaultReferrer());
        ev.isNew = false; // BungeeCord doesn't know hasPlayedBefore — backend can enrich
        plugin.getQueue().offer(ev);
        plugin.flushSoon();
    }

    @EventHandler
    public void onDisconnect(PlayerDisconnectEvent e) {
        recordQuit(e.getPlayer());
    }

    /** Queues a quit for this player; also called for everyone still online at shutdown. */
    public void recordQuit(ProxiedPlayer p) {
        String key = p.getUniqueId().toString();
        Instant start = plugin.joinTimes().remove(key);
        long secs = 0;
        if (start != null) {
            secs = Instant.now().getEpochSecond() - start.getEpochSecond();
        }
        var ev = new PlayerQuitEvent();
        ev.player = plugin.toPlayer(p);
        ev.serverId = plugin.getServerId();
        ev.occurredAt = Instant.now();
        ev.sessionSeconds = secs;
        ev.reason = "proxy_disconnect";
        plugin.getQueue().offer(ev);
        plugin.flushSoon();
    }
}
