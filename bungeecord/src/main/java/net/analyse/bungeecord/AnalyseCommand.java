package net.analyse.bungeecord;

import net.analyse.core.model.CustomEvent;
import net.analyse.core.ui.Chat;
import net.md_5.bungee.api.CommandSender;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.plugin.Command;
import net.md_5.bungee.api.plugin.TabExecutor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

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
                    AnalyseBungeePlugin.send(sender, Chat.RED + "✕ Not initialised");
                    return;
                }
                AnalyseBungeePlugin.send(sender, Chat.statusLine(plugin.getServerId(), cfg.isConfigured(), cfg.getEndpoint(), q.size(), q.capacity(), q.droppedCount()));
                var http = plugin.getHttpClient();
                if (http != null && http.getDroppedCustomEvents() > 0) {
                    AnalyseBungeePlugin.send(sender, "  " + Chat.customEventsRequirePro(http.getDroppedCustomEvents()));
                }
                var uc = plugin.getUpdateChecker();
                if (uc != null) {
                    if (uc.isUpdateAvailable() && uc.latestRelease() != null) {
                        var r = uc.latestRelease();
                        AnalyseBungeePlugin.send(sender, "  " + Chat.updateAvailable(uc.currentVersion(), r.version(), r.htmlUrl()));
                    } else {
                        AnalyseBungeePlugin.send(sender, "  " + Chat.upToDate(uc.currentVersion()));
                    }
                }
            }
            case "update" -> {
                if (denied(sender)) return;
                var uc = plugin.getUpdateChecker();
                if (uc == null || !plugin.getAnalyseConfig().isUpdateCheckEnabled()) {
                    AnalyseBungeePlugin.send(sender, Chat.RED + "✕ Update checker disabled.");
                    return;
                }
                AnalyseBungeePlugin.send(sender, Chat.checking());
                plugin.getProxy().getScheduler().schedule(plugin, () -> {
                    boolean has = uc.checkForUpdates();
                    if (has && uc.latestRelease() != null) {
                        var r = uc.latestRelease();
                        AnalyseBungeePlugin.send(sender, "  " + Chat.updateAvailable(uc.currentVersion(), r.version(), r.htmlUrl()));
                    } else if (uc.latestRelease() != null) {
                        AnalyseBungeePlugin.send(sender, "  " + Chat.upToDate(uc.currentVersion()));
                    } else {
                        AnalyseBungeePlugin.send(sender, Chat.RED + "✕ No release info (offline or no releases yet).");
                    }
                }, 0L, TimeUnit.SECONDS);
            }
            case "link" -> {
                if (denied(sender)) return;
                if (args.length < 2) {
                    AnalyseBungeePlugin.send(sender, Chat.usage("/analyse link <api-key>"));
                    return;
                }
                plugin.saveApiKey(args[1]);
                plugin.reloadAnalyseConfig();
                AnalyseBungeePlugin.send(sender, "  " + Chat.linked());
                plugin.flushSoon();
            }
            case "reload" -> {
                if (denied(sender)) return;
                plugin.reloadAnalyseConfig();
                AnalyseBungeePlugin.send(sender, "  " + Chat.reloaded());
            }
            case "optout" -> AnalyseBungeePlugin.send(sender, Chat.GREEN + "✓ " + Chat.WHITE + "Opted out of analytics for this session. Restart to re-enable.");
            case "referrer" -> {
                if (denied(sender)) return;
                if (args.length < 2) {
                    AnalyseBungeePlugin.send(sender, Chat.usage("/analyse referrer <code>"));
                    return;
                }
                plugin.getAnalyseConfig().setDefaultReferrer(args[1]);
                AnalyseBungeePlugin.send(sender, "  " + Chat.WHITE + "Default referrer → " + Chat.BLUE_LIGHT + args[1]);
            }
            case "event" -> {
                if (denied(sender)) return;
                if (args.length < 2) {
                    AnalyseBungeePlugin.send(sender, Chat.usage("/analyse event <name> [value] [player]"));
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
                    if (playerName != null) { AnalyseBungeePlugin.send(sender, Chat.usage("/analyse event <name> [value] [player]")); return; }
                    playerName = args[idx]; idx++;
                }
                if (idx < args.length) { AnalyseBungeePlugin.send(sender, Chat.usage("/analyse event <name> [value] [player]")); return; }
                ProxiedPlayer target = null;
                if (playerName != null) {
                    target = plugin.getProxy().getPlayer(playerName);
                    if (target == null) { AnalyseBungeePlugin.send(sender, Chat.RED + "✕ Player not found: " + Chat.WHITE + playerName); return; }
                } else if (sender instanceof ProxiedPlayer pp) { target = pp; } else {
                    AnalyseBungeePlugin.send(sender, Chat.usage("/analyse event <name> [value] <player> (console must name a player)"));
                    return;
                }
                var ev = new CustomEvent();
                ev.player = plugin.toPlayer(target);
                ev.serverId = plugin.getServerId();
                ev.eventName = eventName;
                ev.value = value;
                ev.occurredAt = Instant.now();
                plugin.getQueue().offer(ev);
                plugin.flushSoon();
                AnalyseBungeePlugin.send(sender, Chat.GREEN + "✓ " + Chat.WHITE + "Event " + Chat.BLUE_LIGHT + eventName + (value != null ? " " + Chat.GREY + "=" + value : "") + Chat.WHITE + " → " + target.getName());
            }
            default -> AnalyseBungeePlugin.send(sender, Chat.RED + "✕ Unknown subcommand. " + Chat.GREY + "Try " + Chat.BLUE_LIGHT + "/analyse <status|link|update|reload|event>");
        }
    }

    @Override
    public Iterable<String> onTabComplete(CommandSender sender, String[] args) {
        if (args.length <= 1) {
            return List.of("event", "link", "optout", "referrer", "reload", "status", "update");
        }
        if (args.length >= 3 && args[0].equalsIgnoreCase("event")) {
            var online = new ArrayList<String>();
            for (var p : plugin.getProxy().getPlayers()) online.add(p.getName());
            return online;
        }
        return List.of();
    }
}
