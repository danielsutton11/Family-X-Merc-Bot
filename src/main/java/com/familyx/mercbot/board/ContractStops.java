package com.familyx.mercbot.board;

import com.familyx.mercbot.board.ClaimRepository.Kept;
import com.familyx.mercbot.contract.ResultsFeed;
import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.tier.TierRepository;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What happens around a pause or an end, whoever does it: claims already held stay live until
 * their lock runs out (and their holders are told), the contract's targets are taken out of pings,
 * and the tier's mercs get a "paused" or "ended" ping.
 *
 * <p>Call {@link #beforeStop} before changing the status (so the board never releases those
 * claims in between), then {@link #afterStop} once the change went through, passing the contract
 * as it was before the change. Notifications only go out if it was live then.
 */
@Service
public class ContractStops {

    private static final Logger log = LoggerFactory.getLogger(ContractStops.class);
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);

    private final ClaimRepository claims;
    private final PingService pings;
    private final MercRepository mercs;
    private final TierRepository tiers;
    private final ContractRepository contracts;
    private final ResultsFeed feed;
    private final Dms dms;
    private final com.familyx.mercbot.settings.BotSettings settings;

    public ContractStops(ClaimRepository claims, PingService pings, MercRepository mercs, TierRepository tiers,
                         ContractRepository contracts, ResultsFeed feed, Dms dms,
                         com.familyx.mercbot.settings.BotSettings settings) {
        this.settings = settings;
        this.claims = claims;
        this.pings = pings;
        this.mercs = mercs;
        this.tiers = tiers;
        this.contracts = contracts;
        this.feed = feed;
        this.dms = dms;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.jdbc.core.simple.JdbcClient jdbc;
    @org.springframework.beans.factory.annotation.Autowired
    private TargetRepository targetRepo;

    /** A pause takes back every one-off hit (override) not used yet; returns "2 overrides removed" or "". */
    String dropOverrides(long contractId) {
        int n = jdbc.sql("""
                        DELETE FROM target_override WHERE used_hit_id IS NULL
                          AND contract_target_id IN (SELECT id FROM contract_target WHERE contract_id = ?)""")
                .param(contractId).update();
        if (n > 0) {
            targetRepo.releaseOneOffsOn(contractId);
        }
        return n == 0 ? "" : n + (n == 1 ? " override" : " overrides") + " removed";
    }

    private static String join(String a, String b) {
        return a.isEmpty() ? b : b.isEmpty() ? a : a + " · " + b;
    }

    /** Before pausing or ending: open claims on the contract are kept. */
    public void beforeStop(long contractId) {
        claims.markKept(contractId);
    }

    /**
     * After the pause or end went through: withdraws pings, tells claimers and mercs. Returns a
     * note for the feed line ("1 claim still live until 01:40 TCT"), or "" when no claims are held.
     *
     * @param by who did it, for the claimer's DM ("the requester", "a leader", "the bot")
     */
    public String afterStop(Contract c, boolean ended, String by) {
        String removed = ended ? "" : dropOverrides(c.id());
        String note = removed;
        try {
            Set<Integer> tierIds = new LinkedHashSet<>();
            tierIds.add(c.tierId());
            tierIds.addAll(pings.withdraw(c.id()));
            List<Kept> kept = claims.keptOpen(c.id());
            String claimNote = liveNote(kept);
            note = join(claimNote, removed);
            if (!wasLive(c, Instant.now())) {
                return note; // not started yet, or already paused: nobody needs telling
            }
            String title = feed.targetName(c, contracts.targetCount(c.id()));
            for (Kept k : kept) {
                tellClaimer(c, title, k, ended, by);
            }
            String graceUntil = HM.format(Instant.now().plusSeconds(settings.claimLockSeconds()));
            String detail = claimNote.isEmpty() ? "" : capitalise(claimNote) + " (claimed before the " + (ended ? "end" : "pause") + ")";
            for (int id : c.test() ? java.util.Set.<Integer>of() : tierIds) {
                tiers.find(id).ifPresent(t -> pings.stopped(t, c.ref(), title, ended, graceUntil, detail));
            }
        } catch (Exception e) {
            log.warn("After stopping {}: {}", c.ref(), e.getMessage());
        }
        return note;
    }

    /**
     * Whether the contract was live when it was stopped, judged on the contract as it was before
     * the status change. A scheduled contract that hasn't started, or one that was already paused
     * when it's ended, gets no pause or end notifications.
     */
    public static boolean wasLive(Contract before, Instant now) {
        return before.running(now);
    }

    /** After a resume: claims go back to normal and its targets can be pinged again. */
    public void resumed(long contractId) {
        claims.clearKept(contractId);
        pings.resumed(contractId);
    }

    /** "1 claim still live until 01:40 TCT", or "" when no kept claims are open. */
    public String liveNote(long contractId) {
        return liveNote(claims.keptOpen(contractId));
    }

    private static String liveNote(List<Kept> kept) {
        if (kept.isEmpty()) {
            return "";
        }
        Instant last = kept.stream().map(Kept::expiresAt).filter(java.util.Objects::nonNull)
                .max(Instant::compareTo).orElse(null);
        return kept.size() + (kept.size() == 1 ? " claim" : " claims") + " still live"
                + (last == null ? "" : " until " + HM.format(last) + " TCT");
    }

    private void tellClaimer(Contract c, String title, Kept k, boolean ended, String by) {
        mercs.findByTorn(k.mercId()).ifPresent(m -> {
            String target = "[" + (k.targetName() == null ? "Player " + k.targetTornId() : k.targetName())
                    + "](https://www.torn.com/profiles.php?XID=" + k.targetTornId() + ") [" + k.targetTornId() + "]";
            String lock = k.lockStartsAt() == null || k.expiresAt() == null ? "until your lock ends"
                    : "your lock runs **" + HMS.format(k.lockStartsAt()) + " – " + HMS.format(k.expiresAt()) + " TCT**";
            dms.send(m.discordId(), Dms.Clean.after("CLAIM_KEPT", Duration.ofHours(1)), new EmbedBuilder()
                    .setColor(Panels.WARN)
                    .setAuthor("CONTRACT " + c.ref() + " · " + (ended ? "ENDED" : "PAUSED"))
                    .setTitle((ended ? "⏹️  " : "⏸️  ") + c.ref() + " · " + title + " was " + (ended ? "ended" : "paused")
                            + " by " + by)
                    .setDescription("Your claim on **" + target + "** still stands, so your hit will still count, even if you "
                            + "don't see this until after you've attacked: " + lock + ".\n-# "
                            + (ended ? "Nobody else can hit this target now it's ended."
                            : "Nobody else can hit this target while it's paused."))
                    .build());
        });
    }

    private static String capitalise(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
