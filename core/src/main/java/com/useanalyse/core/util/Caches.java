package com.useanalyse.core.util;

import java.util.Map;
import java.util.function.ToLongFunction;

/** Size limit for the small read caches. */
public final class Caches {
    private Caches() {}

    /** Removes the oldest entries until at most {@code max} are left. */
    public static <V> void trim(Map<String, V> map, int max, ToLongFunction<V> age) {
        while (map.size() > max) {
            String oldest = null;
            long at = Long.MAX_VALUE;
            for (Map.Entry<String, V> e : map.entrySet()) {
                long t = age.applyAsLong(e.getValue());
                if (oldest == null || t < at) {
                    oldest = e.getKey();
                    at = t;
                }
            }
            if (oldest == null) return;
            map.remove(oldest);
        }
    }
}
