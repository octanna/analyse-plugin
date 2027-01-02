package com.useanalyse.core;

import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerJoinEvent;
import com.useanalyse.core.util.SkinHash;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class SkinHashTest {
    private static final String HASH = "a".repeat(64);

    private static String textures(String json) {
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String skin(String url) {
        return textures("{\"textures\":{\"SKIN\":{\"metadata\":{\"model\":\"slim\"},\"url\":\"" + url + "\"}}}");
    }

    @Test
    void readsTheSkinHash() {
        assertEquals(HASH, SkinHash.of(skin("http://textures.minecraft.net/texture/" + HASH)));
    }

    @Test
    void ignoresEverythingElse() {
        assertNull(SkinHash.of(null));
        assertNull(SkinHash.of("not base64 !"));
        assertNull(SkinHash.of(textures("nonsense")));
        assertNull(SkinHash.of(textures("{\"textures\":{}}")));
        assertNull(SkinHash.of(skin("http://example.com/texture/" + HASH)));
    }

    @Test
    void joinsCarryTheHash() {
        var player = new IngestEvent.Player("u", "Steve");
        player.textures = skin("http://textures.minecraft.net/texture/" + HASH);
        var json = new StringBuilder();
        new PlayerJoinEvent(player, null, false).writeJson(json);
        assertTrue(json.toString().contains("\"skin\":\"" + HASH + "\""), json.toString());
    }
}
