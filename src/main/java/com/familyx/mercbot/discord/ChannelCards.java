package com.familyx.mercbot.discord;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Short-lived bot notes in a channel: posted now, deleted by the bot after a while. The delete time
 * is stored, so notes are still tidied after a restart.
 */
@Service
public class ChannelCards {

    private static final Logger log = LoggerFactory.getLogger(ChannelCards.class);

    private final JdbcClient jdbc;
    private final ObjectProvider<JDA> jda;
    private final Layout layout;

    public ChannelCards(JdbcClient jdbc, ObjectProvider<JDA> jda, Layout layout) {
        this.jdbc = jdbc;
        this.jda = jda;
        this.layout = layout;
    }

    /** Posts a note in a channel from the layout (e.g. {@link Layout#CH_LEADERS}), to be deleted after {@code keep}. */
    public void post(String channelKey, String kind, MessageEmbed embed, Duration keep) {
        JDA api = jda.getIfAvailable();
        TextChannel ch = api == null ? null : layout.get(channelKey).map(api::getTextChannelById).orElse(null);
        if (ch == null) {
            log.info("Couldn't post {} note: channel {} isn't set up", kind, channelKey);
            return;
        }
        ch.sendMessageEmbeds(embed).queue(msg -> jdbc.sql("""
                        INSERT INTO channel_card (channel_id, message_id, kind, delete_at) VALUES (?, ?, ?, ?)""")
                        .params(ch.getIdLong(), msg.getIdLong(), kind, Timestamp.from(Instant.now().plus(keep)))
                        .update(),
                e -> log.warn("Couldn't post {} note: {}", kind, e.getMessage()));
    }

    /**
     * Records a message posted elsewhere (pings) so it's deleted at {@code deleteAt} even if the bot
     * restarts before its in-memory delete fires.
     */
    public void deleteLater(long channelId, long messageId, String kind, Instant deleteAt) {
        jdbc.sql("INSERT INTO channel_card (channel_id, message_id, kind, delete_at) VALUES (?, ?, ?, ?)")
                .params(channelId, messageId, kind, Timestamp.from(deleteAt)).update();
    }

    /** Every minute: deletes notes whose time is up (a ping already gone counts as done). */
    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void tidy() {
        JDA api = jda.getIfAvailable();
        if (api == null) {
            return;
        }
        List<long[]> due = jdbc.sql("SELECT id, channel_id, message_id FROM channel_card WHERE delete_at <= now() LIMIT 100")
                .query((rs, i) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3)}).list();
        for (long[] d : due) {
            TextChannel ch = api.getTextChannelById(d[1]);
            if (ch != null) {
                try {
                    ch.deleteMessageById(d[2]).complete();
                } catch (ErrorResponseException e) {
                    if (e.getErrorResponse() != ErrorResponse.UNKNOWN_MESSAGE) {
                        log.info("Couldn't delete note {}: {}", d[2], e.getMessage());
                        continue; // try again next time
                    }
                }
            }
            jdbc.sql("DELETE FROM channel_card WHERE id = ?").param(d[0]).update();
        }
    }
}
