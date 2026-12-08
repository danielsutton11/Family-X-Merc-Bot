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

    @Scheduled(fixedDelay = 30_000, initialDelay = 45_000)
    public void tick() {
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
        Instant through = readThrough(active.size());
        if (through != null) {
            try {
                invoices.getObject().issueReadyFinals(through);
            } catch (Exception e) {
                log.warn("Couldn't send final invoices: {}", e.getMessage());
            }
        }
        if (anyRead) {
            // Claims whose lock ended more than a fight-length ago are settled. A faction whose log can't be
            // read (no leader key with faction access) doesn't hold everyone else's claims up.
            hits.judgeClaims(started.minusSeconds(300)); // a fight only shows in the log once it ends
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
        long newest = cursor;
        boolean complete = false;
        for (int page = 0; page < MAX_PAGES; page++) {
            JsonNode res = pool.call(Scope.faction(factionId), "/faction/attacks",
                    Map.of("from", Long.toString(from), "sort", "ASC", "limit", Integer.toString(PAGE)));
            List<TornAttack> batch = TornAttack.parse(res.path("attacks"));
            if (batch.isEmpty()) {
                complete = true;
                break;
            }
            batch.forEach(a -> combined.putIfAbsent(a.id(), a));
            long last = batch.stream().mapToLong(a -> a.started().getEpochSecond()).max().orElse(from);
            newest = Math.max(newest, last);
            if (batch.size() < PAGE || last <= from) {
                complete = true;
                break;
            }
            from = last;
        }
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
}
