package com.familyx.mercbot.e2e;

import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.ClaimService;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.RoleSync;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.tier.TierRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Silver via Stricken (Dec 2026): Silver = 10/10 merits + (Hospitalization X or Stricken).
 * Med X has no Hospitalization X here, so its merc Shade reaches Silver only through Stricken.
 */
class SilverViaStrickenTest extends E2eTest {

    static final long REQ = 2000001, REQ_D = 7000001;
    static final long SHADE = 2100002, SHADE_D = 7100002; // Med X, no perk
    static final long TAMSIN = 2200001;
    static final Instant T20 = Instant.now().minus(Duration.ofMinutes(20));

    @Autowired TierRepository tierRepo;
    @Autowired RoleSync roleSync;
    @Autowired MercRepository mercRepo;

    @BeforeEach
    void world() {
        jdbc.sql("UPDATE family_faction SET hosp_perk_ok = FALSE WHERE torn_faction_id = ?").param(MEDX).update();
        requester(REQ, REQ_D, "Requester", CAPX); // family member: auto-accepted
        target(TAMSIN, "Tamsin", null);
    }

    private Set<String> tiersHeld() {
        var m = mercRepo.findByTorn(SHADE).orElseThrow();
        var active = tierRepo.findActive();
        Set<Integer> ids = roleSync.tiersFor(m, active, roleSync.facts(m).optedOut());
        return active.stream().filter(t -> ids.contains(t.id())).map(TierRepository.Tier::name)
                .collect(java.util.stream.Collectors.toSet());
    }

    private Contract silver(boolean drain) {
        Draft d = draft(REQ_D, "Silver", Choices.Mode.HITS);
        d.hitsInput = 1;
        if (drain) {
            requests.loadPlayers(d, String.valueOf(TAMSIN));
            requests.quote(d);
            d.conditions = new Conditions(d.conditions.status(), d.conditions.awayMinutes(), true,
                    d.conditions.allowEarlyDischarge());
        }
        Contract c = place(d, TAMSIN);
        assertThat(c.status()).isEqualTo("ACTIVE");
        placedAgo(c, Duration.ofMinutes(30));
        return reload(c);
    }

    private Map<String, Object> onlyHit() {
        return rows("SELECT billed_amount, downgrade_reason, billed_tier_id FROM hit").get(0);
    }

    @Test
    void seededSilverTakesStrickenInPlaceOfThePerk() {
        TierRepository.Tier s = tierRepo.findActive().stream().filter(t -> t.name().equals("Silver")).findFirst().orElseThrow();
        assertThat(s.perkOrStricken()).isTrue();
        assertThat(s.requirements()).isEqualTo("10/10 merits + perk or Stricken");
        TierRepository.Tier g = tierRepo.findActive().stream().filter(t -> t.name().equals("Gold")).findFirst().orElseThrow();
        assertThat(g.perkOrStricken()).isFalse();
    }

    @Test
    void noPerkMercHoldsSilverOnlyWithStricken() {
        merc(SHADE, SHADE_D, "Shade", MEDX, false);
        assertThat(tiersHeld()).containsExactly("Bronze");
        mercRepo.setStricken(SHADE, true);
        assertThat(tiersHeld()).containsExactly("Silver"); // highest tier only; never Gold without the perk
    }

