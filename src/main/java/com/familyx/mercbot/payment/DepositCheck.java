package com.familyx.mercbot.payment;

import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.settings.BotSettings;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/**
 * Payments are marked by hand. Each one should be matched by money going into the mercs pool account:
 * a deposit within {@link #TOLERANCE} of the amount, from an hour before it was marked to an hour after.
 * If none has turned up an hour after it was marked, {@link #ALERT_TO} is DMed. A deposit only ever
 * covers one payment.
 */
@Component
public class DepositCheck {

    private static final Logger log = LoggerFactory.getLogger(DepositCheck.class);
    /** Dan: the only person these alerts go to. */
    static final long ALERT_TO = 343494913889140736L;
    static final Duration WINDOW = Duration.ofHours(1);
    static final double TOLERANCE = 0.10;
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(ZoneOffset.UTC);

    private final JdbcClient jdbc;
    private final BotSettings settings;
    private final Dms dms;

    public DepositCheck(JdbcClient jdbc, BotSettings settings, Dms dms) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.dms = dms;
    }

    /** A leader marked {@code amount} paid on an invoice: a deposit should match it. */
    public void marked(long invoiceId, long amount, long by) {
        jdbc.sql("INSERT INTO deposit_check (invoice_id, amount, marked_by) VALUES (?, ?, ?)")
                .params(invoiceId, amount, by).update();
    }

    private record Pending(long id, long invoiceId, long amount, Long markedBy, Instant markedAt, String ref) { }

    /** After each read of the pool faction's news: match what can be matched, alert on what's overdue. */
    public void run(Instant now) {
        List<Pending> pending = jdbc.sql("""
                        SELECT d.id, d.invoice_id, d.amount, d.marked_by, d.marked_at, c.ref
                        FROM deposit_check d JOIN invoice i ON i.id = d.invoice_id JOIN contract c ON c.id = i.contract_id
                        WHERE d.news_id IS NULL AND d.alerted_at IS NULL ORDER BY d.marked_at""")
                .query((rs, n) -> new Pending(rs.getLong(1), rs.getLong(2), rs.getLong(3), (Long) rs.getObject(4),
                        rs.getTimestamp(5).toInstant(), rs.getString(6)))
                .list();
        for (Pending p : pending) {
            Optional<String> deposit = matchingDeposit(p);
            if (deposit.isPresent()) {
                jdbc.sql("UPDATE faction_news_seen SET outcome = 'CHECKED', invoice_id = ? WHERE news_id = ? AND outcome IS NULL")
                        .params(p.invoiceId(), deposit.get()).update();
                jdbc.sql("UPDATE deposit_check SET news_id = ? WHERE id = ?").params(deposit.get(), p.id()).update();
                continue;
            }
            if (p.markedAt().plus(WINDOW).isBefore(now)) {
                alert(p);
                jdbc.sql("UPDATE deposit_check SET alerted_at = now() WHERE id = ?").param(p.id()).update();
            }
        }
    }

    /** The earliest unused deposit into the pool account near the time it was marked, within the tolerance. */
    private Optional<String> matchingDeposit(Pending p) {
        long low = Math.round(p.amount() * (1 - TOLERANCE));
        long high = Math.round(p.amount() * (1 + TOLERANCE));
        return jdbc.sql("""
                        SELECT news_id FROM faction_news_seen
                        WHERE faction_id = ? AND account_id = ? AND direction = 'increased' AND outcome IS NULL
                          AND amount BETWEEN ? AND ? AND at BETWEEN ? AND ?
                        ORDER BY at LIMIT 1""")
                .params(settings.paymentFactionId(), settings.poolAccountId(), low, high,
                        ts(p.markedAt().minus(WINDOW)), ts(p.markedAt().plus(WINDOW)))
                .query(String.class).optional();
    }

    private void alert(Pending p) {
        if (ALERT_TO == 0L) {
            log.warn("No deposit followed the payment marked on {} (invoice {}), and nobody is set to be told",
                    p.ref(), p.invoiceId());
            return;
        }
        dms.send(ALERT_TO, new EmbedBuilder().setColor(Panels.BAD).setAuthor("DEPOSIT CHECK · " + p.ref())
                .setTitle("⚠️  No deposit for a payment marked paid")
                .setDescription("**" + money(p.amount()) + "** was marked paid on **" + p.ref() + "**"
                        + (p.markedBy() == null ? "" : " by <@" + p.markedBy() + ">") + " at "
                        + WHEN.format(p.markedAt()) + " TCT.\nNo deposit of " + money(Math.round(p.amount() * (1 - TOLERANCE)))
                        + "–" + money(Math.round(p.amount() * (1 + TOLERANCE))) + " reached **" + settings.poolAccountName()
                        + "** within an hour either side.")
                .build());
    }

    private static String money(long v) {
        return "$" + String.format("%,d", v);
    }

    private static OffsetDateTime ts(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
