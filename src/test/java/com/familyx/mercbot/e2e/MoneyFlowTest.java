package com.familyx.mercbot.e2e;

import com.familyx.mercbot.payout.PayoutRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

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

    private String payInFull(Map<String, Object> inv) {
        long total = ((Number) inv.get("total")).longValue();
        String newsId = torn.deposit(CAPX, REQ, POOL_ACCOUNT, total);
        news.tick();
        assertThat(one("SELECT invoice_id FROM faction_news_seen WHERE news_id = ?", Long.class, newsId))
                .as("deposit matched to the invoice").isEqualTo(((Number) inv.get("id")).longValue());
        invoices.pay(((Number) inv.get("id")).longValue(), total, newsId, LEADER_DISCORD); // Confirm paid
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
                .containsEntry("payee_torn_id", PAYEE).containsEntry("status", "OPEN");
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
        threadCleanup.closingAt(c.id(), Instant.now().plus(Duration.ofHours(24)));
        assertThat(threadCleanup.readyToClose()).as("told once").isEmpty();
        assertThat(threadCleanup.dueToDelete()).as("24 hours not up").isEmpty();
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
        assertThat(again.payeeTornId()).isNotNull();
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
}
