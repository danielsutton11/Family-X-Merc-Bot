package com.familyx.mercbot.e2e;

import com.familyx.mercbot.contract.TestContracts;
import com.familyx.mercbot.payment.InvoiceRepository;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.settings.BotSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Test contracts (scope doc 11.1): kept away from mercs, money, stats and pings, and cleared after. */
class TestContractsTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;      // a tester
    static final long OTHER = 2000002, OTHER_D = 7000002;  // not a tester
    static final long VEXA = 2100001, VEXA_D = 7100001;
    static final long TAMSIN = 2200001;
    static final Instant T20 = Instant.now().minus(Duration.ofMinutes(20));

    @Autowired TestContracts tests;
    @Autowired InvoiceRepository invoiceRepo;

    @BeforeEach
    void world() {
        requester(REQ, REQ_D, "Tester", null);
        requester(OTHER, OTHER_D, "Other", null);
        merc(VEXA, VEXA_D, "Vexa", CAPX);
        target(TAMSIN, "Tamsin", null);
        settings.set(BotSettings.TESTERS, List.of(REQ_D), 0);
    }

    private Contract placeTest(long requesterDiscord) {
        Draft d = draft(requesterDiscord, "Gold", Choices.Mode.HITS);
        d.hitsInput = 2;
        d.test = true;
        return place(d, TAMSIN);
    }

    @Test
    void aTesterGetsATestContractStraightAwayWithATNumber() {
        Contract c = placeTest(REQ_D);
        assertThat(c.test()).isTrue();
        assertThat(c.ref()).startsWith("T-");
        assertThat(c.status()).as("no approval wait").isEqualTo("ACTIVE");
    }

    @Test
    void someoneWhoIsntATesterGetsARealOne() {
        Contract c = live(placeTest(OTHER_D));
        assertThat(c.test()).isFalse();
        assertThat(c.ref()).doesNotStartWith("T-");
    }

    @Test
    void itNeverShowsOnATierBoardAndPingsNobody() {
        Contract c = placeTest(REQ_D);
        placedAgo(c, Duration.ofMinutes(30));
        clock.tick();
        boards.refresh();
        assertThat(board("Gold").all()).noneMatch(r -> r.target().contractId() == c.id());
        verify(pings, never()).newContract(any(), anyString(), anyString(), anyString());
    }

    @Test
    void aRealHitOnItsTargetIsntCounted() {
        Contract c = placeTest(REQ_D);
        placedAgo(c, Duration.ofMinutes(30));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isZero();
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
    }

    @Test
    void aSimulatedHitIsBilledButPaysNobodyAndTheInvoiceIsLeftAlone() {
        Contract c = placeTest(REQ_D);
        placedAgo(c, Duration.ofMinutes(30));
        String out = hitService.simulate(reload(c), rowId(c, TAMSIN), VEXA, false);
        assertThat(out).startsWith("🧪");
        assertThat(rows("SELECT accepted, is_test, billed_amount FROM hit")).singleElement().satisfies(h -> assertThat(h)
                .containsEntry("accepted", true).containsEntry("is_test", true));
        assertThat(count("SELECT count(*) FROM hit_share")).as("no merc shares").isZero();
        assertThat(dms.to(VEXA_D, "")).as("no DMs to the merc").isEmpty();

        // Real contracts only, everywhere money is counted.
        assertThat(count("SELECT count(*) FROM hit WHERE accepted AND NOT is_test")).isZero();

        hitService.simulate(reload(c), rowId(c, TAMSIN), VEXA, false);
        clock.tick();
        assertThat(reload(c).status()).isEqualTo("COMPLETED");
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        long invoiceId = one("SELECT id FROM invoice WHERE contract_id = ?", Long.class, c.id());
        jdbc.sql("UPDATE invoice SET due_at = now() - interval '1 day' WHERE id = ?").param(invoiceId).update();
        assertThat(invoiceRepo.overdueUnreminded()).as("never chased").isEmpty();
        assertThat(invoiceRepo.open(50)).as("never matched to a deposit").isEmpty();
        assertThat(invoiceRepo.unpaid().count()).isZero();
        assertThat(count("SELECT count(*) FROM reputation_event")).isZero();
    }

    @Test
    void simulatingOnARealContractIsRefused() {
        Contract c = live(placeHits(OTHER_D, "Gold", 1, TAMSIN));
        assertThat(hitService.simulate(c, rowId(c, TAMSIN), VEXA, false)).startsWith("❌");
        assertThat(count("SELECT count(*) FROM hit")).isZero();
    }

    @Test
    void testContractsAreDeletedADayAfterTheyEndOrAllAtOnce() {
        Contract old = placeTest(REQ_D);
        placedAgo(old, Duration.ofMinutes(30));
        hitService.simulate(reload(old), rowId(old, TAMSIN), VEXA, false);
        jdbc.sql("UPDATE contract SET status = 'ENDED', ended_at = now() - interval '25 hours' WHERE id = ?")
                .param(old.id()).update();
        Contract running = placeTest(REQ_D);
        Contract real = live(placeHits(OTHER_D, "Gold", 1, TAMSIN));

        tests.sweep();
        assertThat(contracts.find(old.id())).as("ended a day ago: gone").isEmpty();
        assertThat(count("SELECT count(*) FROM hit")).isZero();
        assertThat(contracts.find(running.id())).as("still running: kept").isPresent();

        assertThat(tests.deleteAll(REQ_D)).isEqualTo(1);
        assertThat(contracts.find(running.id())).isEmpty();
        assertThat(contracts.find(real.id())).as("real contracts untouched").isPresent();
    }
}
