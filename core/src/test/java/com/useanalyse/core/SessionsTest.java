package com.useanalyse.core;

import com.useanalyse.core.model.IngestEvent;
import com.useanalyse.core.model.PlayerQuitEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SessionsTest {
    private static final IngestEvent.Player P = new IngestEvent.Player("u1", "Steve");

    @Test
    void aSecondQuitAfterTheFirstWasSentIsDropped() {
        Sessions s = new Sessions();
        s.joined(P, 1_000);
        PlayerQuitEvent first = s.close("u1", () -> P, "quit", 5_000);
        assertNotNull(first);
        s.retire(first); // the flush thread sent it
        assertNull(s.close("u1", () -> P, "quit", 5_001), "no second quit for the same session");
        assertEquals(0, s.size());
    }

    @Test
    void aRejoinCanQuitAgain() {
        Sessions s = new Sessions();
        s.joined(P, 1_000);
        s.retire(s.close("u1", () -> P, "quit", 2_000));
        s.joined(P, 3_000);
        assertNotNull(s.close("u1", () -> P, "quit", 4_000));
    }

    @Test
    void aPlayerWeNeverSawJoinStillGetsOneQuit() {
        Sessions s = new Sessions();
        assertNotNull(s.close("u1", () -> P, "quit", 2_000));
        assertNull(s.close("u1", () -> P, "quit", 2_001));
    }
}
