package com.useanalyse.core.update;

import com.useanalyse.core.ui.Chat;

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

    /** The version row of {@code /analyse status}: "Up to date" only after a check that worked, "" before one. */
    public static String statusLine(UpdateChecker uc) {
        UpdateChecker.ReleaseInfo r = uc.latestRelease();
        if (r != null && uc.isUpdateAvailable()) return Chat.versionBehind(r.version());
        if (uc.checkFailed()) return Chat.versionUnknown();
        return r == null ? "" : Chat.versionCurrent();
    }

    /** The update notice for a joining admin, or null when there is nothing to say. */
    public static String joinNotice(UpdateChecker uc, boolean notify) {
        if (uc == null || !uc.isUpdateAvailable() || !notify) return null;
        UpdateChecker.ReleaseInfo r = uc.latestRelease();
        return r == null ? null : Chat.updateAvailable(r.version());
    }

    public static void run(UpdateChecker uc, Path target, Consumer<String> send) {
        boolean has = uc.checkForUpdates();
        UpdateChecker.ReleaseInfo r = uc.latestRelease();
        if (r == null || (!has && uc.checkFailed())) {
            send.accept(Chat.checkFailed());
            return;
        }
        if (!has) {
            send.accept(Chat.upToDate(uc.currentVersion()));
            return;
        }
        if (target == null) {
            send.accept(Chat.updateFailed("Couldn't find the plugin file. Download it from useanalyse.com/docs/installation"));
            return;
        }
        send.accept(Chat.downloading(r.version()));
        try {
            send.accept(Chat.downloaded(uc.install(target)));
        } catch (UpdateChecker.UpdateException e) {
            send.accept(Chat.updateFailed(e.getMessage()));
        }
    }
}
