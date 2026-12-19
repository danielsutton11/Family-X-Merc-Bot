package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.discord.Access;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Money;
import com.familyx.mercbot.discord.PanelRefresher;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Screen;
import com.familyx.mercbot.discord.setup.SetupService;
import com.familyx.mercbot.merc.RoleSync;
import com.familyx.mercbot.merc.TierAvailability;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.PriceVersion;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.modals.Modal;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Leader panel → Tiers & pricing (scope doc 6.1): create, edit or retire tiers; every price
 * change is a new price version. Also the two tier settings (scope doc 5.2).
 */
@Component
public class TiersHandler implements InteractionHandler {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy").withZone(ZoneOffset.UTC);
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9 '-]{0,29}$");

    private final TierRepository tiers;
    private final BotSettings settings;
    private final RoleSync roles;
    private final TierAvailability availability;
    private final PanelRefresher panels;
    private final SetupService setup;
    private final AuditService audit;

    public TiersHandler(TierRepository tiers, BotSettings settings, RoleSync roles, TierAvailability availability,
                        PanelRefresher panels, SetupService setup, AuditService audit) {
        this.tiers = tiers;
        this.settings = settings;
        this.roles = roles;
        this.availability = availability;
        this.panels = panels;
        this.setup = setup;
        this.audit = audit;
    }

    @Override
    public String action() {
        return "tiers";
    }

    @Override
    public Access.Level access() {
        return Access.Level.MERC_MANAGER;
    }

