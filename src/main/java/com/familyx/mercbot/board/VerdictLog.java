package com.familyx.mercbot.board;

import com.familyx.mercbot.board.BoardRules.Verdict;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each target's board verdicts, kept in the database for {@link #KEEP}: a row per change, with
 * {@code seen_until} moved on (at most every {@link #TOUCH_EVERY}) while the verdict holds.
 */
@Component
public class VerdictLog {

    private static final Logger log = LoggerFactory.getLogger(VerdictLog.class);
    static final Duration KEEP = Duration.ofDays(7);
    static final Duration TOUCH_EVERY = Duration.ofSeconds(60);

    private record Open(long rowId, Verdict verdict, Instant touched) { }

    private final JdbcClient jdbc;
    private final Map<Long, Open> open = new ConcurrentHashMap<>();

    public VerdictLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The board judged this target {@code v} at {@code now}. */
    public void record(long targetId, Instant now, Verdict v) {
        try {
            Open o = open.get(targetId);
            if (o == null || o.verdict() != v) {
                long id = jdbc.sql("""
                                INSERT INTO target_verdict (target_id, verdict, from_at, seen_until)
                                VALUES (?, ?, ?, ?) RETURNING id""")
                        .params(targetId, v.name(), ts(now), ts(now)).query(Long.class).single();
                if (o != null) {
                    // The old verdict held right up to this one.
                    jdbc.sql("UPDATE target_verdict SET seen_until = ? WHERE id = ?").params(ts(now), o.rowId()).update();
                }
                open.put(targetId, new Open(id, v, now));
            } else if (!o.touched().plus(TOUCH_EVERY).isAfter(now)) {
                jdbc.sql("UPDATE target_verdict SET seen_until = ? WHERE id = ?").params(ts(now), o.rowId()).update();
                open.put(targetId, new Open(o.rowId(), v, now));
            }
        } catch (Exception e) {
            open.remove(targetId); // start a fresh row next time
            log.debug("Couldn't log the verdict for target {}: {}", targetId, e.getMessage());
        }
    }

    /**
     * How the target stood at {@code at}, if the board was watching it then: a verdict that began at
     * or before it and was still seen within {@code slack} of it.
     */
    public Optional<Verdict> at(long targetId, Instant at, Duration slack) {
        return jdbc.sql("""
                        SELECT verdict FROM target_verdict
                        WHERE target_id = ? AND from_at <= ? AND seen_until >= ?
                        ORDER BY from_at DESC LIMIT 1""")
                .params(targetId, ts(at), ts(at.minus(slack)))
                .query(String.class).optional().map(Verdict::valueOf);
    }

    @Scheduled(cron = "0 17 3 * * *", zone = "UTC")
    public void prune() {
        int gone = jdbc.sql("DELETE FROM target_verdict WHERE seen_until < ?").param(ts(Instant.now().minus(KEEP))).update();
        if (gone > 0) {
            log.info("Pruned {} old target verdicts", gone);
        }
    }

    /** Forgets what's open (tests wipe the tables). */
    public void reset() {
        open.clear();
    }

    private static OffsetDateTime ts(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
