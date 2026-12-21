package com.familyx.mercbot.board;

import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.Choices.Status;
import com.familyx.mercbot.request.Conditions;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** Contract targets with their live Torn state, for the watcher and the boards (scope doc 5.3, 10.4). */
@Repository
public class TargetRepository {

    /** A target of a running (or paused) contract, with everything the board needs. */
    public record BoardTarget(long id, long contractId, String ref, String contractStatus, int tierId, int priority,
                              Instant contractCreated, boolean factionTarget, String targetFactionName,
                              int targetCount, Attack attack, Conditions conditions, Instant startsAt, Instant endsAt,
                              long tornId, String name, Integer level, Long factionId, String lastState,
                              Instant statusUntil, String statusDetails, Boolean revivable, Boolean earlyDischarge,
                              Instant lastActionAt, String lastActionStatus, Instant availableAt, boolean onBoard,
                              Integer hitsRequired, int hitsDone, boolean hasOverride, boolean inRankedWar,
                              Instant lastCheckedAt, boolean hospitalAbroad, boolean test) {

        /** Before test contracts (scope doc 11.1): never a test. */
        public BoardTarget(long id, long contractId, String ref, String contractStatus, int tierId, int priority,
                           Instant contractCreated, boolean factionTarget, String targetFactionName,
                           int targetCount, Attack attack, Conditions conditions, Instant startsAt, Instant endsAt,
                           long tornId, String name, Integer level, Long factionId, String lastState,
                           Instant statusUntil, String statusDetails, Boolean revivable, Boolean earlyDischarge,
                           Instant lastActionAt, String lastActionStatus, Instant availableAt, boolean onBoard,
                           Integer hitsRequired, int hitsDone, boolean hasOverride, boolean inRankedWar,
                           Instant lastCheckedAt, boolean hospitalAbroad) {
            this(id, contractId, ref, contractStatus, tierId, priority, contractCreated, factionTarget,
                    targetFactionName, targetCount, attack, conditions, startsAt, endsAt, tornId, name, level,
                    factionId, lastState, statusUntil, statusDetails, revivable, earlyDischarge, lastActionAt,
                    lastActionStatus, availableAt, onBoard, hitsRequired, hitsDone, hasOverride, inRankedWar,
                    lastCheckedAt, hospitalAbroad, false);
        }

        public BoardTarget(long id, long contractId, String ref, String contractStatus, int tierId, int priority,
                           Instant contractCreated, boolean factionTarget, String targetFactionName,
                           int targetCount, Attack attack, Conditions conditions, Instant startsAt, Instant endsAt,
                           long tornId, String name, Integer level, Long factionId, String lastState,
                           Instant statusUntil, String statusDetails, Boolean revivable, Boolean earlyDischarge,
                           Instant lastActionAt, String lastActionStatus, Instant availableAt, boolean onBoard,
                           Integer hitsRequired, int hitsDone, boolean hasOverride, boolean inRankedWar,
                           Instant lastCheckedAt) {
            this(id, contractId, ref, contractStatus, tierId, priority, contractCreated, factionTarget,
                    targetFactionName, targetCount, attack, conditions, startsAt, endsAt, tornId, name, level,
                    factionId, lastState, statusUntil, statusDetails, revivable, earlyDischarge, lastActionAt,
                    lastActionStatus, availableAt, onBoard, hitsRequired, hitsDone, hasOverride, inRankedWar,
                    lastCheckedAt, false, false);
        }

        /** Hit count contracts stop showing a target once its hits are done. */
        public boolean hitsLeft() {
            return hitsRequired == null || hitsDone < hitsRequired;
        }
    }

