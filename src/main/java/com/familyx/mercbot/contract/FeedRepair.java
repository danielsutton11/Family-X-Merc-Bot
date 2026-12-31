package com.familyx.mercbot.contract;

import com.familyx.mercbot.discord.Layout;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps #merc-results truthful when a rejected hit is accepted afterwards (by a Merc Manager
 * fixing it in the database): the "✖️ … rejected" line is edited into a "✅ … hospitalized" one.
 * The feed's message ids aren't stored, so the recent history is read and each rejected line is
 * matched to its hit by contract, target and the time it was posted.
 */
@Component
public class FeedRepair {

    private static final Logger log = LoggerFactory.getLogger(FeedRepair.class);

    /** How far back the feed is read each time. */
    static final int HISTORY = 1000;
    /** The line is posted the moment the hit is recorded; this much either side still matches. */
    static final Duration MATCH = Duration.ofMinutes(2);

    public static final Pattern REJECTED = Pattern.compile(
            "^✖️ \\*\\*(C-\\d+) · (.+?)\\*\\* · (.+) \\[(\\d+)] by \\*\\*(.+?)\\*\\* · rejected\\n-# .+$", Pattern.DOTALL);

    private final ObjectProvider<JDA> jda;
    private final Layout layout;
    private final JdbcClient jdbc;

    public FeedRepair(ObjectProvider<JDA> jda, Layout layout, JdbcClient jdbc) {
        this.jda = jda;
        this.layout = layout;
        this.jdbc = jdbc;
    }

    /** A hit that's accepted now, as the feed line needs it. */
    public record Accepted(String tier, String downgrade, Integer hospSeconds, int joiners, boolean mug) { }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 120_000)
    public void repair() {
        JDA api = jda.getIfAvailable();
        if (api == null) {
            return;
        }
        Optional<TextChannel> ch = layout.get(Layout.CH_RESULTS).map(api::getTextChannelById);
        if (ch.isEmpty()) {
            return;
        }
        long self = api.getSelfUser().getIdLong();
        List<Message> history;
        try {
            history = ch.get().getIterableHistory().takeAsync(HISTORY).get();
        } catch (Exception e) {
            log.info("Couldn't read #merc-results to repair it: {}", e.getMessage());
            return;
        }
        int fixed = 0;
        for (Message m : history) {
            if (m.getAuthor().getIdLong() != self) {
                continue;
            }
            Matcher x = REJECTED.matcher(m.getContentRaw());
            if (!x.matches()) {
                continue;
            }
            Optional<Accepted> hit = acceptedAt(x.group(1), Long.parseLong(x.group(4)),
                    m.getTimeCreated().toInstant());
            if (hit.isEmpty()) {
                continue;
            }
            try {
                m.editMessage(acceptedLine(x, hit.get())).complete();
                fixed++;
            } catch (Exception e) {
                log.info("Couldn't edit a #merc-results line: {}", e.getMessage());
            }
        }
        if (fixed > 0) {
            log.info("Repaired {} #merc-results line(s) for hits accepted after being rejected", fixed);
        }
    }

    /** The accepted hit this rejected line was posted for, if it has been accepted since. */
    Optional<Accepted> acceptedAt(String ref, long targetTornId, Instant posted) {
        return jdbc.sql("""
                        SELECT t.name AS tier, h.downgrade_reason, h.hosp_seconds, h.joiners, h.result
                        FROM hit h
                        JOIN contract_target ct ON ct.id = h.contract_target_id
                        JOIN contract c ON c.id = ct.contract_id
                        LEFT JOIN tier t ON t.id = h.billed_tier_id
                        WHERE c.ref = ? AND ct.target_torn_id = ? AND h.accepted
                          AND h.created_at BETWEEN ? AND ?
                        ORDER BY abs(extract(epoch FROM h.created_at - ?)) LIMIT 1""")
                .params(ref, targetTornId, ts(posted.minus(MATCH)), ts(posted.plus(MATCH)), ts(posted))
                .query((rs, n) -> new Accepted(rs.getString("tier"), rs.getString("downgrade_reason"),
                        (Integer) rs.getObject("hosp_seconds"), rs.getInt("joiners"),
                        "Mugged".equalsIgnoreCase(rs.getString("result"))))
                .optional();
    }

    /** The rejected line rewritten as an accepted one; the progress count is left off (it'd be out of date). */
    public static String acceptedLine(Matcher rejected, Accepted a) {
        String line = "✅ **" + rejected.group(1) + " · " + rejected.group(2) + "** · " + rejected.group(3)
                + " [" + rejected.group(4) + "] " + (a.mug() ? "mugged" : "hospitalized") + " by **"
                + rejected.group(5) + "**"
                + (a.joiners() <= 0 ? "" : " + " + a.joiners() + (a.joiners() == 1 ? " joiner" : " joiners"))
                + "\n-# " + (a.tier() == null ? "Accepted" : a.tier())
                + (a.downgrade() == null ? "" : " (" + a.downgrade() + ")")
                + (a.hospSeconds() == null ? "" : " · " + duration(a.hospSeconds()) + " in hospital")
                + " · accepted after review";
        return line;
    }

    static String duration(int seconds) {
        long m = seconds / 60;
        return m < 60 ? m + "m" : (m / 60) + "h " + (m % 60) + "m";
    }

    private static OffsetDateTime ts(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
