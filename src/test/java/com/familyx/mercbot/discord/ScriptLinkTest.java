package com.familyx.mercbot.discord;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ScriptLinkTest {

    private static final String URL = "https://greasyfork.org/en/scripts/612070-dss-family-x-mercs-war-panel";

    @Test
    void offUnlessSwitchedOn() {
        assertThat(new ScriptLink(false, URL).button()).isEmpty();
    }

    @Test
    void onLinksToTheScript() {
        var b = new ScriptLink(true, " " + URL + " ").button().orElseThrow();
        assertThat(b.getUrl()).isEqualTo(URL);
        assertThat(b.getLabel()).isEqualTo("Family X Merc Script");
    }

    @Test
    void onWithoutAWebAddressShowsNothing() {
        assertThat(new ScriptLink(true, "").button()).isEmpty();
        assertThat(new ScriptLink(true, "greasyfork.org/scripts/1").button()).isEmpty();
    }
}
