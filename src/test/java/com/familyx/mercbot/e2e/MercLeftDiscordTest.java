package com.familyx.mercbot.e2e;

import com.familyx.mercbot.merc.MercDepartures;
import com.familyx.mercbot.merc.MercRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** A signed-up merc who leaves the Discord is taken out of service. */
class MercLeftDiscordTest extends E2eTest {

    static final long SHADE = 2100002, SHADE_D = 7100002;

    @Autowired MercDepartures departures;
    @Autowired MercRepository mercRepo;
    @Autowired com.familyx.mercbot.keys.ApiKeyRepository keyRepo;

    @Test
    void mercLeavingTheDiscordIsTakenOutOfService() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        addKey(SHADE, SHADE_D, MEDX, "MERC");
        assertThat(count("SELECT count(*) FROM api_key WHERE owner_discord_id = " + SHADE_D)).isEqualTo(1);

        assertThat(departures.leftDiscord(SHADE_D)).isTrue();

        assertThat(mercRepo.findByTorn(SHADE).orElseThrow().active()).isFalse();
        assertThat(count("SELECT count(*) FROM api_key WHERE owner_discord_id = " + SHADE_D)).isZero();
        // Leaving twice (e.g. the daily check after the event) does nothing more
        assertThat(departures.leftDiscord(SHADE_D)).isFalse();
    }

    @Test
    void someoneWhoIsntAMercIsIgnored() {
        assertThat(departures.leftDiscord(123456789L)).isFalse();
    }

    static final long MEDX_LEADER_D = 8_000_000 + MEDX;

    @Test
    void leaderLeavingTheDiscordLosesTheirLeaderKeys() {
        assertThat(count("SELECT count(*) FROM api_key WHERE kind = 'LEADER' AND owner_discord_id = " + MEDX_LEADER_D)).isEqualTo(1);
        assertThat(departures.leftDiscord(MEDX_LEADER_D, "medleader")).isTrue();
        assertThat(count("SELECT count(*) FROM api_key WHERE kind = 'LEADER' AND owner_discord_id = " + MEDX_LEADER_D)).isZero();
    }

    @Test
    void aMercKeyBrokenForAWeekTakesTheMercOutOfService() {
        merc(SHADE, SHADE_D, "Shade", MEDX, true);
        addKey(SHADE, SHADE_D, MEDX, "MERC");
        jdbc.sql("UPDATE api_key SET healthy = FALSE, unhealthy_reason = 'Key owner is inactive', "
                + "unhealthy_since = now() - interval '8 days' WHERE owner_discord_id = ?").param(SHADE_D).update();

        assertThat(departures.removeLongBrokenKeys()).isEqualTo(1);

        assertThat(mercRepo.findByTorn(SHADE).orElseThrow().active()).isFalse();
        assertThat(count("SELECT count(*) FROM api_key WHERE owner_discord_id = " + SHADE_D)).isZero();
        assertThat(dms.to(SHADE_D, "hasn't worked for 7 days")).hasSize(1);
    }

    @Test
    void leaderKeysAreRemovedOnlyAfterAWeekBroken() {
        jdbc.sql("UPDATE api_key SET healthy = FALSE, unhealthy_reason = 'Incorrect key', "
                + "unhealthy_since = now() - interval '3 days' WHERE owner_discord_id = ?").param(MEDX_LEADER_D).update();
        assertThat(departures.removeLongBrokenKeys()).isZero();
        assertThat(count("SELECT count(*) FROM api_key WHERE owner_discord_id = " + MEDX_LEADER_D)).isEqualTo(1);

        jdbc.sql("UPDATE api_key SET unhealthy_since = now() - interval '8 days' WHERE owner_discord_id = ?")
                .param(MEDX_LEADER_D).update();
        assertThat(departures.removeLongBrokenKeys()).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM api_key WHERE owner_discord_id = " + MEDX_LEADER_D)).isZero();
    }

    @Test
    void aKeyThatWorksAgainIsNoLongerCountedAsBroken() {
        long id = jdbc.sql("SELECT id FROM api_key WHERE owner_discord_id = ?").param(MEDX_LEADER_D).query(Long.class).single();
        keyRepo.markUnhealthy(id, "Incorrect key");
        jdbc.sql("UPDATE api_key SET unhealthy_since = now() - interval '8 days' WHERE id = ?").param(id).update();
        keyRepo.markHealthy(id);
        assertThat(departures.removeLongBrokenKeys()).isZero();
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }
}
