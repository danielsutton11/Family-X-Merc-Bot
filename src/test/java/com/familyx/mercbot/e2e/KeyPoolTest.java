package com.familyx.mercbot.e2e;

import com.familyx.mercbot.torn.TornApiException;
import com.familyx.mercbot.torn.TornKeyPool;
import com.familyx.mercbot.torn.TornKeyPool.Scope;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** How the key pool treats Torn's key-specific and passing errors. */
class KeyPoolTest extends E2eTest {

    static final long MEDX_LEADER = 3_000_000 + MEDX;
    static final long MEDX_LEADER_2 = 3_100_000 + MEDX;
    static final Map<String, String> NEWS = Map.of("cat", "depositFunds", "limit", "1");

    private boolean healthy(long owner) {
        return one("SELECT healthy FROM api_key WHERE owner_torn_id = ?", Boolean.class, owner);
    }

    @Test
    void aKeyInJailIsRestedNotRetiredAndAnotherKeyIsUsed() throws Exception {
        addKey(MEDX_LEADER_2, 8_100_000 + MEDX, MEDX, "LEADER");
        keyPool.invalidate();
        torn.ownerErrors.put(MEDX_LEADER, TornApiException.OWNER_IN_JAIL);

        for (int i = 0; i < 5; i++) {
            keyPool.call(Scope.faction(MEDX), "/faction/news", NEWS); // every call gets through
        }
        assertThat(healthy(MEDX_LEADER)).as("jail is temporary: the key isn't marked broken").isTrue();
        // Rested after its first failure, so of 5 calls at most one went to the jailed key.
        assertThat(torn.calls.stream().filter("/faction/news"::equals).count()).isLessThanOrEqualTo(6);
    }

    @Test
    void withOnlyARestingKeyTheCallFailsButTheKeyStaysHealthy() {
        torn.ownerErrors.put(MEDX_LEADER, TornApiException.DAILY_LIMIT);
        assertThatThrownBy(() -> keyPool.call(Scope.faction(MEDX), "/faction/news", NEWS))
                .isInstanceOf(TornKeyPool.PoolExhaustedException.class);
        assertThat(healthy(MEDX_LEADER)).isTrue();
    }

    @Test
    void aBackendErrorIsRetriedAndTornWideErrorsAreNot() throws Exception {
        torn.ownerErrors.put(MEDX_LEADER, TornApiException.BACKEND_ERROR);
        int before = torn.calls.size();
        assertThatThrownBy(() -> keyPool.call(Scope.faction(MEDX), "/faction/news", NEWS))
                .isInstanceOf(TornApiException.class);
        assertThat(torn.calls.size() - before).as("tried 3 times").isEqualTo(3);
        assertThat(healthy(MEDX_LEADER)).isTrue();

        torn.ownerErrors.put(MEDX_LEADER, 9); // API disabled: no other key will help
        before = torn.calls.size();
        assertThatThrownBy(() -> keyPool.call(Scope.faction(MEDX), "/faction/news", NEWS))
                .isInstanceOf(TornApiException.class);
        assertThat(torn.calls.size() - before).as("tried once").isEqualTo(1);
    }
}
