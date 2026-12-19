package com.familyx.mercbot.hit;

import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.MercRepository.Merc;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Pricing;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Accepting a hit the bot rejected, from the control panel (the requester or a Merc Manager decides
 * it should count). Billed the way the bot would have billed it at the time: tier from the finishing
 * hit's Stricken and the merc's merits and faction perk, the contract's price, the faction cut, and
 * the rest to the merc who made it (who joined isn't kept, so joiners get nothing here).
 */
@Service
public class RejectedHits {

    /** How many rejected hits the panel offers (newest first). */
    public static final int LIMIT = 25;

    private final JdbcClient jdbc;
    private final HitRepository hits;
    private final TargetRepository targets;
    private final ContractRepository contracts;
    private final MercRepository mercs;
    private final TierRepository tiers;
    private final com.familyx.mercbot.merc.FactionPerkService perks;
    private final ObjectProvider<com.familyx.mercbot.contract.FeedRepair> feedRepair;

    public RejectedHits(JdbcClient jdbc, HitRepository hits, TargetRepository targets, ContractRepository contracts,
                        MercRepository mercs, TierRepository tiers, com.familyx.mercbot.merc.FactionPerkService perks,
                        ObjectProvider<com.familyx.mercbot.contract.FeedRepair> feedRepair) {
        this.jdbc = jdbc;
        this.hits = hits;
        this.targets = targets;
        this.contracts = contracts;
        this.mercs = mercs;
        this.tiers = tiers;
        this.perks = perks;
        this.feedRepair = feedRepair;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProvider<com.familyx.mercbot.contract.TierSwitch> tierSwitch;

    public record Rejected(long hitId, Instant started, String targetName, long targetTornId, Long mercId,
                           String mercName, String reason) { }

    public record Outcome(boolean ok, String message) { }

    /** Rejected hits on a contract, newest first; empty once its final invoice is out. */
    public List<Rejected> list(long contractId) {
        if (finalInvoiced(contractId)) {
            return List.of();
        }
        return jdbc.sql("""
                        SELECT h.id, h.started, ct.target_name, ct.target_torn_id, h.attacker_id, m.name AS merc,
                               h.reject_reason
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        LEFT JOIN merc m ON m.torn_id = h.attacker_id
                        WHERE ct.contract_id = ? AND NOT h.accepted
                        ORDER BY h.started DESC LIMIT ?""")
                .params(contractId, LIMIT)
                .query((rs, n) -> new Rejected(rs.getLong("id"), rs.getTimestamp("started").toInstant(),
                        rs.getString("target_name"), rs.getLong("target_torn_id"),
                        (Long) rs.getObject("attacker_id"), rs.getString("merc"), rs.getString("reject_reason")))
                .list();
    }

    private boolean finalInvoiced(long contractId) {
        return jdbc.sql("SELECT count(*) FROM invoice WHERE contract_id = ? AND kind = 'FINAL'")
                .param(contractId).query(Long.class).single() > 0;
    }

    @Transactional
    public Outcome accept(long contractId, long hitId) {
        Contract c = contracts.find(contractId).orElse(null);
        if (c == null) {
            return new Outcome(false, "That contract no longer exists.");
        }
        if (finalInvoiced(c.id())) {
            return new Outcome(false, "The final invoice for " + c.ref() + " has already gone out.");
        }
        record Row(long targetRowId, Long attackerId, Long attackId, boolean stricken, String reason) { }
        Optional<Row> hit = jdbc.sql("""
                        SELECT h.contract_target_id, h.attacker_id, h.starter_attack_id, h.stricken_value, h.reject_reason
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        WHERE h.id = ? AND ct.contract_id = ? AND NOT h.accepted""")
                .params(hitId, c.id())
                .query((rs, n) -> new Row(rs.getLong(1), (Long) rs.getObject(2), (Long) rs.getObject(3),
                        rs.getObject(4) != null, rs.getString(5)))
                .optional();
        if (hit.isEmpty()) {
            return new Outcome(false, "That hit has already been accepted, or isn't on this contract.");
        }
        Row h = hit.get();
        // The target as stored, whether or not they're still on the contract: members leave and
        // conditions change, but the hit was made on them while they were.
        record Target(String name, long tornId, Boolean revivable, Integer hitsRequired, int hitsDone,
                      boolean hasOverride) { }
        Target row = jdbc.sql("""
                        SELECT ct.target_name, ct.target_torn_id, ct.revivable, ct.hits_required, ct.hits_done,
                               EXISTS (SELECT 1 FROM target_override o
                                       WHERE o.contract_target_id = ct.id AND o.used_hit_id IS NULL) AS has_override
                        FROM contract_target ct WHERE ct.id = ?""")
                .param(h.targetRowId())
                .query((rs, n) -> new Target(rs.getString(1), rs.getLong(2), (Boolean) rs.getObject(3),
                        (Integer) rs.getObject(4), rs.getInt(5), rs.getBoolean(6)))
                .single();
        String targetName = row.name() == null ? "Player " + row.tornId() : row.name();
        if (row.hitsRequired() != null && row.hitsDone() >= row.hitsRequired()) {
            return new Outcome(false, targetName + " already has all " + row.hitsRequired()
                    + (row.hitsRequired() == 1 ? " hit" : " hits") + " this contract asked for.");
        }
        Merc starter = h.attackerId() == null ? null : mercs.findByTorn(h.attackerId()).orElse(null);
        if (starter == null) {
            return new Outcome(false, "The attacker isn't a merc, so there's nobody to pay.");
        }

        Tier contractTier = tiers.find(c.tierId()).orElseThrow();
        boolean merits = starter.meritsOk();
        boolean perk = perks.has(starter.factionId());
        boolean cap = !c.mercMe() && !row.hasOverride() && Boolean.TRUE.equals(row.revivable());
        boolean drain = !row.hasOverride() && Boolean.TRUE.equals(row.revivable()) && c.conditions().allowRevivable();
        Tier billed = HitRules.billedTier(tiers.findActive(), contractTier, h.stricken(), merits, perk, cap, drain);
        String downgrade = HitRules.downgradeReason(contractTier, billed, h.stricken(), merits, perk, cap);
        long amount = billed.id() == contractTier.id() ? Pricing.discounted(c.unitPrice(), c.discountPct())
                : hits.priceAt(billed.id(), c.createdAt());
        // A Stricken (Gold) override: billed at that tier when the hit makes it, else as usual.
        Optional<Tier> above = row.hasOverride() ? targets.overrideTier(h.targetRowId()).flatMap(tiers::find)
                .filter(x -> x.id() != contractTier.id()) : Optional.empty();
        if (above.isPresent() && HitRules.billedTier(tiers.findActive(), above.get(), h.stricken(), merits, perk, false, false)
                .id() == above.get().id()) {
            billed = above.get();
            downgrade = HitRepository.STRICKEN_OVERRIDE;
            amount = tierSwitch.getObject().option(c, above.get()).perHit();
        }
        long discountAmount = billed.id() == contractTier.id() ? c.unitPrice() - amount
                : above.isPresent() && billed.id() == above.get().id() ? above.get().pricePerHit() - amount : 0;
        HitRepository.Terms terms = hits.terms(c.id());
        long cut = HitRules.factionCut(amount, terms.factionCutPct());

        int updated = jdbc.sql("""
                        UPDATE hit SET accepted = TRUE, reject_reason = NULL, billed_tier_id = ?, billed_amount = ?,
                                       downgrade_reason = ?
                        WHERE id = ? AND NOT accepted""")
                .params(billed.id(), amount, downgrade, hitId).update();
        if (updated == 0) {
            return new Outcome(false, "That hit has just been accepted.");
        }
        hits.setDiscount(hitId, discountAmount);
        hits.addShare(hitId, starter.tornId(), starter.factionId(), HitRules.Role.STARTER.name(), h.attackId(),
                java.math.BigDecimal.valueOf(100), amount - cut);
        hits.countHit(h.targetRowId());
        if (row.hasOverride()) {
            hits.useOverride(h.targetRowId(), hitId);
        }
        feedRepair.ifAvailable(f -> Thread.ofVirtual().start(f::repair)); // turn its ✖️ feed line into ✅
        return new Outcome(true, targetName + " by " + (starter.name() == null ? "[" + starter.tornId() + "]" : starter.name())
                + " · " + billed.name() + (downgrade == null ? "" : " (" + downgrade + ")")
                + " · $" + String.format("%,d", amount) + (h.reason() == null ? "" : " · was: " + h.reason()));
    }


    // ------------------------------------------------------------------ taking an accepted hit back

    public record Accepted(long hitId, Instant started, String targetName, long targetTornId, String mercName,
                           String tier, long amount) { }

    private static final String TAKEABLE = " h.accepted AND h.invoice_id IS NULL"
            + " AND NOT EXISTS (SELECT 1 FROM hit_share s WHERE s.hit_id = h.id AND s.state <> 'PENDING') ";

    /** A merc with accepted hits on the contract that can still be taken back. */
    public record MercHits(long mercId, String name, int hits) { }

    /** Whether any accepted hit on the contract can still be taken back. */
    public boolean anyAccepted(long contractId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id"
                        + " WHERE ct.contract_id = ? AND " + TAKEABLE + ")")
                .param(contractId).query(Boolean.class).single();
    }

    /** The mercs whose accepted hits can still be taken back, most hits first. */
    public List<MercHits> mercsWithAccepted(long contractId) {
        return jdbc.sql("SELECT h.attacker_id, coalesce(max(m.name), '[' || h.attacker_id || ']'), count(*)"
                        + " FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id"
                        + " LEFT JOIN merc m ON m.torn_id = h.attacker_id"
                        + " WHERE ct.contract_id = ? AND h.attacker_id IS NOT NULL AND " + TAKEABLE
                        + " GROUP BY h.attacker_id ORDER BY count(*) DESC, 2 LIMIT ?")
                .params(contractId, LIMIT)
                .query((rs, n) -> new MercHits(rs.getLong(1), rs.getString(2), rs.getInt(3)))
                .list();
    }

    /** Accepted hits not invoiced yet, newest first: the ones that can still be taken back. */
    public List<Accepted> listAccepted(long contractId) {
        return listAccepted(contractId, null);
    }

    /** One accepted hit on the contract, if it can still be taken back. */
    public Optional<Accepted> accepted(long contractId, long hitId) {
        return jdbc.sql("""
                        SELECT h.id, h.started, ct.target_name, ct.target_torn_id, m.name AS merc, t.name AS tier,
                               coalesce(h.billed_amount, 0) AS amount
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        LEFT JOIN merc m ON m.torn_id = h.attacker_id
                        LEFT JOIN tier t ON t.id = h.billed_tier_id
                        WHERE ct.contract_id = ? AND h.id = ? AND """ + TAKEABLE)
                .params(contractId, hitId)
                .query((rs, n) -> new Accepted(rs.getLong("id"), rs.getTimestamp("started").toInstant(),
                        rs.getString("target_name"), rs.getLong("target_torn_id"), rs.getString("merc"),
                        rs.getString("tier"), rs.getLong("amount")))
                .optional();
    }

    /** As {@link #listAccepted(long)}, only the hits {@code mercId} made (all mercs when null). */
    public List<Accepted> listAccepted(long contractId, Long mercId) {
        return jdbc.sql("""
                        SELECT h.id, h.started, ct.target_name, ct.target_torn_id, m.name AS merc, t.name AS tier,
                               coalesce(h.billed_amount, 0) AS amount
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        LEFT JOIN merc m ON m.torn_id = h.attacker_id
                        LEFT JOIN tier t ON t.id = h.billed_tier_id
                        WHERE ct.contract_id = ? AND (CAST(? AS BIGINT) IS NULL OR h.attacker_id = ?) AND """ + TAKEABLE + """

                        ORDER BY h.started DESC LIMIT ?""")
                .params(contractId, mercId, mercId, LIMIT)
                .query((rs, n) -> new Accepted(rs.getLong("id"), rs.getTimestamp("started").toInstant(),
                        rs.getString("target_name"), rs.getLong("target_torn_id"), rs.getString("merc"),
                        rs.getString("tier"), rs.getLong("amount")))
                .list();
    }

    /**
     * Takes back an accepted hit a leader decides shouldn't count: off the bill, the merc's share
     * removed, the target's hit given back, and any override it used put back. It then shows as
     * rejected, so it can still be accepted again. Not once it's on an invoice.
     */
    @Transactional
    public Outcome reject(long contractId, long hitId, String byWhom) {
        record Row(long targetRowId, String target, String merc, String tier, long amount) { }
        Optional<Row> hit = jdbc.sql("""
                        SELECT h.contract_target_id, coalesce(ct.target_name, 'Player ' || ct.target_torn_id),
                               coalesce(m.name, '[' || h.attacker_id || ']'), t.name, coalesce(h.billed_amount, 0)
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        LEFT JOIN merc m ON m.torn_id = h.attacker_id
                        LEFT JOIN tier t ON t.id = h.billed_tier_id
                        WHERE h.id = ? AND ct.contract_id = ? AND h.accepted AND h.invoice_id IS NULL
                          AND NOT EXISTS (SELECT 1 FROM hit_share s WHERE s.hit_id = h.id AND s.state <> 'PENDING')
                        FOR UPDATE OF h""")
                .params(hitId, contractId)
                .query((rs, n) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5)))
                .optional();
        if (hit.isEmpty()) {
            return new Outcome(false, "That hit is already rejected, already on an invoice, or isn't on this contract.");
        }
        Row h = hit.get();
        jdbc.sql("DELETE FROM hit_share WHERE hit_id = ?").param(hitId).update();
        jdbc.sql("""
                        UPDATE hit SET accepted = FALSE, reject_reason = ?, billed_tier_id = NULL, billed_amount = NULL,
                                       downgrade_reason = NULL
                        WHERE id = ?""")
                .params("rejected by " + byWhom, hitId).update();
        jdbc.sql("UPDATE contract_target SET hits_done = greatest(hits_done - 1, 0) WHERE id = ?")
                .param(h.targetRowId()).update();
        jdbc.sql("UPDATE target_override SET used_hit_id = NULL WHERE used_hit_id = ?").param(hitId).update();
        return new Outcome(true, h.target() + " by " + h.merc() + " · " + (h.tier() == null ? "" : h.tier() + " · ")
                + "$" + String.format("%,d", h.amount()));
    }
}
