package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.discord.AutoDismiss;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Screen;
import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.faction.FamilyFactionRepository.FamilyFaction;
import com.familyx.mercbot.merc.Eligibility;
import com.familyx.mercbot.merc.FactionPerkService;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.MercRepository.DmPref;
import com.familyx.mercbot.merc.MercRepository.Merc;
import com.familyx.mercbot.merc.PingSettings;
import com.familyx.mercbot.bsp.BspService;
import com.familyx.mercbot.merc.MercService;
import com.familyx.mercbot.merc.MercService.CheckResult;
import com.familyx.mercbot.merc.RoleSync;
import com.familyx.mercbot.merc.TierAvailability;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.EmbedBuilder;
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
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * #merc-signup: Join, the sign-up result, and My profile (scope doc 5.1). Every step after the
 * first click updates one private message in place.
 */
@Component
public class MercHandler implements InteractionHandler {
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.BotSettings settings;


    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneOffset.UTC);
    private static final java.awt.Color TEAL = new java.awt.Color(0x3FA39A);

    private final MercRepository mercs;
    private final MercService service;
    private final RoleSync roles;
    private final TierAvailability availability;
    private final TierRepository tiers;
    private final FamilyFactionRepository factions;
    private final FactionPerkService perks;

    public MercHandler(MercRepository mercs, MercService service, RoleSync roles, TierAvailability availability,
                       TierRepository tiers, FamilyFactionRepository factions, FactionPerkService perks) {
        this.mercs = mercs;
        this.service = service;
        this.roles = roles;
        this.availability = availability;
        this.tiers = tiers;
        this.factions = factions;
        this.perks = perks;
    }

    @Override
    public String action() {
        return "merc";
    }

    // ------------------------------------------------------------------ buttons

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        switch (id.sub()) {
            case "join" -> event.replyModal(keyModal("Join the merc service")).queue();
            case "replacekey" -> event.replyModal(keyModal("Replace your merc key")).queue();
            case "profile" -> profileOrJoin(user, null).show(event);
            case "pingset" -> withMerc(user, event, m -> pingScreen(m, null));
            case "pingback" -> withMerc(user, event, m -> profile(m, null));
            case "stricken" -> withMercSlow(user, event, m -> {
                boolean on = !m.strickenOptIn();
                if (on && !m.meritsOk()) {
                    return profile(m, "Stricken needs your hosp merits at " + settings.hospMeritsMinLevel() + "/10 or more first.");
                }
                mercs.setStricken(m.tornId(), on);
                if (on) {
                    // Stricken and Gold go together: turning Stricken on also ticks the Stricken tiers.
                    // Without the faction perk, Stricken is their way into Silver, so that's ticked too.
                    boolean noPerk = !perks.has(m.factionId());
                    List<Integer> strickenTiers = tiers.findActive().stream()
                            .filter(t -> t.requiresStricken() || (noPerk && t.perkOrStricken()))
                            .map(Tier::id).toList();
                    mercs.setOptIns(m.tornId(), Set.copyOf(strickenTiers), strickenTiers);
                }
                Merc updated = mercs.findByTorn(m.tornId()).orElseThrow();
                RoleSync.Result r = roles.sync(updated);
                availability.evaluate();
                return profile(updated, "⚡ Stricken turned " + (on ? "on" : "off") + "." + rolesNote(r));
            });
            case "recheck" -> {
                Optional<Merc> merc = mercs.findByDiscord(user).filter(Merc::active);
                if (merc.isEmpty()) {
                    notJoined().show(event);
                    return;
                }
                InteractionHook hook = Screen.deferInPlace(event);
                String problem = service.recheck(merc.get());
                Merc updated = mercs.findByTorn(merc.get().tornId()).orElseThrow();
                if (problem != null) {
                    profile(updated, "❌ " + problem).show(hook);
                    return;
                }
                RoleSync.Result r = roles.sync(updated);
                availability.evaluate();
                profile(updated, "🔄 Checked just now." + rolesNote(r)).show(hook);
            }
            case "leave" -> withMerc(user, event, m -> Screen.of(new EmbedBuilder().setColor(Panels.WARN)
                            .setTitle("🚪  Leave the merc service?")
                            .setDescription("Your merc roles are removed and your stored key is deleted. "
                                    + "You can join again any time.").build(),
                    ActionRow.of(
                            Button.danger(CustomId.of("merc", "leaveconfirm"), "Leave"),
                            Button.secondary(CustomId.of("merc", "profile"), "Cancel"))));
            case "leaveconfirm" -> {
                Optional<Merc> merc = mercs.findByDiscord(user).filter(Merc::active);
                if (merc.isEmpty()) {
                    notJoined().show(event);
                    return;
                }
                event.deferEdit().queue();
                service.leave(merc.get());
                event.getHook().editOriginal(new MessageEditBuilder().setReplace(true)
                                .setEmbeds(new EmbedBuilder().setColor(TEAL).setTitle("👋  You've left the merc service")
                                        .setDescription("Your roles and key have been removed.").build())
                                .build())
                        .queue(done -> AutoDismiss.after(event.getHook(), AutoDismiss.SHORT));
            }
            default -> profileOrJoin(user, "Unknown option.").show(event);
        }
    }

    // ------------------------------------------------------------------ the key box

    @Override
    public void modal(ModalInteractionEvent event, CustomId id) {
        if ("quiet".equals(id.sub())) {
            InteractionHook hook = Screen.deferInPlace(event);
            Integer from = minuteOf(event.getValue("from") == null ? "" : event.getValue("from").getAsString());
            Integer to = minuteOf(event.getValue("to") == null ? "" : event.getValue("to").getAsString());
            Optional<Merc> m = mercs.findByDiscord(event.getUser().getIdLong()).filter(Merc::active);
            if (m.isEmpty()) {
                notJoined().show(hook);
                return;
            }
            if (from == null || to == null || from.equals(to)) {
                pingScreen(m.get(), "❌ Use two different times like 23:00 and 08:00.").show(hook);
                return;
            }
            mercs.setQuietHours(m.get().tornId(), from, to);
            pingScreen(m.get(), "🌙 Quiet hours " + PingSettings.hhmm(from) + "–" + PingSettings.hhmm(to) + " TCT.").show(hook);
            return;
        }
        InteractionHook hook = Screen.deferInPlace(event);
        String key = event.getValue("key") == null ? "" : event.getValue("key").getAsString();
        CheckResult result = service.join(key, event.getUser().getIdLong());
        result(result).show(hook);
    }

    // ------------------------------------------------------------------ profile menus

    /**
     * The tiers listed in the profile's tier menu: those the merc qualifies for right now, ignoring
     * opt-outs. A tier they can't get (Gold without the faction perk) isn't offered, and its opt-in
     * is left as it was, so it's back, still ticked, once they qualify again.
     */
    public static List<Tier> menuTiers(List<Tier> active, Eligibility.Facts facts) {
        return active.stream().filter(t -> Eligibility.meets(t, facts)).toList();
    }

    @Override
    public void stringSelect(StringSelectInteractionEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        if ("tiers".equals(id.sub())) {
            withMercSlow(user, event, m -> {
                Set<Integer> wanted = event.getValues().stream().map(Integer::parseInt).collect(Collectors.toSet());
                List<Tier> shown = menuTiers(tiers.findActive(), roles.facts(m));
                // Only the tiers that were in the menu change. Stricken tiers (Gold) are only listed
                // while the merc qualifies for them, and unticking one turns Stricken off instead.
                List<Integer> plain = shown.stream().filter(t -> !t.requiresStricken()).map(Tier::id).toList();
                mercs.setOptIns(m.tornId(), wanted, plain);
                String extra = "";
                boolean strickenDropped = m.strickenActive() && shown.stream()
                        .anyMatch(t -> t.requiresStricken() && !wanted.contains(t.id()));
                if (strickenDropped) {
                    mercs.setStricken(m.tornId(), false);
                    extra = " ⚡ Stricken turned off.";
                }
                Merc updated = reload(m);
                RoleSync.Result r = roles.sync(updated);
                availability.evaluate();
                return profile(updated, "🏷️ Tier choices saved." + extra + rolesNote(r));
            });
            return;
        }
        if ("pquiet".equals(id.sub()) && "custom".equals(event.getValues().getFirst())) {
            event.replyModal(Modal.create(CustomId.of("merc", "quiet"), "Quiet hours (TCT)")
                    .addComponents(
                            Label.of("From (HH:mm)", TextInput.create("from", TextInputStyle.SHORT)
                                    .setRequired(true).setMaxLength(5).setPlaceholder("e.g. 23:00").build()),
                            Label.of("To (HH:mm)", TextInput.create("to", TextInputStyle.SHORT)
                                    .setRequired(true).setMaxLength(5).setPlaceholder("e.g. 08:00").build()))
                    .build()).queue();
            return;
        }
        withMerc(user, event, m -> switch (id.sub()) {
            case "avail" -> {
                String v = event.getValues().getFirst();
                if ("on".equals(v)) {
                    mercs.setAvailability(m.tornId(), true, null);
                    yield profile(reload(m), "🟢 Availability on.");
                }
                Instant until = switch (v) {
                    case "1h" -> Instant.now().plus(Duration.ofHours(1));
                    case "3h" -> Instant.now().plus(Duration.ofHours(3));
                    case "8h" -> Instant.now().plus(Duration.ofHours(8));
                    case "24h" -> Instant.now().plus(Duration.ofHours(24));
                    default -> null;
                };
                mercs.setAvailability(m.tornId(), false, until);
                yield profile(reload(m), "🔴 Availability off" + (until == null ? " until you turn it on."
                        : " until " + TIME.format(until) + " TCT."));
            }
            case "pkinds" -> {
                Set<PingSettings.Kind> on = event.getValues().stream().map(PingSettings.Kind::valueOf)
                        .collect(Collectors.toSet());
                mercs.setPingKinds(m.tornId(), on);
                yield pingScreen(m, on.isEmpty() ? "🔕 All pings off." : "🔔 Ping types saved.");
            }
            case "pbsp" -> {
                String v = event.getValues().getFirst();
                mercs.setPingMaxBsp(m.tornId(), "none".equals(v) ? null : Long.valueOf(v));
                yield pingScreen(m, "💪 Strength limit saved.");
            }
            case "pcool" -> {
                mercs.setPingCooldown(m.tornId(), Integer.parseInt(event.getValues().getFirst()));
                yield pingScreen(m, "⏱️ Cooldown saved.");
            }
            case "pquiet" -> {
                String v = event.getValues().getFirst();
                if ("off".equals(v)) {
                    mercs.setQuietHours(m.tornId(), null, null);
                    yield pingScreen(m, "🌙 Quiet hours off.");
                }
                String[] fromTo = v.split("-");
                mercs.setQuietHours(m.tornId(), Integer.parseInt(fromTo[0]), Integer.parseInt(fromTo[1]));
                yield pingScreen(m, "🌙 Quiet hours " + PingSettings.hhmm(Integer.parseInt(fromTo[0])) + "–"
                        + PingSettings.hhmm(Integer.parseInt(fromTo[1])) + " TCT.");
            }
            case "dms" -> {
                mercs.setDmPref(m.tornId(), DmPref.valueOf(event.getValues().getFirst()));
                yield profile(reload(m), "✉️ Hit DM setting saved.");
            }
            default -> profile(m, "Unknown option.");
        });
    }

    // ------------------------------------------------------------------ screens

    private Modal keyModal(String title) {
        return Modal.create(CustomId.of("merc", "submit"), title)
                .addComponents(Label.of("Torn API key (Limited)", TextInput.create("key", TextInputStyle.SHORT)
                        .setMinLength(16).setMaxLength(16).setRequired(true)
                        .setPlaceholder("16 letters and numbers").build()))
                .build();
    }

    private Screen result(CheckResult r) {
        if (!r.ok()) {
            EmbedBuilder eb = new EmbedBuilder().setColor(Panels.BAD).setAuthor("MERC SIGN-UP")
                    .setTitle("❌  Sign-up didn't finish");
            String checks = String.join("\n", r.lines());
            eb.setDescription((checks.isBlank() ? "" : checks + "\n") + "-# " + r.fix() + Panels.GAP);
            return Screen.of(eb.build(), ActionRow.of(Button.primary(CustomId.of("merc", "join"), "Try again")
                    .withEmoji(Emoji.fromUnicode("🔁"))));
        }
        Merc m = r.merc();
        List<String> roleNames = new ArrayList<>(List.of("@Merc"));
        if (m.meritsOk()) {
            roleNames.add("@10/10 Merits");
        }
        if (m.strickenActive()) {
            roleNames.add("@Stricken");
        }
        r.roles().held().forEach(t -> roleNames.add("@" + t));
        List<Tier> active = tiers.findActive();
        String hint = Eligibility.strickenWouldUnlock(active, roles.facts(m))
                ? "\n-# Turn on Stricken in your profile to qualify for a higher tier." : "";
        EmbedBuilder eb = new EmbedBuilder().setColor(TEAL).setAuthor("MERC SIGN-UP")
                .setTitle("✅  Welcome to the merc service, " + m.name())
                .setDescription("You're signed up and your roles are on." + Panels.GAP)
                .addField("Checks", String.join("\n", r.lines()) + Panels.GAP, false)
                .addField("Roles given", String.join(" · ", roleNames) + hint, false);
        return Screen.of(eb.build(), ActionRow.of(Button.primary(CustomId.of("merc", "profile"), "Open my profile")
                .withEmoji(Emoji.fromUnicode("👤"))));
    }

    private Screen notJoined() {
        return Screen.of(new EmbedBuilder().setColor(TEAL).setTitle("👤  You haven't joined yet")
                        .setDescription("Join the merc service to get a profile.").build(),
                ActionRow.of(Button.primary(CustomId.of("merc", "join"), "Join").withEmoji(Emoji.fromUnicode("✅"))));
    }

    private Screen profileOrJoin(long discordId, String notice) {
        return mercs.findByDiscord(discordId).filter(Merc::active).map(m -> profile(m, notice)).orElseGet(this::notJoined);
    }

    private Screen profile(Merc m, String notice) {
        List<Tier> active = tiers.findActive();
        Eligibility.Facts facts = roles.facts(m);
        Set<Integer> held = roles.tiersFor(m, active, facts.optedOut());
        Optional<Tier> top = active.stream().filter(t -> held.contains(t.id())).max(Comparator.comparingInt(Tier::rank));
        boolean strickenUnlocks = Eligibility.strickenWouldUnlock(active, facts);
        String factionName = Optional.ofNullable(m.factionId()).flatMap(factions::find).map(FamilyFaction::name)
                .orElse("No faction");
        boolean perk = perks.has(m.factionId());

        EmbedBuilder eb = new EmbedBuilder().setColor(TEAL).setAuthor("MY MERC PROFILE")
                .setTitle("👤  " + m.name() + " [" + m.tornId() + "]")
                .setDescription((notice == null ? "" : notice + "\n\n") + factionName
                        + (m.joinedAt() == null ? "" : " · signed up " + DAY.format(m.joinedAt())) + Panels.GAP);

        String availValue = m.available() ? "On\n-# getting pings"
                : m.availableUntil() == null ? "Off\n-# until you turn it on"
                : "Off\n-# until " + TIME.format(m.availableUntil()) + " TCT";
        eb.addField((m.available() ? "🟢" : "🔴") + "  Availability", availValue + Panels.GAP, true);
        eb.addField((top.map(Panels::tierIcon).orElse("➖")) + "  Tier",
                top.map(Tier::name).orElse("None") + "\n-# "
                        + (strickenUnlocks ? "Stricken unlocks a higher tier"
                        : top.isPresent() ? "highest you qualify for" : "no tier you've chosen fits")
                        + Panels.GAP, true);
        eb.addField("🔑  Key", (service.keyWorking(m) ? "Working ✅" : "Not working ❌") + "\n-# checked daily"
                + Panels.GAP, true);
        eb.addField("🎖️  Merits", (m.meritsOk() ? settings.hospMeritsMinLevel() + "/10+ ✅" : "Below " + settings.hospMeritsMinLevel() + "/10 ❌") + "\n-# checked daily" + Panels.GAP, true);
        eb.addField("🏥  Faction perk", (perk ? "Hosp perk ✅" : "No hosp perk ❌") + "\n-# checked hourly"
                + Panels.GAP, true);
        eb.addField("⚡  Stricken", (m.strickenActive() ? "On" : "Off") + "\n-# "
                + (!m.meritsOk() ? "needs hosp merits" : strickenUnlocks ? "turn on for a higher tier"
                : m.strickenActive() ? (Eligibility.strickenCountsForSilver(active, facts) ? "counts for Silver"
                : "counts for Gold") : "optional") + Panels.GAP, true);
        eb.addField("🔔  Notifications", "Pings: **" + pingSummary(mercs.pingSettings(m.tornId())) + "**  ·  Hit DMs: **"
                + dmLabel(m.dmPref()) + "**", false);

        // Menus show the current choice as the selected value.
        StringSelectMenu avail = StringSelectMenu.create(CustomId.of("merc", "avail"))
                .addOption("Availability: On", "on")
                .addOption("Off for 1 hour", "1h")
                .addOption("Off for 3 hours", "3h")
                .addOption("Off for 8 hours", "8h")
                .addOption("Off for 24 hours", "24h")
                .addOption("Off until I turn it on", "off")
                .setDefaultValues(m.available() ? "on" : "off")
                .build();
        if (!m.available() && m.availableUntil() != null) {
            avail = avail.createCopy().setDefaultValues(List.of()).setPlaceholder(
                    "Availability: off until " + TIME.format(m.availableUntil()) + " TCT").build();
        }

        // Only tiers the merc qualifies for right now are listed (Gold needs Stricken on and the perk).
        List<Tier> menuTiers = menuTiers(active, facts);
        StringSelectMenu.Builder tierMenu = StringSelectMenu.create(CustomId.of("merc", "tiers"))
                .setPlaceholder("Tiers I want: none").setRequiredRange(0, Math.max(1, menuTiers.size()));
        Set<String> wanted = new HashSet<>();
        for (Tier t : menuTiers) {
            tierMenu.addOption("Tier: " + t.name(), Integer.toString(t.id()), Panels.tierWhoShort(t),
                    Emoji.fromUnicode(Panels.tierIcon(t)));
            if (!facts.optedOut().contains(t.id())) {
                wanted.add(Integer.toString(t.id()));
            }
        }
        tierMenu.setDefaultValues(wanted);

        StringSelectMenu dms = StringSelectMenu.create(CustomId.of("merc", "dms"))
                .addOption("Hit DMs: Every hit", DmPref.EVERY_HIT.name())
                .addOption("Hit DMs: Hourly summary", DmPref.HOURLY.name())
                .addOption("Hit DMs: Off", DmPref.OFF.name())
                .setDefaultValues(m.dmPref().name()).build();

        List<Button> buttons = new ArrayList<>();
        if (m.meritsOk()) {
            buttons.add(m.strickenOptIn()
                    ? Button.secondary(CustomId.of("merc", "stricken"), "Turn off Stricken").withEmoji(Emoji.fromUnicode("⚡"))
                    : Button.primary(CustomId.of("merc", "stricken"), "Turn on Stricken").withEmoji(Emoji.fromUnicode("⚡")));
        }
        buttons.add(Button.primary(CustomId.of("merc", "pingset"), "Ping settings").withEmoji(Emoji.fromUnicode("🔔")));
        buttons.add(Button.secondary(CustomId.of("merc", "recheck"), "Re-check now").withEmoji(Emoji.fromUnicode("🔄")));
        buttons.add(Button.secondary(CustomId.of("merc", "replacekey"), "Replace key").withEmoji(Emoji.fromUnicode("🔑")));
        buttons.add(Button.danger(CustomId.of("merc", "leave"), "Leave the service").withEmoji(Emoji.fromUnicode("🚪")));

        return Screen.of(eb.build(), ActionRow.of(avail), ActionRow.of(tierMenu.build()),
                ActionRow.of(dms), ActionRow.of(buttons));
    }

    // ------------------------------------------------------------------ ping settings

    private static final long[] BSP_LIMITS = {50_000_000L, 100_000_000L, 250_000_000L, 500_000_000L, 1_000_000_000L,
            2_000_000_000L, 5_000_000_000L, 10_000_000_000L};
    private static final int[] COOLDOWNS = {0, 5, 10, 15, 30, 60};
    private static final int[][] QUIET = {{22 * 60, 7 * 60}, {23 * 60, 8 * 60}, {0, 8 * 60}, {1 * 60, 9 * 60}};

    private Screen pingScreen(Merc m, String notice) {
        PingSettings p = mercs.pingSettings(m.tornId());
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("MY MERC PROFILE · PINGS")
                .setTitle("🔔  Ping settings")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Choose what you're pinged for. The boards still show everything.\n"
                        + "-# Strength limit and cooldown apply to target pings. Quiet hours silence every ping."
                        + Panels.GAP);
        eb.addField("Now", pingSummary(p), false);

        StringSelectMenu.Builder kinds = StringSelectMenu.create(CustomId.of("merc", "pkinds"))
                .setPlaceholder("Ping me for: nothing (pings off)").setRequiredRange(0, 4);
        kinds.addOption("New contracts", PingSettings.Kind.NEW_CONTRACT.name(), "A contract starts on your tier",
                Emoji.fromUnicode("📜"));
        kinds.addOption("Starting in 15 minutes", PingSettings.Kind.STARTING_SOON.name(),
                "About to begin, plus the 09:00 TCT list in mercs chat", Emoji.fromUnicode("⏰"));
        kinds.addOption("Targets now on the board", PingSettings.Kind.TARGETS_BACK.name(),
                "Targets you can hit right now", Emoji.fromUnicode("🎯"));
        kinds.addOption("Targets coming up", PingSettings.Kind.COMING_UP.name(),
                "Targets about to be hittable (to claim)", Emoji.fromUnicode("⏳"));
        List<String> on = new ArrayList<>();
        for (PingSettings.Kind k : PingSettings.Kind.values()) {
            if (p.wants(k)) {
                on.add(k.name());
            }
        }
        kinds.setDefaultValues(on);

        StringSelectMenu.Builder bsp = StringSelectMenu.create(CustomId.of("merc", "pbsp"))
                .addOption("Strength limit: none (any target)", "none");
        for (long b : BSP_LIMITS) {
            bsp.addOption("Only targets up to " + BspService.format(b) + " BSP", Long.toString(b));
        }
        bsp.setDefaultValues(p.maxBsp() == null ? "none" : Long.toString(p.maxBsp()));

        StringSelectMenu.Builder cool = StringSelectMenu.create(CustomId.of("merc", "pcool"));
        for (int c : COOLDOWNS) {
            cool.addOption(c == 0 ? "Cooldown: none (every target ping)" : "At most one target ping every " + c + " min",
                    Integer.toString(c));
        }
        cool.setDefaultValues(Integer.toString(p.cooldownMinutes()));

        StringSelectMenu.Builder quiet = StringSelectMenu.create(CustomId.of("merc", "pquiet"))
                .addOption("Quiet hours: off", "off");
        String current = p.quietFrom() == null ? "off" : p.quietFrom() + "-" + p.quietTo();
        boolean preset = "off".equals(current);
        for (int[] q : QUIET) {
            String v = q[0] + "-" + q[1];
            quiet.addOption("Quiet " + PingSettings.hhmm(q[0]) + "–" + PingSettings.hhmm(q[1]) + " TCT", v);
            preset |= v.equals(current);
        }
        if (!preset) {
            quiet.addOption("Quiet " + PingSettings.hhmm(p.quietFrom()) + "–" + PingSettings.hhmm(p.quietTo()) + " TCT",
                    current);
        }
        quiet.addOption("Choose my own times…", "custom");
        quiet.setDefaultValues(current);

        return Screen.of(eb.build(), ActionRow.of(kinds.build()), ActionRow.of(bsp.build()), ActionRow.of(cool.build()),
                ActionRow.of(quiet.build()), ActionRow.of(Button.secondary(CustomId.of("merc", "pingback"), "Back")
                        .withEmoji(Emoji.fromUnicode("⬅️"))));
    }

    /** "New contracts, targets now · up to 500m BSP · every 10 min · quiet 23:00–08:00". */
    static String pingSummary(PingSettings p) {
        if (!p.anyOn()) {
            return "Off";
        }
        List<String> kinds = new ArrayList<>();
        if (p.newContracts()) {
            kinds.add("new contracts");
        }
        if (p.startingSoon()) {
            kinds.add("starting soon");
        }
        if (p.targetsBack()) {
            kinds.add("targets now");
        }
        if (p.comingUp()) {
            kinds.add("coming up");
        }
        String s = kinds.size() == 4 ? "All" : capitalise(String.join(", ", kinds));
        if (p.maxBsp() != null) {
            s += " · up to " + BspService.format(p.maxBsp()) + " BSP";
        }
        if (p.cooldownMinutes() > 0) {
            s += " · every " + p.cooldownMinutes() + " min at most";
        }
        if (p.quietFrom() != null && p.quietTo() != null) {
            s += " · quiet " + PingSettings.hhmm(p.quietFrom()) + "–" + PingSettings.hhmm(p.quietTo());
        }
        return s;
    }

    private static String capitalise(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** "23:00" or "7:30" as minutes after midnight; null if it isn't a time. */
    static Integer minuteOf(String text) {
        java.util.regex.Matcher x = java.util.regex.Pattern.compile("^\\s*(\\d{1,2})[:.](\\d{2})\\s*$").matcher(text);
        if (!x.matches()) {
            return null;
        }
        int h = Integer.parseInt(x.group(1));
        int mm = Integer.parseInt(x.group(2));
        return h > 23 || mm > 59 ? null : h * 60 + mm;
    }

    // ------------------------------------------------------------------ helpers

    private Merc reload(Merc m) {
        return mercs.findByTorn(m.tornId()).orElse(m);
    }

    private void withMerc(long user, net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent event,
                          java.util.function.Function<Merc, Screen> work) {
        mercs.findByDiscord(user).filter(Merc::active).map(work).orElseGet(this::notJoined).show(event);
    }

    /** Same as {@link #withMerc} for work that calls Discord or Torn: defers first so it can't time out. */
    private void withMercSlow(long user,
                              net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent event,
                              java.util.function.Function<Merc, Screen> work) {
        Optional<Merc> merc = mercs.findByDiscord(user).filter(Merc::active);
        if (merc.isEmpty()) {
            notJoined().show(event);
            return;
        }
        InteractionHook hook = Screen.deferInPlace(event);
        work.apply(merc.get()).show(hook);
    }

    private static String rolesNote(RoleSync.Result r) {
        List<String> parts = new ArrayList<>();
        if (!r.gained().isEmpty()) {
            parts.add("Gained @" + String.join(", @", r.gained()));
        }
        if (!r.lost().isEmpty()) {
            parts.add("removed @" + String.join(", @", r.lost()));
        }
        return parts.isEmpty() ? "" : " " + String.join("; ", parts) + ".";
    }

    private static String dmLabel(DmPref p) {
        return switch (p) {
            case EVERY_HIT -> "Every hit";
            case HOURLY -> "Hourly summary";
            case OFF -> "Off";
        };
    }
}
