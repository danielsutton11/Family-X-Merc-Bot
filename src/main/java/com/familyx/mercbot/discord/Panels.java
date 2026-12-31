package com.familyx.mercbot.discord;

import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.faction.FamilyFactionRepository.FamilyFaction;
import com.familyx.mercbot.keys.ApiKeyRepository;
import com.familyx.mercbot.keys.ApiKeyRepository.FactionKeyCount;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Content for every pinned panel. Phase 1 posts all of them; buttons for features built in
 * later phases reply with a short "coming in phase N" note (see {@code ComingSoonHandler}).
 */
@Component
public class Panels {

    public static final Color BRAND = new Color(0xE8743B);
    public static final Color PRIVATE = new Color(0x3B82D6);
    public static final Color LEADER = new Color(0x8A63D2);
    public static final Color GOOD = new Color(0x2E9E4F);
    public static final Color WARN = new Color(0xE6A817);
    public static final Color BAD = new Color(0xD64545);

    /** A zero-width blank line; Discord trims plain trailing newlines, so this is how to add spacing. */
    public static final String GAP = "\n\u200b";

    /** A blank inline field, used to keep tile grids aligned in threes. */
    private static final MessageEmbed.Field SPACER = new MessageEmbed.Field("​", "​", true);

    /** A message as an embed plus button rows. */
    public record Panel(MessageEmbed embed, List<ActionRow> rows) {
        /** Discord rejects a message whose components share a custom id; fail early with a clear message. */
        public Panel {
            Set<String> seen = new HashSet<>();
            for (ActionRow row : rows) {
                for (var component : row.getActionComponents()) {
                    String id = component.getCustomId();
                    if (id != null && !seen.add(id)) {
                        throw new IllegalStateException("Duplicate component id in panel: " + id);
                    }
                }
            }
        }
    }

    private final TierRepository tiers;
    private final FamilyFactionRepository factions;
    private final ApiKeyRepository keys;
    private final BotSettings settings;
    private final com.familyx.mercbot.payout.PayoutEmbeds payoutEmbeds;
    private final ScriptLink scriptLink;

    public Panels(TierRepository tiers, FamilyFactionRepository factions, ApiKeyRepository keys,
                  BotSettings settings, com.familyx.mercbot.payout.PayoutEmbeds payoutEmbeds, ScriptLink scriptLink) {
        this.payoutEmbeds = payoutEmbeds;
        this.scriptLink = scriptLink;
        this.tiers = tiers;
        this.factions = factions;
        this.keys = keys;
        this.settings = settings;
    }

    // ------------------------------------------------------------------ #merc-requests

    /** The one pinned message in #merc-requests: tiers, how it works, and the buttons. */
    public Panel requestPanel() {
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(PRIVATE)
                .setAuthor("FAMILY X · MERC SERVICE")
                .setTitle("⚔️  Hire the Family X mercs");
        List<Tier> enabled = tiers.findActive().stream().filter(Tier::offered).toList();
        if (enabled.isEmpty()) {
            eb.addField("No tiers available", "Check back soon.", false);
        }
        for (Tier t : enabled) {
            eb.addField(tierIcon(t) + "  " + t.name(),
                    "**" + Money.shortForm(t.pricePerHit()) + "** per hit\n-# " + tierWhoShort(t) + GAP, true);
        }
        pad(eb, enabled.size());
        List<Button> buttons = new java.util.ArrayList<>(List.of(
                Button.primary(CustomId.of("req", "start"), "New Contract")
                        .withEmoji(Emoji.fromUnicode("⚔️")),
                Button.secondary(CustomId.of("req", "mercme"), "Hit Me")
                        .withEmoji(Emoji.fromUnicode("🙋")),
                Button.secondary(CustomId.of("req", "repeat"), "Repeat Previous")
                        .withEmoji(Emoji.fromUnicode("🔁")),
                Button.secondary(CustomId.of("help", "requests"), "Help")
                        .withEmoji(Emoji.fromUnicode("❓"))));
        scriptLink.button().ifPresent(buttons::add); // the 5th button: install the war panel script
        return new Panel(eb.build(), List.of(ActionRow.of(buttons)));
    }

