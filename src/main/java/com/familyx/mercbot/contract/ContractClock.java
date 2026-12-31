package com.familyx.mercbot.contract;

import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.PingService;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * The contract clock (scope doc 10.4): starts contracts when their time comes (results line and
 * a new-contract ping), completes them when their time or hits run out, and keeps control panels
 * current. Runs every minute.
 */
@Component
public class ContractClock {

    private static final Logger log = LoggerFactory.getLogger(ContractClock.class);
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneOffset.UTC);

    private final ContractRepository contracts;
    private final TierRepository tiers;
    private final ResultsFeed feed;
    private final PingService pings;
    private final ControlPanelService panels;
    private final BoardService boards;

    private final org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.payment.InvoiceService> invoices;
    private final com.familyx.mercbot.board.TargetRepository targets;
    private final ContractThreads threads;
    private final com.familyx.mercbot.settings.BotSettings settings;

    public ContractClock(ContractRepository contracts, TierRepository tiers, ResultsFeed feed, PingService pings,
                         ControlPanelService panels, BoardService boards,
                         org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.payment.InvoiceService> invoices,
                         com.familyx.mercbot.board.TargetRepository targets, ContractThreads threads,
                         com.familyx.mercbot.settings.BotSettings settings) {
        this.settings = settings;
        this.targets = targets;
        this.threads = threads;
        this.invoices = invoices;
        this.contracts = contracts;
        this.tiers = tiers;
        this.feed = feed;
        this.pings = pings;
        this.panels = panels;
        this.boards = boards;
    }

    /** Once after a restart of the bot: contracts that finished under an older version get today's panel (Restart). */
    @Scheduled(fixedDelay = Long.MAX_VALUE / 1_000_000, initialDelay = 120_000)
    public void refreshFinishedPanels() {
        contracts.finishedPanels().forEach(c -> panels.refresh(c.id()));
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000)
    public void tick() {
        try {
            run();
        } catch (Exception e) {
            log.warn("Contract clock failed: {}", e.getMessage());
        }
    }

    /** Also called straight after a contract goes live, so its start isn't delayed by up to a minute. */
    public synchronized void run() {
        boolean changed = false;
        for (Contract c : contracts.dueAllMembers()) {
            // "Picked before the war, everyone after it starts": the war has started.
            targets.allMembersAgain(c.id());
            contracts.clearAllMembersAt(c.id());
            String faction = c.targetFactionName() == null ? "the faction" : c.targetFactionName();
            if (!"PENDING_APPROVAL".equals(c.status())) {
                feed.contract(c, "⚔️", "war started", "now targets every member of " + faction);
            }
            threads.note(c, "WAR_SWITCH", new net.dv8tion.jda.api.EmbedBuilder()
                    .setColor(com.familyx.mercbot.discord.Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                    .setDescription("⚔️ The war has started: every member of " + faction + " is now a target.").build(),
                    java.time.Duration.ofDays(1));
            panels.refresh(c.id());
            changed = true;
        }
        for (Contract c : contracts.toWarn(START_WARNING)) {
            contracts.markWarned(c.id());
            warnStart(c);
        }
        for (Contract c : contracts.toAnnounce()) {
            contracts.markAnnounced(c.id());
            announceStart(c);
            changed = true;
        }
        int noticeAt = settings.endingNoticePercent();
        for (Contract c : noticeAt == 0 ? List.<Contract>of() : contracts.endingSoon(noticeAt)) {
            contracts.markEndWarned(c.id());
            try {
                warnEnd(c);
            } catch (Exception e) {
                log.warn("Couldn't send the ending notice for {}: {}", c.ref(), e.getMessage());
            }
        }
        for (Contract c : contracts.pastEnd()) {
            if (contracts.setStatus(c.id(), List.of("ACTIVE", "PAUSED"), "COMPLETED")) {
                feed.contract(c, "✅", "completed", "end time reached · " + feed.hitsLanded(c));
                invoices.getObject().contractEnded(c);
                changed = true;
            }
        }
        changed |= completeHitsDone();
        for (Contract c : contracts.livePanels()) {
            panels.refresh(c.id());
        }
        if (changed) {
            boards.refresh();
        }
    }

    /** Completes hit-count contracts whose hits are all done; true if any was. */
    private boolean completeHitsDone() {
        boolean changed = false;
        for (Contract c : contracts.hitsComplete()) {
            if (contracts.setStatus(c.id(), List.of("ACTIVE", "PAUSED"), "COMPLETED")) {
                int[] p = contracts.hitProgress(c.id());
                feed.contract(c, "✅", "completed", "all " + p[1] + " hits done");
                invoices.getObject().contractEnded(c);
                panels.refresh(c.id());
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Straight after a contract's last hit: just the completion step of {@link #run()} (not its panel
     * refreshes, warnings or start announcements), so the hit isn't held up by the whole clock.
     */
    public synchronized void completeFinished() {
        if (completeHitsDone()) {
            boards.refresh();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.SettingsRepository settingsRepo;

    /** Last day the 09:00 round-up went out, so a restart or a second copy of the bot doesn't repeat it. */
    static final String DAILY_SENT = "pings.startingTodaySent";

    /** 09:00 TCT: each tier hears which of its contracts start later today. */
    @Scheduled(cron = "0 0 9 * * *", zone = "UTC")
    public void startingToday() {
        startingToday(java.time.Instant.now());
    }

    public void startingToday(java.time.Instant now) {
        String today = java.time.LocalDate.ofInstant(now, ZoneOffset.UTC).toString();
        if (today.equals(settingsRepo.get(DAILY_SENT, String.class).orElse(null))) {
            return;
        }
        settingsRepo.put(DAILY_SENT, today, null);
        java.time.Instant endOfDay = java.time.LocalDate.ofInstant(now, ZoneOffset.UTC).plusDays(1)
                .atStartOfDay(ZoneOffset.UTC).toInstant();
        java.util.Map<Integer, List<Contract>> byTier = new java.util.LinkedHashMap<>();
        for (Contract c : contracts.startingBetween(now, endOfDay)) {
            if (c.test()) {
                continue; // test contracts never reach mercs (scope doc 11.1)
            }
            byTier.computeIfAbsent(c.tierId(), k -> new java.util.ArrayList<>()).add(c);
        }
        List<com.familyx.mercbot.board.PingService.TodaySection> sections = new java.util.ArrayList<>();
        java.time.Instant last = null;
        for (Tier tier : tiers.findActive()) { // tier order, as everywhere else
            List<Contract> list = byTier.get(tier.id());
            if (list == null) {
                continue;
            }
            sections.add(new com.familyx.mercbot.board.PingService.TodaySection(tier, list.stream().map(c -> {
                int n = contracts.targetCount(c.id());
                return "⏰ **" + TIME.format(c.startsAt()) + " TCT** (<t:" + c.startsAt().getEpochSecond() + ":R>) · **"
                        + c.ref() + "** · " + feed.targetName(c, n) + " · " + n + (n == 1 ? " target" : " targets")
                        + " · " + c.attack().label + (c.mercMe() ? "" : " · " + c.conditions().statusLabel());
            }).toList()));
            java.time.Instant lastHere = list.getLast().startsAt();
            last = last == null || lastHere.isAfter(last) ? lastHere : last;
        }
        if (!sections.isEmpty()) {
            pings.startingToday(sections, java.time.Duration.between(now, last).toSeconds());
        }
    }

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    /** How long before a contract starts its mercs are pinged. */
    static final java.time.Duration START_WARNING = com.familyx.mercbot.board.BoardRules.PRE_START; // same 15 min

    private void warnStart(Contract c) {
        Tier tier = tiers.find(c.tierId()).orElse(null);
        if (tier == null || c.test()) {
            return;
        }
        int n = contracts.targetCount(c.id());
        long epoch = c.startsAt().getEpochSecond();
        pings.startsSoon(tier, c.ref(), feed.targetName(c, n), "Starts <t:" + epoch + ":R> · " + SHOW.format(c.startsAt())
                + " TCT · " + n + (n == 1 ? " target" : " targets") + " · " + c.attack().label
                + (c.mercMe() ? "" : " · " + c.conditions().statusLabel())
                + (settings.claimsOn() && !c.mercMe()
                ? "\n🔒 Targets who'll be hittable at the start are on the board now, ready to claim." : ""),
                java.time.Duration.between(java.time.Instant.now(), c.startsAt()).toSeconds());
    }

    @org.springframework.beans.factory.annotation.Autowired
    private DelegateRepository delegates;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.discord.Dms dms;
    private static final DateTimeFormatter END = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneOffset.UTC);

    /** Tells the requester and delegates, tagged in the thread, that the contract is ending, with a button to change that. */
    private void warnEnd(Contract c) {
        long epoch = c.endsAt().getEpochSecond();
        var embed = new net.dv8tion.jda.api.EmbedBuilder().setColor(com.familyx.mercbot.discord.Panels.WARN)
                .setAuthor("CONTRACT " + c.ref())
                .setTitle("⏰  " + c.ref() + " ends in " + roughly(java.time.Duration.between(java.time.Instant.now(), c.endsAt())))
                .setDescription("**" + feed.targetName(c, contracts.targetCount(c.id())) + "** ends **" + END.format(c.endsAt())
                        + " TCT** (<t:" + epoch + ":R>). " + feed.hitsLanded(c) + " so far."
                        + ("PAUSED".equals(c.status()) ? "\n⏸️ It's paused, but the end time still stands." : "")
                        + "\n\nHits after that won't count. Need longer? Press **Change end time**.")
                .build();
        var row = net.dv8tion.jda.api.components.actionrow.ActionRow.of(net.dv8tion.jda.api.components.buttons.Button.primary(
                com.familyx.mercbot.discord.CustomId.of("cp", "end", c.id()), "Change end time")
                .withEmoji(net.dv8tion.jda.api.entities.emoji.Emoji.fromUnicode("🕒")));
        List<Long> others = delegates.forContract(c.id()).stream().map(DelegateRepository.Delegate::discordId).distinct().toList();
        threads.sendTagged(c.id(), tags(others), embed, null, null, row);
        if (c.threadId() == null) {
            others.forEach(d -> dms.send(d, embed, row)); // no thread to tag them in: the requester gets a DM too
        }
    }

    static String tags(List<Long> people) {
        return people.stream().map(d -> "<@" + d + ">").collect(java.util.stream.Collectors.joining(" "));
    }

    /** "15h 50m", "40m": to the nearest minute, at least one. */
    public static String roughly(java.time.Duration d) {
        long m = Math.max(1, Math.round(d.toSeconds() / 60.0));
        return m < 60 ? m + "m" : (m / 60) + "h" + (m % 60 == 0 ? "" : " " + m % 60 + "m");
    }

    private void announceStart(Contract c) {
        Tier tier = tiers.find(c.tierId()).orElse(null);
        String tierName = tier == null ? "Tier" : tier.name();
        int n = contracts.targetCount(c.id());
        String target = feed.targetName(c, n);
        feed.contract(c, "🟢", "started", c.mode() == Mode.HITS
                ? c.hitsPerTarget() + (c.hitsPerTarget() == 1 ? " hit" : " hits") + (n == 1 ? "" : " each")
                : c.endsAt() == null ? "no end" : "until " + SHOW.format(c.endsAt()) + " TCT");
        if (tier != null && !c.test()) {
            String details = n + (n == 1 ? " target" : " targets") + " · " + c.attack().label
                    + (c.mercMe() ? "" : " · " + c.conditions().statusLabel())
                    + (c.mode() == Mode.HITS ? " · " + c.hitsPerTarget() + (c.hitsPerTarget() == 1 ? " hit" : " hits")
                    + (n == 1 ? "" : " each")
                    : c.endsAt() == null ? " · no end" : " · until " + SHOW.format(c.endsAt()) + " TCT");
            pings.newContract(tier, c.ref(), target, details);
        }
        panels.refresh(c.id());
    }
}
