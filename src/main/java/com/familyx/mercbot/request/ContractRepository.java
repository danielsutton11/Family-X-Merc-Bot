package com.familyx.mercbot.request;

import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.Choices.Posture;
import com.familyx.mercbot.request.Choices.Status;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Contracts and their targets (scope doc 10.6). */
@Repository
public class ContractRepository {

    /** One target row to store. */
    public record NewTarget(long tornId, String name, Integer level, Long factionId, boolean excluded) {
        public NewTarget(long tornId, String name, Integer level, Long factionId) {
            this(tornId, name, level, factionId, false);
        }
    }

    /** What gets stored when a quote is accepted. */
    public record NewContract(long requesterId, boolean myFaction, boolean mercMe, String scenario, Posture posture,
                              int tierId, int priceVersionId, long unitPrice, BigDecimal discountPct,
                              BigDecimal factionCutPct, BigDecimal starterPct, BigDecimal claimerNoShowPct,
                              Attack attack, Mode mode, Instant startsAt, Instant endsAt, Integer hitsPerTarget,
                              boolean factionTarget, Long targetFactionId, String targetFactionName,
                              boolean allMembers, Conditions conditions, String notes, String status,
                              List<NewTarget> targets, Instant allMembersAt, boolean test) {
        public NewContract(long requesterId, boolean myFaction, boolean mercMe, String scenario, Posture posture,
                           int tierId, int priceVersionId, long unitPrice, BigDecimal discountPct,
                           BigDecimal factionCutPct, BigDecimal starterPct, BigDecimal claimerNoShowPct,
                           Attack attack, Mode mode, Instant startsAt, Instant endsAt, Integer hitsPerTarget,
                           boolean factionTarget, Long targetFactionId, String targetFactionName,
                           boolean allMembers, Conditions conditions, String notes, String status,
                           List<NewTarget> targets, Instant allMembersAt) {
            this(requesterId, myFaction, mercMe, scenario, posture, tierId, priceVersionId, unitPrice, discountPct,
                    factionCutPct, starterPct, claimerNoShowPct, attack, mode, startsAt, endsAt, hitsPerTarget,
                    factionTarget, targetFactionId, targetFactionName, allMembers, conditions, notes, status, targets,
                    allMembersAt, false);
        }

        public NewContract(long requesterId, boolean myFaction, boolean mercMe, String scenario, Posture posture,
                           int tierId, int priceVersionId, long unitPrice, BigDecimal discountPct,
                           BigDecimal factionCutPct, BigDecimal starterPct, BigDecimal claimerNoShowPct,
                           Attack attack, Mode mode, Instant startsAt, Instant endsAt, Integer hitsPerTarget,
                           boolean factionTarget, Long targetFactionId, String targetFactionName,
                           boolean allMembers, Conditions conditions, String notes, String status,
                           List<NewTarget> targets) {
            this(requesterId, myFaction, mercMe, scenario, posture, tierId, priceVersionId, unitPrice, discountPct,
                    factionCutPct, starterPct, claimerNoShowPct, attack, mode, startsAt, endsAt, hitsPerTarget,
                    factionTarget, targetFactionId, targetFactionName, allMembers, conditions, notes, status, targets,
                    null);
        }
    }

    /** A stored contract, as much as the request flow needs. */
    public record Contract(long id, String ref, long requesterId, boolean myFaction, boolean mercMe, String scenario,
                           Posture posture, int tierId, long unitPrice, BigDecimal discountPct, Attack attack,
                           Mode mode, Instant startsAt, Instant endsAt, Integer hitsPerTarget, boolean factionTarget,
                           Long targetFactionId, String targetFactionName, boolean allMembers, Conditions conditions,
                           String notes, String status, Long approvalMessageId, Instant createdAt,
                           Long dmChannelId, Long dmPanelMessageId, Instant endedAt, int priority,
                           Instant allMembersAt, Long threadId, Long panelMessageId, Long contractsCardId,
                           boolean test) {

        /** Running right now: live and inside its time window. */
        public boolean running(Instant now) {
            return "ACTIVE".equals(status) && (startsAt == null || !startsAt.isAfter(now))
                    && (endsAt == null || endsAt.isAfter(now));
        }

        public boolean open() {
            return "ACTIVE".equals(status) || "PAUSED".equals(status) || "PENDING_APPROVAL".equals(status);
        }
    }

