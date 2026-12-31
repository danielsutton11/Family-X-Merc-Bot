package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.discord.AutoDismiss;
import com.familyx.mercbot.discord.ConditionMenus;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Money;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Screen;
import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.Choices.ForTarget;
import com.familyx.mercbot.request.Choices.Kind;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.Choices.Posture;
import com.familyx.mercbot.request.Choices.Status;
import com.familyx.mercbot.request.Choices.TargetMode;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.request.RequestService;
import com.familyx.mercbot.request.RequestService.AcceptResult;
import com.familyx.mercbot.request.RequestService.Gate;
import com.familyx.mercbot.request.RequestService.Quote;
import com.familyx.mercbot.request.RequestService.QuoteResult;
import com.familyx.mercbot.request.Scenarios;
import com.familyx.mercbot.request.TornLookups.Player;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent;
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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * New Contract and Repeat Previous (scope doc 4.1–4.3). Three steps in one private message,
 * updated in place: what do you need → targets (and times) → the quote, where the tier, the attack
 * type (when the situation leaves it open) and the conditions can be changed. Drafts live in memory
 * until accepted.
 */
@Component
public class RequestHandler implements InteractionHandler {

    /** UK style, as requesters type and read times: 12/12/2026 17:00 (TCT). */
    public static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(ZoneOffset.UTC);
    private static final Color BLUE = Panels.PRIVATE;
    private static final Color GOLD = new Color(0xFFD700);
    private static final int LIST_SIZE = 25;
    /** Member lists on the pick screen: 4 × 25 covers Torn's 100-member cap. */
    private static final int MAX_LISTS = 4;

    private final RequestService service;
    private final ContractRepository contracts;
    private final Map<Long, Draft> drafts = new ConcurrentHashMap<>();
    private final Map<Long, Quote> quotes = new ConcurrentHashMap<>();

    public RequestHandler(RequestService service, ContractRepository contracts) {
        this.service = service;
        this.contracts = contracts;
    }

    @Override
    public String action() {
        return "req";
    }

