package net.analyse.bungeecord;

import net.analyse.core.model.PlayerJoinEvent;
import net.analyse.core.ui.Chat;
import net.analyse.core.util.Referrers;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.event.PlayerDisconnectEvent;
import net.md_5.bungee.api.event.PostLoginEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.event.EventHandler;


public class BungeePlayerListener implements Listener {
    private final AnalyseBungeePlugin plugin;

    public BungeePlayerListener(AnalyseBungeePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPostLogin(PostLoginEvent e) {
        ProxiedPlayer p = e.getPlayer();
        long now = System.currentTimeMillis();
        var cfg = plugin.getAnalyseConfig();
        var pl = plugin.toPlayer(p);
        plugin.getSessions().joined(pl, now);
        var uc = plugin.updateCheckerIfLoaded();
        if (uc != null && uc.isUpdateAvailable() && cfg.isNotifyOnJoin() && uc.latestRelease() != null && p.hasPermission("analyse.admin")) {
            var r = uc.latestRelease();
            AnalyseBungeePlugin.send(p, Chat.updateAvailable(plugin.getPluginVersion(), r.version(), r.htmlUrl()));
        }
        // BungeeCord doesn't know hasPlayedBefore; the backend can enrich.
        var ev = PlayerJoinEvent.fromHost(pl, Referrers.hostOf(p.getPendingConnection().getVirtualHost()), cfg.getDefaultReferrer(), false);
        ev.occurredAtMs = now;
        plugin.offer(ev);
        plugin.flushSoon();
    }

    @EventHandler
    public void onDisconnect(PlayerDisconnectEvent e) {
        recordQuit(e.getPlayer());
    }

    /** Queues a quit for this player; also called for everyone still online at shutdown. */
    public void recordQuit(ProxiedPlayer p) {
        var d = plugin.getDispatcher();
        if (d != null) d.quitIfOnline(p.getUniqueId().toString(), () -> plugin.toPlayer(p), "proxy_disconnect");
    }
}
