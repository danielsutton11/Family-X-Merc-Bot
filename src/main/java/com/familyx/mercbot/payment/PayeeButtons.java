package com.familyx.mercbot.payment;

import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.settings.BotSettings.Payee;
import com.familyx.mercbot.torn.TornKeyPool;
import com.fasterxml.jackson.databind.JsonNode;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Every payee as a "trade" link button on invoices and reminders, with their Torn status as a circle:
 * 🟢 online, 🟠 idle, ⚫ offline. Online payees come first (left), offline last. While an invoice is
 * unpaid its messages are edited to keep the circles close to real time; once it's paid the buttons go.
 */
@Component
public class PayeeButtons {

    private static final Logger log = LoggerFactory.getLogger(PayeeButtons.class);
    static final String TRADE = "https://www.torn.com/trade.php#step=start&userID=";
    /** Statuses are read again at most this often. */
    static final Duration FRESH = Duration.ofSeconds(50);

    public enum Status {
        ONLINE("🟢"), IDLE("🟠"), OFFLINE("⚫");

        final String circle;

        Status(String circle) {
            this.circle = circle;
        }

        static Status of(String torn) {
            return "Online".equalsIgnoreCase(torn) ? ONLINE : "Idle".equalsIgnoreCase(torn) ? IDLE : OFFLINE;
        }
    }

    public record Seen(Payee payee, Status status, long lastAction) { }

    private final BotSettings settings;
    private final TornKeyPool pool;
    private final JdbcClient jdbc;
    private final ObjectProvider<JDA> jda;
    private volatile List<Seen> cached = List.of();
    private volatile Instant cachedAt = Instant.EPOCH;
    /** What each tracked message shows now, so unchanged ones aren't edited. */
    private final Map<Long, String> shown = new ConcurrentHashMap<>();

    public PayeeButtons(BotSettings settings, TornKeyPool pool, JdbcClient jdbc, ObjectProvider<JDA> jda) {
        this.settings = settings;
        this.pool = pool;
        this.jdbc = jdbc;
        this.jda = jda;
    }

    /** Each payee's Torn status, re-read when older than {@link #FRESH}. */
    public synchronized List<Seen> statuses() {
        if (cachedAt.plus(FRESH).isAfter(Instant.now()) && cached.size() == settings.payees().size()) {
            return cached;
        }
        List<Seen> out = new ArrayList<>();
        for (Payee p : settings.payees()) {
            try {
                JsonNode last = pool.call(TornKeyPool.Scope.any(), "/user/" + p.tornId() + "/profile", Map.of())
                        .path("profile").path("last_action");
                out.add(new Seen(p, Status.of(last.path("status").asText("")), last.path("timestamp").asLong(0)));
            } catch (Exception e) {
                log.info("Couldn't read payee {}'s status: {}", p.tornId(), e.getMessage());
                out.add(new Seen(p, Status.OFFLINE, 0));
            }
        }
        cached = List.copyOf(out);
        cachedAt = Instant.now();
        return cached;
    }

    /** Online first (left), then idle, then offline; most recently active first within each. */
    public static List<Seen> ordered(List<Seen> seen) {
        return seen.stream().sorted(Comparator.comparing(Seen::status)
                .thenComparing(Comparator.comparingLong(Seen::lastAction).reversed())).toList();
    }