    // ------------------------------------------------------------------ buttons

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        switch (id.sub()) {
            case "start", "repeat" -> begin(event, id.sub());
            case "mercme" -> begin(event, "mercme"); // Hit Me on the request panel
            case "what" -> withDraft(event, d -> what(event, d, id.arg(0)));
            case "cancel" -> {
                drafts.remove(user);
                quotes.remove(user);
                event.editMessage(new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setReplace(true)
                                .setContent("Request cancelled. Nothing was placed.").build())
                        .queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
            }
            case "restart", "who0", "back1" -> withDraft(event, d -> {
                startOver(d);
                whatScreen(d, null).show(event);
            });
            case "back" -> withDraft(event, d -> {
                // From the quote: faction targets go back to who to target, everything else to step 1.
                if (!d.mercMe && d.repeatOfRef == null && d.forTarget != null && d.forTarget.kind != Kind.PLAYERS
                        && !d.factionMembers.isEmpty()) {
                    d.resetQuote();
                    d.timesGiven = false;
                    modeScreen(d, null).show(event);
                } else {
                    startOver(d);
                    whatScreen(d, null).show(event);
                }
            });
            case "pickscreen" -> withDraft(event, d -> pickScreen(d, null).show(event));
            case "tback" -> withDraft(event, d -> modeScreen(d, null).show(event));
            case "nowar" -> withDraft(event, d -> {
                d.confirmedNoWar = true;
                showQuote(event, d);
            });
            case "quote" -> withDraft(event, d -> showQuote(event, d));
            case "conds" -> withDraft(event, d -> conditions(d, null).show(event));
            case "awaybtn" -> withDraft(event, d -> event.replyModal(awayModal(d)).queue());
            case "times" -> withDraft(event, d -> {
                Scenarios.Defaults preview = service.previewDefaults(d);
                event.replyModal(timesModal(d.start, d.end, preview, "c")).queue();
            });
            case "timesfirst" -> withDraft(event, d -> {
                Scenarios.Defaults preview = service.previewDefaults(d);
                event.replyModal(timesModal(preview.start(), preview.end(), preview, "q")).queue();
            });
            case "hits" -> withDraft(event, d -> event.replyModal(hitsModal(d)).queue());
            case "accept" -> withDraft(event, d -> accept(event, d));
            case "test" -> withDraft(event, d -> { // testers only (scope doc 11.1)
                d.test = !d.test && testers.isTester(event.getUser().getIdLong());
                showQuote(event, d);
            });
            default -> event.reply("Unknown option.").setEphemeral(true).queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
        }
    }

    private void begin(ButtonInteractionEvent event, String how) {
        long user = event.getUser().getIdLong();
        InteractionHook hook = Screen.deferInPlace(event);
        Gate gate = service.gate(user, event.getMember());
        if (gate instanceof Gate.Blocked b) {
            closing(hook, notice(Panels.BAD, "❌  " + b.title(), b.reason()), AutoDismiss.READING);
            return;
        }
        Draft d = ((Gate.Ok) gate).draft();
        if ("repeat".equals(how)) {
            List<Contract> recent = contracts.recentFor(d.requesterTornId, 5);
            if (recent.isEmpty()) {
                closing(hook, notice(BLUE, "🔁  Nothing to repeat",
                        "You haven't placed a contract yet. Use **Request a contract**."), AutoDismiss.SHORT);
                return;
            }
            drafts.put(user, d);
            repeatPicker(recent, null).show(hook);
            return;
        }
        if ("mercme".equals(how)) {
            if (!service.mercMeAvailable()) {
                closing(hook, notice(Panels.WARN, "🙋  Hit Me is unavailable", "No Gold mercs right now."), AutoDismiss.SHORT);
                return;
            }
            service.prepareMercMe(d);
            drafts.put(user, d);
            showQuote(hook, d);
            return;
        }
        drafts.put(user, d);
        whatScreen(d, null).show(hook);
    }

    /** Step 1's four choices. */
    private void what(ButtonInteractionEvent event, Draft d, String choice) {
        switch (choice) {
            case "players" -> {
                startOver(d);
                d.forTarget = ForTarget.PERSONAL_PLAYERS;
                d.factionRequest = false;
                event.replyModal(playersModal(service.previewDefaults(d).hits())).queue();
            }
            case "faction" -> {
                startOver(d);
                event.replyModal(factionModal(d)).queue();
            }
            case "protect" -> {
                InteractionHook hook = Screen.deferInPlace(event); // Torn lookups can take a moment
                startOver(d);
                if (d.requesterFactionId == null) {
                    whatScreen(d, "❌ You're not in a faction.").show(hook);
                    return;
                }
                d.forTarget = ForTarget.MY_FACTION_MINE;
                d.factionRequest = true;
                String error = service.loadFaction(d, d.requesterFactionId);
                if (error != null) {
                    whatScreen(d, "❌ " + error).show(hook);
                    return;
                }
                service.applyStep1Defaults(d);
                modeScreen(d, null).show(hook);
            }
            case "me" -> {
                InteractionHook hook = Screen.deferInPlace(event);
                if (!service.mercMeAvailable()) {
                    whatScreen(d, "❌ **Hit Me** is unavailable: no Gold mercs right now.").show(hook);
                    return;
                }
                startOver(d);
                service.prepareMercMe(d);
                showQuote(hook, d);
            }
            default -> whatScreen(d, null).show(event);
        }
    }

    /** Back to a clean draft, keeping who the requester is. */
    private static void startOver(Draft d) {
        d.mercMe = false;
        d.repeatOfRef = null;
        d.forTarget = null;
        d.factionRequest = null;
        d.tierId = null;
        d.attack = null;
        d.mode = null;
        d.posture = null;
        d.chosenInStep1.clear();
        d.confirmedNoWar = false;
        d.resetDetails();
    }

    // ------------------------------------------------------------------ menus

    @Override
    public void stringSelect(StringSelectInteractionEvent event, CustomId id) {
        String v = event.getValues().isEmpty() ? null : event.getValues().getFirst();
        switch (id.sub()) {
            case "repeatpick" -> withDraft(event, d -> {
                InteractionHook hook = Screen.deferInPlace(event);
                Draft repeated = service.repeat(d, Long.parseLong(v));
                if (repeated == null) {
                    repeatPicker(contracts.recentFor(d.requesterTornId, 5),
                            "❌ That contract can't be repeated: its tier was retired or its targets can't be found.")
                            .show(hook);
                    return;
                }
                drafts.put(event.getUser().getIdLong(), repeated);
                showQuote(hook, repeated);
            });
            case "tmode" -> withDraft(event, d -> {
                d.setTargetMode(TargetMode.valueOf(v));
                modeScreen(d, null).show(event);
            });
            case "pick" -> withDraft(event, d -> {
                int list = Integer.parseInt(id.arg(0));
                List<Player> chunk = chunk(d.factionMembers, list);
                chunk.forEach(p -> d.picked.remove(p.id()));
                event.getValues().forEach(s -> d.picked.add(Long.parseLong(s)));
                pickScreen(d, null).show(event);
            });
            case "tier" -> withDraft(event, d -> {
                d.tierId = Integer.parseInt(v);
                d.chosenInStep1.add("tier");
                showQuote(event, d);
            });
            case "attack" -> withDraft(event, d -> {
                d.attack = Attack.valueOf(v);
                d.chosenInStep1.add("attack");
                d.conditions = null; // early discharge depends on the attack type: back to the defaults
                d.quotedAt = null;
                showQuote(event, d);
            });
            case "posture" -> withDraft(event, d -> {
                d.posture = Posture.valueOf(v);
                d.conditions = null;
                d.scenario = null;
                d.quotedAt = null;
                showQuote(event, d);
            });
            case "status" -> withDraft(event, d -> {
                Status s = Status.valueOf(v);
                if (s == Status.AWAY) {
                    event.replyModal(awayModal(d)).queue();
                    return;
                }
                d.conditions = base(d).withStatus(s, Conditions.DEFAULT_AWAY_MINUTES);
                conditions(d, null).show(event);
            });
            case "reviv" -> withDraft(event, d -> {
                d.conditions = base(d).withRevivable("hit".equals(v));
                conditions(d, null).show(event);
            });
            case "early" -> withDraft(event, d -> {
                d.conditions = base(d).withEarlyDischarge("hit".equals(v));
                conditions(d, null).show(event);
            });
            case "abroad" -> withDraft(event, d -> {
                d.conditions = base(d).withOverseas("hit".equals(v));
                conditions(d, null).show(event);
            });
            default -> event.reply("Unknown option.").setEphemeral(true).queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
        }
    }

    /** Conditions to edit: the current ones, or permissive ones when the requester must pick everything. */
    private static Conditions base(Draft d) {
        return d.conditions != null ? d.conditions
                : new Conditions(Status.ANY, Conditions.DEFAULT_AWAY_MINUTES, true, d.attack == Attack.HOSPITALIZE, false);
    }

    // ------------------------------------------------------------------ boxes

    @Override
    public void modal(ModalInteractionEvent event, CustomId id) {
        long user = event.getUser().getIdLong();
        Draft d = drafts.get(user);
        if (d == null) {
            expired(Screen.deferInPlace(event));
            return;
        }
        InteractionHook hook = Screen.deferInPlace(event);
        switch (id.sub()) {
            case "players" -> {
                d.resetDetails();
                d.forTarget = ForTarget.PERSONAL_PLAYERS;
                d.factionRequest = false;
                Integer hits = intValue(event, "hits");
                if (hits == null || hits < 1 || hits > 100) {
                    whatScreen(d, "❌ Hits per player should be a number from 1 to 100.").show(hook);
                    return;
                }
                String error = service.loadPlayers(d, text(event, "players"));
                if (error != null) {
                    whatScreen(d, "❌ " + error).show(hook);
                    return;
                }
                d.hitsInput = hits;
                service.defaultBillTo(d);
                service.applyStep1Defaults(d);
                showQuote(hook, d);
            }
            case "faction" -> {
                d.resetDetails();
                d.forTarget = ForTarget.PERSONAL_FACTION;
                d.factionRequest = false;
                String error = service.resolveFaction(d, text(event, "faction"));
                if (error != null) {
                    whatScreen(d, "❌ " + error).show(hook);
                    return;
                }
                service.defaultBillTo(d);
                service.applyStep1Defaults(d);
                modeScreen(d, null).show(hook);
            }
            case "awaymin" -> {
                Integer minutes = intValue(event, "minutes");
                if (minutes == null || minutes < 1 || minutes > 1440) {
                    conditions(d, "❌ Enter a whole number of minutes from 1 to 1440.").show(hook);
                    return;
                }
                d.conditions = base(d).withStatus(Status.AWAY, minutes);
                conditions(d, null).show(hook);
            }
            case "timesubmit" -> {
                boolean toQuote = "q".equals(id.arg(0));
                String error = readTimes(event, d);
                if (error != null) {
                    (toQuote ? modeScreen(d, "❌ " + error) : conditions(d, "❌ " + error)).show(hook);
                    return;
                }
                d.start = d.startInput != null ? d.startInput : Instant.now();
                d.end = d.endInput;
                if (toQuote) {
                    showQuote(hook, d);
                } else {
                    conditions(d, "🕒 Times saved.").show(hook);
                }
            }
            case "hitssubmit" -> {
                Integer hits = intValue(event, "hits");
                if (hits == null || hits < 1 || hits > 100) {
                    (d.mercMe ? quoteScreenOrError(d, "❌ Hits should be a number from 1 to 100.")
                            : conditions(d, "❌ Hits should be a number from 1 to 100.")).show(hook);
                    return;
                }
                d.hits = hits;
                d.hitsInput = hits;
                quoteScreenOrError(d, null).show(hook);
            }
            default -> whatScreen(d, "Unknown option.").show(hook);
        }
    }

    // ------------------------------------------------------------------ accept

    private void accept(ButtonInteractionEvent event, Draft d) {
        long user = event.getUser().getIdLong();
        Quote q = quotes.get(user);
        if (q == null) {
            showQuote(event, d);
            return;
        }
        InteractionHook hook = Screen.deferInPlace(event);
        AcceptResult result = service.accept(d, q, user);
        switch (result) {
            case AcceptResult.Expired e -> {
                d.quotedAt = null;
                quoteScreenOrError(d, "⏱️ That quote expired, so here's a fresh one.").show(hook);
            }
            case AcceptResult.Denied den -> quoteScreenOrError(d, "❌ " + den.reason()).show(hook);
            case AcceptResult.Placed p -> {
                drafts.remove(user);
                quotes.remove(user);
                Contract c = p.contract();
                String thread = c.threadId() != null ? "<#" + c.threadId() + ">"
                        : contracts.find(c.id()).map(x -> x.threadId() == null ? null : "<#" + x.threadId() + ">")
                        .orElse(null);
                String where = thread == null ? "your contract's thread in #merc-contract-threads" : thread;
                if (c.mercMe()) {
                    closing(hook, notice(Panels.GOOD, "🙋  Hit Me is live", "A Gold merc will hit you soon. When "
                                    + "they do, **pay that merc " + Money.full(
                                    com.familyx.mercbot.request.Pricing.discounted(c.unitPrice(), c.discountPct()))
                                    + " per hit, directly in Torn**. "
                                    + "They'll message you.\n-# Hit Me isn't invoiced by the bot and has no thread.")
                                    .setAuthor("CONTRACT " + c.ref()),
                            AutoDismiss.REPORT);
                    return;
                }
                closing(hook, p.live()
                                ? notice(Panels.GOOD, "✅  Your contract is live", "Your control panel and updates are in "
                                + where + ".").setAuthor("CONTRACT " + c.ref())
                                : notice(BLUE, "⏳  Waiting for a Merc Manager", "You'll be told in " + where + " as soon as "
                                + "it's approved or rejected. The price is fixed at what you accepted.")
                                .setAuthor("CONTRACT " + c.ref()),
                        AutoDismiss.REPORT);
            }
        }
    }

    // ------------------------------------------------------------------ screens

    /** Step 1: what do you need? */
    private Screen whatScreen(Draft d, String notice) {
        boolean inFaction = d.requesterFactionId != null;
        String body = (notice == null ? "" : notice + "\n\n")
                + "🛡️ **Protect Faction**: hospitalize your own members so a war enemy can't hit them\n"
                + "⚔️ **Attack Faction**: your war enemy is filled in if you have one\n"
                + "🎯 **Attack Player/s**: paste IDs or profile links" + Panels.GAP;
        EmbedBuilder eb = new EmbedBuilder().setColor(BLUE).setAuthor("NEW CONTRACT · STEP 1 OF 3")
                .setTitle("⚔️  What do you need?").setDescription(body);
        Button protect = Button.primary(CustomId.of("req", "what", "protect"), "Protect Faction")
                .withEmoji(Emoji.fromUnicode("🛡️"));
        return Screen.of(eb.build(),
                ActionRow.of(inFaction ? protect : protect.asDisabled(),
                        Button.primary(CustomId.of("req", "what", "faction"), "Attack Faction").withEmoji(Emoji.fromUnicode("⚔️")),
                        Button.primary(CustomId.of("req", "what", "players"), "Attack Player/s").withEmoji(Emoji.fromUnicode("🎯"))),
                ActionRow.of(Button.secondary(CustomId.of("req", "cancel"), "Cancel").withEmoji(Emoji.fromUnicode("✖️"))));
    }

    /** Repeat: the requester's last 5 contracts to choose from. */
    private Screen repeatPicker(List<Contract> recent, String notice) {
        EmbedBuilder eb = new EmbedBuilder().setColor(BLUE).setAuthor("REPEAT A CONTRACT")
                .setTitle("🔁  Which contract?")
                .setDescription((notice == null ? "" : notice + "\n\n") + "Your last " + recent.size()
                        + (recent.size() == 1 ? " contract" : " contracts, newest first")
                        + ". Pick one to get a fresh quote with the same choices." + Panels.GAP);
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("req", "repeatpick"))
                .setPlaceholder("Choose a contract…");
        for (Contract c : recent) {
            java.util.Optional<Tier> tier = service.tier(c.tierId());
            int count = contracts.targetCount(c.id());
            String target = c.mercMe() ? "Hit Me"
                    : c.factionTarget() ? c.targetFactionName() + " (" + count + ")"
                    : count == 1 ? contracts.firstTargetName(c.id()).orElse("1 player") : count + " players";
            String label = c.ref() + " · " + tier.map(Tier::name).orElse("Retired tier") + " · " + target;
            String amount = c.mode() == Mode.HITS
                    ? c.hitsPerTarget() + " hit" + (c.hitsPerTarget() == 1 ? "" : "s") + (count > 1 ? " each" : "")
                    : "Duration";
            String desc = c.attack().label + " · "
                    + amount + (c.createdAt() == null ? "" : " · " + DAY.format(c.createdAt()));
            menu.addOption(trim(label, 100), Long.toString(c.id()), trim(desc, 100),
                    Emoji.fromUnicode(tier.map(Panels::tierIcon).orElse("🏷️")));
        }
        return Screen.of(eb.build(), ActionRow.of(menu.build()),
                ActionRow.of(Button.secondary(CustomId.of("req", "cancel"), "Cancel").withEmoji(Emoji.fromUnicode("✖️"))));
    }

    private static String trim(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }

    /**
     * A one-off part for a box's id. Discord's app re-fills a box with whatever was typed the last
     * time a box with the same id was open, over the bot's defaults; a new id each time stops that.
     */
    private static String fresh() {
        return Long.toString(System.nanoTime() % 1_000_000_000L, 36);
    }

    private Modal playersModal(int hitsDefault) {
        return Modal.create(CustomId.of("req", "players", fresh()), "Attack Player/s")
                .addComponents(
                        Label.of("Player IDs or profile links (up to 25)", TextInput.create("players", TextInputStyle.PARAGRAPH)
                                .setRequired(true).setPlaceholder("e.g. 1561637 or https://www.torn.com/profiles.php?XID=1561637")
                                .setMaxLength(2000).build()),
                        Label.of("Hits on each player", TextInput.create("hits", TextInputStyle.SHORT)
                                .setRequired(true).setValue(Integer.toString(hitsDefault)).setMaxLength(3).build()))
                .build();
    }

    /** The target faction box: ID, profile link or name, with your war enemy filled in. */
    private Modal factionModal(Draft d) {
        java.util.Optional<Scenarios.War> war = service.myWar(d);
        TextInput.Builder input = TextInput.create("faction", TextInputStyle.SHORT).setRequired(true).setMaxLength(200)
                .setPlaceholder("e.g. 29107, a factions.php link, or the name");
        Modal.Builder modal = Modal.create(CustomId.of("req", "faction", fresh()), "Attack Faction");
        if (war.isPresent()) {
            Scenarios.War w = war.get();
            input.setValue(Long.toString(w.opponentId()));
            modal.addComponents(net.dv8tion.jda.api.components.textdisplay.TextDisplay.of(
                    "Your war enemy **" + (w.opponentName() == null ? "Faction " + w.opponentId() : w.opponentName())
                            + "** [" + w.opponentId() + "] is filled in. Replace it to target another faction."));
        }
        return modal.addComponents(Label.of("Faction ID, profile link or name", input.build())).build();
    }

    /** The times box, filled in with {@code start}/{@code end}; labels say what the default is. */
    private Modal timesModal(Instant start, Instant end, Scenarios.Defaults preview, String then) {
        return Modal.create(CustomId.of("req", "timesubmit", then, fresh()), "Contract times")
                .addComponents(startInput(start, preview), endInput(end, preview)).build();
    }

    private static Label startInput(Instant start, Scenarios.Defaults preview) {
        return Label.of("Start (TCT) · default: " + preview.startNote(), TextInput.create("start", TextInputStyle.SHORT)
                .setRequired(false).setPlaceholder("e.g. 12/12/2026 18:00, or now").setMaxLength(16)
                .setValue(start == null || !start.isAfter(Instant.now()) ? "now"
                        : INPUT.format(start.atOffset(ZoneOffset.UTC))).build());
    }

    private static Label endInput(Instant end, Scenarios.Defaults preview) {
        return Label.of("End (TCT) · default: " + preview.endNote(), TextInput.create("end", TextInputStyle.SHORT)
                .setRequired(false).setPlaceholder("e.g. 13/12/2026 18:00, or blank for no end").setMaxLength(16)
                .setValue(end == null ? null : INPUT.format(end.atOffset(ZoneOffset.UTC))).build());
    }

    private static Modal awayModal(Draft d) {
        int current = d.conditions != null && d.conditions.status() == Status.AWAY
                ? d.conditions.awayMinutes() : Conditions.DEFAULT_AWAY_MINUTES;
        return Modal.create(CustomId.of("req", "awaymin", fresh()), "Away for how long?")
                .addComponents(Label.of("Minutes since their last action", TextInput.create("minutes", TextInputStyle.SHORT).setRequired(true).setMaxLength(4)
                        .setValue(Integer.toString(current)).build()))
                .build();
    }

    private Modal hitsModal(Draft d) {
        return Modal.create(CustomId.of("req", "hitssubmit", fresh()), "Change hits")
                .addComponents(Label.of("Hits per target", TextInput.create("hits", TextInputStyle.SHORT)
                        .setRequired(true).setMaxLength(3).setValue(Integer.toString(d.hits)).build()))
                .build();
    }

    /** The target-mode options this request offers: the war one only for Protect Faction with a war to come. */
    private static List<TargetMode> modes(Draft d) {
        return d.warSwitchAt != null ? List.of(TargetMode.WAR_SWITCH, TargetMode.ALL, TargetMode.PICKED)
                : List.of(TargetMode.ALL, TargetMode.PICKED);
    }

    private static String modeLabel(TargetMode m) {
        return switch (m) {
            case WAR_SWITCH -> "Selected Members Pre-War, All Members After Start";
            case ALL -> "All Members";
            case PICKED -> "Selected Only";
        };
    }

    private static String modeAbout(TargetMode m) {
        return switch (m) {
            case WAR_SWITCH -> "Only who you pick until the war starts, then every member";
            case ALL -> "Every member, the whole time";
            case PICKED -> "Only who you pick, the whole time";
        };
    }

    private static String modeIcon(TargetMode m) {
        return switch (m) {
            case WAR_SWITCH -> "⚔️";
            case ALL -> "👥";
            case PICKED -> "☑️";
        };
    }

    /** Step 2a for faction targets: who to target. */
    private Screen modeScreen(Draft d, String notice) {
        StringBuilder desc = new StringBuilder(notice == null ? "" : notice + "\n\n");
        if (d.warSwitchAt != null) {
            desc.append("Your war starts **").append(SHOW.format(d.warSwitchAt)).append(" TCT**. ");
        }
        desc.append("Who should the mercs hit?");
        EmbedBuilder eb = new EmbedBuilder().setColor(BLUE).setAuthor("NEW CONTRACT · STEP 2 OF 3")
                .setTitle("👥  " + d.factionName + " [" + d.factionId + "] · " + d.factionMembers.size() + " members")
                .setDescription(desc + Panels.GAP);
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("req", "tmode"));
        for (TargetMode m : modes(d)) {
            menu.addOption(modeLabel(m), m.name(), modeAbout(m), Emoji.fromUnicode(modeIcon(m)));
        }
        if (!modes(d).contains(d.targetMode)) {
            d.setTargetMode(TargetMode.ALL);
        }
        menu.setDefaultValues(d.targetMode.name());
        Button next = d.targetMode == TargetMode.ALL
                ? Button.success(CustomId.of("req", "timesfirst"), "Next: times").withEmoji(Emoji.fromUnicode("🕒"))
                : Button.success(CustomId.of("req", "pickscreen"), "Next: pick members").withEmoji(Emoji.fromUnicode("➡️"));
        return Screen.of(eb.build(), ActionRow.of(menu.build()),
                ActionRow.of(Button.secondary(CustomId.of("req", "back1"), "Back").withEmoji(Emoji.fromUnicode("⬅️")), next));
    }

    /** Step 2b, only after a Selected option: tick members in up to four A–Z lists of 25. */
    private Screen pickScreen(Draft d, String notice) {
        StringBuilder desc = new StringBuilder(notice == null ? "" : notice + "\n\n");
        desc.append(d.targetMode == TargetMode.WAR_SWITCH && d.warSwitchAt != null
                ? "Tick who to hit before the war. From " + SHOW.format(d.warSwitchAt) + " TCT every member is a target."
                : "Tick who to hit.");
        EmbedBuilder eb = new EmbedBuilder().setColor(BLUE).setAuthor("NEW CONTRACT · STEP 2 OF 3")
                .setTitle("☑️  Pick members · " + d.factionName)
                .setDescription(desc + Panels.GAP)
                .addField("Picked", "**" + d.picked.size() + "** of " + d.factionMembers.size(), false);
        List<ActionRow> rows = new ArrayList<>();
        int lists = Math.min(MAX_LISTS, (d.factionMembers.size() + LIST_SIZE - 1) / LIST_SIZE);
        for (int i = 0; i < lists; i++) {
            List<Player> chunk = chunk(d.factionMembers, i);
            StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("req", "pick", i))
                    .setPlaceholder(range(chunk) + " (" + chunk.size() + ")").setRequiredRange(0, chunk.size());
            Set<String> selected = new HashSet<>();
            for (Player p : chunk) {
                menu.addOption(p.name(), Long.toString(p.id()), "Level " + p.level());
                if (d.picked.contains(p.id())) {
                    selected.add(Long.toString(p.id()));
                }
            }
            menu.setDefaultValues(selected);
            rows.add(ActionRow.of(menu.build()));
        }
        Button next = Button.success(CustomId.of("req", "timesfirst"), "Next: times").withEmoji(Emoji.fromUnicode("🕒"));
        rows.add(ActionRow.of(Button.secondary(CustomId.of("req", "tback"), "Back").withEmoji(Emoji.fromUnicode("⬅️")),
                d.picked.isEmpty() ? next.asDisabled() : next));
        return new Screen(eb.build(), rows);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.BotSettings testers;

    private void showQuote(GenericComponentInteractionCreateEvent event, Draft d) {
        InteractionHook hook = Screen.deferInPlace(event);
        showQuote(hook, d);
    }

    private void showQuote(InteractionHook hook, Draft d) {
        quoteScreenOrError(d, null).show(hook);
    }

    /** Builds the quote, or the denial / no-war question instead. */
    private Screen quoteScreenOrError(Draft d, String notice) {
        QuoteResult result = service.quote(d);
        return switch (result) {
            case QuoteResult.Denied den -> Screen.of(notice(Panels.BAD, "❌  This request isn't allowed", den.reason()).build(),
                    ActionRow.of(Button.secondary(CustomId.of("req", "back1"), "Start again").withEmoji(Emoji.fromUnicode("⬅️")),
                            Button.secondary(CustomId.of("req", "cancel"), "Cancel").withEmoji(Emoji.fromUnicode("✖️"))));
            case QuoteResult.ConfirmNoWar w -> Screen.of(notice(Panels.WARN, "⚠️  " + w.factionName()
                            + " has no war scheduled or active",
                            "Are you sure? The contract will use war defaults, starting now.").build(),
                    ActionRow.of(Button.secondary(CustomId.of("req", "back1"), "Back").withEmoji(Emoji.fromUnicode("⬅️")),
                            Button.primary(CustomId.of("req", "nowar"), "Yes, continue")));
            case QuoteResult.Ready r -> {
                quotes.put(d.requesterDiscordId, r.quote());
                yield quote(d, r.quote(), notice);
            }
        };
    }

    /** Step 3: the quote, with the tier (and the attack type, where the situation leaves it open) changeable here. */
    private Screen quote(Draft d, Quote q, String notice) {
        Tier t = q.tier();
        EmbedBuilder eb = new EmbedBuilder().setColor(new Color(t.colour()));
        StringBuilder desc = new StringBuilder();
        if (notice != null) {
            desc.append(notice).append("\n\n");
        }
        if (d.repeatOfRef != null && !d.changes.isEmpty()) {
            desc.append("**Changed since last time:**\n");
            d.changes.forEach(c -> desc.append("• ").append(c).append('\n'));
            desc.append('\n');
        }
        desc.append("Valid until ").append(SHOW.format(q.expiresAt())).append(" TCT.").append(Panels.GAP);
        eb.setAuthor(d.mercMe ? "HIT ME · ALWAYS GOLD" : d.repeatOfRef != null ? "REPEAT OF " + d.repeatOfRef
                        : "NEW CONTRACT · STEP 3 OF 3")
                .setTitle(d.mercMe ? "🎯  Your quote: hit me" : "🧾  Your quote")
                .setDescription(desc.toString());

        // targets / tier / when
        String targets;
        if (d.mercMe) {
            targets = "You\n-# " + d.requesterName + " [" + d.requesterTornId + "]";
        } else if (d.forTarget.kind == Kind.PLAYERS) {
            List<Player> ps = d.players;
            targets = ps.size() == 1 ? ps.getFirst().name() + "\n-# [" + ps.getFirst().id() + "]"
                    : ps.size() + " players\n-# " + String.join(", ", ps.stream().limit(4).map(Player::name).toList())
                    + (ps.size() > 4 ? "…" : "");
        } else {
            targets = d.factionName + "\n-# " + switch (d.targetMode) {
                case WAR_SWITCH -> q.targetCount() + " picked, then all " + d.factionMembers.size() + " from war start";
                case PICKED -> q.targetCount() + " picked members";
                case ALL -> "all " + q.targetCount() + " members";
            };
        }
        eb.addField("🎯  " + (d.mercMe ? "Target" : "Targets"), targets + Panels.GAP, true);
        eb.addField(Panels.tierIcon(t) + "  Tier", t.name() + "\n-# " + d.attack.label + Panels.GAP, true);
        if (d.mode == Mode.HITS) {
            eb.addField("🔢  Hits", d.hits + (d.mercMe ? "" : " per target") + Panels.GAP, true);
        } else {
            String from = d.start == null || !d.start.isAfter(Instant.now()) ? "From now" : "From " + SHOW.format(d.start);
            String to = d.end == null ? "no end" : "until " + SHOW.format(d.end) + " TCT";
            eb.addField("⏱️  When", from + "\n-# " + to + Panels.GAP, true);
        }

        // conditions
        boolean needsConditions = d.conditions == null;
        if (!d.mercMe) {
            String conds = needsConditions
                    ? "⚠️ Your faction's war is active, so there are no defaults. Press **Conditions** and pick each one."
                    : d.conditions.plainLines(d.attack == Attack.HOSPITALIZE);
            if (!needsConditions && q.silverPerHit() != null) {
                conds += "\n-# Revivable targets are billed at Silver (" + Money.shortForm(q.silverPerHit()) + ").";
            }
            eb.addField("🎛️  Conditions", conds + Panels.GAP, false);
        }

        // price
        StringBuilder price = new StringBuilder();
        if (q.discountPct().signum() > 0) {
            price.append(Money.full(q.unitPrice())).append(" per hit\n").append(q.discountLabel()).append(" −")
                    .append(q.discountPct().stripTrailingZeros().toPlainString()).append("% → **")
                    .append(Money.full(q.perHit())).append(" per hit**");
        } else {
            price.append("**").append(Money.full(q.perHit())).append("** per hit");
        }
        if (q.total() != null) {
            price.append("\nTotal: **").append(Money.full(q.total())).append("**");
            if (!d.mercMe) {
                price.append("\n-# ").append(q.targetCount()).append(" target").append(q.targetCount() == 1 ? "" : "s")
                        .append(" × ").append(d.hits).append(" hit").append(d.hits == 1 ? "" : "s");
            }
        } else {
            price.append("\n-# Billed per hit as they land. Invoiced when the contract ends, or weekly while it runs.");
        }
        if (d.mercMe && d.requesterRevivable) {
            price.append("\n-# ⚠️ You're revivable. If someone revives you, that hit is still billed.");
        }
        eb.addField("💰  Price", price.toString(), false);

        List<ActionRow> rows = new ArrayList<>();
        if (!d.mercMe) {
            StringSelectMenu.Builder tier = StringSelectMenu.create(CustomId.of("req", "tier")).setPlaceholder("Tier…");
            for (Tier o : service.offeredTiers()) {
                tier.addOption("Tier: " + o.name() + " · " + Money.shortForm(o.pricePerHit()) + " per hit",
                        Integer.toString(o.id()), Panels.tierWhoShort(o), Emoji.fromUnicode(Panels.tierIcon(o)));
            }
            if (service.offeredTiers().stream().anyMatch(o -> o.id() == t.id())) {
                tier.setDefaultValues(Integer.toString(t.id()));
            }
            rows.add(ActionRow.of(tier.build()));
            if (service.fixedAttack(d) == null) {
                // Only where the situation leaves it open (Attack Faction with no war or your war enemy, Attack Player/s).
                rows.add(ActionRow.of(StringSelectMenu.create(CustomId.of("req", "attack"))
                        .addOption("Attack: Hospitalize", Attack.HOSPITALIZE.name(), "Put targets in hospital", Emoji.fromUnicode("🏥"))
                        .addOption("Attack: Mug", Attack.MUG.name(), "Keep war targets in rotation, or just mug", Emoji.fromUnicode("💸"))
                        .setDefaultValues(d.attack.name()).build()));
            }
            if (d.scenario == Scenarios.Scenario.G) {
                rows.add(ActionRow.of(StringSelectMenu.create(CustomId.of("req", "posture"))
                        .addOption("Protect them during their war", Posture.DEFENSIVE.name(), "Hospitalize them so their enemy can't",
                                Emoji.fromUnicode("🛡️"))
                        .addOption("Hit them before their war", Posture.OFFENSIVE.name(), "Weaken them before it starts",
                                Emoji.fromUnicode("⚔️"))
                        .setDefaultValues((d.posture == null ? Posture.DEFENSIVE : d.posture).name()).build()));
            }
        }
        Button accept = Button.success(CustomId.of("req", "accept"), "Accept").withEmoji(Emoji.fromUnicode("✅"));
        List<Button> buttons = new ArrayList<>();
        buttons.add(needsConditions ? accept.asDisabled() : accept);
        if (d.mercMe) {
            buttons.add(Button.secondary(CustomId.of("req", "hits"), "Change hits").withEmoji(Emoji.fromUnicode("🔢")));
        } else {
            buttons.add(Button.secondary(CustomId.of("req", "conds"), "Conditions").withEmoji(Emoji.fromUnicode("🎛️")));
        }
        if (!d.mercMe) { // Hit Me opens straight from the request panel: nothing to go back to
            buttons.add(Button.secondary(CustomId.of("req", "back"), "Back").withEmoji(Emoji.fromUnicode("⬅️")));
        }
        buttons.add(Button.secondary(CustomId.of("req", "cancel"), "Cancel").withEmoji(Emoji.fromUnicode("✖️")));
        if (testers.isTester(d.requesterDiscordId)) {
            buttons.add((d.test ? Button.primary(CustomId.of("req", "test"), "Test contract: on")
                    : Button.secondary(CustomId.of("req", "test"), "Test contract: off")).withEmoji(Emoji.fromUnicode("🧪")));
        }
        rows.add(ActionRow.of(buttons));
        if (d.test) {
            eb.setColor(0xA78BFA).setFooter("🧪 Test contract: only testers see it, mercs can't hit it, nothing is billed for real.");
        }
        return new Screen(eb.build(), rows);
    }

    /** The conditions, plus times or hits. */
    private Screen conditions(Draft d, String notice) {
        Conditions c = d.conditions;
        EmbedBuilder eb = new EmbedBuilder().setColor(GOLD).setAuthor("YOUR QUOTE").setTitle("🎛️  Conditions")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Changes apply to this quote. Hits on players these rule out aren't billed." + Panels.GAP);
        if (d.mode == Mode.DURATION) {
            String from = d.start == null || !d.start.isAfter(Instant.now()) ? "now" : SHOW.format(d.start) + " TCT";
            eb.addField("⏱️  When", "From " + from + ", " + (d.end == null ? "no end" : "until " + SHOW.format(d.end) + " TCT"),
                    false);
        } else {
            eb.addField("🔢  Hits", d.hits + " per target", false);
        }
        boolean gold = service.goldTier().map(g -> g.id() == d.tierId).orElse(false);
        List<ActionRow> rows = new ArrayList<>();
        rows.add(ActionRow.of(ConditionMenus.who(CustomId.of("req", "status"), c)));
        rows.add(ActionRow.of(ConditionMenus.revivable(CustomId.of("req", "reviv"), c, gold)));
        if (d.attack == Attack.HOSPITALIZE) {
            rows.add(ActionRow.of(ConditionMenus.early(CustomId.of("req", "early"), c)));
        }
        rows.add(ActionRow.of(ConditionMenus.abroad(CustomId.of("req", "abroad"), c)));
        List<Button> buttons = new ArrayList<>();
        buttons.add(d.mode == Mode.DURATION
                ? Button.secondary(CustomId.of("req", "times"), "Change times").withEmoji(Emoji.fromUnicode("🕒"))
                : Button.secondary(CustomId.of("req", "hits"), "Change hits").withEmoji(Emoji.fromUnicode("🔢")));
        if (c != null && c.status() == Status.AWAY) {
            // Picking the already-selected option again doesn't reach the bot, so minutes get their own button.
            buttons.add(Button.secondary(CustomId.of("req", "awaybtn"), "Change away mins").withEmoji(Emoji.fromUnicode("⏳")));
        }
        buttons.add(Button.primary(CustomId.of("req", "quote"), "Back to quote").withEmoji(Emoji.fromUnicode("⬅️")));
        rows.add(ActionRow.of(buttons));
        return new Screen(eb.build(), rows);
    }

    // ------------------------------------------------------------------ helpers

    private void withDraft(GenericComponentInteractionCreateEvent event, java.util.function.Consumer<Draft> work) {
        long user = event.getUser().getIdLong();
        Draft d = drafts.get(user);
        if (d == null) {
            expired(Screen.deferInPlace(event));
            return;
        }
        work.accept(d);
    }

    private void expired(InteractionHook hook) {
        closing(hook, notice(BLUE, "⏱️  This request has expired",
                "Start again from the request panel."), AutoDismiss.SHORT);
    }

    private static EmbedBuilder notice(Color colour, String title, String text) {
        return new EmbedBuilder().setColor(colour).setTitle(title).setDescription(text);
    }

    /** Shows a message with no buttons and removes it after {@code seconds}. */
    private static void closing(InteractionHook hook, EmbedBuilder embed, int seconds) {
        hook.editOriginal(new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setReplace(true)
                        .setEmbeds(embed.build()).build())
                .queue(done -> AutoDismiss.after(hook, seconds));
    }

    private static List<Player> chunk(List<Player> all, int index) {
        int from = index * LIST_SIZE;
        return from >= all.size() ? List.of() : all.subList(from, Math.min(all.size(), from + LIST_SIZE));
    }

    private static String range(List<Player> chunk) {
        if (chunk.isEmpty()) {
            return "—";
        }
        String first = initial(chunk.getFirst().name());
        String last = initial(chunk.getLast().name());
        return first.equals(last) ? first : first + "–" + last;
    }

    /** A name's first letter for list labels; names starting with a symbol or number show as "#". */
    private static String initial(String name) {
        return !name.isEmpty() && Character.isLetter(name.charAt(0)) ? name.substring(0, 1).toUpperCase() : "#";
    }

    private static String text(ModalInteractionEvent event, String field) {
        return event.getValue(field) == null ? "" : event.getValue(field).getAsString().trim();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static Integer intValue(ModalInteractionEvent event, String field) {
        try {
            return Integer.parseInt(text(event, field));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Reads start and end: blank or "now" start means now; blank or "none" end means no end. */
    private static String readTimes(ModalInteractionEvent event, Draft d) {
        String start = text(event, "start");
        String end = text(event, "end");
        try {
            d.startInput = start.isBlank() || "now".equalsIgnoreCase(start) ? null
                    : LocalDateTime.parse(start, INPUT).toInstant(ZoneOffset.UTC);
            d.endInput = end.isBlank() || "none".equalsIgnoreCase(end) ? null
                    : LocalDateTime.parse(end, INPUT).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            return "Times should look like 12/12/2026 18:00 (TCT).";
        }
        d.timesGiven = true;
        Instant effectiveStart = d.startInput == null ? Instant.now() : d.startInput;
        if (d.endInput != null && !d.endInput.isAfter(effectiveStart)) {
            return "The end has to be after the start.";
        }
        return null;
    }
}