    private final JdbcClient jdbc;

    public ContractRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Stores the contract and its targets; returns the new contract. */
    @Transactional
    public Contract create(NewContract c) {
        // Test contracts are numbered on their own (T-0001), so the real C- numbers keep no gaps.
        long seq = jdbc.sql(c.test() ? "SELECT nextval('test_contract_ref_seq')" : "SELECT nextval('contract_ref_seq')")
                .query(Long.class).single();
        String ref = String.format(c.test() ? "T-%04d" : "C-%04d", seq);
        long id = jdbc.sql("""
                        INSERT INTO contract (ref, requester_id, requested_for, merc_me, scenario, posture, tier_id,
                            price_version_id, unit_price, discount_pct, faction_cut_pct, starter_pct,
                            claimer_noshow_pct, attack_type, mode, starts_at, ends_at, hits_per_target, target_kind,
                            target_faction_id, target_faction_name, member_selection, status_condition, away_minutes,
                            allow_revivable, allow_early_discharge, status, notes, allow_overseas, all_members_at, is_test)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        RETURNING id""")
                .params(ref, c.requesterId(), c.myFaction() ? "MY_FACTION" : "PERSONAL", c.mercMe(), c.scenario(),
                        c.posture() == null ? null : c.posture().name(), c.tierId(), c.priceVersionId(),
                        c.unitPrice(), c.discountPct(), c.factionCutPct(), c.starterPct(), c.claimerNoShowPct(),
                        c.attack().name(), c.mode() == Mode.HITS ? "HITS" : "DURATION", ts(c.startsAt()),
                        ts(c.endsAt()), c.hitsPerTarget(), c.factionTarget() ? "FACTION" : "PLAYERS",
                        c.targetFactionId(), c.targetFactionName(),
                        c.factionTarget() ? (c.allMembers() ? "ALL" : "PICKED") : null,
                        c.conditions().status().name(),
                        c.conditions().status() == Status.AWAY ? c.conditions().awayMinutes() : null,
                        c.conditions().allowRevivable(), c.conditions().allowEarlyDischarge(), c.status(), c.notes(),
                        c.conditions().allowOverseas(), ts(c.allMembersAt()), c.test())
                .query(Long.class).single();
        for (NewTarget t : c.targets()) {
            jdbc.sql("""
                            INSERT INTO contract_target (contract_id, target_torn_id, target_name, level, faction_id,
                                hits_required, roster_status) VALUES (?, ?, ?, ?, ?, ?, ?)
                            ON CONFLICT (contract_id, target_torn_id) DO NOTHING""")
                    .params(id, t.tornId(), t.name(), t.level(), t.factionId(),
                            c.mode() == Mode.HITS ? c.hitsPerTarget() : null, t.excluded() ? "EXCLUDED" : "ACTIVE")
                    .update();
        }
        return find(id).orElseThrow();
    }

    public Optional<Contract> find(long id) {
        return jdbc.sql("SELECT * FROM contract WHERE id = ?").param(id).query(this::map).optional();
    }

