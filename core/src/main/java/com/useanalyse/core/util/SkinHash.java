package com.useanalyse.core.util;

import com.useanalyse.core.json.Json;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The skin's texture hash, read from the "textures" property of a game profile. */
public final class SkinHash {
    private static final Pattern URL =
        Pattern.compile("https?://textures\\.minecraft\\.net/texture/([0-9a-f]{40,64})");

    private SkinHash() {}

    /** Null when the player has no skin of their own or the value can't be read. */
    public static String of(String textures) {
        if (textures == null) return null;
        try {
            String json = new String(Base64.getDecoder().decode(textures), StandardCharsets.UTF_8);
            String url = Json.str(Json.path(Json.parse(json), "textures", "SKIN"), "url");
            if (url == null) return null;
            Matcher m = URL.matcher(url);
            return m.matches() ? m.group(1) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
