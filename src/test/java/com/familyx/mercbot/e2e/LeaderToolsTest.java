package com.familyx.mercbot.e2e;

import com.familyx.mercbot.dm.DmCleanup;
import com.familyx.mercbot.inbox.InboxService;
import com.familyx.mercbot.keys.KeyPoolMonitor;
import com.familyx.mercbot.reputation.ReputationService;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.request.RequestService;
import com.familyx.mercbot.reset.HardResetService;
import com.familyx.mercbot.suspension.SuspensionService;
import com.familyx.mercbot.tier.TierRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/** Phase 4: approvals, requesters, reputation, inbox, alerts, suspensions, settings and the hard reset. */
class LeaderToolsTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;       // outsider
    static final long FAM = 2000002, FAM_D = 7000002;       // in Med X
    static final long VEXA = 2100001, VEXA_D = 7100001;
    static final long TAMSIN = 2200001, GRIMLY = 2200002, OSKAR = 2200003;
    static final long OUTSIDER = 2900001, OUTSIDER_FACTION = 555;
    static final Instant T20 = Instant.now().minus(Duration.ofMinutes(20));

    @Autowired ReputationService reputation;
    @Autowired InboxService inbox;
    @Autowired SuspensionService suspensions;
    @Autowired HardResetService reset;
    @Autowired DmCleanup dmCleanup;
    @Autowired KeyPoolMonitor keyPoolMonitor;
    @Autowired TierRepository tiers;
    @Autowired com.familyx.mercbot.outside.OutsideService outside;

    @BeforeEach
    void world() {
        requester(REQ, REQ_D, "Outsider Req", null);
        requester(FAM, FAM_D, "Family Req", MEDX);
        merc(VEXA, VEXA_D, "Vexa", CAPX);
        target(TAMSIN, "Tamsin", null);
        target(GRIMLY, "Gr1mly", null);
        target(OSKAR, "Oskar", null);
        torn.faction(OUTSIDER_FACTION, "Hired Guns");
        torn.player(OUTSIDER, "Hosp_Hero", OUTSIDER_FACTION, null);
    }

    // ------------------------------------------------------------------ approvals and requesters

    @Test
    void familyIsAutoAcceptedAndOutsidersWaitThenGetRejectedWithAReason() {
        assertThat(placeHits(FAM_D, "Gold", 1, TAMSIN).status()).isEqualTo("ACTIVE");
        Contract c = placeHits(REQ_D, "Gold", 1, GRIMLY);
        assertThat(c.status()).isEqualTo("PENDING_APPROVAL");
        approvals.decide(c.id(), false, LEADER_DISCORD, "Not this week", null);
        assertThat(reload(c).status()).isEqualTo("REJECTED");
        assertThat(dms.to(REQ_D, "wasn't approved")).singleElement()
                .satisfies(d -> assertThat(d.all()).contains("Not this week"));
    }

    @Test
    void highReputationIsAutoAccepted() {
        requests.gate(REQ_D, null); // creates the requester at the starting score
        jdbc.sql("UPDATE requester SET score = 70 WHERE torn_id = ?").param(REQ).update();
        assertThat(placeHits(REQ_D, "Gold", 1, TAMSIN).status()).isEqualTo("ACTIVE");
    }

    @Test
    void blacklistedRequesterIsRefusedWithTheReason() {
        requests.gate(REQ_D, null);
        jdbc.sql("UPDATE requester SET blacklisted = TRUE, blacklist_reason = 'Never paid' WHERE torn_id = ?")
                .param(REQ).update();
        RequestService.Gate g = requests.gate(REQ_D, null);
        assertThat(g).isInstanceOf(RequestService.Gate.Blocked.class);
        assertThat(((RequestService.Gate.Blocked) g).reason()).contains("Never paid");
    }

    @Test
    void protectedFactionAndFamilyTargetsAreRefusedAtTheQuote() {
        jdbc.sql("INSERT INTO protected_faction (torn_faction_id, reason, added_by) VALUES (?, 'Ally', 1)")
                .param(OUTSIDER_FACTION).update();
        Draft d = draft(REQ_D, "Gold", com.familyx.mercbot.request.Choices.Mode.HITS);
        requests.loadPlayers(d, String.valueOf(OUTSIDER));
        assertThat(requests.quote(d)).isInstanceOf(RequestService.QuoteResult.Denied.class);

        Draft d2 = draft(REQ_D, "Gold", com.familyx.mercbot.request.Choices.Mode.HITS);
        requests.loadPlayers(d2, String.valueOf(VEXA)); // a Capacity X member
        assertThat(requests.quote(d2)).isInstanceOf(RequestService.QuoteResult.Denied.class);
    }

    @Test
    void requesterWithDmsClosedCanStillRequest() {
        // Everything for the requester now goes in the contract's thread, so DMs don't matter.
        dms.closed.add(REQ_D);
        assertThat(requests.gate(REQ_D, null)).isInstanceOf(RequestService.Gate.Ok.class);
        assertThat(dms.to(REQ_D)).as("no test DM").isEmpty();
    }

    @Test
    void reputationOnTimeAndCompleted() {
        Contract c = placeHits(FAM_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        endNow(c);
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        Map<String, Object> inv = rows("SELECT * FROM invoice").get(0);
        int before = one("SELECT score FROM requester WHERE torn_id = ?", Integer.class, FAM);
        invoices.pay(((Number) inv.get("id")).longValue(), ((Number) inv.get("total")).longValue(), null, LEADER_DISCORD);
        assertThat(one("SELECT score FROM requester WHERE torn_id = ?", Integer.class, FAM)).isEqualTo(before + 5 + 2);
        assertThat(rows("SELECT reason FROM reputation_event ORDER BY id")).extracting(r -> r.get("reason"))
                .contains(ReputationService.PAID_ON_TIME, ReputationService.COMPLETED);
    }

    @Test
    void unpaidAWeekCostsTwentyFiveAndNeverBlacklistsByItself() {
        Contract c = placeHits(FAM_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        endNow(c);
        endedAgo(c, Duration.ofMinutes(7));
        pollAttacks();
        int before = one("SELECT score FROM requester WHERE torn_id = ?", Integer.class, FAM);
        jdbc.sql("UPDATE invoice SET due_at = now() - interval '8 days'").update();
        reputation.unpaidWeek();
        reputation.unpaidWeek();
        assertThat(one("SELECT score FROM requester WHERE torn_id = ?", Integer.class, FAM)).isEqualTo(before - 25);
        assertThat(one("SELECT blacklisted FROM requester WHERE torn_id = ?", Boolean.class, FAM)).isFalse();
    }

    // ------------------------------------------------------------------ old inbox messages

    @Autowired com.familyx.mercbot.inbox.InboxRepository inboxMessages;

    @Test
    void oldInboxMessagesStillShowOnTheContract() {
        Contract c = placeHits(FAM_D, "Gold", 1, TAMSIN);
        assertThat(inbox.conversation(c)).isNull();
        inboxMessages.add(c.id(), true, FAM_D, "Family Req", "Can you hurry?");
        inboxMessages.add(c.id(), false, LEADER_DISCORD, "Kestrel", "On it.");
        assertThat(inbox.conversation(c)).contains("Can you hurry?").contains("On it.")
                .contains("from before contract chat");
    }

    // ------------------------------------------------------------------ outside merc services

    private void hospitalisedByOutsider(long target, String verb) {
        torn.status(target, "Hospital", Instant.now().plus(Duration.ofMinutes(30)),
                verb + " by <a href = \"http://www.torn.com/profiles.php?XID=" + OUTSIDER + "\">Hosp_Hero</a>");
    }

    @Test
    void threeTargetsHospitalisedByOutsidersRaiseTheDefensiveCard() {
        Contract c = placeHits(FAM_D, "Gold", 1, TAMSIN, GRIMLY, OSKAR);
        watch(); // all okay
        hospitalisedByOutsider(TAMSIN, "Hospitalized");
        hospitalisedByOutsider(GRIMLY, "Hospitalized");
        watch();
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'OUTSIDE_DEFENSIVE'")).isZero();
        hospitalisedByOutsider(OSKAR, "Hospitalized");
        watch();
        assertThat(count("SELECT count(*) FROM outside_attack_event")).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'OUTSIDE_DEFENSIVE'")).isEqualTo(1);
        assertThat(dms.to(FAM_D, "paused")).as("requester only told if leaders pause").isEmpty();

        assertThat(outside.pause(reload(c), LEADER_DISCORD, 0)).isTrue();
        assertThat(reload(c).status()).isEqualTo("PAUSED");
    }

    @Test
    void threeMugsByOutsidersSendUrgentPings() {
        // Mugs only count while the targets' faction has a ranked war scheduled (against someone else)
        torn.rankedWar(777, 888, java.time.Instant.now().plus(java.time.Duration.ofHours(12)));
        target(TAMSIN, "Tamsin", 777L);
        target(GRIMLY, "Gr1mly", 777L);
        target(OSKAR, "Oskar", 777L);
        placeHits(FAM_D, "Gold", 1, TAMSIN, GRIMLY, OSKAR);
        watch();
        hospitalisedByOutsider(TAMSIN, "Mugged");
        hospitalisedByOutsider(GRIMLY, "Mugged");
        hospitalisedByOutsider(OSKAR, "Attacked");
        watch();
        verify(pings, atLeastOnce()).urgent(any(), any(), any(), any(), any());
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'OUTSIDE_OFFENSIVE'")).isEqualTo(1);
    }

    @Test
    void ourOwnMercsDontCountAsOutsiders() {
        placeHits(FAM_D, "Gold", 1, TAMSIN, GRIMLY, OSKAR);
        watch();
        for (long t : new long[] {TAMSIN, GRIMLY, OSKAR}) {
            torn.status(t, "Hospital", Instant.now().plus(Duration.ofMinutes(30)),
                    "Hospitalized by <a href = \"http://www.torn.com/profiles.php?XID=" + VEXA + "\">Vexa</a>");
        }
        watch();
        assertThat(count("SELECT count(*) FROM outside_attack_event")).isZero();
    }

    // ------------------------------------------------------------------ suspensions

    @Test
    void suspendThenExpireTellsTheMerc() {
        suspensions.suspend(VEXA, SuspensionService.Length.H24, "Three no-shows", LEADER_DISCORD);
        assertThat(dms.to(VEXA_D)).anySatisfy(d -> assertThat(d.all()).contains("Three no-shows"));
        assertThat(one("SELECT claims_suspended_until > now() FROM merc WHERE torn_id = ?", Boolean.class, VEXA)).isTrue();
        jdbc.sql("UPDATE merc SET claims_suspended_until = now() - interval '1 minute' WHERE torn_id = ?").param(VEXA)
                .update();
        suspensions.expire();
        assertThat(one("SELECT claims_suspended_until FROM merc WHERE torn_id = ?", java.sql.Timestamp.class, VEXA))
                .isNull();
        assertThat(dms.to(VEXA_D)).hasSizeGreaterThanOrEqualTo(2);
    }

    // ------------------------------------------------------------------ settings apply to new contracts only

    @Test
    void billingAndPriceChangesOnlyAffectNewContracts() {
        Contract before = placeHits(FAM_D, "Gold", 1, TAMSIN);
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.MONEY_CUT, new BigDecimal("2.5"), null);
        tiers.addPrice(tierId("Gold"), 3_500_000, 1);
        Contract after = placeHits(FAM_D, "Gold", 1, GRIMLY);
        assertThat(one("SELECT faction_cut_pct FROM contract WHERE id = ?", BigDecimal.class, before.id()))
                .isEqualByComparingTo("1");
        assertThat(one("SELECT faction_cut_pct FROM contract WHERE id = ?", BigDecimal.class, after.id()))
                .isEqualByComparingTo("2.5");
        assertThat(before.unitPrice()).isEqualTo(2_900_000L);
        assertThat(after.unitPrice()).isEqualTo(3_500_000L);
    }

    // ------------------------------------------------------------------ key pool safeguard

    @Test
    void keyPoolBusyCardComesAndGoes() {
        Instant t = Instant.now();
        invoke(keyPoolMonitor, "run", 0.85, t);
        assertThat(keyPoolMonitor.busy()).isTrue();
        assertThat(settingsRepo.get("keys.busyCardId", Long.class)).isPresent();
        invoke(keyPoolMonitor, "run", 0.5, t.plus(Duration.ofMinutes(1)));
        assertThat(keyPoolMonitor.busy()).as("not calm for long enough").isTrue();
        invoke(keyPoolMonitor, "run", 0.5, t.plus(Duration.ofMinutes(12)));
        assertThat(keyPoolMonitor.busy()).isFalse();
        assertThat(settingsRepo.get("keys.busyCardId", Long.class)).isEmpty();
    }

    private static void invoke(Object bean, String method, double ratio, Instant now) {
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(bean, method, ratio, now);
    }

    // ------------------------------------------------------------------ DM cleanup

    @Test
    void dmCleanupDeletesTimedDmsAndKeepsRecords() {
        dms.send(REQ_D, com.familyx.mercbot.discord.Dms.Clean.after("DM_TEST", Duration.ofMinutes(1)),
                new net.dv8tion.jda.api.EmbedBuilder().setTitle("timed").build()); // a timed DM: gone after a minute
        assertThat(count("SELECT count(*) FROM dm_message WHERE kind = 'DM_TEST'")).isEqualTo(1);
        jdbc.sql("UPDATE dm_message SET delete_at = now() - interval '1 second'").update();
        dmCleanup.run();
        assertThat(count("SELECT count(*) FROM dm_message")).isZero();
    }

    // ------------------------------------------------------------------ hard reset

    @Test
    void hardResetWipesThePickedGroupsAndKeepsSettings() {
        Contract c = placeHits(FAM_D, "Gold", 1, TAMSIN);
        placedAgo(c, Duration.ofMinutes(30));
        hosp(VEXA, CAPX, TAMSIN, T20);
        pollAttacks();
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.BOARD_FAST_S, 7, null);

        HardResetService.Preview p = reset.preview(EnumSet.allOf(HardResetService.Group.class));
        assertThat(p.counts().values().stream().mapToLong(Long::longValue).sum()).isPositive();
        reset.run(EnumSet.allOf(HardResetService.Group.class), LEADER_DISCORD);

        for (String table : new String[] {"contract", "hit", "hit_share", "invoice", "requester", "merc", "claim"}) {
            assertThat(count("SELECT count(*) FROM " + table)).as(table).isZero();
        }
        assertThat(count("SELECT count(*) FROM tier")).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM family_faction")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM api_key WHERE kind = 'LEADER'")).isEqualTo(2);
        assertThat(settings.boardFastSeconds()).isEqualTo(7);

        // Numbers start again, and a requester seen in the last 10 minutes can still request (bug fixed).
        merc(VEXA, VEXA_D, "Vexa", CAPX); // Gold has a merc again, so it's offered
        jdbc.sql("UPDATE tier SET auto_hidden = FALSE").update();
        Contract again = placeHits(FAM_D, "Gold", 1, TAMSIN);
        assertThat(again.ref()).isEqualTo("C-0001");
    }
}
