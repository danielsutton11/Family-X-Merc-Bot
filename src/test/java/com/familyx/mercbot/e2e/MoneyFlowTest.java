package com.familyx.mercbot.e2e;

import com.familyx.mercbot.payment.InvoiceService.PayOutcome;
import com.familyx.mercbot.payment.InvoiceService.PayResult;
import com.familyx.mercbot.payout.PayoutRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.familyx.mercbot.hit.HitRepository;
import com.familyx.mercbot.hit.TornAttack;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 2: money end to end, from request to credited share. Gold is $2.9m a hit, Silver $2.4m,
 * the faction cut 1%, and the unclaimed split 75% starter / 25% joiners (V2 and setting defaults).
 */
class MoneyFlowTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;
    static final long VEXA = 2100001, VEXA_D = 7100001;   // Capacity X merc
    static final long SHADE = 2100002, SHADE_D = 7100002; // Med X merc
    static final long TAMSIN = 2200001, GRIMLY = 2200002;
    static final Instant T20 = Instant.now().minus(Duration.ofMinutes(20));

    @Autowired HitRepository hitRepo;
    @Autowired com.familyx.mercbot.payment.InvoiceRepository invoiceRepo;

    @BeforeEach
    void world() {
        requester(REQ, REQ_D, "Requester", null);
        merc(VEXA, VEXA_D, "Vexa", CAPX);
        merc(SHADE, SHADE_D, "Shade", MEDX);
        target(TAMSIN, "Tamsin", null);
        target(GRIMLY, "Gr1mly", null);
    }

    /** A live Gold contract on {@code targets}, placed 30 minutes ago. */
    private Contract gold(int hits, long... targets) {
        Contract c = live(placeHits(REQ_D, "Gold", hits, targets));
        placedAgo(c, Duration.ofMinutes(30));
        return reload(c);
    }

    private Map<String, Object> invoiceFor(Contract c) {
        List<Map<String, Object>> list = rows("SELECT * FROM invoice WHERE contract_id = ? ORDER BY id", c.id());
        assertThat(list).as("invoices for " + c.ref()).hasSize(1);
        return list.get(0);
    }

    /** End now, then let the final-invoice hold pass. */
    private Map<String, Object> endAndInvoice(Contract c) {
        endNow(c);
        assertThat(count("SELECT count(*) FROM invoice WHERE contract_id = ?", c.id())).as("held").isZero();
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        return invoiceFor(c);
    }

    /** A leader marks it paid; the payee then puts the money in the mercs pool, which the deposit check sees. */
    private String payInFull(Map<String, Object> inv) {
        long total = ((Number) inv.get("total")).longValue();
        long id = ((Number) inv.get("id")).longValue();
        assertThat(invoices.payByHand(id, total, LEADER_DISCORD).recorded()).isTrue();
        String newsId = torn.deposit(CAPX, REQ, POOL_ACCOUNT, total);
        news.tick();
        assertThat(one("SELECT news_id FROM deposit_check WHERE invoice_id = ?", String.class, id))
                .as("deposit checked against the payment").isEqualTo(newsId);
        return newsId;
    }

    // ------------------------------------------------------------------ the whole road

    @Test
    void soloGoldHitFromRequestToCreditedShare() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        assertThat(c.status()).as("outsider waits for approval").isEqualTo("PENDING_APPROVAL");
        c = approve(c);
        // No contract thread in the tests (no Discord), so requester messages fall back to a DM.
        assertThat(dms.to(REQ_D, "Approved and live")).hasSize(1);
        placedAgo(c, Duration.ofMinutes(30));

        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(rows("SELECT billed_amount, accepted FROM hit")).singleElement()
                .satisfies(h -> assertThat(h).containsEntry("billed_amount", 2_900_000L).containsEntry("accepted", true));
        assertThat(rows("SELECT merc_id, role, amount, state FROM hit_share")).singleElement().satisfies(s -> assertThat(s)
                .containsEntry("merc_id", VEXA).containsEntry("role", "STARTER").containsEntry("amount", 2_871_000L)
                .containsEntry("state", "PENDING"));
        clock.run(); // its one hit is done: the clock completes it
        assertThat(reload(c).status()).isEqualTo("COMPLETED");
        assertThat(one("SELECT final_pending FROM contract", Boolean.class)).as("invoice held").isTrue();
        assertThat(count("SELECT count(*) FROM invoice")).isZero();
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        Map<String, Object> inv = invoiceFor(c);
        assertThat(inv).containsEntry("total", 2_900_000L).containsEntry("kind", "FINAL")
                .containsEntry("status", "OPEN");
        assertThat(dms.to(REQ_D).stream().filter(RecordingDms.Sent::withFile).toList())
                .as("invoice DM with the spreadsheet").hasSize(1);

        payInFull(inv);
        assertThat(one("SELECT status FROM invoice", String.class)).isEqualTo("PAID");
        assertThat(dms.to(REQ_D, "Paid in full")).hasSize(1);
        assertThat(one("SELECT state FROM hit_share", String.class)).isEqualTo("OWED");
        assertThat(dms.to(VEXA_D, "now owed to you")).hasSize(1);

        PayoutRepository.Payout p = payouts.generate(CAPX, LEADER_DISCORD).orElseThrow();
        // Capacity X pays from the mercs pool account, so the string also takes the total off it.
        assertThat(payouts.payoutString(p.id())).isEqualTo("[[" + VEXA + ",2871000],[2311136,-2871000]]");

        torn.deposit(CAPX, 3_000_000 + CAPX, VEXA, 2_871_000); // the payment script credits Vexa
        news.tick();
        assertThat(one("SELECT state FROM hit_share", String.class)).isEqualTo("CREDITED");
        assertThat(one("SELECT status FROM payout", String.class)).isEqualTo("DONE");
        assertThat(dms.to(VEXA_D, "added to your faction balance")).hasSize(1);
        moneyAddsUp();
    }

    @Test
    void joinerSplitsSeventyFiveTwentyFiveAfterTheFactionCut() {
        Contract c = gold(1, TAMSIN);
        Instant start = T20;
        torn.attack(CAPX, VEXA, TAMSIN, "Hospitalized", start, start.plusSeconds(40), true, "fightA");
        torn.attack(MEDX, SHADE, TAMSIN, "Assist", start.plusSeconds(5), start.plusSeconds(40), true, "fightB");
        pollAttacks();

        Map<Long, Long> byMerc = new java.util.HashMap<>();
        rows("SELECT merc_id, amount FROM hit_share").forEach(r ->
                byMerc.put(((Number) r.get("merc_id")).longValue(), ((Number) r.get("amount")).longValue()));
        assertThat(byMerc).containsEntry(VEXA, 2_153_250L).containsEntry(SHADE, 717_750L); // 2,871,000 × 75 / 25
        assertThat(one("SELECT joiners FROM hit", Integer.class)).isEqualTo(1);
        moneyAddsUp();
    }

    @Test
    void goldHitWithoutStrickenIsBilledAtSilver() {
        Contract c = gold(1, TAMSIN);
        torn.attack(CAPX, VEXA, TAMSIN, "Hospitalized", T20, T20.plusSeconds(30), false, null);
        pollAttacks();
        Map<String, Object> hit = rows("SELECT billed_amount, downgrade_reason, billed_tier_id FROM hit").get(0);
        assertThat(hit).containsEntry("billed_amount", 2_400_000L).containsEntry("billed_tier_id", tierId("Silver"));
        assertThat((String) hit.get("downgrade_reason")).isNotBlank();
    }

    @Test
    void hitStartedJustBeforeEndNowIsOnTheOneFinalInvoice() {
        Contract c = gold(1, TAMSIN, GRIMLY);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        endNow(c);
        pollAttacks();
        assertThat(count("SELECT count(*) FROM invoice")).as("held").isZero();

        // Seven minutes on: a fight that started a second before the end has only now reached Med X's log.
        endedAgo(c, Duration.ofMinutes(7));
        Instant end = reload(c).endedAt();
        torn.attack(MEDX, SHADE, GRIMLY, "Hospitalized", end.minusSeconds(1), end.plusSeconds(60), true, null);
        pollAttacks();

        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(2);
        assertThat(invoiceFor(c)).containsEntry("total", 5_800_000L);
        moneyAddsUp();
    }

    @Test
    void attackStartedAfterTheEndIsRejectedAndNeverBilled() {
        Contract c = gold(1, TAMSIN);
        endNow(c);
        endedAgo(c, Duration.ofMinutes(5));
        Instant after = reload(c).endedAt().plusSeconds(settings.claimLockSeconds() + 60); // past the grace
        torn.attack(CAPX, VEXA, TAMSIN, "Hospitalized", after, after.plusSeconds(30), true, null);
        pollAttacks();
        assertThat(rows("SELECT accepted, reject_reason FROM hit")).singleElement().satisfies(h -> assertThat(h)
                .containsEntry("accepted", false).containsEntry("reject_reason", "contract paused or ended"));
        assertThat(dms.to(VEXA_D, "wasn't billed")).hasSize(1);
        moneyAddsUp();
    }

    @Test
    void finalInvoiceWaitsWhileAFactionLogCantBeRead() {
        torn.failingFactions.add(MEDX); // Med X's leader keys lost faction access
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(1);
        endNow(c);
        endedAgo(c, Duration.ofMinutes(15));
        pollAttacks();
        pollAttacks();
        assertThat(count("SELECT count(*) FROM invoice")).as("still waiting").isZero();
        assertThat(one("SELECT final_pending FROM contract", Boolean.class)).isTrue();

        assertThat(one("SELECT healthy FROM api_key WHERE faction_id = ? AND kind = 'LEADER'", Boolean.class, MEDX))
                .as("the failing key is marked unhealthy").isFalse();

        // Leaders hear about it once the hold has lasted a while, and aren't told again every pass.
        org.mockito.Mockito.verify(keyAlerts, org.mockito.Mockito.never()).finalsHeld(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        @SuppressWarnings("unchecked")
        Map<Long, Instant> blocked = (Map<Long, Instant>) org.springframework.test.util.ReflectionTestUtils
                .getField(attackPoller, "blockedSince");
        blocked.put(MEDX, Instant.now().minus(Duration.ofHours(1)));
        pollAttacks();
        pollAttacks();
        org.mockito.Mockito.verify(keyAlerts, org.mockito.Mockito.times(1)).finalsHeld(
                org.mockito.ArgumentMatchers.argThat(f -> f.tornFactionId() == MEDX), org.mockito.ArgumentMatchers.any());

        torn.failingFactions.clear(); // Med X adds a working key
        addKey(3_100_000 + MEDX, 8_100_000 + MEDX, MEDX, "LEADER");
        keyPool.invalidate();
        pollAttacks();
        assertThat(invoiceFor(c)).containsEntry("total", 2_900_000L);
        assertThat(one("SELECT final_pending FROM contract", Boolean.class)).isFalse();
        moneyAddsUp();
    }

    @Test
    void partPaymentThenTheRest() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();

        String n1 = torn.deposit(CAPX, REQ, POOL_ACCOUNT, 1_000_000);
        news.tick();
        assertThat(one("SELECT invoice_id FROM faction_news_seen WHERE news_id = ?", Long.class, n1))
                .as("odd amount isn't matched automatically").isNull();
        invoices.pay(id, 1_000_000, n1, LEADER_DISCORD);
        assertThat(rows("SELECT status, amount_paid FROM invoice").get(0)).containsEntry("status", "PARTIAL")
                .containsEntry("amount_paid", 1_000_000L);
        assertThat(dms.to(REQ_D, "Part payment received")).hasSize(1);
        assertThat(one("SELECT state FROM hit_share", String.class)).isEqualTo("PENDING");

        String n2 = torn.deposit(CAPX, REQ, POOL_ACCOUNT, 1_900_000);
        news.tick();
        invoices.pay(id, 1_900_000, n2, LEADER_DISCORD);
        assertThat(one("SELECT status FROM invoice", String.class)).isEqualTo("PAID");
        assertThat(one("SELECT state FROM hit_share", String.class)).isEqualTo("OWED");
        moneyAddsUp();
    }

    @Test
    void overdueInvoiceRemindsAndCostsReputation() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        endAndInvoice(c);
        int before = one("SELECT score FROM requester", Integer.class);
        jdbc.sql("UPDATE invoice SET due_at = now() - interval '1 hour'").update();
        invoices.overdue();
        assertThat(dms.to(REQ_D, "is overdue")).hasSize(1);
        assertThat(one("SELECT reminded_at IS NOT NULL FROM invoice", Boolean.class)).isTrue();
        invoices.overdue();
        assertThat(dms.to(REQ_D, "is overdue")).as("only once").hasSize(1);
        payInFull(invoiceFor(c));
        assertThat(one("SELECT score FROM requester", Integer.class)).as("paid late").isLessThan(before);
    }

    @Test
    void personalDiscountOnGoldPersonal() {
        jdbc.sql("INSERT INTO discount (scope, torn_id, pct, created_by) VALUES ('PERSON', ?, 10, 1)").param(REQ).update();
        Contract c = gold(1, TAMSIN);
        assertThat(c.discountPct()).isEqualByComparingTo(BigDecimal.TEN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        assertThat(inv).containsEntry("total", 2_610_000L).containsEntry("discount_total", 290_000L);
        moneyAddsUp();
    }

    @Test
    void settleNowClosesWhatsOwedSoFarWithoutWaitingForThePeriod() {
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.SETTLEMENT, "WEEKLY", null);
        Contract c = gold(1, TAMSIN);
        hosp(SHADE, MEDX, TAMSIN, T20);
        pollAttacks();
        payInFull(endAndInvoice(c));
        assertThat(payoutRepo.unsettled(MEDX)).isEqualTo(2_871_000L);
        assertThat(payoutRepo.inProgress(MEDX)).isEmpty();

        PayoutRepository.Settlement s = payouts.settleNow(MEDX, LEADER_DISCORD).orElseThrow();
        assertThat(s.total()).isEqualTo(2_871_000L);
        assertThat(payoutRepo.unsettled(MEDX)).isZero();
        assertThat(payouts.settleNow(MEDX, LEADER_DISCORD)).as("nothing left to settle").isEmpty();

        payouts.settle(); // the scheduled run doesn't settle the same shares again
        assertThat(payoutRepo.inProgress(MEDX)).hasSize(1);

        assertThat(payouts.markSent(s, LEADER_DISCORD)).isTrue();
        assertThat(payouts.markReceived(payoutRepo.settlement(s.id()).orElseThrow(), 8_000_000 + MEDX)).isTrue();
        assertThat(payouts.payoutString(payouts.generate(MEDX, 8_000_000 + MEDX).orElseThrow().id()))
                .isEqualTo("[[" + SHADE + ",2871000]]");
    }

    @Test
    void medXSharesWaitForSettlementBeforeTheirPayout() {
        Contract c = gold(1, TAMSIN);
        hosp(SHADE, MEDX, TAMSIN, T20);
        pollAttacks();
        payInFull(endAndInvoice(c));

        PayoutRepository.Settlement s = payoutRepo.inProgress(MEDX).get(0);
        assertThat(s.total()).isEqualTo(2_871_000L);
        assertThat(payouts.generate(MEDX, 1)).as("nothing ready before the money arrives").isEmpty();

        assertThat(payouts.markSent(s, LEADER_DISCORD)).isTrue();
        assertThat(payouts.markReceived(payoutRepo.settlement(s.id()).orElseThrow(), 8_000_000 + MEDX)).isTrue();
        PayoutRepository.Payout p = payouts.generate(MEDX, 8_000_000 + MEDX).orElseThrow();
        assertThat(payouts.payoutString(p.id())).as("other factions pay from their vault: no pool line")
                .isEqualTo("[[" + SHADE + ",2871000]]");

        torn.deposit(MEDX, 3_000_000 + MEDX, SHADE, 2_871_000);
        news.tick();
        assertThat(one("SELECT state FROM hit_share", String.class)).isEqualTo("CREDITED");
        moneyAddsUp();
    }

    @Test
    void creditByHandAndCancelPutsSharesBackToOwed() {
        merc(2100003, 7100003, "Kilo", CAPX);
        Contract c = gold(1, TAMSIN, GRIMLY);
        hosp(VEXA, CAPX, TAMSIN, T20);
        hosp(2100003, CAPX, GRIMLY, T20.plusSeconds(60));
        pollAttacks();
        payInFull(endAndInvoice(c));

        PayoutRepository.Payout p = payouts.generate(CAPX, LEADER_DISCORD).orElseThrow();
        assertThat(payouts.creditByHand(p, List.of(VEXA), LEADER_DISCORD)).isEqualTo(1);
        payouts.cancel(p, LEADER_DISCORD);
        assertThat(rows("SELECT merc_id, state FROM hit_share ORDER BY merc_id")).extracting(r -> r.get("state"))
                .containsExactly("CREDITED", "OWED");
        PayoutRepository.Payout again = payouts.generate(CAPX, LEADER_DISCORD).orElseThrow();
        assertThat(payouts.payoutString(again.id())).isEqualTo("[[2100003,2871000],[2311136,-2871000]]");
    }

    @Test
    void invoiceThatCantBeDeliveredPutsACardUpAndTryAgainWorks() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        dms.closed.add(REQ_D);
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();
        assertThat(one("SELECT undelivered_card_id IS NOT NULL FROM invoice", Boolean.class)).isTrue();

        invoices.resend(id, LEADER_DISCORD);
        assertThat(one("SELECT undelivered_card_delete_at > now() + interval '6 days' FROM invoice", Boolean.class))
                .as("failed again: card stays a week").isTrue();

        dms.closed.clear();
        invoices.resend(id, LEADER_DISCORD);
        assertThat(dms.to(REQ_D).stream().filter(RecordingDms.Sent::withFile).toList()).hasSize(1);
        assertThat(one("SELECT undelivered_card_delete_at < now() + interval '2 hours' FROM invoice", Boolean.class))
                .as("delivered: card goes in an hour").isTrue();

        payInFull(inv);
        assertThat(one("SELECT undelivered_card_id FROM invoice", Long.class)).as("paid: card gone").isNull();
    }

    @Test
    void durationContractEndsOnTheClockAndInvoicesAfterTheHold() {
        Contract c = live(placeDuration(REQ_D, "Silver", Instant.now(), Instant.now().plus(Duration.ofHours(1)),
                TAMSIN));
        placedAgo(c, Duration.ofMinutes(90)); // its hour is up
        hosp(VEXA, CAPX, TAMSIN, Instant.now().minus(Duration.ofMinutes(80)));
        pollAttacks();
        clock.run();
        assertThat(reload(c).status()).isEqualTo("COMPLETED");
        assertThat(one("SELECT final_pending FROM contract", Boolean.class)).isTrue();
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        assertThat(invoiceFor(c)).containsEntry("total", 2_400_000L);
        moneyAddsUp();
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.familyx.mercbot.contract.ControlPanelService controlPanels;

    @Test
    void mercsCardShowsTheContractButNotTheRequesterOrMoney() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        var card = controlPanels.mercCard(c);
        assertThat(card.getAuthor().getName()).startsWith(c.ref() + " · GOLD");
        assertThat(card.getFields()).extracting(f -> f.getName())
                .noneMatch(n -> n.contains("Bill") || n.contains("Invoice") || n.contains("Requester") || n.contains("Thread"));
        String all = card.toData().toString();
        assertThat(all).doesNotContain("$").doesNotContain("Manage");
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.familyx.mercbot.contract.ThreadCleanup threadCleanup;

    @Test
    void threadIsClearedUpOnlyOnceEverythingIsPaid() {
        Contract c = gold(1, TAMSIN);
        jdbc.sql("UPDATE contract SET thread_id = 9990001 WHERE id = ?").param(c.id()).update();
        assertThat(threadCleanup.readyToClose()).as("still running").isEmpty();

        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        clock.run();
        assertThat(reload(c).status()).isEqualTo("COMPLETED");
        assertThat(threadCleanup.readyToClose()).as("final invoice still held").isEmpty();
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        Map<String, Object> inv = invoiceFor(c);
        assertThat(threadCleanup.readyToClose()).as("invoice open").isEmpty();

        payInFull(inv);
        assertThat(threadCleanup.readyToClose()).extracting(com.familyx.mercbot.contract.ThreadCleanup.Closing::ref)
                .containsExactly(c.ref());
        assertThat(threadCleanup.readyToClose()).singleElement().as("had hits: 72 hours")
                .satisfies(x -> assertThat(x.anyHits()).isTrue());
        threadCleanup.closingAt(c.id(), Instant.now().plus(Duration.ofHours(24)));
        assertThat(threadCleanup.readyToClose()).as("told once").isEmpty();
        assertThat(threadCleanup.dueToDelete()).as("72 hours not up").isEmpty();
        threadCleanup.closingAt(c.id(), Instant.now().minusSeconds(1));
        assertThat(threadCleanup.dueToDelete()).extracting(com.familyx.mercbot.contract.ThreadCleanup.Closing::ref)
                .containsExactly(c.ref());
    }

    @Test
    void threadOfAContractWithNothingToPayIsClearedUpToo() {
        Contract c = gold(1, TAMSIN);
        jdbc.sql("UPDATE contract SET thread_id = 9990002, status = 'CANCELLED', ended_at = now() WHERE id = ?")
                .param(c.id()).update();
        assertThat(threadCleanup.readyToClose()).extracting(com.familyx.mercbot.contract.ThreadCleanup.Closing::ref)
                .containsExactly(c.ref());
        assertThat(threadCleanup.readyToClose()).singleElement().as("no hits: cleared up within 30 minutes")
                .satisfies(x -> assertThat(x.anyHits()).isFalse());
    }

    @Test
    void unpaidInvoiceCanBeReissuedWithTheSameHitsAndTotal() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        clock.run();
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        Map<String, Object> inv = invoiceFor(c);
        long id = ((Number) inv.get("id")).longValue();
        var again = invoices.reissue(id, LEADER_DISCORD);
        assertThat(again.total()).isEqualTo(((Number) inv.get("total")).longValue());
        assertThat(count("SELECT count(*) FROM invoice WHERE contract_id = ?", c.id())).as("same invoice").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM hit WHERE invoice_id = ?", id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'INVOICE_REISSUED'")).isEqualTo(1);

        payInFull(invoiceFor(c));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> invoices.reissue(id, LEADER_DISCORD), "paid invoices stay as they are");
    }

    @Test
    void mercsArePingedOnceAboutAContractStartingWithinFifteenMinutes() {
        Contract soon = gold(1, TAMSIN);
        Contract later = gold(1, GRIMLY);
        // Accepting a contract runs the contract clock in the background; let that finish first,
        // or it can send (and mark) the warning between the set-up below and the check.
        try {
            Thread.sleep(1500);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        jdbc.sql("UPDATE contract SET status = 'ACTIVE', start_warned = FALSE, starts_at = now() + interval '10 minutes', started_announced = FALSE WHERE id = ?")
                .param(soon.id()).update();
        jdbc.sql("UPDATE contract SET status = 'ACTIVE', start_warned = FALSE, starts_at = now() + interval '40 minutes', started_announced = FALSE WHERE id = ?")
                .param(later.id()).update();
        var lead = java.time.Duration.ofMinutes(15);
        assertThat(contracts.toWarn(lead)).extracting(com.familyx.mercbot.request.ContractRepository.Contract::id)
                .containsExactly(soon.id());
        contracts.markWarned(soon.id());
        assertThat(contracts.toWarn(lead)).as("pinged once").isEmpty();
        jdbc.sql("UPDATE contract SET starts_at = now() - interval '1 minute' WHERE id = ?").param(later.id()).update();
        assertThat(contracts.toWarn(lead)).as("already started: no warning").isEmpty();
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.familyx.mercbot.board.TargetRepository targetRepo;

    @Test
    void unusedOverrideCanBeTakenBack() {
        Contract c = gold(1, TAMSIN);
        long row = targetRepo.forContract(c.id()).getFirst().id();
        targetRepo.addOverride(row, "STATUS");
        assertThat(targetRepo.forContract(c.id()).getFirst().hasOverride()).isTrue();
        assertThat(targetRepo.removeOverride(row)).isTrue();
        assertThat(targetRepo.forContract(c.id()).getFirst().hasOverride()).isFalse();
        assertThat(targetRepo.removeOverride(row)).as("nothing left to remove").isFalse();
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.familyx.mercbot.hit.RejectedHits rejectedHits;

    @Test
    void rejectedHitCanBeAcceptedFromThePanelAndIsBilledNormally() {
        Contract c = gold(1, TAMSIN);
        jdbc.sql("UPDATE contract SET status = 'PAUSED' WHERE id = ?").param(c.id()).update();
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(rows("SELECT accepted, reject_reason FROM hit")).singleElement().satisfies(h -> assertThat(h)
                .containsEntry("accepted", false).containsEntry("reject_reason", "contract paused or ended"));
        jdbc.sql("UPDATE contract SET status = 'ACTIVE' WHERE id = ?").param(c.id()).update();

        var list = rejectedHits.list(c.id());
        assertThat(list).hasSize(1);
        var out = rejectedHits.accept(c.id(), list.getFirst().hitId());
        assertThat(out.ok()).as(out.message()).isTrue();
        assertThat(rows("SELECT accepted, reject_reason, billed_amount FROM hit")).singleElement().satisfies(h -> assertThat(h)
                .containsEntry("accepted", true).containsEntry("billed_amount", 2_900_000L));
        assertThat(count("SELECT count(*) FROM hit_share WHERE role = 'STARTER' AND merc_id = ?", VEXA)).isEqualTo(1);
        assertThat(count("SELECT hits_done FROM contract_target WHERE contract_id = ?", c.id())).isEqualTo(1);
        assertThat(rejectedHits.list(c.id())).isEmpty();
        assertThat(rejectedHits.accept(c.id(), list.getFirst().hitId()).ok()).as("only once").isFalse();
        moneyAddsUp();
    }

    @Test
    void rejectedHitCanBeAcceptedAfterTheTargetHasLeftTheContract() {
        Contract c = gold(1, TAMSIN);
        jdbc.sql("UPDATE contract SET status = 'PAUSED' WHERE id = ?").param(c.id()).update();
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        jdbc.sql("UPDATE contract SET status = 'ACTIVE' WHERE id = ?").param(c.id()).update();
        jdbc.sql("UPDATE contract_target SET roster_status = 'LEFT' WHERE contract_id = ?").param(c.id()).update();

        var out = rejectedHits.accept(c.id(), rejectedHits.list(c.id()).getFirst().hitId());
        assertThat(out.ok()).as(out.message()).isTrue();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(1);
        moneyAddsUp();
    }

    @Test
    void hitMeIsPaidDirectlySoNothingIsInvoicedOrPaidOut() {
        Contract c = gold(1, TAMSIN);
        jdbc.sql("UPDATE contract SET merc_me = TRUE, faction_cut_pct = 0 WHERE id = ?").param(c.id()).update();
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(rows("SELECT merc_id, state, amount FROM hit_share")).singleElement().satisfies(s -> assertThat(s)
                .containsEntry("merc_id", VEXA).containsEntry("state", "DIRECT").containsEntry("amount", 2_900_000L));
        assertThat(dms.to(VEXA_D, "Collect")).hasSize(1);
        clock.run();
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        assertThat(count("SELECT count(*) FROM invoice")).as("Hit Me isn't invoiced").isZero();
        assertThat(one("SELECT final_pending FROM contract WHERE id = ?", Boolean.class, c.id())).isFalse();
        assertThat(count("SELECT count(*) FROM contract WHERE id = ? AND thread_id IS NOT NULL", c.id())).isZero();
    }

    @Test
    void panelTitleLinksToTheTargetsTornPage() {
        Contract one = gold(1, TAMSIN);
        assertThat(controlPanels.mercCard(one).getUrl()).isEqualTo("https://www.torn.com/profiles.php?XID=" + TAMSIN);
        jdbc.sql("UPDATE contract SET target_kind = 'FACTION', target_faction_id = 44092, target_faction_name = 'Chaos Theory' "
                + "WHERE id = ?").param(one.id()).update();
        assertThat(controlPanels.mercCard(reload(one)).getUrl())
                .isEqualTo("https://www.torn.com/factions.php?step=profile&ID=44092");
    }

    // ------------------------------------------------------------------ the same money never counts twice

    /** Runs the same call on two threads released together, like a double-click or two leaders at once. */
    private List<PayResult> twice(Callable<PayResult> call) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<PayResult> gated = () -> {
                go.await();
                return call.call();
            };
            Future<PayResult> a = pool.submit(gated);
            Future<PayResult> b = pool.submit(gated);
            go.countDown();
            return List.of(a.get(), b.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void confirmingTheSameDepositTwiceAtOnceCountsItOnce() throws Exception {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        long id = ((Number) endAndInvoice(c).get("id")).longValue();

        // A part payment: the case where counting it twice would wrongly mark the invoice paid.
        String newsId = torn.deposit(CAPX, REQ, POOL_ACCOUNT, 1_500_000);
        news.tick();
        List<PayResult> results = twice(() -> invoices.confirmDeposit(newsId, id, 1_500_000, LEADER_DISCORD));

        assertThat(results).extracting(PayResult::outcome)
                .containsExactlyInAnyOrder(PayOutcome.RECORDED, PayOutcome.DEPOSIT_ALREADY_HANDLED);
        assertThat(rows("SELECT status, amount_paid FROM invoice WHERE id = ?", id).get(0))
                .containsEntry("status", "PARTIAL").containsEntry("amount_paid", 1_500_000L);
        assertThat(one("SELECT state FROM hit_share", String.class)).as("shares stay pending").isEqualTo("PENDING");
        assertThat(one("SELECT outcome FROM faction_news_seen WHERE news_id = ?", String.class, newsId))
                .isEqualTo("CONFIRMED");
        assertThat(dms.to(REQ_D, "Part payment received")).hasSize(1);
    }

    @Test
    void aNewsEntryIsNeverCountedTwiceEvenThroughPay() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        long id = ((Number) endAndInvoice(c).get("id")).longValue();
        String n1 = torn.deposit(CAPX, REQ, POOL_ACCOUNT, 1_000_000);
        news.tick();

        assertThat(invoices.pay(id, 1_000_000, n1, LEADER_DISCORD).recorded()).isTrue();
        assertThat(invoices.pay(id, 1_000_000, n1, LEADER_DISCORD).outcome()).isEqualTo(PayOutcome.INVOICE_ALREADY_PAID);
        assertThat(one("SELECT amount_paid FROM invoice WHERE id = ?", Long.class, id)).isEqualTo(1_000_000L);
    }

    @Test
    void markingPaidByHandAfterItWasPaidChangesNothing() throws Exception {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();
        long total = ((Number) inv.get("total")).longValue();

        // Two leaders submit "mark paid" for the full amount at the same moment.
        List<PayResult> results = twice(() -> invoices.payByHand(id, total, LEADER_DISCORD));
        assertThat(results).extracting(PayResult::outcome)
                .containsExactlyInAnyOrder(PayOutcome.RECORDED, PayOutcome.INVOICE_ALREADY_PAID);
        assertThat(rows("SELECT status, amount_paid FROM invoice WHERE id = ?", id).get(0))
                .containsEntry("status", "PAID").containsEntry("amount_paid", total);
        assertThat(dms.to(REQ_D, "Paid in full")).as("requester told once").hasSize(1);
        moneyAddsUp();
    }

    @Test
    void aDepositConfirmedAgainstAPaidInvoiceStaysFreeForAnother() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();
        long total = ((Number) inv.get("total")).longValue();
        String newsId = torn.deposit(CAPX, REQ, POOL_ACCOUNT, total);
        news.tick();
        invoices.payByHand(id, total, LEADER_DISCORD); // someone marked it paid first

        assertThat(invoices.confirmDeposit(newsId, id, total, LEADER_DISCORD).outcome())
                .isEqualTo(PayOutcome.INVOICE_ALREADY_PAID);
        assertThat(one("SELECT amount_paid FROM invoice WHERE id = ?", Long.class, id)).isEqualTo(total);
        assertThat(one("SELECT outcome FROM faction_news_seen WHERE news_id = ?", String.class, newsId))
                .as("rolled back, so it can still be put against another invoice").isNull();
    }

    @Test
    void aHitIsNeverStoredWithoutItsShares() {
        Contract c = gold(1, TAMSIN);
        long row = rowId(c, TAMSIN);
        TornAttack a = new TornAttack(99_000_001L, "code", T20, T20.plusSeconds(60), VEXA, "Vexa", CAPX, TAMSIN,
                "Tamsin", "Hospitalized", false, null);
        // The second share breaks a database rule, so the whole hit must be undone.
        List<HitRepository.NewShare> shares = List.of(
                new HitRepository.NewShare(VEXA, CAPX, "STARTER", a.id(), BigDecimal.valueOf(100), 2_871_000),
                new HitRepository.NewShare(SHADE, MEDX, "NOT_A_ROLE", null, BigDecimal.ZERO, 0));

        assertThatThrownBy(() -> hitRepo.recordAccepted(row, a, tierId("Gold"), 2_900_000, null, null, 0, shares,
                false, false)).isInstanceOf(Exception.class);
        assertThat(count("SELECT count(*) FROM hit")).isZero();
        assertThat(count("SELECT count(*) FROM hit_share")).isZero();
        assertThat(one("SELECT hits_done FROM contract_target WHERE id = ?", Integer.class, row)).isZero();
    }

    @Test
    void aHitOnACancelledContractIsNotStoredAndAHitBlocksCancelling() {
        Contract c = gold(1, TAMSIN);
        long row = rowId(c, TAMSIN);
        TornAttack a = new TornAttack(99_000_002L, "code", T20, T20.plusSeconds(60), VEXA, "Vexa", CAPX, TAMSIN,
                "Tamsin", "Hospitalized", false, null);
        List<HitRepository.NewShare> shares = List.of(
                new HitRepository.NewShare(VEXA, CAPX, "STARTER", a.id(), BigDecimal.valueOf(100), 2_871_000));

        assertThat(hitRepo.recordAccepted(row, a, tierId("Gold"), 2_900_000, null, null, 0, shares, false, false))
                .isPresent();
        assertThat(contracts.cancelIfNoAcceptedHits(c.id(), List.of("ACTIVE", "PAUSED"))).as("hit already in").isFalse();
        assertThat(reload(c).status()).isEqualTo("ACTIVE");

        Contract other = gold(1, GRIMLY);
        assertThat(contracts.cancelIfNoAcceptedHits(other.id(), List.of("ACTIVE", "PAUSED"))).isTrue();
        TornAttack late = new TornAttack(99_000_003L, "code", T20, T20.plusSeconds(60), VEXA, "Vexa", CAPX, GRIMLY,
                "Gr1mly", "Hospitalized", false, null);
        assertThat(hitRepo.recordAccepted(rowId(other, GRIMLY), late, tierId("Gold"), 2_900_000, null, null, 0,
                List.of(new HitRepository.NewShare(VEXA, CAPX, "STARTER", late.id(), BigDecimal.valueOf(100), 2_871_000)),
                false, false)).as("cancelled first, so the hit isn't billed").isEmpty();
        assertThat(count("SELECT count(*) FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id "
                + "WHERE ct.contract_id = ?", other.id())).isZero();
    }

    @Test
    void interimInvoicesCatchUpAndNeverRepeat() {
        Contract c = gold(1, TAMSIN);
        // A time-window contract with no end. Mode too, not just the counts: left in hit-count mode,
        // the contract clock the placement started in the background could see "1 of 1 hits done"
        // and complete it, and then no interim invoice is due (this made the test flaky).
        jdbc.sql("UPDATE contract SET mode = 'DURATION', ends_at = NULL, hits_per_target = NULL WHERE id = ?")
                .param(c.id()).update();
        jdbc.sql("UPDATE contract_target SET hits_required = NULL WHERE contract_id = ?").param(c.id()).update();
        clock.run(); // anything the clock would do in the background has happened: it must leave this alone
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(1);

        // The hit is in the current period: nothing to bill yet, however often the job runs.
        Instant hitAt = one("SELECT started FROM hit", java.sql.Timestamp.class).toInstant();
        clock.run();
        assertThat(reload(c).status()).as("no end and no hit count: still running").isEqualTo("ACTIVE");
        invoices.periodClose(hitAt);
        assertThat(count("SELECT count(*) FROM invoice")).isZero();

        // Past the next boundary (even if the 00:05 run was missed), the hourly run bills it once.
        Instant later = hitAt.plus(Duration.ofDays(8));
        invoices.periodClose(later);
        invoices.periodClose(later.plus(Duration.ofHours(1)));
        assertThat(rows("SELECT kind, total FROM invoice")).singleElement().satisfies(i -> assertThat(i)
                .containsEntry("kind", "INTERIM").containsEntry("total", 2_900_000L));
    }

    @Test
    void aPaymentBuriedUnderABusyNewsFeedIsStillSpotted() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long total = ((Number) inv.get("total")).longValue();

        // The requester pays, then 150 other money entries land before the next 5-minute read.
        Instant paidAt = Instant.now().minus(Duration.ofMinutes(4));
        String newsId = torn.deposit(CAPX, REQ, POOL_ACCOUNT, total, paidAt);
        for (int i = 1; i <= 150; i++) {
            torn.deposit(CAPX, VEXA, VEXA, 1_000 + i, paidAt.plusSeconds(i));
        }
        news.tick();
        assertThat(count("SELECT count(*) FROM faction_news_seen WHERE news_id = ?", newsId))
                .as("seen though it's not in the newest 100").isEqualTo(1);
    }

    @Test
    void aPaymentSharingASecondWithAPageBreakIsStillSpotted() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long total = ((Number) inv.get("total")).longValue();

        // 99 entries, then a busy second holding the 100th entry and the payment: the first page ends
        // inside that second, and "from" only returns entries after it.
        Instant start = Instant.now().minus(Duration.ofMinutes(4));
        for (int i = 1; i <= 99; i++) {
            torn.deposit(CAPX, VEXA, VEXA, 1_000 + i, start.plusSeconds(i));
        }
        Instant busy = start.plusSeconds(100);
        torn.deposit(CAPX, VEXA, VEXA, 5_000, busy);
        String newsId = torn.deposit(CAPX, REQ, POOL_ACCOUNT, total, busy);
        news.tick();
        assertThat(count("SELECT count(*) FROM faction_news_seen WHERE news_id = ?", newsId)).isEqualTo(1);
    }

    @Test
    void aHitInABusySecondPastAPageBreakIsStillCounted() {
        Contract c = gold(1, TAMSIN);
        // 120 other attacks in Capacity X's log in the same second, then the merc's hit: the first
        // page (100) ends inside that second, so the rest only arrives by paging on attack id.
        for (int i = 0; i < 120; i++) {
            torn.attack(CAPX, GRIMLY, 2_300_000L + i, "Mugged", T20, T20.plusSeconds(30), true, null);
        }
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(1);
    }

    @Test
    void twoLeadersGeneratingAPayoutAtOnceGetTheSameString() throws Exception {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        payInFull(endAndInvoice(c));

        for (int round = 0; round < 5; round++) { // a race is timing-dependent: try it a few times
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<Long> generate = () -> {
                    go.await();
                    return payouts.generate(CAPX, LEADER_DISCORD).map(PayoutRepository.Payout::id).orElse(-1L);
                };
                Future<Long> a = pool.submit(generate);
                Future<Long> b = pool.submit(generate);
                go.countDown();
                assertThat(a.get()).as("both see a string").isPositive().isEqualTo(b.get());
            } finally {
                pool.shutdownNow();
            }
            assertThat(count("SELECT count(*) FROM payout WHERE status = 'OPEN'")).isEqualTo(1);
            payouts.cancel(payoutRepo.openPayout(CAPX).orElseThrow(), LEADER_DISCORD);
        }
    }

    @Test
    void anUnmatchedDepositListsTheNearestInvoicesFirst() {
        Contract a = gold(1, TAMSIN);
        Contract b = gold(1, GRIMLY);
        hosp(VEXA, CAPX, TAMSIN, T20);
        hosp(VEXA, CAPX, GRIMLY, T20.plusSeconds(60));
        pollAttacks();
        long invA = ((Number) endAndInvoice(a).get("id")).longValue();
        long invB = ((Number) endAndInvoice(b).get("id")).longValue();
        invoices.payByHand(invB, 1_000_000, LEADER_DISCORD); // B: 1.9m still due; A: 2.9m due

        assertThat(invoiceRepo.openNearest(1_500_000, 25)).extracting(i -> i.id()).containsExactly(invB, invA);
        assertThat(invoiceRepo.openNearest(2_500_000, 25)).as("only A could take 2.5m").extracting(i -> i.id())
                .containsExactly(invA, invB);
        assertThat(invoiceRepo.openNearest(2_500_000, 1)).hasSize(1);
    }

    // ------------------------------------------------------------------ hits on the merc's own faction

    /** Makes the contract one on a whole faction (as a My faction request on Capacity X would be). */
    private Contract onFaction(Contract c, long faction, String name) {
        jdbc.sql("UPDATE contract SET target_kind = 'FACTION', target_faction_id = ?, target_faction_name = ? WHERE id = ?")
                .params(faction, name, c.id()).update();
        return reload(c);
    }

    @Test
    void aMercHittingTheFactionTheContractIsOnIsNotBilled() {
        Contract c = onFaction(gold(1, TAMSIN), CAPX, "Capacity X");
        hosp(VEXA, CAPX, TAMSIN, T20); // Vexa is in Capacity X
        pollAttacks();

        assertThat(rows("SELECT accepted, reject_reason FROM hit").get(0))
                .containsEntry("accepted", false).containsEntry("reject_reason", "own faction member");
        assertThat(count("SELECT count(*) FROM hit_share")).isZero();
        assertThat(one("SELECT hits_done FROM contract_target WHERE id = ?", Integer.class, rowId(c, TAMSIN))).isZero();
        assertThat(dms.to(VEXA_D, "Capacity X")).as("told why").hasSize(1);
    }

    @Test
    void onAContractOnPlayersTheSameFactionIsBilledAsUsual() {
        gold(1, TAMSIN);
        torn.player(TAMSIN, "Tamsin", CAPX, null); // the target is (now) in Vexa's faction
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        assertThat(one("SELECT accepted FROM hit", Boolean.class)).isTrue();
    }

    @Test
    void aMercInTheTargetFactionWhoJoinsIsLeftOutOfTheSplit() {
        onFaction(gold(1, TAMSIN), MEDX, "Med X");
        torn.attack(CAPX, VEXA, TAMSIN, "Hospitalized", T20, T20.plusSeconds(40), true, "fightA");
        torn.attack(MEDX, SHADE, TAMSIN, "Assist", T20.plusSeconds(5), T20.plusSeconds(40), true, "fightB"); // Shade: Med X
        pollAttacks();

        assertThat(one("SELECT accepted FROM hit", Boolean.class)).isTrue();
        assertThat(rows("SELECT merc_id, amount FROM hit_share")).singleElement().satisfies(r -> assertThat(r)
                .containsEntry("merc_id", VEXA).containsEntry("amount", 2_871_000L)); // all of it, after the cut
        moneyAddsUp();
    }

    @Test
    void ownFactionHitsAreListedOnTheNextInvoiceOnce() {
        Contract c = onFaction(gold(1, TAMSIN, GRIMLY), CAPX, "Capacity X");
        hosp(VEXA, CAPX, TAMSIN, T20);                 // own faction: not billed
        hosp(SHADE, MEDX, GRIMLY, T20.plusSeconds(60)); // billed
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();

        assertThat(((Number) inv.get("total")).longValue()).as("only Shade's hit is billed").isEqualTo(2_900_000L);
        assertThat(invoiceRepo.ownFactionLines(id)).singleElement().satisfies(l -> {
            assertThat(l.targetId()).isEqualTo(TAMSIN);
            assertThat(l.merc()).isEqualTo("Vexa");
            assertThat(l.billed()).isZero();
        });
        assertThat(invoiceRepo.lines(id)).extracting(l -> l.targetId()).containsExactly(GRIMLY);
        assertThat(dms.fileNames).as("sent with both files").containsExactly(
                List.of(c.ref() + "-invoice.csv", c.ref() + "-own-faction-hits.csv"));
        assertThat(dms.to(REQ_D).stream().filter(RecordingDms.Sent::withFile).toList()).hasSize(1);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.payment.DepositCheck depositCheck;

    @Test
    void aPaymentMarkedByHandIsCheckedAgainstDepositsWithinTenPercent() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();
        long total = ((Number) inv.get("total")).longValue();
        invoices.payByHand(id, total, LEADER_DISCORD);
        // 20% short: doesn't count.
        torn.deposit(CAPX, REQ, POOL_ACCOUNT, Math.round(total * 0.8));
        news.tick();
        assertThat(one("SELECT news_id FROM deposit_check", String.class)).isNull();
        // 5% short, a few minutes later: counts.
        String good = torn.deposit(CAPX, REQ, POOL_ACCOUNT, Math.round(total * 0.95));
        news.tick();
        assertThat(one("SELECT news_id FROM deposit_check", String.class)).isEqualTo(good);
        depositCheck.run(Instant.now().plus(Duration.ofHours(2)));
        assertThat(one("SELECT alerted_at IS NULL FROM deposit_check", Boolean.class)).as("matched: no alert").isTrue();
    }

    @Test
    void aPaymentMarkedByHandWithNoDepositIsFlaggedAfterAnHour() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();
        invoices.payByHand(id, ((Number) inv.get("total")).longValue(), LEADER_DISCORD);
        depositCheck.run(Instant.now().plus(Duration.ofMinutes(30)));
        assertThat(one("SELECT alerted_at IS NULL FROM deposit_check", Boolean.class)).as("not yet").isTrue();
        depositCheck.run(Instant.now().plus(Duration.ofMinutes(61)));
        assertThat(one("SELECT alerted_at IS NOT NULL FROM deposit_check", Boolean.class)).isTrue();
        depositCheck.run(Instant.now().plus(Duration.ofHours(3)));
        assertThat(count("SELECT count(*) FROM deposit_check WHERE alerted_at IS NOT NULL")).as("once").isEqualTo(1);
    }

    @Test
    void aCopyOfAPaidInvoiceCanBeSentAgain() {
        Contract c = gold(1, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        payInFull(inv);
        int before = dms.to(REQ_D).size();
        assertThat(invoices.resendCopy(((Number) inv.get("id")).longValue(), LEADER_DISCORD)).isTrue();
        assertThat(dms.to(REQ_D)).hasSize(before + 1);
        assertThat(dms.to(REQ_D).getLast().title()).contains("paid");
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'INVOICE_COPY_SENT'")).isEqualTo(1);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.contract.TierSwitch tierSwitch;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.board.BoardService boardService;

    @Test
    void aContractCanMoveTierAndEarlierHitsKeepTheirTier() {
        Contract c = gold(2, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        // The hit's own board refresh runs in the background and tidies claims: let it finish before adding one.
        boardService.refresh();
        long row = one("SELECT id FROM contract_target WHERE contract_id = ?", Long.class, c.id());
        // A real claim is on a target that can be hit; one still in hospital is let go by the next board refresh
        // (the tier switch starts one in the background), which made this test flaky.
        jdbc.sql("UPDATE contract_target SET last_state = 'Okay', status_until = NULL WHERE id = ?").param(row).update();
        jdbc.sql("INSERT INTO claim (contract_target_id, merc_id) VALUES (?, ?)").params(row, SHADE).update();
        assertThat(tierSwitch.options(c)).extracting(o -> o.tier().name()).contains("Silver").doesNotContain("Gold");
        var out = tierSwitch.switchTo(c.id(), tierId("Silver"), LEADER_DISCORD, "A leader");
        assertThat(out.ok()).as(out.message()).isTrue();
        assertThat(reload(c).tierId()).isEqualTo(tierId("Silver"));
        assertThat(reload(c).unitPrice()).isEqualTo(2_400_000L);
        assertThat(one("SELECT outcome IS NULL FROM claim", Boolean.class)).as("claim kept").isTrue();
        assertThat(dms.to(SHADE_D, "moved to Silver")).as("claimer told").hasSize(1);
        jdbc.sql("DELETE FROM claim").update();
        hosp(VEXA, CAPX, TAMSIN, Instant.now().minus(Duration.ofMinutes(2)));
        pollAttacks();
        assertThat(rows("SELECT billed_amount FROM hit WHERE accepted ORDER BY started"))
                .extracting(r -> ((Number) r.get("billed_amount")).longValue())
                .containsExactly(2_900_000L, 2_400_000L);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'CONTRACT_TIER_CHANGED'")).isEqualTo(1);
        assertThat(tierSwitch.switchTo(c.id(), tierId("Silver"), LEADER_DISCORD, "A leader").ok())
                .as("already Silver").isFalse();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.contract.ContractRestart restarts;

    @Test
    void aRestartTakesBackTheUnpaidInvoiceAndItsHitsGoOnTheNextOne() {
        Contract c = gold(1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(60));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> first = endAndInvoice(c);
        long firstId = ((Number) first.get("id")).longValue();
        jdbc.sql("INSERT INTO invoice_message (invoice_id, channel_id, message_id, dm) VALUES (?, 1, 2, FALSE)").param(firstId).update();
        assertThat(restarts.invoiceNote(reload(c))).contains("is cancelled");
        assertThat(restarts.restart(c.id(), null, 1, LEADER_DISCORD).ok()).as("already has its 1 hit").isFalse();
        assertThat(reload(c).open()).isFalse();

        var out = restarts.restart(c.id(), null, 2, LEADER_DISCORD);
        assertThat(out.ok()).as(out.message()).isTrue();
        assertThat(out.message()).contains("cancelled");
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
        assertThat(count("SELECT count(*) FROM invoice")).isZero();
        assertThat(count("SELECT count(*) FROM invoice_message")).isZero();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted AND invoice_id IS NULL")).isEqualTo(1);
        assertThat(one("SELECT state FROM hit_share", String.class)).isEqualTo("PENDING");
        assertThat(dms.to(REQ_D, "is running again")).hasSize(1);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'CONTRACT_RESTARTED'")).isEqualTo(1);

        // Made while it was ended (7 minutes ago until now): doesn't count
        torn.attack(CAPX, VEXA, TAMSIN, "Hospitalized", Instant.now().minusSeconds(240), Instant.now().minusSeconds(200), true, null);
        pollAttacks();
        assertThat(rows("SELECT reject_reason FROM hit WHERE NOT accepted")).singleElement()
                .satisfies(h -> assertThat(h).containsEntry("reject_reason", "contract paused or ended"));

        Map<String, Object> second = endAndInvoice(c);
        assertThat(second.get("total")).as("the first hit again, once").isEqualTo(first.get("total"));
    }

    @Test
    void aRestartKeepsAnInvoiceWithMoneyOnIt() {
        Contract c = gold(1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(60));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        long id = ((Number) inv.get("id")).longValue();
        assertThat(invoices.payByHand(id, 1_000_000, LEADER_DISCORD).recorded()).isTrue();
        assertThat(restarts.invoiceNote(reload(c))).contains("stays as it is").doesNotContain("cancelled");
        assertThat(restarts.restart(c.id(), null, 2, LEADER_DISCORD).ok()).isTrue();
        assertThat(invoiceFor(c)).containsEntry("status", "PARTIAL").containsEntry("amount_paid", 1_000_000L);
        assertThat(count("SELECT count(*) FROM hit WHERE invoice_id = ?", id)).isEqualTo(1);
    }

    @Test
    void aRestartBeforeTheInvoiceGoesOutStopsIt() {
        Contract c = gold(1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(60));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        endNow(c);
        assertThat(restarts.invoiceNote(reload(c))).contains("hasn't gone out yet");
        assertThat(restarts.restart(c.id(), null, 3, LEADER_DISCORD).ok()).isTrue();
        pollAttacks();
        assertThat(count("SELECT count(*) FROM invoice")).isZero();
        assertThat(restarts.restart(c.id(), null, 3, LEADER_DISCORD).ok()).as("already running").isFalse();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.contract.AttackSwitch attackSwitch;

    @Test
    void anAttackTypeChangeJudgesEachHitByWhenItStarted() {
        Contract c = gold(3, TAMSIN);
        boardService.refresh();
        long row = one("SELECT id FROM contract_target WHERE contract_id = ?", Long.class, c.id());
        jdbc.sql("UPDATE contract_target SET last_state = 'Okay', status_until = NULL WHERE id = ?").param(row).update();
        jdbc.sql("INSERT INTO claim (contract_target_id, merc_id) VALUES (?, ?)").params(row, SHADE).update();
        var mug = com.familyx.mercbot.request.Choices.Attack.MUG;
        var out = attackSwitch.switchTo(c.id(), mug, LEADER_DISCORD, "A leader");
        assertThat(out.ok()).as(out.message()).isTrue();
        assertThat(reload(c).attack()).isEqualTo(mug);
        assertThat(reload(c).conditions().allowEarlyDischarge()).isFalse();
        assertThat(one("SELECT outcome IS NULL FROM claim", Boolean.class)).as("claim kept").isTrue();
        assertThat(dms.to(SHADE_D, "now a Mug target")).as("claimer told").hasSize(1);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'CONTRACT_ATTACK_CHANGED'")).isEqualTo(1);
        assertThat(attackSwitch.switchTo(c.id(), mug, LEADER_DISCORD, "A leader").ok()).as("already Mug").isFalse();
        jdbc.sql("DELETE FROM claim").update();
        // The change was 10 minutes ago; the log is only read now
        jdbc.sql("UPDATE contract_attack_change SET changed_at = now() - interval '10 minutes'").update();
        hosp(VEXA, CAPX, TAMSIN, T20); // before the change: still counts
        Instant after = Instant.now().minus(Duration.ofMinutes(5));
        torn.attack(CAPX, VEXA, TAMSIN, "Hospitalized", after, after.plusSeconds(20), true, null);
        torn.attack(CAPX, VEXA, TAMSIN, "Mugged", after.plusSeconds(60), after.plusSeconds(80), true, null);
        pollAttacks();
        assertThat(rows("SELECT result, accepted, reject_reason FROM hit ORDER BY started"))
                .extracting(r -> r.get("result"), r -> r.get("accepted"), r -> r.get("reject_reason"))
                .containsExactly(org.assertj.core.groups.Tuple.tuple("Hospitalized", true, null),
                        org.assertj.core.groups.Tuple.tuple("Hospitalized", false, "wrong result for the attack type"),
                        org.assertj.core.groups.Tuple.tuple("Mugged", true, null));
        // And back again
        assertThat(attackSwitch.switchTo(c.id(), com.familyx.mercbot.request.Choices.Attack.HOSPITALIZE, LEADER_DISCORD,
                "A leader").ok()).isTrue();
        assertThat(contracts.attackAt(reload(c), T20)).isEqualTo(com.familyx.mercbot.request.Choices.Attack.HOSPITALIZE);
        assertThat(contracts.attackAt(reload(c), after)).isEqualTo(mug);
        assertThat(contracts.attackAt(reload(c), Instant.now().plusSeconds(5)))
                .isEqualTo(com.familyx.mercbot.request.Choices.Attack.HOSPITALIZE);
    }

    @Test
    void aStrickenOverrideOnASilverContractIsBilledAtGoldOnlyWithStricken() {
        Contract c = live(placeHits(REQ_D, "Silver", 1, TAMSIN, GRIMLY));
        placedAgo(c, Duration.ofMinutes(30));
        long tamsin = one("SELECT id FROM contract_target WHERE contract_id = ? AND target_torn_id = ?", Long.class, c.id(), TAMSIN);
        long grimly = one("SELECT id FROM contract_target WHERE contract_id = ? AND target_torn_id = ?", Long.class, c.id(), GRIMLY);
        targetRepo.addOverride(tamsin, "STATUS", tierId("Gold"));
        targetRepo.addOverride(grimly, "STATUS", tierId("Gold"));
        assertThat(targetRepo.overrideTiers()).containsEntry(tamsin, tierId("Gold"));
        hosp(VEXA, CAPX, TAMSIN, T20); // with Stricken
        torn.attack(CAPX, VEXA, GRIMLY, "Hospitalized", T20.plusSeconds(60), T20.plusSeconds(90), false, null); // without
        pollAttacks();
        assertThat(rows("SELECT ct.target_torn_id, h.billed_amount, h.billed_tier_id FROM hit h "
                + "JOIN contract_target ct ON ct.id = h.contract_target_id WHERE h.accepted ORDER BY h.started"))
                .extracting(r -> ((Number) r.get("target_torn_id")).longValue(), r -> ((Number) r.get("billed_amount")).longValue(),
                        r -> ((Number) r.get("billed_tier_id")).intValue())
                .containsExactly(org.assertj.core.groups.Tuple.tuple(TAMSIN, 2_900_000L, tierId("Gold")),
                        org.assertj.core.groups.Tuple.tuple(GRIMLY, 2_400_000L, tierId("Silver")));
    }

    @Test
    void anInvoiceAfterATierChangeKeepsEachHitsTierAndTheGoldDiscount() {
        jdbc.sql("INSERT INTO discount (scope, torn_id, pct, created_by) VALUES ('PERSON', ?, 10, 1)").param(REQ).update();
        Contract c = gold(2, TAMSIN);
        hosp(VEXA, CAPX, TAMSIN, T20); // Gold, 10% off: 2,610,000
        pollAttacks();
        assertThat(tierSwitch.switchTo(c.id(), tierId("Silver"), LEADER_DISCORD, "A leader").ok()).isTrue();
        hosp(VEXA, CAPX, TAMSIN, Instant.now().minus(Duration.ofMinutes(2))); // Silver, no discount: 2,400,000
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        assertThat(inv).containsEntry("total", 5_010_000L).containsEntry("discount_total", 290_000L);
        assertThat(invoiceRepo.lines(((Number) inv.get("id")).longValue())).extracting(l -> l.tier())
                .containsExactly("Gold", "Silver");
    }

    @Test
    void aStrickenOverrideHitIsExplainedOnTheInvoice() {
        Contract c = live(placeHits(REQ_D, "Silver", 1, TAMSIN));
        placedAgo(c, Duration.ofMinutes(30));
        long tamsin = one("SELECT id FROM contract_target WHERE contract_id = ?", Long.class, c.id());
        targetRepo.addOverride(tamsin, "STATUS", tierId("Gold"));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        Map<String, Object> inv = endAndInvoice(c);
        assertThat(invoiceRepo.lines(((Number) inv.get("id")).longValue())).singleElement().satisfies(l -> {
            assertThat(l.tier()).isEqualTo("Gold");
            assertThat(l.downgrade()).isEqualTo("Stricken override requested");
            assertThat(l.billed()).isEqualTo(2_900_000L);
        });
        assertThat(inv).containsEntry("total", 2_900_000L).containsEntry("discount_total", 0L);
    }
}
