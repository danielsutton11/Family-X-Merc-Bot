package com.familyx.mercbot.discord;

import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.emoji.Emoji;

import java.util.List;

/**
 * The dropdowns on the settings screens: a "Change a setting…" menu of actions (each option's value
 * is the custom id the action would have as a button) and a menu that switches between groups.
 */
public final class SettingsMenu {

    /** The sub-id of every action menu; the router sends the picked option on as a button press. */
    public static final String MENU = "menu";

    public record Group(String action, String emoji, String name, String about) { }

    /** Every settings group, in menu order. */
    public static final List<Group> GROUPS = List.of(
            new Group("factions", "🏰", "Factions", "leader roles, hosp perk and merits"),
            new Group("reqdef", "📝", "Requests", "defaults for new requests"),
            new Group("tiers", "🏷️", "Tiers", "prices and requirements"),
            new Group("boardset", "📋", "Boards", "target checks, pings, overrides"),
            new Group("repset", "⭐", "Reputation", "requester scoring"),
            new Group("claimset", "🔒", "Claims", "lock, limits, no-shows"),
            new Group("billset", "💷", "Billing", "cuts and splits"),
            new Group("payset", "💳", "Payments", "payees, pool account, due time"),
            new Group("alertset", "🚨", "Alerts", "service triggers and reminders"),
            new Group("testing", "🧪", "Testing", "testers and test contracts"));

    private SettingsMenu() { }

    /** A "Change a setting…" menu owned by {@code action}; add options with {@link #option}. */
    public static StringSelectMenu.Builder actions(String action) {
        return StringSelectMenu.create(CustomId.of(action, MENU)).setPlaceholder("Change a setting…");
    }

    /** One option: picking it runs {@code action:sub:args} as if that button were pressed. */
    public static StringSelectMenu.Builder option(StringSelectMenu.Builder menu, String emoji, String label,
                                                  String description, String action, String sub, Object... args) {
        return menu.addOption(cut(label, 100), CustomId.of(action, sub, args),
                description == null ? null : cut(description, 100), Emoji.fromUnicode(emoji));
    }

    /** The row that jumps to another group (or back to Settings), with {@code current} shown. */
    public static ActionRow groups(String current) {
        StringSelectMenu.Builder m = StringSelectMenu.create(CustomId.of("settings", MENU)).setPlaceholder("Settings");
        m.addOption("Settings home", CustomId.of("settings", "view"), "All groups", Emoji.fromUnicode("⚙️"));
        for (Group g : GROUPS) {
            m.addOption(g.name(), CustomId.of(g.action(), "view"), g.about(), Emoji.fromUnicode(g.emoji()));
        }
        if (current != null) {
            m.setDefaultValues(CustomId.of(current, "view"));
        }
        return ActionRow.of(m.build());
    }

    static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
