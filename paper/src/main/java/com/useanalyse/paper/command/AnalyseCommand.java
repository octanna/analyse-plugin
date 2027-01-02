package com.useanalyse.paper.command;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import com.useanalyse.core.ui.Chat;
import com.useanalyse.paper.AnalysePaperPlugin;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.List;

public class AnalyseCommand implements BasicCommand {
    private final AnalysePaperPlugin plugin;
    private static final MiniMessage MM = MiniMessage.miniMessage();

    public AnalyseCommand(AnalysePaperPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(CommandSourceStack source, String... args) {
        CommandSender sender = source.getSender();

        if (args.length == 0) {
            for (String line : Chat.helpLines(plugin.getPluginVersion())) sender.sendMessage(MM.deserialize(line));
            return;
        }
        switch (args[0].toLowerCase()) {
            case "status" -> {
                if (!sender.hasPermission("analyse.admin")) {
                    sender.sendMessage(MM.deserialize(Chat.denied()));
                    return;
                }
                var q = plugin.getQueue();
                var cfg = plugin.getAnalyseConfig();
                var http = plugin.getHttpClient();
                var uc = plugin.getUpdateChecker();
                for (String line : Chat.statusLines(plugin.getPluginVersion(), cfg.hasApiKey(), cfg.isConfigured(), http != null && http.isKeyRejected(), q.droppedCount(),
                        http == null ? 0 : http.getDroppedCustomEvents(),
                        uc == null ? "" : com.useanalyse.core.update.UpdateCommand.statusLine(uc))) {
                    sender.sendMessage(MM.deserialize(line));
                }
            }
            case "update" -> {
                if (!sender.hasPermission("analyse.admin")) {
                    sender.sendMessage(MM.deserialize(Chat.denied()));
                    return;
                }
                var uc = plugin.getUpdateChecker();
                if (uc == null || !plugin.getAnalyseConfig().isUpdateCheckEnabled()) {
                    sender.sendMessage(MM.deserialize(Chat.updatesOff()));
                    return;
                }
                sender.sendMessage(MM.deserialize(Chat.checking()));
                runInBackground(sender, () -> com.useanalyse.core.update.UpdateCommand.run(
                        uc, plugin.updateTarget(), msg -> sender.sendMessage(MM.deserialize(msg))));
            }
            case "reload" -> {
                if (!sender.hasPermission("analyse.admin")) {
                    sender.sendMessage(MM.deserialize(Chat.denied()));
                    return;
                }
                plugin.reloadConfig();
                boolean reloaded = plugin.reloadAnalyseConfig();
                sender.sendMessage(MM.deserialize(reloaded ? Chat.reloaded() : Chat.reloadFailed()));
            }
            case "link" -> {
                if (!sender.hasPermission("analyse.admin")) {
                    sender.sendMessage(MM.deserialize(Chat.denied()));
                    return;
                }
                if (args.length < 2) {
                    sender.sendMessage(MM.deserialize(Chat.usage("/analyse link <api-key>")));
                    return;
                }
                String key = args[1];
                boolean saved = plugin.saveConfigValue("api-key", key);
                plugin.getAnalyseConfig().setApiKey(key);
                plugin.applyConfig();
                sender.sendMessage(MM.deserialize(Chat.linked()));
                if (!saved) sender.sendMessage(MM.deserialize(Chat.notSaved()));
                plugin.flushSoon();
            }
            case "referrer" -> {
                if (!sender.hasPermission("analyse.admin")) {
                    sender.sendMessage(MM.deserialize(Chat.denied()));
                    return;
                }
                if (args.length < 2) {
                    sender.sendMessage(MM.deserialize(Chat.usage("/analyse referrer <code>")));
                    return;
                }
                boolean saved = plugin.saveConfigValue("default-referrer", args[1]);
                plugin.getAnalyseConfig().setDefaultReferrer(args[1]);
                sender.sendMessage(MM.deserialize(Chat.referrerSet(args[1])));
                if (!saved) sender.sendMessage(MM.deserialize(Chat.notSaved()));
            }
            case "event" -> {
                if (!sender.hasPermission("analyse.admin")) {
                    sender.sendMessage(MM.deserialize(Chat.denied()));
                    return;
                }
                if (args.length < 2) {
                    sender.sendMessage(MM.deserialize(Chat.eventUsage()));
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
                    if (playerName != null) { sender.sendMessage(MM.deserialize(Chat.eventUsage())); return; }
                    playerName = args[idx]; idx++;
                }
                if (idx < args.length) { sender.sendMessage(MM.deserialize(Chat.eventUsage())); return; }
                org.bukkit.entity.Player target = null;
                if (playerName != null) {
                    @SuppressWarnings("deprecation") var found = plugin.getServer().getPlayerExact(playerName);
                    target = found != null ? found : plugin.getServer().getPlayer(playerName);
                    if (target == null) { sender.sendMessage(MM.deserialize(Chat.playerNotFound(playerName))); return; }
                } else if (sender instanceof org.bukkit.entity.Player p) { target = p; } else { sender.sendMessage(MM.deserialize(Chat.consoleEventUsage())); return; }
                if (!plugin.getDispatcher().offer(new com.useanalyse.core.model.CustomEvent(plugin.toPlayer(target), eventName, value, null))) {
                    sender.sendMessage(MM.deserialize(Chat.eventNotRecorded()));
                    return;
                }
                plugin.flushSoon();
                sender.sendMessage(MM.deserialize(Chat.eventRecorded(eventName, value, target.getName())));
            }
            default -> sender.sendMessage(MM.deserialize(Chat.unknownCommand()));
        }
    }

    /** Blocking work (network) for a command, on the plugin's bounded worker pool. */
    private void runInBackground(CommandSender sender, Runnable task) {
        try {
            plugin.getDispatcher().worker().execute(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            sender.sendMessage(MM.deserialize(Chat.busy()));
        }
    }

    @Override
    public java.util.Collection<String> suggest(CommandSourceStack source, String... args) {
        if (args.length <= 1) {
            return List.of("event", "link", "referrer", "reload", "status", "update");
        }
        if (args.length >= 3 && args[0].equalsIgnoreCase("event")) {
            var online = new ArrayList<String>();
            for (var p : plugin.getServer().getOnlinePlayers()) online.add(p.getName());
            return online;
        }
        return new ArrayList<>();
    }
}
