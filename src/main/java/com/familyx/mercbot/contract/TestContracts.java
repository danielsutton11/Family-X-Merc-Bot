package com.familyx.mercbot.contract;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.board.BoardService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;

/**
 * Clears test contracts away (scope doc 11.1): each one 24 hours after it ends, or all of them at
 * once from Settings → Testing. Everything they made goes with them (targets, claims, hits, invoices,
 * thread). Test contracts never reached payouts, reputation or stats, so nothing else changes.
 */
@Component
public class TestContracts {

    private static final Logger log = LoggerFactory.getLogger(TestContracts.class);

    public static final Duration KEEP = Duration.ofHours(24);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectProvider<JDA> jda;
    private final ObjectProvider<BoardService> boards;
    private final AuditService audit;

    public TestContracts(JdbcClient jdbc, TransactionTemplate tx, ObjectProvider<JDA> jda,
                         ObjectProvider<BoardService> boards, AuditService audit) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.jda = jda;
        this.boards = boards;
        this.audit = audit;
    }

    private record Gone(long id, String ref, Long threadId) { }

    /** Test contracts that ended more than 24 hours ago. */
    @Scheduled(fixedDelay = 900_000, initialDelay = 240_000)
    public void sweep() {
        List<Gone> old = jdbc.sql("""
                        SELECT id, ref, thread_id FROM contract
                        WHERE is_test AND status IN ('COMPLETED', 'ENDED', 'CANCELLED', 'REJECTED', 'EXPIRED')
                          AND coalesce(ended_at, updated_at) < now() - make_interval(secs => ?)""")
                .param(KEEP.toSeconds()).query(this::gone).list();
        if (!old.isEmpty()) {
            delete(old);
            log.info("Cleared {} test contract(s) 24 hours after they ended", old.size());
        }
    }

    /** How many test contracts there are, running or not. */
    public int count() {
        return jdbc.sql("SELECT count(*) FROM contract WHERE is_test").query(Integer.class).single();
    }

    /** Deletes every test contract, running ones too. Returns how many went. */
    public int deleteAll(long by) {
        List<Gone> all = jdbc.sql("SELECT id, ref, thread_id FROM contract WHERE is_test").query(this::gone).list();
        if (all.isEmpty()) {
            return 0;
        }
        delete(all);
        audit.log(by, "test.delete_all", "contract", null, null,
                "Deleted " + all.size() + " test contract" + (all.size() == 1 ? "" : "s"));
        return all.size();
    }

    private void delete(List<Gone> gone) {
        Long[] ids = gone.stream().map(Gone::id).toArray(Long[]::new);
        tx.executeWithoutResult(s -> {
            for (String sql : DELETES) {
                jdbc.sql(sql).param("ids", ids).update();
            }
        });
        JDA api = jda.getIfAvailable();
        if (api != null) {
            for (Gone g : gone) {
                ThreadChannel t = g.threadId() == null ? null : api.getThreadChannelById(g.threadId());
                if (t != null) {
                    try {
                        t.delete().complete();
                    } catch (Exception e) {
                        log.info("Couldn't delete test contract {}'s thread: {}", g.ref(), e.getMessage());
                    }
                }
            }
        }
        BoardService b = boards.getIfAvailable();
        if (b != null) {
            Thread.ofVirtual().start(b::refresh);
        }
    }

    // Children first; tables that cascade from contract or contract_target go with them.
    private static final String TEST = "(SELECT unnest(CAST(:ids AS bigint[])))";
    private static final String TARGETS = "(SELECT id FROM contract_target WHERE contract_id IN " + TEST + ")";
    private static final String HITS = "(SELECT id FROM hit WHERE contract_target_id IN " + TARGETS + ")";
    private static final String CLAIMS = "(SELECT id FROM claim WHERE contract_target_id IN " + TARGETS + ")";
    private static final String INVOICES = "(SELECT id FROM invoice WHERE contract_id IN " + TEST + ")";
    private static final List<String> DELETES = List.of(
            "DELETE FROM claim_noshow WHERE claim_id IN " + CLAIMS,
            "DELETE FROM hit_share WHERE hit_id IN " + HITS,
            "DELETE FROM hit WHERE contract_target_id IN " + TARGETS,
            "DELETE FROM reputation_event WHERE contract_id IN " + TEST + " OR invoice_id IN " + INVOICES,
            "UPDATE faction_news_seen SET invoice_id = NULL WHERE invoice_id IN " + INVOICES,
            "UPDATE hit SET invoice_id = NULL WHERE invoice_id IN " + INVOICES,
            "UPDATE hit SET listed_invoice_id = NULL WHERE listed_invoice_id IN " + INVOICES,
            "DELETE FROM invoice WHERE contract_id IN " + TEST,
            "UPDATE settlement SET contract_id = NULL WHERE contract_id IN " + TEST,
            "DELETE FROM inbox_message WHERE contract_id IN " + TEST,
            "DELETE FROM contract_target WHERE contract_id IN " + TEST,
            "DELETE FROM contract WHERE id IN " + TEST);

    private Gone gone(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        long t = rs.getLong("thread_id");
        return new Gone(rs.getLong("id"), rs.getString("ref"), rs.wasNull() ? null : t);
    }
}
