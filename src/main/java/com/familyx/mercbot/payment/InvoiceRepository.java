package com.familyx.mercbot.payment;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Invoices, the hits on them, and deposits read from faction news (scope doc 4.6, 10.5, 10.6). */
@Repository
public class InvoiceRepository {

    public record Invoice(long id, long contractId, String kind, long total, long discountTotal, long amountPaid,
                          String status, Long payeeTornId, String payeeName, Instant dueAt, Instant remindedAt,
                          Long overdueCardId, Instant createdAt, Instant paidAt) {
        public long due() {
            return Math.max(0, total - amountPaid);
        }
    }

    /** One line of an invoice. */
    public record Line(Instant started, String target, long targetId, String tier, String downgrade, Integer hospSeconds,
                       String merc, long billed, String attackCode) { }

    /** A deposit seen in faction news. */
    public record Deposit(String newsId, Instant at, long actorId, String actorName, long accountId, long amount) { }

    private final JdbcClient jdbc;

    public InvoiceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void setPayee(long invoiceId, Long payeeTornId, String payeeName) {
        jdbc.sql("UPDATE invoice SET payee_torn_id = ?, payee_name = ? WHERE id = ?")
                .params(payeeTornId, payeeName, invoiceId).update();
    }

    /** Accepted hits on a contract that aren't on an invoice yet. */
    public List<Long> uninvoicedHits(long contractId) {
        return jdbc.sql("""
                        SELECT h.id FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        WHERE ct.contract_id = ? AND h.accepted AND h.invoice_id IS NULL""")
                .param(contractId).query(Long.class).list();
    }

    public long sumBilled(List<Long> hitIds) {
        return jdbc.sql("SELECT coalesce(sum(billed_amount), 0) FROM hit WHERE id = ANY(?)")
                .param(hitIds.toArray(new Long[0])).query(Long.class).single();
    }

    /** What the discount took off: list price minus billed, for hits billed at the contract's own tier. */
    public long discountOn(List<Long> hitIds, long contractId) {
        return jdbc.sql("""
                        SELECT coalesce(sum(coalesce(h.discount_amount,
                                   CASE WHEN h.billed_tier_id = c.tier_id THEN c.unit_price - h.billed_amount ELSE 0 END)), 0)
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        JOIN contract c ON c.id = ct.contract_id
                        WHERE h.id = ANY(?) AND c.id = ?""")
                .params(hitIds.toArray(new Long[0]), contractId).query(Long.class).single();
    }

    /** Creates the invoice and ties its hits to it in one go, so no hit is left half-invoiced. */
    @Transactional
    public long create(long contractId, String kind, long total, long discount, Long payeeId, String payeeName,
                       Instant dueAt, Instant periodStart, Instant periodEnd, List<Long> hitIds) {
        long id = jdbc.sql("""
                        INSERT INTO invoice (contract_id, kind, period_start, period_end, total, discount_total,
                                             payee_torn_id, payee_name, due_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""")
                .params(contractId, kind, ts(periodStart), ts(periodEnd), total, discount, payeeId, payeeName, ts(dueAt))
                .query(Long.class).single();
        jdbc.sql("UPDATE hit SET invoice_id = ? WHERE id = ANY(?)").params(id, hitIds.toArray(new Long[0])).update();
        // Own-faction hits since the last invoice go on this one's list (never billed).
        jdbc.sql("""
                        UPDATE hit h SET listed_invoice_id = ? FROM contract_target ct
                        WHERE ct.id = h.contract_target_id AND ct.contract_id = ? AND NOT h.accepted
                          AND h.reject_reason = ? AND h.listed_invoice_id IS NULL""")
                .params(id, contractId, com.familyx.mercbot.hit.HitRules.OWN_FACTION).update();
        return id;
    }

    /** A final invoice with nothing paid on it: a restart takes it back. */
    public static boolean clearable(Invoice i) {
        return "FINAL".equals(i.kind()) && "OPEN".equals(i.status()) && i.amountPaid() == 0;
    }

    public record PostedMessage(long channelId, long messageId, boolean dm) { }

