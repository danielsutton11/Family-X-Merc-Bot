package com.familyx.mercbot.board;

import com.familyx.mercbot.board.BoardRules.Verdict;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.request.Choices.Status;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/**
 * Claims that end without the claimer choosing to: closes them with the reason and tells the
 * claimer. Most are told straight away. When the target was hit, or the lock ran out, the claimer
 * may be the one who hit them, so those wait until the attack log has been read past it and are
 * dropped if the claimer took part or another merc's hit settled the claim (the hit DM covers that).
 */
@Service
public class ClaimDrops {

    private static final Logger log = LoggerFactory.getLogger(ClaimDrops.class);
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    public enum Reason {
        ACTIVE("came online"), OFFLINE("went offline"), REVIVABLE("became revivable"),
        EARLY_DISCHARGE("early discharge"), ABROAD("went abroad"), HOSPITAL("back in hospital or jail"),
        NOT_AT_START("not hittable at the start"), REMOVED("taken off the contract"), ENDED("contract ended"),
        /** Ended by hand, before its end time: hits started just after still count. */
        STOPPED("contract ended"),
        PAUSED("contract paused"), UNAVAILABLE("can't be attacked"), CLAIMS_OFF("claims switched off"),
        /** Told once the attack log has been read. */
        HIT("hit by someone else"), LOCK_ENDED("lock ran out");

        private final String label;

        Reason(String label) {
            this.label = label;
        }

        boolean waitsForLog() {
            return this == HIT || this == LOCK_ENDED;
        }
    }

    /** The reason in a merc's claim history; claims dropped before reasons were kept have none. */
    public static String label(String reason) {
        if (reason == null) {
            return "target left the board";
        }
        try {
            return Reason.valueOf(reason).label;
        } catch (IllegalArgumentException e) {
            return "target left the board";
        }
    }

    private record Claimed(long mercId, String target, long targetTornId, String ref, boolean test) { }

    private final JdbcClient jdbc;
    private final MercRepository mercs;
    private final Dms dms;
    private final com.familyx.mercbot.settings.BotSettings settings;

    public ClaimDrops(JdbcClient jdbc, MercRepository mercs, Dms dms,
                      com.familyx.mercbot.settings.BotSettings settings) {
        this.settings = settings;
        this.jdbc = jdbc;
        this.mercs = mercs;
        this.dms = dms;
    }

    /** The condition a target fails, as a reason. */
    static Reason reasonFor(Verdict v) {
        return switch (v) {
            case HIDDEN_ONLINE -> Reason.ACTIVE;
            case HIDDEN_OFFLINE -> Reason.OFFLINE;
            case HIDDEN_REVIVABLE -> Reason.REVIVABLE;
            case HIDDEN_EARLY_DISCHARGE -> Reason.EARLY_DISCHARGE;
            case HIDDEN_TRAVELLING -> Reason.ABROAD;
            case PAUSED -> Reason.PAUSED;
            case DONE -> Reason.HIT;
            default -> Reason.UNAVAILABLE;
        };
    }

    /** Why a target that's no longer on any running contract's list went. */
    Reason reasonGone(long targetRowId) {
        return jdbc.sql("""
                        SELECT CASE WHEN ct.hits_required IS NOT NULL AND ct.hits_done >= ct.hits_required THEN 'HIT'
                                    WHEN c.status = 'PAUSED' THEN 'PAUSED'
                                    WHEN c.ends_at <= now() THEN 'ENDED'
                                    WHEN c.status <> 'ACTIVE' THEN 'STOPPED'
                                    ELSE 'REMOVED' END
                        FROM contract_target ct JOIN contract c ON c.id = ct.contract_id WHERE ct.id = ?""")
                .param(targetRowId).query(String.class).optional().map(Reason::valueOf).orElse(Reason.REMOVED);
    }

    /** Closes an open claim and tells the claimer (now, or once the log has been read). {@code t} may be null. */
    void drop(ClaimRepository.OpenClaim c, Reason why, BoardTarget t, Instant now) {
        int closed = jdbc.sql("""
                        UPDATE claim SET outcome = ?, drop_reason = ?, dropped_at = ?, notice_due = ?
                        WHERE id = ? AND outcome IS NULL""")
                .params(why == Reason.LOCK_ENDED ? "EXPIRED" : "RELEASED", why.name(), ts(now), why.waitsForLog(), c.id())
                .update();
        if (closed == 0 || why.waitsForLog()) {
            return;
        }
        try {
            find(c.id()).ifPresent(x -> send(x, text(why, x, t, now)
                    + (c.started(now) ? "\n-# If you'd already started your attack, it's judged as normal." : "")
                    + "\n-# This isn't a no-show."));
        } catch (Exception e) {
            log.warn("Couldn't tell the claimer of claim {}: {}", c.id(), e.getMessage()); // never stop the board
        }
    }

