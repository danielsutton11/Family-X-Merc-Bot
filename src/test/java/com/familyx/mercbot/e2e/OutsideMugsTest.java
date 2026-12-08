package com.familyx.mercbot.e2e;

import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.outside.OutsideService;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Outsider mugs only count while the target's faction has a ranked war scheduled or running. */
class OutsideMugsTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;
    static final long TARGET = 2200001;

    @Autowired OutsideService outside;
    @Autowired TargetRepository targetRepo;

    private BoardTarget contractOn(long targetFaction) {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(TARGET, "Tamsin", targetFaction);
        Draft d = draft(REQ_D, "Silver", Choices.Mode.HITS);
        d.hitsInput = 5;
        Contract c = place(d, TARGET);
        assertThat(c.status()).isEqualTo("ACTIVE");
        return targetRepo.forContract(c.id()).getFirst();
    }

    private long events() {
        return jdbc.sql("SELECT count(*) FROM outside_attack_event").query(Long.class).single();
    }

    @Test
    void mugsWithoutARankedWarAreIgnored() {
        BoardTarget t = contractOn(910001);
        outside.hospitalised(t, "Mugged by someone", Instant.now());
        outside.hospitalised(t, "Mugged by <a href = \"profiles.php?XID=3532145\">Brandinia</a>", Instant.now());
        assertThat(events()).isZero();
        // Leaves still count
        outside.hospitalised(t, "Attacked by someone", Instant.now());
        assertThat(events()).isEqualTo(1);
    }

    @Test
    void mugsCountWhileARankedWarIsScheduled() {
        torn.rankedWar(910002, 920002, Instant.now().plus(Duration.ofHours(20)));
        BoardTarget t = contractOn(910002);
        outside.hospitalised(t, "Mugged by someone", Instant.now());
        assertThat(events()).isEqualTo(1);
    }

    @Test
    void playerTargetsWithNoFactionIgnoreMugs() {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(TARGET, "Tamsin", null);
        Draft d = draft(REQ_D, "Silver", Choices.Mode.HITS);
        d.hitsInput = 5;
        Contract c = place(d, TARGET);
        outside.hospitalised(targetRepo.forContract(c.id()).getFirst(), "Mugged by someone", Instant.now());
        assertThat(events()).isZero();
    }
}
