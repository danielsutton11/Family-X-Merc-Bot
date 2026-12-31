package com.familyx.mercbot.e2e;

import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.discord.handlers.ControlPanelHandler;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Requester changes after acceptance: moving the start, and narrowing a faction contract to chosen members. */
class ContractChangesTest extends E2eTest {
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.hit.RejectedHits ctxRejected;

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.board.OverrideExpiry overrideExpiry;

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.hit.MissedHitCheck missedHitCheck;


    static final long REQ = 2000001, REQ_D = 7000001;
    static final long BC = 930001;
    static final long A = 2300001, B = 2300002, C = 2300003, D = 2300004;

    @Autowired ControlPanelHandler panel;
    @Autowired TargetRepository targetRepo;

    private Contract factionContract() {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(A, "Ahmed", BC);
        target(B, "Banksy", BC);
        target(C, "Bandito", BC);
        Draft d = draft(REQ_D, "Silver", Choices.Mode.HITS);
        d.forTarget = Choices.ForTarget.PERSONAL_FACTION;
        d.hitsInput = 1;
        assertThat(requests.loadFaction(d, BC)).isNull();
        assertThat(d.targetMode).as("Attack Faction: all members by default").isEqualTo(Choices.TargetMode.ALL);
        var q = requests.quote(d);
        assertThat(q).isInstanceOf(com.familyx.mercbot.request.RequestService.QuoteResult.Ready.class);
        var a = requests.accept(d, ((com.familyx.mercbot.request.RequestService.QuoteResult.Ready) q).quote(), REQ_D);
        Contract c = live(((com.familyx.mercbot.request.RequestService.AcceptResult.Placed) a).contract());
        assertThat(c.factionTarget()).isTrue();
        assertThat(c.allMembers()).isTrue();
        return c;
    }

    private Set<Long> activeTargets(Contract c) {
        return Set.copyOf(rows("SELECT target_torn_id FROM contract_target WHERE contract_id = ? AND roster_status = 'ACTIVE'",
                c.id()).stream().map(r -> ((Number) r.get("target_torn_id")).longValue()).toList());
    }

    // ------------------------------------------------------------------ picked before the war, everyone after

    /** Protect Faction: the requester's own faction BC has a war coming. */
    private Contract warSwitchContract(Instant warStart) {
        requester(REQ, REQ_D, "Requester", BC);
        target(A, "Ahmed", BC);
        target(B, "Banksy", BC);
        target(C, "Bandito", BC);
        torn.rankedWar(BC, 777, warStart);
        Draft d = draft(REQ_D, "Silver", Choices.Mode.DURATION);
        d.forTarget = Choices.ForTarget.MY_FACTION_MINE;
        d.factionRequest = true;
        assertThat(requests.loadFaction(d, BC)).isNull();
        assertThat(d.targetMode).as("the default for a war still to come").isEqualTo(Choices.TargetMode.WAR_SWITCH);
        assertThat(d.warSwitchAt).isEqualTo(warStart);
        d.picked.add(A);
        var q = requests.quote(d);
        assertThat(q).isInstanceOf(com.familyx.mercbot.request.RequestService.QuoteResult.Ready.class);
        var ready = ((com.familyx.mercbot.request.RequestService.QuoteResult.Ready) q).quote();
        assertThat(ready.targetCount()).isEqualTo(1);
        var a = requests.accept(d, ready, REQ_D);
        return live(((com.familyx.mercbot.request.RequestService.AcceptResult.Placed) a).contract());
    }

    @Test
    void pickedMembersUntilTheWarThenEveryMember() {
        Instant warStart = Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS);
        Contract c = warSwitchContract(warStart);
        assertThat(c.allMembers()).isFalse();
        assertThat(c.allMembersAt()).isEqualTo(warStart);
        assertThat(activeTargets(c)).containsExactly(A);
        assertThat(targetRepo.members(c.id())).extracting(TargetRepository.Member::tornId)
                .containsExactlyInAnyOrder(A, B, C, REQ);
        assertThat(c.attack()).as("Protect Faction always hospitalizes").isEqualTo(Choices.Attack.HOSPITALIZE);

        // Not yet: nothing changes
        clock.run();
        assertThat(activeTargets(c)).containsExactly(A);

