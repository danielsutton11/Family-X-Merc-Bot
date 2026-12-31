package com.familyx.mercbot.board;

import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.request.Choices.Status;

import java.time.Duration;
import java.time.Instant;

/**
 * Who shows on a board (scope doc 5.3, 7.2). Pure logic so it can be unit tested.
 */
public final class BoardRules {

    private BoardRules() {
    }

    /** Where a target stands right now. Only {@link #SHOW} goes on the board. */
    public enum Verdict {
        SHOW,
        /** In hospital or jail, or inside the 60 s ranked-war window: not hittable yet. */
        NOT_YET,
        /** Hidden by the contract's conditions. */
        HIDDEN_REVIVABLE, HIDDEN_ONLINE, HIDDEN_OFFLINE, HIDDEN_EARLY_DISCHARGE, HIDDEN_TRAVELLING,
        /** Not part of the board at all. */
        PAUSED, DONE, UNKNOWN, GONE;

        public boolean hiddenByConditions() {
            return name().startsWith("HIDDEN_");
        }
    }

    /**
     * The lower board a target also shows on: a revivable target on a Stricken tier's contract
     * that allows revivable targets is billed at the highest tier below it that doesn't need
     * Stricken, so that tier's mercs see it too. Not Merc me (billed at Gold) or overrides
     * (Stricken required). Empty for everything else.
     */
    public static java.util.Optional<com.familyx.mercbot.tier.TierRepository.Tier> alsoOn(BoardTarget t,
            java.util.List<com.familyx.mercbot.tier.TierRepository.Tier> active, boolean mercMe) {
        var own = active.stream().filter(x -> x.id() == t.tierId()).findFirst().orElse(null);
        if (own == null || !own.requiresStricken() || mercMe || t.hasOverride() || !Boolean.TRUE.equals(t.revivable())
                || !t.conditions().allowRevivable()) {
            return java.util.Optional.empty();
        }
        return active.stream().filter(x -> x.rank() < own.rank() && !x.requiresStricken())
                .max(java.util.Comparator.comparingInt(com.familyx.mercbot.tier.TierRepository.Tier::rank));
    }

    public static Verdict verdict(BoardTarget t, Instant now) {
        if ("PAUSED".equals(t.contractStatus())) {
            return Verdict.PAUSED;
        }
        if (!t.hitsLeft()) {
            return Verdict.DONE;
        }
        if (t.lastState() == null) {
            return Verdict.UNKNOWN;
        }
        switch (t.lastState()) {
            case "Hospital", "Jail" -> {
                // In a hospital abroad they come out abroad: hidden like any abroad player when the
                // contract skips them (and no override), so they're never "coming up".
                if (t.hospitalAbroad() && !t.conditions().allowOverseas() && !t.hasOverride()) {
                    return Verdict.HIDDEN_TRAVELLING;
                }
                return Verdict.NOT_YET;
            }
            case "Traveling" -> {
                // In the air nobody can be attacked. With overseas allowed they're "not yet", like hospital.
                return t.conditions().allowOverseas() ? Verdict.NOT_YET : Verdict.HIDDEN_TRAVELLING;
            }
            case "Abroad" -> {
                // "Players abroad" is a condition, so a requester override lets an abroad target through too.
                if (!t.conditions().allowOverseas() && !t.hasOverride()) {
                    return Verdict.HIDDEN_TRAVELLING;
                }
            }
            case "Federal", "Fallen" -> {
                return Verdict.GONE;
            }
            default -> { }
        }
        if (t.availableAt() != null && t.availableAt().isAfter(now)) {
            return Verdict.NOT_YET;
        }
        return conditions(t, now);
    }

    /**
     * How a hit started now would be judged: as {@link #verdict}, except that a target who can't be
     * hit yet but fails the contract's conditions counts as failing them. The bot can be a few seconds
     * behind on someone leaving hospital or the war lock, so an attack can start while it still has them
     * as "not yet"; without this, one on a player who had come online would be let through.
     */
    public static Verdict judged(BoardTarget t, Instant now) {
        Verdict v = verdict(t, now);
        if (v == Verdict.NOT_YET) {
            Verdict c = conditions(t, now);
            return c.hiddenByConditions() ? c : v;
        }
        return v;
    }

