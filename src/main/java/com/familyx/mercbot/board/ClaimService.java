package com.familyx.mercbot.board;

import com.familyx.mercbot.board.BoardRules.Verdict;
import com.familyx.mercbot.board.ClaimRepository.Blocks;
import com.familyx.mercbot.board.ClaimRepository.OpenClaim;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.MercRepository.Merc;
import com.familyx.mercbot.merc.MercService;
import com.familyx.mercbot.merc.RoleSync;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import com.familyx.mercbot.torn.TornClient;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import com.familyx.mercbot.hit.HitRules;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Claims (scope doc 5.4, 5.6): a merc reserves a board row; the lock starts when the target is
 * hittable and lasts the claim lock. No-shows need the attack log, so they're counted from phase 4.
 */
@Service
public class ClaimService {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE d MMM HH:mm").withZone(ZoneOffset.UTC);

    /** What the merc is told, privately, after pressing Claim. */
    public enum Kind { CLAIMED, REFUSED, BLOCKED }

    public record Result(Kind kind, String title, String text, List<String> warnings) {
        static Result refused(String title, String text) {
            return new Result(Kind.REFUSED, title, text, List.of());
        }
    }

    private final ClaimRepository claims;
    private final TargetRepository targets;
    private final MercRepository mercs;
    private final MercService mercService;
    private final RoleSync roles;
    private final TierRepository tiers;
    private final BotSettings settings;
    private final TornClient torn;
    private final com.familyx.mercbot.merc.FactionPerkService perks;
    private final ClaimDrops drops;

    public ClaimService(ClaimRepository claims, TargetRepository targets, MercRepository mercs, MercService mercService,
                        RoleSync roles, TierRepository tiers, BotSettings settings, TornClient torn,
                        com.familyx.mercbot.merc.FactionPerkService perks, ClaimDrops drops) {
        this.drops = drops;
        this.perks = perks;
        this.claims = claims;
        this.targets = targets;
        this.mercs = mercs;
        this.mercService = mercService;
        this.roles = roles;
        this.tiers = tiers;
        this.settings = settings;
        this.torn = torn;
    }

    /** A merc pressed Claim on a board row. */
    /** Gives up the claim this merc holds on a target (no penalty); empty text means it worked. */
    public Result unclaim(long discordId, long targetId) {
        Merc m = mercs.findByDiscord(discordId).orElse(null);
        ClaimRepository.OpenClaim open = claims.openOn(targetId).orElse(null);
        if (m == null || open == null || open.mercId() != m.tornId()) {
            return Result.refused("You don't hold this claim", "It may have ended already, or someone else holds it.");
        }
        claims.unclaim(open.id());
        return new Result(Kind.CLAIMED, "↩️  Unclaimed", "The target is free for anyone to claim or hit.", List.of());
    }

    /** Whether this Discord user holds the open claim on a target. */
    public boolean holds(long discordId, long targetId) {
        Merc m = mercs.findByDiscord(discordId).orElse(null);
        return m != null && claims.openOn(targetId).map(c -> c.mercId() == m.tornId()).orElse(false);
    }

