package com.familyx.mercbot;

import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.handlers.HardResetHandler;
import com.familyx.mercbot.e2e.DiscordMock;
import com.familyx.mercbot.reset.HardResetService;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;

/** HARD_RESET_ENABLED=false stops every step of Hard reset before it touches anything. */
class HardResetSwitchTest {

    private static BotProperties props(Boolean enabled) {
        return new BotProperties("t", 1, 1, 1, 1, 1, "x", "9.4.7", 90, enabled);
    }

    @Test
    void onUnlessSwitchedOff() {
        assertThat(props(null).hardResetAllowed()).isTrue();
        assertThat(props(true).hardResetAllowed()).isTrue();
        assertThat(props(false).hardResetAllowed()).isFalse();
    }

    @Test
    void switchedOffItNeverPreviewsOrRuns() throws Exception {
        HardResetService service = Mockito.mock(HardResetService.class);
        HardResetHandler handler = new HardResetHandler(service, props(false));
        handler.button(DiscordMock.of(ButtonInteractionEvent.class), CustomId.parse("merc:reset:view"));
        handler.button(DiscordMock.of(ButtonInteractionEvent.class), CustomId.parse("merc:reset:go:7"));
        handler.modal(DiscordMock.of(ModalInteractionEvent.class), CustomId.parse("merc:reset:confirm:7:x"));
        Mockito.verifyNoInteractions(service);
    }
}
