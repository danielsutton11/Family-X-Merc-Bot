package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.discord.Access;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.LeaderPanelService;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Screen;
import com.familyx.mercbot.discord.setup.SetupService;
import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.faction.FamilyFactionRepository.FamilyFaction;
import com.familyx.mercbot.torn.TornKeyPool;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.modals.Modal;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Settings → Factions: which factions are in Family X, which Discord role leads each one (that
 * role sees and handles its faction's payouts), and the Hospitalization upgrade level that counts as
 * the hosp perk. All steps update one private message.
 */
@Component
public class FactionsHandler implements InteractionHandler {

    /** Capacity X is the home faction and can't be removed. */
    private static final long HOME_FACTION = 9357;

    private final FamilyFactionRepository factions;
    private final TornKeyPool pool;
    private final AuditService audit;
    private final SetupService setup;
    private final LeaderPanelService leaderPanel;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.BotSettings settings;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.SettingsRepository settingsRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.merc.FactionPerkService perks;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.merc.MercCheckJob> mercCheck;
    /** Runs the merc re-check after the merits level changes; tests swap in a direct runner. */
    java.util.concurrent.Executor background = java.util.concurrent.ForkJoinPool.commonPool();

    public FactionsHandler(FamilyFactionRepository factions, TornKeyPool pool, AuditService audit,
                           SetupService setup, LeaderPanelService leaderPanel) {
        this.factions = factions;
        this.pool = pool;
        this.audit = audit;
        this.setup = setup;
        this.leaderPanel = leaderPanel;
    }

    @Override
    public String action() {
        return "factions";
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
        switch (id.sub()) {
            case "view" -> list(null).show(event);
            case "add" -> event.replyModal(Modal.create(CustomId.of("factions", "addsubmit"), "Add a family faction")
                    .addComponents(
                            Label.of("Torn faction ID", TextInput.create("id", TextInputStyle.SHORT)
                                    .setRequired(true).setMaxLength(10).setPlaceholder("e.g. 9357").build()),
                            Label.of("Name (looked up if left blank)", TextInput.create("name", TextInputStyle.SHORT)
                                    .setRequired(false).setMaxLength(50).build()))
                    .build()).queue();
            case "role" -> picker("Set a leader role", "Which faction's leader role do you want to set?",
                    "pickrole", false).show(event);
            case "remove" -> picker("Remove a faction", "Which faction should leave Family X? Its history is kept.",
                    "doremove", true).show(event);
            default -> list("Unknown option.").show(event);
        }
    }

    @Override
    public void modal(ModalInteractionEvent event, CustomId id) {
        InteractionHook hook = Screen.deferInPlace(event);
        String rawId = event.getValue("id").getAsString().trim();
        long factionId;
        try {
            factionId = Long.parseLong(rawId);
        } catch (NumberFormatException e) {
            list("❌ \"" + rawId + "\" isn't a faction ID.").show(hook);
            return;
        }
        String name = event.getValue("name") == null ? "" : event.getValue("name").getAsString().trim();
        if (name.isBlank()) {
            name = lookupName(factionId);
        }
        if (name == null || name.isBlank()) {
            list("❌ Couldn't look up faction " + factionId + "'s name (no keys yet?). Add it again and type the name.")
                    .show(hook);
            return;
        }
        factions.upsert(factionId, name);
        audit.log(event.getUser().getIdLong(), "FACTION_ADDED", "family_faction:" + factionId, null,
                Map.of("name", name), "Added **" + name + "** [" + factionId + "] to Family X");
        if (event.getGuild() != null) {
            setup.syncPayouts(event.getGuild());
        }
        leaderPanel.refresh();
        rolePicker(factionId, "✅ Added **" + name + "**. Now pick its leader role.").show(hook);
    }

    @Override
    public void stringSelect(StringSelectInteractionEvent event, CustomId id) {
        if ("perklevel".equals(id.sub())) {
            int before = settings.hospPerkMinLevel();
            int level = Integer.parseInt(event.getValues().getFirst());
            settingsRepo.put(com.familyx.mercbot.settings.BotSettings.HOSP_PERK_MIN, level, event.getUser().getIdLong());
            audit.log(event.getUser().getIdLong(), "SETTING_CHANGED", "setting:" + com.familyx.mercbot.settings.BotSettings.HOSP_PERK_MIN,
                    Map.of("level", before), Map.of("level", level),
                    "Hosp perk now needs Hospitalization **" + level + "** or higher (was " + before + ")");
            event.deferEdit().queue();
            perks.refreshAll(); // every faction checked again against the new level (one Torn call each)
            leaderPanel.refresh();
            list("✅ The hosp perk now needs **Hospitalization " + level + "** or higher. Every faction was checked again.")
                    .show(event.getHook());
            return;
        }
        if ("meritlevel".equals(id.sub())) {
            int before = settings.hospMeritsMinLevel();
            int level = Integer.parseInt(event.getValues().getFirst());
            settingsRepo.put(com.familyx.mercbot.settings.BotSettings.HOSP_MERITS_MIN, level, event.getUser().getIdLong());
            audit.log(event.getUser().getIdLong(), "SETTING_CHANGED", "setting:" + com.familyx.mercbot.settings.BotSettings.HOSP_MERITS_MIN,
                    Map.of("level", before), Map.of("level", level),
                    "Hosp merits now need **" + level + "/10** or more (was " + before + ")");
            list("✅ Hosp merits now need **" + level + "/10** or more. Every merc is being checked again;"
                    + " roles update over the next few minutes.").show(event);
            if (level != before) {
                // One Torn call per merc, so it runs after the screen answers (same as the daily check).
                background.execute(() -> mercCheck.getObject().daily());
            }
            return;
        }
        long factionId = Long.parseLong(event.getValues().getFirst());
        switch (id.sub()) {
            case "pickrole" -> rolePicker(factionId, null).show(event);
            case "doremove" -> {
                if (factionId == HOME_FACTION) {
                    list("Capacity X is the home faction and can't be removed.").show(event);
                    return;
                }
                String name = nameOf(factionId);
                factions.deactivate(factionId);
                audit.log(event.getUser().getIdLong(), "FACTION_REMOVED", "family_faction:" + factionId,
                        Map.of("name", name), null, "Removed **" + name + "** from Family X");
                if (event.getGuild() != null) {
                    setup.syncPayouts(event.getGuild());
                }
                leaderPanel.refresh();
                list("✅ Removed **" + name + "**. Its leader keys stay stored but are no longer counted.").show(event);
            }
            default -> list("Unknown option.").show(event);
        }
    }

    @Override
    public void entitySelect(EntitySelectInteractionEvent event, CustomId id) {
        long factionId = id.longArg(0);
        Role role = event.getMentions().getRoles().getFirst();
        Long before = factions.find(factionId).map(FamilyFaction::leaderRoleId).orElse(null);
        factions.setLeaderRole(factionId, role.getIdLong());
        String name = nameOf(factionId);
        audit.log(event.getUser().getIdLong(), "FACTION_LEADER_ROLE", "family_faction:" + factionId,
                before == null ? null : Map.of("role", before), Map.of("role", role.getIdLong()),
                "Set " + name + "'s leader role to " + role.getAsMention());
        if (event.getGuild() != null) {
            setup.syncPayouts(event.getGuild());
        }
        list("✅ " + role.getAsMention() + " now leads **" + name + "** and can see #merc-payouts.").show(event);
    }

    // ------------------------------------------------------------------ screens

    private Screen list(String notice) {
        var active = factions.findActive();
        long missing = active.stream().filter(f -> f.leaderRoleId() == null).count();
        String summary = missing == 0
                ? "✅ **" + active.size() + "** factions, all with a leader role."
                : "⚠️ **" + missing + " of " + active.size() + "** factions have no leader role. Use **Set leader role**.";
        int perkLevel = settings.hospPerkMinLevel();
        int meritLevel = settings.hospMeritsMinLevel();
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.LEADER).setAuthor("SETTINGS")
                .setTitle("🏰  Family X factions")
                .setDescription((notice == null ? "" : notice + "\n\n") + summary
                        + "\n🏥 Hosp perk: **Hospitalization " + perkLevel + "** or higher"
                        + "\n🎖️ Hosp merits: **" + meritLevel + "/10** or more" + Panels.GAP)
                .setFooter("Each leader role sees and handles its faction's payouts");
        for (FamilyFaction f : active) {
            boolean hasRole = f.leaderRoleId() != null;
            eb.addField((hasRole ? "🟢  " : "🟠  ") + f.name(),
                    (hasRole ? "<@&" + f.leaderRoleId() + ">" : "No leader role ⚠️")
                            + "\n-# ID " + f.tornFactionId() + " · hosp perk " + (f.hospPerkOk() ? "✅" : "❌")
                            + Panels.GAP, true);
        }
        for (int i = active.size() % 3; i != 0 && i < 3; i++) {
            eb.addBlankField(true);
        }
        StringSelectMenu.Builder perk = StringSelectMenu.create(CustomId.of("factions", "perklevel"));
        StringSelectMenu.Builder merit = StringSelectMenu.create(CustomId.of("factions", "meritlevel"));
        for (int lvl = 10; lvl >= com.familyx.mercbot.settings.BotSettings.HOSP_MIN_CHOICE; lvl--) {
            perk.addOption("Hosp perk needs: Hospitalization " + lvl + (lvl == 10 ? " (max)" : "") + " or higher",
                    Integer.toString(lvl));
            merit.addOption("Hosp merits needed: " + lvl + "/10" + (lvl == 10 ? " (max)" : " or more"),
                    Integer.toString(lvl));
        }
        perk.setDefaultValues(Integer.toString(perkLevel));
        merit.setDefaultValues(Integer.toString(meritLevel));
        var change = com.familyx.mercbot.discord.SettingsMenu.actions("factions");
        com.familyx.mercbot.discord.SettingsMenu.option(change, "➕", "Add faction", "By Torn faction ID", "factions", "add");
        com.familyx.mercbot.discord.SettingsMenu.option(change, "👑", "Set leader role", "Which Discord role leads a faction",
                "factions", "role");
        com.familyx.mercbot.discord.SettingsMenu.option(change, "🗑️", "Remove faction", "Take a faction out of the family",
                "factions", "remove");
        return Screen.of(eb.build(), ActionRow.of(perk.build()), ActionRow.of(merit.build()),
                ActionRow.of(change.build()), com.familyx.mercbot.discord.SettingsMenu.groups("factions"));
    }

    private Screen picker(String title, String prompt, String sub, boolean excludeHome) {
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("factions", sub))
                .setPlaceholder("Choose a faction");
        for (FamilyFaction f : factions.findActive()) {
            if (excludeHome && f.tornFactionId() == HOME_FACTION) {
                continue;
            }
            menu.addOption(f.name(), Long.toString(f.tornFactionId()));
        }
        if (menu.getOptions().isEmpty()) {
            return list("There are no factions to choose from.");
        }
        return Screen.of(new EmbedBuilder().setColor(Panels.LEADER).setTitle(title).setDescription(prompt).build(),
                ActionRow.of(menu.build()),
                ActionRow.of(Button.secondary(CustomId.of("factions", "view"), "← Back")));
    }

    private Screen rolePicker(long factionId, String notice) {
        String prompt = (notice == null ? "" : notice + "\n\n") + "Pick the Discord role that leads **"
                + nameOf(factionId) + "**. It will see and handle that faction's payouts.";
        return Screen.of(new EmbedBuilder().setColor(Panels.LEADER).setTitle("Leader role").setDescription(prompt).build(),
                ActionRow.of(EntitySelectMenu.create(CustomId.of("factions", "setrole", factionId),
                                EntitySelectMenu.SelectTarget.ROLE)
                        .setPlaceholder("Choose the leader role").setRequiredRange(1, 1).build()),
                ActionRow.of(Button.secondary(CustomId.of("factions", "view"), "← Back")));
    }

    private String nameOf(long factionId) {
        return factions.find(factionId).map(FamilyFaction::name).orElse("Faction " + factionId);
    }

    private String lookupName(long factionId) {
        try {
            return pool.call(TornKeyPool.Scope.any(), "/faction/" + factionId + "/basic", Map.of())
                    .path("basic").path("name").asText(null);
        } catch (Exception e) {
            return null;
        }
    }
}