    /** The contract's conditions alone, ignoring hospital, jail and the war lock. */
    static Verdict conditions(BoardTarget t, Instant now) {
        if (t.hasOverride()) {
            return Verdict.SHOW; // the requester allowed one hit despite the conditions
        }
        if (!t.conditions().allowRevivable() && Boolean.TRUE.equals(t.revivable())) {
            return Verdict.HIDDEN_REVIVABLE;
        }
        if (!t.conditions().allowEarlyDischarge() && Boolean.TRUE.equals(t.earlyDischarge())) {
            return Verdict.HIDDEN_EARLY_DISCHARGE;
        }
        Status s = t.conditions().status();
        if (s == Status.ONLINE && !"Online".equalsIgnoreCase(t.lastActionStatus())) {
            return Verdict.HIDDEN_OFFLINE;
        }
        if (s == Status.AWAY) {
            if ("Online".equalsIgnoreCase(t.lastActionStatus())) {
                return Verdict.HIDDEN_ONLINE;
            }
            if (t.lastActionAt() != null
                    && Duration.between(t.lastActionAt(), now).toMinutes() < t.conditions().awayMinutes()) {
                return Verdict.HIDDEN_ONLINE;
            }
        }
        return Verdict.SHOW;
    }

    /**
     * On an "only if away" contract: an attack started just before the target had been away long
     * enough, but over once they had (as a start just before the contract's own start counts). Not
     * when they were online, or did anything after the attack started. Judged on their last action
     * as last read; one read after the attack says nothing about it, so that's false.
     */
    public static boolean awayByTheEnd(BoardTarget t, Instant started, Instant ended) {
        return ended != null && t.conditions().status() == Status.AWAY && t.lastActionAt() != null
                && !"Online".equalsIgnoreCase(t.lastActionStatus()) && !t.lastActionAt().isAfter(started)
                && !t.lastActionAt().plus(Duration.ofMinutes(t.conditions().awayMinutes())).isAfter(ended);
    }

    /** War lock after leaving hospital during a ranked war (scope doc 7.2). */
    private static volatile Duration warLock = Duration.ofSeconds(60);

    /** Settings → Boards → Ranked-war outsider window; kept here so board drawing never waits on the database. */
    public static void warLock(Duration d) {
        warLock = d;
    }

    public static Duration warLock() {
        return warLock;
    }

    /**
     * When the target can next be hit: out of hospital or jail (plus the war lock when their
     * faction is in a ranked war), or now if they already can be.
     */
    public static Instant hittableAt(BoardTarget t, Instant now) {
        if ("Hospital".equals(t.lastState()) || "Jail".equals(t.lastState()) || "Traveling".equals(t.lastState())) {
            Instant out = t.statusUntil() == null ? now : t.statusUntil();
            return "Hospital".equals(t.lastState()) && t.inRankedWar() ? out.plus(warLock) : out;
        }
        if (t.availableAt() != null && t.availableAt().isAfter(now)) {
            return t.availableAt();
        }
        return now;
    }

    /**
     * Claims' "show early" (scope doc 5.4): not hittable yet, but within {@code window} of being
     * hittable and otherwise meeting the contract's conditions.
     */
    public static boolean showEarly(BoardTarget t, Instant now, Duration window) {
        return verdict(t, now) == Verdict.NOT_YET && conditions(t, now) == Verdict.SHOW
                && !hittableAt(t, now).isAfter(now.plus(window));
    }

    /**
     * Counted in the board's "coming out" line: can't be hit yet, can be within {@code window}, and
     * would meet the contract's conditions (or has an override waiting).
     */
    public static boolean comingOut(BoardTarget t, Instant now, Duration window) {
        Instant ready = readyAt(t, now);
        return ready != null && ready.isAfter(now) && !ready.isAfter(now.plus(window));
    }

