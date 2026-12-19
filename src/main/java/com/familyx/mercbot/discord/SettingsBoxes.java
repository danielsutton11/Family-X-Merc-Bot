package com.familyx.mercbot.discord;

import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;

import java.util.List;

/**
 * Settings groups whose values are typed into boxes: each box is its own option in the "Change a
 * setting…" menu and opens on its own. A save only carries the boxes that were open; the rest keep
 * their current values, so the group's usual checks still see every value.
 */
public final class SettingsBoxes {

    private SettingsBoxes() { }

    public static String idOf(Label box) {
        return box.getChild().asTextInput().getCustomId();
    }

    private static TextInput input(Label box) {
        return box.getChild().asTextInput();
    }

    /** The boxes to open: just {@code only}, or all of them when it's null or unknown. */
    public static Label[] open(List<Label> boxes, String only) {
        if (only != null) {
            for (Label b : boxes) {
                if (idOf(b).equals(only)) {
                    return new Label[] {b};
                }
            }
        }
        return boxes.toArray(new Label[0]);
    }

    /** What was typed in box {@code id}, or its current value if that box wasn't open. */
    public static String raw(ModalInteractionEvent event, String id, List<Label> boxes) {
        var v = event.getValue(id);
        if (v != null) {
            return v.getAsString();
        }
        return boxes.stream().filter(b -> idOf(b).equals(id)).map(b -> input(b).getValue()).findFirst().orElse(null);
    }

    /** A "Change a setting…" menu with one option per box ({@code action:edit:<box>}). */
    public static StringSelectMenu.Builder menu(String action, List<Label> boxes) {
        return addTo(SettingsMenu.actions(action), action, boxes);
    }

    /** Adds one option per box to a menu that has other options too. */
    public static StringSelectMenu.Builder addTo(StringSelectMenu.Builder m, String action, List<Label> boxes) {
        for (Label b : boxes) {
            String value = input(b).getValue();
            SettingsMenu.option(m, "✏️", b.getLabel(), value == null || value.isBlank() ? null : "Now: " + value,
                    action, "edit", idOf(b));
        }
        return m;
    }
}