    /** One target's state as read from Torn. */
    public record TornState(String state, Instant until, String details, Boolean revivable, Boolean earlyDischarge,
                            Instant lastActionAt, String lastActionStatus, Integer level, String name,
                            boolean hospitalAbroad) {

        public TornState(String state, Instant until, String details, Boolean revivable, Boolean earlyDischarge,
                         Instant lastActionAt, String lastActionStatus, Integer level, String name) {
            this(state, until, details, revivable, earlyDischarge, lastActionAt, lastActionStatus, level, name, false);
        }

        private static final java.util.regex.Pattern ABROAD_HOSPITAL =
                java.util.regex.Pattern.compile("(?i)^\\s*in an? [a-z' -]+ hospital\\b");

        /** Torn's description says where: "In hospital for 2 hrs" (Torn) vs "In a Swiss hospital for 2 hrs". */
        public static boolean inHospitalAbroad(String state, String description) {
            return "Hospital".equals(state) && description != null && ABROAD_HOSPITAL.matcher(description).find();
        }
    }

    private final JdbcClient jdbc;

    public TargetRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Running Merc me contracts (their hits bill at Gold even on a revivable target, so they stay on Gold only). */
    public java.util.Set<Long> mercMeContracts() {
        return new java.util.HashSet<>(jdbc.sql("SELECT id FROM contract WHERE merc_me AND status IN ('ACTIVE', 'PAUSED')")
                .query(Long.class).list());
    }

    /**
     * Targets of contracts that are live or paused right now (inside their time window). Every active
     * target of each included contract is in the result, so its target count is counted over the
     * result in one pass (was a separate count for every row).
     */
    public List<BoardTarget> running() {
        return jdbc.sql("""
                        SELECT ct.*, c.ref, c.status AS contract_status, c.tier_id, c.priority, c.created_at AS c_created,
                               c.target_kind, c.target_faction_name, c.attack_type, c.status_condition, c.away_minutes,
                               c.allow_revivable, c.allow_early_discharge, c.allow_overseas, c.starts_at, c.ends_at, c.is_test,
                               count(*) OVER (PARTITION BY ct.contract_id) AS target_count,
                               EXISTS (SELECT 1 FROM target_override o WHERE o.contract_target_id = ct.id
                                    AND o.used_hit_id IS NULL) AS has_override
                        FROM contract_target ct JOIN contract c ON c.id = ct.contract_id
                        WHERE c.status IN ('ACTIVE', 'PAUSED') AND ct.roster_status = 'ACTIVE'
                          AND (c.starts_at IS NULL OR c.starts_at <= now())
                          AND (c.ends_at IS NULL OR c.ends_at > now())""")
                .query(this::map).list();
    }

    /** Targets of approved contracts starting within {@code window}, for the boards' "coming out" count. */
    public List<BoardTarget> startingWithin(java.time.Duration window) {
        return jdbc.sql("""
                        SELECT ct.*, c.ref, c.status AS contract_status, c.tier_id, c.priority, c.created_at AS c_created,
                               c.target_kind, c.target_faction_name, c.attack_type, c.status_condition, c.away_minutes,
                               c.allow_revivable, c.allow_early_discharge, c.allow_overseas, c.starts_at, c.ends_at, c.is_test,
                               count(*) OVER (PARTITION BY ct.contract_id) AS target_count,
                               EXISTS (SELECT 1 FROM target_override o WHERE o.contract_target_id = ct.id
                                    AND o.used_hit_id IS NULL) AS has_override
                        FROM contract_target ct JOIN contract c ON c.id = ct.contract_id
                        WHERE c.status = 'ACTIVE' AND ct.roster_status = 'ACTIVE'
                          AND c.starts_at > now() AND c.starts_at <= now() + make_interval(secs => ?)""")
                .param((double) window.toSeconds()).query(this::map).list();
    }