    /** What a restart took back: the invoices' total, their messages and their cards in #merc-management. */
    public record Cleared(long contractId, long total, List<PostedMessage> messages, List<Long> cards) { }

    /**
     * Puts a finished contract back to ACTIVE and deletes its unpaid final invoices, in one go: their hits
     * are uninvoiced again. The time it was ended is kept as a pause, so attacks made then still don't
     * count. Empty, with nothing changed, if it isn't finished any more.
     */
    @Transactional
    public Optional<Cleared> restart(long contractId, Instant end, Integer hits) {
        int changed = jdbc.sql("""
                        WITH was AS (SELECT id, ended_at FROM contract WHERE id = ? AND status IN ('COMPLETED', 'ENDED') FOR UPDATE),
                             gap AS (INSERT INTO contract_pause (contract_id, paused_at, resumed_at)
                                     SELECT id, ended_at, now() FROM was WHERE ended_at IS NOT NULL)
                        UPDATE contract c SET status = 'ACTIVE', ended_at = NULL, final_pending = FALSE, thread_closing_at = NULL,
                               started_announced = FALSE, end_warned_for = NULL, end_set_at = now(), updated_at = now(),
                               ends_at = CASE WHEN c.mode = 'DURATION' THEN ?::timestamptz ELSE c.ends_at END,
                               hits_per_target = coalesce(?::int, c.hits_per_target)
                        FROM was WHERE c.id = was.id""")
                .params(contractId, ts(end), hits).update();
        if (changed == 0) {
            return Optional.empty();
        }
        if (hits != null) {
            jdbc.sql("UPDATE contract_target SET hits_required = ? WHERE contract_id = ?").params(hits, contractId).update();
        }
        // Locked, so a payment being recorded right now either lands first (and the invoice stays) or finds it gone.
        List<Invoice> gone = jdbc.sql("SELECT * FROM invoice WHERE contract_id = ? ORDER BY id FOR UPDATE").param(contractId)
                .query(this::map).list().stream().filter(InvoiceRepository::clearable).toList();
        if (gone.isEmpty()) {
            return Optional.of(new Cleared(contractId, 0, List.of(), List.of()));
        }
        Long[] ids = gone.stream().map(Invoice::id).toArray(Long[]::new);
        List<PostedMessage> messages = jdbc.sql("SELECT channel_id, message_id, dm FROM invoice_message WHERE invoice_id = ANY(?)")
                .param(ids).query((rs, n) -> new PostedMessage(rs.getLong(1), rs.getLong(2), rs.getBoolean(3))).list();
        List<Long> cards = new java.util.ArrayList<>();
        gone.forEach(i -> {
            if (i.overdueCardId() != null) {
                cards.add(i.overdueCardId());
            }
            undeliveredCard(i.id()).ifPresent(cards::add);
        });
        for (String sql : List.of("UPDATE hit SET invoice_id = NULL WHERE invoice_id = ANY(?)",
                "UPDATE hit SET listed_invoice_id = NULL WHERE listed_invoice_id = ANY(?)",
                "UPDATE faction_news_seen SET invoice_id = NULL WHERE invoice_id = ANY(?)",
                "UPDATE reputation_event SET invoice_id = NULL WHERE invoice_id = ANY(?)",
                "DELETE FROM invoice WHERE id = ANY(?)")) { // its tracked messages go with it
            jdbc.sql(sql).param(ids).update();
        }
        return Optional.of(new Cleared(contractId, gone.stream().mapToLong(Invoice::total).sum(), messages, cards));
    }

    public Optional<Invoice> find(long id) {
        return jdbc.sql("SELECT * FROM invoice WHERE id = ?").param(id).query(this::map).optional();
    }

    public List<Invoice> forContract(long contractId) {
        return jdbc.sql("SELECT * FROM invoice WHERE contract_id = ? ORDER BY created_at").param(contractId)
                .query(this::map).list();
    }

