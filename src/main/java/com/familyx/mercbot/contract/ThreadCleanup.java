package com.familyx.mercbot.contract;

import com.familyx.mercbot.discord.Layout;
import com.familyx.mercbot.discord.Panels;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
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

/**
 * Clears contract threads away once there's nothing left to do: the contract is over and every
 * invoice is paid (or there was nothing to pay). The bot says so in the thread, then deletes it
 * 72 hours later, or 20 minutes later when no hits were made (so it's gone within about 30
 * minutes of the end, allowing for the 5-minute checks).
 */
@Component
public class ThreadCleanup {

    private static final Logger log = LoggerFactory.getLogger(ThreadCleanup.class);

    public static final Duration NOTICE = Duration.ofHours(72);
    public static final Duration NO_HITS_NOTICE = Duration.ofMinutes(20);

    private final ObjectProvider<JDA> jda;
    private final Layout layout;
    private final JdbcClient jdbc;

    public ThreadCleanup(ObjectProvider<JDA> jda, Layout layout, JdbcClient jdbc) {
        this.jda = jda;
        this.layout = layout;
        this.jdbc = jdbc;
    }

    public record Closing(long contractId, String ref, long threadId, boolean anyHits) { }

    @Scheduled(fixedDelay = 300_000, initialDelay = 150_000)
    public void run() {
        JDA api = jda.getIfAvailable();
        if (api == null) {
            return;
        }
        for (Closing c : readyToClose()) {
            Instant at = Instant.now().plus(c.anyHits() ? NOTICE : NO_HITS_NOTICE);
            ThreadChannel thread = find(api, c.threadId());
            if (thread == null) {
                forget(c.contractId()); // already gone
                continue;
            }
            try {
                if (thread.isArchived()) {
                    thread.getManager().setArchived(false).complete();
                }
                thread.sendMessageEmbeds(new EmbedBuilder().setColor(Panels.GOOD)
                                .setAuthor("CONTRACT " + c.ref())
                                .setTitle("🧹  All settled")
                                .setDescription((c.anyHits() ? "Everything on this contract is done and paid."
                                        : "This contract ended with no hits, so there's nothing to pay.")
                                        + " This thread will be deleted <t:" + at.getEpochSecond() + ":R>.")
                                .build())
                        .setSuppressedNotifications(true).complete();
            } catch (Exception e) {
                log.info("Couldn't post the closing note in {}'s thread: {}", c.ref(), e.getMessage());
            }
            closingAt(c.contractId(), at);
        }
        for (Closing c : dueToDelete()) {
            ThreadChannel thread = find(api, c.threadId());
            try {
                if (thread != null) {
                    thread.delete().complete();
                }
                forget(c.contractId());
                log.info("Deleted the thread for {}", c.ref());
            } catch (Exception e) {
                log.info("Couldn't delete {}'s thread: {}", c.ref(), e.getMessage());
            }
        }
    }

    /**
     * Finished contracts with a thread that hasn't been told it's closing, where nothing is still
     * owed: no final invoice waiting, no hit off an invoice, and every invoice paid.
     */
    public List<Closing> readyToClose() {
        return jdbc.sql("""
                        SELECT c.id, c.ref, c.thread_id,
                               EXISTS (SELECT 1 FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                                       WHERE ct.contract_id = c.id AND h.accepted) AS any_hits
                        FROM contract c
                        WHERE c.thread_id IS NOT NULL AND c.thread_closing_at IS NULL
                          AND NOT c.is_test -- test contracts are cleared by TestContracts (scope doc 11.1)
                          AND c.status IN ('COMPLETED', 'ENDED', 'CANCELLED', 'REJECTED', 'EXPIRED')
                          AND NOT c.final_pending
                          AND NOT EXISTS (SELECT 1 FROM invoice i WHERE i.contract_id = c.id AND i.status <> 'PAID')
                          AND NOT EXISTS (SELECT 1 FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                                          WHERE ct.contract_id = c.id AND h.accepted AND h.invoice_id IS NULL)
                        ORDER BY c.id""")
                .query((rs, n) -> new Closing(rs.getLong("id"), rs.getString("ref"), rs.getLong("thread_id"),
                        rs.getBoolean("any_hits"))).list();
    }

    /** Threads whose time is up. */
    public List<Closing> dueToDelete() {
        return jdbc.sql("""
                        SELECT id, ref, thread_id FROM contract
                        WHERE thread_id IS NOT NULL AND thread_closing_at IS NOT NULL AND thread_closing_at <= now()
                        ORDER BY id""")
                .query((rs, n) -> new Closing(rs.getLong("id"), rs.getString("ref"), rs.getLong("thread_id"), true)).list();
    }

    public void closingAt(long contractId, Instant at) {
        jdbc.sql("UPDATE contract SET thread_closing_at = ? WHERE id = ?")
                .params(OffsetDateTime.ofInstant(at, ZoneOffset.UTC), contractId).update();
    }

    private void forget(long contractId) {
        jdbc.sql("UPDATE contract SET thread_id = NULL, panel_message_id = NULL WHERE id = ?").param(contractId).update();
    }

    /** The thread, active or archived, or null when it no longer exists. */
    private ThreadChannel find(JDA api, long threadId) {
        ThreadChannel t = api.getThreadChannelById(threadId);
        if (t != null) {
            return t;
        }
        TextChannel parent = layout.get(Layout.CH_CONTRACT_CHAT).map(api::getTextChannelById).orElse(null);
        if (parent == null) {
            return null;
        }
        try {
            return parent.retrieveArchivedPrivateThreadChannels().takeAsync(500).get().stream()
                    .filter(x -> x.getIdLong() == threadId).findFirst().orElse(null);
        } catch (Exception e) {
            log.info("Couldn't look through archived threads: {}", e.getMessage());
            return null;
        }
    }
}
