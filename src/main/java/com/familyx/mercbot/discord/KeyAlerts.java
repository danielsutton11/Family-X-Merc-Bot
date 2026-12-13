package com.familyx.mercbot.discord;

import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.keys.ApiKeyRepository;
import com.familyx.mercbot.keys.ApiKeyRepository.FactionKeyCount;
import com.familyx.mercbot.keys.KeyUnhealthyEvent;
import com.familyx.mercbot.settings.BotSettings;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * When a key fails: DM its owner, and if a faction drops below the minimum number of
 * healthy leader keys, post a card in #merc-management (scope doc 6.3 and section 8).
 */
@Component
public class KeyAlerts {

    private static final Logger log = LoggerFactory.getLogger(KeyAlerts.class);

    private final JDA jda;
    private final Layout layout;
    private final ApiKeyRepository keys;
    private final FamilyFactionRepository factions;
    private final BotSettings settings;
    private final LeaderPanelService leaderPanel;

    private final Dms dms;

    public KeyAlerts(JDA jda, Layout layout, ApiKeyRepository keys, FamilyFactionRepository factions,
                     BotSettings settings, LeaderPanelService leaderPanel, Dms dms) {
        this.dms = dms;
        this.jda = jda;
        this.layout = layout;
        this.keys = keys;
        this.factions = factions;
        this.settings = settings;
        this.leaderPanel = leaderPanel;
    }

    @EventListener
    public void onKeyUnhealthy(KeyUnhealthyEvent event) {
        String where = event.kind() == ApiKeyRepository.Kind.LEADER
                ? "Add a new one from **Keys** on the merc leader panel."
                : "Add a new one from **My profile** in #merc-signup.";
        // Deleted once they add a working key, or after 7 days (DM cleanup).
        dms.sendText(event.ownerDiscordId(), com.familyx.mercbot.discord.Dms.Clean.whenOr("KEY_FAILED", "owner:" + event.ownerDiscordId(), java.time.Duration.ofDays(7)),
                "⚠️ Your Torn API key stopped working for the Family X Merc Bot (" + event.reason() + "). " + where);

        if (event.kind() == ApiKeyRepository.Kind.LEADER && event.factionId() != null) {
            checkFactionMinimum(event.factionId());
        }
        leaderPanel.refresh();
    }

    public void checkFactionMinimum(long factionId) {
        int min = settings.minLeaderKeysPerFaction();
        FactionKeyCount count = keys.leaderKeyCountsByFaction().get(factionId);
        int healthy = count == null ? 0 : count.healthy();
        if (healthy >= min) {
            return;
        }
        String name = factions.find(factionId).map(FamilyFactionRepository.FamilyFaction::name)
                .orElse("Faction " + factionId);
        Long leaderRole = factions.find(factionId).map(FamilyFactionRepository.FamilyFaction::leaderRoleId).orElse(null);
        layout.get(Layout.CH_LEADERS).map(id -> jda.getTextChannelById(id)).ifPresent((TextChannel channel) ->
                channel.sendMessage(new MessageCreateBuilder()
                        // Only the faction's own leaders can add keys, so it tags them (Merc Managers if no role is set).
                        .setContent(leaderRole == null ? Tags.managers() : Tags.role(leaderRole))
                        .setAllowedMentions(Tags.ROLES)
                        .setEmbeds(new EmbedBuilder()
                                .setColor(Panels.WARN)
                                .setAuthor("KEY PROBLEM")
                                .setTitle(name + " is below the key minimum")
                                .setDescription(name + " has " + healthy + " healthy leader key"
                                        + (healthy == 1 ? "" : "s") + "; it needs at least " + min
                                        + ". Attack tracking and payment checks for this faction may stall.")
                                .build())
                        .setComponents(ActionRow.of(Button.primary(CustomId.of("keys", "view"), "Open Keys")))
                        .build()).queue());
    }

    /**
     * Final invoices wait until every family faction's attack log has been read, so one faction whose
     * log can't be read holds up every final invoice. Tell that faction's leaders (or Merc Managers).
     */
    public void finalsHeld(FamilyFactionRepository.FamilyFaction faction, java.time.Instant since) {
        String when = "<t:" + since.getEpochSecond() + ":R>";
        layout.get(Layout.CH_LEADERS).map(id -> jda.getTextChannelById(id)).ifPresent((TextChannel channel) ->
                channel.sendMessage(new MessageCreateBuilder()
                        .setContent(faction.leaderRoleId() == null ? Tags.managers() : Tags.role(faction.leaderRoleId()))
                        .setAllowedMentions(Tags.ROLES)
                        .setEmbeds(new EmbedBuilder()
                                .setColor(Panels.WARN)
                                .setAuthor("FINAL INVOICES ON HOLD")
                                .setTitle(faction.name() + "'s attack log can't be read")
                                .setDescription("The bot hasn't been able to read " + faction.name() + "'s attack log since "
                                        + when + ", so no final invoices can go out for any contract (a hit by one of "
                                        + faction.name() + "'s mercs could be missing). Add a working leader key with "
                                        + "faction API access from **Keys** on the merc leader panel.")
                                .build())
                        .build()).queue(null, e -> log.warn("Couldn't post the finals-held alert: {}", e.getMessage())));
    }
}