    /** Targets of one contract (any status), for the control panel. */
    public List<BoardTarget> forContract(long contractId) {
        return jdbc.sql("""
                        SELECT ct.*, c.ref, c.status AS contract_status, c.tier_id, c.priority, c.created_at AS c_created,
                               c.target_kind, c.target_faction_name, c.attack_type, c.status_condition, c.away_minutes,
                               c.allow_revivable, c.allow_early_discharge, c.allow_overseas, c.starts_at, c.ends_at, c.is_test,
                               (SELECT count(*) FROM contract_target x WHERE x.contract_id = c.id
                                    AND x.roster_status = 'ACTIVE') AS target_count,
                               EXISTS (SELECT 1 FROM target_override o WHERE o.contract_target_id = ct.id
                                    AND o.used_hit_id IS NULL) AS has_override
                        FROM contract_target ct JOIN contract c ON c.id = ct.contract_id
                        WHERE c.id = ? AND ct.roster_status = 'ACTIVE' ORDER BY lower(ct.target_name)""")
                .param(contractId).query(this::map).list();
    }

    /**
     * Rows for one player across contracts that are running, paused, or ended in the last two
     * hours: everything an attack on them might count towards (scope doc 7.2, 7.3).
     */
    public List<BoardTarget> forPlayer(long tornId) {
        return jdbc.sql("""
                        SELECT ct.*, c.ref, c.status AS contract_status, c.tier_id, c.priority, c.created_at AS c_created,
                               c.target_kind, c.target_faction_name, c.attack_type, c.status_condition, c.away_minutes,
                               c.allow_revivable, c.allow_early_discharge, c.allow_overseas, c.starts_at, c.ends_at, c.is_test,
                               (SELECT count(*) FROM contract_target x WHERE x.contract_id = c.id
                                    AND x.roster_status = 'ACTIVE') AS target_count,
                               EXISTS (SELECT 1 FROM target_override o WHERE o.contract_target_id = ct.id
                                    AND o.used_hit_id IS NULL) AS has_override
                        FROM contract_target ct JOIN contract c ON c.id = ct.contract_id
                        WHERE ct.target_torn_id = ? AND ct.roster_status = 'ACTIVE' AND NOT c.is_test
                          AND c.status IN ('ACTIVE', 'PAUSED', 'COMPLETED', 'ENDED')
                          AND (c.ended_at IS NULL OR c.ended_at > now() - interval '2 hours')""")
                .param(tornId).query(this::map).list();
    }

    /** A running "All members" faction contract, whose roster follows the faction. */
    public record RosterContract(long contractId, long factionId, Integer hitsPerTarget, Instant startsAt,
                                 boolean warLocked) { }

    /**
     * Scenarios where the target faction is in a ranked war (scheduled or active), so its roster
     * is locked: A (your own faction at war), B (your war enemy), G (at war with someone else),
     * WAR_ACTIVE.
     */
    static final java.util.Set<String> WAR_SCENARIOS = java.util.Set.of("A", "B", "G", "WAR_ACTIVE");

    public List<RosterContract> allMemberContracts() {
        return jdbc.sql("""
                        SELECT id, target_faction_id, hits_per_target, starts_at, scenario FROM contract
                        WHERE status IN ('ACTIVE', 'PAUSED') AND target_kind = 'FACTION' AND member_selection = 'ALL'
                          AND target_faction_id IS NOT NULL AND (ends_at IS NULL OR ends_at > now())""")
                .query((rs, n) -> {
                    int h = rs.getInt("hits_per_target");
                    Integer hits = rs.wasNull() ? null : h;
                    java.sql.Timestamp start = rs.getTimestamp("starts_at");
                    return new RosterContract(rs.getLong("id"), rs.getLong("target_faction_id"), hits,
                            start == null ? null : start.toInstant(), WAR_SCENARIOS.contains(rs.getString("scenario")));
                })
                .list();
    }

    /** Current roster of a contract: Torn id → target row id. */
    public java.util.Map<Long, Long> roster(long contractId) {
        java.util.Map<Long, Long> out = new java.util.HashMap<>();
        jdbc.sql("SELECT id, target_torn_id FROM contract_target WHERE contract_id = ? AND roster_status = 'ACTIVE'")
                .param(contractId)
                .query((org.springframework.jdbc.core.RowCallbackHandler) rs -> out.put(rs.getLong("target_torn_id"),
                        rs.getLong("id")));
        return out;
    }