    /** The requester's most recent contract that was actually placed (for Repeat last). */
    public Optional<Contract> lastFor(long requesterId) {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE requester_id = ? AND status NOT IN ('QUOTED', 'EXPIRED')
                        ORDER BY created_at DESC, id DESC LIMIT 1""")
                .param(requesterId).query(this::map).optional();
    }

    // ------------------------------------------------------------------ leader panel → Contracts

    /** Which contracts the leaders' list shows. */
    public enum LeaderFilter {
        LIVE("Live and paused", "status IN ('ACTIVE', 'PAUSED')"),
        PENDING("Waiting for approval", "status = 'PENDING_APPROVAL'"),
        ENDED("Ended (last 30 days)", "status IN ('COMPLETED', 'ENDED', 'CANCELLED', 'REJECTED') "
                + "AND coalesce(ended_at, updated_at) > now() - interval '30 days'"),
        UNPAID("Unpaid invoices", "id IN (SELECT contract_id FROM invoice WHERE status IN ('OPEN', 'PARTIAL'))"),
        ALL("All", "status NOT IN ('QUOTED', 'EXPIRED')");

        public final String label;
        final String where;

        LeaderFilter(String label, String where) {
            this.label = label;
            this.where = where;
        }
    }

    public List<Contract> forLeaders(LeaderFilter f, int limit) {
        return jdbc.sql("SELECT * FROM contract WHERE " + f.where + " ORDER BY priority DESC, created_at DESC LIMIT ?")
                .param(limit).query(this::map).list();
    }

    public int countFor(LeaderFilter f) {
        return jdbc.sql("SELECT count(*) FROM contract WHERE " + f.where).query(Integer.class).single();
    }

    public int countStatus(String status) {
        return jdbc.sql("SELECT count(*) FROM contract WHERE status = ?").param(status).query(Integer.class).single();
    }

    public void setPriority(long id, int priority) {
        jdbc.sql("UPDATE contract SET priority = ?, updated_at = now() WHERE id = ?").params(priority, id).update();
    }

    /** The requester's most recent placed contracts, newest first (for the Repeat picker). */
    public List<Contract> recentFor(long requesterId, int limit) {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE requester_id = ? AND status NOT IN ('QUOTED', 'EXPIRED')
                        ORDER BY created_at DESC, id DESC LIMIT ?""")
                .params(requesterId, limit).query(this::map).list();
    }

    /**
     * Open faction contracts (not Hit Me) this player placed or was made a delegate on, newest
     * first (the war panel userscript).
     */
    /** Running (or paused) contracts protecting this faction, newest first: what Hit Me on the war page joins. */
    public List<Contract> protecting(long factionId) {
        return jdbc.sql("""
                        SELECT * FROM contract
                        WHERE status IN ('ACTIVE', 'PAUSED') AND NOT merc_me
                          AND target_kind = 'FACTION' AND target_faction_id = ?
                        ORDER BY priority DESC, created_at DESC, id DESC""")
                .param(factionId).query(this::map).list();
    }

    public List<Contract> openControlledBy(long tornId) {
        return jdbc.sql("""
                        SELECT * FROM contract
                        WHERE status IN ('ACTIVE', 'PAUSED', 'PENDING_APPROVAL') AND NOT merc_me
                          AND (requester_id = ? OR id IN (SELECT contract_id FROM contract_delegate WHERE torn_id = ?))
                        ORDER BY priority DESC, created_at DESC, id DESC""")
                .params(tornId, tornId).query(this::map).list();
    }

    /** The Torn ID of the contract's first active target (for a link on single-player contracts). */
    public Optional<Long> firstTargetTornId(long contractId) {
        return jdbc.sql("""
                        SELECT target_torn_id FROM contract_target WHERE contract_id = ? AND roster_status = 'ACTIVE'
                        ORDER BY id LIMIT 1""")
                .param(contractId).query(Long.class).optional();
    }

    public Optional<String> firstTargetName(long contractId) {
        return jdbc.sql("SELECT target_name FROM contract_target WHERE contract_id = ? ORDER BY id LIMIT 1")
                .param(contractId).query(String.class).optional();
    }

    public List<Long> targetIds(long contractId) {
        return jdbc.sql("SELECT target_torn_id FROM contract_target WHERE contract_id = ? AND roster_status <> 'EXCLUDED' ORDER BY id")
                .param(contractId).query(Long.class).list();
    }

    public int targetCount(long contractId) {
        return jdbc.sql("SELECT count(*) FROM contract_target WHERE contract_id = ? AND roster_status <> 'EXCLUDED'")
                .param(contractId)
                .query(Integer.class).single();
    }

    public void setApprovalMessage(long contractId, long messageId) {
        jdbc.sql("UPDATE contract SET approval_message_id = ?, updated_at = now() WHERE id = ?")
                .params(messageId, contractId).update();
    }

    /** Moves a pending contract on; returns false if it had already been handled. */
    public boolean decide(long contractId, boolean approve, long leaderDiscordId, String reason) {
        return jdbc.sql("""
                        UPDATE contract SET status = ?, approved_by = ?, rejected_reason = ?, updated_at = now()
                        WHERE id = ? AND status = 'PENDING_APPROVAL'""")
                .params(approve ? "ACTIVE" : "REJECTED", leaderDiscordId, approve ? null : reason, contractId)
                .update() == 1;
    }

    // ------------------------------------------------------------------ phase 3b: lifecycle

    /** Live contracts whose start hasn't been announced yet, now that their start time has come. */
    public List<Contract> toAnnounce() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE status = 'ACTIVE' AND NOT started_announced
                          AND (starts_at IS NULL OR starts_at <= now())""").query(this::map).list();
    }

    /** Approved contracts starting within {@code lead} that haven't had their "starts soon" ping. */
    public List<Contract> toWarn(java.time.Duration lead) {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE status = 'ACTIVE' AND NOT start_warned AND NOT started_announced
                          AND starts_at IS NOT NULL AND starts_at > now() AND starts_at <= now() + make_interval(secs => ?)""")
                .param((double) lead.toSeconds())
                .query(this::map).list();
    }

    /** Approved contracts starting after {@code from} and no later than {@code to}, earliest first. */
    public List<Contract> startingBetween(java.time.Instant from, java.time.Instant to) {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE status = 'ACTIVE' AND starts_at IS NOT NULL
                          AND starts_at > ? AND starts_at <= ? ORDER BY starts_at, id""")
                .params(java.sql.Timestamp.from(from), java.sql.Timestamp.from(to))
                .query(this::map).list();
    }

    public void markWarned(long id) {
        jdbc.sql("UPDATE contract SET start_warned = TRUE WHERE id = ?").param(id).update();
    }

    public void markAnnounced(long id) {
        jdbc.sql("UPDATE contract SET started_announced = TRUE WHERE id = ?").param(id).update();
    }

    // ---- final invoice hold: sent once every attack started before the end is in the attack logs

    public void setFinalPending(long id) {
        jdbc.sql("UPDATE contract SET final_pending = TRUE WHERE id = ?").param(id).update();
    }

    /** Ended contracts waiting for their final invoice, whose attacks have all finished by {@code readThrough}. */
    public List<Contract> finalsReady(java.time.Instant lastFightEndsBy, java.time.Duration grace) {
        return jdbc.sql("""
                        SELECT * FROM contract c WHERE final_pending AND ended_at IS NOT NULL
                          AND ended_at + make_interval(secs => ?) <= ?
                          AND NOT EXISTS (
                              -- a claim kept live past the end: wait until its lock (and grace) is in the logs too
                              SELECT 1 FROM claim cl JOIN contract_target ct ON ct.id = cl.contract_target_id
                              WHERE ct.contract_id = c.id AND cl.kept_after_stop
                                AND (cl.outcome IS NULL OR cl.expires_at + interval '60 seconds' > ?))""")
                .params((double) grace.toSeconds(), java.sql.Timestamp.from(lastFightEndsBy),
                        java.sql.Timestamp.from(lastFightEndsBy))
                .query(this::map).list();
    }

    /** Takes the contract off the waiting list; false if another pass already did. */
    public boolean claimFinal(long id) {
        return jdbc.sql("UPDATE contract SET final_pending = FALSE WHERE id = ? AND final_pending").param(id).update() == 1;
    }

    /** When the contract ended, if its final invoice is still waiting. */
    public java.util.Optional<java.time.Instant> finalPendingSince(long id) {
        return jdbc.sql("SELECT ended_at FROM contract WHERE id = ? AND final_pending AND ended_at IS NOT NULL")
                .param(id).query(java.sql.Timestamp.class).optional().map(java.sql.Timestamp::toInstant);
    }

    /** Duration contracts whose end time has passed. */
    public List<Contract> pastEnd() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE status IN ('ACTIVE', 'PAUSED') AND ends_at IS NOT NULL
                          AND ends_at <= now()""").query(this::map).list();
    }

    /** Hit count contracts where every target has had all its hits. */
    public List<Contract> hitsComplete() {
        return jdbc.sql("""
                        SELECT * FROM contract c WHERE c.status IN ('ACTIVE', 'PAUSED') AND c.mode = 'HITS'
                          AND EXISTS (SELECT 1 FROM contract_target t WHERE t.contract_id = c.id)
                          AND NOT EXISTS (SELECT 1 FROM contract_target t WHERE t.contract_id = c.id
                                          AND t.roster_status = 'ACTIVE' AND t.hits_done < coalesce(t.hits_required, 1))""")
                .query(this::map).list();
    }

    /** The fewest hits any current target has had, or null with no targets. */
    public Integer fewestHitsDone(long id) {
        return jdbc.sql("SELECT min(hits_done) FROM contract_target WHERE contract_id = ? AND roster_status = 'ACTIVE'")
                .param(id).query((rs, n) -> (Integer) rs.getObject(1, Integer.class)).single();
    }

    /** Finished contracts that still have their panel in a thread. */
    public List<Contract> finishedPanels() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE panel_message_id IS NOT NULL AND thread_id IS NOT NULL
                          AND status IN ('COMPLETED', 'ENDED') ORDER BY id""").query(this::map).list();
    }

    /** Moves a contract between statuses; returns false if it wasn't in one of {@code from}. */
    /**
     * Cancels the contract only if no hit on it has been accepted. The contract row is locked first,
     * and a hit being accepted holds the same lock (HitRepository.recordAccepted), so a hit can't
     * slip in between the check and the cancel. False if it couldn't be cancelled.
     */
    @Transactional
    public boolean cancelIfNoAcceptedHits(long id, List<String> from) {
        Optional<String> status = jdbc.sql("SELECT status FROM contract WHERE id = ? FOR UPDATE").param(id)
                .query(String.class).optional();
        if (status.isEmpty() || !from.contains(status.get()) || hitStats(id).accepted() > 0) {
            return false;
        }
        return setStatus(id, from, "CANCELLED");
    }

    @Transactional
    public boolean setStatus(long id, List<String> from, String to) {
        boolean ending = List.of("COMPLETED", "ENDED", "CANCELLED").contains(to);
        boolean changed = jdbc.sql("UPDATE contract SET status = ?, updated_at = now()"
                        + (ending ? ", ended_at = now()" : "") + " WHERE id = ? AND status IN ("
                        + String.join(",", from.stream().map(f -> "'" + f.replaceAll("[^A-Z_]", "") + "'").toList())
                        + ")")
                .params(to, id).update() == 1;
        if (changed) {
            // Pause windows: opened on pause, closed by anything that moves it on (resume, end, cancel).
            jdbc.sql("UPDATE contract_pause SET resumed_at = now() WHERE contract_id = ? AND resumed_at IS NULL")
                    .param(id).update();
            if ("PAUSED".equals(to)) {
                jdbc.sql("INSERT INTO contract_pause (contract_id) VALUES (?)").param(id).update();
            }
        }
        return changed;
    }

    /**
     * Was the contract paused when an attack started? Paused before pause windows were recorded
     * (no window on file) counts as paused while it still is.
     */
    /**
     * When the pause covering this moment began; empty if it wasn't paused then, or {@code at}
     * itself when the pause began before pause windows were recorded (no grace for those).
     */
    public java.util.Optional<java.time.Instant> pauseStartedFor(Contract c, java.time.Instant at) {
        java.util.Optional<java.time.Instant> start = jdbc.sql("""
                        SELECT paused_at FROM contract_pause WHERE contract_id = ? AND paused_at <= ?
                          AND (resumed_at IS NULL OR resumed_at > ?) ORDER BY paused_at DESC LIMIT 1""")
                .params(c.id(), java.sql.Timestamp.from(at), java.sql.Timestamp.from(at))
                .query(java.sql.Timestamp.class).optional().map(java.sql.Timestamp::toInstant);
        if (start.isPresent()) {
            return start;
        }
        return pausedAt(c, at) ? java.util.Optional.of(java.time.Instant.MIN) : java.util.Optional.empty();
    }

    public boolean pausedAt(Contract c, java.time.Instant at) {
        boolean inWindow = jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM contract_pause WHERE contract_id = ? AND paused_at <= ?
                                         AND (resumed_at IS NULL OR resumed_at > ?))""")
                .params(c.id(), java.sql.Timestamp.from(at), java.sql.Timestamp.from(at))
                .query(Boolean.class).single();
        if (inWindow) {
            return true;
        }
        return "PAUSED".equals(c.status()) && !jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM contract_pause WHERE contract_id = ? AND resumed_at IS NULL)")
                .param(c.id()).query(Boolean.class).single();
    }

    public void setDmPanel(long id, long channelId, long messageId) {
        jdbc.sql("UPDATE contract SET dm_channel_id = ?, dm_panel_message_id = ? WHERE id = ?")
                .params(channelId, messageId, id).update();
    }

    /** Contracts whose control panel still needs keeping up to date (open, or closed in the last 10 minutes). */
    public List<Contract> livePanels() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE (panel_message_id IS NOT NULL OR contracts_card_id IS NOT NULL)
                          AND (status IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED')
                               OR updated_at > now() - interval '10 minutes')""").query(this::map).list();
    }

    /** Accepted hits and the amount billed so far (filled in from phase 4). */
    public record HitStats(int accepted, long billed) { }

    public HitStats hitStats(long contractId) {
        return jdbc.sql("""
                        SELECT count(*) FILTER (WHERE h.accepted) AS accepted,
                               coalesce(sum(h.billed_amount) FILTER (WHERE h.accepted), 0) AS billed
                        FROM hit h JOIN contract_target t ON t.id = h.contract_target_id WHERE t.contract_id = ?""")
                .param(contractId)
                .query((rs, n) -> new HitStats(rs.getInt("accepted"), rs.getLong("billed"))).single();
    }

    /** Total hits wanted and done across a hit count contract's current targets. */
    public int[] hitProgress(long contractId) {
        return jdbc.sql("""
                        SELECT coalesce(sum(hits_done), 0) AS done, coalesce(sum(hits_required), 0) AS wanted
                        FROM contract_target WHERE contract_id = ? AND roster_status = 'ACTIVE'""")
                .param(contractId).query((rs, n) -> new int[] {rs.getInt("done"), rs.getInt("wanted")}).single();
    }

    // ------------------------------------------------------------------ war target mode and threads

    /** Picked-before-the-war contracts whose war has started: they switch to every member now. */
    public List<Contract> dueAllMembers() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE all_members_at IS NOT NULL AND all_members_at <= now()
                          AND status IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED')""")
                .query(this::map).list();
    }

    /** Stops a pending switch to every member (the requester chose members, or it has switched). */
    public void clearAllMembersAt(long id) {
        jdbc.sql("UPDATE contract SET all_members_at = NULL, updated_at = now() WHERE id = ?").param(id).update();
    }

    /** Picked members until {@code at}, then every member (Choose members… on a Protect Faction contract). */
    public void setAllMembersAt(long id, Instant at) {
        jdbc.sql("UPDATE contract SET all_members_at = ?, updated_at = now() WHERE id = ?").params(ts(at), id).update();
    }

    /** Live contracts with no chat thread yet. */
    public List<Contract> withoutThread() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE thread_id IS NULL AND NOT merc_me
                          AND status IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED') ORDER BY id""")
                .query(this::map).list();
    }

    public void setPanelMessage(long id, Long messageId) {
        jdbc.sql("UPDATE contract SET panel_message_id = ? WHERE id = ?").params(messageId, id).update();
    }

    public void setContractsCard(long id, Long messageId) {
        jdbc.sql("UPDATE contract SET contracts_card_id = ? WHERE id = ?").params(messageId, id).update();
    }

    /** Contracts whose thread has no panel yet (new, or moved over from a DM panel). */
    public List<Contract> threadsWithoutPanel() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE thread_id IS NOT NULL AND panel_message_id IS NULL
                          AND status IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED') ORDER BY id""")
                .query(this::map).list();
    }

    /** Open contracts with their thread panel: kept at the bottom of the thread. */
    public List<Contract> openThreadPanels() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE panel_message_id IS NOT NULL
                          AND status IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED')""").query(this::map).list();
    }

    /** Cards for #active-contracts: open contracts without one, and finished ones that still have one. */
    public List<Contract> contractsCardsToSync() {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE
                          (contracts_card_id IS NULL AND status IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED'))
                          OR (contracts_card_id IS NOT NULL AND status NOT IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED'))
                        ORDER BY id""").query(this::map).list();
    }

    /** Open contracts (pending, active, paused): each has a card in #active-contracts. */
    public List<Contract> openForCards() {
        return jdbc.sql("SELECT * FROM contract WHERE status IN ('PENDING_APPROVAL', 'ACTIVE', 'PAUSED') AND NOT is_test ORDER BY id")
                .query(this::map).list();
    }

    public void setThread(long id, Long threadId) {
        jdbc.sql("UPDATE contract SET thread_id = ? WHERE id = ?").params(threadId, id).update();
    }

    // ------------------------------------------------------------------ phase 3b: edits from the control panel

    public void updateConditions(long id, Conditions c) {
        jdbc.sql("""
                        UPDATE contract SET status_condition = ?, away_minutes = ?, allow_revivable = ?,
                               allow_early_discharge = ?, updated_at = now() WHERE id = ?""")
                .params(c.status().name(), c.status() == Status.AWAY ? c.awayMinutes() : null, c.allowRevivable(),
                        c.allowEarlyDischarge(), id).update();
        jdbc.sql("UPDATE contract SET allow_overseas = ? WHERE id = ?").params(c.allowOverseas(), id).update();
    }

    /**
     * Changes a live contract's attack type, keeping what it was until now so attacks already under
     * way are judged by the type they started under. False if it moved on or changed meanwhile.
     */
    @Transactional
    public boolean switchAttack(long id, Attack from, Attack to, boolean allowEarlyDischarge) {
        boolean changed = jdbc.sql("""
                        UPDATE contract SET attack_type = ?, allow_early_discharge = ?, updated_at = now()
                        WHERE id = ? AND attack_type = ? AND status IN ('ACTIVE', 'PAUSED')""")
                .params(to.name(), allowEarlyDischarge, id, from.name()).update() == 1;
        if (changed) {
            jdbc.sql("INSERT INTO contract_attack_change (contract_id, from_attack) VALUES (?, ?)")
                    .params(id, from.name()).update();
        }
        return changed;
    }

    /** The attack type the contract asked for at this moment (it can change while it runs). */
    public Attack attackAt(Contract c, Instant at) {
        return jdbc.sql("""
                        SELECT from_attack FROM contract_attack_change WHERE contract_id = ? AND changed_at > ?
                        ORDER BY changed_at, id LIMIT 1""")
                .params(c.id(), ts(at)).query(String.class).optional().map(Attack::valueOf).orElse(c.attack());
    }

    /** A new start and end together, for a contract that hasn't started yet. */
    public void updateTimes(long id, Instant start, Instant end) {
        jdbc.sql("UPDATE contract SET starts_at = ?, ends_at = ?, updated_at = now() WHERE id = ?")
                .params(ts(start), ts(end), id).update();
    }

    public void updateEnd(long id, Instant end) {
        // Times are typed to the minute, so the same minute isn't a change of end.
        jdbc.sql("""
                        UPDATE contract SET ends_at = ?, updated_at = now(),
                            end_set_at = CASE WHEN date_trunc('minute', ends_at) IS DISTINCT FROM date_trunc('minute', ?::timestamptz)
                                              THEN now() ELSE end_set_at END,
                            end_warned_for = CASE WHEN date_trunc('minute', ends_at) IS DISTINCT FROM date_trunc('minute', ?::timestamptz)
                                              THEN NULL ELSE ?::timestamptz END
                        WHERE id = ?""")
                .params(ts(end), ts(end), ts(end), ts(end), id).update();
    }

    /**
     * Started contracts with at most {@code percent}% of their time left that haven't been told about
     * this end. Their time runs from the start, or from when the end was last changed.
     */
    public List<Contract> endingSoon(int percent) {
        return jdbc.sql("""
                        SELECT * FROM contract WHERE status IN ('ACTIVE', 'PAUSED') AND mode = 'DURATION' AND ends_at > now()
                          AND (starts_at IS NULL OR starts_at <= now()) AND end_warned_for IS DISTINCT FROM ends_at
                          AND ends_at - now() <= (ends_at - greatest(coalesce(starts_at, created_at), end_set_at)) * (?::float8 / 100)
                        ORDER BY ends_at, id""").param(percent).query(this::map).list();
    }

    /** Whether a running contract has at most {@code percent}% of its time left (as {@link #endingSoon}, told or not). */
    public boolean inItsLastPart(long id, int percent) {
        return percent > 0 && jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM contract WHERE id = ? AND status IN ('ACTIVE', 'PAUSED') AND mode = 'DURATION'
                          AND ends_at > now() AND (starts_at IS NULL OR starts_at <= now())
                          AND ends_at - now() <= (ends_at - greatest(coalesce(starts_at, created_at), end_set_at)) * (?::float8 / 100))""")
                .params(id, percent).query(Boolean.class).single();
    }

    /** The requester has been told about the end it has now. */
    public void markEndWarned(long id) {
        jdbc.sql("UPDATE contract SET end_warned_for = ends_at WHERE id = ?").param(id).update();
    }

    @Transactional
    public void updateHits(long id, int hitsPerTarget) {
        jdbc.sql("UPDATE contract SET hits_per_target = ?, updated_at = now() WHERE id = ?").params(hitsPerTarget, id).update();
        jdbc.sql("UPDATE contract_target SET hits_required = ? WHERE contract_id = ?").params(hitsPerTarget, id).update();
    }

    public void updateNotes(long id, String notes) {
        jdbc.sql("UPDATE contract SET notes = ?, updated_at = now() WHERE id = ?").params(notes, id).update();
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static Long nullableLong(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private Contract map(ResultSet rs, int row) throws SQLException {
        int hits = rs.getInt("hits_per_target");
        Integer hitsPerTarget = rs.wasNull() ? null : hits;
        int away = rs.getInt("away_minutes");
        int awayMinutes = rs.wasNull() ? Conditions.DEFAULT_AWAY_MINUTES : away;
        String posture = rs.getString("posture");
        return new Contract(rs.getLong("id"), rs.getString("ref"), rs.getLong("requester_id"),
                "MY_FACTION".equals(rs.getString("requested_for")), rs.getBoolean("merc_me"),
                rs.getString("scenario"), posture == null ? null : Posture.valueOf(posture), rs.getInt("tier_id"),
                rs.getLong("unit_price"), rs.getBigDecimal("discount_pct"),
                Attack.valueOf(rs.getString("attack_type")),
                "HITS".equals(rs.getString("mode")) ? Mode.HITS : Mode.DURATION,
                instant(rs, "starts_at"), instant(rs, "ends_at"), hitsPerTarget,
                "FACTION".equals(rs.getString("target_kind")), nullableLong(rs, "target_faction_id"),
                rs.getString("target_faction_name"), "ALL".equals(rs.getString("member_selection")),
                new Conditions(Status.valueOf(rs.getString("status_condition")), awayMinutes,
                        rs.getBoolean("allow_revivable"), rs.getBoolean("allow_early_discharge"),
                        rs.getBoolean("allow_overseas")),
                rs.getString("notes"), rs.getString("status"), nullableLong(rs, "approval_message_id"),
                instant(rs, "created_at"), nullableLong(rs, "dm_channel_id"), nullableLong(rs, "dm_panel_message_id"),
                instant(rs, "ended_at"), rs.getInt("priority"), instant(rs, "all_members_at"),
                nullableLong(rs, "thread_id"), nullableLong(rs, "panel_message_id"),
                nullableLong(rs, "contracts_card_id"), rs.getBoolean("is_test"));
    }
}
