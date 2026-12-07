package com.familyx.mercbot.discord;

import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.merc.MercDepartures;
import net.dv8tion.jda.api.events.guild.member.GuildMemberRemoveEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Someone left (or was removed from) the server: if they were a signed-up merc, take them out of service. */
@Component
public class MemberLeaveListener extends ListenerAdapter {

    private static final Logger log = LoggerFactory.getLogger(MemberLeaveListener.class);

    private final MercDepartures departures;
    private final BotProperties props;

    public MemberLeaveListener(MercDepartures departures, BotProperties props) {
        this.departures = departures;
        this.props = props;
    }

    @Override
    public void onGuildMemberRemove(GuildMemberRemoveEvent event) {
        if (event.getGuild().getIdLong() != props.guildId()) {
            return;
        }
        long user = event.getUser().getIdLong();
        String name = event.getUser().getName();
        // Off the gateway thread: leaving makes Discord and database calls.
        Thread.ofVirtual().name("member-left-" + user).start(() -> {
            try {
                departures.leftDiscord(user, name);
            } catch (Exception e) {
                log.warn("Couldn't handle {} leaving the Discord: {}", user, e.getMessage());
            }
        });
    }
}