    /** The trade buttons, five to a row. Empty when no payees are set. */
    public static List<ActionRow> rows(List<Seen> seen) {
        List<Button> buttons = ordered(seen).stream()
                .map(s -> Button.link(TRADE + s.payee().tornId(), "Trade " + s.payee().name())
                        .withEmoji(Emoji.fromUnicode(s.status().circle)))
                .toList();
        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < buttons.size() && rows.size() < 5; i += 5) {
            rows.add(ActionRow.of(buttons.subList(i, Math.min(i + 5, buttons.size()))));
        }
        return rows;
    }

    /** The buttons as they should be now. */
    public List<ActionRow> rows() {
        return rows(statuses());
    }

    /** A message showing an invoice's payee buttons, to keep up to date. */
    public void track(long invoiceId, net.dv8tion.jda.api.entities.Message m, boolean dm) {
        jdbc.sql("INSERT INTO invoice_message (invoice_id, channel_id, message_id, dm) VALUES (?, ?, ?, ?)")
                .params(invoiceId, m.getChannelIdLong(), m.getIdLong(), dm).update();
        shown.put(m.getIdLong(), key(cached));
    }

    private record Tracked(long id, long invoiceId, long channelId, long messageId, boolean dm, boolean paid) { }

    /** Every minute: unpaid invoices' buttons follow the payees' status; paid ones lose them. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 75_000)
    public void refresh() {
        JDA api = jda.getIfAvailable();
        if (api == null) {
            return;
        }
        List<Tracked> all = jdbc.sql("""
                        SELECT m.id, m.invoice_id, m.channel_id, m.message_id, m.dm, i.status = 'PAID'
                        FROM invoice_message m JOIN invoice i ON i.id = m.invoice_id ORDER BY m.id""")
                .query((rs, n) -> new Tracked(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                        rs.getBoolean(5), rs.getBoolean(6)))
                .list();
        if (all.isEmpty()) {
            return;
        }
        List<Seen> now = all.stream().anyMatch(t -> !t.paid()) ? statuses() : List.of();
        String key = key(now);
        List<ActionRow> rows = rows(now);
        for (Tracked t : all) {
            if (t.paid()) {
                edit(api, t, List.of());
                jdbc.sql("DELETE FROM invoice_message WHERE id = ?").param(t.id()).update();
                shown.remove(t.messageId());
                continue;
            }
            if (key.equals(shown.get(t.messageId()))) {
                continue;
            }
            if (edit(api, t, rows)) {
                shown.put(t.messageId(), key);
            }
        }
    }

    /** Edits the message's buttons; a message that's gone stops being tracked. */
    private boolean edit(JDA api, Tracked t, List<ActionRow> rows) {
        try {
            if (t.dm()) {
                var ch = api.getPrivateChannelById(t.channelId());
                if (ch == null) {
                    ch = api.retrieveUserById(dmUser(t)).complete().openPrivateChannel().complete();
                }
                ch.editMessageComponentsById(t.messageId(), rows).complete();
            } else {
                var th = api.getThreadChannelById(t.channelId());
                if (th == null) {
                    forget(t);
                    return false;
                }
                th.editMessageComponentsById(t.messageId(), rows).complete();
            }
            return true;
        } catch (net.dv8tion.jda.api.exceptions.ErrorResponseException e) {
            if (e.getErrorResponse() == net.dv8tion.jda.api.requests.ErrorResponse.UNKNOWN_MESSAGE
                    || e.getErrorResponse() == net.dv8tion.jda.api.requests.ErrorResponse.UNKNOWN_CHANNEL) {
                forget(t);
            }
            return false;
        } catch (Exception e) {
            log.info("Couldn't update the payee buttons on invoice {}: {}", t.invoiceId(), e.getMessage());
            return false;
        }
    }

    /** The requester behind a DM'd invoice. */
    private long dmUser(Tracked t) {
        return jdbc.sql("""
                        SELECT r.discord_id FROM invoice i JOIN contract c ON c.id = i.contract_id
                        JOIN requester r ON r.torn_id = c.requester_id WHERE i.id = ?""")
                .param(t.invoiceId()).query(Long.class).single();
    }

    private void forget(Tracked t) {
        jdbc.sql("DELETE FROM invoice_message WHERE id = ?").param(t.id()).update();
        shown.remove(t.messageId());
    }

    private static String key(List<Seen> seen) {
        StringBuilder sb = new StringBuilder();
        ordered(seen).forEach(s -> sb.append(s.payee().tornId()).append(s.status()).append(';'));
        return sb.toString();
    }
}
