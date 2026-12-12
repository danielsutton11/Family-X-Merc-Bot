package com.familyx.mercbot.board;

import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.tier.TierRepository.Tier;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class BoardRowTextTest {

    private static final Instant NOW = Instant.parse("2026-12-12T14:00:00Z");

    private static BoardService.Row row(boolean claimed) {
        var c = new Conditions(Choices.Status.ANY, 30, false, true);
        var t = new BoardTarget(1, 1, "C-0007", "ACTIVE", 1, 0, NOW, true, "Chaos Theory", 10,
                Choices.Attack.HOSPITALIZE, c, null, null, 3368346, "Kyle992", 61, 7L, "Okay", null, null, false,
                false, NOW.minusSeconds(3600), "Offline", null, false, null, 0, false, false, NOW);
        var claim = claimed ? new ClaimRepository.OpenClaim(1, 1, 2087183, "Hoezey", NOW, NOW.minusSeconds(30),
                NOW.plusSeconds(150)) : null;
        return new BoardService.Row(t, 205_000_000L, false, claim);
    }

    private static BoardService.Board board(BoardService.Row r) {
        Tier silver = new Tier(1, "Silver", 2, 0, false, false, false, null, null, null, true, false, 1_000_000);
        return new BoardService.Board(silver, List.of(r), List.of(r), 0, Map.of(), true, Map.of(), 0);
    }

    @Test
    void claimedRowIsFadedLockedAndTheNameIsBehindASpoiler() {
        var r = row(true);
        String text = BoardService.rowText(board(r), r, NOW);
        String[] lines = text.split("\n");
        assertThat(lines).allMatch(l -> l.startsWith("-# "), "every line small and grey");
        assertThat(lines[0]).startsWith("-# 🔒 ||[**Kyle992**](https://www.torn.com/page.php?sid=attack&user2ID=3368346)||");
    }

    @Test
    void freeRowIsUnchanged() {
        var r = row(false);
        String text = BoardService.rowText(board(r), r, NOW);
        assertThat(text).startsWith("[**Kyle992**](https://www.torn.com/page.php?sid=attack&user2ID=3368346) [3368346]");
        assertThat(text).doesNotContain("||").doesNotContain("🔒");
    }

    @Test
    void namesWithUnderscoresShowAsTheyAre() {
        assertThat(BoardService.linkText("Avryll_Evelyn")).isEqualTo("Avryll_Evelyn").doesNotContain("\\");
        assertThat(BoardService.linkText("hu_76")).isEqualTo("hu_76");
        // At the edges an underscore could start italics: an invisible space stops that.
        assertThat(BoardService.linkText("_Ryomen_").replace("\u200B", "")).isEqualTo("_Ryomen_");
        assertThat(BoardService.linkText("_Ryomen_")).startsWith("\u200B_\u200B");
        assertThat(BoardService.linkText("-Ryomen-Sukuna-")).isEqualTo("-Ryomen-Sukuna-");
    }

    @Test
    void factionRowDoesntSayFaction() {
        var r = row(false);
        assertThat(BoardService.rowText(board(r), r, NOW).split("\n")[0]).endsWith("· Chaos Theory");
    }
}
