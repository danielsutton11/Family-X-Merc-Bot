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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Requester changes after acceptance: moving the start, and narrowing a faction contract to chosen members. */
class ContractChangesTest extends E2eTest {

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

    @Test
    void requesterCanMoveTheStartBeforeItStarts() {
        Instant start = Instant.now().plus(Duration.ofHours(2)).truncatedTo(ChronoUnit.MINUTES);
        Contract c = scheduled(start, start.plus(Duration.ofHours(6)));
        String result = panel.changeStart(c, "2099-01-01 18:00", REQ_D);
        assertThat(result).contains("end has to be after the start");

        Instant later = start.plus(Duration.ofHours(1));
        String text = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                .format(later.atOffset(java.time.ZoneOffset.UTC));
        assertThat(panel.changeStart(c, text, REQ_D)).startsWith("🕒");
        assertThat(reload(c).startsAt()).isEqualTo(later);
        assertThat(count("SELECT count(*) FROM audit_event WHERE action = 'CONTRACT_START_MOVED'")).isEqualTo(1);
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
        assertThat(panel.changeStart(c, "2020-01-01 10:00", REQ_D)).contains("now or in the future");
        assertThat(panel.changeStart(c, "tomorrow", REQ_D)).contains("Times should look like");

        Contract started = scheduled(null, null);
        assertThat(panel.changeStart(started, "now", REQ_D)).contains("already started");
    }
}
