package com.useanalyse.core.http;

import java.net.URI;
import java.util.Locale;

/** URL rules shared by every request that carries the API key. */
public final class Endpoints {
    private Endpoints() {}

    private static final String INGEST_SUFFIX = "/api/v1/ingest";

    /**
     * True when the key may be sent to this URL: {@code https://} with a
     * host, or plain {@code http://} to the loopback interface only (local
     * testing; nothing leaves the machine). Anything else would put the
     * Bearer key on the wire in clear text.
     */
    public static boolean isSecure(String url) {
        if (url == null || url.isBlank()) return false;
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isBlank()) return false;
        if (uri.getUserInfo() != null) return false;
        if (scheme.equals("https")) return true;
        if (!scheme.equals("http")) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("[::1]") || h.equals("::1");
    }

    /** Site root for the read API, derived from the configured ingest endpoint. */
    public static String base(String ingestEndpoint) {
        String base = ingestEndpoint == null ? "" : ingestEndpoint.trim();
        if (base.endsWith(INGEST_SUFFIX)) return base.substring(0, base.length() - INGEST_SUFFIX.length());
        int end = base.length();
        while (end > 0 && base.charAt(end - 1) == '/') end--;
        return base.substring(0, end);
    }
}
