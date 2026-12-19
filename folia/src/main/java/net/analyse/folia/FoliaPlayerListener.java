package net.analyse.folia;

import net.analyse.core.model.PlayerJoinEvent;
import net.analyse.core.model.PlayerQuitEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.time.Instant;
import net.analyse.core.ui.Chat;
import net.kyori.adventure.text.minimessage.MiniMessage;

public class FoliaPlayerListener implements Listener {
    private final AnalyseFoliaPlugin plugin;

    public FoliaPlayerListener(AnalyseFoliaPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        var p = e.getPlayer();
        plugin.joinTimes().put(p.getUniqueId().toString(), Instant.now());
        if (plugin.getAnalyseConfig().isNotifyOnJoin() && p.hasPermission("analyse.admin")) {
            var uc = plugin.getUpdateChecker();
            if (uc != null && uc.isUpdateAvailable() && uc.latestRelease() != null) {
                p.sendMessage(MiniMessage.miniMessage().deserialize(Chat.updateAvailable(uc.currentVersion(), uc.latestRelease().version(), uc.latestRelease().htmlUrl())));
            }
        }
        var ev = new PlayerJoinEvent();
        ev.player = plugin.toPlayer(p);
        ev.serverId = plugin.getServerId();
        ev.occurredAt = Instant.now();
        ev.referrer = net.analyse.core.util.Referrers.pick(p.getVirtualHost(), plugin.getAnalyseConfig().getDefaultReferrer());
        ev.referrerReason = net.analyse.core.util.Referrers.unknownReason(p.getVirtualHost(), plugin.getAnalyseConfig().getDefaultReferrer());
        ev.isNew = !p.hasPlayedBefore();
        plugin.getQueue().offer(ev);
        plugin.flushSoon();

    }

    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        recordQuit(e.getPlayer());
    }

    /** Queues a quit for this player; also called for everyone still online at shutdown. */
    public void recordQuit(org.bukkit.entity.Player p) {
        Instant s = plugin.joinTimes().remove(p.getUniqueId().toString());
        long secs = s == null ? 0 : Instant.now().getEpochSecond() - s.getEpochSecond();
        var ev = new PlayerQuitEvent();
        ev.player = plugin.toPlayer(p);
        ev.serverId = plugin.getServerId();
        ev.occurredAt = Instant.now();
        ev.sessionSeconds = secs;
        plugin.getQueue().offer(ev);
        plugin.flushSoon();
    }
}