    /** Test contracts' invoices (scope doc 11.1) are never matched, chased, reminded or listed for leaders. */
    /** Open invoices whose amount still due is exactly this, oldest first. */
    public List<Invoice> openWithDue(long amount) {
        return jdbc.sql("""
                        SELECT * FROM invoice WHERE status IN ('OPEN', 'PARTIAL') AND contract_id NOT IN (SELECT id FROM contract WHERE is_test) AND total - amount_paid = ?
                        ORDER BY created_at""")
                .param(amount).query(this::map).list();
    }

    /** Every open or part-paid invoice, oldest first (for matching a deposit by hand). */
    public List<Invoice> open(int limit) {
        return jdbc.sql("SELECT * FROM invoice WHERE status IN ('OPEN', 'PARTIAL') AND contract_id NOT IN (SELECT id FROM contract WHERE is_test) ORDER BY created_at LIMIT ?")
                .param(limit).query(this::map).list();
    }

    /**
     * Open or part-paid invoices nearest to a deposit's amount: those it could be a part payment of
     * (due at least the amount) first, then by how close the amount due is, then oldest first.
     */
    public List<Invoice> openNearest(long amount, int limit) {
        return jdbc.sql("""
                        SELECT * FROM invoice WHERE status IN ('OPEN', 'PARTIAL') AND contract_id NOT IN (SELECT id FROM contract WHERE is_test)
                        ORDER BY (total - amount_paid) >= ? DESC, abs((total - amount_paid) - ?), created_at
                        LIMIT ?""")
                .params(amount, amount, limit).query(this::map).list();
    }

    public int openCount() {
        return jdbc.sql("SELECT count(*) FROM invoice WHERE status IN ('OPEN', 'PARTIAL') AND contract_id NOT IN (SELECT id FROM contract WHERE is_test)").query(Integer.class).single();
    }

    /** Leader panel → Invoices & payouts lists (phase 4c). */
    public enum LeaderList {
        OPEN("Open invoices", "status IN ('OPEN', 'PARTIAL') ORDER BY due_at"),
        OVERDUE("Overdue", "status IN ('OPEN', 'PARTIAL') AND due_at < now() ORDER BY due_at"),
        PAID("Paid (30 days)", "status = 'PAID' AND paid_at > now() - interval '30 days' ORDER BY paid_at DESC"),
        ALL("All", "TRUE ORDER BY created_at DESC");

        public final String label;
        final String where;

        LeaderList(String label, String where) {
            this.label = label;
            this.where = where;
        }
    }

    public List<Invoice> forLeaders(LeaderList list, int limit) {
        return jdbc.sql("SELECT * FROM invoice WHERE contract_id NOT IN (SELECT id FROM contract WHERE is_test) AND " + list.where + " LIMIT ?").param(limit).query(this::map).list();
    }

    /** What requesters still owe on open and part-paid invoices, and how many there are. */
    public record Unpaid(long due, int count) { }

    public Unpaid unpaid() {
        return jdbc.sql("""
                        SELECT coalesce(sum(total - amount_paid), 0), count(*) FROM invoice
                        WHERE status IN ('OPEN', 'PARTIAL') AND contract_id NOT IN (SELECT id FROM contract WHERE is_test)""")
                .query((rs, n) -> new Unpaid(rs.getLong(1), rs.getInt(2))).single();
    }

    public List<Invoice> overdueUnreminded() {
        return jdbc.sql("""
                        SELECT * FROM invoice WHERE status IN ('OPEN', 'PARTIAL') AND contract_id NOT IN (SELECT id FROM contract WHERE is_test) AND due_at < now()
                          AND reminded_at IS NULL""")
                .query(this::map).list();
    }

    public void reminded(long id, Long cardId) {
        jdbc.sql("UPDATE invoice SET reminded_at = now(), overdue_card_id = coalesce(?, overdue_card_id) WHERE id = ?")
                .params(cardId, id).update();
    }

    // ---- "invoice not delivered" card in the leaders channel

    public Optional<Long> undeliveredCard(long id) {
        return jdbc.sql("SELECT undelivered_card_id FROM invoice WHERE id = ? AND undelivered_card_id IS NOT NULL")
                .param(id).query(Long.class).optional();
    }