    /** The private guide behind the Help button. */
    public MessageEmbed requestHelp() {
        EmbedBuilder eb = new EmbedBuilder().setColor(PRIVATE).setTitle("❓  How merc contracts work");
        for (Tier t : tiers.findActive()) {
            eb.addField(tierIcon(t) + "  " + t.name() + " · " + Money.full(t.pricePerHit()) + " per hit",
                    tierWho(t), false);
        }
        eb.addField("📖  How it works", "**1** Press **New Contract** and say what you need: Protect Faction, Attack "
                + "Faction or Attack Player/s.\n**2** Pick the targets (and times for a faction).\n**3** Check the "
                + "quote and accept. Everything on it is filled in for you.\n**Hit Me** goes straight to a quote: "
                + "Gold, one hit on you.", false);
        eb.addField("🗡️  Attack types", "**Hospitalize** puts targets in hospital. **Mug** keeps war targets in rotation. "
                + "Protect Faction and Hit Me always hospitalize; otherwise you choose on the quote. Your war enemy before "
                + "the war starts on Mug. You can change it later from your contract's Manage menu.", false);
        eb.addField("⏱️  How long", "Players get a set number of hits each. Factions are hit whenever possible "
                + "between a start and end time (48 hours from the start by default; war contracts start an hour before the war).", false);
        eb.addField("🎛️  Conditions", "Status (online or away), revivable, early discharge and players abroad. "
                + "Hits on players these rule out aren't billed.", false);
        eb.addField("💬  Your contract thread", "Each contract gets a private thread with the Merc Managers in "
                + "#merc-contract-threads. Your control panel, invoice and updates are there too; the bot doesn't DM you.",
                false);
        eb.addField("💰  Paying", "When the contract ends the invoice is posted in your contract's thread. Pay the named leader in Torn.",
                false);
        return eb.build();
    }

    /**
     * The private guide behind the Help button on a contract's control panel: one line per Manage
     * option and the common questions. The due time comes from Settings → payments.
     */
    public MessageEmbed contractHelp(String ref) {
        int due = settings.paymentDueHours();
        return new EmbedBuilder().setColor(PRIVATE).setTitle("❓  Your contract panel")
                .setDescription("Use the **Manage** menu. Some options only show when they apply.\n\n"
                        + "⏸️ **Pause** / ▶️ **Resume** · take your targets off the boards, or put them back\n"
                        + "🎯 **Hit specific user** · allow one hit on someone your conditions hide\n"
                        + "📌 **Remove override** · take back a one-off hit that hasn't been used\n"
                        + "👥 **Choose members** · faction targets: everyone, or only the ones you pick\n"
                        + "🎛️ **Change conditions** · status, revivable, early discharge, abroad, hits or end time\n"
                        + "🕒 **Change start time** · only before it starts; the end moves with it\n"
                        + "🗡️ **Change attack type** · Hospitalize or Mug, for hits from now on\n"
                        + "✅ **Accept a rejected hit** · count a hit the bot turned down\n"
                        + "🤝 **Delegate control** · let faction members use this panel; you still pay\n"
                        + "⏹️ **End now** · close it; the invoice follows a few minutes later\n"
                        + "✖️ **Cancel** · only before the first accepted hit; nothing is billed")
                .addField("What do I pay?", "Only accepted hits. One invoice when it ends, posted here, due in "
                        + due + (due == 1 ? " hour." : " hours."), false)
                .addField("How do I pay?", "Trade the total to the payee on the invoice with **" + ref
                        + "** in the description.", false)
                .addField("Got a question?", "Post it in this thread. Merc Managers will see it.", false)
                .setFooter("Full guide: 📘 Requester guide in #merc-requests")
                .build();
    }

    // ------------------------------------------------------------------ #merc-signup

    public Panel signupPanel() {
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(new Color(0x3FA39A))
                .setAuthor("FAMILY X · MERC SERVICE")
                .setTitle("🗡️  Become a merc")
                .setDescription("Earn from every hit you land on a Family X contract." + GAP);
        List<Tier> active = tiers.findActive();
        for (Tier t : active) {
            eb.addField(tierIcon(t) + "  " + t.name(), signupNeeds(t) + GAP, true);
        }
        pad(eb, active.size());
        eb.addField("📖  How it works", """
                **1**  Join and link your Torn account
                **2**  Your tiers are checked daily and given as roles
                **3**  Claim and hit targets on your tier boards
                **4**  Get paid your share when the contract settles""" + GAP, false);
        eb.setFooter("🔑 You'll need a Limited Torn API key for the merits check");
        return new Panel(eb.build(), List.of(ActionRow.of(
                Button.primary(CustomId.of("merc", "join"), "Join").withEmoji(Emoji.fromUnicode("✅")),
                Button.secondary(CustomId.of("merc", "profile"), "My profile")
                        .withEmoji(Emoji.fromUnicode("👤")))));
    }

    /** What a merc needs for a tier, kept short so the three cards line up. */
    static String signupNeeds(Tier t) {
        if (t.requiresStricken()) return "Silver\n-# + Stricken";
        if (t.perkOrStricken()) return "hosp merits\n-# + hosp perk or Stricken";
        if (t.requiresMerits()) return "hosp merits\n-# + hosp perk";
        return "Open to all\n-# no requirements";
    }

    // ------------------------------------------------------------------ #merc-leaderboard

    public Panel leaderboard() {
        EmbedBuilder eb = new EmbedBuilder()
                .setColor(new Color(0xD9A400))
                .setAuthor("LEADERBOARD")
                .setTitle("🏆  Top mercs")
                .setDescription("No hits yet. Standings appear here once contracts start.");
        return new Panel(eb.build(), List.of());
    }

    // ------------------------------------------------------------------ #merc-management