    /**
     * Saves a target's status from Torn, unless it's exactly what {@code before} (the row as just
     * read) already says: most reads find nothing changed, and each save rewrites the row.
     */
    public void updateStateIfChanged(BoardTarget before, TornState s, Instant availableAt, boolean inRankedWar) {
        if (!sameState(before, s, availableAt, inRankedWar)) {
            updateState(before.id(), s, availableAt, inRankedWar);
        }
    }

    /** Whether saving {@code s} would leave the row as it is ({@code level} and {@code name} keep their value when null). */
    static boolean sameState(BoardTarget b, TornState s, Instant availableAt, boolean inRankedWar) {
        return java.util.Objects.equals(b.lastState(), s.state())
                && java.util.Objects.equals(b.statusUntil(), s.until())
                && java.util.Objects.equals(b.statusDetails(), s.details())
                && java.util.Objects.equals(b.revivable(), s.revivable())
                && java.util.Objects.equals(b.earlyDischarge(), s.earlyDischarge())
                && java.util.Objects.equals(b.lastActionAt(), s.lastActionAt())
                && java.util.Objects.equals(b.lastActionStatus(), s.lastActionStatus())
                && (s.level() == null || s.level().equals(b.level()))
                && (s.name() == null || s.name().equals(b.name()))
                && java.util.Objects.equals(b.availableAt(), availableAt)
                && b.inRankedWar() == inRankedWar
                && b.hospitalAbroad() == s.hospitalAbroad();
    }

    public void updateState(long id, TornState s, Instant availableAt, boolean inRankedWar) {
        jdbc.sql("""
                        UPDATE contract_target SET last_state = ?, status_until = ?, status_details = ?,
                               revivable = ?, early_discharge = ?, last_action_at = ?, last_action_status = ?,
                               level = coalesce(?, level), target_name = coalesce(?, target_name),
                               available_at = ?, in_ranked_war = ?, hospital_abroad = ?, last_checked_at = now()
                        WHERE id = ?""")
                .params(s.state(), ts(s.until()), s.details(), s.revivable(), s.earlyDischarge(), ts(s.lastActionAt()),
                        s.lastActionStatus(), s.level(), s.name(), ts(availableAt), inRankedWar, s.hospitalAbroad(), id)
                .update();
    }

    public void setOnBoard(long id, boolean onBoard) {
        jdbc.sql("UPDATE contract_target SET on_board = ? WHERE id = ?").params(onBoard, id).update();
    }

    /** A member joined a faction targeted with "All members": add them to the contract. */
    public void addMember(long contractId, long tornId, String name, Integer level, long factionId, Integer hitsRequired) {
        jdbc.sql("""
                        INSERT INTO contract_target (contract_id, target_torn_id, target_name, level, faction_id, hits_required)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (contract_id, target_torn_id) DO UPDATE SET roster_status = 'ACTIVE', one_off = FALSE,
                            one_off_since = NULL""")
                .params(contractId, tornId, name, level, factionId, hitsRequired).update();
    }

    /** A member of a faction contract the requester can choose from: current targets and excluded ones. */
    public record Member(long rowId, long tornId, String name, Integer level, boolean chosen) { }

    /**
     * Everyone on a faction contract who can be chosen (left the faction = gone), by name. A member on
     * it for one hit only (a one-off) isn't chosen.
     */
    public java.util.List<Member> members(long contractId) {
        return jdbc.sql("""
                        SELECT id, target_torn_id, target_name, level, roster_status, one_off FROM contract_target
                        WHERE contract_id = ? AND roster_status IN ('ACTIVE', 'EXCLUDED')
                        ORDER BY lower(coalesce(target_name, '')), target_torn_id""")
                .param(contractId)
                .query((rs, n) -> {
                    int lvl = rs.getInt("level");
                    return new Member(rs.getLong("id"), rs.getLong("target_torn_id"), rs.getString("target_name"),
                            rs.wasNull() ? null : lvl, "ACTIVE".equals(rs.getString("roster_status")) && !rs.getBoolean("one_off"));
                })
                .list();
    }