    public void setUndeliveredCard(long id, Long cardId, Instant deleteAt) {
        jdbc.sql("UPDATE invoice SET undelivered_card_id = ?, undelivered_card_delete_at = ? WHERE id = ?")
                .params(cardId, deleteAt == null ? null : java.sql.Timestamp.from(deleteAt), id).update();
    }

    public record CardDue(long invoiceId, long cardId) { }

    /** Cards whose time is up: delivered on retry an hour ago, or a week old. */
    public List<CardDue> undeliveredCardsDue() {
        return jdbc.sql("""
                        SELECT id, undelivered_card_id FROM invoice
                        WHERE undelivered_card_id IS NOT NULL AND undelivered_card_delete_at <= now()""")
                .query((rs, n) -> new CardDue(rs.getLong(1), rs.getLong(2))).list();
    }

    /**
     * Adds a payment and returns the invoice as it now stands. Empty, with nothing changed, when the
     * invoice is already paid in full or this news entry has already been counted against it, so a
     * double-click or two leaders pressing at once can never count the same money twice.
     */
    public Optional<Invoice> pay(long id, long amount, String newsId, long by) {
        int n = jdbc.sql("""
                        UPDATE invoice SET amount_paid = amount_paid + ?,
                               status = CASE WHEN amount_paid + ? >= total THEN 'PAID' ELSE 'PARTIAL' END,
                               paid_at = CASE WHEN amount_paid + ? >= total THEN now() ELSE paid_at END,
                               paid_marked_by = ?,
                               matched_news_ids = CASE WHEN ?::text IS NULL THEN matched_news_ids
                                                       ELSE array_append(matched_news_ids, ?::text) END
                        WHERE id = ? AND status <> 'PAID'
                          AND (?::text IS NULL OR NOT (?::text = ANY (matched_news_ids)))""")
                .params(amount, amount, amount, by, newsId, newsId, id, newsId, newsId).update();
        return n == 1 ? find(id) : Optional.empty();
    }

    /** Shares on this invoice's hits: Pending → Owed. Returns merc id → amount now owed. */
    public java.util.Map<Long, Long> sharesOwed(long invoiceId) {
        java.util.Map<Long, Long> out = new java.util.HashMap<>();
        jdbc.sql("""
                        UPDATE hit_share s SET state = 'OWED', owed_at = now(), updated_at = now()
                        FROM hit h WHERE h.id = s.hit_id AND h.invoice_id = ? AND s.state = 'PENDING'
                        RETURNING s.merc_id, s.amount""")
                .param(invoiceId)
                .query((ResultSet rs, int n) -> out.merge(rs.getLong(1), rs.getLong(2), Long::sum)).list();
        return out;
    }

    public int hitsOn(long invoiceId, long mercId) {
        return jdbc.sql("""
                        SELECT count(DISTINCT s.hit_id) FROM hit_share s JOIN hit h ON h.id = s.hit_id
                        WHERE h.invoice_id = ? AND s.merc_id = ?""")
                .params(invoiceId, mercId).query(Integer.class).single();
    }

    public List<Line> lines(long invoiceId) {
        return jdbc.sql("""
                        SELECT h.started, coalesce(ct.target_name, ct.target_torn_id::text) AS target, ct.target_torn_id,
                               t.name AS tier, h.downgrade_reason, h.hosp_seconds,
                               coalesce(m.name, h.attacker_id::text) AS merc, h.billed_amount, h.attack_code
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        LEFT JOIN tier t ON t.id = h.billed_tier_id
                        LEFT JOIN merc m ON m.torn_id = h.attacker_id
                        WHERE h.invoice_id = ? ORDER BY h.started""")
                .param(invoiceId)
                .query((rs, n) -> new Line(instant(rs, "started"), rs.getString("target"), rs.getLong("target_torn_id"),
                        rs.getString("tier"), rs.getString("downgrade_reason"), integer(rs, "hosp_seconds"),
                        rs.getString("merc"), rs.getLong("billed_amount"), rs.getString("attack_code")))
                .list();
    }