    public Result claim(long discordId, long targetId) {
        Instant now = Instant.now();
        if (!settings.claimsOn()) {
            return Result.refused("Claims are switched off", "Attack straight from the board.");
        }
        Merc m = mercs.findByDiscord(discordId).filter(Merc::active).orElse(null);
        if (m == null) {
            return Result.refused("You're not signed up as a merc", "Sign up in the merc sign-up channel first.");
        }
        BoardTarget t = targets.running().stream().filter(x -> x.id() == targetId).findFirst()
                .or(() -> targets.startingWithin(BoardRules.PRE_START).stream().filter(x -> x.id() == targetId).findFirst())
                .orElse(null);
        // A Stricken (Gold) override is on that tier's board instead of its contract's.
        Tier tier = t == null ? null : (t.hasOverride() ? targets.overrideTier(t.id()) : Optional.<Integer>empty())
                .or(() -> Optional.of(t.tierId())).flatMap(tiers::find).orElse(null);
        Duration early = Duration.ofMinutes(settings.claimShowEarlyMinutes());
        boolean beforeStart = t != null && BoardRules.notStartedYet(t, now);
        if (t == null || tier == null || (beforeStart ? !BoardRules.preStart(t, now)
                : BoardRules.verdict(t, now) != Verdict.SHOW && !BoardRules.showEarly(t, now, early))) {
            return Result.refused("That target isn't on the board any more", "The board will catch up in a few seconds.");
        }
        if (!beforeStart && BoardRules.verdict(t, now) == Verdict.SHOW) {
            return Result.refused("They're already hittable", "Claims are for targets that are coming up. Attack from the board.");
        }
        List<Tier> active = tiers.findActive();
        Set<Integer> held = roles.tiersFor(m, active, mercs.allOptedOut().getOrDefault(m.tornId(), Set.of()));
        if (t.test() && !settings.isTester(discordId)) {
            return Result.refused("That's a test contract", "Only testers can claim on the test board.");
        }
        if (!t.test() && !held.contains(tier.id())) {
            // A revivable Gold target is also on the board below (billed there), and one claim covers both.
            Optional<Tier> lower = BoardRules.alsoOn(t, active, targets.mercMeContracts().contains(t.contractId()));
            if (lower.isEmpty() || !held.contains(lower.get().id())) {
                return Result.refused("That's not your tier", "You can only claim targets on boards for tiers you hold.");
            }
            tier = lower.get();
        }
        if (!t.test() && t.factionTarget() && HitRules.ownFaction(true, targets.targetFaction(t.contractId()).orElse(null),
                m.factionId())) {
            return Result.refused("That's your own faction", "You're in " + t.targetFactionName() + ", so hits on this "
                    + "contract aren't billed or paid for you.");
        }
        Blocks b = claims.blocks(m.tornId());
        if (b.suspendedUntil() != null && b.suspendedUntil().isAfter(now)) {
            return new Result(Kind.BLOCKED, "⛔  Claiming suspended " + com.familyx.mercbot.suspension.SuspensionService.until(b.suspendedUntil(), false),
                    (b.suspensionReason() == null ? "Set by a Merc Manager." : b.suspensionReason())
                            + " Attack still works.", List.of());
        }
        if (b.cooldownUntil() != null && b.cooldownUntil().isAfter(now)) {
            return new Result(Kind.BLOCKED, "⏳  Claim cooldown until " + WHEN.format(b.cooldownUntil()) + " TCT",
                    settings.claimCooldownNoShows() + " claims in a row ended without you in the fight. Attack still works.",
                    List.of());
        }
        Optional<OpenClaim> existing = claims.openOn(t.id());
        if (existing.isPresent()) {
            OpenClaim c = existing.get();
            return c.mercId() == m.tornId()
                    ? Result.refused("You already hold this claim", lockText(c, now))
                    : Result.refused("Already claimed", name(c) + " claimed " + targetName(t)
                    + " first. You can still attack once they're hittable.");
        }
        int max = settings.maxClaims();
        int holding = claims.openCount(m.tornId());
        if (holding >= max) {
            return Result.refused("You're holding " + holding + (holding == 1 ? " claim" : " claims"),
                    "That's the limit. One frees up when its lock ends or the target is hit.");
        }
        Instant start = BoardRules.lockStartsAt(t, now);
        if (start.isBefore(now)) {
            start = now;
        }
        Instant ends = start.plusSeconds(settings.claimLockSeconds());
        Optional<Long> id = claims.take(t.id(), m.tornId(), start, ends);
        if (id.isEmpty()) {
            return Result.refused("Already claimed", "Someone claimed " + targetName(t) + " a moment before you.");
        }
        String text = (start.isAfter(now)
                ? "Your " + settings.claimLockSeconds() + "s lock starts when " + (beforeStart && !start.isAfter(t.startsAt())
                ? "the contract starts" : "they're hittable") + " (<t:" + start.getEpochSecond() + ":R>)."
                : "Your lock ends <t:" + ends.getEpochSecond() + ":R>.")
                + " Attack from the board.\n-# You hold " + (holding + 1) + " of " + max + " claims.";
        return new Result(Kind.CLAIMED, "🔒  You've claimed " + targetName(t), text, strickenWarnings(m, t, tier));
    }

