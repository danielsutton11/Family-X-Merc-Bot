package com.familyx.mercbot.board;

import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.components.textdisplay.TextDisplay;
import net.dv8tion.jda.api.components.MessageTopLevelComponent;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A board's rows spread over the board message and the fixed page messages under it. */
class BoardPagesTest {

    private static final Instant NOW = Instant.parse("2026-12-13T19:00:00Z");

    private static BoardService.Board board(int targets) {
        var c = new Conditions(Choices.Status.ANY, 30, false, true);
        List<BoardService.Row> rows = new ArrayList<>();
        for (int i = 1; i <= targets; i++) {
            var t = new BoardTarget(i, 1, "C-0011", "ACTIVE", 1, 0, NOW, true, "Circle X", targets,
                    Choices.Attack.HOSPITALIZE, c, null, null, 3_000_000 + i, "Target" + i, 50, 7L, "Okay", null, null,
                    false, false, NOW.minusSeconds(3600), "Offline", null, false, null, 0, false, false, NOW);
            rows.add(new BoardService.Row(t, 1_000_000L, false, null));
        }
        Tier gold = new Tier(1, "Gold", 3, 0, true, false, false, null, null, null, true, false, 2_900_000);
        int shown = Math.min(10, rows.size());
        return new BoardService.Board(gold, rows.subList(0, shown), rows, rows.size() - shown, Map.of(), true, Map.of(), 0);
    }

    /** Everything a set of components says (text and button labels), as one string. */
    private static String text(List<MessageTopLevelComponent> parts) {
        StringBuilder sb = new StringBuilder();
        for (MessageTopLevelComponent p : parts) {
            sb.append(((net.dv8tion.jda.api.utils.data.SerializableData) p).toData().toString()).append('\n');
        }
        return sb.toString();
    }

    @Test
    void rowsElevenToTwentyAndTwentyOneOnGoOnThePageMessages() {
        BoardService.Board b = board(25);
        String page2 = text(BoardService.drawChannelPage(b, 2));
        String page3 = text(BoardService.drawChannelPage(b, 3));
        assertThat(page2).contains("GOLD CONTRACTS · 11–20 OF 25").contains("Target11").contains("Target20")
                .doesNotContain("Target21").doesNotContain("Target10]");
        assertThat(page3).contains("21–25 OF 25").contains("Target25");
        assertThat(text(BoardService.draw(b, 3))).as("everything is in the channel: no See all")
                .doesNotContain("See all").doesNotContain("See the other");
    }

    @Test
    void anUnusedPageMessageIsANearInvisibleLine() {
        List<MessageTopLevelComponent> page3 = BoardService.drawChannelPage(board(12), 3);
        assertThat(page3).singleElement().isInstanceOf(TextDisplay.class);
        assertThat(((TextDisplay) page3.get(0)).getContent()).isEqualTo(BoardService.EMPTY_PAGE);
        BoardService.pageEditData(board(12), 3); // Discord accepts it (non-empty)
    }

    @Test
    void pastThePageMessagesTheRestAreOnThePrivatePages() {
        BoardService.Board b = board(35);
        assertThat(text(BoardService.draw(b, 3))).contains("See the other 5 (page 4 of 4)");
        assertThat(text(BoardService.draw(b, 1))).as("before the page messages exist").contains("See all 35 (page 2 of 4)");
    }
}
