package com.familyx.mercbot.discord.handlers;

import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.discord.SettingsMenu;
import com.familyx.mercbot.discord.Access;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Screen;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import org.springframework.stereotype.Component;

/**
 * Leader panel → Settings. Grouped as in scope doc section 9; each group is switched on
 * in the phase that builds it. Factions is live from phase 1.
 */
@Component
public class SettingsHandler implements InteractionHandler {

    private final com.familyx.mercbot.settings.BotSettings settings;
    private final com.familyx.mercbot.faction.FamilyFactionRepository factions;
    private final TierRepository tiers;

    public SettingsHandler(com.familyx.mercbot.settings.BotSettings settings,
                           com.familyx.mercbot.faction.FamilyFactionRepository factions, TierRepository tiers) {
        this.settings = settings;
        this.factions = factions;
        this.tiers = tiers;
    }

    @Override
    public String action() {
        return "settings";
    }

    @Override
    public Access.Level access() {
        return Access.Level.MERC_MANAGER;
    }

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        act(event, id);
    }

    @Override
    public void act(net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent event, CustomId id) {
        StringBuilder lines = new StringBuilder();
        for (SettingsMenu.Group g : SettingsMenu.GROUPS) {
            lines.append(g.emoji()).append(" **").append(g.name()).append("** · ").append(summary(g.action())).append('\n');
        }
        StringSelectMenu.Builder open = SettingsMenu.actions("settings").setPlaceholder("Open a settings group…");
        for (SettingsMenu.Group g : SettingsMenu.GROUPS) {
            SettingsMenu.option(open, g.emoji(), g.name(), g.about(), g.action(), "view");
        }
        SettingsMenu.option(open, "🧨", "Hard reset…", "Wipe data and start again · asks to confirm", "reset", "view");
        Screen.of(
                new EmbedBuilder()
                        .setColor(Panels.LEADER)
                        .setAuthor("MERC MANAGERS")
                        .setTitle("⚙️  Settings")
                        .setDescription(lines + Panels.GAP)
                        .build(),
                ActionRow.of(open.build())).show(event);
    }

    /** One line of what's set now in each group. */
    private String summary(String group) {
        try {
            return switch (group) {
                case "factions" -> factions.findActive().size() + " factions · hosp perk " + settings.hospPerkMinLevel()
                        + " · merits " + settings.hospMeritsMinLevel() + "/10";
                case "reqdef" -> "defaults for new requests";
                case "tiers" -> tiers.findActive().stream().map(TierRepository.Tier::name)
                        .collect(java.util.stream.Collectors.joining(" · "));
                case "boardset" -> "checks " + settings.boardFastSeconds() + " s / " + settings.boardSlowSeconds()
                        + " s · overrides " + settings.overrideExpiryHours() + " h";
                case "repset" -> "start " + settings.repStart();
                case "claimset" -> (settings.claimsOn() ? "on" : "off") + " · " + settings.maxClaims() + " per merc";
                case "billset" -> "faction cut " + settings.factionCutPct().stripTrailingZeros().toPlainString() + "%";
                case "payset" -> "due " + settings.paymentDueHours() + " h · " + settings.settlementPeriod().toLowerCase()
                        .replace('_', ' ');
                case "alertset" -> "offensive " + settings.offensiveCount() + " in " + settings.offensiveMinutes() + " min";
                default -> "";
            };
        } catch (Exception e) {
            return "";
        }
    }
}
