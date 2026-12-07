package com.familyx.mercbot.e2e;

import com.familyx.mercbot.keys.ApiKeyRepository;
import com.familyx.mercbot.keys.KeyHealthJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Keys → Re-check keys: the same check as the daily key health job, run now. */
class KeysRecheckTest extends E2eTest {

    @Autowired KeyHealthJob health;
    @Autowired ApiKeyRepository keyRepo;

    private List<ApiKeyRepository.StoredKey> leaderKeys(long faction) {
        return keyRepo.findAll().stream()
                .filter(k -> k.kind() == ApiKeyRepository.Kind.LEADER && Long.valueOf(faction).equals(k.factionId()))
                .toList();
    }

    @Test
    void recheckRestoresAKeyThatWorksAgain() {
        jdbc.sql("UPDATE api_key SET healthy = FALSE, unhealthy_reason = 'Incorrect key' WHERE faction_id = ? AND kind = 'LEADER'")
                .param(MEDX).update();
        assertThat(leaderKeys(MEDX)).allMatch(k -> !k.healthy());

        KeyHealthJob.Recheck r = health.recheck(leaderKeys(MEDX));

        assertThat(r.checked()).isEqualTo(leaderKeys(MEDX).size());
        assertThat(r.failing()).isEmpty();
        assertThat(leaderKeys(MEDX)).allMatch(ApiKeyRepository.StoredKey::healthy);
    }

    @Test
    void recheckWordingNamesTheKeysStillFailing() {
        assertThat(com.familyx.mercbot.discord.handlers.KeysHandler.rechecked(new KeyHealthJob.Recheck(3, List.of())))
                .isEqualTo("🔄 Re-checked 3 keys: 3 working ✅");
        assertThat(com.familyx.mercbot.discord.handlers.KeysHandler.rechecked(new KeyHealthJob.Recheck(1, List.of())))
                .isEqualTo("🔄 Re-checked 1 key: working ✅");
        assertThat(com.familyx.mercbot.discord.handlers.KeysHandler.rechecked(
                new KeyHealthJob.Recheck(3, List.of("<@42>: Incorrect key"))))
                .isEqualTo("🔄 Re-checked 3 keys: 2 working ✅ · 1 still failing ❌\n-# <@42>: Incorrect key");
    }
}
