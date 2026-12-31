package com.familyx.mercbot.hit;

import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.faction.FamilyFactionRepository.FamilyFaction;
import com.familyx.mercbot.settings.SettingsRepository;
import com.familyx.mercbot.torn.TornKeyPool;
import com.familyx.mercbot.torn.TornKeyPool.Scope;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads each family faction's attack log every 30 s (scope doc 10.4) with that faction's leader
 * key, combines every faction's rows (a joiner from another family faction only shows in their own
 * faction's log), and hands them to {@link HitService}. Each faction keeps a cursor in settings, so
 * a redeploy picks up where it left off; it re-reads a few minutes back because a fight only
 * shows once it ends, and already-recorded attacks are skipped.
 */
@Component
public class AttackPoller {

    private static final Logger log = LoggerFactory.getLogger(AttackPoller.class);
    private static final long OVERLAP_S = 300;
    private static final int PAGE = 100;
    private static final int MAX_PAGES = 5;
    /** With no running contracts, never read further back than this. */
    private static final long IDLE_LOOKBACK_S = 3600;
    /** A cursor this far behind is logged as a stall. */
    private static final long STALL_S = 900;

    private final FamilyFactionRepository factions;
    private final TornKeyPool pool;
    private final HitService hits;
    private final SettingsRepository settings;
    private final Map<Long, Instant> lastWarned = new ConcurrentHashMap<>();
    private final Map<Long, Instant> lastStallWarned = new ConcurrentHashMap<>();
    private final org.springframework.jdbc.core.simple.JdbcClient jdbc;
    /** Per faction: when its log stopped being read in full (cleared once it is again). */
    private final Map<Long, Instant> blockedSince = new ConcurrentHashMap<>();
    private final Map<Long, Instant> lastHeldAlert = new ConcurrentHashMap<>();
    /** How long a faction's log can go unread, with final invoices waiting, before leaders are told. */
    static final java.time.Duration HELD_ALERT_AFTER = java.time.Duration.ofMinutes(30);
    static final java.time.Duration HELD_ALERT_EVERY = java.time.Duration.ofHours(6);
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.discord.KeyAlerts> keyAlerts;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.board.ClaimDrops> claimDrops;
    /** Per faction: every fight that ended before this has been read and processed. */
    private final Map<Long, Instant> readThrough = new ConcurrentHashMap<>();
    private final org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.payment.InvoiceService> invoices;

    public AttackPoller(FamilyFactionRepository factions, TornKeyPool pool, HitService hits, SettingsRepository settings,
                        org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.payment.InvoiceService> invoices,
                        org.springframework.jdbc.core.simple.JdbcClient jdbc) {
        this.jdbc = jdbc;
        this.invoices = invoices;
        this.factions = factions;
        this.pool = pool;
        this.hits = hits;
        this.settings = settings;
    }

    /** How far back the slower re-read goes, to catch attacks Torn's log showed late. */
    static final long DEEP_LOOKBACK_S = 3600;
    /** Page limit for the re-read: an hour of a busy faction's log. */
    private static final int DEEP_MAX_PAGES = 20;

    @Scheduled(fixedDelay = 30_000, initialDelay = 45_000)
    public synchronized void tick() {
        if (!needed()) {
            return; // nothing a hit could count towards: no Torn calls (the read floor covers the gap)
        }
        Instant started = Instant.now();
        boolean anyRead = false;
        Map<Long, TornAttack> combined = new java.util.LinkedHashMap<>();
        List<Long> complete = new java.util.ArrayList<>();
        List<FamilyFaction> active = factions.findActive();
        for (FamilyFaction f : active) {
            try {
                if (poll(f.tornFactionId(), combined)) {
                    complete.add(f.tornFactionId());
                }
                anyRead = true;
            } catch (Exception e) {
                Instant last = lastWarned.get(f.tornFactionId());
                if (last == null || last.isBefore(started.minusSeconds(3600))) {
                    lastWarned.put(f.tornFactionId(), started);
                    log.warn("Couldn't read the attack log for faction {} (needs a leader key with faction API access): {}",
                            f.tornFactionId(), e.getMessage());
                }
            }
        }
        // Fights that only just ended wait a pass, so every faction's log has them; the overlap re-reads them.
        Instant settled = started.minusSeconds(20);
        hits.process(new java.util.ArrayList<>(combined.values()), settled);
        complete.forEach(f -> readThrough.put(f, settled));
        readThrough.keySet().retainAll(active.stream().map(FamilyFaction::tornFactionId).toList());
        for (FamilyFaction f : active) {
            if (complete.contains(f.tornFactionId())) {
                blockedSince.remove(f.tornFactionId());
            } else {
                blockedSince.putIfAbsent(f.tornFactionId(), started);
            }
        }
        blockedSince.keySet().retainAll(active.stream().map(FamilyFaction::tornFactionId).toList());
        Instant through = readThrough(active.size());
        if (through == null) {
            warnIfFinalsHeld(active, started);
        } else {
            try {
                invoices.getObject().issueReadyFinals(through);
            } catch (Exception e) {
                log.warn("Couldn't send final invoices: {}", e.getMessage());
            }
        }
        if (anyRead) {
            // Claims whose lock ended more than a fight-length ago are settled. A faction whose log can't be
            // read (no leader key with faction access) doesn't hold everyone else's claims up.
            try {
                claimDrops.getObject().sendDue(settled, HitRepository.CLAIM_GRACE);
            } catch (Exception e) {
                log.warn("Couldn't send claim notices: {}", e.getMessage());
            }
            hits.judgeClaims(started.minusSeconds(300)); // a fight only shows in the log once it ends
        }
    }