    /**
     * When this target should next be hittable on its contract, or null if that can't be known
     * (online, revivable, gone, done, paused...). Takes the latest of: out of hospital, jail or the
     * war lock (or landed, when abroad is allowed); away long enough for an "away" condition; and
     * the contract's start. Now (or earlier) means already hittable. A target not checked yet (a
     * contract that hasn't started) is assumed hittable at the start.
     */
    public static Instant readyAt(BoardTarget t, Instant now) {
        Instant ready = now;
        if (t.startsAt() != null && t.startsAt().isAfter(ready)) {
            ready = t.startsAt();
        }
        if (t.lastState() != null) {
            Verdict v = verdict(t, now);
            if (v == Verdict.GONE || v == Verdict.DONE || v == Verdict.PAUSED || v == Verdict.UNKNOWN
                    || v == Verdict.HIDDEN_TRAVELLING) {
                return null;
            }
            Instant out = hittableAt(t, now);
            if (out.isAfter(ready)) {
                ready = out;
            }
        } else if ("PAUSED".equals(t.contractStatus()) || !t.hitsLeft()) {
            return null;
        }
        if (!t.hasOverride()) {
            if (!t.conditions().allowRevivable() && Boolean.TRUE.equals(t.revivable())) {
                return null;
            }
            if (!t.conditions().allowEarlyDischarge() && Boolean.TRUE.equals(t.earlyDischarge())) {
                return null;
            }
            Status s = t.conditions().status();
            if (s == Status.ONLINE && t.lastActionStatus() != null && !"Online".equalsIgnoreCase(t.lastActionStatus())) {
                return null; // can't know when they'll come online
            }
            if (s == Status.AWAY) {
                if ("Online".equalsIgnoreCase(t.lastActionStatus())) {
                    return null; // can't know when they'll go
                }
                if (t.lastActionAt() != null) {
                    Instant awayEnough = t.lastActionAt().plus(Duration.ofMinutes(t.conditions().awayMinutes()));
                    if (awayEnough.isAfter(ready)) {
                        ready = awayEnough;
                    }
                }
            }
        }
        return ready;
    }

    /**
     * How long before a contract starts its targets show on the board, claimable. The same 15
     * minutes as the "starting soon" ping, which tells mercs they're there.
     */
    public static final Duration PRE_START = Duration.ofMinutes(15);

    /**
     * A target of a contract starting within {@link #PRE_START} that, as last read, will be hittable
     * when the contract starts (out of hospital or jail by then and meeting its conditions). Not
     * yet read by the target watcher: not shown, as nothing is known about them.
     */
    public static boolean preStart(BoardTarget t, Instant now) {
        if (t.startsAt() == null || !t.startsAt().isAfter(now) || t.startsAt().isAfter(now.plus(PRE_START))
                || t.lastState() == null) {
            return false;
        }
        Instant ready = readyAt(t, now);
        return ready != null && !ready.isAfter(t.startsAt());
    }

    /** The target's contract hasn't started yet. */
    public static boolean notStartedYet(BoardTarget t, Instant now) {
        return t.startsAt() != null && t.startsAt().isAfter(now);
    }

    /** When a claim's lock starts: once the target can be hit, and never before its contract starts. */
    public static Instant lockStartsAt(BoardTarget t, Instant now) {
        Instant at = hittableAt(t, now);
        if (t.startsAt() != null && t.startsAt().isAfter(at)) {
            at = t.startsAt();
        }
        return at;
    }

    /** "Online now", or "Away 42m" / "Away 3h 5m" since the last action. */
    public static String activity(BoardTarget t, Instant now) {
        if ("Online".equalsIgnoreCase(t.lastActionStatus())) {
            return "Online now";
        }
        if (t.lastActionAt() == null) {
            return "Away";
        }
        return "Away " + duration(Duration.between(t.lastActionAt(), now));
    }

    static String duration(Duration d) {
        long minutes = Math.max(0, d.toMinutes());
        if (minutes < 60) {
            return minutes + "m";
        }
        long hours = minutes / 60;
        if (hours < 48) {
            return hours + "h " + (minutes % 60) + "m";
        }
        return (hours / 24) + "d";
    }
}
