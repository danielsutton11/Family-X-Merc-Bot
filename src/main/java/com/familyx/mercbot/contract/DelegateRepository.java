package com.familyx.mercbot.contract;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/** Who besides the requester can control a contract (members of the requester's faction). */
@Repository
public class DelegateRepository {

    public record Delegate(long discordId, long tornId, String name) { }

    private final JdbcClient jdbc;

    public DelegateRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Delegate> forContract(long contractId) {
        return jdbc.sql("SELECT discord_id, torn_id, name FROM contract_delegate WHERE contract_id = ? ORDER BY lower(coalesce(name, ''))")
                .param(contractId)
                .query((rs, n) -> new Delegate(rs.getLong("discord_id"), rs.getLong("torn_id"), rs.getString("name")))
                .list();
    }

    public boolean isDelegate(long contractId, long discordId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM contract_delegate WHERE contract_id = ? AND discord_id = ?)")
                .params(contractId, discordId).query(Boolean.class).single();
    }

    /** Replaces a contract's delegates with these. */
    @Transactional
    public void replace(long contractId, Collection<Delegate> delegates, long by) {
        jdbc.sql("DELETE FROM contract_delegate WHERE contract_id = ?").param(contractId).update();
        for (Delegate d : delegates) {
            jdbc.sql("INSERT INTO contract_delegate (contract_id, discord_id, torn_id, name, added_by) VALUES (?, ?, ?, ?, ?)")
                    .params(contractId, d.discordId(), d.tornId(), d.name(), by).update();
        }
    }
}