    /**
     * Narrows a faction contract to these members: they stay (or become) targets, everyone else is
     * excluded, and new joiners are no longer added. A chosen one-off member is a full target from now
     * on; one not chosen keeps their one hit if it's still waiting.
     */
    @org.springframework.transaction.annotation.Transactional
    public void chooseMembers(long contractId, java.util.Collection<Long> chosenTornIds) {
        Long[] ids = chosenTornIds.toArray(Long[]::new);
        jdbc.sql("UPDATE contract SET member_selection = 'PICKED', updated_at = now() WHERE id = ?").param(contractId).update();
        jdbc.sql("""
                        UPDATE contract_target SET roster_status = 'ACTIVE', one_off = FALSE, one_off_since = NULL
                        WHERE contract_id = ? AND roster_status IN ('ACTIVE', 'EXCLUDED') AND target_torn_id = ANY (?)""")
                .params(contractId, ids).update();
        jdbc.sql("""
                        UPDATE contract_target ct SET roster_status = 'EXCLUDED', on_board = FALSE, one_off = FALSE,
                               one_off_since = NULL
                        WHERE ct.contract_id = ? AND ct.roster_status = 'ACTIVE' AND NOT (ct.target_torn_id = ANY (?))
                          AND NOT (ct.one_off AND EXISTS (SELECT 1 FROM target_override o WHERE o.contract_target_id = ct.id
                                                          AND o.used_hit_id IS NULL))""")
                .params(contractId, ids).update();
    }

    /**
     * Back to every member: excluded members are targets again, and joiners and leavers are followed.
     * One-off members become full targets (the war has started, or the requester chose everyone).
     */
    @org.springframework.transaction.annotation.Transactional
    public void allMembersAgain(long contractId) {
        jdbc.sql("UPDATE contract SET member_selection = 'ALL', updated_at = now() WHERE id = ?").param(contractId).update();
        jdbc.sql("""
                        UPDATE contract_target SET roster_status = 'ACTIVE', one_off = FALSE, one_off_since = NULL
                        WHERE contract_id = ? AND (roster_status = 'EXCLUDED' OR one_off)""")
                .param(contractId).update();
    }

    /** A target left the targeted faction: they stop being a target of that contract. */
    public void markLeft(long id) {
        jdbc.sql("UPDATE contract_target SET roster_status = 'LEFT', on_board = FALSE WHERE id = ?").param(id).update();
    }

    /** "Hit specific member": one hit allowed despite the conditions (scope doc 4.4). */
    /** Takes back a target's unused one-off hit; true if there was one. */
    public boolean removeOverride(long targetId) {
        boolean removed = jdbc.sql("DELETE FROM target_override WHERE contract_target_id = ? AND used_hit_id IS NULL")
                .param(targetId).update() > 0;
        releaseRow(targetId);
        return removed;
    }

    /** Takes back a target's unused Hit Me (one they asked for themself); true if there was one. */
    public boolean removeSelfOverride(long targetId) {
        boolean removed = jdbc.sql("""
                        DELETE FROM target_override WHERE contract_target_id = ? AND used_hit_id IS NULL AND by_target""")
                .param(targetId).update() > 0;
        releaseRow(targetId);
        return removed;
    }

    /** Marks a target's unused override as one they asked for themself (Hit Me), so they can undo it. */
    public void markSelfOverride(long targetId) {
        jdbc.sql("UPDATE target_override SET by_target = TRUE WHERE contract_target_id = ? AND used_hit_id IS NULL")
                .param(targetId).update();
    }

