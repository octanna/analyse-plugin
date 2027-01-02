package com.useanalyse.bungeecord;

import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.update.UpdateCommand;
import com.useanalyse.core.util.Referrers;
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
        var notice = UpdateCommand.joinNotice(plugin.updateCheckerIfLoaded(), cfg.isUpdateCheckEnabled() && cfg.isNotifyOnJoin());
        if (notice != null && p.hasPermission("analyse.admin")) {
            AnalyseBungeePlugin.send(p, notice);
        }
        // BungeeCord doesn't know hasPlayedBefore; the backend can enrich.
        pl.textures = textures(p);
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
    /**
     * The skin property from the login profile. BungeeCord's API has no getter
     * for it, so it is read reflectively; other forks just send no skin.
     */
    private static String textures(ProxiedPlayer p) {
        try {
            Object pending = p.getPendingConnection();
            Object profile = pending.getClass().getMethod("getLoginProfile").invoke(pending);
            if (profile == null) return null;
            Object[] properties = (Object[]) profile.getClass().getMethod("getProperties").invoke(profile);
            if (properties == null) return null;
            for (Object property : properties) {
                if ("textures".equals(property.getClass().getMethod("getName").invoke(property))) {
                    return (String) property.getClass().getMethod("getValue").invoke(property);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // No skin: the dashboard looks it up itself.
        }
        return null;
    }

    public void recordQuit(ProxiedPlayer p) {
        var d = plugin.getDispatcher();
        if (d != null) d.quitIfOnline(p.getUniqueId().toString(), () -> plugin.toPlayer(p), "proxy_disconnect");
    }
}
