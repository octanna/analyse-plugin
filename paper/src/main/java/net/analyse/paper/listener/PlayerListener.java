package net.analyse.paper.listener;

import net.analyse.core.model.PlayerJoinEvent;
import net.analyse.core.model.PlayerQuitEvent;
import net.analyse.paper.AnalysePaperPlugin;
import net.analyse.core.ui.Chat;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

import java.time.Instant;
import net.kyori.adventure.text.minimessage.MiniMessage;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class PlayerListener implements Listener {
    private final AnalysePaperPlugin plugin;
    private final Map<String, Instant> joinTimes = new ConcurrentHashMap<>();

    public PlayerListener(AnalysePaperPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        var player = e.getPlayer();
        joinTimes.put(player.getUniqueId().toString(), Instant.now());

        // update notification for ops
        if (plugin.getAnalyseConfig().isNotifyOnJoin() && player.hasPermission("analyse.admin")) {
            var uc = plugin.getUpdateChecker();
            if (uc != null && uc.isUpdateAvailable() && uc.latestRelease() != null) {
                var r = uc.latestRelease();
                player.sendMessage(MiniMessage.miniMessage().deserialize(Chat.updateAvailable(plugin.getPluginVersion(), r.version(), r.htmlUrl())));
            }
        }

        var ev = new PlayerJoinEvent();
        ev.player = plugin.toPlayer(player);
        ev.serverId = plugin.getServerId();
        ev.occurredAt = Instant.now();
        ev.referrer = net.analyse.core.util.Referrers.pick(player.getVirtualHost(), plugin.getAnalyseConfig().getDefaultReferrer());
        ev.referrerReason = net.analyse.core.util.Referrers.unknownReason(player.getVirtualHost(), plugin.getAnalyseConfig().getDefaultReferrer());
        ev.isNew = !player.hasPlayedBefore();
        plugin.getQueue().offer(ev);
        // Fast-path: surface joins in ~1s instead of waiting for the next 30s batch.
        plugin.flushSoon();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        recordQuit(e.getPlayer());
    }

    /** Queues a quit for this player; also called for everyone still online at shutdown. */
    public java.util.Set<String> onlineUuids() { return joinTimes.keySet(); }

    public void recordQuit(org.bukkit.entity.Player player) {
        String key = player.getUniqueId().toString();
        Instant start = joinTimes.remove(key);
        long secs = 0;
        if (start != null) {
            secs = Instant.now().getEpochSecond() - start.getEpochSecond();
        }

        var ev = new PlayerQuitEvent();
        ev.player = plugin.toPlayer(player);
        ev.serverId = plugin.getServerId();
        ev.occurredAt = Instant.now();
        ev.sessionSeconds = secs;
        ev.reason = "quit";
        plugin.getQueue().offer(ev);
        plugin.flushSoon();
    }
}