    /**
     * Gold rows need Stricken (scope doc 7.4): warn, never block. Revivable targets on a Gold
     * contract that allows them are the reverse; requester overrides always need Stricken.
     */
    private List<String> strickenWarnings(Merc m, BoardTarget t, Tier tier) {
        boolean dontUse = !t.hasOverride() && Boolean.TRUE.equals(t.revivable()) && t.conditions().allowRevivable();
        if (tier.perkOrStricken()) {
            return silverWarnings(m, tier, dontUse);
        }
        if (!tier.requiresStricken()) {
            return List.of();
        }
        Optional<Boolean> equipped = strickenEquipped(m);
        if (equipped.isEmpty()) {
            return List.of("-# Couldn't check your equipped weapons.");
        }
        List<String> out = new ArrayList<>();
        if (dontUse && equipped.get()) {
            out.add("🔴 **Don't use Stricken on this target**");
        } else if (!dontUse && !equipped.get()) {
            out.add("🔴 **You don't have a Stricken weapon equipped**");
        }
        return out;
    }

    /**
     * Silver via Stricken: a merc whose faction doesn't have the hosp perk needs Stricken on a
     * Silver hit, or it's billed lower. Warn, never block. Drains don't care about hospital time.
     */
    private List<String> silverWarnings(Merc m, Tier tier, boolean drain) {
        if (drain || perks.has(m.factionId()) || !m.meritsOk()) {
            return List.of();
        }
        Optional<Boolean> equipped = strickenEquipped(m);
        if (equipped.isEmpty()) {
            return List.of("-# Couldn't check your equipped weapons.");
        }
        if (equipped.get()) {
            return List.of();
        }
        return List.of("🔴 **You don't have a Stricken weapon equipped**",
                "-# Without the hosp perk, " + tier.name() + " hits need Stricken or they're billed at a lower tier.");
    }

