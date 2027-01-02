package com.useanalyse.paper.listener;

import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.update.UpdateCommand;
import com.useanalyse.core.util.Referrers;
import com.useanalyse.paper.AnalysePaperPlugin;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Join and quit only; no per-tick or per-move work. Each handler builds one
 * small event and queues it: referrer parsing, IP and timestamp formatting
 * and JSON all happen later on the flush thread.
 */
public class PlayerListener implements Listener {
    private final AnalysePaperPlugin plugin;

    public PlayerListener(AnalysePaperPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        Player player = e.getPlayer();
        long now = System.currentTimeMillis();
        var cfg = plugin.getAnalyseConfig();
        IngestEvent.Player pl = plugin.toPlayer(player);
        plugin.getSessions().joined(pl, now);

        // update notification for ops (cheap checks first)
        var notice = UpdateCommand.joinNotice(plugin.updateCheckerIfLoaded(), cfg.isUpdateCheckEnabled() && cfg.isNotifyOnJoin());
        if (notice != null && player.hasPermission("analyse.admin")) {
            player.sendMessage(MiniMessage.miniMessage().deserialize(notice));
        }

        for (var property : player.getPlayerProfile().getProperties()) {
            if ("textures".equals(property.getName())) pl.textures = property.getValue();
        }
        PlayerJoinEvent ev = PlayerJoinEvent.fromHost(pl, Referrers.hostOf(player.getVirtualHost()), cfg.getDefaultReferrer(), !player.hasPlayedBefore());
        ev.occurredAtMs = now;
        plugin.offer(ev);
        // Fast path: surface joins in ~1s instead of waiting for the next batch.
        plugin.flushSoon();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        recordQuit(e.getPlayer());
    }

    /** Queues a quit for this player; also called for everyone still online at shutdown. */
    public void recordQuit(Player player) {
        var d = plugin.getDispatcher();
        if (d != null) d.quit(player.getUniqueId().toString(), () -> plugin.toPlayer(player), "quit");
    }
}
