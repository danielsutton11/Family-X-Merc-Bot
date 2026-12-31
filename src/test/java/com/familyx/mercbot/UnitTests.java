package com.familyx.mercbot;

import com.familyx.mercbot.board.BoardRules;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.Money;
import com.familyx.mercbot.keys.KeyCipher;
import com.familyx.mercbot.merc.Eligibility;
import com.familyx.mercbot.payout.Periods;
import com.familyx.mercbot.outside.HospitalCause;
import com.familyx.mercbot.inbox.Messaging;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.Pricing;
import com.familyx.mercbot.request.Rules;
import com.familyx.mercbot.request.Scenarios;
import com.familyx.mercbot.tier.TierRepository.Tier;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Base64;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UnitTests {

    private static BotProperties props(String master) {
        return new BotProperties("t", 1, 1, 1, 1, 1, master, "9.4.7", 90, null);
    }

    private static String newMaster() {
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        return Base64.getEncoder().encodeToString(b);
    }

    @Test
    void keyCipherRoundTripsAndUsesFreshIvs() {
        KeyCipher cipher = new KeyCipher(props(newMaster()));
        byte[] a = cipher.encrypt("AbCdEfGh12345678");
        byte[] b = cipher.encrypt("AbCdEfGh12345678");
        assertNotEquals(Base64.getEncoder().encodeToString(a), Base64.getEncoder().encodeToString(b));
        assertEquals("AbCdEfGh12345678", cipher.decrypt(a));
    }

    @Test
    void keyCipherRejectsWrongMasterKey() {
        byte[] stored = new KeyCipher(props(newMaster())).encrypt("AbCdEfGh12345678");
        KeyCipher other = new KeyCipher(props(newMaster()));
        assertThrows(IllegalStateException.class, () -> other.decrypt(stored));
    }

    @Test
    void keyCipherRequires32ByteMaster() {
        assertThrows(IllegalStateException.class, () -> new KeyCipher(props("dG9vc2hvcnQ=")));
        assertThrows(IllegalStateException.class, () -> new KeyCipher(props("")));
    }

    @Test
    void keyHashIsStableAndTrimmed() {
        assertEquals(KeyCipher.hash("AbCdEfGh12345678"), KeyCipher.hash(" AbCdEfGh12345678 "));
    }

    @Test
    void customIdRoundTrip() {
        String raw = CustomId.of("factions", "setrole", 9357);
        assertEquals("merc:factions:setrole:9357", raw);
        CustomId id = CustomId.parse(raw);
        assertEquals("factions", id.action());
        assertEquals("setrole", id.sub());
        assertEquals(9357L, id.longArg(0));
        assertNull(id.arg(1));
        assertNull(CustomId.parse("other-bot:thing"));
    }

    @Test
    void moneyFormatsLikeTheMockups() {
        assertEquals("$2,900,000", Money.full(2_900_000));
        assertEquals("$2.9m", Money.shortForm(2_900_000));
        assertEquals("$1.24b", Money.shortForm(1_240_000_000));
        assertEquals("$1m", Money.shortForm(1_000_000));
        assertEquals("$850k", Money.shortForm(850_000));
        assertEquals("$62.64m", Money.shortForm(62_640_000));
    }

    @Test
    void moneyParsesWhatLeadersType() {
        assertEquals(2_400_000, Money.parse("2.4m"));
        assertEquals(2_400_000, Money.parse("$2,400,000"));
        assertEquals(900_000, Money.parse("900k"));
        assertEquals(1_000_000_000, Money.parse("1B"));
        assertEquals(-1, Money.parse("abc"));
        assertEquals(-1, Money.parse("0"));
        assertEquals(-1, Money.parse("1.5"));
        assertEquals(-1, Money.parse(""));
    }

    private static Tier tier(int id, int rank, boolean merits, boolean stricken) {
        return new Tier(id, "T" + id, rank, 0, merits, merits, stricken, null, null, null, true, false, 1_000_000);
    }

    @Test
    void eligibilityFollowsScopeDocTiers() {
        List<Tier> tiers = List.of(tier(1, 1, false, false), tier(2, 2, true, false), tier(3, 3, true, true));
        Eligibility.Facts bronzeOnly = new Eligibility.Facts(false, true, false, Set.of());
        Eligibility.Facts silver = new Eligibility.Facts(true, true, false, Set.of());
        Eligibility.Facts gold = new Eligibility.Facts(true, true, true, Set.of());
        Eligibility.Facts noPerk = new Eligibility.Facts(true, false, true, Set.of());
        Eligibility.Facts strickenNoMerits = new Eligibility.Facts(false, true, true, Set.of());

        assertEquals(Set.of(1), Eligibility.tiersToHold(tiers, bronzeOnly, true));
        assertEquals(Set.of(2), Eligibility.tiersToHold(tiers, silver, true));
        assertEquals(Set.of(3), Eligibility.tiersToHold(tiers, gold, true));
        assertEquals(Set.of(1, 2, 3), Eligibility.tiersToHold(tiers, gold, false));
        assertEquals(Set.of(1), Eligibility.tiersToHold(tiers, noPerk, true));
        assertEquals(Set.of(1), Eligibility.tiersToHold(tiers, strickenNoMerits, true));

        Eligibility.Facts goldOptedOut = new Eligibility.Facts(true, true, true, Set.of(3));
        assertEquals(Set.of(2), Eligibility.tiersToHold(tiers, goldOptedOut, true));
        Eligibility.Facts allOut = new Eligibility.Facts(true, true, true, Set.of(1, 2, 3));
        assertEquals(Set.of(), Eligibility.tiersToHold(tiers, allOut, true));

        assertEquals(true, Eligibility.strickenWouldUnlock(tiers, silver));
        assertEquals(false, Eligibility.strickenWouldUnlock(tiers, gold));
        assertEquals(false, Eligibility.strickenWouldUnlock(tiers, bronzeOnly));
    }

    @Test
    void pricingMatchesScopeDocExample() {
        // 7.5: a Gold hit at $2.9m with a 10% discount bills $2,610,000.
        assertEquals(2_610_000, Pricing.discounted(2_900_000, new BigDecimal("10")));
        assertEquals(2_900_000, Pricing.discounted(2_900_000, BigDecimal.ZERO));
        assertEquals(BigDecimal.ZERO, Pricing.applicableDiscount(false, new BigDecimal("10")));
        assertEquals(new BigDecimal("10"), Pricing.applicableDiscount(true, new BigDecimal("10")));
        assertEquals(8_700_000, Pricing.total(2_900_000, 3, 1));
    }

    @Test
    void rulesFollowScopeDocTable() {
        Set<Long> family = Set.of(9357L, 1L);
        Set<Long> protectedF = Set.of(777L);
        // outsiders can't target the family
        assertEquals(true, Rules.check(Choices.ForTarget.PERSONAL_FACTION, false, 555L, family, protectedF,
                Map.of(9357L, "Capacity X")).isPresent());
        // family Personal can't target family members
        assertEquals(true, Rules.check(Choices.ForTarget.PERSONAL_PLAYERS, false, 1L, family, protectedF,
                Map.of(9357L, "Capacity X")).isPresent());
        // family My faction can target another family faction
        assertEquals(Optional.empty(), Rules.check(Choices.ForTarget.MY_FACTION_OTHER, false, 1L, family, protectedF,
                Map.of(9357L, "Capacity X")));
        // protected factions are refused
        assertEquals(Optional.of("Shield is a protected faction."), Rules.check(Choices.ForTarget.MY_FACTION_OTHER,
                false, 1L, family, protectedF, Map.of(777L, "Shield")));
        // My faction needs a faction
        assertEquals(true, Rules.check(Choices.ForTarget.MY_FACTION_PLAYERS, false, null, family, protectedF,
                Map.of()).isPresent());
        // Merc me is always allowed
        assertEquals(Optional.empty(), Rules.check(null, true, null, family, protectedF, Map.of()));
        // anyone can target an outside faction
        assertEquals(Optional.empty(), Rules.check(Choices.ForTarget.PERSONAL_FACTION, false, 555L, family, protectedF,
                Map.of(888L, "Other")));
    }

    @Test
    void scenariosPickTheRightDefaults() {
        Instant now = Instant.parse("2026-11-06T20:00:00Z");
        Scenarios.War scheduled = new Scenarios.War(42, "Enemy", now.plus(Duration.ofHours(10)), null);
        Scenarios.War active = new Scenarios.War(42, "Enemy", now.minus(Duration.ofHours(1)), null);
        var hosp = Choices.Attack.HOSPITALIZE;

        // A: own faction at war; starts 1h before the war, ends 48h after that, idle 30+, don't hit revivable
        var a = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_MINE, false, 1L, scheduled,
                null, hosp, null), now);
        assertEquals(Scenarios.Scenario.A, a.scenario());
        assertEquals(Choices.Status.AWAY, a.conditions().status());
        assertEquals(30, a.conditions().awayMinutes());
        assertEquals(false, a.conditions().allowRevivable());
        assertEquals(scheduled.start().minus(Duration.ofHours(1)), a.start());
        assertEquals(a.start().plus(Duration.ofHours(48)), a.end());
        assertEquals(false, a.conditions().allowOverseas());

        // D: own faction, no war
        assertEquals(Scenarios.Scenario.D, Scenarios.pick(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_MINE,
                false, 1L, null, null, hosp, null), now));

        // B: the enemy, war scheduled: online, now until war start
        var b = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_OTHER, false, 42L, scheduled,
                null, Choices.Attack.MUG, null), now);
        assertEquals(Scenarios.Scenario.B, b.scenario());
        assertEquals(Choices.Status.ONLINE, b.conditions().status());
        assertEquals(scheduled.start().minus(Duration.ofHours(1)), b.start());
        assertEquals(scheduled.start(), b.end());
        assertEquals(false, b.conditions().allowEarlyDischarge());

        // active war against the enemy: no defaults
        var w = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_OTHER, false, 42L, active,
                null, hosp, null), now);
        assertEquals(Scenarios.Scenario.WAR_ACTIVE, w.scenario());
        assertNull(w.conditions());
        assertEquals(now.plus(Duration.ofHours(48)), w.end());

        // C: personal against players
        assertEquals(Scenarios.Scenario.C, Scenarios.pick(new Scenarios.Situation(Choices.ForTarget.PERSONAL_PLAYERS,
                false, null, null, null, hosp, null), now));
        // E: another faction, no war
        var e = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.PERSONAL_FACTION, false, 99L, null, null,
                hosp, null), now);
        assertEquals(Scenarios.Scenario.E, e.scenario());
        assertEquals(now.plus(Duration.ofHours(48)), e.end());
        assertEquals(false, e.conditions().allowEarlyDischarge());
        // G: another faction at war, offensive: online until their war start
        Scenarios.War theirs = new Scenarios.War(5, "X", now.plus(Duration.ofHours(3)), null);
        var g = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_OTHER, false, 99L, null, theirs,
                hosp, Choices.Posture.OFFENSIVE), now);
        assertEquals(Scenarios.Scenario.G, g.scenario());
        assertEquals(Choices.Status.ONLINE, g.conditions().status());
        assertEquals(theirs.start(), g.end());
        // G defensive: starts 1h before their war
        var gd = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_OTHER, false, 99L, null, theirs,
                hosp, Choices.Posture.DEFENSIVE), now);
        assertEquals(theirs.start().minus(Duration.ofHours(1)), gd.start());
        assertEquals(gd.start().plus(Duration.ofHours(48)), gd.end());
        // F: merc me
        assertEquals(Scenarios.Scenario.F, Scenarios.pick(new Scenarios.Situation(null, true, null, null, null, hosp,
                null), now));
    }

    @Test
    void warContractsStartAnHourBeforeAndEndAfterTheStartWhenTheWarIsFarAway() {
        Instant now = Instant.parse("2026-11-06T20:00:00Z");
        var hosp = Choices.Attack.HOSPITALIZE;
        // War in 30 minutes: start now (an hour before has passed)
        Scenarios.War soon = new Scenarios.War(42, "Enemy", now.plus(Duration.ofMinutes(30)), null);
        var a = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_MINE, false, 1L, soon, null, hosp,
                null), now);
        assertEquals(now, a.start());
        // C-0025: booked 44 hours ahead, it still gets its full 48 hours
        Scenarios.War booked = new Scenarios.War(42, "Enemy", now.plus(Duration.ofHours(45)), null);
        var b = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_MINE, false, 1L, booked, null, hosp,
                null), now);
        assertEquals(now.plus(Duration.ofHours(44 + 48)), b.end());
        assertEquals("48h after start", b.endNote());
        assertEquals("48h from now", a.endNote());
        // War in 3 days
        Scenarios.War far = new Scenarios.War(42, "Enemy", now.plus(Duration.ofDays(3)), null);
        var f = Scenarios.defaults(new Scenarios.Situation(Choices.ForTarget.MY_FACTION_MINE, false, 1L, far, null, hosp,
                null), now);
        assertEquals(far.start().minus(Duration.ofHours(1)), f.start());
        assertEquals(f.start().plus(Duration.ofHours(48)), f.end());
    }

    @Test
    void warSwitchIsOnlyForProtectFactionWithAWarToCome() {
        Instant now = Instant.parse("2026-11-06T20:00:00Z");
        Scenarios.War mine = new Scenarios.War(42, "Enemy", now.plus(Duration.ofHours(5)), null);
        Scenarios.War running = new Scenarios.War(42, "Enemy", now.minus(Duration.ofHours(2)), null);
        assertEquals(mine.start(), Scenarios.warSwitchAt(Choices.Kind.OWN_FACTION, mine, now));
        assertNull(Scenarios.warSwitchAt(Choices.Kind.OWN_FACTION, null, now));
        assertNull(Scenarios.warSwitchAt(Choices.Kind.OWN_FACTION, running, now));
        // Attack Faction never offers it
        assertNull(Scenarios.warSwitchAt(Choices.Kind.FACTION, mine, now));
        assertNull(Scenarios.warSwitchAt(Choices.Kind.PLAYERS, mine, now));
    }

    @Test
    void everyRequestDefaultStartsOnGold() {
        for (Scenarios.Key k : Scenarios.Key.values()) {
            assertEquals(true, Scenarios.scope(k).gold(), k.name());
        }
    }

    @Test
    void theSituationFixesTheAttackTypeWhereItCan() {
        var hosp = Choices.Attack.HOSPITALIZE;
        var mug = Choices.Attack.MUG;
        assertEquals(hosp, Scenarios.fixedAttack(Scenarios.Scenario.A, true, null)); // Protect Faction
        assertEquals(hosp, Scenarios.fixedAttack(Scenarios.Scenario.D, true, null));
        assertEquals(hosp, Scenarios.fixedAttack(Scenarios.Scenario.F, false, null)); // Hit Me
        assertEquals(hosp, Scenarios.fixedAttack(Scenarios.Scenario.G, false, Choices.Posture.DEFENSIVE));
        assertEquals(mug, Scenarios.fixedAttack(Scenarios.Scenario.G, false, Choices.Posture.OFFENSIVE));
        assertNull(Scenarios.fixedAttack(Scenarios.Scenario.B, false, null)); // your war enemy before the war: starts on Mug
        // The requester chooses: another faction with no war, players, the enemy once the war's on
        assertNull(Scenarios.fixedAttack(Scenarios.Scenario.E, false, null));
        assertNull(Scenarios.fixedAttack(Scenarios.Scenario.C, false, null));
        assertNull(Scenarios.fixedAttack(Scenarios.Scenario.A, false, null)); // faction request against players
        assertNull(Scenarios.fixedAttack(Scenarios.Scenario.WAR_ACTIVE, false, null));
    }

    @Test
    void playersAbroadShowOnlyWhenTheContractAllowsIt() {
        Instant now = Instant.parse("2026-11-08T12:00:00Z");
        var stay = new com.familyx.mercbot.request.Conditions(Choices.Status.ANY, 30, true, true, false);
        var fly = stay.withOverseas(true);
        assertEquals(BoardRules.Verdict.HIDDEN_TRAVELLING, BoardRules.verdict(target("Abroad", false, "Online", 0, stay, now), now));
        assertEquals(BoardRules.Verdict.SHOW, BoardRules.verdict(target("Abroad", false, "Online", 0, fly, now), now));
        assertEquals(BoardRules.Verdict.HIDDEN_TRAVELLING, BoardRules.verdict(target("Traveling", false, "Online", 0, stay, now), now));
        // In the air nobody can be attacked: not yet, like hospital
        assertEquals(BoardRules.Verdict.NOT_YET, BoardRules.verdict(target("Traveling", false, "Online", 0, fly, now), now));
        // The other conditions still apply abroad
        assertEquals(BoardRules.Verdict.HIDDEN_REVIVABLE, BoardRules.verdict(target("Abroad", true, "Online", 0,
                fly.withRevivable(false), now), now));
    }

    private static BoardTarget target(String state, boolean revivable, String lastActionStatus, int minutesAgo,
                                      com.familyx.mercbot.request.Conditions c, Instant now) {
        return new BoardTarget(1, 1, "C-0001", "ACTIVE", 1, 0, now, true, "Foes", 10, Choices.Attack.HOSPITALIZE, c,
                null, null, 42, "Target", 50, 7L, state, null, null, revivable, false,
                now.minus(Duration.ofMinutes(minutesAgo)), lastActionStatus, null, false, null, 0, false, false, now);
    }

    @Test
    void boardShowsOnlyWhoTheConditionsAllow() {
        Instant now = Instant.parse("2026-11-08T12:00:00Z");
        var away30 = new com.familyx.mercbot.request.Conditions(Choices.Status.AWAY, 30, false, true);
        var online = new com.familyx.mercbot.request.Conditions(Choices.Status.ONLINE, 30, true, true);
        assertEquals(BoardRules.Verdict.SHOW, BoardRules.verdict(target("Okay", false, "Offline", 45, away30, now), now));
        assertEquals(BoardRules.Verdict.HIDDEN_ONLINE, BoardRules.verdict(target("Okay", false, "Idle", 10, away30, now), now));
        assertEquals(BoardRules.Verdict.HIDDEN_ONLINE, BoardRules.verdict(target("Okay", false, "Online", 0, away30, now), now));
        assertEquals(BoardRules.Verdict.HIDDEN_REVIVABLE, BoardRules.verdict(target("Okay", true, "Offline", 45, away30, now), now));
        assertEquals(BoardRules.Verdict.NOT_YET, BoardRules.verdict(target("Hospital", false, "Offline", 45, away30, now), now));
        assertEquals(BoardRules.Verdict.HIDDEN_TRAVELLING, BoardRules.verdict(target("Traveling", false, "Offline", 45, away30, now), now));
        assertEquals(BoardRules.Verdict.SHOW, BoardRules.verdict(target("Okay", true, "Online", 0, online, now), now));
        assertEquals(BoardRules.Verdict.HIDDEN_OFFLINE, BoardRules.verdict(target("Okay", false, "Offline", 5, online, now), now));
        assertEquals("Away 45m", BoardRules.activity(target("Okay", false, "Offline", 45, away30, now), now));
        assertEquals("Online now", BoardRules.activity(target("Okay", false, "Online", 0, online, now), now));
    }

    @Test
    void playerIdsAcceptProfileLinks() {
        var parse = (java.util.function.Function<String, List<Long>>) com.familyx.mercbot.request.RequestService::parsePlayerIds;
        assertEquals(List.of(1561637L), parse.apply("https://www.torn.com/profiles.php?XID=1561637"));
        assertEquals(List.of(1561637L), parse.apply("1561637"));
        assertEquals(List.of(1561637L, 2023001L, 3503365L), parse.apply(
                "https://www.torn.com/profiles.php?XID=1561637#/, 2023001\n[3503365] 1561637"));
        assertEquals(List.of(2L), parse.apply("torn.com/profiles.php?foo=1&XID=2"));
        assertEquals(null, parse.apply("1561637 Dsuttz"));
        assertEquals(List.of(), parse.apply("  "));
    }

    private static BoardTarget inHospital(Instant until, boolean revivable, boolean inWar,
                                          com.familyx.mercbot.request.Conditions c, Instant now) {
        return new BoardTarget(1, 1, "C-0001", "ACTIVE", 1, 0, now, true, "Foes", 10, Choices.Attack.HOSPITALIZE, c,
                null, null, 42, "Target", 50, 7L, "Hospital", until, null, revivable, false,
                now.minus(Duration.ofMinutes(45)), "Offline", null, false, null, 0, false, inWar, now);
    }

    @Test
    void claimsShowTargetsEarly() {
        Instant now = Instant.parse("2026-11-08T12:00:00Z");
        var away30 = new com.familyx.mercbot.request.Conditions(Choices.Status.AWAY, 30, false, true);
        Duration window = Duration.ofMinutes(2);
        assertEquals(true, BoardRules.showEarly(inHospital(now.plusSeconds(90), false, false, away30, now), now, window));
        assertEquals(false, BoardRules.showEarly(inHospital(now.plusSeconds(300), false, false, away30, now), now, window));
        // Ranked war: 60 s lock after leaving hospital, so 90 s + 60 s is outside a 2 minute window.
        assertEquals(now.plusSeconds(150), BoardRules.hittableAt(inHospital(now.plusSeconds(90), false, true, away30, now), now));
        assertEquals(false, BoardRules.showEarly(inHospital(now.plusSeconds(90), false, true, away30, now), now, window));
        // Still hidden by the contract's conditions (revivable, and this contract skips them).
        assertEquals(false, BoardRules.showEarly(inHospital(now.plusSeconds(90), true, false, away30, now), now, window));
        // Already hittable targets aren't "early".
        assertEquals(false, BoardRules.showEarly(target("Okay", false, "Offline", 45, away30, now), now, window));
    }

    @Test
    void hitsAreBilledAndSplitAsTheScopeDocSays() {
        Tier bronze = new Tier(1, "Bronze", 1, 0, false, false, false, null, null, null, true, false, 1_000_000);
        Tier silver = new Tier(2, "Silver", 2, 0, true, true, false, null, null, null, true, false, 1_500_000);
        Tier gold = new Tier(3, "Gold", 3, 0, true, true, true, null, null, null, true, false, 2_900_000);
        var all = List.of(bronze, silver, gold);
        assertEquals(gold, com.familyx.mercbot.hit.HitRules.billedTier(all, gold, true, true, true, false));
        assertEquals(silver, com.familyx.mercbot.hit.HitRules.billedTier(all, gold, false, true, true, false));
        assertEquals(silver, com.familyx.mercbot.hit.HitRules.billedTier(all, gold, true, true, true, true));
        assertEquals(bronze, com.familyx.mercbot.hit.HitRules.billedTier(all, gold, true, false, true, false));
        assertEquals(silver, com.familyx.mercbot.hit.HitRules.billedTier(all, silver, true, true, true, false));

        // Scope doc 7.5 example: $2,610,000 billed, 1% cut, $2,583,900 for the mercs.
        long cut = com.familyx.mercbot.hit.HitRules.factionCut(2_610_000, BigDecimal.ONE);
        assertEquals(26_100L, cut);
        long left = 2_610_000 - cut;
        BigDecimal p75 = BigDecimal.valueOf(75);
        BigDecimal p100 = BigDecimal.valueOf(100);
        var solo = com.familyx.mercbot.hit.HitRules.split(left, 1, List.of(), 0, p75, null, false, p100);
        assertEquals(1, solo.size());
        assertEquals(left, solo.get(0).amount());
        var pair = com.familyx.mercbot.hit.HitRules.split(left, 1, List.of(2L), 0, p75, null, false, p100);
        assertEquals(1_937_925L, pair.get(0).amount());
        assertEquals(645_975L, pair.get(1).amount());
        var forfeited = com.familyx.mercbot.hit.HitRules.split(left, 1, List.of(), 1, p75, null, false, p100);
        assertEquals(left, forfeited.get(0).amount());
        var claimed = com.familyx.mercbot.hit.HitRules.split(left, 1, List.of(2L), 0, p75, 2L, true, p100);
        assertEquals(1, claimed.size());
        assertEquals(2L, claimed.get(0).mercId());
        var noShow = com.familyx.mercbot.hit.HitRules.split(left, 1, List.of(), 0, p75, 5L, false, p100);
        assertEquals(1, noShow.size());
        assertEquals(5L, noShow.get(0).mercId());
        assertEquals(left, noShow.get(0).amount());
    }

    @Test
    void assistsJoinTheFightTheyEndedWith() {
        // From a real Capacity X attack log: Dizzy's assist has its own code but ended with Dsuttz's hit.
        var hit = new com.familyx.mercbot.hit.TornAttack(557925139, "7d3470f9", Instant.ofEpochSecond(1794230290),
                Instant.ofEpochSecond(1794230312), 1561637L, "Dsuttz", 9357L, 3489751, "Pillowyendx", "Hospitalized",
                false, null);
        var assist = new com.familyx.mercbot.hit.TornAttack(557925159, "1c474c8e", Instant.ofEpochSecond(1794230300),
                Instant.ofEpochSecond(1794230312), 1806971L, "Dizzy", 9357L, 3489751, "Pillowyendx", "Assist",
                false, null);
        var other = new com.familyx.mercbot.hit.TornAttack(557925773, "9b999952", Instant.ofEpochSecond(1794230535),
                Instant.ofEpochSecond(1794230538), 1561637L, "Dsuttz", 9357L, 3165250, "Pillowyend", "Hospitalized",
                true, 81);
        var fights = com.familyx.mercbot.hit.TornAttack.fights(List.of(other, assist, hit));
        assertEquals(2, fights.size());
        assertEquals(0, fights.get(0).assists().size());
        assertEquals(List.of(assist), fights.get(1).assists());
    }

    @Test
    void depositsAreReadFromFactionNews() {
        String text = "<a href = \"http://www.torn.com/profiles.php?XID=2087183\">Hoezey</a> increased "
                + "<a href = \"http://www.torn.com/profiles.php?XID=2311136\">mercs</a>'s money balance by "
                + "$131,280,000 from $1,000 to $131,281,000";
        var p = com.familyx.mercbot.payment.NewsReconciler.parse(text).orElseThrow();
        assertEquals(2087183L, p.actorId());
        assertEquals("Hoezey", p.actorName());
        assertEquals("increased", p.direction());
        assertEquals(2311136L, p.accountId());
        assertEquals(131_280_000L, p.amount());
        assertEquals(131_281_000L, p.after());
        assertEquals(true, com.familyx.mercbot.payment.NewsReconciler.parse("Hoezey deposited $5,000").isEmpty());
    }

    @Test
    void weeklyPeriodEndsOnMondayAndIsLabelled() {
        Instant tue = Instant.parse("2026-11-10T10:00:00Z");
        Periods.Period p = Periods.lastClosed("WEEKLY", tue).orElseThrow();
        assertEquals(Instant.parse("2026-11-02T00:00:00Z"), p.start());
        assertEquals(Instant.parse("2026-11-09T00:00:00Z"), p.end());
        assertEquals("week 2–8 Nov", Periods.label(p.start(), p.end()));
        assertEquals(Instant.parse("2026-11-16T00:00:00Z"), Periods.nextClose("WEEKLY", tue));
        assertEquals("week 26 Oct–1 Nov", Periods.label(Instant.parse("2026-10-26T00:00:00Z"),
                Instant.parse("2026-11-02T00:00:00Z")));
    }

    @Test
    void monthlyPeriodAndPerContractHaveNoWeeklyClose() {
        Periods.Period p = Periods.lastClosed("MONTHLY", Instant.parse("2026-11-01T00:30:00Z")).orElseThrow();
        assertEquals(Instant.parse("2026-10-01T00:00:00Z"), p.start());
        assertEquals("October 2026", Periods.label(p.start(), p.end()));
        assertEquals(Optional.empty(), Periods.lastClosed("PER_CONTRACT", Instant.now()));
        assertNull(Periods.nextClose("PER_CONTRACT", Instant.now()));
    }

    @Test
    void payoutStringMatchesPaymentScriptFormat() {
        assertEquals("[[2104455,5742000],[2650012,3316500]]",
                Periods.payoutString(List.of(new long[] {2104455, 5742000}, new long[] {2650012, 3316500})));
        assertEquals("[]", Periods.payoutString(List.of()));
    }

    @Test
    void hospitalCauseReadsLinkNameAndSomeone() {
        var linked = HospitalCause.parse("Hospitalized by <a href = \"http://www.torn.com/profiles.php?XID=3311002\">Hosp_Hero</a>")
                .orElseThrow();
        assertEquals(HospitalCause.Kind.HOSPITALIZED, linked.kind());
        assertEquals(Long.valueOf(3311002L), linked.attackerId());
        assertEquals("Hosp_Hero", linked.attackerName());
        var plain = HospitalCause.parse("Mugged by Nurse_K").orElseThrow();
        assertEquals(HospitalCause.Kind.MUGGED, plain.kind());
        assertNull(plain.attackerId());
        assertEquals("Nurse_K", plain.attackerName());
        var someone = HospitalCause.parse("Attacked by someone").orElseThrow();
        assertEquals(HospitalCause.Kind.ATTACKED, someone.kind());
        assertNull(someone.attackerName());
        assertEquals(Optional.empty(), HospitalCause.parse("Overdosed on Xanax"));
        assertEquals(Optional.empty(), HospitalCause.parse(null));
    }

    @Test
    void requestersCanMessageForThirtyDaysAfterTheEnd() {
        Instant now = Instant.parse("2026-11-10T12:00:00Z");
        assertEquals(true, Messaging.canMessage("ACTIVE", null, now));
        assertEquals(true, Messaging.canMessage("COMPLETED", now.minus(java.time.Duration.ofDays(29)), now));
        assertEquals(false, Messaging.canMessage("COMPLETED", now.minus(java.time.Duration.ofDays(31)), now));
        assertEquals(false, Messaging.canMessage("EXPIRED", now, now));
        assertEquals("1st", Messaging.ordinal(1));
        assertEquals("2nd", Messaging.ordinal(2));
        assertEquals("11th", Messaging.ordinal(11));
        assertEquals("23rd", Messaging.ordinal(23));
    }

    @Test
    void leaderScoreChangesAndDiscountsParse() {
        var h = com.familyx.mercbot.discord.handlers.RequestersHandler.class;
        assertEquals(Integer.valueOf(10), com.familyx.mercbot.discord.handlers.RequestersHandler.parseChange("+10"));
        assertEquals(Integer.valueOf(-20), com.familyx.mercbot.discord.handlers.RequestersHandler.parseChange("−20"));
        assertNull(com.familyx.mercbot.discord.handlers.RequestersHandler.parseChange("ten"));
        assertEquals(new java.math.BigDecimal("12.50"), com.familyx.mercbot.discord.handlers.RequestersHandler.parsePct("12.5%"));
        assertNull(com.familyx.mercbot.discord.handlers.RequestersHandler.parsePct("150"));
        assertNull(com.familyx.mercbot.discord.handlers.RequestersHandler.parsePct("-1"));
        assertEquals("RequestersHandler", h.getSimpleName());
    }

    @Test
    void expectedHospitalRangeReadsHours() {
        Integer[] r = com.familyx.mercbot.discord.handlers.TiersHandler.parseHours("2-4");
        assertEquals(Integer.valueOf(7200), r[0]);
        assertEquals(Integer.valueOf(14400), r[1]);
        assertEquals("1.5-3", com.familyx.mercbot.discord.handlers.TiersHandler.hoursRange(
                com.familyx.mercbot.discord.handlers.TiersHandler.parseHours("1.5–3")));
        assertNull(com.familyx.mercbot.discord.handlers.TiersHandler.parseHours("4-2"));
        assertNull(com.familyx.mercbot.discord.handlers.TiersHandler.parseHours("soon"));
        assertNull(com.familyx.mercbot.discord.handlers.TiersHandler.hoursRange(new Integer[] {null, null}));
    }

    @Test
    void revivableGoldTargetsAlsoShowOnTheSilverBoard() {
        Instant now = Instant.parse("2026-11-10T12:00:00Z");
        List<Tier> tiers = List.of(new Tier(1, "Gold", 3, 0, true, true, true, null, null, null, true, false, 2_900_000),
                new Tier(2, "Silver", 2, 0, true, true, false, null, null, null, true, false, 2_400_000),
                new Tier(3, "Bronze", 1, 0, false, false, false, null, null, null, true, false, 1_000_000));
        var allow = new com.familyx.mercbot.request.Conditions(Choices.Status.ANY, 30, true, true);
        var skip = new com.familyx.mercbot.request.Conditions(Choices.Status.ANY, 30, false, true);
        assertEquals(Optional.of(2), BoardRules.alsoOn(target("Okay", true, "Online", 1, allow, now), tiers, false).map(Tier::id));
        assertEquals(Optional.empty(), BoardRules.alsoOn(target("Okay", false, "Online", 1, allow, now), tiers, false));
        assertEquals(Optional.empty(), BoardRules.alsoOn(target("Okay", true, "Online", 1, skip, now), tiers, false));
        assertEquals(Optional.empty(), BoardRules.alsoOn(target("Okay", true, "Online", 1, allow, now), tiers, true));
    }

    @Test
    void keyPoolSlowsAt80AndRecoversAfter10CalmMinutes() {
        Instant t = Instant.parse("2026-11-10T12:00:00Z");
        var s0 = com.familyx.mercbot.keys.KeyPoolMonitor.next(false, null, 0.79, t);
        assertEquals(false, s0.busy());
        var s1 = com.familyx.mercbot.keys.KeyPoolMonitor.next(false, null, 0.80, t);
        assertEquals(true, s1.busy());
        var s2 = com.familyx.mercbot.keys.KeyPoolMonitor.next(true, null, 0.70, t);
        assertEquals(true, s2.busy());
        assertNull(s2.calmSince());
        var s3 = com.familyx.mercbot.keys.KeyPoolMonitor.next(true, null, 0.50, t);
        assertEquals(true, s3.busy());
        assertEquals(t, s3.calmSince());
        var s4 = com.familyx.mercbot.keys.KeyPoolMonitor.next(true, t, 0.50, t.plus(Duration.ofMinutes(9)));
        assertEquals(true, s4.busy());
        var s5 = com.familyx.mercbot.keys.KeyPoolMonitor.next(true, t, 0.50, t.plus(Duration.ofMinutes(10)));
        assertEquals(false, s5.busy());
        var s6 = com.familyx.mercbot.keys.KeyPoolMonitor.next(true, t, 0.65, t.plus(Duration.ofMinutes(5)));
        assertNull(s6.calmSince()); // back above 60%: the calm clock restarts
    }

    @Test
    void boardAndBillingSettingsAreChecked() {
        assertNull(com.familyx.mercbot.discord.handlers.BoardSettingsHandler.check(5, 60, 0, 60));
        assertEquals("Fast check should be 5 to 60 seconds.",
                com.familyx.mercbot.discord.handlers.BoardSettingsHandler.check(4, 60, 2, 60));
        assertEquals("Slow check can't be faster than the fast check.",
                com.familyx.mercbot.discord.handlers.BoardSettingsHandler.check(60, 30, 2, 60));
        assertEquals(new BigDecimal("2.5"), com.familyx.mercbot.discord.handlers.BillingSettingsHandler.parsePercent("2,5%"));
        assertEquals(new BigDecimal("100"), com.familyx.mercbot.discord.handlers.BillingSettingsHandler.parsePercent("100.0"));
        assertNull(com.familyx.mercbot.discord.handlers.BillingSettingsHandler.parsePercent("lots"));
        assertNull(com.familyx.mercbot.discord.handlers.BillingSettingsHandler.check(BigDecimal.ONE, new BigDecimal("75"),
                new BigDecimal("100")));
        assertEquals("Faction cut should be 0 to 50%.", com.familyx.mercbot.discord.handlers.BillingSettingsHandler.check(
                new BigDecimal("51"), new BigDecimal("75"), new BigDecimal("100")));
    }

    // ------------------------------------------------------------------ Silver via Stricken (Dec 2026)

    private static final Tier BRONZE = new Tier(1, "Bronze", 1, 0, false, false, false, null, null, null, true, false, 1_000_000);
    private static final Tier SILVER = new Tier(2, "Silver", 2, 0, true, true, false, null, null, null, true, false, 2_400_000, true);
    private static final Tier GOLD = new Tier(3, "Gold", 3, 0, true, true, true, null, null, null, true, false, 2_900_000);
    private static final List<Tier> TIERS = List.of(BRONZE, SILVER, GOLD);

    @Test
    void silverCanBeReachedWithMeritsAndStricken() {
        // facts: merits, perk, Stricken on
        assertEquals(Set.of(2), Eligibility.tiersToHold(TIERS, new Eligibility.Facts(true, false, true, Set.of()), true));
        assertEquals(Set.of(1), Eligibility.tiersToHold(TIERS, new Eligibility.Facts(true, false, false, Set.of()), true));
        assertEquals(Set.of(1), Eligibility.tiersToHold(TIERS, new Eligibility.Facts(false, false, true, Set.of()), true));
        // Perk route unchanged, Gold still needs everything
        assertEquals(Set.of(2), Eligibility.tiersToHold(TIERS, new Eligibility.Facts(true, true, false, Set.of()), true));
        assertEquals(Set.of(3), Eligibility.tiersToHold(TIERS, new Eligibility.Facts(true, true, true, Set.of()), true));
        // The profile hint and the "counts for Silver" line
        assertEquals(true, Eligibility.strickenWouldUnlock(TIERS, new Eligibility.Facts(true, false, false, Set.of())));
        assertEquals(true, Eligibility.strickenCountsForSilver(TIERS, new Eligibility.Facts(true, false, true, Set.of())));
        assertEquals(false, Eligibility.strickenCountsForSilver(TIERS, new Eligibility.Facts(true, true, true, Set.of())));
        // A Silver tier without the option keeps the old rule
        Tier plainSilver = new Tier(2, "Silver", 2, 0, true, true, false, null, null, null, true, false, 2_400_000);
        assertEquals(Set.of(1), Eligibility.tiersToHold(List.of(BRONZE, plainSilver, GOLD),
                new Eligibility.Facts(true, false, true, Set.of()), true));
    }

    @Test
    void silverHitsWithoutThePerkNeedStrickenExceptOnDrains() {
        // args: stricken, merits, perk, capBelowStricken, drain
        assertEquals(SILVER, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, SILVER, true, true, false, false, false));
        assertEquals(BRONZE, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, SILVER, false, true, false, false, false));
        assertEquals("no Stricken and no hosp perk",
                com.familyx.mercbot.hit.HitRules.downgradeReason(SILVER, BRONZE, false, true, false, false));
        // Perk merc: no Stricken needed
        assertEquals(SILVER, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, SILVER, false, true, true, false, false));
        // Drains: Silver either way
        assertEquals(SILVER, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, SILVER, false, true, false, true, true));
        assertEquals(SILVER, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, GOLD, false, true, false, true, true));
        // Gold contract, no perk: Stricken gets Silver, no Stricken gets Bronze
        assertEquals(SILVER, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, GOLD, true, true, false, false, false));
        assertEquals(BRONZE, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, GOLD, false, true, false, false, false));
        // No merits: Bronze whatever
        assertEquals(BRONZE, com.familyx.mercbot.hit.HitRules.billedTier(TIERS, SILVER, true, false, false, false, true));
    }

    // ------------------------------------------------------------------ hosp perk level setting

    private static com.fasterxml.jackson.databind.JsonNode hospAt(int level, boolean byName) throws Exception {
        String entry = byName ? "{\"name\":\"Hospitalization " + new String[]{"", "I", "II", "III", "IV", "V", "VI",
                "VII", "VIII", "IX", "X"}[level] + "\"}" : "{\"id\":40,\"level\":" + level + "}";
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                "{\"state\":\"peace\",\"upgrades\":{\"core\":[],\"peace\":[" + entry + "],\"war\":[]}}");
    }

    @Test
    void hospPerkCountsFromTheSetLevel() throws Exception {
        assertEquals(false, com.familyx.mercbot.merc.TornChecks.hasHospitalization(hospAt(7, false), 10));
        assertEquals(true, com.familyx.mercbot.merc.TornChecks.hasHospitalization(hospAt(7, false), 7));
        assertEquals(false, com.familyx.mercbot.merc.TornChecks.hasHospitalization(hospAt(6, false), 7));
        assertEquals(true, com.familyx.mercbot.merc.TornChecks.hasHospitalization(hospAt(8, true), 7), "by name");
        assertEquals(false, com.familyx.mercbot.merc.TornChecks.hasHospitalization(hospAt(4, true), 5), "IV < 5");
        assertEquals(true, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(hospAt(10, true)), "X by name");
        assertEquals(false, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(hospAt(9, false)), "default is 10");
    }

    // ------------------------------------------------------------------ Hospitalization X follows war/peace state

    private static com.fasterxml.jackson.databind.JsonNode upgrades(String state, boolean inPeace, boolean inWar) {
        String hosp = "{\"id\":40,\"name\":\"Hospitalization\",\"level\":10}";
        String other = "{\"id\":12,\"name\":\"Something\",\"level\":10}";
        String json = "{\"upgrades\":{\"core\":{\"upgrades\":[" + other + "]},"
                + "\"peace\":[{\"name\":\"Suppression\",\"order\":1,\"multiplier\":1,\"upgrades\":[" + (inPeace ? hosp : other) + "]}],"
                + "\"war\":[{\"name\":\"Suppression\",\"order\":1,\"multiplier\":1,\"upgrades\":[" + (inWar ? hosp : other) + "]}]}"
                + (state == null ? "" : ",\"state\":\"" + state + "\"") + "}";
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void hospitalizationXOnlyCountsInTheBranchForTheFactionsState() {
        // Circle X: Hospitalization X only in the war branch, war mode off
        assertEquals(false, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(upgrades("peace", false, true)));
        assertEquals(true, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(upgrades("war", false, true)));
        assertEquals(true, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(upgrades("peace", true, false)));
        assertEquals(false, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(upgrades("war", true, false)));
        assertEquals(true, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(upgrades("PEACE", true, true)));
        // No state given: peace
        assertEquals(false, com.familyx.mercbot.merc.TornChecks.hasHospitalizationX(upgrades(null, false, true)));
    }

    @Test
    void profileTierMenuOnlyOffersTiersTheMercQualifiesFor() {
        java.util.function.Function<Eligibility.Facts, List<String>> menu = f ->
                com.familyx.mercbot.discord.handlers.MercHandler.menuTiers(TIERS, f).stream().map(Tier::name).toList();
        // Circle X in peace: merits + Stricken, no perk -> no Gold, even if Gold is still ticked
        assertEquals(List.of("Bronze", "Silver"), menu.apply(new Eligibility.Facts(true, false, true, Set.of())));
        assertEquals(List.of("Bronze"), menu.apply(new Eligibility.Facts(true, false, false, Set.of())));
        assertEquals(List.of("Bronze", "Silver", "Gold"), menu.apply(new Eligibility.Facts(true, true, true, Set.of())));
        assertEquals(List.of("Bronze", "Silver"), menu.apply(new Eligibility.Facts(true, true, false, Set.of())));
        // Opting out doesn't hide a tier: it's listed unticked
        assertEquals(List.of("Bronze", "Silver"), menu.apply(new Eligibility.Facts(true, false, true, Set.of(2))));
    }

    @Test
    void mercLeftDiscordNoteWording() {
        assertEquals("Shade [2100002] · Med X · Silver\nTaken out of service and their merc key removed."
                        + "\n-# Earned shares are still owed. If they come back, they sign up again.",
                com.familyx.mercbot.merc.MercDepartures.note("Shade", 2100002, "Med X", "Silver"));
    }

    @Test
    void roleTags() {
        assertEquals("<@&123>", com.familyx.mercbot.discord.Tags.role(123L));
        assertEquals("", com.familyx.mercbot.discord.Tags.role(null));
        assertEquals("┃ᴍᴇʀᴄ・ᴍᴀɴᴀɢᴇᴍᴇɴᴛ", com.familyx.mercbot.discord.Fancy.channel("merc-management"));
        assertEquals("┃ᴍᴇʀᴄꜱ・ᴄʜᴀᴛ", com.familyx.mercbot.discord.Fancy.channel("mercs-chat"));
    }

    @Test
    void boardNamesLinkToTornProfiles() {
        assertEquals("[**Tamsin**](https://www.torn.com/profiles.php?XID=2200001)",
                com.familyx.mercbot.board.BoardService.profileLink("Tamsin", 2200001));
        assertEquals("[**-BAMA_BEAST-**](https://www.torn.com/profiles.php?XID=3413058)",
                com.familyx.mercbot.board.BoardService.profileLink("-BAMA_BEAST-", 3413058));
    }

    @Test
    void controlPanelOnlyMovesAfterSomeonePostsUnderItAndThingsGoQuiet() {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        long panel = net.dv8tion.jda.api.utils.TimeUtil.getDiscordTimestamp(now.minus(Duration.ofMinutes(10)).toEpochMilli());
        var move = (java.util.function.BiPredicate<Instant, Instant>) (post, at) ->
                com.familyx.mercbot.contract.ControlPanelService.needsMoving(panel, post, at);
        assertEquals(false, move.test(null, now), "nobody posted: it's already last");
        assertEquals(false, move.test(now.minus(Duration.ofMinutes(20)), now), "posted before the panel");
        assertEquals(false, move.test(now.minus(Duration.ofSeconds(20)), now), "still talking");
        assertEquals(true, move.test(now.minus(Duration.ofSeconds(90)), now), "posted under it, quiet a minute");
        assertEquals(true, move.test(null, now.plus(Duration.ofDays(5))), "5 days old: reposted so the thread stays open");
    }

    private static BoardTarget named(String name, boolean override) {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        var c = new com.familyx.mercbot.request.Conditions(Choices.Status.AWAY, 30, false, true);
        return new BoardTarget(1, 1, "C-0001", "ACTIVE", 1, 0, now, true, "Foes", 10, Choices.Attack.HOSPITALIZE, c,
                null, null, 42, name, 50, 7L, "Okay", null, null, false, false,
                now, "Offline", null, false, null, 0, override, false, now);
    }

    @Test
    void panelListsMembersWithAnUnusedOverride() {
        assertNull(com.familyx.mercbot.contract.ControlPanelService.overridesLine(List.of(named("Andy", false))));
        String line = com.familyx.mercbot.contract.ControlPanelService.overridesLine(
                List.of(named("VANTE", true), named("Zed", false), named("andy", true)));
        assertEquals("andy, VANTE\n-# one hit each, whatever the conditions", line);
        var many = new java.util.ArrayList<BoardTarget>();
        for (int i = 0; i < 200; i++) {
            many.add(named("Member" + i, true));
        }
        String capped = com.familyx.mercbot.contract.ControlPanelService.overridesLine(many);
        org.junit.jupiter.api.Assertions.assertTrue(capped.length() <= 1024, "fits in an embed field");
        org.junit.jupiter.api.Assertions.assertTrue(capped.contains(" more\n-#"), "says how many weren't listed");
    }

    @Test
    void rejectedFeedLineIsRewrittenOnceTheHitIsAccepted() {
        var feed = com.familyx.mercbot.contract.FeedRepair.class;
        var m = com.familyx.mercbot.contract.FeedRepair.REJECTED.matcher(
                "✖️ **C-0006 · Helvete X** · 3rd_Eye [1262874] by **Hoezey** · rejected\n-# outside the contract window");
        org.junit.jupiter.api.Assertions.assertTrue(m.matches());
        assertEquals("✅ **C-0006 · Helvete X** · 3rd_Eye [1262874] hospitalized by **Hoezey**\n-# Gold · accepted after review",
                com.familyx.mercbot.contract.FeedRepair.acceptedLine(m,
                        new com.familyx.mercbot.contract.FeedRepair.Accepted("Gold", null, null, 0, false)));
        assertEquals("✅ **C-0006 · Helvete X** · 3rd_Eye [1262874] hospitalized by **Hoezey** + 1 joiner\n-# Silver "
                        + "(no Stricken on the finishing hit) · 1h 5m in hospital · accepted after review",
                com.familyx.mercbot.contract.FeedRepair.acceptedLine(m, new com.familyx.mercbot.contract.FeedRepair.Accepted(
                        "Silver", "no Stricken on the finishing hit", 3900, 1, false)));
        org.junit.jupiter.api.Assertions.assertFalse(com.familyx.mercbot.contract.FeedRepair.REJECTED.matcher(
                "✅ **C-0006 · Helvete X** · 3rd_Eye [1262874] hospitalized by **Hoezey**\n-# Gold").matches());
        assertNotEquals(null, feed);
    }

    @Test
    void invoiceGoesToThePayeeSeenMostRecently() {
        var a = new com.familyx.mercbot.settings.BotSettings.Payee(1, "Leonidas", 11);
        var b = new com.familyx.mercbot.settings.BotSettings.Payee(2, "Dan", 22);
        var c = new com.familyx.mercbot.settings.BotSettings.Payee(3, "Kim", 33);
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        var pick = com.familyx.mercbot.payment.PayeeChooser.mostRecent(List.of(
                new com.familyx.mercbot.payment.PayeeChooser.Seen(a, now.minus(Duration.ofHours(5)), false),
                new com.familyx.mercbot.payment.PayeeChooser.Seen(b, now.minus(Duration.ofMinutes(3)), false),
                new com.familyx.mercbot.payment.PayeeChooser.Seen(c, null, false)));
        assertEquals("Dan", pick.orElseThrow().name());
        var online = com.familyx.mercbot.payment.PayeeChooser.mostRecent(List.of(
                new com.familyx.mercbot.payment.PayeeChooser.Seen(a, now.minus(Duration.ofMinutes(4)), true),
                new com.familyx.mercbot.payment.PayeeChooser.Seen(b, now.minus(Duration.ofMinutes(3)), false)));
        assertEquals("Leonidas", online.orElseThrow().name(), "online beats a slightly later idle");
        org.junit.jupiter.api.Assertions.assertTrue(com.familyx.mercbot.payment.PayeeChooser.mostRecent(List.of(
                new com.familyx.mercbot.payment.PayeeChooser.Seen(a, null, false))).isEmpty(), "nobody read: take turns");
    }

    @Test
    void overrideTargetCanBeTypedAsIdNameOrLink() {
        var h = com.familyx.mercbot.discord.handlers.ControlPanelHandler.class;
        List<BoardTarget> list = List.of(named("Self-Sabotage", false), named("Tinch", false), named("Tinchy", false));
        java.util.function.Function<String, Object> find =
                q -> com.familyx.mercbot.discord.handlers.ControlPanelHandler.findTarget(q, list);
        assertEquals("Self-Sabotage", ((BoardTarget) find.apply("42")).name());
        assertEquals("Self-Sabotage", ((BoardTarget) find.apply("https://www.torn.com/profiles.php?XID=42")).name());
        assertEquals("Self-Sabotage", ((BoardTarget) find.apply("self-sabotage")).name());
        assertEquals("Self-Sabotage", ((BoardTarget) find.apply("sabot")).name(), "one partial match");
        assertEquals("Tinch", ((BoardTarget) find.apply("tinch")).name(), "exact beats partial");
        assertEquals("Player [999] isn't a target on this contract.", find.apply("999"));
        org.junit.jupiter.api.Assertions.assertTrue(((String) find.apply("in")).startsWith("\"in\" matches 2 targets"));
        assertEquals("Nobody called \"zed\" is a target on this contract.", find.apply("zed"));
        assertNotEquals(null, h);
    }

    private static BoardTarget inState(String state, boolean override) {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        var c = new com.familyx.mercbot.request.Conditions(Choices.Status.AWAY, 30, false, true);
        return new BoardTarget(1, 1, "C-0001", "ACTIVE", 1, 0, now, true, "Foes", 10, Choices.Attack.HOSPITALIZE, c,
                null, null, 42, "Andy", 50, 7L, state, null, null, false, false,
                now.minusSeconds(7200), "Offline", null, false, null, 0, override, false, now);
    }

    @Test
    void overrideShowsAnAbroadTargetButNotOneInTheAirOrInHospital() {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        assertEquals(BoardRules.Verdict.HIDDEN_TRAVELLING, BoardRules.verdict(inState("Abroad", false), now));
        assertEquals(BoardRules.Verdict.SHOW, BoardRules.verdict(inState("Abroad", true), now));
        assertEquals(BoardRules.Verdict.HIDDEN_TRAVELLING, BoardRules.verdict(inState("Traveling", true), now));
        assertEquals(BoardRules.Verdict.NOT_YET, BoardRules.verdict(inState("Hospital", true), now));
    }

    @Test
    void hitOnATargetWithAnOverrideIsntRejectedForTheConditions() {
        var hidden = java.util.Optional.of(BoardRules.Verdict.HIDDEN_ONLINE);
        assertEquals("status condition not met", com.familyx.mercbot.hit.HitRules.rejectReason(hidden, false));
        assertNull(com.familyx.mercbot.hit.HitRules.rejectReason(hidden, true));
        assertEquals("no hits left on that target", com.familyx.mercbot.hit.HitRules.rejectReason(
                java.util.Optional.of(BoardRules.Verdict.DONE), true), "an override doesn't add hits");
    }

    private static BoardTarget inHospital(boolean abroad, boolean allowOverseas, boolean override) {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        var c = new com.familyx.mercbot.request.Conditions(Choices.Status.ANY, 30, false, true, allowOverseas);
        return new BoardTarget(1, 1, "C-0001", "ACTIVE", 1, 0, now, true, "Foes", 10, Choices.Attack.HOSPITALIZE, c,
                null, null, 42, "Andy", 50, 7L, "Hospital", now.plusSeconds(600), null, false, false,
                now.minusSeconds(7200), "Offline", null, false, null, 0, override, false, now, abroad);
    }

    @Test
    void hospitalAbroadIsHiddenWhenTheContractSkipsPlayersAbroad() {
        var ts = com.familyx.mercbot.board.TargetRepository.TornState.class;
        org.junit.jupiter.api.Assertions.assertTrue(
                com.familyx.mercbot.board.TargetRepository.TornState.inHospitalAbroad("Hospital", "In a Swiss hospital for 2 hrs"));
        org.junit.jupiter.api.Assertions.assertTrue(
                com.familyx.mercbot.board.TargetRepository.TornState.inHospitalAbroad("Hospital", "In an Emirati hospital for 12 mins"));
        org.junit.jupiter.api.Assertions.assertFalse(
                com.familyx.mercbot.board.TargetRepository.TornState.inHospitalAbroad("Hospital", "In hospital for 2 hrs 3 mins"));
        org.junit.jupiter.api.Assertions.assertFalse(
                com.familyx.mercbot.board.TargetRepository.TornState.inHospitalAbroad("Abroad", "In a Swiss hospital"));
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        assertEquals(BoardRules.Verdict.HIDDEN_TRAVELLING, BoardRules.verdict(inHospital(true, false, false), now));
        assertEquals(BoardRules.Verdict.NOT_YET, BoardRules.verdict(inHospital(true, true, false), now), "abroad allowed");
        assertEquals(BoardRules.Verdict.NOT_YET, BoardRules.verdict(inHospital(true, false, true), now), "override");
        assertEquals(BoardRules.Verdict.NOT_YET, BoardRules.verdict(inHospital(false, false, false), now), "Torn hospital");
        org.junit.jupiter.api.Assertions.assertFalse(BoardRules.showEarly(inHospital(true, false, false), now,
                java.time.Duration.ofHours(1)), "never 'coming up'");
        assertNotEquals(null, ts);
    }

    @Test
    void boardCountsTargetsComingOutInTheNextFifteenMinutes() {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        var window = java.time.Duration.ofMinutes(15);
        // In Torn hospital for 10 more minutes, conditions met once out
        org.junit.jupiter.api.Assertions.assertTrue(BoardRules.comingOut(inHospital(false, false, false), now, window));
        org.junit.jupiter.api.Assertions.assertFalse(BoardRules.comingOut(inHospital(false, false, false), now,
                java.time.Duration.ofMinutes(5)), "out in 10, not within 5");
        org.junit.jupiter.api.Assertions.assertFalse(BoardRules.comingOut(inHospital(true, false, false), now, window),
                "hospital abroad on a contract that skips abroad");
        org.junit.jupiter.api.Assertions.assertFalse(BoardRules.comingOut(inState("Okay", false), now, window),
                "already hittable isn't 'coming out'");
    }

    @Test
    void claimButtonShowsTheTimeLeftOnTheLock() {
        Instant now = Instant.parse("2026-12-12T14:00:00Z");
        var waiting = new com.familyx.mercbot.board.ClaimRepository.OpenClaim(1, 1, 7, "Hoezey", now, now.plusSeconds(300),
                now.plusSeconds(600));
        var running = new com.familyx.mercbot.board.ClaimRepository.OpenClaim(1, 1, 7, "Hoezey", now, now.minusSeconds(30),
                now.plusSeconds(150));
        var ending = new com.familyx.mercbot.board.ClaimRepository.OpenClaim(1, 1, 7, "Hoezey", now, now.minusSeconds(30),
                now.plusSeconds(20));
        assertEquals("Hoezey", com.familyx.mercbot.board.BoardService.claimLabel(waiting, now), "lock not started");
        assertEquals("Hoezey · 3m left", com.familyx.mercbot.board.BoardService.claimLabel(running, now));
        assertEquals("Hoezey · <1m left", com.familyx.mercbot.board.BoardService.claimLabel(ending, now));
    }

    @Test
    void personalPingSettings() {
        var P = com.familyx.mercbot.merc.PingSettings.class;
        Instant noon = Instant.parse("2026-12-12T12:00:00Z");
        Instant night = Instant.parse("2026-12-12T02:30:00Z");
        var k = com.familyx.mercbot.merc.PingSettings.Kind.TARGETS_BACK;
        var all = com.familyx.mercbot.merc.PingSettings.DEFAULTS;
        org.junit.jupiter.api.Assertions.assertTrue(all.shouldPing(k, noon, List.of(5_000_000_000L)));
        // Strength limit: one target within the limit (or unknown) is enough
        var weak = new com.familyx.mercbot.merc.PingSettings(true, true, true, true, 500_000_000L, 0, null, null, null);
        org.junit.jupiter.api.Assertions.assertFalse(weak.shouldPing(k, noon, List.of(2_000_000_000L)));
        org.junit.jupiter.api.Assertions.assertTrue(weak.shouldPing(k, noon, java.util.Arrays.asList(2_000_000_000L, 300_000_000L)));
        org.junit.jupiter.api.Assertions.assertTrue(weak.shouldPing(k, noon, java.util.Arrays.asList((Long) null)));
        org.junit.jupiter.api.Assertions.assertTrue(weak.shouldPing(com.familyx.mercbot.merc.PingSettings.Kind.NEW_CONTRACT,
                noon, List.of()), "contract pings ignore the limit");
        // Cooldown
        var cool = new com.familyx.mercbot.merc.PingSettings(true, true, true, true, null, 10, null, null,
                noon.minusSeconds(300));
        org.junit.jupiter.api.Assertions.assertFalse(cool.shouldPing(k, noon, List.of()));
        org.junit.jupiter.api.Assertions.assertTrue(cool.shouldPing(k, noon.plusSeconds(301), List.of()));
        org.junit.jupiter.api.Assertions.assertTrue(cool.shouldPing(com.familyx.mercbot.merc.PingSettings.Kind.STARTING_SOON,
                noon, List.of()), "cooldown is for target pings");
        // Quiet hours wrapping past midnight
        var quiet = new com.familyx.mercbot.merc.PingSettings(true, true, true, true, null, 0, 23 * 60, 8 * 60, null);
        org.junit.jupiter.api.Assertions.assertFalse(quiet.shouldPing(com.familyx.mercbot.merc.PingSettings.Kind.NEW_CONTRACT,
                night, List.of()));
        org.junit.jupiter.api.Assertions.assertTrue(quiet.shouldPing(k, noon, List.of()));
        // Kinds
        var newOnly = new com.familyx.mercbot.merc.PingSettings(true, false, false, false, null, 0, null, null, null);
        org.junit.jupiter.api.Assertions.assertFalse(newOnly.shouldPing(k, noon, List.of()));
        assertNotEquals(null, P);
    }

    private static BoardTarget awayFor(long awayMinutes, int conditionMinutes, String state, Instant startsAt) {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        var c = new com.familyx.mercbot.request.Conditions(Choices.Status.AWAY, conditionMinutes, false, true);
        return new BoardTarget(1, 1, "C-0001", "ACTIVE", 1, 0, now, true, "Foes", 10, Choices.Attack.HOSPITALIZE, c,
                startsAt, null, 42, "Andy", 50, 7L, state, "Hospital".equals(state) ? now.plusSeconds(1200) : null,
                null, false, false, now.minusSeconds(awayMinutes * 60), "Offline", null, false, null, 0, false, false, now);
    }

    @Test
    void anAttackStartedJustBeforeTheAwayTimeCountsIfItEndsAfterIt() {
        // Last action 11:40, away 20+: ready at 12:00:00
        var t = awayFor(20, 20, "Okay", null);
        Instant ready = Instant.parse("2026-12-11T12:00:00Z");
        assertEquals(true, BoardRules.awayByTheEnd(t, ready.minusSeconds(3), ready.plusSeconds(6)));
        assertEquals(true, BoardRules.awayByTheEnd(t, ready.minusSeconds(3), ready));
        assertEquals(false, BoardRules.awayByTheEnd(t, ready.minusSeconds(30), ready.minusSeconds(1)));
        assertEquals(false, BoardRules.awayByTheEnd(t, ready.minusSeconds(3), null));
        // They did something after the attack started
        assertEquals(false, BoardRules.awayByTheEnd(t, ready.minusSeconds(1300), ready.plusSeconds(6)));
    }

    @Test
    void comingOutAlsoCountsAwayTimeAndContractsAboutToStart() {
        Instant now = Instant.parse("2026-12-11T12:00:00Z");
        var window = java.time.Duration.ofMinutes(15);
        // Away 50 min on an "away 60+" contract: ready in 10 minutes
        org.junit.jupiter.api.Assertions.assertTrue(BoardRules.comingOut(awayFor(50, 60, "Okay", null), now, window));
        // Away 30 min: ready in 30 minutes, too far
        org.junit.jupiter.api.Assertions.assertFalse(BoardRules.comingOut(awayFor(30, 60, "Okay", null), now, window));
        // Away long enough but in hospital for 20 more minutes: too far
        org.junit.jupiter.api.Assertions.assertFalse(BoardRules.comingOut(awayFor(90, 60, "Hospital", null), now, window));
        // Already hittable: not "coming out"
        org.junit.jupiter.api.Assertions.assertFalse(BoardRules.comingOut(awayFor(90, 60, "Okay", null), now, window));
        // Contract starts in 5 minutes and they're ready: counted
        org.junit.jupiter.api.Assertions.assertTrue(BoardRules.comingOut(awayFor(90, 60, "Okay", now.plusSeconds(300)),
                now, window));
        // Not checked yet (contract hasn't started): assumed ready at the start
        var unchecked = new BoardTarget(1, 1, "C-0001", "ACTIVE", 1, 0, now, true, "Foes", 10, Choices.Attack.HOSPITALIZE,
                new com.familyx.mercbot.request.Conditions(Choices.Status.ANY, 30, false, true), now.plusSeconds(600), null,
                42, "Andy", null, 7L, null, null, null, null, null, null, null, null, false, null, 0, false, false, null);
        org.junit.jupiter.api.Assertions.assertTrue(BoardRules.comingOut(unchecked, now, window));
    }

    private static com.familyx.mercbot.request.ContractRepository.Contract card(long id, String status, java.time.Instant start) {
        var c = org.mockito.Mockito.mock(com.familyx.mercbot.request.ContractRepository.Contract.class);
        org.mockito.Mockito.when(c.id()).thenReturn(id);
        org.mockito.Mockito.when(c.status()).thenReturn(status);
        org.mockito.Mockito.when(c.startsAt()).thenReturn(start);
        return c;
    }

    @org.junit.jupiter.api.Test
    void activeContractsListLiveFirstThenSoonestStart() {
        java.time.Instant now = java.time.Instant.parse("2026-12-18T22:00:00Z");
        var later = card(15, "ACTIVE", now.plusSeconds(86_400));
        var live = card(12, "ACTIVE", now.minusSeconds(3_600));
        var soon = card(18, "ACTIVE", now.plusSeconds(900));
        var pending = card(19, "PENDING_APPROVAL", now.minusSeconds(60));
        var order = com.familyx.mercbot.contract.ControlPanelService.cardOrder(List.of(later, live, soon, pending), now)
                .stream().map(c -> c.id()).toList();
        org.assertj.core.api.Assertions.assertThat(order).containsExactly(12L, 19L, 18L, 15L);
    }

    @org.junit.jupiter.api.Test
    void onlyCardsFromTheFirstOutOfPlaceArePostedAgain() {
        var p = (java.util.function.BiFunction<List<Long>, List<Long>, Integer>)
                com.familyx.mercbot.contract.ControlPanelService::firstOutOfPlace;
        org.assertj.core.api.Assertions.assertThat(p.apply(List.of(1L, 2L, 3L), List.of(1L, 2L, 3L))).isEqualTo(3);
        org.assertj.core.api.Assertions.assertThat(p.apply(List.of(1L, 3L, 2L), List.of(1L, 2L, 3L))).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(p.apply(List.of(1L, 2L, 3L), List.of(1L, 2L))).as("new last card").isEqualTo(2);
    }

    @org.junit.jupiter.api.Test
    void aHitsDmKeepsTheHitThatStartedIt() {
        // C-0018: hit saved 22:16:23, DM sent a second later, then edited for later hits.
        Instant hitSaved = Instant.parse("2026-12-18T22:16:23Z");
        Instant dmSent = Instant.parse("2026-12-18T22:16:24Z");
        Instant edited = Instant.parse("2026-12-18T22:17:40Z");
        org.assertj.core.api.Assertions.assertThat(com.familyx.mercbot.dm.HitDmService.windowStart(null, dmSent))
                .isBeforeOrEqualTo(hitSaved);
        org.assertj.core.api.Assertions.assertThat(com.familyx.mercbot.dm.HitDmService.windowStart(dmSent, edited))
                .as("editing the DM still lists the first hit").isBeforeOrEqualTo(hitSaved);
    }

    @org.junit.jupiter.api.Test
    void hospitalTimeIsOnlyReadForAFreshHit() {
        Instant ended = Instant.parse("2026-12-19T00:09:25Z");
        org.assertj.core.api.Assertions.assertThat(com.familyx.mercbot.hit.HitService.hospitalStillThisHit(ended,
                ended.plusSeconds(40))).isTrue();
        org.assertj.core.api.Assertions.assertThat(com.familyx.mercbot.hit.HitService.hospitalStillThisHit(ended,
                Instant.parse("2026-12-19T15:58:00Z"))).as("missed-hit check hours later").isFalse();
    }

    @org.junit.jupiter.api.Test
    void payeesAreOnlineFirstWithTheirStatusCircle() {
        var P = com.familyx.mercbot.payment.PayeeButtons.class;
        java.util.function.BiFunction<Long, String, com.familyx.mercbot.settings.BotSettings.Payee> payee =
                (id, n) -> new com.familyx.mercbot.settings.BotSettings.Payee(id, n, id);
        var seen = List.of(
                new com.familyx.mercbot.payment.PayeeButtons.Seen(payee.apply(1L, "Off"),
                        com.familyx.mercbot.payment.PayeeButtons.Status.OFFLINE, 100),
                new com.familyx.mercbot.payment.PayeeButtons.Seen(payee.apply(2L, "On"),
                        com.familyx.mercbot.payment.PayeeButtons.Status.ONLINE, 50),
                new com.familyx.mercbot.payment.PayeeButtons.Seen(payee.apply(3L, "Idle"),
                        com.familyx.mercbot.payment.PayeeButtons.Status.IDLE, 90),
                new com.familyx.mercbot.payment.PayeeButtons.Seen(payee.apply(4L, "On2"),
                        com.familyx.mercbot.payment.PayeeButtons.Status.ONLINE, 80));
        var rows = com.familyx.mercbot.payment.PayeeButtons.rows(seen);
        org.assertj.core.api.Assertions.assertThat(rows).hasSize(1);
        var buttons = rows.getFirst().getButtons();
        org.assertj.core.api.Assertions.assertThat(buttons).extracting(b -> b.getLabel())
                .containsExactly("Trade On2", "Trade On", "Trade Idle", "Trade Off");
        org.assertj.core.api.Assertions.assertThat(buttons).extracting(b -> b.getEmoji().getName())
                .containsExactly("🟢", "🟢", "🟠", "⚫");
        org.assertj.core.api.Assertions.assertThat(buttons.getFirst().getUrl()).endsWith("userID=4");
    }
}
