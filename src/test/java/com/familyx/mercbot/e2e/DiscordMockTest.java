package com.familyx.mercbot.e2e;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Message;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The pretend Discord answers the chains the bot uses. */
class DiscordMockTest {

    @Test
    void sendAndEditChainsReturnMessages() {
        JDA jda = DiscordMock.jda();
        var ch = jda.getTextChannelById(1L);
        Message m = ch.sendMessageEmbeds(new EmbedBuilder().setTitle("x").build()).setComponents().complete();
        assertThat(m).isNotNull();
        assertThat(m.getIdLong()).isZero();
        Message e = ch.editMessageEmbedsById(1L, new EmbedBuilder().setTitle("x").build()).setComponents().complete();
        assertThat(e).isNotNull();
        assertThat(ch.sendMessage("hi").complete()).isNotNull();
    }
}
