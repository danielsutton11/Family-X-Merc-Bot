package com.familyx.mercbot.discord;

import net.dv8tion.jda.api.entities.channel.ChannelType;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * When a person last posted in each private thread (the contract threads), so the control panel is
 * only moved after someone has written under it. The bot's own posts aren't counted: it moves the
 * panel itself straight after those. Kept in memory; after a restart the next message counts.
 */
@Component
public class ThreadActivity extends ListenerAdapter {

    private final Map<Long, Instant> lastPost = new ConcurrentHashMap<>();

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (event.getChannelType() != ChannelType.GUILD_PRIVATE_THREAD || event.getAuthor().isBot()
                || event.isWebhookMessage()) {
            return;
        }
        lastPost.put(event.getChannel().getIdLong(), Instant.now());
    }

    /** When someone last posted in the thread since the panel was last moved, or null. */
    public Instant lastPost(long threadId) {
        return lastPost.get(threadId);
    }

    /** The panel has been moved under {@code seen}: forget it, unless someone posted again since. */
    public void handled(long threadId, Instant seen) {
        lastPost.remove(threadId, seen);
    }

    /** For tests: someone posted in the thread at {@code at}. */
    public void posted(long threadId, Instant at) {
        lastPost.put(threadId, at);
    }
}
