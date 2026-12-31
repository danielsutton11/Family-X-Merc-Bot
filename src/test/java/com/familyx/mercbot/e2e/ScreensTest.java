package com.familyx.mercbot.e2e;

import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.InteractionRouter;
import net.dv8tion.jda.api.entities.Member;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Phase 5: every leader, settings and merc screen opens and every box builds within Discord's
 * limits (a label over 45 characters throws here, as it would in Discord), and refusals name who
 * can use a button.
 */
class ScreensTest extends E2eTest {

    static final long USER = 7100001, MERC = 2100001;

    @Autowired List<InteractionHandler> handlers;
    @Autowired InteractionRouter router;
    @Autowired com.familyx.mercbot.faction.FamilyFactionRepository factionsRepo;
    Map<String, InteractionHandler> byAction;

    @BeforeEach
    void world() {
        byAction = handlers.stream().collect(Collectors.toMap(InteractionHandler::action, Function.identity()));
        merc(MERC, USER, "Vexa", CAPX);
        requester(2000001, 7000001, "Requester", null);
    }

    /** "settings:view" → the button's real custom id. */
    private static String raw(String id) {
        String[] p = id.split(":");
        return CustomId.of(p[0], p[1]);
    }

    private Clicks.Answer press(String rawId) {
        Clicks.Answer out = new Clicks.Answer();
        CustomId id = CustomId.parse(rawId);
        InteractionHandler h = byAction.get(id.action());
        assertThat(h).as("handler for " + rawId).isNotNull();
        Member m = Clicks.member(USER);
        assertThatCode(() -> h.button(Clicks.button(rawId, USER, m, out), id)).as(rawId).doesNotThrowAnyException();
        return out;
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "settings:view", "alertset:view", "alertset:edit", "billset:view", "billset:edit", "boardset:view",
            "boardset:edit", "claimset:view", "claimset:edit", "factions:view", "factions:add", "keys:view", "keys:recheck",
            "keys:add", "lcon:view", "inv:view", "mercs:view", "mercs:blist", "payset:view", "payset:numbers",
            "rep:view", "repset:view", "repset:edit", "reqs:view", "reqs:blist", "reqs:fdisc", "reqs:find",
            "reqdef:view", "reqdef:endnote", "reset:view", "tiers:view", "tiers:add",
            "merc:profile", "merc:tiers", "merc:replacekey", "merc:leave", "merc:join", "help:requests",
            "req:start", "req:repeat"})
    void screenOpens(String id) {
        press(raw(id));
    }

    @Test
    void boxesOpenWithinDiscordsLimits() {
        for (String id : List.of("alertset:edit", "billset:edit", "boardset:edit", "claimset:edit", "repset:edit",
                "payset:numbers", "keys:add", "factions:add", "tiers:add", "reqs:find", "merc:join")) {
            Clicks.Answer out = press(raw(id));
            assertThat(out.modals).as(id + " opens a box").isNotEmpty();
            out.modals.forEach(m -> assertThat(m.getTitle().length()).as(id + " title").isLessThanOrEqualTo(45));
        }
    }

    @Test
    void boardSettingsSaveAndRefuseOutOfRange() throws Exception {
        Clicks.Answer out = new Clicks.Answer();
        String modalId = CustomId.of("boardset", "save", "x");
        byAction.get("boardset").modal(Clicks.modal(modalId, USER, Clicks.member(USER),
                Map.of("fast", "5", "slow", "60", "group", "0", "war", "60", "override", "2"), out), CustomId.parse(modalId));
        assertThat(settings.boardFastSeconds()).isEqualTo(5);
        assertThat(settings.pingGroupMinutes()).isZero();
        byAction.get("boardset").modal(Clicks.modal(modalId, USER, Clicks.member(USER),
                Map.of("fast", "4", "slow", "60", "group", "2", "war", "60", "override", "2"), out), CustomId.parse(modalId));
        assertThat(settings.boardFastSeconds()).as("4 s refused").isEqualTo(5);
        assertThat(count("SELECT count(*) FROM audit_event WHERE entity = 'settings:boards'")).isEqualTo(1);
    }

    @Test
    void billingSettingsSave() throws Exception {
        String modalId = CustomId.of("billset", "save", "x");
        byAction.get("billset").modal(Clicks.modal(modalId, USER, Clicks.member(USER),
                Map.of("cut", "2,5%", "starter", "70", "claimer", "100"), new Clicks.Answer()), CustomId.parse(modalId));
        assertThat(settings.factionCutPct()).isEqualByComparingTo("2.5");
        assertThat(settings.starterPct()).isEqualByComparingTo("70");
    }

    // ------------------------------------------------------------------ who can press what

    private String refusalFor(String rawId, Member m) {
        Clicks.Answer out = new Clicks.Answer();
        router.onButtonInteraction(Clicks.button(rawId, USER, m, out));
        return out.replies.isEmpty() ? null : out.replies.get(0);
    }

    @Test
    void merc_managerOnlyButtonsSaySo() {
        assertThat(refusalFor(CustomId.of("settings", "view"), Clicks.member(USER)))
                .isEqualTo("Only Merc Managers can use this.");
        assertThat(refusalFor(CustomId.of("lcon", "view"), Clicks.member(USER)))
                .isEqualTo("Only Merc Managers can use this.");
    }

    @Test
    void factionLeaderButtonsSaySoAndLetLeadersIn() {
        assertThat(refusalFor(CustomId.of("keys", "view"), Clicks.member(USER)))
                .isEqualTo("Only faction leaders and Merc Managers can use this.");
        jdbc.sql("UPDATE family_faction SET leader_role_id = 4242 WHERE torn_faction_id = ?").param(MEDX).update();
        assertThat(refusalFor(CustomId.of("keys", "view"), Clicks.member(USER, 4242))).isNull();
        assertThat(refusalFor(CustomId.of("settings", "view"), Clicks.member(USER, 4242)))
                .as("a faction leader isn't a Merc Manager").isEqualTo("Only Merc Managers can use this.");
    }

    @Test
    void oldButtonsAreCaught() {
        assertThat(refusalFor("merc:nosuchthing:x", Clicks.member(USER)))
                .isEqualTo("That button is out of date. Please use the latest panel.");
    }

    @Test
    void theHospPerkLevelIsSetOnTheFactionsScreen() {
        torn.hospLevel(MEDX, 8);
        factionsRepo.setHospPerk(MEDX, false);
        String menuId = CustomId.of("factions", "perklevel");
        var menu = net.dv8tion.jda.api.components.selections.StringSelectMenu.create(menuId)
                .addOption("8", "8").addOption("10", "10").build();
        Clicks.Answer out = new Clicks.Answer();
        assertThatCode(() -> byAction.get("factions").stringSelect(
                Clicks.select(menu, List.of("8"), USER, Clicks.member(USER), out), CustomId.parse(menuId)))
                .doesNotThrowAnyException();
        assertThat(settings.hospPerkMinLevel()).isEqualTo(8);
        assertThat(factionsRepo.find(MEDX).orElseThrow().hospPerkOk()).as("Hospitalization 8 now counts").isTrue();
    }

    @Test
    void theHospMeritsLevelIsSetOnTheFactionsScreenAndMercsAreCheckedAgain() {
        torn.hospMerits = 9;
        String menuId = CustomId.of("factions", "meritlevel");
        var menu = net.dv8tion.jda.api.components.selections.StringSelectMenu.create(menuId)
                .addOption("8", "8").addOption("9", "9").addOption("10", "10").build();
        var handler = (com.familyx.mercbot.discord.handlers.FactionsHandler) byAction.get("factions");
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(handler);
        org.springframework.test.util.ReflectionTestUtils.setField(target, "background",
                (java.util.concurrent.Executor) Runnable::run);
        Clicks.Answer out = new Clicks.Answer();
        assertThatCode(() -> handler.stringSelect(
                Clicks.select(menu, List.of("9"), USER, Clicks.member(USER), out), CustomId.parse(menuId)))
                .doesNotThrowAnyException();
        assertThat(settings.hospMeritsMinLevel()).isEqualTo(9);
        assertThat(jdbc.sql("SELECT merits_ok FROM merc WHERE torn_id = ?").param(MERC).query(Boolean.class).single())
                .as("9/10 merits count now").isTrue();

        assertThatCode(() -> handler.stringSelect(
                Clicks.select(menu, List.of("10"), USER, Clicks.member(USER), new Clicks.Answer()), CustomId.parse(menuId)))
                .doesNotThrowAnyException();
        assertThat(jdbc.sql("SELECT merits_ok FROM merc WHERE torn_id = ?").param(MERC).query(Boolean.class).single())
                .as("back at 10/10 the merc no longer has enough").isFalse();
    }

    @Test
    void hospLevelsCantBeSetBelowEight() {
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.HOSP_PERK_MIN, 3, USER);
        settingsRepo.put(com.familyx.mercbot.settings.BotSettings.HOSP_MERITS_MIN, 1, USER);
        assertThat(settings.hospPerkMinLevel()).isEqualTo(8);
        assertThat(settings.hospMeritsMinLevel()).isEqualTo(8);
    }

    @Test
    void oneSettingCanBeChangedOnItsOwn() throws Exception {
        int fast = settings.boardFastSeconds();
        Clicks.Answer open = press(CustomId.of("boardset", "edit", "override"));
        assertThat(open.modals).singleElement().satisfies(m -> assertThat(m.getComponents()).hasSize(1));
        String modalId = CustomId.of("boardset", "save", "y");
        byAction.get("boardset").modal(Clicks.modal(modalId, USER, Clicks.member(USER), Map.of("override", "5"),
                new Clicks.Answer()), CustomId.parse(modalId));
        assertThat(settings.overrideExpiryHours()).isEqualTo(5);
        assertThat(settings.boardFastSeconds()).as("the others keep their values").isEqualTo(fast);
    }
}
