package com.familyx.mercbot.merc;

import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.discord.ChannelCards;
import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.discord.KeyAlerts;
import com.familyx.mercbot.discord.Layout;
import com.familyx.mercbot.discord.LeaderPanelService;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.keys.ApiKeyRepository;
import com.familyx.mercbot.keys.ApiKeyRepository.Kind;
import com.familyx.mercbot.keys.ApiKeyRepository.StoredKey;
import com.familyx.mercbot.keys.ApiKeyService;
import com.familyx.mercbot.merc.MercRepository.Merc;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * People and keys leaving the service on their own:
 * <ul>
 *   <li>Someone leaves the Discord: if a merc, they're taken out of service (as if they'd pressed
 *   "Leave the service"); any leader keys they own are removed.</li>
 *   <li>A key that has been failing for {@link #BROKEN_FOR} is removed; a merc whose key it was is
 *   taken out of service and told.</li>
 * </ul>
 * Earned shares stay owed either way. Merc Managers get a short note in #merc-management.
 */
@Service
public class MercDepartures {

    private static final Logger log = LoggerFactory.getLogger(MercDepartures.class);
    static final Duration NOTE_KEEP = Duration.ofDays(1);
    public static final Duration BROKEN_FOR = Duration.ofDays(7);

    private final MercRepository mercs;
    private final MercService service;
    private final RoleSync roles;
    private final TierRepository tiers;
    private final FamilyFactionRepository factions;
    private final ChannelCards cards;
    private final ApiKeyRepository keys;
    private final ApiKeyService keyService;
    private final BotSettings settings;
    private final Dms dms;
    private final ObjectProvider<KeyAlerts> keyAlerts;
    private final ObjectProvider<LeaderPanelService> leaderPanel;
    private final ObjectProvider<JDA> jda;
    private final BotProperties props;

    public MercDepartures(MercRepository mercs, MercService service, RoleSync roles, TierRepository tiers,
                          FamilyFactionRepository factions, ChannelCards cards, ApiKeyRepository keys,
                          ApiKeyService keyService, BotSettings settings, Dms dms,
                          ObjectProvider<KeyAlerts> keyAlerts, ObjectProvider<LeaderPanelService> leaderPanel,
                          ObjectProvider<JDA> jda, BotProperties props) {
        this.mercs = mercs;
        this.service = service;
        this.roles = roles;
        this.tiers = tiers;
        this.factions = factions;
        this.cards = cards;
        this.keys = keys;
        this.keyService = keyService;
        this.settings = settings;
        this.dms = dms;
        this.keyAlerts = keyAlerts;
        this.leaderPanel = leaderPanel;
        this.jda = jda;
        this.props = props;
    }

    // ------------------------------------------------------------------ leaving the Discord

    public boolean leftDiscord(long discordId) {
        return leftDiscord(discordId, null);
    }

    /**
     * Someone left the server. Mercs are taken out of service and leader keys removed; anyone else
     * is ignored. Returns whether anything changed.
     */
    public synchronized boolean leftDiscord(long discordId, String discordName) {
        Merc m = mercs.findByDiscord(discordId).filter(Merc::active).orElse(null);
        List<StoredKey> leaderKeys = keys.findByOwner(discordId, Kind.LEADER);
        if (m == null && leaderKeys.isEmpty()) {
            return false;
        }
        StringBuilder text = new StringBuilder();
        if (m != null) {
            String tier = highestTier(m);
            service.leave(m);
            text.append(note(m.name(), m.tornId(), factionName(m.factionId()), tier));
            log.info("Merc {} [{}] left the Discord; taken out of service", m.name(), m.tornId());
        }
        if (!leaderKeys.isEmpty()) {
            keyService.removeLeaderKeys(discordId);
            String removed = leaderKeysRemoved(leaderKeys);
            if (m == null) {
                StoredKey k = leaderKeys.getFirst();
                text.append(discordName == null ? "<@" + discordId + ">" : discordName)
                        .append(" · Torn [").append(k.ownerTornId()).append("]")
                        .append(Optional.ofNullable(factionName(k.factionId())).map(f -> " · " + f).orElse(""))
                        .append("\n").append(removed);
            } else {
                text.append("\n").append(removed);
            }
            log.info("Leader key owner {} left the Discord; {} leader key(s) removed", discordId, leaderKeys.size());
            afterLeaderKeysRemoved(leaderKeys);
        }
        cards.post(Layout.CH_LEADERS, "LEFT_DISCORD", new EmbedBuilder().setColor(Panels.WARN)
                .setAuthor("FAMILY X MERCS")
                .setTitle(m != null ? "🚪  Merc left the Discord" : "🚪  Leader left the Discord")
                .setDescription(text.toString())
                .build(), NOTE_KEEP);
        return true;
    }

    public static String note(String name, long tornId, String faction, String tier) {
        StringBuilder who = new StringBuilder(name + " [" + tornId + "]");
        if (faction != null) {
            who.append(" · ").append(faction);
        }
        if (tier != null) {
            who.append(" · ").append(tier);
        }
        return who + "\nTaken out of service and their merc key removed."
                + "\n-# Earned shares are still owed. If they come back, they sign up again.";
    }

    /** "Their 2 leader keys were removed (Med X now has 1 / 2)." */
    private String leaderKeysRemoved(List<StoredKey> removed) {
        int min = settings.minLeaderKeysPerFaction();
        var counts = keys.leaderKeyCountsByFaction();
        Set<Long> factionIds = new LinkedHashSet<>();
        removed.forEach(k -> { if (k.factionId() != null) factionIds.add(k.factionId()); });
        List<String> now = factionIds.stream().map(f -> {
            var c = counts.get(f);
            return factionName(f) + " now has " + (c == null ? 0 : c.healthy()) + " / " + min;
        }).toList();
        return "Their " + removed.size() + " leader key" + (removed.size() == 1 ? " was" : "s were") + " removed"
                + (now.isEmpty() ? "." : " (" + String.join(", ", now) + ").");
    }

    private void afterLeaderKeysRemoved(List<StoredKey> removed) {
        KeyAlerts alerts = keyAlerts.getIfAvailable();
        if (alerts != null) {
            removed.stream().map(StoredKey::factionId).filter(java.util.Objects::nonNull).distinct()
                    .forEach(alerts::checkFactionMinimum);
        }
        Optional.ofNullable(leaderPanel.getIfAvailable()).ifPresent(LeaderPanelService::refresh);
    }

    // ------------------------------------------------------------------ daily sweep

    /**
     * 04:47 UTC daily, after the key health check (04:17) and the merc check (04:37): keys broken
     * for 7 days are removed, and leader key owners who left while the bot was offline are caught.
     */
    @Scheduled(cron = "0 47 4 * * *", zone = "UTC")
    public void daily() {
        removeLongBrokenKeys();
        for (long owner : keys.leaderKeyOwners()) {
            if (isMember(owner).filter(in -> !in).isPresent()) {
                leftDiscord(owner, null);
            }
        }
    }

    /** Removes keys that have been failing for {@link #BROKEN_FOR}. Returns how many were removed. */
    public synchronized int removeLongBrokenKeys() {
        int removed = 0;
        for (StoredKey k : keys.failingSince(Instant.now().minus(BROKEN_FOR))) {
            removed++;
            String reason = k.unhealthyReason() == null ? "not working" : k.unhealthyReason();
            if (k.kind() == Kind.MERC) {
                Merc m = mercs.findByDiscord(k.ownerDiscordId()).filter(Merc::active).orElse(null);
                if (m == null) {
                    keys.deleteById(k.id());
                    continue;
                }
                String tier = highestTier(m);
                service.leave(m); // deletes their merc key too
                dms.sendText(m.discordId(), Dms.Clean.after("KEY_EXPIRED", Duration.ofDays(7)),
                        "⚠️ You've been taken out of the Family X merc service because your Torn API key hasn't worked "
                                + "for 7 days (" + reason + "). Shares you've already earned are still paid. "
                                + "To come back, sign up again in #merc-signup with a working key.");
                cards.post(Layout.CH_LEADERS, "KEY_EXPIRED", new EmbedBuilder().setColor(Panels.WARN)
                        .setAuthor("FAMILY X MERCS")
                        .setTitle("🔑  Merc taken out of service")
                        .setDescription(brokenMercNote(m.name(), m.tornId(), factionName(m.factionId()), tier, reason))
                        .build(), NOTE_KEEP);
                log.info("Merc {} [{}] taken out of service: key broken for 7 days ({})", m.name(), m.tornId(), reason);
            } else {
                keys.deleteById(k.id());
                keyService.invalidatePool();
                String faction = factionName(k.factionId());
                var c = k.factionId() == null ? null : keys.leaderKeyCountsByFaction().get(k.factionId());
                cards.post(Layout.CH_LEADERS, "KEY_EXPIRED", new EmbedBuilder().setColor(Panels.WARN)
                        .setAuthor("FAMILY X MERCS")
                        .setTitle("🔑  Leader key removed")
                        .setDescription(brokenLeaderNote(k.ownerDiscordId(), faction, reason,
                                c == null ? 0 : c.healthy(), settings.minLeaderKeysPerFaction()))
                        .build(), NOTE_KEEP);
                Optional.ofNullable(leaderPanel.getIfAvailable()).ifPresent(LeaderPanelService::refresh);
                log.info("Leader key {} for {} removed: broken for 7 days ({})", k.id(), faction, reason);
            }
        }
        return removed;
    }

    public static String brokenMercNote(String name, long tornId, String faction, String tier, String reason) {
        StringBuilder who = new StringBuilder(name + " [" + tornId + "]");
        if (faction != null) {
            who.append(" · ").append(faction);
        }
        if (tier != null) {
            who.append(" · ").append(tier);
        }
        return who + "\nTheir key hadn't worked for 7 days (" + reason + "), so they were taken out of service "
                + "and the key removed. They've been told by DM."
                + "\n-# Earned shares are still owed. They can sign up again with a working key.";
    }

    public static String brokenLeaderNote(long ownerDiscordId, String faction, String reason, int healthy, int min) {
        return "<@" + ownerDiscordId + ">'s key" + (faction == null ? "" : " for " + faction)
                + " hadn't worked for 7 days (" + reason + "), so it was removed."
                + (faction == null ? "" : "\n" + faction + " has " + healthy + " / " + min + " healthy keys.");
    }

    // ------------------------------------------------------------------ helpers

    /** Whether this Discord user is in the server; empty if Discord couldn't say. */
    private Optional<Boolean> isMember(long discordId) {
        JDA api = jda.getIfAvailable();
        Guild guild = api == null ? null : api.getGuildById(props.guildId());
        if (guild == null) {
            return Optional.empty();
        }
        try {
            guild.retrieveMemberById(discordId).complete();
            return Optional.of(true);
        } catch (ErrorResponseException e) {
            return e.getErrorResponse() == ErrorResponse.UNKNOWN_MEMBER ? Optional.of(false) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private String factionName(Long factionId) {
        return factionId == null ? null
                : factions.find(factionId).map(FamilyFactionRepository.FamilyFaction::name).orElse("Faction " + factionId);
    }

    private String highestTier(Merc m) {
        List<Tier> active = tiers.findActive();
        Set<Integer> held = roles.tiersFor(m, active, roles.facts(m).optedOut());
        return active.stream().filter(t -> held.contains(t.id())).max(Comparator.comparingInt(Tier::rank))
                .map(Tier::name).orElse(null);
    }
}
