package com.familyx.mercbot.e2e;

import com.familyx.mercbot.merc.MercService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** Sign-up: members of a faction short of leader keys can't join; with enough keys they can. */
class MercSignUpTest extends E2eTest {

    static final long NEW = 2100009, NEW_D = 7100009;
    static final String KEY = "ABCDEFGHIJKLMNOP";

    @Autowired MercService mercService;

    private MercService.CheckResult join() {
        torn.player(NEW, "Newbie", MEDX, NEW_D);
        torn.keyOwners.put(KEY, NEW);
        return mercService.join(KEY, NEW_D);
    }

    @Test
    void factionWithOneHealthyKeyBlocksSignUp() {
        // Med X has just the one leader key the test world gives each faction: below the minimum of 2.
        MercService.CheckResult r = join();
        assertThat(r.ok()).isFalse();
        assertThat(String.join("\n", r.lines())).contains("❌  Med X has 1 healthy leader key (needs 2)");
        assertThat(r.fix()).contains("Med X needs at least 2 healthy leader keys").contains("Leader panel → Keys");
        assertThat(count("SELECT count(*) FROM merc WHERE torn_id = ?", NEW)).isZero();
    }

    @Test
    void factionWithEnoughKeysCanSignUp() {
        addKey(3_200_000 + MEDX, 8_200_000 + MEDX, MEDX, "LEADER");
        MercService.CheckResult r = join();
        assertThat(r.ok()).as(r.fix()).isTrue();
        assertThat(String.join("\n", r.lines())).contains("✅  Med X has 2 healthy leader keys");
        assertThat(count("SELECT count(*) FROM merc WHERE torn_id = ? AND status = 'ACTIVE'", NEW)).isEqualTo(1);
    }

    @Test
    void existingMercCanStillReplaceTheirKeyWhenKeysDrop() {
        addKey(3_200_000 + MEDX, 8_200_000 + MEDX, MEDX, "LEADER");
        assertThat(join().ok()).isTrue();
        jdbc.sql("UPDATE api_key SET healthy = FALSE WHERE owner_torn_id = ?").param(3_200_000 + MEDX).update();
        keyPool.invalidate();
        torn.keyOwners.put("QRSTUVWXYZ123456", NEW);
        MercService.CheckResult r = mercService.join("QRSTUVWXYZ123456", NEW_D);
        assertThat(r.ok()).as(r.fix()).isTrue();
        assertThat(String.join("\n", r.lines())).contains("➖  Med X has 1 healthy leader key (needs 2)");
    }
}
