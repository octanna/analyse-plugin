package com.useanalyse.folia;

import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.update.UpdateCommand;
import com.useanalyse.core.util.Referrers;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/** Join and quit only. Handlers run on the player's region thread and only queue an event. */
public class FoliaPlayerListener implements Listener {
    private final AnalyseFoliaPlugin plugin;

    public FoliaPlayerListener(AnalyseFoliaPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(org.bukkit.event.player.PlayerJoinEvent e) {
        Player p = e.getPlayer();
        long now = System.currentTimeMillis();
        var cfg = plugin.getAnalyseConfig();
        var pl = plugin.toPlayer(p);
        plugin.getSessions().joined(pl, now);
        var notice = UpdateCommand.joinNotice(plugin.updateCheckerIfLoaded(), cfg.isUpdateCheckEnabled() && cfg.isNotifyOnJoin());
        if (notice != null && p.hasPermission("analyse.admin")) {
            p.sendMessage(MiniMessage.miniMessage().deserialize(notice));
        }
        for (var property : p.getPlayerProfile().getProperties()) {
            if ("textures".equals(property.getName())) pl.textures = property.getValue();
        }
        var ev = PlayerJoinEvent.fromHost(pl, Referrers.hostOf(p.getVirtualHost()), cfg.getDefaultReferrer(), !p.hasPlayedBefore());
        ev.occurredAtMs = now;
        plugin.offer(ev);
        plugin.flushSoon();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        recordQuit(e.getPlayer());
    }

    /** Queues a quit for this player; also called for everyone still online at shutdown. */
    public void recordQuit(Player p) {
        var d = plugin.getDispatcher();
        if (d != null) d.quit(p.getUniqueId().toString(), () -> plugin.toPlayer(p), "quit");
    }
}
