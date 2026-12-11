package com.familyx.mercbot.discord;

import com.familyx.mercbot.request.Choices.Status;
import com.familyx.mercbot.request.Conditions;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;

/**
 * The condition dropdowns, in plain words, shared by the request flow and the control panel.
 * {@code k} is null when nothing is chosen yet. Values: status names, and "hit" / "skip".
 */
public final class ConditionMenus {

    private ConditionMenus() {
    }

    public static StringSelectMenu who(String id, Conditions k) {
        StringSelectMenu.Builder m = StringSelectMenu.create(id).setPlaceholder("Status…")
                .addOption("Status: Anyone", Status.ANY.name(), "Online or not")
                .addOption("Status: Only online", Status.ONLINE.name(), "Only players online right now")
                .addOption(k != null && k.status() == Status.AWAY ? "Status: Only if away " + k.awayMinutes() + "+ min"
                        : "Status: Only if away for a while", Status.AWAY.name(), "You choose the minutes");
        if (k != null) {
            m.setDefaultValues(k.status().name());
        }
        return m.build();
    }

    public static StringSelectMenu revivable(String id, Conditions k, boolean billedAtSilver) {
        StringSelectMenu.Builder m = StringSelectMenu.create(id).setPlaceholder("Revivable…")
                .addOption("Revivable: Hit", "hit", billedAtSilver ? "Billed at Silver on Gold" : null)
                .addOption("Revivable: Skip", "skip");
        if (k != null) {
            m.setDefaultValues(k.allowRevivable() ? "hit" : "skip");
        }
        return m.build();
    }

    public static StringSelectMenu early(String id, Conditions k) {
        StringSelectMenu.Builder m = StringSelectMenu.create(id).setPlaceholder("Early discharge…")
                .addOption("Early discharge: Hit", "hit")
                .addOption("Early discharge: Skip", "skip");
        if (k != null) {
            m.setDefaultValues(k.allowEarlyDischarge() ? "hit" : "skip");
        }
        return m.build();
    }

    public static StringSelectMenu abroad(String id, Conditions k) {
        StringSelectMenu.Builder m = StringSelectMenu.create(id).setPlaceholder("Players abroad…")
                .addOption("Players abroad: Hit", "hit", "Mercs fly out to them")
                .addOption("Players abroad: Skip", "skip", "Only targets in Torn City");
        if (k != null) {
            m.setDefaultValues(k.allowOverseas() ? "hit" : "skip");
        }
        return m.build();
    }
}
