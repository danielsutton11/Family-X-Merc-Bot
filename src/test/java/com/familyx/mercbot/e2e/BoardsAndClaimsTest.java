package com.familyx.mercbot.e2e;

import com.familyx.mercbot.board.BoardRules;
import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.ClaimService;
import com.familyx.mercbot.board.PingService;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Phase 3: what the boards show, the pings, and claims with their safeguards. */
class BoardsAndClaimsTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;
    static final long VEXA = 2100001, VEXA_D = 7100001;   // Gold
    static final long SHADE = 2100002, SHADE_D = 7100002; // Gold
    static final long PIP = 2100003, PIP_D = 7100003;     // Silver (no Stricken)
    static final long TAMSIN = 2200001, GRIMLY = 2200002, OSKAR = 2200003;

    @BeforeEach
    void world() {
        requester(REQ, REQ_D, "Requester", MEDX); // family member: auto-accepted
        merc(VEXA, VEXA_D, "Vexa", CAPX);
        merc(SHADE, SHADE_D, "Shade", MEDX);
        merc(PIP, PIP_D, "Pip", CAPX, false);
        target(TAMSIN, "Tamsin", null);
        target(GRIMLY, "Gr1mly", null);
        target(OSKAR, "Oskar", null);
    }

    private Contract gold(long... targets) {
        Contract c = placeHits(REQ_D, "Gold", 1, targets);
        assertThat(c.status()).as("family requests go live").isEqualTo("ACTIVE");
        return c;
    }

    private List<Long> rowsOn(String tier) {
        return board(tier).all().stream().map(r -> r.target().tornId()).toList();
    }

    // ------------------------------------------------------------------ the boards

    @Test
    void okayTargetsShowAndHospitalisedOnesLeave() {
        gold(TAMSIN, GRIMLY);
        watch();
        assertThat(rowsOn("Gold")).containsExactlyInAnyOrder(TAMSIN, GRIMLY);
        assertThat(rowsOn("Silver")).isEmpty();

        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofMinutes(30)), null);
        watch();
        assertThat(rowsOn("Gold")).containsExactly(GRIMLY);
        // The board draws without breaking Discord's limits.
        BoardService.editData(board("Gold"));
    }

    @Test
    void statusConditionHidesTargetsAndCountsThem() {
        Draft d = draft(REQ_D, "Gold", Choices.Mode.HITS);
        d.hitsInput = 1;
        requests.loadPlayers(d, TAMSIN + " " + GRIMLY);
        requests.quote(d);
        d.conditions = d.conditions.withStatus(Choices.Status.ONLINE, Conditions.DEFAULT_AWAY_MINUTES);
        place(d, TAMSIN, GRIMLY);
        torn.lastAction(GRIMLY, "Offline");
        watch();
        BoardService.Board b = board("Gold");
        assertThat(rowsOn("Gold")).containsExactly(TAMSIN);
        assertThat(b.hidden()).containsEntry(BoardRules.Verdict.HIDDEN_OFFLINE, 1);

        torn.lastAction(GRIMLY, "Online");
        watch();
        assertThat(rowsOn("Gold")).containsExactlyInAnyOrder(TAMSIN, GRIMLY);
    }

    @Test
    void moreThanTenTargetsPageAndStillDraw() {
        long[] ids = new long[12];
        for (int i = 0; i < 12; i++) {
            ids[i] = 2300000 + i;
            target(ids[i], "Target" + i, null);
        }
        gold(ids);
        watch();
        BoardService.Board b = board("Gold");
        assertThat(b.rows()).hasSize(10);
        assertThat(b.more()).isEqualTo(2);
        assertThat(b.pages()).isEqualTo(2);
        BoardService.editData(b);
        BoardService.drawPage(b, 2, Instant.now());
    }

    @Test
    void revivableGoldTargetAlsoShowsOnSilverWhenAllowed() {
        Draft d = draft(REQ_D, "Gold", Choices.Mode.HITS);
        d.hitsInput = 1;
        requests.loadPlayers(d, String.valueOf(TAMSIN));
        requests.quote(d);
        d.conditions = new Conditions(d.conditions.status(), d.conditions.awayMinutes(), true,
                d.conditions.allowEarlyDischarge());
        Contract c = place(d, TAMSIN);
        torn.revivable(TAMSIN, true);
        watch();
        assertThat(rowsOn("Gold")).containsExactly(TAMSIN);
        assertThat(rowsOn("Silver")).containsExactly(TAMSIN);
        assertThat(board("Silver").borrowed()).containsKey(rowId(c, TAMSIN));
    }

    // ------------------------------------------------------------------ pings

    @Test
    void targetComingUpShowsEarlyWithClaimAndPingsOnce() {
        gold(TAMSIN);
        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofMinutes(20)), null);
        watch();
        assertThat(rowsOn("Gold")).isEmpty();

        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofSeconds(90)), null);
        watch();
        BoardService.Board b = board("Gold");
        assertThat(b.all()).singleElement().satisfies(r -> assertThat(r.early()).isTrue());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<PingService.Back>> back = ArgumentCaptor.forClass(List.class);
        verify(pings, atLeastOnce()).targetsBack(any(), back.capture());
        assertThat(back.getAllValues()).hasSize(1);
        assertThat(back.getValue()).singleElement().satisfies(x -> assertThat(x.hittableAt()).isNotNull());

        torn.status(TAMSIN, "Okay", null, null); // now hittable: no second ping
        watch();
        verify(pings, atLeastOnce()).targetsBack(any(), any());
        assertThat(back.getAllValues()).hasSize(1);
    }

    // ------------------------------------------------------------------ claims

    private Contract comingUp(long... targets) {
        Contract c = gold(targets);
        for (long t : targets) {
            torn.status(t, "Hospital", Instant.now().plus(Duration.ofSeconds(90)), null);
        }
        watch();
        return c;
    }

    @Test
    void claimHoldsTheRowAndSecondMercIsRefused() {
        Contract c = comingUp(TAMSIN);
        long row = rowId(c, TAMSIN);
        ClaimService.Result r = claims.claim(VEXA_D, row);
        assertThat(r.kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        boards.refresh();
        assertThat(board("Gold").all().get(0).claim()).isNotNull();
        assertThat(claims.claim(SHADE_D, row).title()).isEqualTo("Already claimed");
        assertThat(claims.claim(VEXA_D, row).title()).isEqualTo("You already hold this claim");
    }

    @Test
    void claimerCanUnclaimAndSomeoneElseCanThenClaim() {
        Contract c = comingUp(TAMSIN);
        long row = rowId(c, TAMSIN);
        assertThat(claims.claim(VEXA_D, row).kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        assertThat(claims.holds(VEXA_D, row)).isTrue();
        assertThat(claims.holds(SHADE_D, row)).isFalse();
        assertThat(claims.unclaim(SHADE_D, row).kind()).as("not theirs").isEqualTo(ClaimService.Kind.REFUSED);
        assertThat(claims.unclaim(VEXA_D, row).kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        assertThat(count("SELECT count(*) FROM claim WHERE outcome = 'UNCLAIMED' AND judged")).isEqualTo(1);
        assertThat(claims.claim(SHADE_D, row).kind()).isEqualTo(ClaimService.Kind.CLAIMED);
    }

    @Test
    void twoMercsClaimingAtOnceOnlyOneGetsIt() throws Exception {
        Contract c = comingUp(TAMSIN);
        long row = rowId(c, TAMSIN);
        CountDownLatch go = new CountDownLatch(1);
        CompletableFuture<ClaimService.Result> a = CompletableFuture.supplyAsync(() -> {
            await(go);
            return claims.claim(VEXA_D, row);
        });
        CompletableFuture<ClaimService.Result> b = CompletableFuture.supplyAsync(() -> {
            await(go);
            return claims.claim(SHADE_D, row);
        });
        go.countDown();
        List<ClaimService.Kind> kinds = List.of(a.get().kind(), b.get().kind());
        assertThat(kinds).containsExactlyInAnyOrder(ClaimService.Kind.CLAIMED, ClaimService.Kind.REFUSED);
        assertThat(count("SELECT count(*) FROM claim")).isEqualTo(1);
    }

    private static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void hittableTargetsAndOtherTiersCantBeClaimed() {
        Contract c = gold(TAMSIN);
        watch();
        assertThat(claims.claim(VEXA_D, rowId(c, TAMSIN)).title()).isEqualTo("They're already hittable");
        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofSeconds(90)), null);
        watch();
        assertThat(claims.claim(PIP_D, rowId(c, TAMSIN)).title()).isEqualTo("That's not your tier");
    }

    @Test
    void maxTwoClaimsAtOnce() {
        Contract c = comingUp(TAMSIN, GRIMLY, OSKAR);
        assertThat(claims.claim(VEXA_D, rowId(c, TAMSIN)).kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        assertThat(claims.claim(VEXA_D, rowId(c, GRIMLY)).kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        assertThat(claims.claim(VEXA_D, rowId(c, OSKAR)).title()).startsWith("You're holding 2 claims");
    }

    @Test
    void twoNoShowsInARowStartACooldown() {
        Contract c = comingUp(TAMSIN, GRIMLY, OSKAR);
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        claims.claim(VEXA_D, rowId(c, GRIMLY));
        // Both targets came out and both locks ran out with no hit from Vexa.
        torn.status(TAMSIN, "Okay", null, null);
        torn.status(GRIMLY, "Okay", null, null);
        jdbc.sql("UPDATE claim SET lock_starts_at = now() - interval '3 minutes', expires_at = now() - interval '2 minutes'")
                .update();
        watch();
        assertThat(rows("SELECT outcome FROM claim")).extracting(r -> r.get("outcome")).containsOnly("EXPIRED");
        hitService.judgeClaims(Instant.now());
        assertThat(count("SELECT count(*) FROM claim_noshow WHERE merc_id = ?", VEXA)).isEqualTo(2);
        assertThat(one("SELECT claim_cooldown_until > now() FROM merc WHERE torn_id = ?", Boolean.class, VEXA)).isTrue();
        assertThat(one("SELECT consecutive_noshows FROM merc WHERE torn_id = ?", Integer.class, VEXA))
                .as("the run starts again after a cooldown").isZero();
        assertThat(dms.to(VEXA_D, "Claim cooldown")).hasSize(1);
        ClaimService.Result r = claims.claim(VEXA_D, rowId(c, OSKAR));
        assertThat(r.kind()).isEqualTo(ClaimService.Kind.BLOCKED);
        assertThat(r.title()).startsWith("⏳  Claim cooldown");
    }

    @Test
    void suspendedMercCantClaimButCanStillHit() {
        Contract c = comingUp(TAMSIN);
        jdbc.sql("UPDATE merc SET claims_suspended_until = now() + interval '1 day', suspension_reason = 'Testing' "
                + "WHERE torn_id = ?").param(VEXA).update();
        ClaimService.Result r = claims.claim(VEXA_D, rowId(c, TAMSIN));
        assertThat(r.kind()).isEqualTo(ClaimService.Kind.BLOCKED);
        assertThat(r.text()).contains("Testing").contains("Attack still works");
    }

    @Test
    void claimerWhoDoesntJoinGetsTheShareAndANoShow() {
        Contract c = comingUp(TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        Instant start = Instant.now().minus(Duration.ofSeconds(60));
        jdbc.sql("UPDATE claim SET claimed_at = ?, lock_starts_at = ?, expires_at = ?")
                .params(java.sql.Timestamp.from(start.minusSeconds(60)), java.sql.Timestamp.from(start.minusSeconds(5)),
                        java.sql.Timestamp.from(start.plusSeconds(55))).update();
        hosp(SHADE, MEDX, TAMSIN, start); // Shade hits Vexa's claimed target
        pollAttacks();
        assertThat(rows("SELECT merc_id, role, amount FROM hit_share ORDER BY amount DESC"))
                .first().satisfies(s -> assertThat(s).containsEntry("merc_id", VEXA).containsEntry("role", "CLAIMER")
                        .containsEntry("amount", 2_871_000L));
        assertThat(one("SELECT outcome FROM claim", String.class)).isEqualTo("NOSHOW");
        assertThat(one("SELECT consecutive_noshows FROM merc WHERE torn_id = ?", Integer.class, VEXA)).isEqualTo(1);
        moneyAddsUp();
    }

    @Test
    void claimerWhoHitsJustAfterTheLockStillCountsAsShowingUp() {
        Contract c = comingUp(TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        Instant start = Instant.now().minus(Duration.ofSeconds(60));
        // The lock ended 20 s before Vexa started the attack: inside the grace.
        jdbc.sql("UPDATE claim SET claimed_at = ?, lock_starts_at = ?, expires_at = ?, outcome = 'EXPIRED'")
                .params(java.sql.Timestamp.from(start.minusSeconds(120)), java.sql.Timestamp.from(start.minusSeconds(80)),
                        java.sql.Timestamp.from(start.minusSeconds(20))).update();
        hosp(VEXA, CAPX, TAMSIN, start);
        pollAttacks();
        hitService.judgeClaims(Instant.now().plusSeconds(120));
        assertThat(one("SELECT outcome FROM claim", String.class)).isEqualTo("HIT");
        assertThat(count("SELECT count(*) FROM claim_noshow")).isZero();
        assertThat(rows("SELECT merc_id, role FROM hit_share")).singleElement()
                .satisfies(s -> assertThat(s).containsEntry("merc_id", VEXA).containsEntry("role", "CLAIMER"));
        moneyAddsUp();
    }

    @Test
    void anotherMercHittingAfterTheLockIsntCoveredByTheGrace() {
        Contract c = comingUp(TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        Instant start = Instant.now().minus(Duration.ofSeconds(60));
        jdbc.sql("UPDATE claim SET claimed_at = ?, lock_starts_at = ?, expires_at = ?, outcome = 'EXPIRED'")
                .params(java.sql.Timestamp.from(start.minusSeconds(120)), java.sql.Timestamp.from(start.minusSeconds(80)),
                        java.sql.Timestamp.from(start.minusSeconds(20))).update();
        hosp(SHADE, MEDX, TAMSIN, start); // Shade, after Vexa's lock ended
        pollAttacks();
        assertThat(rows("SELECT merc_id, role FROM hit_share")).singleElement()
                .satisfies(s -> assertThat(s).containsEntry("merc_id", SHADE).containsEntry("role", "STARTER"));
        hitService.judgeClaims(Instant.now().plusSeconds(120));
        assertThat(one("SELECT outcome FROM claim", String.class)).isEqualTo("NOSHOW");
    }

    @Test
    void claimerWhoHitsKeepsEverythingAndResetsNoShows() {
        Contract c = comingUp(TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        jdbc.sql("UPDATE merc SET consecutive_noshows = 1 WHERE torn_id = ?").param(VEXA).update();
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        Instant start = Instant.now().minus(Duration.ofSeconds(60));
        jdbc.sql("UPDATE claim SET claimed_at = ?, lock_starts_at = ?, expires_at = ?")
                .params(java.sql.Timestamp.from(start.minusSeconds(60)), java.sql.Timestamp.from(start.minusSeconds(5)),
                        java.sql.Timestamp.from(start.plusSeconds(55))).update();
        hosp(VEXA, CAPX, TAMSIN, start);
        pollAttacks();
        assertThat(rows("SELECT merc_id, amount FROM hit_share")).singleElement()
                .satisfies(s -> assertThat(s).containsEntry("merc_id", VEXA).containsEntry("amount", 2_871_000L));
        assertThat(one("SELECT outcome FROM claim", String.class)).isEqualTo("HIT");
        assertThat(one("SELECT consecutive_noshows FROM merc WHERE torn_id = ?", Integer.class, VEXA)).isZero();
    }

    // ------------------------------------------------------------------ dropped claims

    /** One hospitalised target on a contract that only wants players away 20+ minutes, claimed by Vexa. */
    private Contract awayClaimed() {
        Draft d = draft(REQ_D, "Gold", Choices.Mode.HITS);
        d.hitsInput = 1;
        requests.loadPlayers(d, String.valueOf(TAMSIN));
        requests.quote(d);
        d.conditions = d.conditions.withStatus(Choices.Status.AWAY, 20);
        Contract c = place(d, TAMSIN);
        torn.lastAction(TAMSIN, "Offline", Instant.now().minus(Duration.ofHours(1)));
        torn.status(TAMSIN, "Hospital", Instant.now().plusSeconds(90), null);
        watch();
        assertThat(claims.claim(VEXA_D, rowId(c, TAMSIN)).kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        return c;
    }

    @Test
    void comingOnlineWhileStillInHospitalDropsTheClaimAndTellsTheClaimer() {
        awayClaimed();
        watch();
        assertThat(dms.to(VEXA_D, "has ended")).as("still fine").isEmpty();
        torn.lastAction(TAMSIN, "Online", Instant.now());
        watch();
        watch();
        assertThat(rows("SELECT outcome, drop_reason FROM claim")).singleElement().satisfies(r ->
                assertThat(r).containsEntry("outcome", "RELEASED").containsEntry("drop_reason", "ACTIVE"));
        assertThat(dms.to(VEXA_D, "Your claim on Tamsin has ended")).as("told once").hasSize(1);
        assertThat(dms.to(VEXA_D, "20+ minutes")).hasSize(1);
    }

    @Test
    void hitStartedBeforeTheBoardSawThemOutIsRejectedIfTheyWereOnline() {
        Contract c = awayClaimed();
        placedAgo(c, Duration.ofMinutes(30));
        torn.lastAction(TAMSIN, "Online", Instant.now());
        watch(); // the board still has them in hospital, but online
        Instant start = Instant.now().minusSeconds(60);
        jdbc.sql("DELETE FROM target_verdict WHERE verdict = 'NOT_YET'").update();
        jdbc.sql("UPDATE target_verdict SET from_at = from_at - interval '10 minutes'").update();
        forget(boards, "history");
        hosp(VEXA, CAPX, TAMSIN, start); // the attack page was already open
        pollAttacks();
        assertThat(rows("SELECT accepted, reject_reason FROM hit")).singleElement().satisfies(r ->
                assertThat(r).containsEntry("accepted", false).containsEntry("reject_reason", "status condition not met"));
    }

    @Test
    void droppedClaimEarnsNothingFromALaterHit() {
        Contract c = comingUp(TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        Instant start = Instant.now().minusSeconds(60);
        jdbc.sql("UPDATE claim SET claimed_at = ?, lock_starts_at = ?, expires_at = ?, outcome = 'RELEASED', "
                        + "drop_reason = 'ACTIVE', dropped_at = ?")
                .params(java.sql.Timestamp.from(start.minusSeconds(60)), java.sql.Timestamp.from(start.minusSeconds(5)),
                        java.sql.Timestamp.from(start.plusSeconds(55)), java.sql.Timestamp.from(start.minusSeconds(3))).update();
        hosp(SHADE, MEDX, TAMSIN, start);
        pollAttacks();
        assertThat(rows("SELECT merc_id, role FROM hit_share")).singleElement()
                .satisfies(s -> assertThat(s).containsEntry("merc_id", SHADE).containsEntry("role", "STARTER"));
        assertThat(count("SELECT count(*) FROM claim_noshow")).isZero();
        moneyAddsUp();
    }

    @Test
    void outsiderHitAndLockRunningOutAreToldOnceTheLogIsRead() {
        Contract c = comingUp(TAMSIN, GRIMLY);
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        claims.claim(SHADE_D, rowId(c, GRIMLY));
        jdbc.sql("UPDATE claim SET lock_starts_at = now() - interval '30 seconds', expires_at = now() + interval '30 seconds' "
                + "WHERE merc_id = ?").param(VEXA).update();
        jdbc.sql("UPDATE claim SET lock_starts_at = now() - interval '3 minutes', expires_at = now() - interval '2 minutes' "
                + "WHERE merc_id = ?").param(SHADE).update();
        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofHours(2)), null); // hit by someone
        torn.status(GRIMLY, "Okay", null, null);
        watch();
        assertThat(dms.to(VEXA_D, "has ended")).as("might be her own hit").isEmpty();
        jdbc.sql("UPDATE claim SET dropped_at = now() - interval '1 minute'").update();
        pollAttacks();
        pollAttacks();
        assertThat(dms.to(VEXA_D, "Someone else got to them first")).hasSize(1);
        assertThat(dms.to(SHADE_D, "Your lock ran out")).hasSize(1);
    }

    @Test
    void claimersOwnHitSendsNoClaimEndedNotice() {
        Contract c = comingUp(TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        Instant start = Instant.now().minusSeconds(60);
        jdbc.sql("UPDATE claim SET claimed_at = ?, lock_starts_at = ?, expires_at = ?")
                .params(java.sql.Timestamp.from(start.minusSeconds(60)), java.sql.Timestamp.from(start.minusSeconds(5)),
                        java.sql.Timestamp.from(start.plusSeconds(90))).update();
        hosp(VEXA, CAPX, TAMSIN, start);
        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofHours(2)), null);
        watch(); // the board sees them back in hospital before the log is read
        jdbc.sql("UPDATE claim SET dropped_at = ?").param(java.sql.Timestamp.from(start.plusSeconds(20))).update();
        pollAttacks();
        assertThat(one("SELECT outcome FROM claim", String.class)).isEqualTo("HIT");
        assertThat(dms.to(VEXA_D, "has ended")).isEmpty();
        assertThat(count("SELECT count(*) FROM claim WHERE notice_due")).isZero();
    }

    @Test
    void contractEndingByItselfTellsTheClaimer() {
        Contract c = comingUp(TAMSIN);
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        jdbc.sql("UPDATE contract SET status = 'COMPLETED', ended_at = now(), ends_at = now() WHERE id = ?").param(c.id()).update();
        boards.refresh();
        assertThat(dms.to(VEXA_D, "has ended.")).hasSize(1);
    }

    @Test
    void contractEndedByHandSaysAHitAlreadyStartedStillCounts() {
        Contract c = comingUp(TAMSIN);
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        jdbc.sql("UPDATE contract SET status = 'ENDED', ended_at = now() WHERE id = ?").param(c.id()).update();
        boards.refresh();
        assertThat(dms.to(VEXA_D, "it still counts")).hasSize(1);
        assertThat(dms.to(VEXA_D, "it won't count")).isEmpty();
    }

    @Test
    void claimsSwitchedOffShowAttackOnlyAndReleaseClaims() {
        Contract c = comingUp(TAMSIN);
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.CLAIMS_ON, false, null);
        boards.refresh();
        assertThat(count("SELECT count(*) FROM claim WHERE outcome IS NULL")).isZero();
        assertThat(claims.claim(VEXA_D, rowId(c, TAMSIN)).title()).isEqualTo("Claims are switched off");
        verify(pings, never()).urgent(any(), any(), any(), any(), any());
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.familyx.mercbot.tier.TierRepository tierRepo;

    @Test
    void pingsFollowEachMercsSettings() {
        var gold = tierRepo.findActive().stream().filter(t -> t.name().equals("Gold")).findFirst().orElseThrow();
        assertThat(gold).isNotNull();
        var back = com.familyx.mercbot.merc.PingSettings.Kind.TARGETS_BACK;
        java.util.function.Supplier<List<Long>> who = () -> pings.whoToPing(gold, back, List.of(3_000_000_000L))
                .stream().map(com.familyx.mercbot.merc.MercRepository.Merc::tornId).toList();
        assertThat(who.get()).contains(VEXA);
        jdbc.sql("UPDATE merc SET ping_max_bsp = 1000000000 WHERE torn_id = ?").param(VEXA).update();
        assertThat(who.get()).as("target too strong for Vexa's limit").doesNotContain(VEXA);
        jdbc.sql("UPDATE merc SET ping_max_bsp = NULL, ping_targets_back = FALSE WHERE torn_id = ?").param(VEXA).update();
        assertThat(who.get()).doesNotContain(VEXA);
        assertThat(pings.whoToPing(gold, com.familyx.mercbot.merc.PingSettings.Kind.NEW_CONTRACT, List.of()))
                .extracting(com.familyx.mercbot.merc.MercRepository.Merc::tornId).contains(VEXA);
    }

    @Test
    void contractStartingSoonCountsInComingOutButIsntOnTheBoard() {
        Contract c = gold(TAMSIN);
        jdbc.sql("UPDATE contract SET starts_at = now() + interval '5 minutes' WHERE id = ?").param(c.id()).update();
        boards.refresh();
        assertThat(board("Gold").all()).as("not on the board yet").isEmpty();
        assertThat(board("Gold").comingOut()).isEqualTo(1);
    }

    @Test
    void aMercCantClaimOnAContractOnTheirOwnFaction() {
        Contract c = comingUp(TAMSIN);
        jdbc.sql("UPDATE contract SET target_kind = 'FACTION', target_faction_id = ?, target_faction_name = 'Capacity X' "
                + "WHERE id = ?").params(CAPX, c.id()).update();
        long row = rowId(c, TAMSIN);
        assertThat(claims.claim(VEXA_D, row).title()).as("Vexa is in Capacity X").isEqualTo("That's your own faction");
        assertThat(claims.claim(SHADE_D, row).kind()).isEqualTo(ClaimService.Kind.CLAIMED);
    }

    // ------------------------------------------------------------------ contracts about to start

    private Contract startingIn(Duration in, long... targets) {
        Contract c = gold(targets);
        jdbc.sql("UPDATE contract SET starts_at = now() + make_interval(secs => ?) WHERE id = ?")
                .params((double) in.toSeconds(), c.id()).update();
        return reload(c);
    }

    @Test
    void targetsHittableAtTheStartAreOnTheBoardAndClaimableBeforeIt() {
        Contract c = startingIn(Duration.ofMinutes(10), TAMSIN, GRIMLY);
        torn.status(GRIMLY, "Hospital", Instant.now().plus(Duration.ofMinutes(30)), null); // still in at the start
        watch();

        BoardService.Board b = board("Gold");
        assertThat(rowsOn("Gold")).containsExactly(TAMSIN);
        BoardService.Row r = b.all().get(0);
        assertThat(r.early()).as("Claim, Attack greyed out").isTrue();
        assertThat(BoardService.rowText(b, r, Instant.now())).contains("⏰ contract starts <t:" + c.startsAt().getEpochSecond());

        ClaimService.Result claimed = claims.claim(VEXA_D, rowId(c, TAMSIN));
        assertThat(claimed.kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        assertThat(claimed.text()).contains("lock starts when the contract starts");
        assertThat(one("SELECT lock_starts_at FROM claim WHERE outcome IS NULL", java.sql.Timestamp.class).toInstant())
                .as("lock lined up with the start").isEqualTo(c.startsAt());

        watch(); // the board's claim sweep keeps it
        assertThat(count("SELECT count(*) FROM claim WHERE outcome IS NULL")).isEqualTo(1);

        torn.status(TAMSIN, "Hospital", c.startsAt().plus(Duration.ofMinutes(20)), null); // now in past the start
        watch();
        assertThat(rowsOn("Gold")).isEmpty();
        assertThat(count("SELECT count(*) FROM claim WHERE outcome IS NULL")).as("released").isZero();
    }

    @Test
    void contractsStartingLaterThanFifteenMinutesOrWithClaimsOffAreNotShownEarly() {
        Contract later = startingIn(Duration.ofMinutes(20), TAMSIN);
        watch();
        assertThat(rowsOn("Gold")).isEmpty();
        assertThat(claims.claim(VEXA_D, rowId(later, TAMSIN)).title()).isEqualTo("That target isn't on the board any more");

        startingIn(Duration.ofMinutes(5), GRIMLY);
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.CLAIMS_ON, false, null);
        watch();
        assertThat(rowsOn("Gold")).isEmpty();
    }

    @Test
    void startingSoonRowsComeAfterRunningOnes() {
        startingIn(Duration.ofMinutes(5), TAMSIN);
        gold(GRIMLY);
        watch();
        assertThat(rowsOn("Gold")).containsExactly(GRIMLY, TAMSIN);
    }

    // ------------------------------------------------------------------ 09:00 round-up

    private Contract startingAt(Instant at, long target) {
        Contract c = gold(target);
        jdbc.sql("UPDATE contract SET starts_at = ? WHERE id = ?").params(java.sql.Timestamp.from(at), c.id()).update();
        return reload(c);
    }

    @Test
    @SuppressWarnings("unchecked")
    void atNineEachTierHearsWhichContractsStartLaterToday() {
        Instant nine = java.time.LocalDate.now(java.time.ZoneOffset.UTC).atTime(9, 0).toInstant(java.time.ZoneOffset.UTC);
        Contract later = startingAt(nine.plus(Duration.ofHours(5)), TAMSIN);  // 14:00 today
        Contract evening = startingAt(nine.plus(Duration.ofHours(12)), GRIMLY); // 21:00 today
        startingAt(nine.plus(Duration.ofHours(16)), OSKAR);                   // 01:00 tomorrow: not today
        Contract waiting = startingAt(nine.plus(Duration.ofHours(6)), OSKAR);
        jdbc.sql("UPDATE contract SET status = 'PENDING_APPROVAL' WHERE id = ?").param(waiting.id()).update();

        clock.startingToday(nine);
        clock.startingToday(nine.plusSeconds(30)); // a restart or second copy: not sent twice

        ArgumentCaptor<List<PingService.TodaySection>> sections = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Long> secs = ArgumentCaptor.forClass(Long.class);
        org.mockito.Mockito.verify(pings, org.mockito.Mockito.times(1)).startingToday(sections.capture(), secs.capture());
        assertThat(sections.getValue()).singleElement().satisfies(s -> {
            assertThat(s.tier().name()).isEqualTo("Gold");
            assertThat(s.lines()).hasSize(2);
            assertThat(s.lines().get(0)).startsWith("⏰ **14:00 TCT**").contains(later.ref());
            assertThat(s.lines().get(1)).startsWith("⏰ **21:00 TCT**").contains(evening.ref());
        });
        assertThat(secs.getValue()).as("gone when the last one starts").isEqualTo(Duration.ofHours(12).toSeconds());
    }

    @Test
    void noContractsTodayMeansNoRoundUp() {
        Instant nine = java.time.LocalDate.now(java.time.ZoneOffset.UTC).atTime(9, 0).toInstant(java.time.ZoneOffset.UTC);
        startingAt(nine.minus(Duration.ofHours(1)), TAMSIN); // already started
        clock.startingToday(nine);
        org.mockito.Mockito.verify(pings, org.mockito.Mockito.never()).startingToday(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @org.springframework.beans.factory.annotation.Autowired
    com.familyx.mercbot.board.TargetRepository targetRepo;

    private String rowVersion(Contract c, long tornId) {
        return jdbc.sql("SELECT xmin::text FROM contract_target WHERE contract_id = ? AND target_torn_id = ?")
                .params(c.id(), tornId).query(String.class).single();
    }

    @Test
    void anUnchangedStatusFromTornIsntSavedAgain() {
        Contract c = gold(TAMSIN);
        watch(); // first read: saved
        String saved = rowVersion(c, TAMSIN);
        watch(); // the same status again
        assertThat(rowVersion(c, TAMSIN)).as("row not rewritten").isEqualTo(saved);

        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofMinutes(30)), null);
        watch();
        assertThat(rowVersion(c, TAMSIN)).as("a change is saved").isNotEqualTo(saved);
        assertThat(rowsOn("Gold")).isEmpty();
    }

    @Test
    void eachRunningTargetCarriesItsOwnContractsTargetCount() {
        Contract two = gold(TAMSIN, GRIMLY);
        Contract one = gold(OSKAR);
        jdbc.sql("UPDATE contract_target SET roster_status = 'LEFT' WHERE contract_id = ? AND target_torn_id = ?")
                .params(two.id(), GRIMLY).update(); // left targets don't count
        Contract three = gold(TAMSIN, GRIMLY, OSKAR);
        var counts = new java.util.HashMap<Long, Integer>();
        for (var t : targetRepo.running()) {
            counts.merge(t.contractId(), t.targetCount(), (a, b) -> {
                assertThat(a).as("same count on every row of a contract").isEqualTo(b);
                return a;
            });
        }
        assertThat(counts).containsEntry(two.id(), 1).containsEntry(one.id(), 1).containsEntry(three.id(), 3);
    }
}
