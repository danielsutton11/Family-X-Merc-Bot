package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.contract.ControlPanelService;
import com.familyx.mercbot.contract.ResultsFeed;
import com.familyx.mercbot.discord.AutoDismiss;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Layout;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Screen;
import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.Choices.Status;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.RequestRepositories;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.label.Label;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.components.textinput.TextInput;
import net.dv8tion.jda.api.components.textinput.TextInputStyle;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.modals.Modal;
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The requester's DM control panel (scope doc 4.4): Pause/Resume and the Manage menu (Edit
 * conditions, Hit specific member, End now, Cancel). Only the contract's requester can use it.
 */
@Component
public class ControlPanelHandler implements InteractionHandler {

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<TestingHandler> testing;

    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneOffset.UTC);
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ControlPanelHandler.class);
    private static final int LIST_SIZE = 25;
    private static final int MAX_LISTS = 4;

    private final ContractRepository contracts;
    private final RequestRepositories requesters;
    private final TargetRepository targets;
    private final ControlPanelService panels;
    private final ResultsFeed feed;
    private final BoardService boards;
    private final Layout layout;
    private final ObjectProvider<net.dv8tion.jda.api.JDA> jda;

    private final org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.payment.InvoiceService> invoices;
    private final com.familyx.mercbot.discord.ChannelCards cards;
    private final com.familyx.mercbot.contract.ContractThreads threads;
    private final com.familyx.mercbot.audit.AuditService audit;
    /** Choose members: each requester's ticks so far, per contract, until they press Save. */
    private final java.util.Map<String, java.util.Set<Long>> picks = new java.util.concurrent.ConcurrentHashMap<>();
    /** Choose members: each requester's target mode so far, per contract, until they press Save. */
    private final java.util.Map<String, com.familyx.mercbot.request.Choices.TargetMode> modes =
            new java.util.concurrent.ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.request.TornLookups lookups;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.discord.Access access;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.hit.RejectedHits rejectedHits;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.hit.MissedHitCheck missedHits;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.contract.DelegateRepository delegates;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.BotSettings botSettings;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.config.BotProperties props;

    /** Someone the requester can hand control to: in their faction and in our Discord. */
    public record Candidate(long tornId, String name, long discordId) { }
    private record Candidates(List<Candidate> list, String factionName, Instant at) { }
    /** Delegate picker: who can be picked (looked up once per screen) and the ticks so far. */
    private final java.util.Map<String, Candidates> candidates = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, java.util.Set<Long>> delegatePicks = new java.util.concurrent.ConcurrentHashMap<>();
    /** The target faction's members as Torn listed them, per person picking (read once per Choose members visit). */
    private final java.util.Map<String, List<TargetRepository.Member>> rosters = new java.util.concurrent.ConcurrentHashMap<>();

    public ControlPanelHandler(ContractRepository contracts, RequestRepositories requesters, TargetRepository targets,
                               ControlPanelService panels, ResultsFeed feed, BoardService boards, Layout layout,
                               ObjectProvider<net.dv8tion.jda.api.JDA> jda,
                               org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.payment.InvoiceService> invoices,
                               com.familyx.mercbot.discord.ChannelCards cards, com.familyx.mercbot.audit.AuditService audit,
                               com.familyx.mercbot.contract.ContractThreads threads) {
        this.cards = cards;
        this.threads = threads;
        this.audit = audit;
        this.invoices = invoices;
        this.contracts = contracts;
        this.requesters = requesters;
        this.targets = targets;
        this.panels = panels;
        this.feed = feed;
        this.boards = boards;
        this.layout = layout;
        this.jda = jda;
    }

    @Override
    public String action() {
        return "cp";
    }

    // ------------------------------------------------------------------ buttons

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        if (id.sub().startsWith("restart")) {
            restartButton(event, id);
            return;
        }
        Optional<Contract> found = own(event, id);
        if (found.isEmpty()) {
            return;
        }
        Contract c = found.get();
        switch (id.sub()) {
            case "pause" -> {
                event.deferEdit().queue();
                stops.beforeStop(c.id());
                if (contracts.setStatus(c.id(), List.of("ACTIVE"), "PAUSED")) {
                    String live = stops.afterStop(c, false, by(c, event.getUser().getIdLong()));
                    feed.contract(c, "⏸️", "paused by " + by(c, event.getUser().getIdLong()), "off the boards until resumed"
                            + (live.isEmpty() ? "" : " · " + live));
                    noteChange(c, event.getUser().getIdLong(), "paused it");
                    changed(c.id());
                }
            }
            case "resume" -> {
                event.deferEdit().queue();
                if (contracts.setStatus(c.id(), List.of("PAUSED"), "ACTIVE")) {
                    stops.resumed(c.id());
                    feed.contract(c, "▶️", "resumed by " + by(c, event.getUser().getIdLong()), "back on the boards");
                    noteChange(c, event.getUser().getIdLong(), "resumed it");
                    changed(c.id());
                }
            }
            case "minutes" -> event.replyModal(Modal.create(CustomId.of("cp", "minutesave", c.id()),
                            "Idle or offline for how long?")
                    .addComponents(Label.of("Minutes since their last action", TextInput.create("minutes",
                            TextInputStyle.SHORT).setRequired(true).setMaxLength(4)
                            .setValue(Integer.toString(c.conditions().status() == Status.AWAY
                                    ? c.conditions().awayMinutes() : Conditions.DEFAULT_AWAY_MINUTES)).build()))
                    .build()).queue();
            case "end" -> event.replyModal(Modal.create(CustomId.of("cp", "endsave", c.id()), "Change the end time")
                    .addComponents(Label.of("End (TCT) · blank for no end", TextInput.create("end",
                            TextInputStyle.SHORT).setRequired(false).setMaxLength(16)
                            .setPlaceholder("e.g. 13/12/2026 18:00")
                            .setValue(c.endsAt() == null ? null : INPUT.format(c.endsAt().atOffset(ZoneOffset.UTC)))
                            .build()))
                    .build()).queue();
            case "hits" -> event.replyModal(Modal.create(CustomId.of("cp", "hitsave", c.id()), "Change hits")
                    .addComponents(Label.of("Hits per target", TextInput.create("hits", TextInputStyle.SHORT)
                            .setRequired(true).setMaxLength(3)
                            .setValue(c.hitsPerTarget() == null ? "1" : Integer.toString(c.hitsPerTarget())).build()))
                    .build()).queue();
            case "notes" -> event.replyModal(Modal.create(CustomId.of("cp", "notesave", c.id()), "Notes for leaders")
                    .addComponents(Label.of("Notes (blank to clear)", TextInput.create("notes", TextInputStyle.PARAGRAPH)
                            .setRequired(false).setMaxLength(500).setValue(c.notes()).build()))
                    .build()).queue();
            case "ovkind" -> {
                long targetRow = id.longArg(1);
                Optional<BoardTarget> t = targets.forContract(c.id()).stream().filter(x -> x.id() == targetRow).findFirst();
                if (t.isEmpty() || t.get().hasOverride()) {
                    overrideScreen(c, t.isEmpty() ? "❌ That member is no longer a target."
                            : "📌 " + nameOf(t.get()) + " already has a one-off hit waiting.").show(event);
                    return;
                }
                Integer tierId = "std".equals(id.arg(2)) ? null : Integer.parseInt(id.arg(2));
                event.editMessage(new MessageEditBuilder().setReplace(true).setEmbeds(overrideAdded(c, t.get(), tierId))
                                .build())
                        .queue(h -> AutoDismiss.after(h, AutoDismiss.REPORT));
            }
            case "tieryes" -> {
                InteractionHook hook = Screen.deferInPlace(event);
                var out = tierSwitch.switchTo(c.id(), Integer.parseInt(id.arg(1)), event.getUser().getIdLong(),
                        by(c, event.getUser().getIdLong()));
                if (!out.ok()) {
                    tierScreen(c, "❌ " + out.message()).show(hook);
                    return;
                }
                noteChange(c, event.getUser().getIdLong(), "changed the tier: " + out.message());
                changed(c.id());
                hook.editOriginal(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                                .setColor(Panels.GOOD).setTitle("🔀  Tier changed").setDescription(out.message())
                                .build()).build())
                        .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
            }
            case "attackyes" -> {
                InteractionHook hook = Screen.deferInPlace(event);
                var out = attackSwitch.switchTo(c.id(), Attack.valueOf(id.arg(1)), event.getUser().getIdLong(),
                        byName(c, event.getUser().getIdLong()));
                if (out.ok()) {
                    changed(c.id());
                }
                hook.editOriginal(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                                .setColor(out.ok() ? Panels.GOOD : Panels.WARN)
                                .setTitle(out.ok() ? "🗡️  Attack type changed" : "❌  Not changed")
                                .setDescription(out.message()).build()).build())
                        .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
            }
            case "rejback" -> {
                if (manager(event.getMember())) {
                    rejectHitScreen(c, null).show(event);
                }
            }
            case "rejyes" -> {
                if (!manager(event.getMember())) {
                    return;
                }
                InteractionHook hook = Screen.deferInPlace(event);
                var out = rejectedHits.reject(c.id(), id.longArg(1), by(c, event.getUser().getIdLong()));
                if (!out.ok()) {
                    rejectHitScreen(c, "❌ " + out.message()).show(hook);
                    return;
                }
                noteChange(c, event.getUser().getIdLong(), "took back an accepted hit: " + out.message());
                changed(c.id());
                hook.editOriginal(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                                .setColor(Panels.GOOD).setTitle("🚫  Hit taken back")
                                .setDescription(out.message() + "\nIt's off the bill and the target has the hit back.")
                                .build()).build())
                        .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
            }
            case "endyes" -> {
                stops.beforeStop(c.id());
                if (contracts.setStatus(c.id(), List.of("ACTIVE", "PAUSED"), "ENDED")) {
                    String live = stops.afterStop(c, true, by(c, event.getUser().getIdLong()));
                    feed.contract(c, "⏹️", "ended early by " + by(c, event.getUser().getIdLong()), feed.hitsLanded(c)
                            + (live.isEmpty() ? "" : " · " + live));
                    noteChange(c, event.getUser().getIdLong(), "ended it");
                    invoices.getObject().contractEnded(c);
                    changed(c.id());
                    closing(event, "⏹️ **" + c.ref() + "** has ended. No more hits will count"
                            + (live.isEmpty() ? "." : ", except from mercs who had already claimed a target ("
                            + live + ")."));
                } else {
                    closing(event, "That contract isn't running any more.");
                }
            }
            case "cancelyes" -> {
                boolean wasPending = "PENDING_APPROVAL".equals(c.status());
                if (contracts.cancelIfNoAcceptedHits(c.id(), List.of("PENDING_APPROVAL", "ACTIVE", "PAUSED"))) {
                    if (wasPending) {
                        removeApprovalCard(c);
                    } else {
                        feed.contract(c, "✖️", "cancelled by " + by(c, event.getUser().getIdLong()), "nothing billed");
                        noteChange(c, event.getUser().getIdLong(), "cancelled it");
                    }
                    changed(c.id());
                    closing(event, "✖️ **" + c.ref() + "** is cancelled. Nothing is billed.");
                } else if (contracts.hitStats(c.id()).accepted() > 0) {
                    closing(event, "A hit has already been accepted, so this contract can't be cancelled. Use End now.");
                } else {
                    closing(event, "That contract can't be cancelled now.");
                }
            }
            case "start" -> event.replyModal(startModal(c)).queue();
            case "overtype" -> event.replyModal(Modal.create(CustomId.of("cp", "oversave", c.id()), "Allow one hit on…")
                    .addComponents(Label.of("Player ID, name or profile link", TextInput.create("who", TextInputStyle.SHORT)
                            .setRequired(true).setMaxLength(120)
                            .setPlaceholder("e.g. 1945895, Self-Sabotage or https://www.torn.com/profiles.php?XID=1945895")
                            .build()))
                    .build()).queue();
            case "mnext" -> {
                rosters.remove(pickKey(c, event.getUser().getIdLong())); // read the faction afresh (a Torn call)
                event.deferEdit().queue();
                membersScreen(c, event.getUser().getIdLong(), null).show(event.getHook());
            }
            case "mback" -> memberModeScreen(c, event.getUser().getIdLong(), null).show(event);
            case "msave" -> saveMembers(event, c);
            case "dsave" -> saveDelegates(event, c);
            case "dclear" -> {
                delegatePicks.put(pickKey(c, event.getUser().getIdLong()), new java.util.HashSet<>());
                saveDelegates(event, c);
            }
            case "close" -> {
                targets.releaseOneOffsOn(c.id()); // a member picked for one hit, then Cancel on the hit kind: off again
                closing(event, "Saved.");
            }
            default -> closing(event, "Unknown option.");
        }
    }

    // ------------------------------------------------------------------ menus

    @Override
    public void stringSelect(StringSelectInteractionEvent event, CustomId id) {
        Optional<Contract> found = own(event, id);
        if (found.isEmpty()) {
            return;
        }
        Contract c = found.get();
        String v = event.getValues().isEmpty() ? "" : event.getValues().getFirst();
        switch (id.sub()) {
            case "manage", "attacks" -> {
                if ("attacks".equals(id.sub()) && !manager(event.getMember())) {
                    closing(event, "Only Merc Managers can use **Manage attacks**.");
                    Thread.ofVirtual().start(() -> panels.forceRefresh(c.id()));
                    return;
                }
                if ("pause".equals(v) || "resume".equals(v)) {
                    event.deferEdit().queue();
                    boolean pause = "pause".equals(v);
                    if (pause) {
                        stops.beforeStop(c.id());
                    }
                    if (pause ? contracts.setStatus(c.id(), List.of("ACTIVE"), "PAUSED")
                            : contracts.setStatus(c.id(), List.of("PAUSED"), "ACTIVE")) {
                        String live = "";
                        if (pause) {
                            live = stops.afterStop(c, false, by(c, event.getUser().getIdLong()));
                        } else {
                            stops.resumed(c.id());
                        }
                        feed.contract(c, pause ? "⏸️" : "▶️", (pause ? "paused by " : "resumed by ") + by(c, event.getUser().getIdLong()),
                                (pause ? "off the boards until resumed" : "back on the boards") + (live.isEmpty() ? "" : " · " + live));
                        noteChange(c, event.getUser().getIdLong(), pause ? "paused it" : "resumed it");
                        changed(c.id());
                    }
                    Thread.ofVirtual().start(() -> panels.forceRefresh(c.id()));
                    return;
                }
                if ("simulate".equals(v)) {
                    testing.getObject().act(event, CustomId.parse(CustomId.of("testing", "sim", c.id())));
                    Thread.ofVirtual().start(() -> panels.forceRefresh(c.id()));
                    return;
                }
                if ("delegate".equals(v)) {
                    String key = pickKey(c, event.getUser().getIdLong());
                    delegatePicks.remove(key);
                    candidates.remove(key);
                    InteractionHook hook = Screen.deferInPlace(event);
                    long user = event.getUser().getIdLong();
                    Thread.ofVirtual().start(() -> {
                        delegateScreen(c, user, null).show(hook);
                        panels.forceRefresh(c.id());
                    });
                    return;
                }
                if ("missedhit".equals(v)) {
                    event.replyModal(Modal.create(CustomId.of("cp", "missedsave", c.id()), "Check a missed hit")
                            .addComponents(Label.of("Attack log link", TextInput.create("log", TextInputStyle.SHORT)
                                    .setRequired(true).setMaxLength(200)
                                    .setPlaceholder("https://www.torn.com/page.php?sid=attackLog&ID=…").build()))
                            .build()).queue();
                    Thread.ofVirtual().start(() -> panels.forceRefresh(c.id()));
                    return;
                }
                if ("start".equals(v)) {
                    if (c.startsAt() == null || !c.startsAt().isAfter(Instant.now())) {
                        closing(event, "**" + c.ref() + "** has already started. Use Pause to hold it.");
                    } else {
                        event.replyModal(startModal(c)).queue();
                    }
                    Thread.ofVirtual().start(() -> panels.forceRefresh(c.id()));
                    return;
                }
                Screen screen = switch (v) {
                    case "edit" -> editScreen(c, null);
                    case "members" -> {
                        if (!c.factionTarget()) {
                            yield null;
                        }
                        String key = pickKey(c, event.getUser().getIdLong());
                        picks.remove(key);
                        modes.remove(key);
                        yield memberModeScreen(c, event.getUser().getIdLong(), null);
                    }
                    case "override" -> overrideScreen(c, null);
                    case "unoverride" -> unoverrideScreen(c, null);
                    case "accepthit" -> acceptHitScreen(c, null);
                    case "tier" -> tierScreen(c, null);
                    case "attack" -> attackScreen(c);
                    case "rejecthit" -> manager(event.getMember()) ? rejectHitScreen(c, null)
                            : Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref())
                                    .setTitle("🚫  Merc Managers only")
                                    .setDescription("Only a Merc Manager can take back a hit that was accepted.").build(),
                            ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
                    case "end" -> Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref())
                                    .setTitle("⏹️  End this contract now?")
                                    .setDescription("No more hits will count. The hits made so far are invoiced.").build(),
                            ActionRow.of(Button.danger(CustomId.of("cp", "endyes", c.id()), "End now"),
                                    Button.secondary(CustomId.of("cp", "close", c.id()), "Keep it running")));
                    case "cancel" -> Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref())
                                    .setTitle("✖️  Cancel this contract?")
                                    .setDescription("It comes off the boards and nothing is billed.").build(),
                            ActionRow.of(Button.danger(CustomId.of("cp", "cancelyes", c.id()), "Cancel contract"),
                                    Button.secondary(CustomId.of("cp", "close", c.id()), "Keep it")));
                    default -> null;
                };
                if (screen != null) {
                    screen.show(event);
                    // Reset the menu on the panel so the same option can be picked again later.
                    Thread.ofVirtual().start(() -> panels.forceRefresh(c.id()));
                }
            }
            case "status" -> {
                Status s = Status.valueOf(v);
                if (s == Status.AWAY) {
                    event.replyModal(Modal.create(CustomId.of("cp", "minutesave", c.id()), "Idle or offline for how long?")
                            .addComponents(Label.of("Minutes since their last action", TextInput.create("minutes",
                                    TextInputStyle.SHORT).setRequired(true).setMaxLength(4)
                                    .setValue(Integer.toString(Conditions.DEFAULT_AWAY_MINUTES)).build()))
                            .build()).queue();
                    return;
                }
                noteChange(c, event.getUser().getIdLong(), "changed Status");
                contracts.updateConditions(c.id(), c.conditions().withStatus(s, Conditions.DEFAULT_AWAY_MINUTES));
                changed(c.id());
                editScreen(reload(c), "✅ Saved.").show(event);
            }
            case "reviv" -> {
                noteChange(c, event.getUser().getIdLong(), "changed Revivable");
                contracts.updateConditions(c.id(), c.conditions().withRevivable("hit".equals(v)));
                changed(c.id());
                editScreen(reload(c), "✅ Saved.").show(event);
            }
            case "early" -> {
                noteChange(c, event.getUser().getIdLong(), "changed Early discharge");
                contracts.updateConditions(c.id(), c.conditions().withEarlyDischarge("hit".equals(v)));
                changed(c.id());
                editScreen(reload(c), "✅ Saved.").show(event);
            }
            case "abroad" -> {
                noteChange(c, event.getUser().getIdLong(), "changed Players abroad");
                contracts.updateConditions(c.id(), c.conditions().withOverseas("hit".equals(v)));
                changed(c.id());
                editScreen(reload(c), "✅ Saved.").show(event);
            }
            case "pick" -> {
                long targetRow = Long.parseLong(v);
                Optional<BoardTarget> t = pickedTarget(c, targetRow);
                if (t.isEmpty()) {
                    overrideScreen(c, "❌ That member is no longer a target.").show(event);
                    return;
                }
                Optional<com.familyx.mercbot.tier.TierRepository.Tier> gold = strickenTierFor(c);
                if (gold.isPresent()) {
                    overrideKindScreen(c, t.get(), gold.get()).show(event); // standard or Stricken (Gold)?
                    return;
                }
                event.editMessage(new MessageEditBuilder().setReplace(true).setEmbeds(
                                overrideAdded(c, t.get(), null)).build())
                        .queue(h -> AutoDismiss.after(h, AutoDismiss.REPORT));
            }
            case "tierpick" -> {
                var to = tierSwitch.options(c).stream().filter(o -> o.tier().id() == Integer.parseInt(v)).findFirst();
                if (to.isEmpty()) {
                    tierScreen(c, "❌ That tier isn't available.").show(event);
                    return;
                }
                var o = to.get();
                String from = tiers.find(c.tierId()).map(com.familyx.mercbot.tier.TierRepository.Tier::name).orElse("its tier");
                Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref() + " · CHANGE TIER")
                                .setTitle("🔀  Move to " + o.tier().name() + "?")
                                .setDescription("From **" + from + "** to **" + o.tier().name() + "**.\n\n"
                                        + "Hits from now on are billed at **$" + String.format("%,d", o.perHit()) + "** per hit"
                                        + (o.discountPct().signum() > 0 ? " (" + o.discountPct().stripTrailingZeros().toPlainString()
                                        + "% off)" : "") + ". Hits already made stay at " + from + ".\n"
                                        + "The targets move to the " + o.tier().name() + " board with any claims on them (their "
                                        + "mercs get a DM), and the " + o.tier().name() + " mercs are tagged here.")
                                .build(),
                        ActionRow.of(Button.primary(CustomId.of("cp", "tieryes", c.id(), o.tier().id()), "Move to " + o.tier().name()),
                                Button.secondary(CustomId.of("cp", "close", c.id()), "Keep " + from))).show(event);
            }
            case "rejmerc" -> {
                if (!manager(event.getMember())) {
                    return;
                }
                rejectMercHitsScreen(c, Long.parseLong(v), null).show(event);
            }
            case "rejhit" -> {
                if (!manager(event.getMember())) {
                    return;
                }
                long hitId = Long.parseLong(v);
                var hit = rejectedHits.accepted(c.id(), hitId);
                if (hit.isEmpty()) {
                    rejectHitScreen(c, "❌ That hit can't be taken back now.").show(event);
                    return;
                }
                var h = hit.get();
                Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref() + " · REJECT A HIT")
                                .setTitle("🚫  Take this hit back?")
                                .setDescription(hitLabel(h) + "\n" + HIT_TIME.format(h.started()) + " TCT\n\n"
                                        + "It comes off the bill, the merc's share is removed and the target gets the hit "
                                        + "back. It's then listed under Accept a rejected hit, if you change your mind.")
                                .build(),
                        ActionRow.of(Button.danger(CustomId.of("cp", "rejyes", c.id(), hitId), "Reject it"),
                                Button.secondary(CustomId.of("cp", "close", c.id()), "Keep it"))).show(event);
            }
            case "acchit" -> {
                if (!manager(event.getMember())) {
                    return;
                }
                InteractionHook hook = Screen.deferInPlace(event);
                var out = rejectedHits.accept(c.id(), Long.parseLong(v));
                if (!out.ok()) {
                    acceptHitScreen(c, "❌ " + out.message()).show(hook);
                    return;
                }
                noteChange(c, event.getUser().getIdLong(), "accepted a rejected hit: " + out.message());
                changed(c.id());
                hook.editOriginal(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                                .setColor(Panels.GOOD).setTitle("✅  Hit accepted")
                                .setDescription(out.message() + "\nIt's added to the bill and counted for the merc.")
                                .build()).build())
                        .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
            }
            case "unpick" -> {
                long targetRow = Long.parseLong(v);
                Optional<BoardTarget> t = targets.forContract(c.id()).stream().filter(x -> x.id() == targetRow).findFirst();
                String name = t.map(x -> x.name() == null ? "Player " + x.tornId() : x.name()).orElse("that member");
                if (!targets.removeOverride(targetRow)) {
                    unoverrideScreen(c, "❌ " + name + "'s override was already used or removed.").show(event);
                    return;
                }
                noteChange(c, event.getUser().getIdLong(), "removed the override on " + name);
                changed(c.id());
                event.editMessage(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                                .setColor(Panels.GOOD).setTitle("📌  Override removed: " + name)
                                .setDescription("They're back to the contract's normal conditions.").build()).build())
                        .queue(h -> AutoDismiss.after(h, AutoDismiss.REPORT));
            }
            case "dpick" -> {
                // One page of the delegate list: replace that page's ticks with what's ticked now.
                String key = pickKey(c, event.getUser().getIdLong());
                Candidates cs = candidates.get(key);
                if (cs == null) {
                    closing(event, "That list has expired. Open Delegate control again.");
                    return;
                }
                java.util.Set<Long> chosen = new java.util.HashSet<>(delegatePicks.getOrDefault(key, currentDelegates(c)));
                int page = Integer.parseInt(id.arg(1));
                cs.list().subList(page * LIST_SIZE, Math.min(cs.list().size(), (page + 1) * LIST_SIZE))
                        .forEach(x -> chosen.remove(x.discordId()));
                event.getValues().forEach(x -> chosen.add(Long.parseLong(x)));
                delegatePicks.put(key, chosen);
                delegateScreen(c, event.getUser().getIdLong(), null).show(event);
            }
            case "mmode" -> {
                modes.put(pickKey(c, event.getUser().getIdLong()), com.familyx.mercbot.request.Choices.TargetMode.valueOf(v));
                memberModeScreen(c, event.getUser().getIdLong(), null).show(event);
            }
            case "mpick" -> {
                // One page of the member list: replace that page's ticks with what's ticked now.
                String key = pickKey(c, event.getUser().getIdLong());
                java.util.Set<Long> chosen = new java.util.HashSet<>(picks.getOrDefault(key, chosenNow(c)));
                // The page is the list that was used, exactly as shown: its own options say who's on it.
                event.getSelectMenu().getOptions().forEach(o -> chosen.remove(Long.parseLong(o.getValue())));
                event.getValues().forEach(x -> chosen.add(Long.parseLong(x)));
                picks.put(key, chosen);
                membersScreen(c, event.getUser().getIdLong(), null).show(event);
            }
            default -> closing(event, "Unknown option.");
        }
    }

    // ------------------------------------------------------------------ boxes

    @Override
    public void modal(ModalInteractionEvent event, CustomId id) {
        long contractId = id.longArg(0);
        if ("restartsave".equals(id.sub())) {
            restartSave(event, contractId);
            return;
        }
        Optional<Contract> found = contracts.find(contractId).filter(c -> canUse(c, event.getUser().getIdLong(), event.getMember()));
        InteractionHook hook = Screen.deferInPlace(event);
        if (found.isEmpty() || !found.get().open()) {
            hook.editOriginal("That contract can't be changed now.").queue(m -> AutoDismiss.after(hook, AutoDismiss.SHORT));
            return;
        }
        Contract c = found.get();
        String text = event.getValue(fieldOf(id.sub())) == null ? "" : event.getValue(fieldOf(id.sub())).getAsString().trim();
        if ("missedsave".equals(id.sub())) {
            if (!manager(event.getMember())) {
                hook.editOriginal("Only Merc Managers can check a missed hit.").queue(m -> AutoDismiss.after(hook, AutoDismiss.SHORT));
                return;
            }
            var out = missedHits.check(text);
            if (out.found()) {
                changed(c.id());
            }
            hook.editOriginal(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                            .setColor(out.found() ? Panels.GOOD : Panels.WARN).setTitle("🔎  Missed hit check")
                            .setDescription(out.message()).build()).build())
                    .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
            return;
        }
        if ("oversave".equals(id.sub())) {
            List<BoardTarget> list = targets.forContract(c.id());
            Object found2 = findTarget(text, list);
            String result;
            if (found2 instanceof BoardTarget t) {
                if (t.hasOverride()) {
                    result = "📌 " + nameOf(t) + " already has a one-off hit waiting.";
                } else if (strickenTierFor(c).isPresent()) {
                    overrideKindScreen(c, t, strickenTierFor(c).get()).show(hook); // standard or Stricken (Gold)?
                    return;
                } else {
                    hook.editOriginal(new MessageEditBuilder().setReplace(true).setEmbeds(overrideAdded(c, t, null)).build())
                            .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
                    return;
                }
            } else {
                result = "❌ " + found2;
            }
            hook.editOriginal(new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setReplace(true)
                            .setContent(result).build())
                    .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
            return;
        }
        if ("startsave".equals(id.sub())) {
            String result = changeStart(c, text, event.getUser().getIdLong());
            hook.editOriginal(new net.dv8tion.jda.api.utils.messages.MessageEditBuilder().setReplace(true)
                            .setContent(result).build())
                    .queue(m -> AutoDismiss.after(hook, AutoDismiss.SHORT));
            return;
        }
        String notice;
        switch (id.sub()) {
            case "minutesave" -> {
                Integer m = parseInt(text);
                if (m == null || m < 1 || m > 1440) {
                    notice = "❌ Enter a whole number of minutes from 1 to 1440.";
                } else {
                    contracts.updateConditions(c.id(), c.conditions().withStatus(Status.AWAY, m));
                    notice = "✅ Saved.";
                }
            }
            case "endsave" -> {
                if (text.isBlank() || "none".equalsIgnoreCase(text)) {
                    contracts.updateEnd(c.id(), null);
                    notice = "✅ No end time.";
                } else {
                    try {
                        Instant end = LocalDateTime.parse(text, INPUT).toInstant(ZoneOffset.UTC);
                        if (!end.isAfter(Instant.now())) {
                            notice = "❌ The end has to be in the future. Use End now to stop it straight away.";
                        } else {
                            contracts.updateEnd(c.id(), end);
                            notice = "✅ Ends " + SHOW.format(end) + " TCT.";
                        }
                    } catch (DateTimeParseException e) {
                        notice = "❌ Times should look like 12/12/2026 18:00 (TCT).";
                    }
                }
            }
            case "hitsave" -> {
                Integer h = parseInt(text);
                if (h == null || h < 1 || h > 100) {
                    notice = "❌ Hits should be a number from 1 to 100.";
                } else {
                    contracts.updateHits(c.id(), h);
                    notice = "✅ Saved.";
                }
            }
            case "notesave" -> {
                contracts.updateNotes(c.id(), text.isBlank() ? null : text);
                notice = "✅ Notes saved.";
            }
            default -> notice = "Unknown option.";
        }
        if (notice != null && notice.startsWith("✅")) {
            noteChange(c, event.getUser().getIdLong(), "changed the conditions");
        }
        changed(c.id());
        editScreen(reload(c), notice).show(hook);
    }

    // ------------------------------------------------------------------ screens

    private Screen editScreen(Contract c, String notice) {
        Conditions k = c.conditions();
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                .setTitle("🎛️  Conditions")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Changes apply to later hits. Tier and attack type are changed from the Manage menu." + Panels.GAP);
        List<ActionRow> rows = new ArrayList<>();
        if (!c.mercMe()) {
            rows.add(ActionRow.of(com.familyx.mercbot.discord.ConditionMenus.who(CustomId.of("cp", "status", c.id()), k)));
            rows.add(ActionRow.of(com.familyx.mercbot.discord.ConditionMenus.revivable(CustomId.of("cp", "reviv", c.id()), k, false)));
            if (c.attack() == Attack.HOSPITALIZE) {
                rows.add(ActionRow.of(com.familyx.mercbot.discord.ConditionMenus.early(CustomId.of("cp", "early", c.id()), k)));
            }
            rows.add(ActionRow.of(com.familyx.mercbot.discord.ConditionMenus.abroad(CustomId.of("cp", "abroad", c.id()), k)));
        }
        List<Button> buttons = new ArrayList<>();
        if (!c.mercMe() && k.status() == Status.AWAY) {
            buttons.add(Button.secondary(CustomId.of("cp", "minutes", c.id()), "Change idle mins").withEmoji(Emoji.fromUnicode("⏳")));
        }
        buttons.add(c.mode() == Mode.HITS
                ? Button.secondary(CustomId.of("cp", "hits", c.id()), "Change hits").withEmoji(Emoji.fromUnicode("🔢"))
                : Button.secondary(CustomId.of("cp", "end", c.id()), "Change end time").withEmoji(Emoji.fromUnicode("🕒")));
        buttons.add(Button.primary(CustomId.of("cp", "close", c.id()), "Done").withEmoji(Emoji.fromUnicode("✅")));
        rows.add(ActionRow.of(buttons));
        return new Screen(eb.build(), rows);
    }

    // ------------------------------------------------------------------ restart (finished contracts, Merc Managers)

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.contract.ContractRestart restarts;

    /** Restart asks first, saying what happens to the invoice; then a box for the new end (or hits). */
    private void restartButton(ButtonInteractionEvent event, CustomId id) {
        String no = null;
        Contract c = contracts.find(id.longArg(0)).orElse(null);
        if (!manager(event.getMember())) {
            no = "Only Merc Managers can restart a contract. Ask in this thread and they can do it.";
        } else if (c == null || !com.familyx.mercbot.contract.ContractRestart.canRestart(c)) {
            no = "That contract can't be restarted now.";
        }
        if (no != null) {
            event.reply(no).setEphemeral(true).queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
            return;
        }
        if ("restart".equals(id.sub())) {
            Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref())
                            .setTitle("🔄  Restart this contract?")
                            .setDescription("It goes back on the boards with the same targets, tier, price and conditions. "
                                    + "Its mercs are pinged and the requester is told in the thread.\n\n" + restarts.invoiceNote(c)
                                    + "\n\nAttacks made while it was ended still don't count.").build(),
                    ActionRow.of(Button.primary(CustomId.of("cp", "restartgo", c.id()), c.mode() == Mode.HITS ? "Set the hits…" : "Set the end time…"),
                            Button.secondary(CustomId.of("cp", "close", c.id()), "Leave it ended"))).show(event);
            return;
        }
        TextInput.Builder in = TextInput.create("v", TextInputStyle.SHORT);
        Label field = c.mode() == Mode.HITS
                ? Label.of("Hits per target (was " + c.hitsPerTarget() + ")", in.setRequired(true).setMaxLength(3)
                .setPlaceholder("Includes the hits already made").build())
                : Label.of("New end (TCT) · blank for no end", in.setRequired(false).setMaxLength(16)
                .setPlaceholder("e.g. 13/12/2026 18:00").setValue(INPUT.format(Instant.now().plus(java.time.Duration.ofHours(
                        com.familyx.mercbot.request.Scenarios.DEFAULT_LENGTH_HOURS)).atOffset(ZoneOffset.UTC))).build());
        event.replyModal(Modal.create(CustomId.of("cp", "restartsave", c.id()), "Restart " + c.ref())
                .addComponents(field).build()).queue();
    }

    private void restartSave(ModalInteractionEvent event, long contractId) {
        InteractionHook hook = Screen.deferInPlace(event);
        Contract c = contracts.find(contractId).orElse(null);
        String text = event.getValue("v") == null ? "" : event.getValue("v").getAsString().trim();
        com.familyx.mercbot.contract.ContractRestart.Outcome out;
        if (c == null || !manager(event.getMember())) {
            out = new com.familyx.mercbot.contract.ContractRestart.Outcome(false, "Only Merc Managers can restart a contract.");
        } else {
            Instant end = null;
            String wrong = null;
            if (c.mode() != Mode.HITS && !text.isBlank() && !"none".equalsIgnoreCase(text)) {
                try {
                    end = LocalDateTime.parse(text, INPUT).toInstant(ZoneOffset.UTC);
                } catch (DateTimeParseException e) {
                    wrong = "Times should look like 12/12/2026 18:00 (TCT).";
                }
            }
            out = wrong != null ? new com.familyx.mercbot.contract.ContractRestart.Outcome(false, wrong)
                    : restarts.restart(contractId, end, c.mode() == Mode.HITS ? parseInt(text) : null, event.getUser().getIdLong());
        }
        hook.editOriginal(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                        .setColor(out.ok() ? Panels.GOOD : Panels.WARN).setTitle(out.ok() ? "🔄  Restarted" : "❌  Not restarted")
                        .setDescription(out.message()).build()).build())
                .queue(m -> AutoDismiss.after(hook, AutoDismiss.REPORT));
    }

    private Modal startModal(Contract c) {
        return Modal.create(CustomId.of("cp", "startsave", c.id()), "Change start time")
                .addComponents(Label.of("Start (TCT) · e.g. 12/12/2026 14:30, or now", TextInput.create("start",
                        TextInputStyle.SHORT).setRequired(true).setMaxLength(16)
                        .setValue(c.startsAt() == null ? null : INPUT.format(c.startsAt().atOffset(ZoneOffset.UTC)))
                        .build()))
                .build();
    }

    /** Contracts that run up to a war's start (your war enemy, or a faction hit before its war): that end is fixed. */
    private static boolean endsAtTheWar(Contract c) {
        return "B".equals(c.scenario())
                || "G".equals(c.scenario()) && c.posture() == com.familyx.mercbot.request.Choices.Posture.OFFENSIVE;
    }

    /**
     * Moves the start of a contract that hasn't started yet. Its end moves by the same amount, so it
     * runs as long as before, unless it ends when a war starts. Returns the message for the requester.
     */
    public String changeStart(Contract c, String text, long by) {
        Instant now = Instant.now();
        if (c.startsAt() == null || !c.startsAt().isAfter(now)) {
            return "**" + c.ref() + "** has already started. Use Pause to hold it.";
        }
        Instant start;
        if ("now".equalsIgnoreCase(text)) {
            start = now;
        } else {
            try {
                start = LocalDateTime.parse(text, INPUT).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException e) {
                return "❌ Times should look like 12/12/2026 18:00 (TCT), or now.";
            }
            if (start.isBefore(now.minusSeconds(60))) {
                return "❌ The start has to be now or in the future.";
            }
        }
        Instant was = c.startsAt();
        Instant end = c.endsAt() == null || endsAtTheWar(c) ? c.endsAt()
                : c.endsAt().plus(java.time.Duration.between(was, start));
        if (end != null && !end.isAfter(start)) {
            return "❌ The end has to be after the start. Change the end time first (Edit conditions).";
        }
        contracts.updateTimes(c.id(), start, end);
        String when = start.equals(now) ? "now" : SHOW.format(start) + " TCT";
        boolean endMoved = end != null && !end.equals(c.endsAt());
        String endNote = end == null ? "" : endMoved
                ? " The end moved with it, to " + SHOW.format(end) + " TCT (was " + SHOW.format(c.endsAt()) + " TCT)."
                : " It still ends " + SHOW.format(end) + " TCT.";
        threads.note(c, "START_MOVED", new EmbedBuilder().setColor(Panels.PRIVATE)
                .setAuthor("CONTRACT " + c.ref())
                .setDescription("🕒 Start moved to " + when + " (was " + SHOW.format(was) + " TCT) by " + byName(c, by) + "."
                        + endNote)
                .build(), java.time.Duration.ofDays(1));
        audit.log(by, "CONTRACT_START_MOVED", "contract:" + c.id(), was.toString(), start.toString(),
                "**" + c.ref() + "** start moved to " + when + " (was " + SHOW.format(was) + " TCT)."
                        + endNote);
        changed(c.id());
        return "🕒 **" + c.ref() + "** now starts " + when + "." + endNote;
    }

    // ------------------------------------------------------------------ choose members (same as the request's 2a/2b)

    private static final com.familyx.mercbot.request.Choices.TargetMode WAR = com.familyx.mercbot.request.Choices.TargetMode.WAR_SWITCH;
    private static final com.familyx.mercbot.request.Choices.TargetMode ALL = com.familyx.mercbot.request.Choices.TargetMode.ALL;
    private static final com.familyx.mercbot.request.Choices.TargetMode PICKED = com.familyx.mercbot.request.Choices.TargetMode.PICKED;

    /** The war start a Protect Faction contract can switch at: the requester's own faction's war, still to come. */
    private Instant warStartFor(Contract c) {
        Long own = requesters.requester(c.requesterId()).map(RequestRepositories.Requester::factionId).orElse(null);
        if (own == null || c.targetFactionId() == null || !own.equals(c.targetFactionId())) {
            return null;
        }
        return lookups.war(own).map(com.familyx.mercbot.request.Scenarios.War::start)
                .filter(t -> t.isAfter(Instant.now())).orElse(null);
    }

    private com.familyx.mercbot.request.Choices.TargetMode modeFor(Contract c, long user, Instant warStart) {
        var mode = modes.get(pickKey(c, user));
        if (mode == null) {
            mode = c.allMembersAt() != null ? WAR : c.allMembers() ? ALL : PICKED;
        }
        return mode == WAR && warStart == null ? PICKED : mode;
    }

    private static String modeLabel(com.familyx.mercbot.request.Choices.TargetMode m) {
        return switch (m) {
            case WAR_SWITCH -> "Selected Members Pre-War, All Members After Start";
            case ALL -> "All Members";
            case PICKED -> "Selected Only";
        };
    }

    /** Who to target: a single dropdown, then Save (All Members) or Next: pick members. */
    private Screen memberModeScreen(Contract c, long user, String notice) {
        Instant warStart = warStartFor(c);
        var mode = modeFor(c, user, warStart);
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "mmode", c.id()));
        if (warStart != null) {
            menu.addOption(modeLabel(WAR), WAR.name(), "Only who you pick until the war starts, then every member",
                    Emoji.fromUnicode("⚔️"));
        }
        menu.addOption(modeLabel(ALL), ALL.name(), "Every member, the whole time", Emoji.fromUnicode("👥"));
        menu.addOption(modeLabel(PICKED), PICKED.name(), "Only who you pick, the whole time", Emoji.fromUnicode("☑️"));
        menu.setDefaultValues(mode.name());
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CHOOSE MEMBERS · " + c.ref())
                .setTitle("👥  Who should the mercs hit?")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + (warStart == null ? "" : "Your war starts **" + SHOW.format(warStart) + " TCT**.\n")
                        + "Now: **" + modeLabel(c.allMembersAt() != null ? WAR : c.allMembers() ? ALL : PICKED)
                        + "**. Price and discount stay the same." + Panels.GAP);
        Button next = mode == ALL
                ? Button.success(CustomId.of("cp", "msave", c.id()), "Save").withEmoji(Emoji.fromUnicode("✅"))
                : Button.success(CustomId.of("cp", "mnext", c.id()), "Next: pick members").withEmoji(Emoji.fromUnicode("➡️"));
        return Screen.of(eb.build(), ActionRow.of(menu.build()),
                ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close").withEmoji(Emoji.fromUnicode("✖️")),
                        next));
    }

    /** Pick members: up to four A–Z lists of 25, current targets ticked. */
    private Screen membersScreen(Contract c, long user, String notice) {
        List<TargetRepository.Member> all = pickable(c, user);
        java.util.Set<Long> chosen = picks.getOrDefault(pickKey(c, user), chosenNow(c));
        Instant warStart = warStartFor(c);
        var mode = modeFor(c, user, warStart);
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CHOOSE MEMBERS · " + c.ref())
                .setTitle("☑️  Pick members · " + faction(c))
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + (mode == WAR ? "Tick who to hit before the war. From " + SHOW.format(warStart)
                        + " TCT every member is a target." : "Tick who to hit.") + Panels.GAP)
                .addField("Picked", "**" + chosen.size() + "** of " + all.size(), false);
        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < MAX_LISTS && i * LIST_SIZE < all.size(); i++) {
            List<TargetRepository.Member> chunk = all.subList(i * LIST_SIZE, Math.min(all.size(), (i + 1) * LIST_SIZE));
            StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "mpick", c.id(), i))
                    .setPlaceholder(letters(chunk) + " (" + chunk.size() + ")")
                    .setRequiredRange(0, chunk.size());
            List<String> ticked = new ArrayList<>();
            for (TargetRepository.Member m : chunk) {
                menu.addOption(m.name() == null ? "Player " + m.tornId() : m.name(), Long.toString(m.tornId()),
                        "[" + m.tornId() + "]" + (m.level() == null ? "" : " · Level " + m.level()));
                if (chosen.contains(m.tornId())) {
                    ticked.add(Long.toString(m.tornId()));
                }
            }
            menu.setDefaultValues(ticked);
            rows.add(ActionRow.of(menu.build()));
        }
        Button save = Button.success(CustomId.of("cp", "msave", c.id()), "Save").withEmoji(Emoji.fromUnicode("✅"));
        rows.add(ActionRow.of(Button.secondary(CustomId.of("cp", "mback", c.id()), "Back").withEmoji(Emoji.fromUnicode("⬅️")),
                chosen.isEmpty() ? save.asDisabled() : save));
        return new Screen(eb.build(), rows);
    }

    /**
     * Who can be picked: everyone already on the contract (targets and excluded members), plus anyone
     * in the faction now who isn't, such as members not picked when a "Selected Only" contract was
     * placed (only the picked ones were saved) or members who joined since. Sorted by name.
     */
    private List<TargetRepository.Member> pickable(Contract c, long user) {
        return pickable(targets.members(c.id()), roster(c, user));
    }

    /** The saved members, then the faction's other current members unticked, by name (at most 100). */
    public static List<TargetRepository.Member> pickable(List<TargetRepository.Member> stored,
                                                         List<TargetRepository.Member> roster) {
        java.util.Set<Long> known = new java.util.HashSet<>();
        stored.forEach(m -> known.add(m.tornId()));
        List<TargetRepository.Member> all = new ArrayList<>(stored);
        for (TargetRepository.Member m : roster) {
            if (known.add(m.tornId())) {
                all.add(m);
            }
        }
        all.sort(java.util.Comparator.comparing((TargetRepository.Member m) -> m.name() == null ? "" : m.name().toLowerCase())
                .thenComparingLong(TargetRepository.Member::tornId));
        return all.size() > MAX_LISTS * LIST_SIZE ? all.subList(0, MAX_LISTS * LIST_SIZE) : all;
    }

    /**
     * Saves a pick: members picked from the faction who aren't on the contract yet are added as
     * targets, then the contract is narrowed to exactly the picked members.
     */
    public void choose(Contract c, java.util.Collection<Long> chosen, List<TargetRepository.Member> roster) {
        java.util.Set<Long> saved = new java.util.HashSet<>();
        targets.members(c.id()).forEach(m -> saved.add(m.tornId()));
        for (TargetRepository.Member m : roster) {
            if (chosen.contains(m.tornId()) && !saved.contains(m.tornId())) {
                targets.addMember(c.id(), m.tornId(), m.name(), m.level(), c.targetFactionId(),
                        c.mode() == com.familyx.mercbot.request.Choices.Mode.HITS ? c.hitsPerTarget() : null);
            }
        }
        targets.chooseMembers(c.id(), chosen);
    }

    /** The target faction's current members (not saved on the contract), read once per visit. */
    private List<TargetRepository.Member> roster(Contract c, long user) {
        if (c.targetFactionId() == null) {
            return List.of();
        }
        return rosters.computeIfAbsent(pickKey(c, user), k -> {
            try {
                return lookups.faction(c.targetFactionId()).members().stream()
                        .map(p -> new TargetRepository.Member(0, p.id(), p.name(), p.level(), false)).toList();
            } catch (Exception e) {
                log.info("Couldn't read {}'s members for {}: {}", c.targetFactionId(), c.ref(), e.getMessage());
                return List.of(); // the saved members can still be picked
            }
        });
    }

    private static String letters(List<TargetRepository.Member> chunk) {
        String first = letter(chunk.getFirst().name());
        String last = letter(chunk.getLast().name());
        return first.equals(last) ? first : first + "–" + last;
    }

    private static String letter(String name) {
        return name != null && !name.isEmpty() && Character.isLetter(name.charAt(0))
                ? name.substring(0, 1).toUpperCase() : "#";
    }

    private void saveMembers(ButtonInteractionEvent event, Contract c) {
        long user = event.getUser().getIdLong();
        String key = pickKey(c, user);
        Instant warStart = warStartFor(c);
        var mode = modeFor(c, user, warStart);
        int before = targets.members(c.id()).stream().filter(TargetRepository.Member::chosen).toList().size();
        String was = c.allMembers() ? "all " + before : before + " chosen";
        if (mode == ALL) {
            targets.allMembersAgain(c.id());
            contracts.clearAllMembersAt(c.id());
            picks.remove(key);
            modes.remove(key);
            memberNote(c, user, "now targets every member of " + faction(c));
            changed(c.id());
            closing(event, "👥 **" + c.ref() + "** targets every member of " + faction(c) + ".");
            return;
        }
        java.util.Set<Long> chosen = picks.getOrDefault(key, chosenNow(c));
        if (chosen.isEmpty()) {
            membersScreen(c, user, "❌ Pick at least one member.").show(event);
            return;
        }
        choose(c, chosen, rosters.getOrDefault(key, List.of()));
        rosters.remove(key);
        if (mode == WAR) {
            contracts.setAllMembersAt(c.id(), warStart);
        } else {
            contracts.clearAllMembersAt(c.id());
        }
        picks.remove(key);
        modes.remove(key);
        String what = chosen.size() + " picked member" + (chosen.size() == 1 ? "" : "s") + " of " + faction(c)
                + (mode == WAR ? ", then every member from " + SHOW.format(warStart) + " TCT" : "");
        memberNote(c, user, "now targets " + what + " (was " + was + ")");
        changed(c.id());
        closing(event, "👥 **" + c.ref() + "** now targets " + what + ".\n-# Price and discount unchanged.");
    }

    private java.util.Set<Long> chosenNow(Contract c) {
        java.util.Set<Long> out = new java.util.HashSet<>();
        targets.members(c.id()).stream().filter(TargetRepository.Member::chosen).forEach(m -> out.add(m.tornId()));
        return out;
    }

    private static String pickKey(Contract c, long user) {
        return c.id() + ":" + user;
    }

    private static String faction(Contract c) {
        return c.targetFactionName() == null ? "the faction" : c.targetFactionName();
    }

    private void memberNote(Contract c, long by, String what) {
        threads.note(c, "MEMBERS_CHOSEN", new EmbedBuilder().setColor(Panels.PRIVATE)
                .setAuthor("CONTRACT " + c.ref())
                .setDescription("👥 " + c.ref() + " " + what + ", by " + byName(c, by) + ".").build(), java.time.Duration.ofDays(1));
        audit.log(by, "CONTRACT_MEMBERS", "contract:" + c.id(), null, null, "**" + c.ref() + "** " + what);
    }

    /** Someone Hit specific user can pick: a hidden target (why) or a member who wasn't picked. */
    private record OverrideChoice(long rowId, long tornId, String name, Integer level, String why) { }

    /**
     * Who Hit specific user offers: only people off the board because of the conditions, then faction
     * members who weren't picked (on the contract for that one hit only). Nobody on the board, nobody
     * with a hit already waiting. The war panel script offers the same.
     */
    private List<OverrideChoice> overrideChoices(Contract c) {
        java.time.Instant now = java.time.Instant.now();
        List<OverrideChoice> out = new ArrayList<>();
        java.util.Set<Long> onContract = new java.util.HashSet<>();
        for (BoardTarget t : targets.forContract(c.id())) {
            onContract.add(t.tornId());
            var v = com.familyx.mercbot.board.BoardRules.verdict(t, now);
            if (!t.hasOverride() && v.hiddenByConditions()) {
                out.add(new OverrideChoice(t.id(), t.tornId(), nameOf(t), t.level(), hiddenWhy(v)));
            }
        }
        if (c.factionTarget()) {
            for (var m : targets.members(c.id())) {
                if (!m.chosen() && !onContract.contains(m.tornId())) {
                    out.add(new OverrideChoice(m.rowId(), m.tornId(), m.name() == null ? "Player " + m.tornId() : m.name(),
                            m.level(), "not picked"));
                }
            }
        }
        return out;
    }

    private static String hiddenWhy(com.familyx.mercbot.board.BoardRules.Verdict v) {
        return switch (v.name()) {
            case "HIDDEN_REVIVABLE" -> "revivable";
            case "HIDDEN_ONLINE" -> "not away long enough";
            case "HIDDEN_OFFLINE" -> "not online";
            case "HIDDEN_EARLY_DISCHARGE" -> "early discharge";
            case "HIDDEN_TRAVELLING" -> "abroad";
            default -> "hidden by your conditions";
        };
    }

    /** The target for a picked row; a member who wasn't picked is put on the contract for this one hit. */
    private Optional<BoardTarget> pickedTarget(Contract c, long rowId) {
        Optional<BoardTarget> t = targets.forContract(c.id()).stream().filter(x -> x.id() == rowId).findFirst();
        if (t.isEmpty() && targets.activateOneOff(c.id(), rowId)) {
            t = targets.forContract(c.id()).stream().filter(x -> x.id() == rowId).findFirst();
        }
        return t;
    }

    private Screen overrideScreen(Contract c, String notice) {
        List<OverrideChoice> list = overrideChoices(c);
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · HIT SPECIFIC MEMBER")
                .setTitle("🎯  Allow one hit on…")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "This overrides your set conditions for one hit. Listed: people your conditions hide, then "
                        + "members you didn't pick (they're on the contract for that one hit only). A status override is "
                        + "billed at the contract's normal rate. A revivable override follows the revivable rules: on Gold, "
                        + "no Stricken and billed at the Silver rate." + Panels.GAP);
        List<ActionRow> rows = new ArrayList<>();
        if (list.size() > LIST_SIZE * MAX_LISTS) {
            eb.addField("\u200B", "-# Too many to list them all; the first " + LIST_SIZE * MAX_LISTS + " are shown.", false);
        }
        for (int i = 0; i < MAX_LISTS && i * LIST_SIZE < list.size(); i++) {
            List<OverrideChoice> chunk = list.subList(i * LIST_SIZE, Math.min(list.size(), (i + 1) * LIST_SIZE));
            StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "pick", c.id(), i))
                    .setPlaceholder(chunk.getFirst().name().substring(0, 1).toUpperCase() + "–"
                            + chunk.getLast().name().substring(0, 1).toUpperCase() + " (" + chunk.size() + ")");
            for (OverrideChoice t : chunk) {
                menu.addOption(t.name(), Long.toString(t.rowId()),
                        "[" + t.tornId() + "]" + (t.level() == null ? "" : " · Level " + t.level()) + " · " + t.why());
            }
            rows.add(ActionRow.of(menu.build()));
        }
        if (rows.isEmpty()) {
            return Screen.of(eb.setDescription((notice == null ? "" : notice + "\n\n")
                            + "Nobody is off the board right now: everyone on the contract is on it or has a hit waiting.").build(),
                    ActionRow.of(Button.secondary(CustomId.of("cp", "overtype", c.id()), "Enter ID, name or link…")
                                    .withEmoji(Emoji.fromUnicode("⌨️")),
                            Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
        }
        rows.add(ActionRow.of(Button.secondary(CustomId.of("cp", "overtype", c.id()), "Enter ID, name or link…")
                .withEmoji(Emoji.fromUnicode("⌨️"))));
        return new Screen(eb.build(), rows);
    }

    private static final java.util.regex.Pattern XID = java.util.regex.Pattern.compile("(?i)XID=(\\d{1,10})");

    private static String nameOf(BoardTarget t) {
        return t.name() == null ? "Player " + t.tornId() : t.name();
    }

    /**
     * The contract target typed in as a player ID, a profile link or a name (exact, then a single
     * partial match); otherwise a message saying why not.
     */
    public static Object findTarget(String text, List<BoardTarget> list) {
        String q = text == null ? "" : text.strip();
        if (q.isEmpty()) {
            return "Enter a player ID, name or profile link.";
        }
        java.util.regex.Matcher link = XID.matcher(q);
        Long id = link.find() ? Long.valueOf(link.group(1)) : q.matches("\\[?\\d{1,10}]?") ? Long.valueOf(q.replaceAll("\\D", "")) : null;
        if (id != null) {
            long want = id;
            return list.stream().filter(t -> t.tornId() == want).<Object>map(t -> t)
                    .findFirst().orElse("Player [" + want + "] isn't a target on this contract.");
        }
        List<BoardTarget> exact = list.stream().filter(t -> t.name() != null && t.name().equalsIgnoreCase(q)).toList();
        if (exact.size() == 1) {
            return exact.getFirst();
        }
        String lower = q.toLowerCase(java.util.Locale.ROOT);
        List<BoardTarget> partial = list.stream()
                .filter(t -> t.name() != null && t.name().toLowerCase(java.util.Locale.ROOT).contains(lower)).toList();
        if (partial.size() == 1) {
            return partial.getFirst();
        }
        if (partial.isEmpty()) {
            return "Nobody called \"" + q + "\" is a target on this contract.";
        }
        return "\"" + q + "\" matches " + partial.size() + " targets ("
                + partial.stream().limit(5).map(ControlPanelHandler::nameOf).collect(java.util.stream.Collectors.joining(", "))
                + (partial.size() > 5 ? ", …" : "") + "). Use their ID or full name.";
    }

    private static final java.time.format.DateTimeFormatter HIT_TIME =
            java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(java.time.ZoneOffset.UTC);

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.contract.TierSwitch tierSwitch;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.tier.TierRepository tiers;

    /** The Stricken (Gold) tier a one-off hit could be on, when the contract is below it. */
    private Optional<com.familyx.mercbot.tier.TierRepository.Tier> strickenTierFor(Contract c) {
        var own = tiers.find(c.tierId()).orElse(null);
        if (own == null || own.requiresStricken() || c.mercMe()) {
            return Optional.empty();
        }
        return tiers.findActive().stream().filter(com.familyx.mercbot.tier.TierRepository.Tier::requiresStricken)
                .filter(com.familyx.mercbot.tier.TierRepository.Tier::offered).findFirst();
    }

    /** Standard hit at the contract's tier, or a Stricken hit at Gold, after picking who. */
    private Screen overrideKindScreen(Contract c, BoardTarget t, com.familyx.mercbot.tier.TierRepository.Tier gold) {
        String own = tiers.find(c.tierId()).map(com.familyx.mercbot.tier.TierRepository.Tier::name).orElse("this tier");
        long standard = com.familyx.mercbot.request.Pricing.discounted(c.unitPrice(), c.discountPct());
        long stricken = tierSwitch.option(c, gold).perHit();
        return Screen.of(new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · HIT SPECIFIC USER")
                        .setTitle("🎯  What kind of hit on " + nameOf(t) + "?")
                        .setDescription("**Standard hit**: on the " + own + " board, billed at " + own + " ($"
                                + String.format("%,d", standard) + ").\n**Stricken hit**: on the " + gold.name()
                                + " board only, for " + gold.name() + " mercs with Stricken, billed at " + gold.name() + " ($"
                                + String.format("%,d", stricken) + "). If it's made without Stricken it's billed at " + own
                                + " instead.")
                        .build(),
                ActionRow.of(Button.primary(CustomId.of("cp", "ovkind", c.id(), t.id(), "std"), "Standard hit (" + own + ")"),
                        Button.primary(CustomId.of("cp", "ovkind", c.id(), t.id(), gold.id()),
                                "Stricken hit (" + gold.name() + ")").withEmoji(Emoji.fromUnicode("⚡")),
                        Button.secondary(CustomId.of("cp", "close", c.id()), "Cancel")));
    }

    /** Adds the one-off hit and says so; {@code tierId} set for a Stricken (Gold) hit. */
    private net.dv8tion.jda.api.entities.MessageEmbed overrideAdded(Contract c, BoardTarget t, Integer tierId) {
        boolean revivableBlock = !c.conditions().allowRevivable() && Boolean.TRUE.equals(t.revivable());
        targets.addOverride(t.id(), revivableBlock ? "REVIVABLE" : "STATUS", tierId);
        changed(c.id());
        String gold = tierId == null ? null : tiers.find(tierId).map(com.familyx.mercbot.tier.TierRepository.Tier::name).orElse("Gold");
        return new EmbedBuilder().setColor(Panels.GOOD)
                .setTitle("🎯  One " + (gold == null ? "" : "Stricken ") + "hit allowed on " + nameOf(t))
                .setDescription("They show on the " + (gold == null ? "" : gold + " ") + "board, flagged \"📌 Requester "
                        + "Override (1 hit)\", as soon as they can be hit." + (gold == null ? "" : " Billed at " + gold
                        + " when it's made with Stricken.") + " If nobody hits them within "
                        + botSettings.overrideExpiryHours() + " h, the override is removed and this thread is told.")
                .build();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.contract.AttackSwitch attackSwitch;

    /** Only two attack types, so it asks straight away whether to change to the other one. */
    private Screen attackScreen(Contract c) {
        if (!com.familyx.mercbot.contract.AttackSwitch.canSwitch(c)) {
            return Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref())
                            .setTitle("The attack type can't be changed on this contract now").build(),
                    ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
        }
        Attack to = com.familyx.mercbot.contract.AttackSwitch.other(c);
        return Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref() + " · CHANGE ATTACK TYPE")
                        .setTitle("🗡️  Change to " + to.label + "?")
                        .setDescription("From **" + c.attack().label + "** to **" + to.label + "**, for attacks started from "
                                + "now on. Hits already made still count, and the price stays the same.\n\n"
                                + "The contract's mercs are tagged in the thread, and anyone holding a claim gets a DM.")
                        .build(),
                ActionRow.of(Button.primary(CustomId.of("cp", "attackyes", c.id(), to.name()), "Change to " + to.label),
                        Button.secondary(CustomId.of("cp", "close", c.id()), "Keep " + c.attack().label)));
    }

    private Screen tierScreen(Contract c, String notice) {
        var options = tierSwitch.options(c);
        String from = tiers.find(c.tierId()).map(com.familyx.mercbot.tier.TierRepository.Tier::name).orElse("its tier");
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · CHANGE TIER")
                .setTitle("🔀  Change tier")
                .setDescription((notice == null ? "" : notice + "\n\n") + "Now **" + from + "**. "
                        + (options.isEmpty() ? "No other tier is available right now."
                        : "Pick the new tier. Hits already made stay at " + from + "; hits from then on are billed at the "
                        + "new tier's current price.") + Panels.GAP);
        if (options.isEmpty()) {
            return Screen.of(eb.build(), ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
        }
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "tierpick", c.id())).setPlaceholder("Move to…");
        for (var o : options) {
            menu.addOption(o.tier().name(), Integer.toString(o.tier().id()), "$" + String.format("%,d", o.perHit())
                    + " per hit from now on", Emoji.fromUnicode(Panels.tierIcon(o.tier())));
        }
        return new Screen(eb.build(), List.of(ActionRow.of(menu.build())));
    }

    private boolean manager(net.dv8tion.jda.api.entities.Member member) {
        return access.allows(com.familyx.mercbot.discord.Access.Level.MERC_MANAGER, member);
    }

    private static String hitLabel(com.familyx.mercbot.hit.RejectedHits.Accepted h) {
        String target = h.targetName() == null ? "Player " + h.targetTornId() : h.targetName();
        return target + " by " + (h.mercName() == null ? "unknown" : h.mercName())
                + (h.tier() == null ? "" : " · " + h.tier()) + " · $" + String.format("%,d", h.amount());
    }

    /** Step one of taking back a hit: whose hit. */
    private Screen rejectHitScreen(Contract c, String notice) {
        var mercs = rejectedHits.mercsWithAccepted(c.id());
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · REJECT A HIT")
                .setTitle("🚫  Take back an accepted hit")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + (mercs.isEmpty() ? "There are no accepted hits that can be taken back. Hits already on an "
                        + "invoice can't be." : "Whose hit? Hits already on an invoice aren't counted here.") + Panels.GAP);
        if (mercs.isEmpty()) {
            return Screen.of(eb.build(), ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
        }
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "rejmerc", c.id()))
                .setPlaceholder("Pick the merc…");
        for (var m : mercs) {
            menu.addOption(cut(m.name(), 100), Long.toString(m.mercId()),
                    m.hits() + (m.hits() == 1 ? " hit" : " hits") + " that can be taken back", Emoji.fromUnicode("🗡️"));
        }
        return new Screen(eb.build(), List.of(ActionRow.of(menu.build())));
    }

    /** Step two: that merc's hits. */
    private Screen rejectMercHitsScreen(Contract c, long mercId, String notice) {
        var list = rejectedHits.listAccepted(c.id(), mercId);
        if (list.isEmpty()) {
            return rejectHitScreen(c, notice == null ? "That merc has no hits that can be taken back now." : notice);
        }
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · REJECT A HIT")
                .setTitle("🚫  " + (list.getFirst().mercName() == null ? "Their" : list.getFirst().mercName() + "'s")
                        + " accepted hits")
                .setDescription((notice == null ? "" : notice + "\n\n") + "Pick the hit that shouldn't count. The "
                        + com.familyx.mercbot.hit.RejectedHits.LIMIT + " most recent are listed." + Panels.GAP);
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "rejhit", c.id()))
                .setPlaceholder("Reject the hit on…");
        for (var h : list) {
            menu.addOption(cut(hitLabel(h), 100), Long.toString(h.hitId()), HIT_TIME.format(h.started()) + " TCT");
        }
        return new Screen(eb.build(), List.of(ActionRow.of(menu.build()),
                ActionRow.of(Button.secondary(CustomId.of("cp", "rejback", c.id()), "Another merc")
                        .withEmoji(Emoji.fromUnicode("⬅️")))));
    }

    private Screen acceptHitScreen(Contract c, String notice) {
        var list = rejectedHits.list(c.id());
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · ACCEPT A HIT")
                .setTitle("✅  Count a rejected hit")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Pick a hit the bot turned down. It's billed as it would have been (tier, price, faction "
                        + "cut) and paid to the merc who made it. The " + com.familyx.mercbot.hit.RejectedHits.LIMIT + " most recent are listed."
                        + Panels.GAP);
        if (list.isEmpty()) {
            return Screen.of(eb.setDescription((notice == null ? "" : notice + "\n\n")
                            + "There are no rejected hits to accept.").build(),
                    ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
        }
        StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "acchit", c.id()))
                .setPlaceholder("Accept the hit on…");
        for (var h : list) {
            String target = h.targetName() == null ? "Player " + h.targetTornId() : h.targetName();
            String merc = h.mercName() == null ? (h.mercId() == null ? "unknown" : "[" + h.mercId() + "]") : h.mercName();
            menu.addOption(cut(target + " by " + merc, 100), Long.toString(h.hitId()),
                    cut(HIT_TIME.format(h.started()) + " TCT" + (h.reason() == null ? "" : " · " + h.reason()), 100));
        }
        return new Screen(eb.build(), List.of(ActionRow.of(menu.build())));
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private Screen unoverrideScreen(Contract c, String notice) {
        List<BoardTarget> list = targets.forContract(c.id()).stream().filter(BoardTarget::hasOverride)
                .sorted(java.util.Comparator.comparing((BoardTarget t) -> t.name() == null ? "" : t.name(),
                        String.CASE_INSENSITIVE_ORDER)).toList();
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · REMOVE OVERRIDE")
                .setTitle("📌  Take back a one-off hit")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Pick a member whose override hasn't been used. They go back to the contract's normal "
                        + "conditions." + Panels.GAP);
        if (list.isEmpty()) {
            return Screen.of(eb.setDescription((notice == null ? "" : notice + "\n\n")
                            + "Nobody has an unused override right now.").build(),
                    ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
        }
        List<ActionRow> rows = new ArrayList<>();
        for (int i = 0; i < MAX_LISTS && i * LIST_SIZE < list.size(); i++) {
            List<BoardTarget> chunk = list.subList(i * LIST_SIZE, Math.min(list.size(), (i + 1) * LIST_SIZE));
            StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "unpick", c.id(), i))
                    .setPlaceholder(list.size() <= LIST_SIZE ? "Remove the override on…"
                            : initial(chunk.getFirst()) + "–" + initial(chunk.getLast()) + " (" + chunk.size() + ")");
            for (BoardTarget t : chunk) {
                menu.addOption(t.name() == null ? "Player " + t.tornId() : t.name(), Long.toString(t.id()),
                        "[" + t.tornId() + "]" + (t.level() == null ? "" : " · Level " + t.level()));
            }
            rows.add(ActionRow.of(menu.build()));
        }
        return new Screen(eb.build(), rows);
    }

    // ------------------------------------------------------------------ war panel userscript
    //
    // The same actions as the panel's buttons and menus, for the Torn war page script. {@code user} is
    // the Discord account of the requester or delegate (found from their Torn ID), so feed lines,
    // thread notes and audit read exactly as if they'd used the panel in Discord. Messages starting
    // with ❌ are refusals; nothing was changed.

    public String webPause(Contract c, long user, boolean pause) {
        if (pause) {
            stops.beforeStop(c.id());
        }
        if (!(pause ? contracts.setStatus(c.id(), List.of("ACTIVE"), "PAUSED")
                : contracts.setStatus(c.id(), List.of("PAUSED"), "ACTIVE"))) {
            return pause ? "❌ Only a live contract can be paused." : "❌ Only a paused contract can be resumed.";
        }
        String live = "";
        if (pause) {
            live = stops.afterStop(c, false, by(c, user));
        } else {
            stops.resumed(c.id());
        }
        feed.contract(c, pause ? "⏸️" : "▶️", (pause ? "paused by " : "resumed by ") + by(c, user),
                (pause ? "off the boards until resumed" : "back on the boards") + (live.isEmpty() ? "" : " · " + live));
        noteChange(c, user, pause ? "paused it" : "resumed it");
        changed(c.id());
        return pause ? "⏸️ " + c.ref() + " is paused." + (live.isEmpty() ? "" : " " + capitalise(live) + ".")
                : "▶️ " + c.ref() + " is back on the boards.";
    }

    private static String capitalise(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    public String webEnd(Contract c, long user) {
        stops.beforeStop(c.id());
        if (!contracts.setStatus(c.id(), List.of("ACTIVE", "PAUSED"), "ENDED")) {
            return "❌ That contract isn't running any more.";
        }
        String live = stops.afterStop(c, true, by(c, user));
        feed.contract(c, "⏹️", "ended early by " + by(c, user), feed.hitsLanded(c) + (live.isEmpty() ? "" : " · " + live));
        noteChange(c, user, "ended it");
        invoices.getObject().contractEnded(c);
        changed(c.id());
        return "⏹️ " + c.ref() + " has ended. No more hits will count"
                + (live.isEmpty() ? "." : ", except from mercs who had already claimed a target (" + live + ").");
    }

    public String webCancel(Contract c, long user) {
        boolean wasPending = "PENDING_APPROVAL".equals(c.status());
        if (contracts.cancelIfNoAcceptedHits(c.id(), List.of("PENDING_APPROVAL", "ACTIVE", "PAUSED"))) {
            if (wasPending) {
                removeApprovalCard(c);
            } else {
                feed.contract(c, "✖️", "cancelled by " + by(c, user), "nothing billed");
                noteChange(c, user, "cancelled it");
            }
            changed(c.id());
            return "✖️ " + c.ref() + " is cancelled. Nothing is billed.";
        }
        return contracts.hitStats(c.id()).accepted() > 0
                ? "❌ A hit has already been accepted, so this contract can't be cancelled. Use End now."
                : "❌ That contract can't be cancelled now.";
    }

    /** What the conditions modal shows: the contract's settings now. */
    public record WebConditions(String status, int awayMinutes, boolean revivable, Boolean early, boolean abroad,
                                Integer hits, String end) { }

    public WebConditions webConditions(Contract c) {
        Conditions k = c.conditions();
        return new WebConditions(k.status().name(), k.status() == Status.AWAY ? k.awayMinutes() : Conditions.DEFAULT_AWAY_MINUTES,
                k.allowRevivable(), c.attack() == Attack.HOSPITALIZE ? k.allowEarlyDischarge() : null, k.allowOverseas(),
                c.mode() == Mode.HITS ? (c.hitsPerTarget() == null ? 1 : c.hitsPerTarget()) : null,
                c.mode() == Mode.HITS || c.endsAt() == null ? null : INPUT.format(c.endsAt().atOffset(ZoneOffset.UTC)));
    }

    /** The end time alone, from the script's ending-soon warning; blank for no end. */
    public String webChangeEnd(Contract c, long user, String text) {
        if (c.mode() == Mode.HITS) {
            return "❌ This contract ends when its hits are done, not at a time.";
        }
        Instant end = null;
        if (!text.isBlank() && !"none".equalsIgnoreCase(text)) {
            try {
                end = LocalDateTime.parse(text, INPUT).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException e) {
                return "❌ Times should look like 12/12/2026 18:00 (TCT).";
            }
            if (!end.isAfter(Instant.now())) {
                return "❌ The end has to be in the future. Use End now to stop it straight away.";
            }
        }
        contracts.updateEnd(c.id(), end);
        noteChange(c, user, "changed the conditions");
        changed(c.id());
        return "✅ " + c.ref() + (end == null ? " has no end time now." : " now ends " + SHOW.format(end) + " TCT.");
    }

    /** Saves the conditions modal: everything checked first, then saved together. */
    public String webSaveConditions(Contract c, WebConditions in) {
        Status s;
        try {
            s = Status.valueOf(in.status());
        } catch (Exception e) {
            return "❌ Pick a status.";
        }
        if (s == Status.AWAY && (in.awayMinutes() < 1 || in.awayMinutes() > 1440)) {
            return "❌ Enter a whole number of minutes from 1 to 1440.";
        }
        boolean hitsMode = c.mode() == Mode.HITS;
        if (hitsMode && (in.hits() == null || in.hits() < 1 || in.hits() > 100)) {
            return "❌ Hits should be a number from 1 to 100.";
        }
        Instant end = null;
        if (!hitsMode && in.end() != null && !in.end().isBlank() && !"none".equalsIgnoreCase(in.end().trim())) {
            try {
                end = LocalDateTime.parse(in.end().trim(), INPUT).toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException e) {
                return "❌ Times should look like 12/12/2026 18:00 (TCT).";
            }
            if (!end.isAfter(Instant.now())) {
                return "❌ The end has to be in the future. Use End now to stop it straight away.";
            }
        }
        Conditions k = c.conditions().withStatus(s, s == Status.AWAY ? in.awayMinutes() : Conditions.DEFAULT_AWAY_MINUTES)
                .withRevivable(in.revivable()).withOverseas(in.abroad());
        if (c.attack() == Attack.HOSPITALIZE && in.early() != null) {
            k = k.withEarlyDischarge(in.early());
        }
        contracts.updateConditions(c.id(), k);
        if (hitsMode) {
            contracts.updateHits(c.id(), in.hits());
        } else {
            contracts.updateEnd(c.id(), end);
        }
        return "✅ Saved.";
    }

    /** As {@link #webSaveConditions}, noting the change like the panel does. */
    public String webSaveConditions(Contract c, long user, WebConditions in) {
        String out = webSaveConditions(c, in);
        if (out.startsWith("✅")) {
            noteChange(c, user, "changed the conditions");
            changed(c.id());
        }
        return out;
    }

    public record WebTier(int id, String name, long perHit) { }

    public List<WebTier> webTiers(Contract c) {
        return tierSwitch.options(c).stream().map(o -> new WebTier(o.tier().id(), o.tier().name(), o.perHit())).toList();
    }

    public String webTier(Contract c, long user, int tierId) {
        if (!com.familyx.mercbot.contract.TierSwitch.canSwitch(c) || webTiers(c).stream().noneMatch(t -> t.id() == tierId)) {
            return "❌ That tier isn't available.";
        }
        var out = tierSwitch.switchTo(c.id(), tierId, user, by(c, user));
        if (!out.ok()) {
            return "❌ " + out.message();
        }
        noteChange(c, user, "changed the tier: " + out.message());
        changed(c.id());
        return "🔀 " + out.message();
    }

    /** Changes the attack type to the one the script showed (so a change made meanwhile isn't flipped back). */
    public String webAttack(Contract c, long user, String to) {
        Attack a;
        try {
            a = Attack.valueOf(to);
        } catch (IllegalArgumentException e) {
            return "❌ Pick Hospitalize or Mug.";
        }
        var out = attackSwitch.switchTo(c.id(), a, user, byName(c, user));
        if (!out.ok()) {
            return "❌ " + out.message();
        }
        changed(c.id());
        return com.familyx.mercbot.contract.AttackSwitch.icon(a) + " " + out.message().replace("**", "");
    }

    /** Choose members: the modes on offer, the current one, and who can be ticked. */
    public record WebMember(long tornId, String name, Integer level, boolean chosen) { }
    public record WebMembers(List<String> modes, String mode, String warStart, List<WebMember> members) { }

    public WebMembers webMembers(Contract c, long user) {
        String key = pickKey(c, user);
        rosters.remove(key); // read the faction afresh, as Next: pick members does
        modes.remove(key);
        picks.remove(key);
        Instant warStart = warStartFor(c);
        List<String> on = new ArrayList<>();
        if (warStart != null) {
            on.add(WAR.name());
        }
        on.add(ALL.name());
        on.add(PICKED.name());
        java.util.Set<Long> chosen = chosenNow(c);
        List<WebMember> list = pickable(c, user).stream()
                .map(m -> new WebMember(m.tornId(), m.name(), m.level(), chosen.contains(m.tornId()))).toList();
        return new WebMembers(on, modeFor(c, user, warStart).name(),
                warStart == null ? null : SHOW.format(warStart) + " TCT", list);
    }

    public String webSaveMembers(Contract c, long user, String modeName, java.util.Collection<Long> picked) {
        com.familyx.mercbot.request.Choices.TargetMode mode;
        try {
            mode = com.familyx.mercbot.request.Choices.TargetMode.valueOf(modeName);
        } catch (Exception e) {
            return "❌ Pick who to target.";
        }
        if (!c.factionTarget()) {
            return "❌ Only faction contracts have members to choose.";
        }
        Instant warStart = warStartFor(c);
        if (mode == WAR && warStart == null) {
            return "❌ There's no war coming for that option.";
        }
        String key = pickKey(c, user);
        int before = targets.members(c.id()).stream().filter(TargetRepository.Member::chosen).toList().size();
        String was = c.allMembers() ? "all " + before : before + " chosen";
        if (mode == ALL) {
            targets.allMembersAgain(c.id());
            contracts.clearAllMembersAt(c.id());
            memberNote(c, user, "now targets every member of " + faction(c));
            changed(c.id());
            return "👥 " + c.ref() + " targets every member of " + faction(c) + ".";
        }
        java.util.Set<Long> chosen = new java.util.HashSet<>(picked == null ? List.of() : picked);
        java.util.Set<Long> allowed = new java.util.HashSet<>();
        pickable(c, user).forEach(m -> allowed.add(m.tornId())); // loads the roster if it isn't loaded
        chosen.retainAll(allowed);
        if (chosen.isEmpty()) {
            return "❌ Pick at least one member.";
        }
        choose(c, chosen, rosters.getOrDefault(key, List.of()));
        rosters.remove(key);
        if (mode == WAR) {
            contracts.setAllMembersAt(c.id(), warStart);
        } else {
            contracts.clearAllMembersAt(c.id());
        }
        String what = chosen.size() + " picked member" + (chosen.size() == 1 ? "" : "s") + " of " + faction(c)
                + (mode == WAR ? ", then every member from " + SHOW.format(warStart) + " TCT" : "");
        memberNote(c, user, "now targets " + what + " (was " + was + ")");
        changed(c.id());
        return "👥 " + c.ref() + " now targets " + what + ". Price and discount unchanged.";
    }

    /** Hit specific user: the targets, and the Stricken (Gold) option when the contract is below it. */
    public record WebTarget(long rowId, long tornId, String name, Integer level, boolean hasOverride) { }
    public record WebOverrides(List<WebTarget> targets, String tierName, long perHit, WebTier stricken) { }

    public WebOverrides webOverrides(Contract c) {
        var gold = strickenTierFor(c);
        return new WebOverrides(targets.forContract(c.id()).stream()
                .map(t -> new WebTarget(t.id(), t.tornId(), nameOf(t), t.level(), t.hasOverride())).toList(),
                tiers.find(c.tierId()).map(com.familyx.mercbot.tier.TierRepository.Tier::name).orElse("this tier"),
                com.familyx.mercbot.request.Pricing.discounted(c.unitPrice(), c.discountPct()),
                gold.map(g -> new WebTier(g.id(), g.name(), tierSwitch.option(c, g).perHit())).orElse(null));
    }

    /** Adds a one-off hit on a target row, or on a player typed as an ID, name or link. */
    public String webOverride(Contract c, long user, Long rowId, String who, boolean stricken) {
        if (c.mercMe()) {
            return "❌ Hit Me contracts have no overrides.";
        }
        List<BoardTarget> list = targets.forContract(c.id());
        BoardTarget t;
        if (rowId != null) {
            t = list.stream().filter(x -> x.id() == rowId).findFirst().orElse(null);
            if (t == null) {
                return "❌ That member is no longer a target.";
            }
        } else {
            Object found = findTarget(who, list);
            if (!(found instanceof BoardTarget bt)) {
                return "❌ " + found;
            }
            t = bt;
        }
        if (t.hasOverride()) {
            return "📌 " + nameOf(t) + " already has a one-off hit waiting.";
        }
        Integer tierId = null;
        if (stricken) {
            var gold = strickenTierFor(c);
            if (gold.isEmpty()) {
                return "❌ A Stricken hit isn't available on this contract.";
            }
            tierId = gold.get().id();
        }
        var embed = overrideAdded(c, t, tierId);
        return embed.getTitle().replace("  ", " ");
    }

    /** One hit on a faction member who wasn't picked: on the contract for that hit only. */
    public String webOverrideUnpicked(Contract c, long user, long rowId, boolean stricken) {
        if (!targets.activateOneOff(c.id(), rowId)) {
            return "❌ That member can't be added to this contract.";
        }
        String out = webOverride(c, user, rowId, null, stricken);
        if (out.startsWith("❌")) {
            targets.releaseRow(rowId); // nothing was added: off again
        }
        return out;
    }

    public String webUnoverride(Contract c, long user, long rowId) {
        Optional<BoardTarget> t = targets.forContract(c.id()).stream().filter(x -> x.id() == rowId).findFirst();
        String name = t.map(ControlPanelHandler::nameOf).orElse("that member");
        if (!targets.removeOverride(rowId)) {
            return "❌ " + name + "'s override was already used or removed.";
        }
        noteChange(c, user, "removed the override on " + name);
        changed(c.id());
        return "📌 Override removed: " + name + ". They're back to the contract's normal conditions.";
    }

    /**
     * Merc Me from the war page on a contract protecting the player's own faction: they become a
     * target if they aren't one, with a one-off hit at the contract's tier and rate.
     */
    public String webOverrideSelf(Contract c, long user, long tornId, String name, Integer level, long factionId) {
        Optional<BoardTarget> t = targets.forContract(c.id()).stream().filter(x -> x.tornId() == tornId).findFirst();
        if (t.isEmpty()) {
            // Not on the contract (not picked): on it for this one hit only.
            targets.addOneOffMember(c.id(), tornId, name, level, factionId,
                    c.mode() == Mode.HITS ? c.hitsPerTarget() : null);
            t = targets.forContract(c.id()).stream().filter(x -> x.tornId() == tornId).findFirst();
            if (t.isEmpty()) {
                return "❌ Couldn't add you to " + c.ref() + ".";
            }
        }
        if (t.get().hasOverride()) {
            return "📌 You already have a one-off hit waiting on " + c.ref() + ".";
        }
        overrideAdded(c, t.get(), null);
        targets.markSelfOverride(t.get().id()); // theirs: Undo Hit Me can take it back
        threads.note(c, "MERC_ME", new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                .setDescription("🎯 " + nameOf(t.get()) + " asked to be hit (Merc Me on the war page): one hit allowed.")
                .build(), java.time.Duration.ofDays(1));
        return "🎯 One hit allowed on you on " + c.ref() + ". You show on the board as soon as you can be hit.";
    }

    /** The player takes back their own Hit Me on the faction contract (the war page's Undo Hit Me). */
    public String webUndoSelf(Contract c, BoardTarget t) {
        if (!targets.removeSelfOverride(t.id())) {
            return "Your Hit Me on " + c.ref() + " was already used or taken back.";
        }
        threads.note(c, "MERC_ME", new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                .setDescription("↩️ " + nameOf(t) + " took back their Hit Me: no hit on them now.")
                .build(), java.time.Duration.ofDays(1));
        changed(c.id());
        return "↩️ Your Hit Me on " + c.ref() + " is taken back.";
    }

    /** Delegate control: who can be picked (a Torn lookup per member the first time) and who's ticked. */
    public record WebDelegate(long discordId, long tornId, String name, boolean chosen) { }
    public record WebDelegates(String factionName, List<WebDelegate> people, String invite) { }

    public WebDelegates webDelegates(Contract c, long user) throws Exception {
        Candidates cs = findCandidates(c);
        candidates.put(pickKey(c, user), cs);
        java.util.Set<Long> on = currentDelegates(c);
        return new WebDelegates(cs.factionName(), cs.list().stream()
                .map(x -> new WebDelegate(x.discordId(), x.tornId(), x.name(), on.contains(x.discordId()))).toList(),
                botSettings.discordInvite());
    }

    public String webSaveDelegates(Contract c, long user, java.util.Collection<Long> discordIds) {
        String key = pickKey(c, user);
        Candidates cs = candidates.get(key);
        if (cs == null) {
            return "❌ That list has expired. Open Delegate control again.";
        }
        java.util.Map<Long, Candidate> byDiscord = new java.util.HashMap<>();
        cs.list().forEach(x -> byDiscord.put(x.discordId(), x));
        List<com.familyx.mercbot.contract.DelegateRepository.Delegate> keep = new ArrayList<>();
        for (Long d : discordIds == null ? List.<Long>of() : discordIds) {
            Candidate x = byDiscord.get(d);
            if (x != null) {
                keep.add(new com.familyx.mercbot.contract.DelegateRepository.Delegate(d, x.tornId(), x.name()));
            }
        }
        java.util.Set<Long> before = currentDelegates(c);
        java.util.Set<Long> after = new java.util.HashSet<>();
        keep.forEach(d -> after.add(d.discordId()));
        java.util.Set<Long> added = new java.util.HashSet<>(after);
        added.removeAll(before);
        java.util.Set<Long> removed = new java.util.HashSet<>(before);
        removed.removeAll(after);
        delegates.replace(c.id(), keep, user);
        candidates.remove(key);
        threads.syncMembers(c, added, removed);
        String names = keep.stream().map(d -> d.name() == null ? "Player " + d.tornId() : d.name())
                .collect(java.util.stream.Collectors.joining(", "));
        if (!added.isEmpty() || !removed.isEmpty()) {
            String who = isOwner(c, user) ? "<@" + user + ">" : "<@" + user + "> (" + role(c, user) + ")";
            StringBuilder note = new StringBuilder();
            if (!added.isEmpty()) {
                note.append("🤝 ").append(who).append(" gave control of ").append(c.ref()).append(" to ")
                        .append(added.stream().map(x -> "<@" + x + ">").collect(java.util.stream.Collectors.joining(", ")))
                        .append(".");
            }
            if (!removed.isEmpty()) {
                note.append(note.length() == 0 ? "" : "\n").append("🤝 ").append(who).append(" took control of ")
                        .append(c.ref()).append(" back from ")
                        .append(removed.stream().map(x -> "<@" + x + ">").collect(java.util.stream.Collectors.joining(", ")))
                        .append(".");
            }
            threads.note(c, "DELEGATES", new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                    .setDescription(note.toString()).build(), java.time.Duration.ofDays(1));
            audit.log(user, "CONTRACT_DELEGATES", "contract:" + c.id(), before.toString(), after.toString(),
                    "**" + c.ref() + "** delegates: " + (keep.isEmpty() ? "none" : names));
        }
        return keep.isEmpty() ? "🤝 Nobody else controls " + c.ref() + " now."
                : "🤝 Control of " + c.ref() + " shared with " + names + ".";
    }

    // ------------------------------------------------------------------ helpers

    /** The contract, if the person clicking placed it; otherwise a private refusal. */
    private Optional<Contract> own(GenericComponentInteractionCreateEvent event, CustomId id) {
        long contractId = id.longArg(0);
        Optional<Contract> c = contracts.find(contractId).filter(x -> canUse(x, event.getUser().getIdLong(), event.getMember()));
        if (c.isEmpty()) {
            event.reply("Only the requester and Merc Managers can use this panel.").setEphemeral(true)
                    .queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
            return Optional.empty();
        }
        if (!c.get().open() && !"close".equals(id.sub())) {
            event.reply("**" + c.get().ref() + "** has finished, so it can't be changed.").setEphemeral(true)
                    .queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
            panels.refresh(contractId);
            return Optional.empty();
        }
        return c;
    }

    /** The requester, their delegates and Merc Managers can use a contract's panel. */
    public boolean canUse(Contract c, long discordId, net.dv8tion.jda.api.entities.Member member) {
        return isOwner(c, discordId) || delegates.isDelegate(c.id(), discordId)
                || (member != null && access.isMercManager(member));
    }

    /** "the requester", "a delegate" or "a Merc Manager", for #merc-results (which never names anyone). */
    private String by(Contract c, long discordId) {
        return isOwner(c, discordId) ? "the requester" : delegates.isDelegate(c.id(), discordId) ? "a delegate" : "a Merc Manager";
    }

    /** For the contract's thread: "the requester", or the delegate or Merc Manager by mention (no ping inside an embed). */
    private String byName(Contract c, long discordId) {
        return isOwner(c, discordId) ? "the requester" : "<@" + discordId + "> (" + role(c, discordId) + ")";
    }

    private String role(Contract c, long discordId) {
        return delegates.isDelegate(c.id(), discordId) ? "delegate" : "Merc Manager";
    }

    /** A delegate or Merc Manager changed something from the panel: say so in the thread. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.board.ContractStops stops;

    private void noteChange(Contract c, long discordId, String what) {
        if (!isOwner(c, discordId)) {
            boolean delegate = delegates.isDelegate(c.id(), discordId);
            threads.note(c, "MANAGER_CHANGE", new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                    .setDescription((delegate ? "👥 " : "🛠️ ") + "<@" + discordId + "> (" + (delegate ? "delegate" : "Merc Manager")
                            + ") " + what + ".").build(), java.time.Duration.ofDays(1));
        }
    }

    // ------------------------------------------------------------------ delegates

    private java.util.Set<Long> currentDelegates(Contract c) {
        java.util.Set<Long> out = new java.util.HashSet<>();
        delegates.forContract(c.id()).forEach(d -> out.add(d.discordId()));
        return out;
    }

    /**
     * Members of the requester's faction who are in our Discord (not the requester), by name.
     * Slow the first time (one Torn lookup per member, then remembered for a day).
     */
    public Candidates findCandidates(Contract c) throws Exception {
        var req = requesters.requester(c.requesterId()).orElse(null);
        if (req == null || req.factionId() == null) {
            return new Candidates(List.of(), null, Instant.now());
        }
        var faction = lookups.faction(req.factionId());
        List<com.familyx.mercbot.request.TornLookups.Player> others = faction.members().stream()
                .filter(p -> p.id() != req.tornId()).toList();
        java.util.Map<Long, Long> discordOf = new java.util.concurrent.ConcurrentHashMap<>();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(8);
            for (var p : others) {
                pool.submit(() -> {
                    gate.acquireUninterruptibly();
                    try {
                        lookups.discordIdForTorn(p.id()).ifPresent(d -> discordOf.put(p.id(), d));
                    } catch (Exception e) {
                        log.info("Couldn't look up the Discord link for {}: {}", p.id(), e.getMessage());
                    } finally {
                        gate.release();
                    }
                });
            }
        }
        java.util.Set<Long> inServer = new java.util.HashSet<>();
        var api = jda.getIfAvailable();
        var guild = api == null ? null : api.getGuildById(props.guildId());
        if (guild != null && !discordOf.isEmpty()) {
            List<Long> ids = new ArrayList<>(discordOf.values());
            for (int i = 0; i < ids.size(); i += 100) {
                guild.retrieveMembersByIds(ids.subList(i, Math.min(ids.size(), i + 100))).get()
                        .forEach(m -> inServer.add(m.getIdLong()));
            }
        }
        return new Candidates(combine(others, discordOf, inServer), faction.name(), Instant.now());
    }

    /** Faction members whose linked Discord account is in our server, by name. */
    public static List<Candidate> combine(List<com.familyx.mercbot.request.TornLookups.Player> members,
                                          java.util.Map<Long, Long> discordOf, java.util.Set<Long> inServer) {
        return members.stream()
                .filter(p -> discordOf.containsKey(p.id()) && inServer.contains(discordOf.get(p.id())))
                .map(p -> new Candidate(p.id(), p.name(), discordOf.get(p.id())))
                .sorted(java.util.Comparator.comparing(x -> x.name() == null ? "" : x.name().toLowerCase()))
                .toList();
    }

    private Screen delegateScreen(Contract c, long user, String notice) {
        String key = pickKey(c, user);
        Candidates cs = candidates.get(key);
        if (cs == null) {
            try {
                cs = findCandidates(c);
            } catch (Exception e) {
                log.warn("Couldn't list delegates for {}: {}", c.ref(), e.getMessage());
                return Screen.of(new EmbedBuilder().setColor(Panels.WARN).setAuthor("DELEGATE CONTROL · " + c.ref())
                        .setDescription("❌ Couldn't read your faction from Torn just now. Try again in a minute.").build());
            }
            candidates.put(key, cs);
        }
        String invite = botSettings.discordInvite();
        String faction = cs.factionName() == null ? "your faction" : cs.factionName();
        java.util.Set<Long> chosen = delegatePicks.getOrDefault(key, currentDelegates(c));
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("DELEGATE CONTROL · " + c.ref());
        List<ActionRow> rows = new ArrayList<>();
        if (cs.list().isEmpty()) {
            eb.setTitle("🤝  Nobody to share control with yet")
                    .setDescription((notice == null ? "" : notice + "\n\n")
                            + (cs.factionName() == null
                            ? "You need to be in a faction to share control of a contract."
                            : "Nobody else in " + faction + " is in our Discord yet. Ask the people you want to share control "
                            + "with to join here, then try again:\n" + invite) + Panels.GAP);
            if (!currentDelegates(c).isEmpty()) {
                rows.add(ActionRow.of(Button.danger(CustomId.of("cp", "dclear", c.id()), "Remove all delegates")
                        .withEmoji(Emoji.fromUnicode("🗑️"))));
            }
            return new Screen(eb.build(), rows);
        }
        long ticked = cs.list().stream().filter(x -> chosen.contains(x.discordId())).count();
        eb.setTitle("🤝  Share control of " + c.ref())
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Share control of this contract with members of " + faction + " who are in our Discord. "
                        + "They're added to this thread and can do everything on the panel except payment."
                        + "\n-# " + ticked + " delegate" + (ticked == 1 ? "" : "s") + " · " + cs.list().size() + " "
                        + (cs.list().size() == 1 ? "person" : "people") + " in " + faction + " can be picked"
                        + "\n-# Not listed? They need to be in " + faction + " and in our Discord: " + invite + Panels.GAP);
        for (int i = 0; i < MAX_LISTS && i * LIST_SIZE < cs.list().size(); i++) {
            List<Candidate> chunk = cs.list().subList(i * LIST_SIZE, Math.min(cs.list().size(), (i + 1) * LIST_SIZE));
            StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "dpick", c.id(), i))
                    .setPlaceholder(cs.list().size() > LIST_SIZE ? "Pick delegates (" + (i * LIST_SIZE + 1) + "–"
                            + (i * LIST_SIZE + chunk.size()) + ")" : "Pick delegates")
                    .setRequiredRange(0, chunk.size());
            List<String> on = new ArrayList<>();
            for (Candidate x : chunk) {
                menu.addOption((x.name() == null ? "Player" : x.name()) + " [" + x.tornId() + "]", Long.toString(x.discordId()));
                if (chosen.contains(x.discordId())) {
                    on.add(Long.toString(x.discordId()));
                }
            }
            menu.setDefaultValues(on);
            rows.add(ActionRow.of(menu.build()));
        }
        rows.add(ActionRow.of(Button.success(CustomId.of("cp", "dsave", c.id()), "Save").withEmoji(Emoji.fromUnicode("✅"))));
        return new Screen(eb.build(), rows);
    }

    private void saveDelegates(net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent event, Contract c) {
        long user = event.getUser().getIdLong();
        String key = pickKey(c, user);
        Candidates cs = candidates.get(key);
        java.util.Set<Long> chosen = delegatePicks.getOrDefault(key, currentDelegates(c));
        java.util.Map<Long, Candidate> byDiscord = new java.util.HashMap<>();
        if (cs != null) {
            cs.list().forEach(x -> byDiscord.put(x.discordId(), x));
        }
        List<com.familyx.mercbot.contract.DelegateRepository.Delegate> keep = new ArrayList<>();
        for (Long d : chosen) {
            Candidate x = byDiscord.get(d);
            if (x != null) {
                keep.add(new com.familyx.mercbot.contract.DelegateRepository.Delegate(d, x.tornId(), x.name()));
            }
        }
        java.util.Set<Long> before = currentDelegates(c);
        java.util.Set<Long> after = new java.util.HashSet<>();
        keep.forEach(d -> after.add(d.discordId()));
        java.util.Set<Long> added = new java.util.HashSet<>(after);
        added.removeAll(before);
        java.util.Set<Long> removed = new java.util.HashSet<>(before);
        removed.removeAll(after);
        delegates.replace(c.id(), keep, user);
        delegatePicks.remove(key);
        candidates.remove(key);
        threads.syncMembers(c, added, removed);
        String names = keep.stream().map(d -> d.name() == null ? "Player " + d.tornId() : d.name())
                .collect(java.util.stream.Collectors.joining(", "));
        if (!added.isEmpty() || !removed.isEmpty()) {
            String who = isOwner(c, user) ? "<@" + user + ">" : "<@" + user + "> (" + role(c, user) + ")";
            StringBuilder note = new StringBuilder();
            if (!added.isEmpty()) {
                note.append("🤝 ").append(who).append(" gave control of ").append(c.ref()).append(" to ")
                        .append(added.stream().map(x -> "<@" + x + ">").collect(java.util.stream.Collectors.joining(", ")))
                        .append(".");
            }
            if (!removed.isEmpty()) {
                note.append(note.length() == 0 ? "" : "\n").append("🤝 ").append(who).append(" took control of ")
                        .append(c.ref()).append(" back from ")
                        .append(removed.stream().map(x -> "<@" + x + ">").collect(java.util.stream.Collectors.joining(", ")))
                        .append(".");
            }
            threads.note(c, "DELEGATES", new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                    .setDescription(note.toString()).build(), java.time.Duration.ofDays(1));
            audit.log(user, "CONTRACT_DELEGATES", "contract:" + c.id(), before.toString(), after.toString(),
                    "**" + c.ref() + "** delegates: " + (keep.isEmpty() ? "none" : names));
        }
        closing(event, keep.isEmpty() ? "🤝 Nobody else controls **" + c.ref() + "** now."
                : "🤝 Control of **" + c.ref() + "** shared with " + names + ".");
    }

    private boolean isOwner(Contract c, long discordId) {
        return requesters.requester(c.requesterId()).map(r -> r.discordId() == discordId).orElse(false);
    }

    private Contract reload(Contract c) {
        return contracts.find(c.id()).orElse(c);
    }

    private void changed(long contractId) {
        panels.refresh(contractId);
        Thread.ofVirtual().start(boards::refresh);
    }

    private void removeApprovalCard(Contract c) {
        net.dv8tion.jda.api.JDA api = jda.getIfAvailable();
        if (api == null || c.approvalMessageId() == null) {
            return;
        }
        // Approval cards are in #merc-management; older ones may still be in #merc-inbox.
        for (String key : java.util.List.of(Layout.CH_LEADERS, Layout.CH_INBOX)) {
            layout.get(key).map(id -> api.getTextChannelById(id)).ifPresent(ch ->
                    ch.deleteMessageById(c.approvalMessageId().longValue()).queue(null, ignored -> { }));
        }
    }

    private static void closing(GenericComponentInteractionCreateEvent event, String text) {
        if (event.getMessage().isEphemeral()) {
            event.editMessage(new MessageEditBuilder().setReplace(true).setContent(text).build())
                    .queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
        } else {
            event.reply(text).setEphemeral(true).queue(h -> AutoDismiss.after(h, AutoDismiss.SHORT));
        }
    }

    private static String fieldOf(String sub) {
        return switch (sub) {
            case "minutesave" -> "minutes";
            case "endsave" -> "end";
            case "hitsave" -> "hits";
            case "startsave" -> "start";
            case "oversave" -> "who";
            case "missedsave" -> "log";
            default -> "notes";
        };
    }

    private static Integer parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String initial(BoardTarget t) {
        String n = t.name() == null ? "" : t.name();
        return !n.isEmpty() && Character.isLetter(n.charAt(0)) ? n.substring(0, 1).toUpperCase() : "#";
    }
}