    public Panel leaderPanel() {
        int min = settings.minLeaderKeysPerFaction();
        List<FamilyFaction> family = factions.findActive();

        EmbedBuilder eb = new EmbedBuilder()
                .setColor(LEADER)
                .setAuthor("MERC MANAGERS")
                .setTitle("🛡️  Merc control panel")
                .setTimestamp(Instant.now())
                .setFooter("Last updated");

        // ---- leader keys: one tile per faction
        eb.addField("🔑  Leader keys", "-# Each faction needs " + min + " healthy keys to track attacks and payments.",
                false);
        int short_ = addKeyTiles(eb, family, min);

        // ---- tiers
        List<Tier> tierList = tiers.findActive();
        eb.addField("🏷️  Tiers", "-# Prices per hit. Change them in Tiers & pricing.", false);
        for (Tier t : tierList) {
            eb.addField(tierIcon(t) + "  " + t.name(),
                    Money.shortForm(t.pricePerHit()) + " per hit\n-# " + tierStatus(t) + GAP, true);
        }
        pad(eb, tierList.size());

        eb.setDescription((family.isEmpty()
                ? "⚠️ No family factions set up yet. Open **Settings → Factions**."
                : short_ == 0
                ? "✅ All factions have enough keys."
                : "⚠️ **" + short_ + " of " + family.size() + "** factions need more keys. Use **Keys** to add one.") + GAP);

        var open = SettingsMenu.actions("leaders").setPlaceholder("Open…");
        SettingsMenu.option(open, "📋", "Contracts", "Live, waiting and finished contracts", "lcon", "view");
        SettingsMenu.option(open, "💰", "Invoices & payouts", "Mark paid, remind, resend, payouts", "inv", "view");
        SettingsMenu.option(open, "🗡️", "Mercs", "Signed-up mercs and their status", "mercs", "view");
        SettingsMenu.option(open, "🧾", "Requesters", "Reputation, discounts, blacklist", "reqs", "view");
        SettingsMenu.option(open, "🏷️", "Tiers & pricing", "Prices and requirements", "tiers", "view");
        SettingsMenu.option(open, "📊", "Reports", "Revenue, hits and the audit log", "rep", "view");
        SettingsMenu.option(open, "🔑", "Keys", "Leader API keys per faction", "keys", "view");
        SettingsMenu.option(open, "⚙️", "Settings", "Every setting, by group", "settings", "view");
        return new Panel(eb.build(), List.of(ActionRow.of(open.build())));
    }

    // ------------------------------------------------------------------ #merc-payouts

    public Panel payouts(FamilyFaction faction) {
        var look = payoutEmbeds.embed(faction);
        return new Panel(look.embed(), look.rows());
    }

    // ------------------------------------------------------------------ helpers

    /** On, switched off by a Merc Manager, or hidden because nobody holds it. */
    public static String tierStatus(Tier t) {
        if (!t.enabled()) return "Off ⏸️";
        if (t.autoHidden()) return "Hidden (empty) 💤";
        return "On ✅";
    }

    public static String tierIcon(Tier t) {
        return switch (t.rank()) {
            case 1 -> "🥉";
            case 2 -> "🥈";
            case 3 -> "🥇";
            default -> "🏷️";
        };
    }

    /** Who does the hits at this tier, in requester-friendly words. */
    public static String tierWho(Tier t) {
        if (t.requiresStricken()) return "hosp merits, hosp perk and Stricken";
        if (t.perkOrStricken()) return "hosp merits and hosp perk or Stricken";
        if (t.requiresMerits()) return "hosp merits and hosp perk";
        return "Any merc";
    }

    /** Shorter version for side-by-side tier cards. */
    public static String tierWhoShort(Tier t) {
        if (t.requiresStricken()) return "Silver + Stricken";
        if (t.perkOrStricken()) return "Merits + hosp perk or Stricken";
        if (t.requiresMerits()) return "Merits + hosp perk";
        return "Any merc";
    }

    /** One tile per faction with its key count; returns how many factions are below the minimum. */
    private int addKeyTiles(EmbedBuilder eb, List<FamilyFaction> family, int min) {
        Map<Long, FactionKeyCount> counts = keys.leaderKeyCountsByFaction();
        int belowMin = 0;
        for (FamilyFaction f : family) {
            FactionKeyCount c = counts.getOrDefault(f.tornFactionId(), new FactionKeyCount(f.tornFactionId(), 0, 0, 0));
            String dot = c.healthy() >= min ? "🟢" : c.healthy() > 0 ? "🟠" : "🔴";
            if (c.healthy() < min) belowMin++;
            eb.addField(dot + "  " + f.name(), "**" + c.healthy() + " / " + min + "** keys"
                    + (c.bsp() > 0 ? "\n-# " + c.bsp() + " with BSP" : "\n-# no BSP") + GAP, true);
        }
        pad(eb, family.size());
        return belowMin;
    }

    /** Pads an inline-field grid to a multiple of three so the next section starts on its own line. */
    private static void pad(EmbedBuilder eb, int tiles) {
        int remainder = tiles % 3;
        if (remainder != 0) {
            for (int i = remainder; i < 3; i++) {
                eb.addField(SPACER);
            }
        }
    }
}