    /**
     * Whether the attack logs need reading: a contract is live or paused, or starts within 15 minutes
     * (claims open early), a final invoice is waiting, a contract ended in the last 30 minutes
     * (grace, kept claims and the 5-minute re-read), or a claim is still waiting to be judged.
     */
    public boolean needed() {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM contract WHERE status IN ('ACTIVE', 'PAUSED')
                                         AND (starts_at IS NULL OR starts_at <= now() + interval '15 minutes'))
                            OR EXISTS (SELECT 1 FROM contract WHERE final_pending)
                            OR EXISTS (SELECT 1 FROM contract WHERE ended_at > now() - interval '30 minutes')
                            OR EXISTS (SELECT 1 FROM claim WHERE outcome IS NULL OR notice_due)""")
                .query(Boolean.class).single();
    }

    /** Tells leaders when a faction's unreadable log has been holding up final invoices for a while. */
    private void warnIfFinalsHeld(List<FamilyFaction> active, Instant now) {
        boolean finalsWaiting = jdbc.sql("SELECT EXISTS (SELECT 1 FROM contract WHERE final_pending)")
                .query(Boolean.class).single();
        if (!finalsWaiting) {
            return;
        }
        for (FamilyFaction f : active) {
            Instant since = blockedSince.get(f.tornFactionId());
            if (since == null || since.isAfter(now.minus(HELD_ALERT_AFTER))) {
                continue;
            }
            Instant last = lastHeldAlert.get(f.tornFactionId());
            if (last != null && last.isAfter(now.minus(HELD_ALERT_EVERY))) {
                continue;
            }
            lastHeldAlert.put(f.tornFactionId(), now);
            try {
                keyAlerts.getObject().finalsHeld(f, since);
            } catch (Exception e) {
                log.warn("Couldn't alert leaders that finals are held by {}: {}", f.name(), e.getMessage());
            }
        }
    }

    /**
     * The point every family faction's attack log has been read up to, or null while one of them
     * hasn't been read in full yet (no key, Torn errors, or a backlog bigger than one pass).
     */
    private Instant readThrough(int factionCount) {
        if (readThrough.size() < factionCount) {
            return null;
        }
        return readThrough.values().stream().min(Instant::compareTo).orElse(null);
    }

    /** When the oldest contract still collecting hits was created (epoch seconds): running, or ended with its final invoice held. */
    private java.util.Optional<Long> oldestRunningContract() {
        return java.util.Optional.ofNullable(jdbc.sql("""
                        SELECT extract(epoch FROM min(created_at))::bigint FROM contract
                        WHERE status IN ('ACTIVE', 'PAUSED') OR final_pending""")
                .query(Long.class).single());
    }

    /**
     * Every 10 minutes, each faction's last hour is read again. Torn's log sometimes shows an attack
     * late (seen around its midnight reset), after the 30-second pass has moved past it; this picks
     * those up. Hits already recorded are skipped, so nothing is counted twice. The cursor isn't moved.
     */
    @Scheduled(fixedDelay = 600_000, initialDelay = 300_000)
    public synchronized void reread() {
        if (!needed()) {
            return;
        }
        long now = Instant.now().getEpochSecond();
        long floor = oldestRunningContract().map(t -> t - OVERLAP_S).orElse(now - IDLE_LOOKBACK_S);
        long from = Math.max(floor, now - DEEP_LOOKBACK_S);
        Map<Long, TornAttack> combined = new java.util.LinkedHashMap<>();
        for (FamilyFaction f : factions.findActive()) {
            try {
                read(f.tornFactionId(), from, null, DEEP_MAX_PAGES, combined);
            } catch (Exception e) {
                log.info("Re-read of the attack log for faction {} failed: {}", f.tornFactionId(), e.getMessage());
            }
        }
        int found = hits.process(new java.util.ArrayList<>(combined.values()), Instant.now().minusSeconds(20));
        if (found > 0) {
            log.warn("Re-read of the attack logs found {} hit(s) the regular pass missed", found);
        }
    }

    /**
     * Reads one faction's log between two times (epoch seconds; {@code to} null for up to now) and
     * runs what it finds through the usual checks. Used to look up one attack a leader says was
     * missed. Returns the attacks read.
     */
    public synchronized List<TornAttack> lookBack(long factionId, long from, long to) throws Exception {
        Map<Long, TornAttack> combined = new java.util.LinkedHashMap<>();
        read(factionId, from, to, DEEP_MAX_PAGES, combined);
        List<TornAttack> batch = new java.util.ArrayList<>(combined.values());
        hits.process(batch, Instant.now().minusSeconds(20));
        return batch;
    }

    private record Read(boolean complete, long newest) { }

    /** Reads one faction's log into {@code combined}; true if it was read right up to now. */
    private boolean poll(long factionId, Map<Long, TornAttack> combined) throws Exception {
        String key = "attacks.cursor." + factionId;
        long now = Instant.now().getEpochSecond();
        long cursor = settings.get(key, Long.class).orElse(now - 120);
        // Never look further back than the oldest contract still collecting hits (or an hour when
        // there's none): a stale cursor (e.g. from before a reset) would otherwise ask Torn for
        // weeks-old attacks and, if Torn returns nothing for those, never move on.
        long floor = oldestRunningContract().map(t -> t - OVERLAP_S).orElse(now - IDLE_LOOKBACK_S);
        long from = Math.max(floor, cursor - OVERLAP_S);
        Read r = read(factionId, from, null, MAX_PAGES, combined);
        long newest = Math.max(cursor, r.newest());
        boolean complete = r.complete();
        if (complete) {
            // Read right up to now: move on even if nothing new came back, so an empty read
            // never leaves the cursor stuck in the past. The overlap re-reads the last minutes.
            newest = Math.max(newest, now - OVERLAP_S);
        }
        if (newest != cursor) {
            settings.put(key, newest, null);
        }
        if (newest < now - STALL_S) {
            Instant last = lastStallWarned.get(factionId);
            if (last == null || last.isBefore(Instant.now().minusSeconds(3600))) {
                lastStallWarned.put(factionId, Instant.now());
                log.warn("Attack log for faction {} is {} minutes behind (read up to {})", factionId,
                        (now - newest) / 60, Instant.ofEpochSecond(newest));
            }
        }
        return complete;
    }

    /**
     * Reads attacks that started from {@code from} (epoch seconds) up to {@code to} (or now), at most
     * {@code maxPages} pages. Complete means everything up to {@code to} (or now) was read.
     */
    private Read read(long factionId, long from, Long to, int maxPages, Map<Long, TornAttack> combined) throws Exception {
        long newest = from;
        boolean complete = false;
        // The first page starts from a time. Torn's "from" returns attacks strictly after it, so later
        // pages go by attack id instead (sortby=id): ids are unique, so a page break can never land
        // part-way through a busy second and skip the rest of it.
        Long afterId = null;
        for (int page = 0; page < maxPages; page++) {
            Map<String, String> params = afterId == null
                    ? Map.of("from", Long.toString(from), "sort", "ASC", "limit", Integer.toString(PAGE))
                    : Map.of("sortby", "id", "from", Long.toString(afterId), "sort", "ASC",
                    "limit", Integer.toString(PAGE));
            JsonNode res = pool.call(Scope.faction(factionId), "/faction/attacks", params);
            List<TornAttack> batch = TornAttack.parse(res.path("attacks"));
            if (batch.isEmpty()) {
                complete = true;
                break;
            }
            int added = 0;
            boolean pastTo = false;
            for (TornAttack a : batch) {
                if (to != null && a.started().getEpochSecond() > to) {
                    pastTo = true;
                    continue;
                }
                if (combined.putIfAbsent(a.id(), a) == null) {
                    added++;
                }
            }
            newest = Math.max(newest, batch.stream().mapToLong(a -> a.started().getEpochSecond()).max().orElse(from));
            if (batch.size() < PAGE || pastTo) {
                complete = true;
                break;
            }
            long maxId = batch.stream().mapToLong(TornAttack::id).max().orElseThrow();
            if (added == 0 || (afterId != null && maxId <= afterId)) {
                // No progress: shouldn't happen with id paging, but never loop on the same page or
                // report the log as read in full when it may not be.
                log.warn("Attack log for faction {} stopped moving at attack {}; some attacks may be missed",
                        factionId, maxId);
                break;
            }
            afterId = maxId;
        }
        return new Read(complete, newest);
    }
}
