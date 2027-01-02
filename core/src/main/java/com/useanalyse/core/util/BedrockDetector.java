package com.useanalyse.core.util;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
 *
 * <p>This runs in the join handler on the game thread, so class and method
 * lookups are resolved once per classloader and cached (a failed
 * {@code Class.forName} throws, which is far too slow to repeat per join).</p>
 */
public final class BedrockDetector {
    public static final String JAVA = "java";
    public static final String BEDROCK = "bedrock";

    private static final String GEYSER_API = "org.geysermc.geyser.api.GeyserApi";
    private static final String FLOODGATE_API = "org.geysermc.floodgate.api.FloodgateApi";

    /** Resolved API handles per (class name, loader). {@link #MISSING} marks a lookup that failed. */
    private static final Map<Object, Object> HANDLES = new ConcurrentHashMap<>();
    private static final Object MISSING = new Object();

    private record Key(String className, ClassLoader loader) {}

    /** Static accessor + check method of one API, e.g. GeyserApi.api() + isBedrockPlayer(UUID). */
    private record Handle(Method instance, Method check, Method fallback) {}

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
        return uuid.getMostSignificantBits() == 0L && (uuid.getLeastSignificantBits() >>> 48) == 0x0009L;
    }

    private static boolean viaGeyser(UUID uuid, Supplier<ClassLoader> loader) {
        Handle h = handle(GEYSER_API, loader, "api", "isBedrockPlayer", "connectionByUuid");
        if (h == null) return false;
        try {
            Object instance = h.instance().invoke(null);
            if (instance == null) return false;
            if (h.check() != null) return Boolean.TRUE.equals(h.check().invoke(instance, uuid));
            // Older/newer Geyser API shape: a live connection means Bedrock.
            return h.fallback() != null && h.fallback().invoke(instance, uuid) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean viaFloodgate(UUID uuid, Supplier<ClassLoader> loader) {
        Handle h = handle(FLOODGATE_API, loader, "getInstance", "isFloodgatePlayer", null);
        if (h == null || h.check() == null) return false;
        try {
            Object instance = h.instance().invoke(null);
            if (instance == null) return false;
            return Boolean.TRUE.equals(h.check().invoke(instance, uuid));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Handle handle(String className, Supplier<ClassLoader> loader, String instanceMethod, String checkMethod, String fallbackMethod) {
        ClassLoader cl = null;
        try {
            cl = loader == null ? null : loader.get();
        } catch (Throwable ignored) {
            // fall through to our own loader below
        }
        if (cl == null) cl = BedrockDetector.class.getClassLoader();
        Key key = new Key(className, cl);
        Object cached = HANDLES.get(key);
        if (cached == null) {
            cached = resolve(className, cl, instanceMethod, checkMethod, fallbackMethod);
            HANDLES.put(key, cached);
        }
        return cached == MISSING ? null : (Handle) cached;
    }

    private static Object resolve(String className, ClassLoader cl, String instanceMethod, String checkMethod, String fallbackMethod) {
        try {
            Class<?> api = Class.forName(className, true, cl);
            Method instance = api.getMethod(instanceMethod);
            Method check = null;
            Method fallback = null;
            try { check = api.getMethod(checkMethod, UUID.class); } catch (NoSuchMethodException ignored) { /* older API */ }
            if (fallbackMethod != null) {
                try { fallback = api.getMethod(fallbackMethod, UUID.class); } catch (NoSuchMethodException ignored) { /* newer API */ }
            }
            if (check == null && fallback == null) return MISSING;
            return new Handle(instance, check, fallback);
        } catch (Throwable ignored) {
            return MISSING;
        }
    }
}
