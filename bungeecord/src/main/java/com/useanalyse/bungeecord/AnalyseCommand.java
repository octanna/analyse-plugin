package com.useanalyse.bungeecord;

import com.useanalyse.core.model.CustomEvent;
import com.useanalyse.core.ui.Chat;
import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.plugin.Command;
import net.md_5.bungee.api.plugin.TabExecutor;

import java.util.ArrayList;
import java.util.List;

/** Mirrors the Velocity /analyse command (status/link/reload/event/referrer/update). */
public class AnalyseCommand extends Command implements TabExecutor {
    private final AnalyseBungeePlugin plugin;

    public AnalyseCommand(AnalyseBungeePlugin plugin) {
        super("analyse");
        this.plugin = plugin;
    }

    private static boolean denied(CommandSender sender) {
        if (!sender.hasPermission("analyse.admin")) {
            AnalyseBungeePlugin.send(sender, Chat.denied());
            return true;
        }
        return false;
    }

    @Override
    public void execute(CommandSender sender, String[] args) {
        if (args.length == 0) {
            for (String line : Chat.helpLines(plugin.getPluginVersion())) AnalyseBungeePlugin.send(sender, line);
            return;
        }
        switch (args[0].toLowerCase()) {
            case "status" -> {
                if (denied(sender)) return;
                var q = plugin.getQueue();
                var cfg = plugin.getAnalyseConfig();
                if (q == null) {
                    AnalyseBungeePlugin.send(sender, Chat.notStarted());
                    return;
                }
                var http = plugin.getHttpClient();
                var uc = plugin.getUpdateChecker();
                for (String line : Chat.statusLines(plugin.getPluginVersion(), cfg.hasApiKey(), cfg.isConfigured(), http != null && http.isKeyRejected(), q.droppedCount(),
                        http == null ? 0 : http.getDroppedCustomEvents(),
                        uc == null ? "" : com.useanalyse.core.update.UpdateCommand.statusLine(uc))) {
                    AnalyseBungeePlugin.send(sender, line);
                }
            }
            case "update" -> {
                if (denied(sender)) return;
                var uc = plugin.getUpdateChecker();
                if (uc == null || !plugin.getAnalyseConfig().isUpdateCheckEnabled()) {
                    AnalyseBungeePlugin.send(sender, Chat.updatesOff());
                    return;
                }
                AnalyseBungeePlugin.send(sender, Chat.checking());
                try { plugin.getDispatcher().worker().execute(() -> com.useanalyse.core.update.UpdateCommand.run(
                        uc, plugin.updateTarget(), msg -> AnalyseBungeePlugin.send(sender, msg))); } catch (java.util.concurrent.RejectedExecutionException ex) { AnalyseBungeePlugin.send(sender, Chat.busy()); }
            }
            case "link" -> {
                if (denied(sender)) return;
                if (args.length < 2) {
                    AnalyseBungeePlugin.send(sender, Chat.usage("/analyse link <api-key>"));
                    return;
                }
                boolean saved = plugin.saveConfigValue("api-key", args[1]);
                plugin.getAnalyseConfig().setApiKey(args[1]);
                plugin.getDispatcher().configure(plugin.getAnalyseConfig());
                AnalyseBungeePlugin.send(sender, Chat.linked());
                if (!saved) AnalyseBungeePlugin.send(sender, Chat.notSaved());
                plugin.flushSoon();
            }
            case "reload" -> {
                if (denied(sender)) return;
                boolean reloaded = plugin.reloadAnalyseConfig();
                AnalyseBungeePlugin.send(sender, reloaded ? Chat.reloaded() : Chat.reloadFailed());
            }
            case "referrer" -> {
                if (denied(sender)) return;
                if (args.length < 2) {
                    AnalyseBungeePlugin.send(sender, Chat.usage("/analyse referrer <code>"));
                    return;
                }
                boolean saved = plugin.saveConfigValue("default-referrer", args[1]);
                plugin.getAnalyseConfig().setDefaultReferrer(args[1]);
                AnalyseBungeePlugin.send(sender, Chat.referrerSet(args[1]));
                if (!saved) AnalyseBungeePlugin.send(sender, Chat.notSaved());
            }
            case "event" -> {
                if (denied(sender)) return;
                if (args.length < 2) {
                    AnalyseBungeePlugin.send(sender, Chat.eventUsage());
                    return;
                }
                String eventName = args[1];
                Double value = null;
                String playerName = null;
                int idx = 2;
                if (idx < args.length) {
                    try { value = Double.parseDouble(args[idx]); idx++; } catch (NumberFormatException ignored) { playerName = args[idx]; idx++; }
                }
                if (idx < args.length) {
                    if (playerName != null) { AnalyseBungeePlugin.send(sender, Chat.eventUsage()); return; }
                    playerName = args[idx]; idx++;
                }
                if (idx < args.length) { AnalyseBungeePlugin.send(sender, Chat.eventUsage()); return; }
                ProxiedPlayer target = null;
                if (playerName != null) {
                    target = plugin.getProxy().getPlayer(playerName);
                    if (target == null) { AnalyseBungeePlugin.send(sender, Chat.playerNotFound(playerName)); return; }
                } else if (sender instanceof ProxiedPlayer pp) { target = pp; } else {
                    AnalyseBungeePlugin.send(sender, Chat.consoleEventUsage());
                    return;
                }
                if (!plugin.getDispatcher().offer(new CustomEvent(plugin.toPlayer(target), eventName, value, null))) {
                    AnalyseBungeePlugin.send(sender, Chat.eventNotRecorded());
                    return;
                }
                plugin.flushSoon();
                AnalyseBungeePlugin.send(sender, Chat.eventRecorded(eventName, value, target.getName()));
            }
            default -> AnalyseBungeePlugin.send(sender, Chat.unknownCommand());
        }
    }

    @Override
    public Iterable<String> onTabComplete(CommandSender sender, String[] args) {
        if (args.length <= 1) {
            return List.of("event", "link", "referrer", "reload", "status", "update");
        }
        if (args.length >= 3 && args[0].equalsIgnoreCase("event")) {
            var online = new ArrayList<String>();
            for (var p : plugin.getProxy().getPlayers()) online.add(p.getName());
            return online;
        }
        return List.of();
    }
}