    // ------------------------------------------------------------------ buttons

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        act(event, id);
    }

    @Override
    public void act(net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        switch (id.sub()) {
            case "view" -> list(null).show(event);
            case "add" -> event.replyModal(detailsModal(null)).queue();
            case "edit" -> withTier(id, event, t -> {
                event.replyModal(detailsModal(t)).queue();
                return null;
            });
            case "exclusive" -> {
                boolean on = !settings.exclusiveTiers();
                settings.set(BotSettings.EXCLUSIVE_TIERS, on, user);
                audit.log(user, "SETTING_CHANGED", "setting:" + BotSettings.EXCLUSIVE_TIERS, Map.of("value", !on),
                        Map.of("value", on), "Turned exclusive tiers **" + (on ? "on" : "off") + "**");
                roles.syncAllInBackground(availability::evaluate);
                list("✅ Exclusive tiers turned " + (on ? "on" : "off") + ". Merc roles are updating now.").show(event);
            }
            case "autodisable" -> {
                boolean on = !settings.autoDisableEmptyTiers();
                settings.set(BotSettings.AUTO_DISABLE_EMPTY_TIERS, on, user);
                audit.log(user, "SETTING_CHANGED", "setting:" + BotSettings.AUTO_DISABLE_EMPTY_TIERS,
                        Map.of("value", !on), Map.of("value", on),
                        "Turned auto-disable empty tiers **" + (on ? "on" : "off") + "**");
                InteractionHook hook = Screen.deferInPlace(event);
                availability.evaluate();
                list("✅ Auto-disable empty tiers turned " + (on ? "on" : "off") + ".").show(hook);
            }
            case "toggle" -> withTier(id, event, t -> {
                tiers.setEnabled(t.id(), !t.enabled());
                audit.log(user, t.enabled() ? "TIER_SWITCHED_OFF" : "TIER_SWITCHED_ON", "tier:" + t.id(), null, null,
                        "Switched **" + t.name() + "** " + (t.enabled() ? "off" : "on"));
                panels.tiersChanged();
                return tier(t.id(), t.enabled()
                        ? "⏸️ Switched off. It's hidden from the request panel until you switch it back on."
                        : "▶️ Switched on.");
            });
            case "retire" -> withTier(id, event, t -> Screen.of(new EmbedBuilder().setColor(Panels.WARN)
                            .setTitle("🗑️  Retire " + t.name() + "?")
                            .setDescription("It stops being offered, its role is removed from every merc, and its "
                                    + "board channel is deleted. Past contracts keep their records.").build(),
                    ActionRow.of(
                            Button.danger(CustomId.of("tiers", "retireconfirm", t.id()), "Retire"),
                            Button.secondary(CustomId.of("tiers", "open", t.id()), "Cancel"))));
            case "retireconfirm" -> {
                Optional<Tier> t = tiers.find(Integer.parseInt(id.arg(0)));
                if (t.isEmpty()) {
                    list("That tier no longer exists.").show(event);
                    return;
                }
                InteractionHook hook = Screen.deferInPlace(event);
                if (event.getGuild() != null) {
                    setup.removeTier(event.getGuild(), t.get());
                }
                tiers.retire(t.get().id());
                audit.log(user, "TIER_RETIRED", "tier:" + t.get().id(), Map.of("name", t.get().name()), null,
                        "Retired **" + t.get().name() + "**");
                panels.tiersChanged();
                availability.evaluate();
                list("🗑️ Retired **" + t.get().name() + "**.").show(hook);
            }
            case "open" -> withTier(id, event, t -> tier(t.id(), null));
            default -> list("Unknown option.").show(event);
        }
    }

    // ------------------------------------------------------------------ menus

    @Override
    public void stringSelect(StringSelectInteractionEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        String value = event.getValues().getFirst();
        switch (id.sub()) {
            case "pick" -> tier(Integer.parseInt(value), null).show(event);
            case "needs" -> {
                Optional<Tier> t = tiers.find(Integer.parseInt(id.arg(0)));
                if (t.isEmpty()) {
                    list("That tier no longer exists.").show(event);
                    return;
                }
                boolean merits = !"any".equals(value);
                boolean stricken = "stricken".equals(value);
                tiers.setRequirements(t.get().id(), merits, merits, stricken, "perkorstricken".equals(value));
                audit.log(user, "TIER_REQUIREMENTS", "tier:" + t.get().id(), Map.of("needs", Panels.tierWhoShort(t.get())),
                        Map.of("needs", value), "Changed what **" + t.get().name() + "** needs to: " + needsLabel(value));
                roles.syncAllInBackground(availability::evaluate);
                panels.tiersChanged();
                tier(t.get().id(), "✅ Requirements saved. Merc roles are updating now.").show(event);
            }
            default -> list("Unknown option.").show(event);
        }
    }

    // ------------------------------------------------------------------ add / edit box

    @Override
    public void modal(ModalInteractionEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        InteractionHook hook = Screen.deferInPlace(event);
        boolean adding = "addsubmit".equals(id.sub());
        Optional<Tier> existing = adding ? Optional.empty() : tiers.find(Integer.parseInt(id.arg(0)));
        if (!adding && existing.isEmpty()) {
            list("That tier no longer exists.").show(hook);
            return;
        }

        String name = value(event, "name");
        long price = Money.parse(value(event, "price"));
        Integer colour = parseColour(value(event, "colour"));
        Integer rank = parseInt(value(event, "rank"));
        String problem = !NAME.matcher(name).matches() ? "Names can use letters, numbers, spaces, ' and - (up to 30)."
                : tiers.nameTaken(name, existing.map(Tier::id).orElse(-1)) ? "There's already a tier called " + name + "."
                : price <= 0 ? "The price wasn't understood. Try 2.4m or 2,400,000."
                : colour == null ? "The colour should be a hex code like #C0C0C0."
                : rank == null || rank < 1 || rank > 99 ? "Rank should be a number from 1 (lowest) to 99."
                : !value(event, "hosp").isBlank() && parseHours(value(event, "hosp")) == null
                ? "Expected hospital time should look like 2-4 (hours, min-max)."
                : null;
        if (problem != null) {
            (adding ? list("❌ " + problem) : tier(existing.get().id(), "❌ " + problem)).show(hook);
            return;
        }

        int tierId;
        String notice;
        if (adding) {
            tierId = tiers.create(name, rank, colour, false, false, false, price, user);
            Integer[] hosp = parseHours(value(event, "hosp"));
            if (hosp != null) {
                tiers.addPrice(tierId, price, hosp[0], hosp[1], user);
            }
            audit.log(user, "TIER_CREATED", "tier:" + tierId, null,
                    Map.of("name", name, "price", price, "rank", rank),
                    "Created tier **" + name + "** at " + Money.full(price) + " per hit");
            notice = "✅ Created **" + name + "**. Its role and channel have been made. Pick what it needs below.";
        } else {
            Tier t = existing.get();
            tierId = t.id();
            tiers.updateDetails(tierId, name, rank, colour);
            Integer[] hospBefore = tiers.expectedHosp(tierId);
            Integer[] hosp = value(event, "hosp").isBlank() ? new Integer[] {null, null} : parseHours(value(event, "hosp"));
            boolean hospChanged = !java.util.Arrays.equals(hospBefore, hosp);
            if (price != t.pricePerHit() || hospChanged) {
                tiers.addPrice(tierId, price, hosp[0], hosp[1], user);
            }
            audit.log(user, "TIER_EDITED", "tier:" + tierId,
                    Map.of("name", t.name(), "price", t.pricePerHit(), "rank", t.rank(), "colour", t.colour()),
                    Map.of("name", name, "price", price, "rank", rank, "colour", colour),
                    "Edited tier **" + name + "**" + (price != t.pricePerHit()
                            ? " (price " + Money.full(t.pricePerHit()) + " → " + Money.full(price) + ")" : ""));
            if (hospChanged) {
                audit.log(user, "TIER_EXPECTED_HOSP", "tier:" + tierId, Map.of("range", String.valueOf(hoursRange(hospBefore))),
                        Map.of("range", String.valueOf(hoursRange(hosp))), "Set **" + name + "**'s expected hospital time to "
                                + (hosp[0] == null ? "not set" : hoursRange(hosp) + " hours"));
            }
            notice = "✅ Saved." + (price != t.pricePerHit() ? " New contracts use the new price." : "");
        }
        Guild guild = event.getGuild();
        if (guild != null) {
            setup.syncTiers(guild);
        }
        panels.tiersChanged();
        roles.syncAllInBackground(availability::evaluate);
        tier(tierId, notice).show(hook);
    }

    // ------------------------------------------------------------------ screens

    private Screen list(String notice) {
        List<Tier> active = tiers.findActive();
        Map<Integer, Integer> holders = roles.holderCounts();
        boolean exclusive = settings.exclusiveTiers();
        boolean autoDisable = settings.autoDisableEmptyTiers();

        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.LEADER).setAuthor("MERC MANAGERS")
                .setTitle("🏷️  Tiers & pricing")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Prices apply to new contracts; running contracts keep the price they were quoted."
                        + Panels.GAP);
        for (Tier t : active) {
            int n = holders.getOrDefault(t.id(), 0);
            eb.addField(Panels.tierIcon(t) + "  " + t.name(), "**" + Money.shortForm(t.pricePerHit()) + "** per hit\n-# "
                    + Panels.tierWhoShort(t) + " · " + n + (n == 1 ? " merc" : " mercs") + " · "
                    + Panels.tierStatus(t) + Panels.GAP, true);
        }
        for (int i = active.size() % 3; i != 0 && i < 3; i++) {
            eb.addBlankField(true);
        }
        eb.addField("⚙️  Tier settings", "Exclusive tiers: **" + (exclusive ? "On" : "Off") + "**\n"
                + "-# each merc holds only their highest tier\n"
                + "Auto-disable empty tiers: **" + (autoDisable ? "On" : "Off") + "**\n"
                + "-# tiers nobody holds are hidden from the request panel", false);

        StringSelectMenu.Builder pick = StringSelectMenu.create(CustomId.of("tiers", "pick"))
                .setPlaceholder("Edit a tier…");
        for (Tier t : active) {
            pick.addOption(t.name(), Integer.toString(t.id()), Money.shortForm(t.pricePerHit()) + " per hit",
                    Emoji.fromUnicode(Panels.tierIcon(t)));
        }
        List<ActionRow> rows = new java.util.ArrayList<>();
        if (!active.isEmpty()) {
            rows.add(ActionRow.of(pick.build()));
        }
        var change = com.familyx.mercbot.discord.SettingsMenu.actions("tiers");
        com.familyx.mercbot.discord.SettingsMenu.option(change, "➕", "Add tier", "Name, price and requirements",
                "tiers", "add");
        com.familyx.mercbot.discord.SettingsMenu.option(change, "🔀", "Turn exclusive tiers " + (exclusive ? "off" : "on"),
                "Now: " + (exclusive ? "On" : "Off"), "tiers", "exclusive");
        com.familyx.mercbot.discord.SettingsMenu.option(change, "💤", "Turn auto-disable " + (autoDisable ? "off" : "on"),
                "Now: " + (autoDisable ? "On" : "Off"), "tiers", "autodisable");
        rows.add(ActionRow.of(change.build()));
        rows.add(com.familyx.mercbot.discord.SettingsMenu.groups("tiers"));
        return new Screen(eb.build(), rows);
    }

    private Screen tier(int tierId, String notice) {
        Optional<Tier> found = tiers.find(tierId);
        if (found.isEmpty()) {
            return list("That tier no longer exists.");
        }
        Tier t = found.get();
        int n = roles.holderCounts().getOrDefault(t.id(), 0);
        StringBuilder history = new StringBuilder();
        for (PriceVersion v : tiers.priceHistory(t.id(), 5)) {
            history.append("-# ").append(Money.full(v.price())).append(" from ").append(DAY.format(v.from()))
                    .append(v.createdBy() == null ? "" : " (set by <@" + v.createdBy() + ">)").append('\n');
        }
        EmbedBuilder eb = new EmbedBuilder().setColor(new Color(t.colour())).setAuthor("TIERS & PRICING")
                .setTitle(Panels.tierIcon(t) + "  " + t.name())
                .setDescription((notice == null ? "" : notice) + Panels.GAP)
                .addField("Price", Money.full(t.pricePerHit()) + " per hit" + Panels.GAP, true)
                .addField("Needs", Panels.tierWhoShort(t) + Panels.GAP, true)
                .addField("Status", Panels.tierStatus(t) + " · " + n + (n == 1 ? " merc" : " mercs") + Panels.GAP, true)
                .addField("Price history", history.toString().trim(), false)
                .setFooter("Rank " + t.rank() + " · colour #" + String.format("%06X", t.colour() & 0xFFFFFF));

        String needs = t.requiresStricken() ? "stricken" : t.perkOrStricken() ? "perkorstricken"
                : t.requiresMerits() ? "merits" : "any";
        StringSelectMenu needsMenu = StringSelectMenu.create(CustomId.of("tiers", "needs", t.id()))
                .addOption("Needs: any merc", "any")
                .addOption("Needs: hosp merits + hosp perk", "merits")
                .addOption("Needs: merits + hosp perk or Stricken", "perkorstricken")
                .addOption("Needs: merits + hosp perk + Stricken", "stricken")
                .setDefaultValues(needs).build();
        return Screen.of(eb.build(),
                ActionRow.of(needsMenu),
                ActionRow.of(tierActions(t).build()),
                com.familyx.mercbot.discord.SettingsMenu.groups("tiers"));
    }

    private StringSelectMenu.Builder tierActions(Tier t) {
        var change = com.familyx.mercbot.discord.SettingsMenu.actions("tiers").setPlaceholder("Change " + t.name() + "…");
        com.familyx.mercbot.discord.SettingsMenu.option(change, "✏️", "Edit details", "Name, price, colour, rank",
                "tiers", "edit", t.id());
        com.familyx.mercbot.discord.SettingsMenu.option(change, t.enabled() ? "⏸️" : "▶️", t.enabled() ? "Switch off" : "Switch on",
                t.enabled() ? "Hidden from new requests" : "Offered on new requests", "tiers", "toggle", t.id());
        com.familyx.mercbot.discord.SettingsMenu.option(change, "🗑️", "Retire", "Asks to confirm", "tiers", "retire", t.id());
        com.familyx.mercbot.discord.SettingsMenu.option(change, "⬅️", "All tiers", null, "tiers", "view");
        return change;
    }

    /** "2-4" or "1.5–3" hours → {min, max} seconds; null when it doesn't read. */
    public static Integer[] parseHours(String s) {
        if (s == null) {
            return null;
        }
        String[] parts = s.strip().replace("–", "-").replace("h", "").split("-");
        if (parts.length != 2) {
            return null;
        }
        try {
            double lo = Double.parseDouble(parts[0].strip());
            double hi = Double.parseDouble(parts[1].strip());
            if (lo < 0 || hi <= 0 || lo > hi || hi > 200) {
                return null;
            }
            return new Integer[] {(int) Math.round(lo * 3600), (int) Math.round(hi * 3600)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** {min, max} seconds → "2-4"; null when not set. */
    public static String hoursRange(Integer[] r) {
        if (r == null || r[0] == null || r[1] == null) {
            return null;
        }
        return num(r[0] / 3600.0) + "-" + num(r[1] / 3600.0);
    }

    private static String num(double h) {
        return h == Math.rint(h) ? Long.toString((long) h) : Double.toString(Math.round(h * 10) / 10.0);
    }

    private Modal detailsModal(Tier t) {
        int nextRank = tiers.findActive().stream().mapToInt(Tier::rank).max().orElse(0) + 1;
        TextInput name = TextInput.create("name", TextInputStyle.SHORT)
                .setRequired(true).setMaxLength(30).setValue(t == null ? null : t.name()).build();
        TextInput price = TextInput.create("price", TextInputStyle.SHORT)
                .setRequired(true).setMaxLength(20).setPlaceholder("e.g. 2.4m")
                .setValue(t == null ? null : Money.shortForm(t.pricePerHit()).replace("$", "")).build();
        TextInput colour = TextInput.create("colour", TextInputStyle.SHORT)
                .setRequired(true).setMaxLength(7).setPlaceholder("#C0C0C0")
                .setValue(t == null ? null : String.format("#%06X", t.colour() & 0xFFFFFF)).build();
        TextInput rank = TextInput.create("rank", TextInputStyle.SHORT)
                .setRequired(true).setMaxLength(2)
                .setValue(Integer.toString(t == null ? nextRank : t.rank())).build();
        TextInput expected = TextInput.create("hosp", TextInputStyle.SHORT)
                .setRequired(false).setMaxLength(11).setPlaceholder("e.g. 2-4 (blank = not set)")
                .setValue(t == null ? null : hoursRange(tiers.expectedHosp(t.id()))).build();
        return Modal.create(t == null ? CustomId.of("tiers", "addsubmit") : CustomId.of("tiers", "editsubmit", t.id()),
                        t == null ? "Add a tier" : "Edit " + t.name())
                .addComponents(Label.of("Name (also the role and channel name)", name), Label.of("Price per hit", price),
                        Label.of("Colour (hex)", colour), Label.of("Rank (1 = lowest)", rank),
                        Label.of("Expected hospital time, hours (min–max)", expected))
                .build();
    }

    // ------------------------------------------------------------------ helpers

    private void withTier(CustomId id, net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent event, java.util.function.Function<Tier, Screen> work) {
        Optional<Tier> t = tiers.find(Integer.parseInt(id.arg(0)));
        if (t.isEmpty()) {
            list("That tier no longer exists.").show(event);
            return;
        }
        Screen screen = work.apply(t.get());
        if (screen != null) {
            screen.show(event);
        }
    }

    private static String value(ModalInteractionEvent event, String field) {
        return event.getValue(field) == null ? "" : event.getValue(field).getAsString().trim();
    }

    private static Integer parseColour(String text) {
        String hex = text.startsWith("#") ? text.substring(1) : text;
        if (!hex.matches("[0-9A-Fa-f]{6}")) {
            return null;
        }
        return Integer.parseInt(hex, 16);
    }

    private static Integer parseInt(String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String needsLabel(String value) {
        return switch (value) {
            case "stricken" -> "merits + hosp perk + Stricken";
            case "merits" -> "hosp merits + hosp perk";
            case "perkorstricken" -> "hosp merits + hosp perk or Stricken";
            default -> "any merc";
        };
    }
}
