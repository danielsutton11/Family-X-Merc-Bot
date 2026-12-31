package com.familyx.mercbot.e2e;

import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.request.RequestService;
import com.familyx.mercbot.web.TornKeyAuth;
import com.familyx.mercbot.web.WarPanelServer;
import com.familyx.mercbot.web.WarPanelService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The war panel userscript's API: who can see what, the panel's actions, and Merc Me. */
class WarPanelTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;
    static final long OTHER = 2000002, OTHER_D = 7000002;
    static final long VEXA = 2100001, VEXA_D = 7100001; // Gold merc, so Hit Me is on offer
    static final long BC = 930001, ENEMY = 777;
    static final long A = 2300001, B = 2300002;

    @Autowired TornKeyAuth auth;
    @Autowired WarPanelService web;
    @Autowired com.familyx.mercbot.web.WarPanelRequests webRequests;
    @Autowired TargetRepository targetRepo;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void world() {
        merc(VEXA, VEXA_D, "Vexa", CAPX);
        requester(REQ, REQ_D, "Requester", BC);
        requester(OTHER, OTHER_D, "Other", BC);
        target(A, "Ahmed", BC);
        target(B, "Banksy", BC);
        torn.faction(BC, "Bravo Company");
    }

    private TornKeyAuth.TornUser user(long tornId) throws Exception {
        return auth.check(key(tornId));
    }

    /** Fake keys are "fake-owner-faction"; the API wants 16 letters and digits, so map one to the other. */
    private String key(long tornId) {
        String k = ("K" + tornId + "000000000000000").substring(0, 16);
        torn.keyOwners.put(k, tornId);
        return k;
    }

    /** Protect Faction for BC with a war coming, only A picked until it starts. */
    private Contract protect() {
        torn.rankedWar(BC, ENEMY, Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS));
        Draft d = draft(REQ_D, "Silver", Choices.Mode.DURATION);
        d.forTarget = Choices.ForTarget.MY_FACTION_MINE;
        d.factionRequest = true;
        assertThat(requests.loadFaction(d, BC)).isNull();
        d.picked.add(A);
        var q = requests.quote(d);
        assertThat(q).isInstanceOf(RequestService.QuoteResult.Ready.class);
        var a = requests.accept(d, ((RequestService.QuoteResult.Ready) q).quote(), REQ_D);
        return live(((RequestService.AcceptResult.Placed) a).contract());
    }

    @Test
    void theRequesterSeesTheirWarContractAndCanPauseAndResumeIt() throws Exception {
        Contract c = protect();
        var me = web.me(user(REQ));
        assertThat((List<?>) me.get("contracts")).hasSize(1);

        Map<String, Object> panel = web.panel(c.id(), user(REQ));
        assertThat(panel.get("ref")).isEqualTo(c.ref());
        assertThat(panel.get("role")).isEqualTo("requester");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> actions = (List<Map<String, String>>) panel.get("actions");
        assertThat(actions).extracting(x -> x.get("value")).contains("pause", "edit", "members", "override", "end", "cancel");

        assertThat(web.act(c.id(), "pause", mapper.createObjectNode(), user(REQ))).contains("paused");
        assertThat(reload(c).status()).isEqualTo("PAUSED");
        assertThat(web.act(c.id(), "resume", mapper.createObjectNode(), user(REQ))).contains("back on the boards");
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
    }

    @Test
    void someoneElseInTheFactionCantSeeOrChangeIt() throws Exception {
        Contract c = protect();
        requests.gate(OTHER_D, null);
        assertThat((List<?>) web.me(user(OTHER)).get("contracts")).isEmpty();
        assertThatThrownBy(() -> web.act(c.id(), "end", mapper.createObjectNode(), user(OTHER)))
                .isInstanceOf(WarPanelService.WebError.class).hasMessageContaining("requester and their delegates");
        assertThat(reload(c).status()).isEqualTo("ACTIVE");
    }

    @Test
    void aDelegateCanUseIt() throws Exception {
        Contract c = protect();
        jdbc.sql("INSERT INTO contract_delegate (contract_id, discord_id, torn_id, name, added_by) VALUES (?, ?, ?, ?, ?)")
                .params(c.id(), OTHER_D, OTHER, "Other", REQ_D).update();
        assertThat(web.panel(c.id(), user(OTHER)).get("role")).isEqualTo("delegate");
        assertThat(web.act(c.id(), "pause", mapper.createObjectNode(), user(OTHER))).contains("paused");
        assertThat(reload(c).status()).isEqualTo("PAUSED");
    }

    @Test
    void conditionsAreCheckedThenSavedTogether() throws Exception {
        Contract c = protect();
        var bad = mapper.createObjectNode().put("status", "AWAY").put("awayMinutes", 0).put("revivable", true)
                .put("abroad", true);
        assertThatThrownBy(() -> web.act(c.id(), "conditions", bad, user(REQ)))
                .isInstanceOf(WarPanelService.WebError.class).hasMessageContaining("minutes");
        var good = mapper.createObjectNode().put("status", "AWAY").put("awayMinutes", 45).put("revivable", true)
                .put("early", true).put("abroad", true).put("end", "");
        assertThat(web.act(c.id(), "conditions", good, user(REQ))).startsWith("✅");
        var k = reload(c).conditions();
        assertThat(k.status()).isEqualTo(Choices.Status.AWAY);
        assertThat(k.awayMinutes()).isEqualTo(45);
        assertThat(k.allowRevivable()).isTrue();
        assertThat(k.allowOverseas()).isTrue();
    }

    @Test
    void mercMeOnTheFactionsProtectContractAddsThemWithOneHit() throws Exception {
        Contract c = protect();
        assertThat(targetRepo.forContract(c.id())).extracting(TargetRepository.BoardTarget::tornId).doesNotContain(REQ);
        var what = web.mercMe(user(REQ));
        assertThat(what.get("kind")).isEqualTo("override");
        assertThat(what.get("ref")).isEqualTo(c.ref());

        assertThat(web.mercMeGo(user(REQ), "override", false)).contains("One hit allowed");
        var me = targetRepo.forContract(c.id()).stream().filter(t -> t.tornId() == REQ).findFirst();
        assertThat(me).isPresent();
        assertThat(me.get().hasOverride()).isTrue();
        assertThat(web.mercMeGo(user(REQ), "override", false)).contains("already have a one-off hit");
    }

    @Test
    void anyMemberOfTheFactionJoinsItsProtectContractWithHitMe() throws Exception {
        Contract c = protect();
        requests.gate(OTHER_D, null);
        assertThat((List<?>) web.me(user(OTHER)).get("contracts")).as("still can't see or run it").isEmpty();
        var what = web.mercMe(user(OTHER));
        assertThat(what.get("kind")).isEqualTo("override");
        assertThat(what.get("ref")).isEqualTo(c.ref());
        assertThat(web.mercMeGo(user(OTHER), "override", false)).contains("One hit allowed");
        assertThat(targetRepo.forContract(c.id()).stream().filter(t -> t.tornId() == OTHER).findFirst())
                .hasValueSatisfying(t -> assertThat(t.hasOverride()).isTrue());
        assertThat(contracts.recentFor(OTHER, 5)).as("no Hit Me of their own").isEmpty();

        // While it's waiting, Hit Me offers to take it back.
        assertThat(web.me(user(OTHER)).get("hitMeWaiting")).isEqualTo(c.ref());
        assertThat(web.mercMe(user(OTHER)).get("kind")).isEqualTo("undo");
        assertThat(web.mercMeGo(user(OTHER), "undo", false)).contains("taken back");
        assertThat(targetRepo.forContract(c.id()).stream().filter(t -> t.tornId() == OTHER))
                .as("a one-hit member goes off the contract again").isEmpty();
        assertThat(web.me(user(OTHER)).get("hitMeWaiting")).isNull();
        assertThat(web.mercMe(user(OTHER)).get("kind")).isEqualTo("override");
    }

    @Test
    void anUnpickedMemberGetsOneHitAndPausingTakesItBack() throws Exception {
        Contract c = protect(); // only A picked
        @SuppressWarnings("unchecked")
        var form = (Map<String, List<Map<String, Object>>>) web.form(c.id(), "override", user(REQ));
        assertThat(form.get("notPicked")).extracting(m -> m.get("tornId")).contains(B).doesNotContain(A);
        long bRow = ((Number) form.get("notPicked").stream().filter(m -> m.get("tornId").equals(B)).findFirst()
                .orElseThrow().get("memberRowId")).longValue();
        var body = mapper.createObjectNode().put("memberRowId", bRow).put("stricken", false);
        assertThat(web.act(c.id(), "override", body, user(REQ))).doesNotStartWith("❌");
        assertThat(one("SELECT roster_status FROM contract_target WHERE id = ?", String.class, bRow)).isEqualTo("ACTIVE");
        assertThat(one("SELECT one_off FROM contract_target WHERE id = ?", Boolean.class, bRow)).isTrue();

        assertThat(web.act(c.id(), "pause", mapper.createObjectNode(), user(REQ))).contains("override");
        assertThat(count("SELECT count(*) FROM target_override WHERE used_hit_id IS NULL")).as("overrides dropped").isZero();
        assertThat(one("SELECT roster_status FROM contract_target WHERE id = ?", String.class, bRow))
                .as("back off the contract").isEqualTo("EXCLUDED");
    }

    @Test
    void eachPageListsItsOwnContracts() throws Exception {
        Contract p = live(placeHits(REQ_D, "Gold", 1, A));
        java.util.function.Function<Map<String, Object>, List<Object>> refs = me -> ((List<?>) me.get("contracts")).stream()
                .map(m -> (Object) ((Map<?, ?>) m).get("ref")).toList();
        assertThat(refs.apply(web.me(user(REQ), "player", A))).containsExactly(p.ref());
        assertThat(refs.apply(web.me(user(REQ), "player", B))).isEmpty();
        assertThat(refs.apply(web.me(user(REQ), "home", null))).contains(p.ref());
        @SuppressWarnings("unchecked")
        var home = (List<Map<String, Object>>) web.me(user(REQ), "home", null).get("contracts");
        assertThat(home).anySatisfy(m -> assertThat(m).containsEntry("ref", p.ref()).containsEntry("type", "player"));
        assertThat(refs.apply(web.me(user(REQ), "war", null))).doesNotContain(p.ref());
        assertThat(web.me(user(REQ), "faction", BC).get("page")).as("their own faction: the war panel").isEqualTo("war");
        var other = web.me(user(REQ), "faction", 999L);
        assertThat(other.get("page")).isEqualTo("faction");
        assertThat(refs.apply(other)).as("no non-war faction contracts").isEmpty();
    }

    @Test
    void protectedFactionsAndTheirMembersShowAsProtected() throws Exception {
        assertThat(web.me(user(REQ), "faction", 555L).get("protected")).isNull();
        assertThat(web.me(user(REQ), "player", A).get("protected")).isNull();
        jdbc.sql("INSERT INTO protected_faction (torn_faction_id, reason) VALUES (555, 'ally'), (?, 'test')").param(BC).update();
        assertThat(web.me(user(REQ), "faction", 555L).get("protected")).isEqualTo("Protected faction");
        assertThat(web.me(user(REQ), "player", A).get("protected")).isEqualTo("Protected person");
        assertThat(web.me(user(REQ), "player", REQ).get("protected")).as("their own profile").isNull();
    }

    @Test
    void aTesterCanActAsOutsideFamilyX() throws Exception {
        long fx = 2400001, fxD = 7400001;
        requester(fx, fxD, "Insider", CAPX);
        assertThat(web.me(user(fx), "faction", MEDX).get("page")).as("a Family X faction: the war panel").isEqualTo("war");
        WarPanelService.OUTSIDER.set(true);
        try {
            var out = web.me(user(fx), "faction", MEDX);
            assertThat(out.get("page")).isEqualTo("faction");
            assertThat(out.get("protected")).isEqualTo("Protected faction");
        } finally {
            WarPanelService.OUTSIDER.remove();
        }
    }

    @Test
    void attackPlayerFromTheirProfile() throws Exception {
        var st = webRequests.start(user(REQ), "players", String.valueOf(A));
        assertThat(st.get("kind")).isEqualTo("players");
        assertThat((List<?>) st.get("players")).hasSize(1);
        assertThat(st.get("modeChoice")).isEqualTo(true);
        var after = webRequests.update(user(REQ), mapper.createObjectNode().put("mode", "DURATION"));
        assertThat(after.get("mode")).isEqualTo("DURATION");
        after = webRequests.update(user(REQ), mapper.createObjectNode().put("mode", "HITS"));
        assertThat(after.get("quote")).as("quote " + after.get("denied")).isNotNull();
        var out = webRequests.accept(user(REQ));
        assertThat(out.get("placed")).as(String.valueOf(out)).isEqualTo(true);
        Contract c = contracts.find(((Number) out.get("id")).longValue()).orElseThrow();
        assertThat(c.factionTarget()).isFalse();
        assertThat(targetRepo.forContract(c.id())).extracting(TargetRepository.BoardTarget::tornId).containsExactly(A);
    }

    @Test
    void membersSeeTheirFactionsContractIsActiveButNothingElse() throws Exception {
        Contract c = protect();
        jdbc.sql("UPDATE contract SET starts_at = now() - interval '1 minute' WHERE id = ?").param(c.id()).update();
        requests.gate(OTHER_D, null);
        var me = web.me(user(OTHER));
        @SuppressWarnings("unchecked")
        var faction = (List<Map<String, Object>>) me.get("faction");
        assertThat(faction).singleElement().satisfies(f -> assertThat(f).containsOnlyKeys("ref", "test", "target", "state")
                .containsEntry("ref", c.ref()).containsEntry("state", "Active"));
        assertThatThrownBy(() -> web.panel(c.id(), user(OTHER))).isInstanceOf(WarPanelService.WebError.class);
        assertThat((List<?>) web.me(user(REQ)).get("faction")).as("the requester has it as their own row").isEmpty();
    }

    @Test
    void testersSeeOtherTestersTestContractsOnTheirFaction() throws Exception {
        settings.set(com.familyx.mercbot.settings.BotSettings.TESTERS, List.of(REQ_D), 0);
        torn.rankedWar(BC, ENEMY, Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS));
        Draft d = draft(REQ_D, "Silver", Choices.Mode.DURATION);
        d.forTarget = Choices.ForTarget.MY_FACTION_MINE;
        d.factionRequest = true;
        d.test = true;
        assertThat(requests.loadFaction(d, BC)).isNull();
        d.picked.add(A);
        var q = (RequestService.QuoteResult.Ready) requests.quote(d);
        Contract c = ((RequestService.AcceptResult.Placed) requests.accept(d, q.quote(), REQ_D)).contract();
        assertThat(c.test()).isTrue();
        requests.gate(OTHER_D, null);
        @SuppressWarnings("unchecked")
        var notTester = (List<Map<String, Object>>) web.me(user(OTHER)).get("faction");
        assertThat(notTester).as("not a tester: hidden").isEmpty();
        settings.set(com.familyx.mercbot.settings.BotSettings.TESTERS, List.of(REQ_D, OTHER_D), 0);
        @SuppressWarnings("unchecked")
        var tester = (List<Map<String, Object>>) web.me(user(OTHER)).get("faction");
        assertThat(tester).singleElement().satisfies(f -> assertThat(f).containsEntry("ref", c.ref()).containsEntry("test", true));
    }

    @Test
    void hitMeOnAPausedFactionContractIsAPersonalOne() throws Exception {
        Contract c = protect();
        jdbc.sql("UPDATE contract SET status = 'PAUSED' WHERE id = ?").param(c.id()).update();
        requests.gate(OTHER_D, null);
        var what = web.mercMe(user(OTHER));
        assertThat(what.get("kind")).isEqualTo("hitme");
        assertThat(what.get("pausedRef")).isEqualTo(c.ref());
        assertThat(web.mercMeGo(user(OTHER), "hitme", false)).contains("is live");
        assertThat(targetRepo.forContract(c.id()).stream().filter(t -> t.tornId() == OTHER)).as("not added to it").isEmpty();
        @SuppressWarnings("unchecked")
        var faction = (List<Map<String, Object>>) web.me(user(OTHER)).get("faction");
        assertThat(faction).singleElement().satisfies(f -> assertThat(f).containsEntry("state", "Paused"));
    }

    @Test
    void mercMeWithNoProtectContractOpensAHitMe() throws Exception {
        var what = web.mercMe(user(REQ));
        assertThat(what.get("kind")).isEqualTo("hitme");
        assertThat(web.mercMeGo(user(REQ), "hitme", false)).contains("is live");
        Contract hitMe = contracts.recentFor(REQ, 1).getFirst();
        assertThat(hitMe.mercMe()).isTrue();
        assertThat(hitMe.status()).isEqualTo("ACTIVE");
        var again = web.mercMe(user(REQ));
        assertThat(again.get("kind")).as("only one at a time: the button undoes it").isEqualTo("undo");
        assertThat(again.get("personal")).isEqualTo(true);
        assertThat(web.me(user(REQ)).get("hitMeWaiting")).isEqualTo(hitMe.ref());
        @SuppressWarnings("unchecked")
        var mine = (List<Map<String, Object>>) web.me(user(REQ), "home", null).get("contracts");
        assertThat(mine).as("their Hit Me shows on the home page").anySatisfy(m -> assertThat(m).containsEntry("ref", hitMe.ref()));
        @SuppressWarnings("unchecked")
        var war = (List<Map<String, Object>>) web.me(user(REQ)).get("contracts");
        assertThat(war).as("not with the war contracts").noneSatisfy(m -> assertThat(m).containsEntry("ref", hitMe.ref()));
        assertThat(web.panel(hitMe.id(), user(REQ)).get("ref")).isEqualTo(hitMe.ref());
        assertThat(web.mercMeGo(user(REQ), "undo", false)).contains("cancelled");
        assertThat(reload(hitMe).status()).isEqualTo("CANCELLED");
        assertThat(web.me(user(REQ)).get("hitMeWaiting")).isNull();
    }

    @Test
    void aTesterCanMakeATestHitMeAndSimulateAHitOnIt() throws Exception {
        assertThat(web.mercMe(user(REQ)).get("tester")).isEqualTo(false);
        assertThat(web.mercMeGo(user(REQ), "hitme", true)).as("not a tester: a real one").startsWith("🎯");
        assertThat(contracts.recentFor(REQ, 1).getFirst().test()).isFalse();
        contracts.recentFor(REQ, 5).forEach(c -> jdbc.sql("UPDATE contract SET status = 'ENDED' WHERE id = ?")
                .param(c.id()).update());
        settings.set(com.familyx.mercbot.settings.BotSettings.TESTERS, List.of(REQ_D), 0);
        assertThat(web.mercMe(user(REQ)).get("tester")).isEqualTo(true);
        assertThat(web.mercMeGo(user(REQ), "hitme", true)).startsWith("🧪");
        Contract c = contracts.recentFor(REQ, 1).getFirst();
        assertThat(c.test()).isTrue();
        assertThat(web.panel(c.id(), user(REQ)).get("test")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        var form = (Map<String, List<Map<String, Object>>>) web.form(c.id(), "simulate", user(REQ));
        long row = ((Number) form.get("targets").getFirst().get("rowId")).longValue();
        var body = mapper.createObjectNode().put("rowId", row).put("mercId", VEXA).put("stricken", false);
        assertThat(web.act(c.id(), "simulate", body, user(REQ))).startsWith("🧪");
        assertThat(count("SELECT count(*) FROM hit WHERE is_test AND accepted")).isEqualTo(1);
    }

    @Test
    void mercMeFindsTheirDiscordFromTornAndNeedsALink() throws Exception {
        assertThat(web.mercMe(user(OTHER)).get("kind")).as("never used the request panel").isEqualTo("hitme");
        target(B + 1, "Unlinked", BC);
        assertThatThrownBy(() -> web.mercMe(user(B + 1))).isInstanceOf(WarPanelService.WebError.class)
                .hasMessageContaining("Link your Discord");
    }

    @Autowired com.familyx.mercbot.hit.HitRepository hitRepo;

    /** B (not picked) is given one hit on the contract; returns B's row. */
    private long oneHitOnB(Contract c) throws Exception {
        @SuppressWarnings("unchecked")
        var form = (Map<String, List<Map<String, Object>>>) web.form(c.id(), "override", user(REQ));
        long bRow = ((Number) form.get("notPicked").stream().filter(m -> m.get("tornId").equals(B)).findFirst()
                .orElseThrow().get("memberRowId")).longValue();
        assertThat(web.act(c.id(), "override", mapper.createObjectNode().put("memberRowId", bRow).put("stricken", false),
                user(REQ))).doesNotStartWith("❌");
        assertThat(one("SELECT one_off FROM contract_target WHERE id = ?", Boolean.class, bRow)).isTrue();
        return bRow;
    }

    @Test
    void aOneHitMemberIsAFullTargetOnceEveryMemberIs() throws Exception {
        Contract c = protect(); // only A picked until the war starts
        long bRow = oneHitOnB(c);
        targetRepo.allMembersAgain(c.id()); // the war has started: every member
        assertThat(one("SELECT one_off FROM contract_target WHERE id = ?", Boolean.class, bRow)).isFalse();
        hitRepo.endOneOff(bRow); // their one hit landed
        assertThat(one("SELECT roster_status FROM contract_target WHERE id = ?", String.class, bRow))
                .as("still a target: every member is").isEqualTo("ACTIVE");
        targetRepo.removeOverride(bRow);
        assertThat(one("SELECT roster_status FROM contract_target WHERE id = ?", String.class, bRow)).isEqualTo("ACTIVE");
    }

    @Test
    void choosingAOneHitMemberMakesThemAFullTargetAndLeavingThemOutKeepsTheirHit() throws Exception {
        Contract c = protect();
        long bRow = oneHitOnB(c);
        assertThat(targetRepo.members(c.id())).filteredOn(m -> m.tornId() == B).singleElement()
                .satisfies(m -> assertThat(m.chosen()).as("one hit only: not chosen").isFalse());
        targetRepo.chooseMembers(c.id(), List.of(A)); // B left out: their waiting hit stays
        assertThat(one("SELECT roster_status FROM contract_target WHERE id = ?", String.class, bRow)).isEqualTo("ACTIVE");
        targetRepo.chooseMembers(c.id(), List.of(A, B)); // now picked
        assertThat(one("SELECT one_off FROM contract_target WHERE id = ?", Boolean.class, bRow)).isFalse();
        hitRepo.endOneOff(bRow);
        assertThat(one("SELECT roster_status FROM contract_target WHERE id = ?", String.class, bRow)).isEqualTo("ACTIVE");
    }

    @Test
    void anotherContractsOverrideRemovalLeavesAHalfPickedMemberAlone() throws Exception {
        Contract c = protect();
        long bRow = ((Number) jdbc.sql("SELECT id FROM contract_target WHERE contract_id = ? AND target_torn_id = ?")
                .params(c.id(), B).query(Long.class).single()).longValue();
        assertThat(targetRepo.activateOneOff(c.id(), bRow)).isTrue(); // picked, the hit kind not chosen yet
        Contract p = live(placeHits(REQ_D, "Gold", 1, A));
        long aRow = targetRepo.forContract(p.id()).getFirst().id();
        targetRepo.addOverride(aRow, "STATUS");
        assertThat(targetRepo.removeOverride(aRow)).isTrue();
        assertThat(one("SELECT roster_status FROM contract_target WHERE id = ?", String.class, bRow))
                .as("a different contract: left alone").isEqualTo("ACTIVE");
        assertThat(targetRepo.releaseOneOffsOn(c.id())).isEqualTo(1); // Close on its own screen does let them go
    }

    @Test
    void testingModeHitMeNeverJoinsARealContract() throws Exception {
        Contract c = protect();
        settings.set(com.familyx.mercbot.settings.BotSettings.TESTERS, List.of(OTHER_D), 0);
        requests.gate(OTHER_D, null);
        assertThat(web.mercMe(user(OTHER), false).get("kind")).as("not testing: joins the real one").isEqualTo("override");
        assertThat(web.mercMe(user(OTHER), true).get("kind")).as("testing: a test Hit Me instead").isEqualTo("hitme");
        assertThat(web.mercMeGo(user(OTHER), "hitme", true)).startsWith("🧪");
        assertThat(targetRepo.forContract(c.id()).stream().filter(t -> t.tornId() == OTHER)).as("not on the real one").isEmpty();
        assertThat(contracts.recentFor(OTHER, 1).getFirst().test()).isTrue();
    }

    @Test
    void undoHitMeOnlyTakesBackTheirOwnHitMe() throws Exception {
        Contract c = protect();
        long bRow = oneHitOnB(c); // the requester's Hit specific user on B
        assertThat(web.mercMe(user(B)).get("kind")).as("not B's Hit Me: no undo").isNotEqualTo("undo");
        assertThatThrownBy(() -> web.mercMeGo(user(B), "undo", false)).isInstanceOf(WarPanelService.WebError.class);
        assertThat(count("SELECT count(*) FROM target_override WHERE contract_target_id = " + bRow + " AND used_hit_id IS NULL"))
                .as("the requester's override stays").isEqualTo(1);
    }

    @Autowired com.familyx.mercbot.discord.Panels requestPanels;

    @Test
    void theScriptButtonIsOffUnlessSwitchedOn() {
        assertThat(ScriptButtonTest.buttons(requestPanels.requestPanel().rows()))
                .extracting(net.dv8tion.jda.api.components.buttons.Button::getLabel).doesNotContain("Family X Merc Script")
                .hasSize(4);
    }

    @Test
    void badKeysAreRefused() {
        assertThatThrownBy(() -> auth.check("short")).isInstanceOf(TornKeyAuth.Refused.class);
        assertThatThrownBy(() -> auth.check("ZZZZZZZZZZZZZZZZ")).isInstanceOf(TornKeyAuth.Refused.class)
                .hasMessageContaining("didn't accept");
    }

    @Test
    void theServerAnswersTornPagesOnlyAndNeedsAKey() throws Exception {
        Contract c = protect();
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        WarPanelServer server = new WarPanelServer(port, auth, web, webRequests, mapper);
        server.start();
        try {
            HttpClient http = HttpClient.newHttpClient();
            String base = "http://localhost:" + port + "/api/war-panel";
            var pre = http.send(HttpRequest.newBuilder(URI.create(base + "/me"))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("Origin", "https://www.torn.com").build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(pre.statusCode()).isEqualTo(204);
            assertThat(pre.headers().firstValue("Access-Control-Allow-Origin")).hasValue("https://www.torn.com");

            var noKey = http.send(HttpRequest.newBuilder(URI.create(base + "/me")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(noKey.statusCode()).isEqualTo(401);

            var elsewhere = http.send(HttpRequest.newBuilder(URI.create(base + "/me")).header("Origin", "https://evil.example")
                    .header("X-Torn-Key", key(REQ)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(elsewhere.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();

            var pause = http.send(HttpRequest.newBuilder(URI.create(base + "/contracts/" + c.id() + "/pause"))
                    .header("X-Torn-Key", key(REQ)).header("Origin", "https://www.torn.com")
                    .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(pause.statusCode()).isEqualTo(200);
            JsonNode body = mapper.readTree(pause.body());
            assertThat(body.path("panel").path("status").asText()).isEqualTo("PAUSED");
        } finally {
            server.stop();
        }
    }


    @Test
    void targetsListsEachTargetWithWhereItStandsAndTheOverridePrice() throws Exception {
        Contract c = protect();
        var out = web.targets(user(REQ));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) out.get("targets");
        assertThat(rows).extracting(r -> r.get("tornId")).containsExactly(A);
        assertThat(rows.getFirst().get("canOverride")).isEqualTo(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> priced = (List<Map<String, Object>>) out.get("contracts");
        assertThat(priced).extracting(r -> r.get("ref")).containsExactly(c.ref());

        long row = ((Number) rows.getFirst().get("rowId")).longValue();
        web.act(c.id(), "override", mapper.createObjectNode().put("rowId", row), user(REQ));
        @SuppressWarnings("unchecked")
        var after = (List<Map<String, Object>>) web.targets(user(REQ)).get("targets");
        assertThat(after.getFirst().get("state")).isEqualTo("override");
        assertThat(after.getFirst().get("canOverride")).isEqualTo(false);

        requests.gate(OTHER_D, null);
        assertThat((List<?>) web.targets(user(OTHER)).get("targets")).as("not theirs").isEmpty();
    }


    @Test
    void meSaysWhetherTheyreInOurDiscordWithTheInvite() throws Exception {
        var me = web.me(user(REQ));
        assertThat(me.get("inDiscord")).isEqualTo(true);
        assertThat((String) me.get("invite")).startsWith("https://discord.gg/");
        target(B + 2, "NoLink", BC);
        assertThat(web.me(user(B + 2)).get("inDiscord")).as("no Discord linked in Torn").isEqualTo(false);
    }

    // ------------------------------------------------------------------ New contract from the war page

    @Test
    void protectFactionWithAWarComingIsPickedBeforeThenEveryone() throws Exception {
        Instant warStart = Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS);
        torn.rankedWar(BC, ENEMY, warStart);
        var opts = webRequests.options(user(REQ));
        assertThat(opts.get("inFaction")).isEqualTo(true);
        assertThat(opts.get("enemyId")).isEqualTo(ENEMY);

        var st = webRequests.start(user(REQ), "protect", "");
        assertThat(st.get("targetMode")).as("as Discord: picked before the war").isEqualTo("WAR_SWITCH");
        assertThat(st.get("denied")).as("nothing picked yet").isNotNull();

        st = webRequests.update(user(REQ), mapper.createObjectNode().set("picked", mapper.createArrayNode().add(A)));
        @SuppressWarnings("unchecked")
        Map<String, Object> q = (Map<String, Object>) st.get("quote");
        assertThat(q).isNotNull();
        assertThat(q.get("targetCount")).isEqualTo(1);
        assertThat(q.get("attack")).as("Protect Faction always hospitalizes").isEqualTo("Hospitalize");

        var placed = webRequests.accept(user(REQ));
        assertThat(placed.get("placed")).isEqualTo(true);
        Contract c = contracts.find(((Number) placed.get("id")).longValue()).orElseThrow();
        assertThat(c.factionTarget()).isTrue();
        assertThat(c.targetFactionId()).isEqualTo(BC);
        assertThat(com.familyx.mercbot.contract.AttackSwitch.canSwitch(contracts.find(c.id()).orElseThrow()))
                .as("protecting only works by hospitalizing").isFalse();
        assertThat(c.allMembersAt()).isEqualTo(warStart);
        assertThat(targetRepo.forContract(c.id())).extracting(TargetRepository.BoardTarget::tornId).containsExactly(A);
        assertThat((List<?>) web.me(user(REQ)).get("contracts")).as("shows in the strip").hasSize(1);
    }

    @Test
    void attackFactionFillsInTheWarEnemyAndTakesChanges() throws Exception {
        torn.faction(ENEMY, "Enemy Corp");
        target(B + 10, "Eve", ENEMY);
        target(B + 11, "Ezra", ENEMY);
        torn.rankedWar(BC, ENEMY, Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS));
        var st = webRequests.start(user(REQ), "attack", Long.toString(ENEMY));
        assertThat(st.get("kind")).isEqualTo("attack");
        assertThat(st.get("factionName")).isEqualTo("Enemy Corp");
        assertThat(st.get("targetMode")).isEqualTo("ALL");
        assertThat(st.get("quote")).isNotNull();

        assertThat(st.get("tierId")).as("starts on Gold").isEqualTo(tierId("Gold"));
        assertThat(st.get("attack")).as("starts on Mug").isEqualTo("MUG");
        assertThat(st.get("attackChoice")).as("and can be changed").isEqualTo(true);
        st = webRequests.update(user(REQ), mapper.createObjectNode().put("attack", "HOSPITALIZE"));
        assertThat(st.get("attack")).isEqualTo("HOSPITALIZE");

        int silver = tierId("Silver");
        var body = mapper.createObjectNode().put("tierId", silver);
        body.putObject("conditions").put("status", "ONLINE").put("revivable", false).put("abroad", true).put("early", false);
        st = webRequests.update(user(REQ), body);
        @SuppressWarnings("unchecked")
        Map<String, Object> q = (Map<String, Object>) st.get("quote");
        assertThat(q.get("tier")).isEqualTo("Silver");

        var placed = webRequests.accept(user(REQ));
        Contract c = contracts.find(((Number) placed.get("id")).longValue()).orElseThrow();
        assertThat(c.tierId()).isEqualTo(silver);
        assertThat(c.conditions().status()).isEqualTo(Choices.Status.ONLINE);
        assertThat(c.conditions().allowOverseas()).isTrue();
        assertThat(c.targetFactionId()).isEqualTo(ENEMY);
        assertThat(c.attack()).isEqualTo(Choices.Attack.HOSPITALIZE);
        assertThat(com.familyx.mercbot.contract.AttackSwitch.canSwitch(contracts.find(c.id()).orElseThrow()))
                .isEqualTo("ACTIVE".equals(c.status()));
    }

    @Test
    void theAttackTypeCanBeChangedFromTheScriptButNotOnAProtectContract() throws Exception {
        Contract p = protect();
        assertThatThrownBy(() -> web.form(p.id(), "attack", user(REQ))).isInstanceOf(WarPanelService.WebError.class);
        assertThatThrownBy(() -> web.act(p.id(), "attack", mapper.createObjectNode().put("to", "MUG"), user(REQ)))
                .isInstanceOf(WarPanelService.WebError.class);

        torn.faction(ENEMY, "Enemy Corp");
        target(B + 10, "Eve", ENEMY);
        webRequests.start(user(REQ), "attack", Long.toString(ENEMY));
        Contract c = live(contracts.find(((Number) webRequests.accept(user(REQ)).get("id")).longValue()).orElseThrow());
        assertThat(c.attack()).isEqualTo(Choices.Attack.MUG);
        assertThat(web.form(c.id(), "attack", user(REQ)))
                .isEqualTo(Map.of("fromLabel", "Mug", "to", "HOSPITALIZE", "toLabel", "Hospitalize"));
        assertThatThrownBy(() -> web.act(c.id(), "attack", mapper.createObjectNode().put("to", "LEAVE"), user(REQ)))
                .isInstanceOf(WarPanelService.WebError.class).hasMessageContaining("Hospitalize or Mug");
        var to = mapper.createObjectNode().put("to", "HOSPITALIZE");
        assertThat(web.act(c.id(), "attack", to, user(REQ))).contains("is now Hospitalize").doesNotContain("*");
        assertThat(reload(c).attack()).isEqualTo(Choices.Attack.HOSPITALIZE);
        assertThatThrownBy(() -> web.act(c.id(), "attack", to, user(REQ))).as("not flipped back")
                .isInstanceOf(WarPanelService.WebError.class).hasMessageContaining("already Hospitalize");
    }

    @Test
    void theScriptWarnsWhenAContractIsEndingAndCanChangeItsEnd() throws Exception {
        Contract c = protect();
        jdbc.sql("UPDATE contract SET starts_at = now() - interval '10 hours', ends_at = now() + interval '20 hours' WHERE id = ?")
                .param(c.id()).update();
        assertThat(web.panel(c.id(), user(REQ))).containsEntry("ending", null);
        jdbc.sql("UPDATE contract SET starts_at = now() - interval '10 hours', ends_at = now() + interval '4 hours' WHERE id = ?")
                .param(c.id()).update();
        assertThat((Map<?, ?>) web.panel(c.id(), user(REQ)).get("ending")).satisfies(e ->
                assertThat(((Number) e.get("at")).longValue()).isEqualTo(reload(c).endsAt().toEpochMilli()));
        assertThat((Map<?, ?>) web.form(c.id(), "endtime", user(REQ))).satisfies(f -> assertThat(f.get("end")).isNotNull());
        assertThatThrownBy(() -> web.act(c.id(), "endtime", mapper.createObjectNode().put("end", "01/01/2020 10:00"), user(REQ)))
                .isInstanceOf(WarPanelService.WebError.class).hasMessageContaining("in the future");
        assertThat(web.act(c.id(), "endtime", mapper.createObjectNode().put("end", "01/01/2099 10:00"), user(REQ)))
                .contains("now ends 01/01/2099 10:00 TCT");
        assertThat(web.panel(c.id(), user(REQ))).containsEntry("ending", null);
        assertThat(web.act(c.id(), "endtime", mapper.createObjectNode().put("end", ""), user(REQ))).contains("no end time");
        assertThat(reload(c).endsAt()).isNull();
        assertThat(web.panel(c.id(), user(REQ))).containsEntry("ending", null);
    }

    @Test
    void badTimesAndAnExpiredDraftAreRefused() throws Exception {
        torn.rankedWar(BC, ENEMY, Instant.now().plus(Duration.ofHours(3)).truncatedTo(ChronoUnit.SECONDS));
        webRequests.start(user(REQ), "protect", "");
        assertThatThrownBy(() -> webRequests.update(user(REQ), mapper.createObjectNode().put("start", "tomorrow")))
                .isInstanceOf(WarPanelService.WebError.class).hasMessageContaining("12/12/2026 18:00");
        webRequests.cancel(user(REQ));
        assertThatThrownBy(() -> webRequests.accept(user(REQ)))
                .isInstanceOf(WarPanelService.WebError.class).hasMessageContaining("expired");
    }
}
