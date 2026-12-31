package com.familyx.mercbot.hit;

import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.contract.ControlPanelService;
import com.familyx.mercbot.contract.ResultsFeed;
import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.discord.Money;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.hit.HitRepository.ClaimAt;
import com.familyx.mercbot.hit.HitRepository.Terms;
import com.familyx.mercbot.hit.HitRules.Share;
import com.familyx.mercbot.merc.FactionPerkService;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.MercRepository.DmPref;
import com.familyx.mercbot.merc.MercRepository.Merc;
import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Pricing;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import com.familyx.mercbot.torn.TornKeyPool;
import com.familyx.mercbot.torn.TornKeyPool.Scope;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Turns attack-log fights into hits (scope doc 5.5, 7.2–7.5): picks the contract the attack
 * counts towards, checks it, bills it at the right tier, splits it, settles any claim, and tells
 * the mercs, the requester's control panel and #merc-results.
 */
@Service
public class HitService {

    private static final Logger log = LoggerFactory.getLogger(HitService.class);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneOffset.UTC);
    static final String ATTACK_LOG = "https://www.torn.com/page.php?sid=attackLog&ID=";

    private final HitRepository hits;
    private final TargetRepository targets;
    private final ContractRepository contracts;
    private final MercRepository mercs;
    private final TierRepository tiers;
    private final FactionPerkService perks;
    private final BoardService boards;
    private final ControlPanelService panels;
    private final ResultsFeed feed;
    private final Dms dms;
    private final BotSettings settings;
    private final TornKeyPool pool;

    private final org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.suspension.SuspensionService> suspensions;
    private final org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.dm.HitDmService> hitDms;

    public HitService(HitRepository hits, TargetRepository targets, ContractRepository contracts, MercRepository mercs,
                      TierRepository tiers, FactionPerkService perks, BoardService boards, ControlPanelService panels,
                      ResultsFeed feed, Dms dms, BotSettings settings, TornKeyPool pool,
                      org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.suspension.SuspensionService> suspensions,
                      org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.dm.HitDmService> hitDms) {
        this.hitDms = hitDms;
        this.suspensions = suspensions;
        this.hits = hits;
        this.targets = targets;
        this.contracts = contracts;
        this.mercs = mercs;
        this.tiers = tiers;
        this.perks = perks;
        this.boards = boards;
        this.panels = panels;
        this.feed = feed;
        this.dms = dms;
        this.settings = settings;
        this.pool = pool;
    }

    /**
     * Processes the combined attack logs. Fights that ended after {@code settledBefore} are left
     * for the next pass. Returns how many hits were recorded.
     */
    public int process(List<TornAttack> batch, Instant settledBefore) {
        // Any attack by a claimer on their claimed target during the lock counts as taking part,
        // even if they lost: that claim can't become a no-show.
        Set<Long> claimers = hits.unjudgedClaimers();
        if (!claimers.isEmpty()) {
            for (TornAttack a : batch) {
                if (a.attackerId() != null && claimers.contains(a.attackerId())) {
                    hits.markAttempt(a.defenderId(), a.attackerId(), a.started());
                }
            }
        }
        int recorded = 0;
        List<TornAttack.Fight> fights = TornAttack.fights(batch);
        // One query for the whole batch instead of one per fight: the logs re-read the last few
        // minutes every pass, so most fights in them are already known.
        Set<Long> seen = new HashSet<>(hits.seenAmong(fights.stream()
                .map(x -> x.finish()).filter(a -> a.attackerId() != null).map(TornAttack::id).toList()));
        // Same for who's a merc: one read per pass, not one per fight (most fights aren't by mercs).
        Map<Long, Merc> activeMercs = new HashMap<>();
        for (Merc m : mercs.findActive()) {
            activeMercs.put(m.tornId(), m);
        }
        for (TornAttack.Fight fight : fights) {
            TornAttack fin = fight.finish();
            if (fin.ended() != null && fin.ended().isAfter(settledBefore)) {
                continue;
            }
            try {
                if (handle(fight, seen, activeMercs)) {
                    recorded++;
                }
            } catch (Exception e) {
                log.warn("Couldn't process attack {}: {}", fight.finish().id(), e.getMessage());
            }
        }
        if (recorded > 0) {
            Thread.ofVirtual().start(boards::refresh);
        }
        return recorded;
    }

    private boolean handle(TornAttack.Fight fight, Set<Long> seen, Map<Long, Merc> activeMercs) {
        TornAttack f = fight.finish();
        if (f.attackerId() == null || !seen.add(f.id())) {
            return false; // no attacker, already recorded, or already handled in this batch
        }
        Merc starter = activeMercs.get(f.attackerId());
        if (starter == null) {
            return false; // not a merc: outside the service (phase 5)
        }
        List<BoardTarget> rows = targets.forPlayer(f.defenderId());
        if (rows.isEmpty()) {
            return false;
        }
        Map<Long, Contract> byId = new HashMap<>();
        for (BoardTarget r : rows) {
            contracts.find(r.contractId()).ifPresent(c -> byId.put(c.id(), c));
        }
        List<BoardTarget> ordered = rows.stream().filter(r -> byId.containsKey(r.contractId()))
                .filter(r -> !byId.get(r.contractId()).createdAt().isAfter(f.started()))
                .sorted(Comparator.comparingInt(BoardTarget::priority).reversed()
                        .thenComparing(BoardTarget::contractCreated, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        if (ordered.isEmpty()) {
            return false;
        }
        // A claim decides the contract; then the first that counts by priority, then age.
        BoardTarget row = null;
        String reason = null;
        Optional<ClaimAt> claim = Optional.empty();
        for (BoardTarget r : ordered) {
            Optional<ClaimAt> c = hits.claimCovering(r.id(), f.started(), f.attackerId());
            if (c.isPresent() && check(r, byId.get(r.contractId()), f) == null) {
                row = r;
                claim = c;
                break;
            }
        }
        if (row == null) {
            for (BoardTarget r : ordered) {
                if (check(r, byId.get(r.contractId()), f) == null) {
                    row = r;
                    claim = hits.claimCovering(r.id(), f.started(), f.attackerId());
                    break;
                }
            }
        }
        if (row == null) {
            row = ordered.get(0);
            reason = check(row, byId.get(row.contractId()), f);
        }
        Contract c = byId.get(row.contractId());
        if (reason != null) {
            reject(f, row, c, starter, reason, fight.assists().size());
            return true;
        }
        accept(fight, row, c, starter, claim);
        return true;
    }

    // ------------------------------------------------------------------ simulated hits (scope doc 11.1)

    /** The attack code a simulated hit carries. */
    public static final String SIMULATED = "SIMULATED";
    private static final java.util.concurrent.atomic.AtomicLong lastSimulatedId = new java.util.concurrent.atomic.AtomicLong();

    /** A merc picked for a simulated hit, in the panel's merc list. */
    public record SimMerc(long tornId, String name) { }

    /** Signed-up mercs to pick from for a simulated hit, A to Z. */
    public List<SimMerc> simulateMercs() {
        return mercs.findActive().stream().map(m -> new SimMerc(m.tornId(), name(m.name(), m.tornId())))
                .sorted(Comparator.comparing(SimMerc::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    /**
     * A simulated hit on a test contract: a made-up attack by the merc on the target, through the same
     * path as a real one (billing, claim, results line, control panel, invoice). Returns what happened,
     * starting with ❌ when it was refused.
     */
    public synchronized String simulate(Contract c, long rowId, long mercTornId, boolean stricken) {
        if (!c.test()) {
            return "❌ Only test contracts take simulated hits.";
        }
        if (!"ACTIVE".equals(c.status()) && !"PAUSED".equals(c.status())) {
            return "❌ " + c.ref() + " isn't running.";
        }
        BoardTarget row = targets.forContract(c.id()).stream().filter(t -> t.id() == rowId).findFirst().orElse(null);
        if (row == null) {
            return "❌ That target isn't on " + c.ref() + ".";
        }
        if (row.hitsRequired() != null && row.hitsDone() >= row.hitsRequired()) {
            return "❌ " + name(row.name(), row.tornId()) + " has no hits left.";
        }
        Merc m = mercs.findByTorn(mercTornId).filter(Merc::active).orElse(null);
        if (m == null) {
            return "❌ Pick a signed-up merc.";
        }
        Instant now = Instant.now();
        // Negative ids never clash with Torn's attack ids, and each one is new.
        long id = -lastSimulatedId.updateAndGet(prev -> Math.max(prev + 1, now.toEpochMilli()));
        TornAttack a = new TornAttack(id, SIMULATED, now.minusSeconds(20), now, m.tornId(), m.name(), m.factionId(),
                row.tornId(), row.name(), c.attack() == Attack.MUG ? "Mugged" : "Hospitalized", stricken,
                stricken ? 1 : null);
        accept(new TornAttack.Fight(a, List.of()), row, c, m, hits.claimCovering(row.id(), a.started(), m.tornId()));
        Thread.ofVirtual().start(boards::refresh);
        return "🧪 Simulated hit on " + name(row.name(), row.tornId()) + " by " + name(m.name(), m.tornId()) + ".";
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.contract.ContractClock> clock;

    /** Where an attack start sits against the contract's pause or end. */
    enum Stop { NONE, PAUSE_GRACE, END_GRACE, STOPPED }

    Stop stopAt(Contract c, Instant started) {
        Duration grace = Duration.ofSeconds(settings.claimLockSeconds());
        Optional<Instant> paused = contracts.pauseStartedFor(c, started);
        if (paused.isPresent()) {
            return paused.get() != Instant.MIN && started.isBefore(paused.get().plus(grace)) ? Stop.PAUSE_GRACE : Stop.STOPPED;
        }
        if (c.endedAt() != null && !c.endedAt().isAfter(started)) {
            return started.isBefore(c.endedAt().plus(grace)) ? Stop.END_GRACE : Stop.STOPPED;
        }
        return Stop.NONE;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.contract.TierSwitch> tierSwitch;

    /** Why this attack doesn't count towards this row, or null if it does (scope doc 7.2, 7.3). */
    String check(BoardTarget r, Contract c, TornAttack f) {
        // The attacker's faction as the attack log had it when they attacked.
        if (HitRules.ownFaction(c.factionTarget(), c.targetFactionId(), f.attackerFactionId())) {
            return HitRules.OWN_FACTION;
        }
        boolean wantHosp = contracts.attackAt(c, f.started()) == Attack.HOSPITALIZE;
        if (wantHosp ? !"Hospitalized".equalsIgnoreCase(f.result()) : !"Mugged".equalsIgnoreCase(f.result())) {
            return "wrong result for the attack type";
        }
        // An attack started a moment before the start still counts if it ended at or after it: the
        // hospitalisation or mug landed inside the window.
        boolean beforeStart = c.startsAt() != null && c.startsAt().isAfter(f.started())
                && (f.ended() == null || f.ended().isBefore(c.startsAt()));
        if (beforeStart || (c.endsAt() != null && !c.endsAt().isAfter(f.started()))) {
            return "outside the contract window";
        }
        // A claim the attacker already held when the contract was paused or ended still counts
        // until its lock runs out; everyone else is judged by when the attack started.
        // Anyone else gets the claim lock's length after the pause or end (they may be mid-attack).
        boolean keptClaim = hits.keptClaimCovers(r.id(), f.started(), f.attackerId());
        Stop stop = stopAt(c, f.started());
        if (stop == Stop.STOPPED && !keptClaim) {
            return "contract paused or ended";
        }
        boolean stoppedButCounts = stop != Stop.NONE;
        if (r.hitsRequired() != null && r.hitsDone() >= r.hitsRequired()) {
            return "no hits left on that target";
        }
        Optional<com.familyx.mercbot.board.BoardRules.Verdict> at = stoppedButCounts ? Optional.empty()
                : boards.verdictAt(r.id(), f.started());
        if (at.isPresent()) {
            // Started a moment too early on an "only if away" contract, but away long enough when it ended.
            if (at.get() == com.familyx.mercbot.board.BoardRules.Verdict.HIDDEN_ONLINE && awayWhenItEnded(r, f)) {
                return null;
            }
            return HitRules.rejectReason(at, r.hasOverride());
        }
        if (!stoppedButCounts && !r.hasOverride()) {
            // The board wasn't watching the target then (bot down or restarting, or the attack is older
            // than the saved log): its conditions can't be checked, so a leader decides.
            return HitRules.NO_RECORD;
        }
        // A kept claim or a requester override: check what doesn't change with an attack.
        if (!r.hasOverride() && !r.conditions().allowRevivable() && Boolean.TRUE.equals(r.revivable())) {
            return "target revivable";
        }
        if (!r.conditions().allowEarlyDischarge() && Boolean.TRUE.equals(r.earlyDischarge())) {
            return "target had early discharge";
        }
        return null;
    }

    /** From the target's last action, or (once that has moved on) from how the board saw them when it ended. */
    private boolean awayWhenItEnded(BoardTarget r, TornAttack f) {
        return com.familyx.mercbot.board.BoardRules.awayByTheEnd(r, f.started(), f.ended())
                || r.conditions().status() == com.familyx.mercbot.request.Choices.Status.AWAY && f.ended() != null
                && boards.verdictAt(r.id(), f.ended()).filter(v -> v == com.familyx.mercbot.board.BoardRules.Verdict.SHOW).isPresent();
    }

    // ------------------------------------------------------------------ accepted

    private void accept(TornAttack.Fight fight, BoardTarget row, Contract c, Merc starter, Optional<ClaimAt> claim) {
        TornAttack f = fight.finish();
        List<Tier> active = tiers.findActive();
        Tier contractTier = tiers.find(c.tierId()).orElseThrow();
        boolean merits = starter.meritsOk();
        boolean perk = perks.has(starter.factionId());
        boolean cap = !c.mercMe() && !row.hasOverride() && Boolean.TRUE.equals(row.revivable());
        boolean drain = !row.hasOverride() && Boolean.TRUE.equals(row.revivable()) && row.conditions().allowRevivable();
        Tier billed = HitRules.billedTier(active, contractTier, f.stricken(), merits, perk, cap, drain);
        String downgrade = HitRules.downgradeReason(contractTier, billed, f.stricken(), merits, perk, cap);
        long amount = billed.id() == contractTier.id() ? Pricing.discounted(c.unitPrice(), c.discountPct())
                : hits.priceAt(billed.id(), c.createdAt());
        // A Stricken (Gold) override: billed at that tier when the hit makes it, else as usual.
        Optional<Tier> above = row.hasOverride() ? targets.overrideTier(row.id()).flatMap(tiers::find)
                .filter(x -> x.id() != contractTier.id()) : Optional.empty();
        if (above.isPresent() && HitRules.billedTier(active, above.get(), f.stricken(), merits, perk, false, false).id()
                == above.get().id()) {
            billed = above.get();
            downgrade = HitRepository.STRICKEN_OVERRIDE;
            amount = tierSwitch.getObject().option(c, above.get()).perHit();
        }
        // What came off the list price, kept on the hit: the contract's tier and price can change later.
        long discountAmount = billed.id() == contractTier.id() ? c.unitPrice() - amount
                : above.isPresent() && billed.id() == above.get().id() ? above.get().pricePerHit() - amount : 0;
        Terms terms = hits.terms(c.id());
        long cut = HitRules.factionCut(amount, terms.factionCutPct());

        // Who was in the fight
        Map<Long, Long> attackOf = new HashMap<>(); // merc → their attack id
        List<Long> mercJoiners = new ArrayList<>();
        Set<Long> everyone = new HashSet<>();
        everyone.add(starter.tornId());
        int others = 0;
        for (TornAttack a : fight.assists()) {
            if (a.attackerId() == null || a.attackerId() == starter.tornId() || !everyone.add(a.attackerId())) {
                if (a.attackerId() == null) {
                    others++;
                }
                continue;
            }
            if (HitRules.ownFaction(c.factionTarget(), c.targetFactionId(), a.attackerFactionId())) {
                continue; // a merc in the target faction joined: left out, the others share their part
            }
            if (mercs.findByTorn(a.attackerId()).filter(Merc::active).isPresent()) {
                mercJoiners.add(a.attackerId());
                attackOf.put(a.attackerId(), a.id());
            } else {
                others++;
            }
        }
        attackOf.put(starter.tornId(), f.id());
        Long claimer = claim.map(ClaimAt::mercId).orElse(null);
        boolean claimerTookPart = claimer != null && everyone.contains(claimer);
        List<Share> shares = HitRules.split(amount - cut, starter.tornId(), mercJoiners, others, terms.starterPct(),
                claimer, claimerTookPart, terms.claimerNoShowPct());

        List<HitRepository.NewShare> toStore = new ArrayList<>();
        // A test contract's hit (scope doc 11.1) pays nobody: no shares, so nothing reaches payouts.
        for (Share s : c.test() ? List.<Share>of() : shares) {
            Long faction = mercs.findByTorn(s.mercId()).map(Merc::factionId).orElse(null);
            toStore.add(new HitRepository.NewShare(s.mercId(), faction, s.role().name(), attackOf.get(s.mercId()),
                    s.pct(), s.amount()));
        }
        // Hit Me: the requester pays the merc in Torn. Counted for stats, never invoiced or paid out.
        Optional<Long> hitId = hits.recordAccepted(row.id(), f, billed.id(), amount, claim.map(ClaimAt::id).orElse(null),
                downgrade, fight.assists().size(), toStore, row.hasOverride(), c.mercMe());
        if (hitId.isEmpty()) {
            return; // another faction's poll got it first
        }
        hits.setDiscount(hitId.get(), discountAmount);
        // This target's hits are done: once the hit is posted below, the contract completes if it was the last.
        boolean targetDone = row.hitsRequired() != null && row.hitsDone() + 1 >= row.hitsRequired();
        if (c.test()) {
            hits.markTest(hitId.get());
        }
        if (c.mercMe() && !c.test()) {
            for (Share s : shares) {
                Merc m = s.mercId() == starter.tornId() ? starter : mercs.findByTorn(s.mercId()).orElse(null);
                if (m != null) {
                    dms.send(m.discordId(), new EmbedBuilder().setColor(Panels.GOOD).setAuthor("HIT ME · " + c.ref())
                            .setTitle("🙋  Collect " + com.familyx.mercbot.discord.Money.full(s.amount()) + " from "
                                    + name(f.defenderName(), f.defenderId()))
                            .setDescription("Hit Me isn't invoiced by the bot. Ask **" + name(f.defenderName(), f.defenderId())
                                    + "** [" + f.defenderId() + "] to pay you directly in Torn.\n-# [Their profile ↗]"
                                    + "(https://www.torn.com/profiles.php?XID=" + f.defenderId() + ")")
                            .build());
                }
            }
        }
        claim.ifPresent(cl -> {
            if (claimerTookPart) {
                hits.judge(cl.id(), "HIT", true);
                hits.resetNoShows(cl.mercId());
            } else if (cl.attempted()) {
                hits.judge(cl.id(), "RELEASED", true); // the claimer attacked and failed: not a no-show
            } else if (c.test()) {
                hits.judge(cl.id(), "RELEASED", true); // a test contract never counts a no-show
            } else {
                // Another merc hit the target during the claimer's lock: the claimer is still paid
                // (their share above), but they weren't in the fight, so it's a no-show.
                hits.judge(cl.id(), "NOSHOW", false);
                noShow(cl.mercId(), cl.id());
            }
        });
        Integer hosp = f.result().equalsIgnoreCase("Hospitalized") ? hospitalSeconds(f) : null;
        if (hosp != null) {
            hits.setHospSeconds(hitId.get(), hosp);
        }

        // Tell everyone
        String target = name(f.defenderName(), f.defenderId());
        for (Share s : c.test() ? List.<Share>of() : shares) { // test hits DM nobody (scope doc 11.1)
            Merc m = s.mercId() == starter.tornId() ? starter : mercs.findByTorn(s.mercId()).orElse(null);
            if (m == null) {
                continue;
            }
            if (!m.available() && mercs.availabilityReminderDue(m.tornId(), settings.availabilityOffHours())) {
                dms.send(m.discordId(), com.familyx.mercbot.discord.Dms.Clean.whenOr("AVAIL_OFF", "merc:" + m.tornId(), java.time.Duration.ofHours(24)),
                        new EmbedBuilder().setColor(Panels.WARN).setAuthor("AVAILABILITY")
                        .setTitle("🔴  Your availability is off, so you're not getting pings")
                        .setDescription("Your hit still counts. Turn availability on to hear about new contracts and "
                                + "targets coming back.")
                        .build(), net.dv8tion.jda.api.components.actionrow.ActionRow.of(
                        net.dv8tion.jda.api.components.buttons.Button.success(
                                com.familyx.mercbot.discord.CustomId.of("availon", "on"), "Turn availability on")
                                .withEmoji(net.dv8tion.jda.api.entities.emoji.Emoji.fromUnicode("🟢"))));
            }
            if (m.dmPref() == DmPref.EVERY_HIT) {
                hitDms.getObject().hitAccepted(m.tornId(), m.discordId(), c.id()); // one message per contract (DM cleanup)
            }
            if (m.dmPref() != DmPref.HOURLY) {
                hits.markNotified(hitId.get(), m.tornId());
            }
        }
        int n = contracts.targetCount(c.id());
        String verb = "Mugged".equalsIgnoreCase(f.result()) ? "mugged" : "hospitalized";
        int joiners = mercJoiners.size() + others;
        var progress = hits.breakdown(c.id());
        feed.post(c, "✅ **" + c.ref() + " · " + feed.targetName(c, n) + "** · " + target + " [" + f.defenderId() + "] "
                + verb + " by **" + name(starter.name(), starter.tornId()) + "**"
                + (joiners == 0 ? "" : " + " + joiners + (joiners == 1 ? " joiner" : " joiners"))
                + "\n-# " + billed.name() + (downgrade == null ? "" : " (" + downgrade + ")")
                + (hosp == null ? "" : " · " + duration(hosp) + " in hospital")
                + (n > 1 ? " · " + progress.targetsHit() + " of " + n + " targets hit" : "")
                + stopNote(c, row, f));
        panels.refresh(c.id());
        if (targetDone) {
            // Completed now rather than at the clock's next minute, after this hit's own line.
            try {
                clock.getObject().completeFinished();
            } catch (Exception e) {
                log.debug("Couldn't complete {} straight away: {}", c.ref(), e.getMessage());
            }
        }
    }

    private EmbedBuilder base(Contract c, String author) {
        return new EmbedBuilder().setAuthor(author + " · " + c.ref() + " · "
                + feed.targetName(c, contracts.targetCount(c.id())).toUpperCase());
    }

    private net.dv8tion.jda.api.entities.MessageEmbed acceptedEmbed(Contract c, TornAttack f, String target, Tier billed,
                                                                    Tier contractTier, String downgrade, long amount,
                                                                    Share s, Integer hosp) {
        String verb = "Mugged".equalsIgnoreCase(f.result()) ? "mugged" : "hospitalized";
        String why = switch (s.role()) {
            case STARTER -> s.pct().compareTo(java.math.BigDecimal.valueOf(100)) >= 0 ? "100% · solo"
                    : pct(s) + " · started the fight";
            case ASSIST -> pct(s) + " · joined";
            case CLAIMER -> pct(s) + " · your claim";
            case HITTER -> pct(s) + " · hit a claimed target";
        };
        EmbedBuilder eb = base(c, "HIT ACCEPTED")
                .setColor(downgrade == null ? Panels.GOOD : Panels.WARN)
                .setTitle("✅  " + target + " [" + f.defenderId() + "] " + verb
                        + (downgrade == null ? "" : " · billed at " + billed.name()));
        List<String> lines = new ArrayList<>();
        if (downgrade != null) {
            lines.add("⚡ " + capitalise(downgrade) + ", so this hit is billed at " + billed.name() + ", not "
                    + contractTier.name() + ".");
        }
        if (s.role() == HitRules.Role.CLAIMER && f.attackerId() != null && s.mercId() != f.attackerId()) {
            lines.add("You didn't join this fight, so your claim counts as a no-show.");
        }
        if (!lines.isEmpty()) {
            eb.setDescription(String.join("\n", lines));
        }
        boolean discounted = billed.id() == contractTier.id() && c.discountPct() != null && c.discountPct().signum() > 0;
        eb.addField(Panels.tierIcon(billed) + "  Billed", billed.name() + "\n-# " + Money.full(amount)
                        + (discounted ? " (" + c.discountPct().stripTrailingZeros().toPlainString() + "% off)" : ""), true)
                .addField("💰  Your share", Money.full(s.amount()) + "\n-# " + why, true)
                .addField("Mugged".equalsIgnoreCase(f.result()) ? "💸  Mugged" : "🏥  Hospital",
                        (hosp == null ? "–" : duration(hosp)) + "\n-# " + TIME.format(f.started()) + " TCT", true)
                .addField("", "-# Pending until the requester pays · [Attack log ↗](" + ATTACK_LOG + f.code() + ")",
                        false);
        return eb.build();
    }

    /** " · within the pause grace", " · claimed before the end" and so on; "" for an ordinary hit. */
    private String stopNote(Contract c, BoardTarget row, TornAttack f) {
        Stop stop = stopAt(c, f.started());
        if (stop == Stop.NONE) {
            return "";
        }
        boolean pause = stop == Stop.PAUSE_GRACE || stop == Stop.STOPPED && contracts.pausedAt(c, f.started());
        if (stop == Stop.STOPPED) { // only accepted through a claim kept from before the stop
            return " · claimed before the " + (pause ? "pause" : "end");
        }
        return " · within the " + (pause ? "pause" : "end") + " grace";
    }

    // ------------------------------------------------------------------ rejected

    private void reject(TornAttack f, BoardTarget row, Contract c, Merc starter, String reason, int joiners) {
        Optional<Long> hitId = hits.insert(row.id(), f, null, null, null, null, false, reason, null, joiners);
        if (hitId.isEmpty()) {
            return;
        }
        String target = name(f.defenderName(), f.defenderId());
        dms.send(starter.discordId(), com.familyx.mercbot.discord.Dms.Clean.after("HIT_REJECTED", java.time.Duration.ofHours(24)), base(c, "HIT REJECTED").setColor(Panels.BAD)
                .setTitle("✖️  " + target + " [" + f.defenderId() + "] wasn't billed")
                .setDescription(explain(reason, c, f) + "\n-# [Attack log ↗](" + ATTACK_LOG + f.code() + ")").build());
        int n = contracts.targetCount(c.id());
        feed.post(c, "✖️ **" + c.ref() + " · " + feed.targetName(c, n) + "** · " + target + " [" + f.defenderId() + "] by **"
                + name(starter.name(), starter.tornId()) + "** · rejected\n-# " + reason);
    }

    private String explain(String reason, Contract c, TornAttack f) {
        return switch (reason) {
            case "wrong result for the attack type" -> "This contract needs a "
                    + (contracts.attackAt(c, f.started()) == Attack.MUG ? "mug" : "hospitalization") + ", but the result was **" + f.result() + "**.";
            case "status condition not met" -> "The target didn't meet the contract's status condition (**"
                    + c.conditions().statusLabel() + "**) when you attacked.";
            case "target revivable" -> "The target was **revivable**, and this contract skips revivable targets.";
            case "target had early discharge" -> "The target had **early discharge**, and this contract skips them.";
            case "outside the contract window" -> "The attack started **outside the contract's time window**.";
            case "contract paused or ended" -> "The contract was **paused or had ended** when you attacked.";
            case "no hits left on that target" -> "That target had **no hits left** on this contract.";
            case HitRules.OWN_FACTION -> "You were in **" + c.targetFactionName() + "** when you attacked, and this "
                    + "contract is on " + c.targetFactionName() + ", so the hit isn't billed or paid. Hits on your own "
                    + "faction don't count; they're listed on the requester's invoice so it can be settled inside the faction.";
            default -> capitalise(reason) + ".";
        };
    }

    // ------------------------------------------------------------------ claims

    /**
     * Expired claims the attack log has been read past without a hit from the claimer: no-shows
     * (scope doc 5.6). Released claims with no matched hit were hit by someone outside the service.
     */
    public void judgeClaims(Instant readUpTo) {
        for (ClaimAt c : hits.expiredUnjudged(readUpTo)) {
            hits.judge(c.id(), "NOSHOW", false);
            noShow(c.mercId(), c.id());
        }
        hits.settleReleased(readUpTo);
    }

    private void noShow(long mercId, long claimId) {
        hits.addNoShow(mercId, claimId);
        int run = hits.bumpNoShows(mercId);
        int limit = settings.claimCooldownNoShows();
        if (run < limit) {
            alertLeaders(mercId);
            return;
        }
        Instant until = Instant.now().plus(Duration.ofMinutes(settings.claimCooldownMinutes()));
        hits.startCooldown(mercId, until);
        mercs.findByTorn(mercId).ifPresent(m -> dms.send(m.discordId(), com.familyx.mercbot.discord.Dms.Clean.when("COOLDOWN", "merc:" + mercId),
                new EmbedBuilder().setColor(Panels.WARN)
                .setAuthor("CLAIMS")
                .setTitle("⏳  Claim cooldown until " + DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC)
                        .format(until) + " TCT")
                .setDescription("Your last " + limit + " claims ended without you in the fight"
                        + hits.targetNameForClaim(claimId).map(t -> " (the latest: " + t + ")").orElse("")
                        + ". You can't claim for " + settings.claimCooldownMinutes() + " minutes. Attack still works.")
                .build()));
        alertLeaders(mercId);
    }

    /** The leader alert card once a merc passes the no-show setting (scope doc 5.6). */
    private void alertLeaders(long mercId) {
        try {
            suspensions.getObject().noShowRecorded(mercId);
        } catch (Exception e) {
            log.warn("No-show alert for {} failed: {}", mercId, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Hospital time from the target's status straight after the hit (scope doc 10.4). */
    private Integer hospitalSeconds(TornAttack f) {
        if (SIMULATED.equals(f.code())) {
            return null; // a simulated hit (scope doc 11.1) never put anyone in hospital
        }
        if (!hospitalStillThisHit(f.ended(), Instant.now())) {
            return null; // read late (re-read or a leader's check): their status now may be a later stay
        }
        try {
            var status = pool.call(Scope.any(), "/user/" + f.defenderId() + "/profile", Map.of())
                    .path("profile").path("status");
            if (!"Hospital".equalsIgnoreCase(status.path("state").asText(""))) {
                return null;
            }
            long until = status.path("until").asLong(0);
            Instant from = f.ended() == null ? Instant.now() : f.ended();
            long secs = until - from.getEpochSecond();
            return secs > 0 ? (int) secs : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** How soon after the hit the target's status still shows that hit's hospital stay. */
    static final java.time.Duration HOSP_READ_WITHIN = java.time.Duration.ofMinutes(5);

    /** Whether the target's status now can be trusted for this hit's hospital time. */
    public static boolean hospitalStillThisHit(Instant ended, Instant now) {
        return ended == null || !ended.plus(HOSP_READ_WITHIN).isBefore(now);
    }

    static String duration(int seconds) {
        long m = seconds / 60;
        return m < 60 ? m + "m" : (m / 60) + "h " + (m % 60) + "m";
    }

    private static String pct(Share s) {
        return s.pct().stripTrailingZeros().toPlainString() + "%";
    }

    private static String name(String name, long id) {
        return name == null ? "Player " + id : name;
    }

    private static String capitalise(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
