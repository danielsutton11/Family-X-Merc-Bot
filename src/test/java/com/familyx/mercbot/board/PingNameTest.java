package com.familyx.mercbot.board;

import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.request.Choices;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pings link a target's name only when they can be hit now. */
class PingNameTest {

    @Test
    void onlyHittableTargetsLinkToTheirProfile() {
        Instant now = Instant.parse("2026-12-31T19:25:00Z");
        var k = new com.familyx.mercbot.request.Conditions(Choices.Status.AWAY, 20, false, true);
        BoardTarget t = new BoardTarget(1, 1, "C-0025", "ACTIVE", 1, 0, now, true, "ODYSSEY", 30, Choices.Attack.HOSPITALIZE, k,
                null, null, 2523098, "Blin_key_", 71, 7L, "Hospital", now.plusSeconds(45), null, false, false,
                now.minusSeconds(3600), "Offline", null, false, null, 0, false, false, now);
        assertEquals("**Blin\\_key\\_**", PingService.nameOn(new PingService.Back(t, null, false, now.plusSeconds(45)), "Blin_key_"));
        assertTrue(PingService.nameOn(new PingService.Back(t, null, true, null), "Blin_key_").contains("profiles.php?XID=2523098"));
    }
}
