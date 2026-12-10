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

    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneOffset.UTC);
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
    private final com.familyx.mercbot.audit.AuditService audit;
    /** Choose members: each requester's ticks so far, per contract, until they press Save. */
    private final java.util.Map<String, java.util.Set<Long>> picks = new java.util.concurrent.ConcurrentHashMap<>();

    public ControlPanelHandler(ContractRepository contracts, RequestRepositories requesters, TargetRepository targets,
                               ControlPanelService panels, ResultsFeed feed, BoardService boards, Layout layout,
                               ObjectProvider<net.dv8tion.jda.api.JDA> jda,
                               org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.payment.InvoiceService> invoices,
                               com.familyx.mercbot.discord.ChannelCards cards, com.familyx.mercbot.audit.AuditService audit) {
        this.cards = cards;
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
        Optional<Contract> found = own(event, id);
        if (found.isEmpty()) {
            return;
        }
        Contract c = found.get();
        switch (id.sub()) {
            case "pause" -> {
                event.deferEdit().queue();
                if (contracts.setStatus(c.id(), List.of("ACTIVE"), "PAUSED")) {
                    feed.contract(c, "⏸️", "paused by the requester", "off the boards until resumed");
                    changed(c.id());
                }
            }
            case "resume" -> {
                event.deferEdit().queue();
                if (contracts.setStatus(c.id(), List.of("PAUSED"), "ACTIVE")) {
                    feed.contract(c, "▶️", "resumed by the requester", "back on the boards");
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
                    .addComponents(Label.of("End (UTC) · blank for no end", TextInput.create("end",
                            TextInputStyle.SHORT).setRequired(false).setMaxLength(16)
                            .setPlaceholder("e.g. 2026-11-09 18:00")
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
            case "endyes" -> {
                if (contracts.setStatus(c.id(), List.of("ACTIVE", "PAUSED"), "ENDED")) {
                    feed.contract(c, "⏹️", "ended early by the requester", feed.hitsLanded(c));
                    invoices.getObject().contractEnded(c);
                    changed(c.id());
                    closing(event, "⏹️ **" + c.ref() + "** has ended. No more hits will count.");
                } else {
                    closing(event, "That contract isn't running any more.");
                }
            }
            case "cancelyes" -> {
                if (contracts.hitStats(c.id()).accepted() > 0) {
                    closing(event, "A hit has already been accepted, so this contract can't be cancelled. Use End now.");
                    return;
                }
                boolean wasPending = "PENDING_APPROVAL".equals(c.status());
                if (contracts.setStatus(c.id(), List.of("PENDING_APPROVAL", "ACTIVE", "PAUSED"), "CANCELLED")) {
                    if (wasPending) {
                        removeApprovalCard(c);
                    } else {
                        feed.contract(c, "✖️", "cancelled by the requester", "nothing billed");
                    }
                    changed(c.id());
                    closing(event, "✖️ **" + c.ref() + "** is cancelled. Nothing is billed.");
                } else {
                    closing(event, "That contract can't be cancelled now.");
                }
            }
            case "start" -> event.replyModal(startModal(c)).queue();
            case "mpaste" -> event.replyModal(Modal.create(CustomId.of("cp", "mpastesave", c.id()), "Choose members")
                    .addComponents(Label.of("Torn IDs or profile links of who to keep", TextInput.create("ids",
                            TextInputStyle.PARAGRAPH).setRequired(true).setMaxLength(4000)
                            .setPlaceholder("1561637, https://www.torn.com/profiles.php?XID=2826292").build()))
                    .build()).queue();
            case "msave" -> {
                java.util.Set<Long> chosen = picks.getOrDefault(pickKey(c, event.getUser().getIdLong()), chosenNow(c));
                if (chosen.isEmpty()) {
                    membersScreen(c, event.getUser().getIdLong(), "❌ Pick at least one member, or use All members again.")
                            .show(event);
                    return;
                }
                int before = targets.members(c.id()).stream().filter(TargetRepository.Member::chosen).toList().size();
                boolean wasAll = c.allMembers();
                targets.chooseMembers(c.id(), chosen);
                picks.remove(pickKey(c, event.getUser().getIdLong()));
                String was = wasAll ? "all " + before : before + " chosen";
                memberNote(c, event.getUser().getIdLong(), "now targets " + chosen.size() + " chosen member"
                        + (chosen.size() == 1 ? "" : "s") + " of " + faction(c) + " (was " + was + ")");
                changed(c.id());
                closing(event, "👥 **" + c.ref() + "** now targets " + chosen.size() + " chosen member"
                        + (chosen.size() == 1 ? "" : "s") + " of " + faction(c) + " (was " + was + ").\n"
                        + "-# Price and discount unchanged. New joiners aren't added while you've chosen members.");
            }
            case "mall" -> {
                targets.allMembersAgain(c.id());
                picks.remove(pickKey(c, event.getUser().getIdLong()));
                memberNote(c, event.getUser().getIdLong(), "back to all members of " + faction(c));
                changed(c.id());
                closing(event, "👥 **" + c.ref() + "** targets every member of " + faction(c)
                        + " again. New joiners are added and leavers dropped.");
            }
            case "close" -> closing(event, "Saved.");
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
            case "manage" -> {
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
                    case "members" -> c.factionTarget() ? membersScreen(c, event.getUser().getIdLong(), null) : null;
                    case "override" -> overrideScreen(c, null);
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
                contracts.updateConditions(c.id(), c.conditions().withStatus(s, Conditions.DEFAULT_AWAY_MINUTES));
                changed(c.id());
                editScreen(reload(c), "✅ Saved.").show(event);
            }
            case "reviv" -> {
                contracts.updateConditions(c.id(), c.conditions().withRevivable("hit".equals(v)));
                changed(c.id());
                editScreen(reload(c), "✅ Saved.").show(event);
            }
            case "early" -> {
                contracts.updateConditions(c.id(), c.conditions().withEarlyDischarge("hit".equals(v)));
                changed(c.id());
                editScreen(reload(c), "✅ Saved.").show(event);
            }
            case "pick" -> {
                long targetRow = Long.parseLong(v);
                Optional<BoardTarget> t = targets.forContract(c.id()).stream().filter(x -> x.id() == targetRow).findFirst();
                if (t.isEmpty()) {
                    overrideScreen(c, "❌ That member is no longer a target.").show(event);
                    return;
                }
                boolean revivableBlock = !c.conditions().allowRevivable() && Boolean.TRUE.equals(t.get().revivable());
                targets.addOverride(targetRow, revivableBlock ? "REVIVABLE" : "STATUS");
                changed(c.id());
                event.editMessage(new MessageEditBuilder().setReplace(true).setEmbeds(new EmbedBuilder()
                                .setColor(Panels.GOOD).setTitle("🎯  One hit allowed on " + t.get().name())
                                .setDescription("They show on the board, flagged \"📌 Requester Override (1 hit)\", as soon "
                                        + "as they can be hit.").build()).build())
                        .queue(h -> AutoDismiss.after(h, AutoDismiss.REPORT));
            }
            case "mpick" -> {
                // One page of the member list: replace that page's ticks with what's ticked now.
                String key = pickKey(c, event.getUser().getIdLong());
                java.util.Set<Long> chosen = new java.util.HashSet<>(picks.getOrDefault(key, chosenNow(c)));
                int page = Integer.parseInt(id.arg(1));
                List<TargetRepository.Member> all = targets.members(c.id());
                all.subList(page * LIST_SIZE, Math.min(all.size(), (page + 1) * LIST_SIZE))
                        .forEach(m -> chosen.remove(m.tornId()));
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
        Optional<Contract> found = contracts.find(contractId).filter(c -> isOwner(c, event.getUser().getIdLong()));
        InteractionHook hook = Screen.deferInPlace(event);
        if (found.isEmpty() || !found.get().open()) {
            hook.editOriginal("That contract can't be changed now.").queue(m -> AutoDismiss.after(hook, AutoDismiss.SHORT));
            return;
        }
        Contract c = found.get();
        String text = event.getValue(fieldOf(id.sub())) == null ? "" : event.getValue(fieldOf(id.sub())).getAsString().trim();
        if ("mpastesave".equals(id.sub())) {
            List<Long> ids = com.familyx.mercbot.request.RequestService.parsePlayerIds(text);
            if (ids == null || ids.isEmpty()) {
                membersScreen(c, event.getUser().getIdLong(), "❌ Use Torn IDs like 1561637 or profile links, "
                        + "separated by spaces, commas or new lines.").show(hook);
                return;
            }
            java.util.Set<Long> members = new java.util.HashSet<>(targets.members(c.id()).stream()
                    .map(TargetRepository.Member::tornId).toList());
            List<Long> notMembers = ids.stream().filter(x -> !members.contains(x)).toList();
            java.util.Set<Long> chosen = new java.util.LinkedHashSet<>(ids);
            chosen.removeAll(notMembers);
            picks.put(pickKey(c, event.getUser().getIdLong()), chosen);
            membersScreen(c, event.getUser().getIdLong(), notMembers.isEmpty()
                    ? "✅ Ticked " + chosen.size() + ". Press Save to apply."
                    : "⚠️ Ticked " + chosen.size() + ". Not members of " + faction(c) + ", so left out: "
                    + notMembers.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", "))
                    + ". Press Save to apply.").show(hook);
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
                            notice = "✅ Ends " + SHOW.format(end) + " UTC.";
                        }
                    } catch (DateTimeParseException e) {
                        notice = "❌ Times should look like 2026-11-08 18:00 (UTC).";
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
        changed(c.id());
        editScreen(reload(c), notice).show(hook);
    }

    // ------------------------------------------------------------------ screens

    private Screen editScreen(Contract c, String notice) {
        Conditions k = c.conditions();
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                .setTitle("🎛️  Edit conditions")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Changes apply to later hits. Tier and attack type need a new contract." + Panels.GAP);
        List<ActionRow> rows = new ArrayList<>();
        if (!c.mercMe()) {
            rows.add(ActionRow.of(StringSelectMenu.create(CustomId.of("cp", "status", c.id()))
                    .addOption("Status: Any", Status.ANY.name())
                    .addOption("Status: Online", Status.ONLINE.name())
                    .addOption(k.status() == Status.AWAY ? "Status: Idle/Offline " + k.awayMinutes() + "+ min"
                            : "Status: Idle/Offline for X+ minutes", Status.AWAY.name(), "You choose the minutes")
                    .setDefaultValues(k.status().name()).build()));
            rows.add(ActionRow.of(StringSelectMenu.create(CustomId.of("cp", "reviv", c.id()))
                    .addOption("Revivable: Hit", "hit").addOption("Revivable: Don't hit", "skip")
                    .setDefaultValues(k.allowRevivable() ? "hit" : "skip").build()));
            if (c.attack() == Attack.HOSPITALIZE) {
                rows.add(ActionRow.of(StringSelectMenu.create(CustomId.of("cp", "early", c.id()))
                        .addOption("Early discharge: Hit", "hit").addOption("Early discharge: Skip", "skip")
                        .setDefaultValues(k.allowEarlyDischarge() ? "hit" : "skip").build()));
            }
        }
        List<Button> buttons = new ArrayList<>();
        if (!c.mercMe() && k.status() == Status.AWAY) {
            buttons.add(Button.secondary(CustomId.of("cp", "minutes", c.id()), "Change idle mins").withEmoji(Emoji.fromUnicode("⏳")));
        }
        buttons.add(c.mode() == Mode.HITS
                ? Button.secondary(CustomId.of("cp", "hits", c.id()), "Change hits").withEmoji(Emoji.fromUnicode("🔢"))
                : Button.secondary(CustomId.of("cp", "end", c.id()), "Change end time").withEmoji(Emoji.fromUnicode("🕒")));
        buttons.add(Button.secondary(CustomId.of("cp", "notes", c.id()), "Notes").withEmoji(Emoji.fromUnicode("📝")));
        buttons.add(Button.primary(CustomId.of("cp", "close", c.id()), "Done").withEmoji(Emoji.fromUnicode("✅")));
        rows.add(ActionRow.of(buttons));
        return new Screen(eb.build(), rows);
    }

    private Modal startModal(Contract c) {
        return Modal.create(CustomId.of("cp", "startsave", c.id()), "Change start time")
                .addComponents(Label.of("Start (UTC) · e.g. 2026-12-10 14:30, or now", TextInput.create("start",
                        TextInputStyle.SHORT).setRequired(true).setMaxLength(16)
                        .setValue(c.startsAt() == null ? null : INPUT.format(c.startsAt().atOffset(ZoneOffset.UTC)))
                        .build()))
                .build();
    }

    /** Moves the start of a contract that hasn't started yet. Returns the message for the requester. */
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
                return "❌ Times should look like 2026-11-08 18:00 (UTC), or now.";
            }
            if (start.isBefore(now.minusSeconds(60))) {
                return "❌ The start has to be now or in the future.";
            }
        }
        if (c.endsAt() != null && !c.endsAt().isAfter(start)) {
            return "❌ The end has to be after the start. Change the end time first (Edit conditions).";
        }
        Instant was = c.startsAt();
        contracts.updateStart(c.id(), start);
        String when = start.equals(now) ? "now" : SHOW.format(start) + " UTC";
        cards.post(Layout.CH_INBOX, "START_MOVED", new EmbedBuilder().setColor(Panels.PRIVATE)
                .setAuthor("CONTRACT " + c.ref())
                .setDescription("🕒 Start moved to " + when + " (was " + SHOW.format(was) + " UTC) by the requester.")
                .build(), java.time.Duration.ofDays(1));
        audit.log(by, "CONTRACT_START_MOVED", "contract:" + c.id(), was.toString(), start.toString(),
                "**" + c.ref() + "** start moved to " + when + " (was " + SHOW.format(was) + " UTC)");
        changed(c.id());
        return "🕒 **" + c.ref() + "** now starts " + when + ".";
    }

    private Screen membersScreen(Contract c, long user, String notice) {
        List<TargetRepository.Member> all = targets.members(c.id());
        java.util.Set<Long> chosen = picks.getOrDefault(pickKey(c, user), chosenNow(c));
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE)
                .setAuthor("CHOOSE MEMBERS · " + c.ref() + " · " + all.size() + " MEMBERS")
                .setTitle("👥  Who stays a target?")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "Tick who stays a target. Everyone else comes off the boards. Price and discount stay the same."
                        + "\n-# " + chosen.size() + " ticked · "
                        + (c.allMembers() ? "now: every member (new joiners added)" : "now: chosen members only") + Panels.GAP);
        List<ActionRow> rows = new ArrayList<>();
        if (all.size() > LIST_SIZE * MAX_LISTS) {
            eb.addField("​", "-# Only the first " + LIST_SIZE * MAX_LISTS + " are listed; paste IDs for the rest.", false);
        }
        for (int i = 0; i < MAX_LISTS && i * LIST_SIZE < all.size(); i++) {
            List<TargetRepository.Member> chunk = all.subList(i * LIST_SIZE, Math.min(all.size(), (i + 1) * LIST_SIZE));
            StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "mpick", c.id(), i))
                    .setPlaceholder("Members " + (i * LIST_SIZE + 1) + "–" + (i * LIST_SIZE + chunk.size()))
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
        List<Button> buttons = new ArrayList<>();
        buttons.add(Button.secondary(CustomId.of("cp", "mpaste", c.id()), "Paste IDs…").withEmoji(Emoji.fromUnicode("📋")));
        buttons.add(Button.success(CustomId.of("cp", "msave", c.id()), "Save").withEmoji(Emoji.fromUnicode("✅")));
        if (!c.allMembers()) {
            buttons.add(Button.secondary(CustomId.of("cp", "mall", c.id()), "All members again")
                    .withEmoji(Emoji.fromUnicode("↩️")));
        }
        rows.add(ActionRow.of(buttons));
        return new Screen(eb.build(), rows);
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
        cards.post(Layout.CH_INBOX, "MEMBERS_CHOSEN", new EmbedBuilder().setColor(Panels.PRIVATE)
                .setAuthor("CONTRACT " + c.ref())
                .setDescription("👥 " + c.ref() + " " + what + ", by the requester.").build(), java.time.Duration.ofDays(1));
        audit.log(by, "CONTRACT_MEMBERS", "contract:" + c.id(), null, null, "**" + c.ref() + "** " + what);
    }

    private Screen overrideScreen(Contract c, String notice) {
        List<BoardTarget> list = targets.forContract(c.id());
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref() + " · HIT SPECIFIC MEMBER")
                .setTitle("🎯  Allow one hit on…")
                .setDescription((notice == null ? "" : notice + "\n\n")
                        + "This overrides your set conditions for one hit. A status override is billed at the contract's "
                        + "normal rate. A revivable override follows the revivable rules: on Gold, no Stricken and "
                        + "billed at the Silver rate." + Panels.GAP);
        List<ActionRow> rows = new ArrayList<>();
        if (list.size() > LIST_SIZE * MAX_LISTS) {
            eb.addField("​", "-# This contract has too many targets to list them all; the first "
                    + LIST_SIZE * MAX_LISTS + " are shown.", false);
        }
        for (int i = 0; i < MAX_LISTS && i * LIST_SIZE < list.size(); i++) {
            List<BoardTarget> chunk = list.subList(i * LIST_SIZE, Math.min(list.size(), (i + 1) * LIST_SIZE));
            StringSelectMenu.Builder menu = StringSelectMenu.create(CustomId.of("cp", "pick", c.id(), i))
                    .setPlaceholder(initial(chunk.getFirst()) + "–" + initial(chunk.getLast()) + " (" + chunk.size() + ")");
            for (BoardTarget t : chunk) {
                menu.addOption(t.name() == null ? "Player " + t.tornId() : t.name(), Long.toString(t.id()),
                        "[" + t.tornId() + "]" + (t.level() == null ? "" : " · Level " + t.level()));
            }
            rows.add(ActionRow.of(menu.build()));
        }
        if (rows.isEmpty()) {
            return Screen.of(eb.setDescription("This contract has no targets right now.").build(),
                    ActionRow.of(Button.secondary(CustomId.of("cp", "close", c.id()), "Close")));
        }
        return new Screen(eb.build(), rows);
    }

    // ------------------------------------------------------------------ helpers

    /** The contract, if the person clicking placed it; otherwise a private refusal. */
    private Optional<Contract> own(GenericComponentInteractionCreateEvent event, CustomId id) {
        long contractId = id.longArg(0);
        Optional<Contract> c = contracts.find(contractId).filter(x -> isOwner(x, event.getUser().getIdLong()));
        if (c.isEmpty()) {
            event.reply("That isn't your contract.").setEphemeral(true)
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
        layout.get(Layout.CH_INBOX).map(id -> api.getTextChannelById(id)).ifPresent(ch ->
                ch.deleteMessageById(c.approvalMessageId().longValue()).queue(null, ignored -> { }));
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
            case "mpastesave" -> "ids";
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
