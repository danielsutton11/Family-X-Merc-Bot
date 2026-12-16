package com.familyx.mercbot.board;

import com.familyx.mercbot.board.BoardRules.Verdict;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The board's verdict history stores only changes now. Hits are judged on it, so it must answer
 * exactly as the old every-refresh history did wherever that one had an answer.
 */
class VerdictHistoryTest {

    /** The previous implementation: an entry every refresh, older ones trimmed. */
    private static final class OldHistory {
        final ArrayDeque<Map.Entry<Instant, Verdict>> h = new ArrayDeque<>();

        void record(Instant now, Verdict v) {
            h.addLast(Map.entry(now, v));
            while (!h.isEmpty() && h.peekFirst().getKey().isBefore(now.minus(Duration.ofMinutes(5))) && h.size() > 1) {
                h.pollFirst();
            }
        }

        Optional<Verdict> at(Instant at) {
            Verdict found = null;
            for (Map.Entry<Instant, Verdict> e : h) {
                if (e.getKey().isAfter(at)) {
                    break;
                }
                found = e.getValue();
            }
            return Optional.ofNullable(found);
        }
    }

    @Test
    void answersAsTheOldHistoryDidWhileStoringOnlyChanges() {
        Random random = new Random(42);
        Verdict[] kinds = {Verdict.SHOW, Verdict.NOT_YET, Verdict.HIDDEN_REVIVABLE, Verdict.HIDDEN_ONLINE};
        BoardService.VerdictHistory now = new BoardService.VerdictHistory();
        OldHistory old = new OldHistory();
        Instant t = Instant.parse("2026-12-16T12:00:00Z");
        Verdict v = Verdict.SHOW;
        java.util.TreeMap<Instant, Verdict> truth = new java.util.TreeMap<>(); // every refresh ever
        for (int step = 0; step < 2_000; step++) {
            t = t.plusSeconds(2); // a board refresh every 2 s
            if (random.nextInt(20) == 0) {
                v = kinds[random.nextInt(kinds.length)]; // changes now and then
            }
            now.record(t, v);
            old.record(t, v);
            truth.put(t, v);
            for (int q = 0; q < 5; q++) {
                Instant at = t.minusSeconds(random.nextInt(400)); // inside and outside the 5-minute window
                Optional<Verdict> got = now.at(at);
                Optional<Verdict> before = old.at(at);
                String where = "step " + step + ", " + Duration.between(at, t).toSeconds() + " s back";
                if (before.isPresent()) {
                    assertThat(got).as(where + ": same as before").isEqualTo(before);
                }
                if (at.isBefore(t.minus(Duration.ofMinutes(5)))) {
                    assertThat(got).as(where + ": outside the window").isEmpty();
                } else {
                    var e = truth.floorEntry(at);
                    assertThat(got).as(where + ": how it really stood")
                            .isEqualTo(e == null ? Optional.empty() : Optional.of(e.getValue()));
                }
            }
        }
    }

    @Test
    void keepsFewEntriesWhenNothingChanges() throws Exception {
        BoardService.VerdictHistory h = new BoardService.VerdictHistory();
        Instant t = Instant.parse("2026-12-16T12:00:00Z");
        for (int i = 0; i < 1_000; i++) {
            h.record(t.plusSeconds(2L * i), Verdict.SHOW);
        }
        var field = BoardService.VerdictHistory.class.getDeclaredField("changes");
        field.setAccessible(true);
        assertThat((ArrayDeque<?>) field.get(h)).hasSize(1);
        assertThat(h.at(t.plusSeconds(1_990))).contains(Verdict.SHOW);
        assertThat(h.at(t.plusSeconds(100))).as("older than the 5-minute window").isEmpty();
    }
}
