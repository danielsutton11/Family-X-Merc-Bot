package com.familyx.mercbot.e2e;

import com.familyx.mercbot.board.ClaimService;
import com.familyx.mercbot.board.ContractStops;
import com.familyx.mercbot.request.ContractRepository.Contract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Pausing and ending: claims already held stay live, pings are withdrawn, hits are judged by start time. */
class PauseAndEndTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;
    static final long VEXA = 2100001, VEXA_D = 7100001;   // Gold
    static final long SHADE = 2100002, SHADE_D = 7100002; // Gold
    static final long TAMSIN = 2200001, GRIMLY = 2200002;

    @Autowired ContractStops stops;
    @Autowired com.familyx.mercbot.contract.ControlPanelService panelService;
    @Autowired com.familyx.mercbot.board.TargetRepository targetRepo;

    @BeforeEach
    void world() {
        requester(REQ, REQ_D, "Requester", MEDX);
        merc(VEXA, VEXA_D, "Vexa", CAPX);
        merc(SHADE, SHADE_D, "Shade", MEDX);
        target(TAMSIN, "Tamsin", null);
        target(GRIMLY, "Gr1mly", null);
    }

    private Contract comingUp(long... targets) {
        Contract c = placeHits(REQ_D, "Gold", 1, targets);
        for (long t : targets) {
            torn.status(t, "Hospital", Instant.now().plus(Duration.ofSeconds(90)), null);
        }
        watch();
        return c;
    }

    /** As the handlers do it: afterStop gets the contract as it was before the change. */
    private String pause(Contract c) {
        Contract before = reload(c);
        stops.beforeStop(c.id());
        assertThat(contracts.setStatus(c.id(), List.of("ACTIVE"), "PAUSED")).isTrue();
        return stops.afterStop(before, false, "the requester");
    }

    private String end(Contract c) {
        Contract before = reload(c);
        stops.beforeStop(c.id());
        assertThat(contracts.setStatus(c.id(), List.of("ACTIVE", "PAUSED"), "ENDED")).isTrue();
        String live = stops.afterStop(before, true, "the requester");
        invoices.contractEnded(reload(c));
        return live;
    }

    /** Puts the claim and the pause where a test wants them in time. */
    private void claimTimes(Instant claimed, Instant lockStart, Instant expires) {
        jdbc.sql("UPDATE claim SET claimed_at = ?, lock_starts_at = ?, expires_at = ?")
                .params(Timestamp.from(claimed), Timestamp.from(lockStart), Timestamp.from(expires)).update();
    }

    @Test
    void claimHeldWhenPausedStaysLiveAndOnlyTheClaimersHitCounts() {
        Contract c = comingUp(TAMSIN, GRIMLY);
        placedAgo(c, Duration.ofMinutes(30));
        assertThat(claims.claim(VEXA_D, rowId(c, TAMSIN)).kind()).isEqualTo(ClaimService.Kind.CLAIMED);

        String live = pause(c);
        assertThat(live).startsWith("1 claim still live until");
        boards.refresh();
        assertThat(count("SELECT count(*) FROM claim WHERE outcome IS NULL AND kept_after_stop")).as("kept").isEqualTo(1);
        assertThat(dms.to(VEXA_D, "your hit will still count")).hasSize(1);
        verify(pings).withdraw(c.id());
        verify(pings).stopped(any(), eq(c.ref()), any(), eq(false), any(), contains("1 claim still live"));

        // Paused 90 s before both attacks (past the grace); Vexa is inside her lock, Shade has no claim.
        Instant start = Instant.now().minusSeconds(60);
        claimTimes(start.minusSeconds(90), start.minusSeconds(5), start.plusSeconds(55));
        jdbc.sql("UPDATE contract_pause SET paused_at = ?").param(Timestamp.from(start.minusSeconds(90))).update();
        hosp(VEXA, CAPX, TAMSIN, start);
        hosp(SHADE, MEDX, GRIMLY, start);
        pollAttacks();

        assertThat(rows("SELECT h.attacker_id, h.accepted, h.reject_reason FROM hit h ORDER BY h.attacker_id"))
                .satisfiesExactly(
                        v -> assertThat(v).containsEntry("attacker_id", VEXA).containsEntry("accepted", true),
                        s -> assertThat(s).containsEntry("attacker_id", SHADE).containsEntry("accepted", false)
                                .containsEntry("reject_reason", "contract paused or ended"));
        moneyAddsUp();
    }

    @Test
    void keptClaimEndsQuietlyWhenItsLockRunsOut() {
        Contract c = comingUp(TAMSIN);
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        pause(c);
        claimTimes(Instant.now().minusSeconds(300), Instant.now().minusSeconds(200), Instant.now().minusSeconds(80));
        boards.refresh();
        assertThat(one("SELECT outcome FROM claim", String.class)).as("no no-show for a paused contract")
                .isEqualTo("RELEASED");
        hitService.judgeClaims(Instant.now().plusSeconds(120));
        assertThat(count("SELECT count(*) FROM claim_noshow")).isZero();
    }

    @Test
    void resumingPutsClaimsBackToNormal() {
        Contract c = comingUp(TAMSIN);
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        pause(c);
        assertThat(contracts.setStatus(c.id(), List.of("PAUSED"), "ACTIVE")).isTrue();
        stops.resumed(c.id());
        assertThat(count("SELECT count(*) FROM claim WHERE kept_after_stop")).isZero();
        assertThat(count("SELECT count(*) FROM contract_pause WHERE resumed_at IS NOT NULL")).isEqualTo(1);
    }

    @Test
    void hitStartedBeforeThePauseCountsEvenWhenReadDuringIt() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        Instant start = Instant.now().minusSeconds(60);
        pause(c);
        jdbc.sql("UPDATE contract_pause SET paused_at = ?").param(Timestamp.from(start.plusSeconds(20))).update();
        hosp(VEXA, CAPX, TAMSIN, start);
        pollAttacks();
        assertThat(rows("SELECT accepted FROM hit")).singleElement()
                .satisfies(h -> assertThat(h).containsEntry("accepted", true));
        moneyAddsUp();
    }

    @Test
    void endWithALiveClaimHoldsTheInvoiceUntilTheLockIsOverAndTheHitCounts() {
        Contract c = comingUp(TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        claims.claim(VEXA_D, rowId(c, TAMSIN));
        assertThat(end(c)).startsWith("1 claim still live");
        assertThat(dms.to(VEXA_D, "your hit will still count")).hasSize(1);

        // Ended 12 minutes ago; Vexa hit inside her lock, a minute after the end.
        endedAgo(c, Duration.ofMinutes(12));
        Instant start = Instant.now().minus(Duration.ofMinutes(11));
        claimTimes(start.minusSeconds(120), start.minusSeconds(10), Instant.now().plusSeconds(90)); // lock still running
        hosp(VEXA, CAPX, TAMSIN, start);
        pollAttacks();
        assertThat(rows("SELECT accepted FROM hit")).singleElement()
                .satisfies(h -> assertThat(h).containsEntry("accepted", true));
        assertThat(count("SELECT count(*) FROM invoice")).as("held while the claim's lock runs").isZero();

        // The lock is well over: the final invoice goes out with the hit.
        jdbc.sql("UPDATE claim SET expires_at = ?").param(Timestamp.from(start.plusSeconds(110))).update();
        pollAttacks();
        assertThat(count("SELECT count(*) FROM invoice")).isEqualTo(1);
        moneyAddsUp();
    }

    @Test
    void unclaimedHitInsideTheGraceAfterAPauseCountsAndAfterItDoesnt() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN, GRIMLY);
        placedAgo(c, Duration.ofMinutes(30));
        pause(c);
        Instant paused = Instant.now().minusSeconds(200);
        jdbc.sql("UPDATE contract_pause SET paused_at = ?").param(Timestamp.from(paused)).update();
        long lock = settings.claimLockSeconds();
        hosp(VEXA, CAPX, TAMSIN, paused.plusSeconds(lock - 10));  // inside the grace
        hosp(SHADE, MEDX, GRIMLY, paused.plusSeconds(lock + 10)); // just after it
        pollAttacks();
        assertThat(rows("SELECT attacker_id, accepted FROM hit ORDER BY attacker_id")).satisfiesExactly(
                v -> assertThat(v).containsEntry("attacker_id", VEXA).containsEntry("accepted", true),
                s -> assertThat(s).containsEntry("attacker_id", SHADE).containsEntry("accepted", false));
        moneyAddsUp();
    }

    @Test
    void unclaimedHitInsideTheGraceAfterTheEndCountsAndIsInvoiced() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        end(c);
        endedAgo(c, Duration.ofMinutes(12));
        Instant ended = reload(c).endedAt();
        hosp(VEXA, CAPX, TAMSIN, ended.plusSeconds(settings.claimLockSeconds() - 10));
        pollAttacks();
        assertThat(rows("SELECT accepted FROM hit")).singleElement()
                .satisfies(h -> assertThat(h).containsEntry("accepted", true));
        assertThat(count("SELECT count(*) FROM invoice")).isEqualTo(1);
        moneyAddsUp();
    }

    @Test
    void pausingOrEndingAContractThatHasntStartedSendsNoNotifications() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        jdbc.sql("UPDATE contract SET starts_at = now() + interval '2 hours' WHERE id = ?").param(c.id()).update();
        pause(c);
        end(c);
        verify(pings, never()).stopped(any(), anyString(), any(), anyBoolean(), any(), any());
    }

    @Test
    void endingAContractThatWasAlreadyPausedSendsNoEndNotification() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        pause(c);
        verify(pings).stopped(any(), eq(c.ref()), any(), eq(false), any(), any());
        clearInvocations(pings);
        end(c);
        verify(pings, never()).stopped(any(), anyString(), any(), anyBoolean(), any(), any());
        verify(pings).withdraw(c.id()); // still taken out of any pings
    }

    @Test
    void pausedContractCardHidesItsConditionsAndOverrides() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        targetRepo.addOverride(rowId(c, TAMSIN), "STATUS");
        assertThat(panelService.mercCard(reload(c)).getFields()).extracting(f -> f.getName())
                .anyMatch(n -> n.contains("Conditions")).anyMatch(n -> n.contains("Overrides"));
        pause(c);
        assertThat(panelService.mercCard(reload(c)).getFields()).extracting(f -> f.getName())
                .noneMatch(n -> n.contains("Conditions") || n.contains("Overrides"));
    }

    @Autowired com.familyx.mercbot.discord.Panels panels;

    @Test
    void contractPanelHasAHelpButtonWhoseDueTimeFollowsTheSetting() {
        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        var data = panelService.render(reload(c));
        assertThat(data.getComponents().toString()).contains(com.familyx.mercbot.discord.CustomId.of("help", "contract", c.id()));

        assertThat(panels.contractHelp(c.ref()).getFields()).extracting(f -> f.getValue())
                .anyMatch(v -> v.contains("due in 48 hours")).anyMatch(v -> v.contains(c.ref()));
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.DUE_HOURS, 24, null);
        assertThat(panels.contractHelp(c.ref()).getFields()).extracting(f -> f.getValue())
                .anyMatch(v -> v.contains("due in 24 hours"));
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.DUE_HOURS, 1, null);
        assertThat(panels.contractHelp(c.ref()).getFields()).extracting(f -> f.getValue())
                .anyMatch(v -> v.contains("due in 1 hour."));
    }

    @Autowired com.familyx.mercbot.hit.HitRepository hitRepo;

    @Test
    void reReadingTheAttackLogChecksRecordedHitsInOneQueryAndNeverDoubleCounts() {
        Contract c = placeHits(REQ_D, "Gold", 2, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        hosp(VEXA, CAPX, TAMSIN, Instant.now().minusSeconds(400));
        pollAttacks();
        pollAttacks(); // the overlap re-reads the same fight
        assertThat(count("SELECT count(*) FROM hit")).isEqualTo(1);
        long recorded = jdbc.sql("SELECT starter_attack_id FROM hit").query(Long.class).single();
        assertThat(hitRepo.seenAmong(List.of(recorded, 999999999L))).containsExactly(recorded);
        assertThat(hitRepo.seenAmong(List.of())).isEmpty();
    }

    @Test
    void attackLogsArentReadWhenNothingCouldCount() {
        torn.calls.clear();
        pollAttacks();
        assertThat(torn.calls).as("no contracts at all").noneMatch(p -> p.contains("/attacks"));

        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        pollAttacks();
        assertThat(torn.calls).as("a live contract").anyMatch(p -> p.contains("/attacks"));

        end(c);
        endedAgo(c, Duration.ofMinutes(45));
        jdbc.sql("UPDATE contract SET final_pending = FALSE").update();
        torn.calls.clear();
        pollAttacks();
        assertThat(torn.calls).as("ended 45 minutes ago, invoice out").noneMatch(p -> p.contains("/attacks"));
    }

    @Autowired com.familyx.mercbot.settings.SettingsRepository settingsStore;

    @Test
    void settingsAreKeptInMemoryButWritesApplyAtOnce() {
        settingsStore.put("test.value", 5, null);
        assertThat(settingsStore.get("test.value", Integer.class)).contains(5);
        settingsStore.put("test.value", 6, null);
        assertThat(settingsStore.get("test.value", Integer.class)).as("a write through the bot").contains(6);
        jdbc.sql("UPDATE settings SET value = '7'::jsonb WHERE key = 'test.value'").update();
        assertThat(settingsStore.get("test.value", Integer.class)).as("a hand edit waits for the copy to run out")
                .contains(6);
        settingsStore.clearCache();
        assertThat(settingsStore.get("test.value", Integer.class)).contains(7);
        assertThat(settingsStore.get("test.missing", Integer.class)).isEmpty();
    }

    @Autowired com.familyx.mercbot.discord.PanelHashes panelHashes;

    @Test
    void messageFingerprintsSkipNoOpEditsAndDropOnesUnusedFor30Days() {
        Object target = org.springframework.aop.support.AopUtils.isAopProxy(panelHashes)
                ? org.springframework.test.util.AopTestUtils.getUltimateTargetObject(panelHashes) : panelHashes;
        long old = Instant.now().minus(Duration.ofDays(31)).getEpochSecond();
        var a = new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setContent("a").build();
        var b = new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setContent("b").build();
        // An entry from before timestamps, and one not edited for 31 days.
        panelHashes.remember(1, a);
        assertThat(settingsStore.get("discord.messageHashes", Object.class)).as("not saved on every edit").isEmpty();
        panelHashes.save();
        @SuppressWarnings("unchecked")
        var saved = (java.util.Map<String, String>) settingsStore.get("discord.messageHashes",
                new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, String>>() { }).orElseThrow();
        String bareHash = saved.get("1").substring(0, saved.get("1").indexOf('@'));
        settingsStore.put("discord.messageHashes", java.util.Map.of("10", bareHash, "11", bareHash + "@" + old), null);
        org.springframework.test.util.ReflectionTestUtils.setField(target, "cache", null);

        assertThat(panelHashes.changed(10, a)).as("old-style entry still recognised").isFalse();
        assertThat(panelHashes.changed(10, b)).isTrue();
        panelHashes.remember(12, b);
        panelHashes.save();
        var now = settingsStore.get("discord.messageHashes",
                new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, String>>() { }).orElseThrow();
        assertThat(now).containsKeys("10", "12").doesNotContainKey("11");
        assertThat(now.get("10")).as("old-style entry now has a time").contains("@");
        assertThat(panelHashes.changed(12, b)).isFalse();
    }

    @Autowired com.familyx.mercbot.report.LeaderboardService leaderboard;

    @Test
    void leaderboardIsOnlyRebuiltWhenSomethingOnItCouldHaveChanged() {
        org.springframework.test.util.ReflectionTestUtils.setField(
                org.springframework.aop.support.AopUtils.isAopProxy(leaderboard)
                        ? org.springframework.test.util.AopTestUtils.getUltimateTargetObject(leaderboard) : leaderboard,
                "lastDrawn", null);
        org.mockito.Mockito.clearInvocations(updater);
        leaderboard.refreshIfChanged();
        leaderboard.refreshIfChanged();
        verify(updater, org.mockito.Mockito.times(1)).request(eq("leaderboard"), any());

        Contract c = placeHits(REQ_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        hosp(VEXA, CAPX, TAMSIN, Instant.now().minusSeconds(120));
        pollAttacks();
        org.mockito.Mockito.clearInvocations(updater);
        leaderboard.refreshIfChanged();
        verify(updater, org.mockito.Mockito.times(1)).request(eq("leaderboard"), any());
    }
}
