package net.analyse.folia;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.analyse.core.ui.Chat;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.List;

/** Mirrors the Paper /analyse command, including /analyse event <name> [value] [player]. */
public class AnalyseCommand implements BasicCommand {
    private final AnalyseFoliaPlugin plugin;
    private static final MiniMessage MM = MiniMessage.miniMessage();

    public AnalyseCommand(AnalyseFoliaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(CommandSourceStack source, String... args) {
        CommandSender sender = source.getSender();

        if (args.length == 0) {
            for (String line : Chat.helpLines("0.1.0")) sender.sendMessage(MM.deserialize(line));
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
                // simplified status – single line

                sender.sendMessage(MM.deserialize(Chat.statusLine(plugin.getServerId(), cfg.isConfigured(), cfg.getEndpoint(), q.size(), q.capacity(), q.droppedCount())));
                var http = plugin.getHttpClient();
                if (http != null && http.getDroppedCustomEvents() > 0) {
                    sender.sendMessage(MM.deserialize("  " + Chat.customEventsRequirePro(http.getDroppedCustomEvents())));
                }
                var uc = plugin.getUpdateChecker();
                if (uc != null) {
                    if (uc.isUpdateAvailable() && uc.latestRelease() != null) sender.sendMessage(MM.deserialize("  " + Chat.updateAvailable(uc.currentVersion(), uc.latestRelease().version(), uc.latestRelease().htmlUrl())));
                    else sender.sendMessage(MM.deserialize("  " + Chat.upToDate(uc.currentVersion())));
                }

            }
            case "update" -> {
                if (!sender.hasPermission("analyse.admin")) {
                    sender.sendMessage(MM.deserialize(Chat.denied()));
                    return;
                }
                var uc = plugin.getUpdateChecker();
                if (uc == null || !plugin.getAnalyseConfig().isUpdateCheckEnabled()) { sender.sendMessage(MM.deserialize(Chat.RED + "✕ Update checker disabled.")); return; }
                sender.sendMessage(MM.deserialize(Chat.checking()));
                plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
                    boolean has = uc.checkForUpdates();
                    if (has && uc.latestRelease() != null) sender.sendMessage(MM.deserialize("  " + Chat.updateAvailable(uc.currentVersion(), uc.latestRelease().version(), uc.latestRelease().htmlUrl())));
                    else if (uc.latestRelease() != null) sender.sendMessage(MM.deserialize("  " + Chat.upToDate(uc.currentVersion())));
                    else sender.sendMessage(MM.deserialize(Chat.RED + "✕ No release info (offline or no releases yet)."));
                });
            }
            case "reload" -> {
                if (!sender.hasPermission("analyse.admin")) { sender.sendMessage(MM.deserialize(Chat.denied())); return; }
                plugin.reloadConfig();
                sender.sendMessage(MM.deserialize("  " + Chat.reloaded()));
            }
            case "link" -> {
                if (!sender.hasPermission("analyse.admin")) { sender.sendMessage(MM.deserialize(Chat.denied())); return; }
                if (args.length < 2) { sender.sendMessage(MM.deserialize(Chat.usage("/analyse link <api-key>"))); return; }
                plugin.getAnalyseConfig().setApiKey(args[1]);
                try { if (plugin.getConfig() != null) { plugin.getConfig().set("api-key", args[1]); plugin.saveConfig(); } } catch (Exception ignored) {}
                plugin.reloadAnalyseConfig();
                sender.sendMessage(MM.deserialize("  " + Chat.linked()));
                plugin.flushSoon();
            }
            case "optout" -> { sender.sendMessage(MM.deserialize(Chat.GREEN + "✓ " + Chat.WHITE + "Opted out of analytics for this session. Restart to re-enable.")); }
            case "referrer" -> {
                if (!sender.hasPermission("analyse.admin")) { sender.sendMessage(MM.deserialize(Chat.denied())); return; }
                if (args.length < 2) { sender.sendMessage(MM.deserialize(Chat.usage("/analyse referrer <code>"))); return; }
                plugin.getAnalyseConfig().setDefaultReferrer(args[1]);
                if (plugin.getConfig() != null) { plugin.getConfig().set("default-referrer", args[1]); try { plugin.saveConfig(); } catch (Exception ignored) {} }
                sender.sendMessage(MM.deserialize("  " + Chat.WHITE + "Default referrer → " + Chat.BLUE_LIGHT + args[1]));
            }
            case "event" -> {
                if (!sender.hasPermission("analyse.admin")) { sender.sendMessage(MM.deserialize(Chat.denied())); return; }
                if (args.length < 2) { sender.sendMessage(MM.deserialize(Chat.usage("/analyse event <name> [value] [player]"))); return; }
                String eventName = args[1];
                Double value = null;
                String playerName = null;
                int idx = 2;
                if (idx < args.length) { try { value = Double.parseDouble(args[idx]); idx++; } catch (NumberFormatException ignored) { playerName = args[idx]; idx++; } }
                if (idx < args.length) { if (playerName != null) { sender.sendMessage(MM.deserialize(Chat.usage("/analyse event <name> [value] [player]"))); return; } playerName = args[idx]; idx++; }
                if (idx < args.length) { sender.sendMessage(MM.deserialize(Chat.usage("/analyse event <name> [value] [player]"))); return; }
                org.bukkit.entity.Player target = null;
                if (playerName != null) {
                    @SuppressWarnings("deprecation") var found = plugin.getServer().getPlayerExact(playerName);
                    target = found != null ? found : plugin.getServer().getPlayer(playerName);
                    if (target == null) { sender.sendMessage(MM.deserialize(Chat.RED + "✕ Player not found: " + Chat.WHITE + playerName)); return; }
                } else if (sender instanceof org.bukkit.entity.Player pl) { target = pl; } else { sender.sendMessage(MM.deserialize(Chat.usage("/analyse event <name> [value] <player> (console must name a player)"))); return; }
                var ev = new net.analyse.core.model.CustomEvent();
                ev.player = plugin.toPlayer(target);
                ev.serverId = plugin.getServerId();
                ev.eventName = eventName;
                ev.value = value;
                ev.occurredAt = java.time.Instant.now();
                plugin.getQueue().offer(ev);
                plugin.flushSoon();
                sender.sendMessage(MM.deserialize(Chat.GREEN + "✓ " + Chat.WHITE + "Event " + Chat.BLUE_LIGHT + eventName + (value != null ? " " + Chat.GREY + "=" + value : "") + Chat.WHITE + " → " + target.getName()));
            }
            default -> sender.sendMessage(MM.deserialize(Chat.RED + "✕ Unknown subcommand. " + Chat.GREY + "Try " + Chat.BLUE_LIGHT + "/analyse <status|update|reload|event>"));
        }
    }

    @Override
    public java.util.Collection<String> suggest(CommandSourceStack source, String... args) {
        if (args.length <= 1) return List.of("event", "link", "optout", "referrer", "reload", "status", "update");
        if (args.length >= 3 && args[0].equalsIgnoreCase("event")) {
            var online = new ArrayList<String>();
            for (var p : plugin.getServer().getOnlinePlayers()) online.add(p.getName());
            return online;
        }
        return new ArrayList<>();
    }
}