    /** Whether a target has an unused Hit Me they asked for themself (not one the requester added). */
    public boolean hasSelfOverride(long targetId) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM target_override WHERE contract_target_id = ? AND used_hit_id IS NULL
                                       AND by_target)""")
                .param(targetId).query(Boolean.class).single();
    }

    /**
     * A member who wasn't picked gets one hit: their row goes ACTIVE as a one-off (it goes back when the
     * hit is made or taken back). False if the row isn't an unpicked member of this contract.
     */
    public boolean activateOneOff(long contractId, long rowId) {
        return jdbc.sql("""
                        UPDATE contract_target SET roster_status = 'ACTIVE', one_off = TRUE, one_off_since = now()
                        WHERE id = ? AND contract_id = ? AND roster_status = 'EXCLUDED'""")
                .params(rowId, contractId).update() > 0;
    }

    /** As {@link #addMember}, but only for one hit (a member not on the contract using Hit Me). */
    public void addOneOffMember(long contractId, long tornId, String name, Integer level, long factionId, Integer hitsRequired) {
        jdbc.sql("""
                        INSERT INTO contract_target (contract_id, target_torn_id, target_name, level, faction_id, hits_required,
                                                     one_off, one_off_since)
                        VALUES (?, ?, ?, ?, ?, ?, TRUE, now())
                        ON CONFLICT (contract_id, target_torn_id) DO UPDATE SET roster_status = 'ACTIVE', one_off = TRUE,
                            one_off_since = now()
                        WHERE contract_target.roster_status <> 'ACTIVE'""")
                .params(contractId, tornId, name, level, factionId, hitsRequired).update();
    }

    private static final String RELEASE = """
            UPDATE contract_target ct SET roster_status = 'EXCLUDED', one_off = FALSE, one_off_since = NULL,
                   on_board = FALSE
            WHERE ct.one_off AND ct.roster_status = 'ACTIVE'
              AND NOT EXISTS (SELECT 1 FROM target_override o WHERE o.contract_target_id = ct.id
                              AND o.used_hit_id IS NULL)
            """;

    /** One target row, if it's a one-off whose hit was taken back (no unused override left): back off the contract. */
    public int releaseRow(long rowId) {
        return jdbc.sql(RELEASE + " AND ct.id = ?").param(rowId).update();
    }

    /**
     * As {@link #releaseRow}, for every one-off on one contract (a pause, or the Hit specific user screen
     * closed). Other contracts' rows are left alone: someone may be half way through picking there.
     */
    public int releaseOneOffsOn(long contractId) {
        return jdbc.sql(RELEASE + " AND ct.contract_id = ?").param(contractId).update();
    }

    /** One-offs left without their hit for at least {@code minutes} (a screen left half way), on any contract. */
    public int releaseStaleOneOffs(int minutes) {
        return jdbc.sql(RELEASE + " AND coalesce(ct.one_off_since, now()) <= now() - make_interval(mins => ?)")
                .param(minutes).update();
    }

    /** An unused override that was removed for being too old. */
    public record ExpiredOverride(long contractId, String targetName, long rowId) {
        public ExpiredOverride(long contractId, String targetName) {
            this(contractId, targetName, 0L);
        }
    }

    /** Removes unused overrides requested more than {@code hours} ago; returns what went. */
    public List<ExpiredOverride> expireOverrides(int hours) {
        return jdbc.sql("""
                        DELETE FROM target_override o USING contract_target ct
                        WHERE ct.id = o.contract_target_id AND o.used_hit_id IS NULL
                          AND o.created_at < now() - make_interval(hours => ?)
                        RETURNING ct.contract_id, coalesce(ct.target_name, 'Player ' || ct.target_torn_id), ct.id""")
                .param(hours)
                .query((rs, n) -> new ExpiredOverride(rs.getLong(1), rs.getString(2), rs.getLong(3)))
                .list();
    }

    /** As {@link #expireOverrides}, then lets any one-off members whose hit expired go. */
    public List<ExpiredOverride> expireOverridesAndRelease(int hours) {
        List<ExpiredOverride> out = expireOverrides(hours);
        for (ExpiredOverride e : out) {
            releaseRow(e.rowId());
        }
        return out;
    }

    /** As {@link #addOverride(long, String)}, as a hit at {@code tierId} (a Stricken, Gold hit); null for the contract's tier. */
    public void addOverride(long targetId, String kind, Integer tierId) {
        jdbc.sql("INSERT INTO target_override (contract_target_id, kind, tier_id) VALUES (?, ?, ?)")
                .params(targetId, kind, tierId).update();
    }

    /** The tier of a target's unused override when it's a Stricken (Gold) hit, if it has one. */
    public java.util.Optional<Integer> overrideTier(long targetId) {
        return jdbc.sql("""
                        SELECT tier_id FROM target_override WHERE contract_target_id = ? AND used_hit_id IS NULL
                          AND tier_id IS NOT NULL ORDER BY id LIMIT 1""")
                .param(targetId).query(Integer.class).optional();
    }

    /** Target rows whose unused override is a hit at another tier: row → that tier. */
    public java.util.Map<Long, Integer> overrideTiers() {
        java.util.Map<Long, Integer> out = new java.util.HashMap<>();
        jdbc.sql("""
                        SELECT o.contract_target_id, o.tier_id FROM target_override o
                        JOIN contract_target ct ON ct.id = o.contract_target_id JOIN contract c ON c.id = ct.contract_id
                        WHERE o.used_hit_id IS NULL AND o.tier_id IS NOT NULL AND o.tier_id <> c.tier_id""")
                .query(rs -> {
                    out.put(rs.getLong(1), rs.getInt(2));
                });
        return out;
    }

    public void addOverride(long targetId, String kind) {
        jdbc.sql("INSERT INTO target_override (contract_target_id, kind) VALUES (?, ?)").params(targetId, kind).update();
    }

    private static OffsetDateTime ts(Instant i) {
        return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static Boolean bool(ResultSet rs, String col) throws SQLException {
        boolean v = rs.getBoolean(col);
        return rs.wasNull() ? null : v;
    }

    private static Integer integer(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private BoardTarget map(ResultSet rs, int row) throws SQLException {
        long f = rs.getLong("faction_id");
        Long factionId = rs.wasNull() ? null : f;
        Integer away = integer(rs, "away_minutes");
        Conditions conditions = new Conditions(Status.valueOf(rs.getString("status_condition")),
                away == null ? Conditions.DEFAULT_AWAY_MINUTES : away, rs.getBoolean("allow_revivable"),
                rs.getBoolean("allow_early_discharge"), rs.getBoolean("allow_overseas"));
        return new BoardTarget(rs.getLong("id"), rs.getLong("contract_id"), rs.getString("ref"),
                rs.getString("contract_status"), rs.getInt("tier_id"), rs.getInt("priority"),
                instant(rs, "c_created"), "FACTION".equals(rs.getString("target_kind")),
                rs.getString("target_faction_name"), rs.getInt("target_count"),
                Attack.valueOf(rs.getString("attack_type")), conditions, instant(rs, "starts_at"),
                instant(rs, "ends_at"), rs.getLong("target_torn_id"), rs.getString("target_name"),
                integer(rs, "level"), factionId, rs.getString("last_state"), instant(rs, "status_until"),
                rs.getString("status_details"), bool(rs, "revivable"), bool(rs, "early_discharge"),
                instant(rs, "last_action_at"), rs.getString("last_action_status"), instant(rs, "available_at"),
                rs.getBoolean("on_board"), integer(rs, "hits_required"), rs.getInt("hits_done"),
                rs.getBoolean("has_override"), rs.getBoolean("in_ranked_war"), instant(rs, "last_checked_at"),
                rs.getBoolean("hospital_abroad"), rs.getBoolean("is_test"));
    }

    /** The faction a contract targets, when it targets a whole faction (not players). */
    public java.util.Optional<Long> targetFaction(long contractId) {
        return jdbc.sql("SELECT target_faction_id FROM contract WHERE id = ? AND target_kind = 'FACTION'")
                .param(contractId).query(Long.class).optional();
    }
}
