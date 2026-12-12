package net.analyse.core.util;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Detects Bedrock players who join through Geyser — directly, or linked via
 * Floodgate — without a compile-time dependency on either API.
 *
 * <p>Platform plugins isolate classloaders, so {@code Class.forName} from our
 * own loader usually cannot see Geyser/Floodgate classes. Adapters therefore
 * supply the other plugin's classloader (resolved from the platform plugin
 * manager, {@code null} when that plugin is absent). Detection order:</p>
 * <ol>
 *   <li>Floodgate UUID namespace: {@code 00000000-0000-0000-0009-…}. Floodgate
 *       assigns Bedrock players UUIDs in this range, so it is definitive on
 *       its own — including on backends behind a proxy, where the Floodgate
 *       API itself (living on the proxy) cannot be loaded.</li>
 *   <li>Geyser API: {@code GeyserApi.api().isBedrockPlayer(uuid)}</li>
 *   <li>Floodgate API: {@code FloodgateApi.getInstance().isFloodgatePlayer(uuid)}</li>
 *   <li>Geyser's default "." name prefix. Java usernames are
 *       {@code [A-Za-z0-9_]{3,16}}, so a leading dot can only come from
 *       Geyser — the prefix alone is unambiguous.</li>
 * </ol>
 * <p>Every reflection failure degrades to the next signal; the default is
 * {@code "java"}, so Java-only servers are unaffected.</p>
 */
public final class BedrockDetector {
    public static final String JAVA = "java";
    public static final String BEDROCK = "bedrock";

    private static final String GEYSER_API = "org.geysermc.geyser.api.GeyserApi";
    private static final String FLOODGATE_API = "org.geysermc.floodgate.api.FloodgateApi";

    private BedrockDetector() {}

    /** Returns {@code "bedrock"} or {@code "java"} for ingest payloads. */
    public static String clientType(UUID uuid, String playerName,
                                    Supplier<ClassLoader> geyserLoader,
                                    Supplier<ClassLoader> floodgateLoader) {
        return isBedrock(uuid, playerName, geyserLoader, floodgateLoader) ? BEDROCK : JAVA;
    }

    public static boolean isBedrock(UUID uuid, String playerName,
                                    Supplier<ClassLoader> geyserLoader,
                                    Supplier<ClassLoader> floodgateLoader) {
        if (uuid != null && isFloodgateUuid(uuid)) return true;
        if (uuid != null && viaGeyser(uuid, geyserLoader)) return true;
        if (uuid != null && viaFloodgate(uuid, floodgateLoader)) return true;
        return playerName != null && playerName.startsWith(".");
    }

    /** Floodgate's Bedrock UUID namespace: {@code 00000000-0000-0000-0009-…}. */
    static boolean isFloodgateUuid(UUID uuid) {
        return uuid.toString().startsWith("00000000-0000-0000-0009-");
    }

    private static boolean viaGeyser(UUID uuid, Supplier<ClassLoader> loader) {
        try {
            Class<?> api = load(GEYSER_API, loader);
            if (api == null) return false;
            Object instance = api.getMethod("api").invoke(null);
            if (instance == null) return false;
            try {
                Object result = api.getMethod("isBedrockPlayer", UUID.class).invoke(instance, uuid);
                return Boolean.TRUE.equals(result);
            } catch (NoSuchMethodException ignored) {
                // Older/newer Geyser API shape: a live connection means Bedrock.
                Object conn = api.getMethod("connectionByUuid", UUID.class).invoke(instance, uuid);
                return conn != null;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean viaFloodgate(UUID uuid, Supplier<ClassLoader> loader) {
        try {
            Class<?> api = load(FLOODGATE_API, loader);
            if (api == null) return false;
            Object instance = api.getMethod("getInstance").invoke(null);
            if (instance == null) return false;
            Object result = api.getMethod("isFloodgatePlayer", UUID.class).invoke(instance, uuid);
            return Boolean.TRUE.equals(result);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Class<?> load(String name, Supplier<ClassLoader> loader) {
        ClassLoader cl = null;
        try {
            cl = loader == null ? null : loader.get();
        } catch (Throwable ignored) {
            // fall through to our own loader below
        }
        try {
            return Class.forName(name, true, cl != null ? cl : BedrockDetector.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }
}