    @Test
    void silverHitWithStrickenIsBilledAtSilver() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        silver(false);
        torn.attack(MEDX, SHADE, TAMSIN, "Hospitalized", T20, T20.plusSeconds(30), true, null);
        pollAttacks();
        assertThat(onlyHit()).containsEntry("billed_amount", 2_400_000L).containsEntry("billed_tier_id", tierId("Silver"));
    }

    @Test
    void silverHitWithoutStrickenIsBilledAtBronzeWithTheReason() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        silver(false);
        torn.attack(MEDX, SHADE, TAMSIN, "Hospitalized", T20, T20.plusSeconds(30), false, null);
        pollAttacks();
        assertThat(onlyHit()).containsEntry("billed_amount", 1_000_000L)
                .containsEntry("billed_tier_id", tierId("Bronze"))
                .containsEntry("downgrade_reason", "no Stricken and no Hospitalization X");
    }

    @Test
    void drainHitWithoutStrickenIsStillBilledAtSilver() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        silver(true);
        torn.revivable(TAMSIN, true);
        watch();
        torn.attack(MEDX, SHADE, TAMSIN, "Hospitalized", T20, T20.plusSeconds(30), false, null);
        pollAttacks();
        assertThat(onlyHit()).containsEntry("billed_amount", 2_400_000L).containsEntry("billed_tier_id", tierId("Silver"));
    }

    @Test
    void claimWarnsWithoutAStrickenWeaponButNotOnADrain() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        Contract c = silver(false);
        torn.status(TAMSIN, "Hospital", Instant.now().plus(Duration.ofSeconds(90)), null);
        watch();
        torn.strickenEquipped(SHADE, false);
        ClaimService.Result r = claims.claim(SHADE_D, rowId(c, TAMSIN));
        assertThat(r.kind()).isEqualTo(ClaimService.Kind.CLAIMED);
        assertThat(r.warnings()).contains("🔴 **You don't have a Stricken weapon equipped**");
        assertThat(String.join("\n", r.warnings())).contains("Without Hospitalization X, Silver hits need Stricken");

        // With Stricken equipped: no warning
        torn.strickenEquipped(SHADE, true);
        jdbc.sql("DELETE FROM claim").update();
        assertThat(claims.claim(SHADE_D, rowId(c, TAMSIN)).warnings()).isEmpty();
    }

    @Test
    void silverBoardCarriesTheStrickenNote() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        silver(false);
        watch();
        BoardService.Board b = board("Silver");
        assertThat(BoardService.editData(b).toData().toString())
                .contains("No Hospitalization X in your faction? Use Stricken on Silver targets");
    }

    @Autowired com.familyx.mercbot.merc.MercCheckJob checkJob;
    @Autowired com.familyx.mercbot.merc.FactionPerkService perkService;

    @Test
    void hourlyCheckDropsThePerkWhenWarModeGoesOff() {
        jdbc.sql("UPDATE family_faction SET hosp_perk_ok = TRUE WHERE torn_faction_id = ?").param(MEDX).update();
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        assertThat(tiersHeld()).containsExactly("Gold");

        torn.upgrades(MEDX, "war", false, true);  // ranked war: war mode on
        checkJob.hourlyPerks();
        assertThat(perkService.has(MEDX)).isTrue();

        torn.upgrades(MEDX, "peace", false, true); // war mode off: the war branch no longer counts
        checkJob.hourlyPerks();
        assertThat(perkService.has(MEDX)).isFalse();
        assertThat(tiersHeld()).containsExactly("Silver"); // Silver via Stricken
    }

    @Test
    void boardRowsShowTheAttackType() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        silver(false);
        watch();
        assertThat(BoardService.editData(board("Silver")).toData().toString()).contains("\\n🏥 Hospitalize");

        jdbc.sql("UPDATE contract SET attack_type = 'MUG'").update();
        watch();
        assertThat(BoardService.editData(board("Silver")).toData().toString()).contains("\\n💰 **Mug**");
    }

    @Test
    void aStaleAttackLogCursorDoesNotStopHitsBeingRecorded() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        silver(false);
        // Cursor left weeks in the past (Capacity X, 13 Nov): reads start from the floor instead.
        long weeksAgo = Instant.now().minus(Duration.ofDays(25)).getEpochSecond();
        jdbc.sql("INSERT INTO settings (key, value) VALUES (?, to_jsonb(?::bigint)) "
                + "ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value").params("attacks.cursor." + MEDX, weeksAgo).update();
        jdbc.sql("UPDATE settings SET value = to_jsonb(?::bigint) WHERE key LIKE 'attacks.cursor.%'").param(weeksAgo).update();
        settingsRepo.clearCache();
        torn.attack(MEDX, SHADE, TAMSIN, "Hospitalized", T20, T20.plusSeconds(30), true, null);
        pollAttacks();
        assertThat(rows("SELECT id FROM hit")).hasSize(1);
        long cursor = jdbc.sql("SELECT value::text::bigint FROM settings WHERE key = ?").param("attacks.cursor." + MEDX)
                .query(Long.class).single();
        assertThat(cursor).isGreaterThan(Instant.now().minus(Duration.ofMinutes(10)).getEpochSecond());
    }

    @Test
    void anEmptyReadStillMovesTheCursorOn() {
        silver(false); // a live contract, so the logs are read at all
        long weeksAgo = Instant.now().minus(Duration.ofDays(25)).getEpochSecond();
        jdbc.sql("INSERT INTO settings (key, value) VALUES (?, to_jsonb(?::bigint)) "
                + "ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value").params("attacks.cursor." + MEDX, weeksAgo).update();
        settingsRepo.clearCache();
        pollAttacks();
        long cursor = jdbc.sql("SELECT value::text::bigint FROM settings WHERE key = ?").param("attacks.cursor." + MEDX)
                .query(Long.class).single();
        assertThat(cursor).isGreaterThan(Instant.now().minus(Duration.ofMinutes(10)).getEpochSecond());
    }
}