    /** Hits by mercs in the target faction listed on this invoice: not billed, for settling inside the faction. */
    public List<Line> ownFactionLines(long invoiceId) {
        return jdbc.sql("""
                        SELECT h.started, coalesce(ct.target_name, ct.target_torn_id::text) AS target, ct.target_torn_id,
                               h.hosp_seconds, coalesce(m.name, h.attacker_id::text) AS merc, h.attack_code
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        LEFT JOIN merc m ON m.torn_id = h.attacker_id
                        WHERE h.listed_invoice_id = ? ORDER BY h.started""")
                .param(invoiceId)
                .query((rs, n) -> new Line(instant(rs, "started"), rs.getString("target"), rs.getLong("target_torn_id"),
                        null, null, integer(rs, "hosp_seconds"), rs.getString("merc"), 0, rs.getString("attack_code")))
                .list();
    }

    /** Running contracts with no end that have accepted, uninvoiced hits started before {@code before}. */
    public List<Long> openEndedWithUninvoiced(Instant before) {
        return jdbc.sql("""
                        SELECT DISTINCT c.id FROM contract c JOIN contract_target ct ON ct.contract_id = c.id
                        JOIN hit h ON h.contract_target_id = ct.id
                        WHERE c.status IN ('ACTIVE', 'PAUSED') AND c.ends_at IS NULL
                          AND h.accepted AND h.invoice_id IS NULL AND h.started < ?
                          AND NOT EXISTS (SELECT 1 FROM hit_share s WHERE s.hit_id = h.id AND s.state = 'DIRECT')""")
                .param(ts(before)).query(Long.class).list();
    }

    // ------------------------------------------------------------------ deposits

    /** Records a news entry; false if it was already seen. */
    public boolean remember(long factionId, Deposit d, String direction, Long balanceBefore, Long balanceAfter) {
        return jdbc.sql("""
                        INSERT INTO faction_news_seen (news_id, faction_id, at, actor_id, direction, account_id, amount,
                                                       balance_before, balance_after)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (news_id) DO NOTHING""")
                .params(d.newsId(), factionId, ts(d.at()), d.actorId(), direction, d.accountId(), d.amount(),
                        balanceBefore, balanceAfter)
                .update() == 1;
    }

    public void linkDeposit(String newsId, Long invoiceId, Long cardId) {
        jdbc.sql("UPDATE faction_news_seen SET invoice_id = ?, card_message_id = ? WHERE news_id = ?")
                .params(invoiceId, cardId, newsId).update();
    }

    /**
     * Settles what became of a deposit (CONFIRMED or SET_ASIDE), and for a confirmation which invoice
     * it went to. Only the first caller wins: false if someone else has already handled it.
     */
    public boolean claimDeposit(String newsId, String outcome, Long invoiceId) {
        return jdbc.sql("""
                        UPDATE faction_news_seen SET outcome = ?, invoice_id = coalesce(?, invoice_id)
                        WHERE news_id = ? AND outcome IS NULL""")
                .params(outcome, invoiceId, newsId).update() == 1;
    }

    public record SeenDeposit(String newsId, Long invoiceId, long amount, String outcome, Long cardId) { }

    public Optional<SeenDeposit> deposit(String newsId) {
        return jdbc.sql("SELECT news_id, invoice_id, amount, outcome, card_message_id FROM faction_news_seen WHERE news_id = ?")
                .param(newsId)
                .query((rs, n) -> new SeenDeposit(rs.getString(1), longOrNull(rs, 2), rs.getLong(3), rs.getString(4),
                        longOrNull(rs, 5)))
                .optional();
    }

    // ------------------------------------------------------------------ helpers

    private Invoice map(ResultSet rs, int n) throws SQLException {
        return new Invoice(rs.getLong("id"), rs.getLong("contract_id"), rs.getString("kind"), rs.getLong("total"),
                rs.getLong("discount_total"), rs.getLong("amount_paid"), rs.getString("status"),
                longOrNull(rs, "payee_torn_id"), rs.getString("payee_name"), instant(rs, "due_at"),
                instant(rs, "reminded_at"), longOrNull(rs, "overdue_card_id"), instant(rs, "created_at"),
                instant(rs, "paid_at"));
    }

    private static Long longOrNull(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Long longOrNull(ResultSet rs, int col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static Integer integer(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }
}
