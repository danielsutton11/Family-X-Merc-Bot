package com.familyx.mercbot.discord;

import net.dv8tion.jda.api.components.buttons.Button;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * The "Family X Merc Script" link button, to install the war panel userscript. Shown on the request
 * panel and on contract control panels only when MERC_SCRIPT_BUTTON_ENABLED=true on Railway, linking to
 * MERC_SCRIPT_URL.
 */
@Component
public class ScriptLink {

    public static final String LABEL = "Family X Merc Script";

    private final boolean enabled;
    private final String url;

    public ScriptLink(@Value("${mercbot.merc-script-button-enabled:false}") boolean enabled,
                      @Value("${mercbot.merc-script-url:}") String url) {
        this.enabled = enabled;
        this.url = url == null ? "" : url.trim();
    }

    /** The button, or empty when it's switched off (or the address isn't a web link Discord accepts). */
    public Optional<Button> button() {
        if (!enabled || !(url.startsWith("https://") || url.startsWith("http://"))) {
            return Optional.empty();
        }
        return Optional.of(Button.link(url, LABEL));
    }
}