        // The war starts
        jdbc.sql("UPDATE contract SET all_members_at = now() - interval '1 minute' WHERE id = ?").param(c.id()).update();
        clock.run();
        Contract after = reload(c);
        assertThat(after.allMembers()).isTrue();
        assertThat(after.allMembersAt()).isNull();
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, B, C, REQ);
    }

    @Test
    void aWarContractsLockedRosterIsntReReadFromTornEveryPass() {
        Instant warStart = Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS);
        Contract c = warSwitchContract(warStart);
        jdbc.sql("UPDATE contract SET all_members_at = now() - interval '1 minute' WHERE id = ?").param(c.id()).update();
        clock.run();
        assertThat(reload(c).allMembers()).isTrue();

        watch(); // first read
        java.util.function.Supplier<Long> rosterCalls = () -> torn.calls.stream()
                .filter(p -> p.equals("/faction/" + BC + "/members")).count();
        long before = rosterCalls.get();
        target(D, "Dave", BC);
        lastRosterRead(c, Duration.ofMinutes(2)); // past the normal 60 s, well inside the hour
        wakeWatcher();
        watcher.tick();
        assertThat(rosterCalls.get()).as("locked for the war: not read again").isEqualTo(before);
        assertThat(activeTargets(c)).doesNotContain(D);

        lastRosterRead(c, Duration.ofMinutes(61));
        wakeWatcher();
        watcher.tick();
        assertThat(rosterCalls.get()).as("hourly safety read").isEqualTo(before + 1);
    }

    @Test
    void aNonWarAllMembersContractStillFollowsItsRosterEveryMinute() {
        Contract c = factionContract();
        watch();
        target(D, "Dave", BC);
        lastRosterRead(c, Duration.ofMinutes(2));
        wakeWatcher();
        watcher.tick();
        assertThat(activeTargets(c)).contains(D);
    }

    /** Pretends the watcher last read this contract's roster {@code ago}. */
    @SuppressWarnings("unchecked")
    private void lastRosterRead(Contract c, Duration ago) {
        Object target = org.springframework.aop.support.AopUtils.isAopProxy(watcher)
                ? org.springframework.test.util.AopTestUtils.getUltimateTargetObject(watcher) : watcher;
        var map = (java.util.Map<String, Instant>) org.springframework.test.util.ReflectionTestUtils
                .getField(target, "lastFetch");
        map.put("r" + c.id(), Instant.now().minus(ago));
    }

    @Test
    void choosingMembersStopsTheSwitchAtWarStart() {
        Contract c = warSwitchContract(Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS));
        targetRepo.chooseMembers(c.id(), List.of(A, B));
        contracts.clearAllMembersAt(c.id()); // what Save on Choose members does
        assertThat(reload(c).allMembersAt()).isNull();
        clock.run();
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, B);
    }

    @Test
    void attackFactionHasNoSwitchEvenAgainstYourWarEnemy() {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(A, "Ahmed", BC);
        torn.rankedWar(CAPX, BC, Instant.now().plus(Duration.ofHours(3)));
        torn.rankedWar(BC, CAPX, Instant.now().plus(Duration.ofHours(3)));
        Draft d = draft(REQ_D, "Silver", Choices.Mode.DURATION);
        d.forTarget = Choices.ForTarget.MY_FACTION_OTHER;
        assertThat(requests.loadFaction(d, BC)).isNull();
        assertThat(d.warSwitchAt).isNull();
        assertThat(d.targetMode).isEqualTo(Choices.TargetMode.ALL);
    }

    // ------------------------------------------------------------------ choose members

    @Test
    void choosingMembersNarrowsTheContractAndJoinersArentAdded() {
        Contract c = factionContract();
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, B, C);
        long price = c.unitPrice();

        targetRepo.chooseMembers(c.id(), List.of(A, C));
        Contract after = reload(c);
        assertThat(after.allMembers()).isFalse();
        assertThat(after.unitPrice()).isEqualTo(price);
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, C);
        assertThat(targetRepo.members(c.id())).extracting(TargetRepository.Member::tornId).containsExactlyInAnyOrder(A, B, C);

        // A new joiner isn't added while members are chosen
        target(D, "Dave", BC);
        watch();
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, C);
        assertThat(targetRepo.forContract(c.id())).extracting(TargetRepository.BoardTarget::tornId)
                .containsExactlyInAnyOrder(A, C);
    }

    @Test
    void allMembersAgainRestoresEveryoneAndFollowsJoiners() {
        Contract c = factionContract();
        targetRepo.chooseMembers(c.id(), List.of(A));
        targetRepo.allMembersAgain(c.id());
        assertThat(reload(c).allMembers()).isTrue();
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, B, C);

        target(D, "Dave", BC);
        watch();
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, B, C, D);
    }

    @Test
    void choosingAgainCanBringBackAnExcludedMember() {
        Contract c = factionContract();
        targetRepo.chooseMembers(c.id(), List.of(A));
        targetRepo.chooseMembers(c.id(), List.of(A, B));
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, B);
    }

    @Test
    void hitsOnExcludedMembersDontCount() {
        Contract c = factionContract();
        placedAgo(c, Duration.ofMinutes(30));
        merc(2100002, 7100002, "Shade", MEDX, true);
        targetRepo.chooseMembers(c.id(), List.of(A));
        hosp(2100002, MEDX, B, Instant.now().minus(Duration.ofMinutes(20)));
        pollAttacks();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isZero();
    }

    // ------------------------------------------------------------------ start time

    private Contract scheduled(Instant start, Instant end) {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(A, "Ahmed", null);
        return live(placeDuration(REQ_D, "Silver", start, end, A));
    }

    private Contract liveFor(Duration ago) {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
        Contract c = scheduled(start, start.plus(Duration.ofHours(6)));
        placedAgo(c, ago.plusMinutes(10));
        jdbc.sql("UPDATE contract SET starts_at = now() - ?::interval WHERE id = ?")
                .params(ago.toSeconds() + " seconds", c.id()).update();
        merc(2100002, 7100002, "Shade", MEDX, true);
        return c;
    }

    @Test
    void aHitTheBoardHasNoRecordForIsRejectedForReview() {
        liveFor(Duration.ofHours(1));
        assumeBoardWatched = false;
        hosp(2100002, MEDX, A, Instant.now().minus(Duration.ofMinutes(20)));
        pollAttacks();
        assertThat(rows("SELECT accepted, reject_reason FROM hit")).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("accepted", false)
                        .containsEntry("reject_reason", com.familyx.mercbot.hit.HitRules.NO_RECORD));
    }

    @Test
    void aLateHitIsJudgedOnHowTheBoardSawTheTargetThen() {
        Contract c = liveFor(Duration.ofHours(1));
        long row = ((Number) rows("SELECT id FROM contract_target WHERE contract_id = ? AND target_torn_id = ?", c.id(), A)
                .getFirst().get("id")).longValue();
        // The board saw Ahmed online (hidden) from 40 to 10 minutes ago, then hittable.
        jdbc.sql("""
                INSERT INTO target_verdict (target_id, verdict, from_at, seen_until) VALUES
                (?, 'HIDDEN_ONLINE', now() - interval '40 minutes', now() - interval '10 minutes'),
                (?, 'SHOW', now() - interval '10 minutes', now())""").params(row, row).update();
        hosp(2100002, MEDX, A, Instant.now().minus(Duration.ofMinutes(25)));
        pollAttacks();
        attackPoller.reread();
        assertThat(rows("SELECT accepted, reject_reason FROM hit")).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("accepted", false)
                        .containsEntry("reject_reason", "status condition not met"));
    }

    /** C-0025, 31 Dec: started 3 s before the target had been away 20 minutes, ended 6 s after. */
    @Test
    void aHitStartedJustBeforeTheAwayTimeCountsIfItEndedAfterIt() {
        assertThat(awayHit("AWAY", 3, 0, "Offline", 1200)).containsEntry("accepted", true);
    }

    @Test
    void aHitOverBeforeTheAwayTimeIsStillRejected() {
        assertThat(awayHit("AWAY", 60, 0, "Offline", 1200)).containsEntry("accepted", false)
                .containsEntry("reject_reason", "status condition not met");
    }

    @Test
    void aTargetWhoWasOnlineIsStillRejected() {
        assertThat(awayHit("AWAY", 3, 0, "Online", 0)).containsEntry("accepted", false);
    }

    @Test
    void theBoardsRecordDecidesOnceTheTargetHasActedAgain() {
        // Their last action is now after the attack, but the board had them back on it before it ended
        assertThat(awayHit("AWAY", 3, 5, "Online", -60)).containsEntry("accepted", true);
    }

    @Test
    void anOnlyOnlineContractIsUnchanged() {
        assertThat(awayHit("ONLINE", 3, 0, "Offline", 1200)).containsEntry("accepted", false);
    }

    /**
     * One 30-second hit started {@code early} seconds before the away time was reached, 20 minutes ago.
     * {@code shownAfter}: the board saw them hittable that many seconds after it was reached (0: never).
     * {@code awayFor}: how long before then their last action (as last read) was.
     */
    private Map<String, Object> awayHit(String status, int early, int shownAfter, String lastStatus, int awayFor) {
        Contract c = liveFor(Duration.ofHours(1));
        assumeBoardWatched = false;
        jdbc.sql("UPDATE contract SET status_condition = ?, away_minutes = 20 WHERE id = ?").params(status, c.id()).update();
        long row = ((Number) rows("SELECT id FROM contract_target WHERE contract_id = ? AND target_torn_id = ?", c.id(), A)
                .getFirst().get("id")).longValue();
        Instant ready = Instant.now().minus(Duration.ofMinutes(20)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var ts = java.sql.Timestamp.from(ready.plusSeconds(shownAfter == 0 ? 600 : shownAfter));
        jdbc.sql("INSERT INTO target_verdict (target_id, verdict, from_at, seen_until) VALUES (?, ?, ?, ?), (?, 'SHOW', ?, now())")
                .params(row, "ONLINE".equals(status) ? "HIDDEN_OFFLINE" : "HIDDEN_ONLINE",
                        java.sql.Timestamp.from(ready.minusSeconds(600)), ts, row, ts).update();
        jdbc.sql("UPDATE contract_target SET last_state = 'Okay', last_action_at = ?, last_action_status = ? WHERE id = ?")
                .params(java.sql.Timestamp.from(ready.minusSeconds(awayFor)), lastStatus, row).update();
        hosp(2100002, MEDX, A, ready.minusSeconds(early));
        pollAttacks();
        attackPoller.reread();
        var hits = rows("SELECT accepted, reject_reason FROM hit");
        assertThat(hits).hasSize(1);
        return hits.getFirst();
    }

    @Test
    void aLeaderCanTakeBackAnAcceptedHitAndAcceptItAgain() {
        Contract c = liveFor(Duration.ofHours(1));
        hosp(2100002, MEDX, A, Instant.now().minus(Duration.ofMinutes(2)));
        pollAttacks();
        long hit = one("SELECT id FROM hit WHERE accepted", Long.class);
        var rejected = ctxRejected;
        assertThat(rejected.listAccepted(c.id())).hasSize(1);
        assertThat(rejected.mercsWithAccepted(c.id())).singleElement()
                .satisfies(m -> assertThat(m.name()).isEqualTo("Shade"));
        assertThat(rejected.listAccepted(c.id(), 2100002L)).hasSize(1);
        assertThat(rejected.listAccepted(c.id(), 999L)).isEmpty();
        assertThat(rejected.accepted(c.id(), hit)).isPresent();
        var out = rejected.reject(c.id(), hit, "Kestrel");
        assertThat(out.ok()).isTrue();
        assertThat(rows("SELECT accepted, reject_reason FROM hit")).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("accepted", false).containsEntry("reject_reason", "rejected by Kestrel"));
        assertThat(count("SELECT count(*) FROM hit_share")).isZero();
        assertThat(one("SELECT hits_done FROM contract_target WHERE contract_id = ? AND target_torn_id = ?", Integer.class,
                c.id(), A)).isZero();
        assertThat(rejected.reject(c.id(), hit, "Kestrel").ok()).as("not twice").isFalse();
        assertThat(rejected.accept(c.id(), hit).ok()).as("can be counted again").isTrue();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(1);
    }

    @Test
    void anUnusedOverrideIsRemovedAfterTheSetHours() {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
        Contract c = scheduled(start, start.plus(Duration.ofHours(6)));
        long row = ((Number) rows("SELECT id FROM contract_target WHERE contract_id = ? AND target_torn_id = ?", c.id(), A)
                .getFirst().get("id")).longValue();
        targetRepo.addOverride(row, "STATUS");
        jdbc.sql("UPDATE target_override SET created_at = now() - interval '3 hours'").update();
        targetRepo.addOverride(row, "STATUS"); // a newer one stays
        var expiry = overrideExpiry;
        assertThat(expiry.expire()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM target_override")).isEqualTo(1);

        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.OVERRIDE_EXPIRY_H, 4, 1L);
        jdbc.sql("UPDATE target_override SET created_at = now() - interval '3 hours'").update();
        assertThat(expiry.expire()).as("4 hours now").isZero();
    }

    @Test
    void anAttackTornShowsLateIsPickedUpByTheReread() {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
        Contract c = scheduled(start, start.plus(Duration.ofHours(6)));
        placedAgo(c, Duration.ofMinutes(60));
        jdbc.sql("UPDATE contract SET starts_at = now() - interval '50 minutes' WHERE id = ?").param(c.id()).update();
        merc(2100002, 7100002, "Shade", MEDX, true);
        pollAttacks(); // the regular pass moves on
        // Torn shows an attack from 20 minutes ago only now: behind the regular pass.
        hosp(2100002, MEDX, A, Instant.now().minus(Duration.ofMinutes(20)));
        pollAttacks();
        assertThat(count("SELECT count(*) FROM hit")).as("too late for the regular pass").isZero();
        boardWatchedEverything();
        attackPoller.reread();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(1);
        attackPoller.reread();
        assertThat(count("SELECT count(*) FROM hit")).as("never counted twice").isEqualTo(1);
    }

    @Test
    void aLeaderCanHaveAMissedHitCheckedFromItsAttackLogLink() {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
        Contract c = scheduled(start, start.plus(Duration.ofHours(6)));
        placedAgo(c, Duration.ofHours(3));
        jdbc.sql("UPDATE contract SET starts_at = now() - interval '2 hours' WHERE id = ?").param(c.id()).update();
        merc(2100002, 7100002, "Shade", MEDX, true);
        pollAttacks();
        // Older than the re-read's hour: only a leader's check finds it.
        torn.attack(MEDX, 2100002, A, "Hospitalized", Instant.now().minus(Duration.ofMinutes(90)),
                Instant.now().minus(Duration.ofMinutes(89)), true, "1bbeeff888697419339d17de7f1d5069");
        attackPoller.reread();
        assertThat(count("SELECT count(*) FROM hit")).isZero();

        boardWatchedEverything();
        var check = missedHitCheck;
        assertThat(check.check("not a link").found()).isFalse();
        var out = check.check("https://www.torn.com/page.php?sid=attackLog&ID=1bbeeff888697419339d17de7f1d5069");
        assertThat(out.found()).isTrue();
        assertThat(out.message()).startsWith("✅").contains("Ahmed");
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(1);
        assertThat(check.check("1bbeeff888697419339d17de7f1d5069").message()).as("asking again just reports it").startsWith("✅");
        assertThat(count("SELECT count(*) FROM hit")).isEqualTo(1);
    }

    @Test
    void anAttackStartedJustBeforeTheStartCountsIfItEndedAfterIt() {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);
        Contract c = scheduled(start, start.plus(Duration.ofHours(6)));
        placedAgo(c, Duration.ofMinutes(30));
        Instant began = Instant.now().minus(Duration.ofMinutes(5)).truncatedTo(ChronoUnit.SECONDS);
        jdbc.sql("UPDATE contract SET starts_at = ? WHERE id = ?").params(java.sql.Timestamp.from(began), c.id()).update();
        merc(2100002, 7100002, "Shade", MEDX, true);
        // Over before the start: still outside the window.
        torn.attack(MEDX, 2100002, A, "Hospitalized", began.minusSeconds(60), began.minusSeconds(10), true, null);
        // Started 2 seconds early, hospitalised 3 seconds after the start: counts.
        torn.attack(MEDX, 2100002, A, "Hospitalized", began.minusSeconds(2), began.plusSeconds(3), true, null);
        pollAttacks();
        assertThat(rows("SELECT accepted, reject_reason FROM hit ORDER BY started"))
                .extracting(r -> r.get("accepted"), r -> r.get("reject_reason"))
                .containsExactly(org.assertj.core.groups.Tuple.tuple(false, "outside the contract window"),
                        org.assertj.core.groups.Tuple.tuple(true, null));
    }

    @Test
    void requesterCanMoveTheStartBeforeItStarts() {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.MINUTES);
        Contract c = scheduled(start, start.plus(Duration.ofHours(6)));
        Instant later = start.plus(Duration.ofHours(1));
        String text = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
                .format(later.atOffset(java.time.ZoneOffset.UTC));
        assertThat(panel.changeStart(c, text, REQ_D)).startsWith("🕒");
        assertThat(reload(c).startsAt()).isEqualTo(later);
        assertThat(reload(c).endsAt()).as("the end moves with it").isEqualTo(later.plus(Duration.ofHours(6)));
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'CONTRACT_START_MOVED'")).isEqualTo(1);
    }

    @Test
    void anEndAtTheWarsStartStaysPutWhenTheStartMoves() {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.MINUTES);
        Contract c = scheduled(start, start.plus(Duration.ofHours(1)));
        jdbc.sql("UPDATE contract SET scenario = 'B' WHERE id = ?").param(c.id()).update();
        c = reload(c);
        assertThat(panel.changeStart(c, "01/01/2099 18:00", REQ_D)).contains("end has to be after the start");
        assertThat(panel.changeStart(c, "now", REQ_D)).contains("It still ends");
        assertThat(reload(c).endsAt()).isEqualTo(start.plus(Duration.ofHours(1)));
    }

    @Autowired com.familyx.mercbot.contract.ContractRestart restarts;

    @Test
    void aCompletedDurationContractRestartsWithANewEnd() {
        Contract c = liveFor(Duration.ofHours(4));
        jdbc.sql("UPDATE contract SET ends_at = now() - interval '1 minute' WHERE id = ?").param(c.id()).update();
        clock.run();
        assertThat(reload(c).status()).isEqualTo("COMPLETED");
        assertThat(restarts.restart(c.id(), Instant.now().minusSeconds(60), null, 1L).ok()).as("end in the past").isFalse();
        Instant end = Instant.now().plus(Duration.ofHours(10)).truncatedTo(ChronoUnit.MINUTES);
        assertThat(restarts.restart(c.id(), end, null, 1L).ok()).isTrue();
        clock.run();
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
        assertThat(reload(c).endsAt()).isEqualTo(end);
        assertThat(dms.to(REQ_D, "ends in")).as("no ending notice straight away").isEmpty();
    }

    @Test
    void onlyMercManagersGetTheRestartScreen() {
        Contract c = liveFor(Duration.ofHours(4));
        contracts.setStatus(c.id(), List.of("ACTIVE"), "ENDED");
        String go = com.familyx.mercbot.discord.CustomId.of("cp", "restartgo", c.id());
        Clicks.Answer no = new Clicks.Answer();
        panel.button(Clicks.button(go, REQ_D, null, no), com.familyx.mercbot.discord.CustomId.parse(go));
        assertThat(no.modals).isEmpty();
        assertThat(no.replies).singleElement().asString().contains("Only Merc Managers");
    }

    /** The SQL given to Dan to put C-0025 back (31 Dec 2026), run against a contract the clock completed. */
    @Test
    void aCompletedContractPutBackBySqlRunsAgain() {
        Contract c = liveFor(Duration.ofHours(4));
        hosp(2100002, MEDX, A, Instant.now().minus(Duration.ofMinutes(20)));
        pollAttacks();
        jdbc.sql("UPDATE contract SET ends_at = now() - interval '1 minute' WHERE id = ?").param(c.id()).update();
        clock.run();
        assertThat(reload(c).status()).isEqualTo("COMPLETED");
        assertThat(jdbc.sql("""
                UPDATE contract SET status = 'ACTIVE', ends_at = now() + interval '1 day', ended_at = NULL,
                    final_pending = FALSE, thread_closing_at = NULL, started_announced = FALSE, updated_at = now()
                WHERE ref = ? AND status = 'COMPLETED'""").param(c.ref()).update()).isEqualTo(1);
        clock.run();
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
        assertThat(reload(c).running(Instant.now())).isTrue();
        hosp(2100002, MEDX, A, Instant.now().minus(Duration.ofSeconds(70)));
        pollAttacks();
        assertThat(count("SELECT count(*) FROM hit WHERE accepted")).isEqualTo(2);
        clock.run();
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
    }

    @Test
    void theRequesterAndDelegatesAreToldOnceWhenAThirdOfTheTimeIsLeft() {
        Contract c = scheduled(null, Instant.now().plus(Duration.ofHours(48)));
        long friend = 7000055;
        delegateRepo.replace(c.id(), List.of(new com.familyx.mercbot.contract.DelegateRepository.Delegate(friend, 2100009, "Friend")), REQ_D);
        timesAre(c, 31, 17); // 17 of 48 hours left: over a third
        clock.run();
        assertThat(dms.to(REQ_D, "ends in")).isEmpty();
        timesAre(c, 33, 15);
        clock.run();
        clock.run();
        assertThat(dms.to(REQ_D, "ends in 15h")).as("once").hasSize(1);
        assertThat(dms.to(friend, "ends in 15h")).hasSize(1);

        // Same end saved again: nothing new. Extended by 10 hours: told again with a third of those 25 left, not now.
        contracts.updateEnd(c.id(), reload(c).endsAt());
        clock.run();
        assertThat(dms.to(REQ_D, "ends in")).hasSize(1);
        contracts.updateEnd(c.id(), reload(c).endsAt().plus(Duration.ofHours(10)));
        clock.run();
        assertThat(dms.to(REQ_D, "ends in")).as("not straight after changing it").hasSize(1);
        jdbc.sql("UPDATE contract SET end_set_at = now() - interval '18 hours', ends_at = now() + interval '7 hours' WHERE id = ?")
                .param(c.id()).update();
        clock.run();
        assertThat(dms.to(REQ_D, "ends in 7h")).hasSize(1);
    }

    @Test
    void noEndingNoticeBeforeTheStartWithoutAnEndOrWhenTurnedOff() {
        Contract later = scheduled(Instant.now().plus(Duration.ofHours(1)), Instant.now().plus(Duration.ofHours(1).plusMinutes(5)));
        Contract open = scheduled(null, null);
        clock.run();
        assertThat(dms.to(REQ_D, "ends in")).isEmpty();
        timesAre(later, 40, 2);
        botSettings.set(com.familyx.mercbot.settings.BotSettings.ENDING_NOTICE_PCT, 0, 1L);
        clock.run();
        assertThat(dms.to(REQ_D, "ends in")).isEmpty();
        botSettings.set(com.familyx.mercbot.settings.BotSettings.ENDING_NOTICE_PCT, 33, 1L);
        clock.run();
        assertThat(dms.to(REQ_D, "ends in 2h")).hasSize(1);
        assertThat(reload(open).endsAt()).isNull();
    }

    @Autowired com.familyx.mercbot.settings.BotSettings botSettings;

    private void timesAre(Contract c, int startedHoursAgo, int hoursLeft) {
        jdbc.sql("UPDATE contract SET starts_at = now() - make_interval(hours => ?), ends_at = now() + make_interval(hours => ?) WHERE id = ?")
                .params(startedHoursAgo, hoursLeft, c.id()).update();
    }

    @Test
    void startCanBeBroughtForwardToNow() {
        Instant start = Instant.now().plus(Duration.ofHours(2));
        Contract c = scheduled(start, null);
        assertThat(panel.changeStart(c, "now", REQ_D)).contains("now starts now");
        assertThat(reload(c).running(Instant.now().plusSeconds(1))).isTrue();
    }

    @Test
    void startCantBeMovedOnceStartedOrIntoThePast() {
        Instant start = Instant.now().plus(Duration.ofHours(2));
        Contract c = scheduled(start, null);
        assertThat(panel.changeStart(c, "01/01/2020 10:00", REQ_D)).contains("now or in the future");
        assertThat(panel.changeStart(c, "tomorrow", REQ_D)).contains("Times should look like");

        Contract started = scheduled(null, null);
        assertThat(panel.changeStart(started, "now", REQ_D)).contains("already started");
    }

    // ------------------------------------------------------------------ delegates

    @Autowired com.familyx.mercbot.contract.DelegateRepository delegateRepo;
    @Autowired com.familyx.mercbot.request.TornLookups tornLookups;

    @Test
    void delegatesCanUseThePanelUntilTakenOff() {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(A, "Ahmed", null);
        Contract c = live(placeHits(REQ_D, "Silver", 1, A));
        long friend = 7100009;
        assertThat(panel.canUse(c, REQ_D, null)).isTrue();
        assertThat(panel.canUse(c, friend, null)).isFalse();

        delegateRepo.replace(c.id(), List.of(new com.familyx.mercbot.contract.DelegateRepository.Delegate(friend, 2100009, "Friend")), REQ_D);
        assertThat(panel.canUse(c, friend, null)).isTrue();

        delegateRepo.replace(c.id(), List.of(), REQ_D);
        assertThat(panel.canUse(c, friend, null)).isFalse();
    }

    @Test
    void candidatesAreFactionMembersWhoseDiscordIsInTheServer() {
        var members = List.of(
                new com.familyx.mercbot.request.TornLookups.Player(1, "Zed", 50, CAPX, "Capacity X", false),
                new com.familyx.mercbot.request.TornLookups.Player(2, "amy", 50, CAPX, "Capacity X", false),
                new com.familyx.mercbot.request.TornLookups.Player(3, "NoLink", 50, CAPX, "Capacity X", false),
                new com.familyx.mercbot.request.TornLookups.Player(4, "Left", 50, CAPX, "Capacity X", false));
        var linked = java.util.Map.of(1L, 11L, 2L, 22L, 4L, 44L);
        var inServer = Set.of(11L, 22L);
        assertThat(ControlPanelHandler.combine(members, linked, inServer))
                .extracting(ControlPanelHandler.Candidate::name).containsExactly("amy", "Zed");
    }

    @Test
    void discordLinkIsLookedUpByTornId() throws Exception {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(A, "Ahmed", null);
        assertThat(tornLookups.discordIdForTorn(REQ)).contains(REQ_D);
        assertThat(tornLookups.discordIdForTorn(A)).isEmpty();
    }

    // ------------------------------------------------------------------ "Selected Only" contracts

    @Autowired com.familyx.mercbot.request.TornLookups lookups;

    /** Attack Faction, "Selected Only" with just Ahmed picked: the others aren't saved on the contract. */
    private Contract selectedOnlyContract() {
        requester(REQ, REQ_D, "Requester", CAPX);
        target(A, "Ahmed", BC);
        target(B, "Banksy", BC);
        target(C, "Bandito", BC);
        Draft d = draft(REQ_D, "Silver", Choices.Mode.HITS);
        d.forTarget = Choices.ForTarget.PERSONAL_FACTION;
        d.hitsInput = 1;
        assertThat(requests.loadFaction(d, BC)).isNull();
        d.targetMode = Choices.TargetMode.PICKED;
        d.picked.add(A);
        var q = requests.quote(d);
        var a = requests.accept(d, ((com.familyx.mercbot.request.RequestService.QuoteResult.Ready) q).quote(), REQ_D);
        return live(((com.familyx.mercbot.request.RequestService.AcceptResult.Placed) a).contract());
    }

    private List<TargetRepository.Member> rosterOf(long faction) throws Exception {
        return lookups.faction(faction).members().stream()
                .map(p -> new TargetRepository.Member(0, p.id(), p.name(), p.level(), false)).toList();
    }

    @Test
    void choosingMembersLaterListsTheWholeFactionNotJustTheOriginalPicks() throws Exception {
        Contract c = selectedOnlyContract();
        assertThat(targetRepo.members(c.id())).as("only the pick was saved").extracting(TargetRepository.Member::tornId)
                .containsExactly(A);

        List<TargetRepository.Member> list = ControlPanelHandler.pickable(targetRepo.members(c.id()), rosterOf(BC));
        assertThat(list).extracting(TargetRepository.Member::name).containsExactly("Ahmed", "Bandito", "Banksy");
        assertThat(list).filteredOn(TargetRepository.Member::chosen).extracting(TargetRepository.Member::tornId)
                .as("ticked: the current targets").containsExactly(A);

        panel.choose(c, List.of(A, C), rosterOf(BC)); // Save with Bandito added
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, C);
        assertThat(one("SELECT hits_required FROM contract_target WHERE contract_id = ? AND target_torn_id = ?",
                Integer.class, c.id(), C)).as("same hits as the others").isEqualTo(1);

        panel.choose(c, List.of(C), rosterOf(BC)); // and Ahmed taken off again
        assertThat(activeTargets(c)).containsExactly(C);
    }

    @Test
    void aMemberWhoJoinedSinceCanBePickedToo() throws Exception {
        Contract c = factionContract();
        targetRepo.chooseMembers(c.id(), List.of(A));
        target(D, "Dave", BC); // joined after members were chosen, so not on the contract
        assertThat(ControlPanelHandler.pickable(targetRepo.members(c.id()), rosterOf(BC)))
                .extracting(TargetRepository.Member::tornId).containsExactlyInAnyOrder(A, B, C, D);
        panel.choose(c, List.of(A, D), rosterOf(BC));
        assertThat(activeTargets(c)).containsExactlyInAnyOrder(A, D);
    }

    @Test
    void tickingInALaterListWorksWhenTheFactionIsBiggerThanWhatWasSaved() throws Exception {
        Contract c = selectedOnlyContract(); // only Ahmed saved
        // The second list on the screen (the faction has more than 25 members), with Bandito ticked.
        String menuId = com.familyx.mercbot.discord.CustomId.of("cp", "mpick", c.id(), 1);
        var menu = net.dv8tion.jda.api.components.selections.StringSelectMenu.create(menuId)
                .addOption("Bandito", Long.toString(C)).addOption("Banksy", Long.toString(B))
                .setRequiredRange(0, 2).build();
        var out = new Clicks.Answer();
        var event = Clicks.select(menu, List.of(Long.toString(C)), REQ_D, Clicks.member(REQ_D), out);
        org.assertj.core.api.Assertions.assertThatCode(() -> panel.stringSelect(event,
                com.familyx.mercbot.discord.CustomId.parse(menuId))).doesNotThrowAnyException();

        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(panel);
        @SuppressWarnings("unchecked")
        var picks = (java.util.Map<String, java.util.Set<Long>>) org.springframework.test.util.ReflectionTestUtils
                .getField(target, "picks");
        assertThat(picks.values()).singleElement().satisfies(p -> assertThat(p).containsExactlyInAnyOrder(A, C));
    }
}
