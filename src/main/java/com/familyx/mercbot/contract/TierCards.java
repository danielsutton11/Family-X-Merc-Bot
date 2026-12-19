package com.familyx.mercbot.contract;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Each tier's "Active contracts" thread, and the card each contract has in it. */
@Repository
public class TierCards {

    private final JdbcClient jdbc;

    public TierCards(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Long> thread(int tierId) {
        return jdbc.sql("SELECT contracts_thread_id FROM tier WHERE id = ?").param(tierId)
                .query((rs, n) -> (Long) rs.getObject(1)).optional().flatMap(Optional::ofNullable);
    }

    public void setThread(int tierId, Long threadId) {
        jdbc.sql("UPDATE tier SET contracts_thread_id = ? WHERE id = ?").params(threadId, tierId).update();
    }

    /** Contract id → card message id, for the cards in this tier's thread. */
    public Map<Long, Long> cards(int tierId) {
        Map<Long, Long> out = new LinkedHashMap<>();
        jdbc.sql("SELECT contract_id, message_id FROM contract_tier_card WHERE tier_id = ? ORDER BY message_id")
                .param(tierId).query(rs -> {
                    out.put(rs.getLong(1), rs.getLong(2));
                });
        return out;
    }

    public Optional<Long> card(long contractId) {
        return jdbc.sql("SELECT message_id FROM contract_tier_card WHERE contract_id = ?").param(contractId)
                .query(Long.class).optional();
    }

    public void setCard(long contractId, int tierId, Long messageId) {
        if (messageId == null) {
            jdbc.sql("DELETE FROM contract_tier_card WHERE contract_id = ?").param(contractId).update();
            return;
        }
        jdbc.sql("""
                        INSERT INTO contract_tier_card (contract_id, tier_id, message_id) VALUES (?, ?, ?)
                        ON CONFLICT (contract_id) DO UPDATE SET tier_id = EXCLUDED.tier_id, message_id = EXCLUDED.message_id""")
                .params(contractId, tierId, messageId).update();
    }

    /** Forgets one card, only if it's still recorded for that tier. */
    public void forgetCard(long contractId, int tierId) {
        jdbc.sql("DELETE FROM contract_tier_card WHERE contract_id = ? AND tier_id = ?").params(contractId, tierId).update();
    }

    /** All of a tier's cards are gone (thread replaced). */
    public void forgetTier(int tierId) {
        jdbc.sql("DELETE FROM contract_tier_card WHERE tier_id = ?").param(tierId).update();
    }
}