    /** Whether a weapon in slots 1–3 has the Stricken bonus; empty if the key can't read it. */
    Optional<Boolean> strickenEquipped(Merc m) {
        Optional<String> key = mercService.keyFor(m);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode eq = torn.get("/user/equipment", Map.of(), key.get()).path("equipment");
            return Optional.of(hasStricken(eq));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** Pure, for tests: the /user/equipment "equipment" list. */
    public static boolean hasStricken(JsonNode equipment) {
        for (JsonNode item : equipment) {
            int slot = item.path("slot").asInt(0);
            if (slot < 1 || slot > 3) {
                continue;
            }
            for (JsonNode bonus : item.path("bonuses")) {
                if ("Stricken".equalsIgnoreCase(bonus.path("title").asText(""))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ upkeep (called by the board refresh)

    /**
     * Moves claims along with their targets: the lock starts when the target becomes hittable,
     * a claim ends when its lock runs out (EXPIRED) or its target is hit or leaves the board
     * (RELEASED; phase 4 tells hits apart). Returns the claims still open, by target row.
     */
    public Sweep sweep(List<BoardTarget> running, Instant now) {
        return sweep(running, List.of(), now);
    }

    /**
     * As above, with the targets of contracts about to start: a claim on one stays (its lock lined up
     * with the start) while the target will still be hittable at the start, and is released otherwise.
     */
    public Sweep sweep(List<BoardTarget> running, List<BoardTarget> starting, Instant now) {
        if (!settings.claimsOn()) {
            Instant at = now;
            claims.open().forEach(c -> drops.drop(c, ClaimDrops.Reason.CLAIMS_OFF, null, at));
            return new Sweep(Map.of(), Set.of());
        }
        Set<Long> expired = new java.util.HashSet<>();
        Map<Long, BoardTarget> byId = new java.util.HashMap<>();
        running.forEach(t -> byId.put(t.id(), t));
        starting.forEach(t -> byId.putIfAbsent(t.id(), t));
        Duration lock = Duration.ofSeconds(settings.claimLockSeconds());
        Duration early = Duration.ofMinutes(settings.claimShowEarlyMinutes());
        Map<Long, OpenClaim> open = new java.util.HashMap<>();
        for (OpenClaim c : claims.open()) {
            BoardTarget t = byId.get(c.targetId());
            Verdict v = t == null ? Verdict.GONE : BoardRules.verdict(t, now);
            boolean early1 = t != null && BoardRules.showEarly(t, now, early);
            if (c.kept() && (t == null || v == Verdict.PAUSED)) {
                // Held when the contract was paused or ended: the lock stands as it was, then ends
                // without counting as a no-show.
                if (c.expiresAt() != null && !c.expiresAt().isAfter(now)) {
                    claims.close(c.id(), "RELEASED");
                    continue;
                }
                open.put(c.targetId(), c);
                continue;
            }
            boolean beforeStart = t != null && BoardRules.notStartedYet(t, now);
            if (beforeStart && !BoardRules.preStart(t, now)) {
                drops.drop(c, ClaimDrops.Reason.NOT_AT_START, t, now); // won't be hittable at the start after all
                continue;
            }
            if (v != Verdict.SHOW && v != Verdict.NOT_YET) {
                drops.drop(c, t == null ? drops.reasonGone(c.targetId()) : ClaimDrops.reasonFor(v), t, now);
                continue;
            }
            if (!c.started(now)) {
                Verdict judged = beforeStart ? v : BoardRules.judged(t, now);
                if (judged.hiddenByConditions()) {
                    // Still in hospital, but came online (or similar) meanwhile: they won't count when out.
                    drops.drop(c, ClaimDrops.reasonFor(judged), t, now);
                    continue;
                }
                // Waiting for the target: keep the lock lined up with when they come out (or the start).
                Instant start = beforeStart ? BoardRules.lockStartsAt(t, now)
                        : v == Verdict.SHOW ? now : BoardRules.hittableAt(t, now);
                if (!beforeStart && v == Verdict.NOT_YET && !early1 && start.isAfter(now.plus(early))) {
                    drops.drop(c, ClaimDrops.Reason.HOSPITAL, t, now); // back in for longer
                    continue;
                }
                if (start.isBefore(now)) {
                    start = now;
                }
                if (c.lockStartsAt() == null || Duration.between(c.lockStartsAt(), start).abs().getSeconds() > 1) {
                    c = new OpenClaim(c.id(), c.targetId(), c.mercId(), c.mercName(), c.claimedAt(), start, start.plus(lock), c.kept());
                    claims.setLock(c.id(), c.lockStartsAt(), c.expiresAt());
                }
            } else {
                // Lock running. Sent back to hospital or jail since it started: the target was hit.
                boolean rehit = v == Verdict.NOT_YET && t.statusUntil() != null
                        && t.statusUntil().isAfter(c.lockStartsAt().plusSeconds(5));
                if (rehit) {
                    drops.drop(c, ClaimDrops.Reason.HIT, t, now);
                    continue;
                }
                if (c.expiresAt() != null && !c.expiresAt().isAfter(now)) {
                    drops.drop(c, ClaimDrops.Reason.LOCK_ENDED, t, now);
                    expired.add(c.targetId());
                    continue;
                }
            }
            open.put(c.targetId(), c);
        }
        return new Sweep(open, expired);
    }

    /** Claims still open (by target row), and rows whose claim just ran out without a hit. */
    public record Sweep(Map<Long, OpenClaim> open, Set<Long> expired) { }

    // ------------------------------------------------------------------ wording

    static String name(OpenClaim c) {
        return c.mercName() == null ? "Merc " + c.mercId() : c.mercName();
    }

    private static String targetName(BoardTarget t) {
        return t.name() == null ? "Player " + t.tornId() : t.name();
    }

    private static String lockText(OpenClaim c, Instant now) {
        return c.started(now) ? "Your lock ends <t:" + c.expiresAt().getEpochSecond() + ":R>."
                : "Your lock starts when they're hittable (<t:" + c.lockStartsAt().getEpochSecond() + ":R>).";
    }
}
