package com.familyx.mercbot.e2e;

import com.familyx.mercbot.contract.ControlPanelService;
import com.familyx.mercbot.discord.Panels;
import net.dv8tion.jda.api.components.buttons.Button;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** MERC_SCRIPT_BUTTON_ENABLED=true: the request panel and control panels link to the war panel script. */
@TestPropertySource(properties = "mercbot.merc-script-button-enabled=true")
class ScriptButtonTest extends E2eTest {

    static final String URL = "https://greasyfork.org/en/scripts/612070-dss-family-x-mercs-war-panel";
    static final long REQ = 2000001, REQ_D = 7000001;
    static final long TAMSIN = 2200001;

    @org.junit.jupiter.api.BeforeEach
    void world() {
        requester(REQ, REQ_D, "Requester", MEDX);
        target(TAMSIN, "Tamsin", null);
    }

    @Autowired Panels panels;
    @Autowired ControlPanelService controlPanels;

    static List<Button> buttons(List<? extends net.dv8tion.jda.api.components.MessageTopLevelComponent> rows) {
        return rows.stream().map(r -> (net.dv8tion.jda.api.components.actionrow.ActionRow) r)
                .flatMap(r -> r.getButtons().stream()).toList();
    }

    @Test
    void theRequestPanelHasTheScriptButtonLast() {
        List<Button> b = buttons(panels.requestPanel().rows());
        assertThat(b).hasSize(5);
        assertThat(b.getLast().getLabel()).isEqualTo("Family X Merc Script");
        assertThat(b.getLast().getUrl()).isEqualTo(URL);
    }

    @Test
    void aControlPanelHasItBesideHelp() {
        var c = live(placeHits(REQ_D, "Gold", 1, TAMSIN));
        List<Button> b = controlPanels.render(c).getComponents().stream()
                .flatMap(r -> r.asActionRow().getButtons().stream()).toList();
        assertThat(b).extracting(Button::getLabel).containsSequence("Help", "Family X Merc Script");
    }
}