    /**
     * Sends the notices that waited, for claims over before {@code readUpTo} (the attack log has been
     * read to there; a lock that ran out also waits for the claimer's grace). Settled ones are skipped.
     */
    public void sendDue(Instant readUpTo, Duration grace) {
        record Due(long id, String reason, boolean settled) { }
        for (Due d : jdbc.sql("""
                        SELECT id, drop_reason, judged OR coalesce(claimer_joined, FALSE) FROM claim
                        WHERE notice_due AND (CASE WHEN drop_reason = 'LOCK_ENDED'
                            THEN expires_at + make_interval(secs => ?) ELSE dropped_at END) <= ?""")
                .params((double) grace.toSeconds(), ts(readUpTo))
                .query((rs, n) -> new Due(rs.getLong(1), rs.getString(2), rs.getBoolean(3))).list()) {
            if (jdbc.sql("UPDATE claim SET notice_due = FALSE WHERE id = ? AND notice_due").param(d.id()).update() == 0
                    || d.settled()) {
                continue;
            }
            find(d.id()).ifPresent(x -> send(x, Reason.HIT.name().equals(d.reason())
                    ? "Someone else got to them first.\n-# This isn't a no-show."
                    : "Your lock ran out, so anyone can hit them now.\n-# " + (x.test()
                    ? "Test contracts never count a no-show."
                    : "This counts as a no-show unless you'd already started attacking.")));
        }
    }

    private Optional<Claimed> find(long claimId) {
        return jdbc.sql("""
                        SELECT cl.merc_id, coalesce(ct.target_name, 'Player ' || ct.target_torn_id), ct.target_torn_id,
                               c.ref, c.is_test
                        FROM claim cl JOIN contract_target ct ON ct.id = cl.contract_target_id
                        JOIN contract c ON c.id = ct.contract_id WHERE cl.id = ?""")
                .param(claimId)
                .query((rs, n) -> new Claimed(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4), rs.getBoolean(5)))
                .optional();
    }

    private void send(Claimed x, String text) {
        mercs.findByTorn(x.mercId()).ifPresent(m -> dms.send(m.discordId(),
                Dms.Clean.after("CLAIM_DROPPED", Duration.ofHours(1)), new EmbedBuilder().setColor(Panels.WARN)
                        .setAuthor("CONTRACT " + x.ref() + " · CLAIM ENDED")
                        .setTitle("🔓  Your claim on " + x.target() + " has ended")
                        .setDescription(text).build()));
    }

    private String grace(String stop) {
        return "If you started your attack within " + settings.claimLockSeconds() + " seconds of the " + stop
                + ", it still counts. Don't start a new one.";
    }

    private String text(Reason why, Claimed x, BoardTarget t, Instant now) {
        String dont = " **Don't hit them: it won't count.**";
        return switch (why) {
            case ACTIVE -> (t != null && "Online".equalsIgnoreCase(t.lastActionStatus()) ? "They came online"
                    : "They've been active too recently") + ", and " + x.ref() + " only wants players who are away"
                    + (t != null && t.conditions().status() == Status.AWAY && t.conditions().awayMinutes() > 0
                    ? " for " + t.conditions().awayMinutes() + "+ minutes" : "") + "." + dont;
            case OFFLINE -> "They're no longer online, and " + x.ref() + " only wants players who are online." + dont;
            case REVIVABLE -> "They're now revivable, and " + x.ref() + " doesn't allow that." + dont;
            case EARLY_DISCHARGE -> "They now have early discharge, and " + x.ref() + " doesn't allow that." + dont;
            case ABROAD -> "They're travelling or abroad, and " + x.ref() + " doesn't allow that." + dont;
            case HOSPITAL -> "They're back in hospital or jail"
                    + (t != null && t.statusUntil() != null && t.statusUntil().isAfter(now)
                    ? " until " + HM.format(t.statusUntil()) + " TCT" : "") + ". You can claim them again when they're next coming out.";
            case NOT_AT_START -> "They won't be hittable when " + x.ref() + " starts any more.";
            case REMOVED -> "They're no longer a target on " + x.ref() + "." + dont;
            case ENDED -> x.ref() + " has ended." + dont;
            case STOPPED -> x.ref() + " was ended early. " + grace("end");
            case PAUSED -> x.ref() + " was paused. " + grace("pause");
            case CLAIMS_OFF -> "Claims have been switched off for everyone. You can still attack from the board.";
            default -> "They can't be attacked any more.";
        };
    }

    private static OffsetDateTime ts(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }
}
