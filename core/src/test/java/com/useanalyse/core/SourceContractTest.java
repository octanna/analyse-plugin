package com.useanalyse.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks across every module's source that no single class can test. Runs from core/. */
class SourceContractTest {
    private static final Path ROOT = Path.of("..");

    private static List<Path> sources() throws IOException {
        try (Stream<Path> files = Files.walk(ROOT)) {
            List<Path> out = files
                    .filter(p -> p.toString().contains("src/main/".replace("/", p.getFileSystem().getSeparator())))
                    .filter(p -> p.toString().endsWith(".java"))
                    .toList();
            assertTrue(out.size() > 20, "found the plugin sources");
            return out;
        }
    }

    private static String read(String path) throws IOException {
        return Files.readString(ROOT.resolve(path));
    }

    private static void assertNoneMatch(String regex) throws IOException {
        Pattern pattern = Pattern.compile(regex);
        for (Path source : sources()) {
            assertFalse(pattern.matcher(Files.readString(source)).find(), source + " matches " + regex);
        }
    }

    @Test
    void everyPlatformStatusShowsTheProNotice() throws IOException {
        for (String path : List.of(
                "paper/src/main/java/com/useanalyse/paper/command/AnalyseCommand.java",
                "folia/src/main/java/com/useanalyse/folia/AnalyseCommand.java",
                "bungeecord/src/main/java/com/useanalyse/bungeecord/AnalyseCommand.java",
                "velocity/src/main/java/com/useanalyse/velocity/AnalyseVelocityPlugin.java")) {
            assertTrue(read(path).contains("Chat.statusLines("), path);
        }
    }

    // Ticks, crosses and warning signs aren't in Minecraft's font.
    @Test
    void messagesUseOnlyCharactersMinecraftCanDraw() throws IOException {
        assertNoneMatch("\"[^\"\\n]*[\\u2190-\\u2BFF][^\"\\n]*\"");
    }

    @Test
    void getStatReadsThroughTheCacheOffTheMainThread() throws IOException {
        String api = read("paper/src/main/java/com/useanalyse/paper/AnalyseAPI.java");
        assertTrue(api.contains("getReadCache().statValue("));
    }

    @Test
    void droppedCustomEventsAreReadFromTheResponseAndExplained() throws IOException {
        String http = read("core/src/main/java/com/useanalyse/core/http/IngestHttpClient.java");
        assertTrue(http.contains("\"dropped_custom_events\""), "response field parsed");
        assertTrue(http.contains("getDroppedCustomEvents()"), "count exposed to commands");
        assertTrue(http.contains("copyDroppedFrom("), "notice survives link and reload");
        assertTrue(http.contains("/api/v1/server/player/"), "getStat reads the Server Read API");
        String chat = read("core/src/main/java/com/useanalyse/core/ui/Chat.java");
        assertTrue(chat.contains("lines.add(customEventsRequirePro(customDropped))"));
        assertTrue(chat.contains("Custom events require Pro"));
        assertFalse(read("paper/src/main/java/com/useanalyse/paper/AnalyseAPI.java").toLowerCase().contains("stub"));
    }


    // The server ends a session once check-ins stop for 3 minutes.
    @Test
    void checkInsAndTheOnlineListKeepSessionsOpen() throws IOException {
        String batch = read("core/src/main/java/com/useanalyse/core/model/BatchEnvelope.java");
        assertTrue(batch.contains("List<String> online"));
        String dispatcher = read("core/src/main/java/com/useanalyse/core/Dispatcher.java");
        assertTrue(Pattern.compile("IDLE_HEARTBEAT_MS\\s*=\\s*25_000").matcher(dispatcher).find(), "idle check-in");
        assertTrue(Pattern.compile("ONLINE_EVERY_MS\\s*=\\s*300_000").matcher(dispatcher).find(), "online list");
        assertTrue(Pattern.compile("env\\.online\\s*=").matcher(dispatcher).find(), "online list is sent");
        for (String path : List.of(
                "paper/src/main/java/com/useanalyse/paper/AnalysePaperPlugin.java",
                "folia/src/main/java/com/useanalyse/folia/AnalyseFoliaPlugin.java",
                "velocity/src/main/java/com/useanalyse/velocity/AnalyseVelocityPlugin.java")) {
            assertTrue(Pattern.compile("new Dispatcher\\(.*sessions, log\\)").matcher(read(path)).find(), path);
        }
    }

}
