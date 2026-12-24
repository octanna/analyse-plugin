package net.analyse.core.update;

import net.analyse.core.ui.Chat;

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * The body of {@code /analyse update}, shared by every platform: check, and
 * if a newer build exists, download it, verify its SHA-256 and write it to
 * {@code target}. Blocking: platforms run it on the worker pool. Messages are
 * MiniMessage strings.
 */
public final class UpdateCommand {
    private UpdateCommand() {}

    /** The version line of {@code /analyse status}: "up to date" only after a check that worked. */
    public static String statusLine(UpdateChecker uc) {
        UpdateChecker.ReleaseInfo r = uc.latestRelease();
        if (r != null && uc.isUpdateAvailable()) return Chat.updateAvailable(uc.currentVersion(), r.version(), r.htmlUrl());
        if (uc.checkFailed()) return Chat.checkFailed(uc.currentVersion());
        return r == null ? Chat.version(uc.currentVersion()) : Chat.upToDate(uc.currentVersion());
    }

    public static void run(UpdateChecker uc, Path target, Consumer<String> send) {
        boolean has = uc.checkForUpdates();
        UpdateChecker.ReleaseInfo r = uc.latestRelease();
        if (r == null || (!has && uc.checkFailed())) {
            send.accept(Chat.RED + "✕ Couldn't check for updates.");
            return;
        }
        if (!has) {
            send.accept("  " + Chat.upToDate(uc.currentVersion()));
            return;
        }
        send.accept("  " + Chat.updateAvailable(uc.currentVersion(), r.version(), r.htmlUrl()));
        if (target == null) {
            send.accept("  " + Chat.updateFailed("Couldn't find the plugin jar. Download it from the link above."));
            return;
        }
        send.accept("  " + Chat.downloading(r.version()));
        try {
            String v = uc.install(target);
            send.accept("  " + Chat.downloaded(v));
        } catch (UpdateChecker.UpdateException e) {
            send.accept("  " + Chat.updateFailed(e.getMessage()));
        }
    }
}
