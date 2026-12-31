package com.familyx.mercbot.board;

import com.familyx.mercbot.board.BoardRules.Verdict;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.bsp.BspService;
import com.familyx.mercbot.discord.MessageUpdater;
import com.familyx.mercbot.discord.PanelHashes;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import com.familyx.mercbot.discord.CustomId;
import net.dv8tion.jda.api.components.MessageTopLevelComponent;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.container.Container;
import net.dv8tion.jda.api.components.container.ContainerChildComponent;
import net.dv8tion.jda.api.components.section.Section;
import net.dv8tion.jda.api.components.separator.Separator;
import net.dv8tion.jda.api.components.textdisplay.TextDisplay;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditData;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The tier boards (scope doc 5.3): one message per tier channel, drawn with Discord's newer
 * layout so each target row has its Attack button beside it, and edited in place.
 */
@Service
public class BoardService {

    /** Rows per board without claims (scope doc 5.3). */
    public static final int MAX_ROWS = 10;
    private static final String ATTACK_URL = "https://www.torn.com/page.php?sid=attack&user2ID=";

    /** Rows per board while claims are on (each row still has one button, so the same as without). */
    public static final int MAX_ROWS_CLAIMS = MAX_ROWS; // one button per row, so claims don't cost rows
    /**
     * Messages a board takes in its channel: the board itself and fixed page messages directly under
     * it (rows 11-20, 21-30). They're never moved or re-posted while running, so pings always come
     * below the whole board. Rows past these are on the private "See all" pages.
     */
    public static final int CHANNEL_MESSAGES = 3;
    /** A page message with nothing on it: a near-invisible line (Discord won't send an empty message). */
    static final String EMPTY_PAGE = "\u200B";

    /**
     * One row as drawn on a board. {@code early}: shown before it's hittable so it can be
     * claimed (Attack is greyed out); {@code claim}: who holds it, if anyone.
     */
    public record Row(BoardTarget target, Long bsp, boolean early, ClaimRepository.OpenClaim claim) { }

    /**
     * What a board shows: the top rows, every row in order (for the private pages), how many
     * more there are beyond the top, and why the rest are hidden.
     */
    /** {@code borrowed}: rows from a higher tier's contract shown here, by target id → that tier's name. */
    public record Board(Tier tier, List<Row> rows, List<Row> all, int more, Map<Verdict, Integer> hidden,
                        boolean claims, Map<Long, String> borrowed, int comingOut) {
        public int perPage() {
            return claims ? MAX_ROWS_CLAIMS : MAX_ROWS;
        }

        public int pages() {
            return Math.max(1, (all.size() + perPage() - 1) / perPage());
        }
    }

    private final TargetRepository targets;
    private final TierRepository tiers;
    private final BspService bsp;
    private final MessageUpdater updater;
    private final PanelHashes hashes;
    private final PingService pings;
    private final ClaimService claims;
    private final com.familyx.mercbot.settings.BotSettings settings;
    /** Each tier's page message ids, top to bottom, as last saved (loaded on first use). */
    private final Map<Integer, List<Long>> pageIds = new ConcurrentHashMap<>();
    /** Open claims by target row, as of the last refresh. */
    private volatile Map<Long, ClaimRepository.OpenClaim> openClaims = Map.of();
    /**
     * Each target's recent verdicts, so a hit can be judged on how the target stood when it started.
     * Only changes are stored (a verdict holds until the next one), plus when the board last saw it.
     */
    private final Map<Long, VerdictHistory> history = new ConcurrentHashMap<>();
    private static final java.time.Duration HISTORY = java.time.Duration.ofMinutes(5);
    /** How long a finished target's history is kept, for hits judged late (an attack log held up). */
    private static final java.time.Duration KEEP_HISTORY = java.time.Duration.ofHours(24);

    /** One target's verdicts over the last {@link #HISTORY}: changes only, and when it was last seen. */
    static final class VerdictHistory {
        private final java.util.ArrayDeque<java.util.Map.Entry<Instant, Verdict>> changes = new java.util.ArrayDeque<>();
        private Instant lastSeen;

        synchronized void record(Instant now, Verdict v) {
            if (changes.isEmpty() || changes.peekLast().getValue() != v) {
                changes.addLast(java.util.Map.entry(now, v));
            }
            lastSeen = now;
            // Keep the last change at or before the window's start (it says how things stood
            // then) and everything after it.
            Instant cutoff = now.minus(HISTORY);
            while (changes.size() > 1) {
                var it = changes.iterator();
                it.next();
                if (it.next().getKey().isAfter(cutoff)) {
                    break;
                }
                changes.pollFirst();
            }
        }

        /** How the target stood at {@code at}, if that's inside the window and after it was first seen. */
        synchronized Optional<Verdict> at(Instant at) {
            if (lastSeen == null || at.isBefore(lastSeen.minus(HISTORY))) {
                return Optional.empty();
            }
            Verdict found = null;
            for (java.util.Map.Entry<Instant, Verdict> e : changes) {
                if (e.getKey().isAfter(at)) {
                    break;
                }
                found = e.getValue();
            }
            return Optional.ofNullable(found);
        }

        synchronized boolean seenBefore(Instant t) {
            return lastSeen == null || lastSeen.isBefore(t);
        }
    }

    /**
     * How the target stood at {@code at}: the last verdict recorded at or before it, or empty if
     * the bot has no record that far back (just restarted, or the attack is too old).
     */
    public Optional<Verdict> verdictAt(long targetId, Instant at) {
        VerdictHistory h = history.get(targetId);
        Optional<Verdict> recent = h == null ? Optional.empty() : h.at(at);
        if (recent.isPresent() || verdictLog == null) {
            return recent;
        }
        // Older than the board keeps in memory (or from before a restart): the saved log, as long as
        // the board was watching the target then (a check at most the slow interval apart, plus slack).
        java.time.Duration slack = java.time.Duration.ofSeconds(settings.boardSlowSeconds() + 120L);
        try {
            return verdictLog.at(targetId, at, slack);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private void remember(long targetId, Instant now, Verdict v) {
        history.computeIfAbsent(targetId, k -> new VerdictHistory()).record(now, v);
        if (verdictLog != null) {
            verdictLog.record(targetId, now, v);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VerdictLog verdictLog;

    /** Drops what the board kept about targets that are no longer running. */
    private void forgetFinished(java.util.Set<Long> running, Instant now) {
        lastVerdict.keySet().retainAll(running);
        Instant keepAfter = now.minus(KEEP_HISTORY);
        history.entrySet().removeIf(e -> !running.contains(e.getKey()) && e.getValue().seenBefore(keepAfter));
    }

    /** Each target's verdict at the last refresh, to spot targets coming back. */
    private final Map<Long, Verdict> lastVerdict = new ConcurrentHashMap<>();
    /** Targets already pinged as "coming up" (claims on): no second ping when they become hittable. */
    private final java.util.Set<Long> announcedEarly = ConcurrentHashMap.newKeySet();

    /** A merc's open "See all" page, kept up to date until Discord stops letting the bot edit it. */
    private record OpenPage(int tierId, int page, net.dv8tion.jda.api.interactions.InteractionHook hook,
                            Instant until, String lastDrawn) {
        OpenPage drawn(String text) {
            return new OpenPage(tierId, page, hook, until, text);
        }
    }

    /** Discord allows edits to a private message for 15 minutes after the last click; stop just before. */
    private static final java.time.Duration PAGE_LIVE_FOR = java.time.Duration.ofMinutes(14);
    private final Map<Long, OpenPage> openPages = new ConcurrentHashMap<>();

    public BoardService(TargetRepository targets, TierRepository tiers, BspService bsp, MessageUpdater updater,
                        PanelHashes hashes, PingService pings, ClaimService claims,
                        com.familyx.mercbot.settings.BotSettings settings) {
        this.claims = claims;
        this.settings = settings;
        this.targets = targets;
        this.tiers = tiers;
        this.bsp = bsp;
        this.updater = updater;
        this.hashes = hashes;
        this.pings = pings;
    }

    /** Recomputes every board, pings for targets that came back, and edits boards that changed. */
    public void refresh() {
        refresh(null, null);
    }

    /**
     * As {@link #refresh()}, from target lists the caller has just read (the target watcher, when
     * nothing was written since), so they aren't read twice. Null means read them now.
     */
    public synchronized void refresh(List<BoardTarget> runningNow, List<BoardTarget> startingNow) {
        Instant now = Instant.now();
        List<BoardTarget> allRunning = runningNow != null ? runningNow : targets.running();
        List<BoardTarget> allStarting = startingNow != null ? startingNow : targets.startingWithin(BoardRules.PRE_START);
        // Test contracts (scope doc 11.1) never reach a tier board or a ping: only the test board.
        List<BoardTarget> running = allRunning.stream().filter(t -> !t.test()).toList();
        List<BoardTarget> starting = allStarting.stream().filter(t -> !t.test()).toList();
        ClaimService.Sweep sweep = claims.sweep(allRunning, allStarting, now);
        openClaims = sweep.open();
        List<Tier> active = tiers.findActive();
        java.util.Set<Long> mercMe = targets.mercMeContracts();
        Map<Integer, List<BoardTarget>> byTier = moveOverrides(byTier(running, active, mercMe), running, active);
        // The boards' "coming out" line looks as far ahead as claims open early (both 15 minutes),
        // so the same list serves; read once for every tier instead of once per tier.
        Map<Integer, List<BoardTarget>> soonByTier = COMING_OUT.equals(BoardRules.PRE_START)
                ? byTier(starting, active, mercMe) : byTier(real(targets.startingWithin(COMING_OUT)), active, mercMe);
        // Verdicts once per target: a target can sit on two boards (a Gold row billed at Silver).
        Map<Long, Verdict> verdicts = new HashMap<>();
        Map<Long, Verdict> befores = new HashMap<>();
        // Who to ping, decided once per target (scope doc 5.3): with claims on, a target is pinged
        // as "coming up" when its row first shows early with Claim, and not again when hittable.
        Map<Long, Boolean> comingUp = new HashMap<>();
        java.util.Set<Long> backNow = new java.util.HashSet<>();
        Map<Long, Boolean> fromHospital = new HashMap<>();
        boolean claimsOn = settings.claimsOn();
        java.time.Duration window = java.time.Duration.ofMinutes(settings.claimShowEarlyMinutes());
        for (BoardTarget t : allRunning) {
            Verdict v = BoardRules.verdict(t, now);
            Verdict before = lastVerdict.put(t.id(), v);
            verdicts.put(t.id(), v);
            befores.put(t.id(), before);
            remember(t.id(), now, BoardRules.judged(t, now));
            boolean shown = v == Verdict.SHOW;
            if (shown != t.onBoard()) {
                targets.setOnBoard(t.id(), shown);
            }
            boolean early = claimsOn && !shown && BoardRules.showEarly(t, now, window);
            if (early) {
                if (before != null && announcedEarly.add(t.id())) {
                    comingUp.put(t.id(), true);
                }
            } else if (shown) {
                if (before != null && before != Verdict.SHOW && before != Verdict.UNKNOWN
                        && !announcedEarly.contains(t.id())) {
                    // Includes targets returning because their contract was resumed.
                    backNow.add(t.id());
                    fromHospital.put(t.id(), before == Verdict.NOT_YET);
                }
            } else {
                announcedEarly.remove(t.id()); // gone again (back in hospital, hidden): the next return pings
            }
        }
        announcedEarly.retainAll(verdicts.keySet()); // forget targets whose contract is over
        forgetFinished(verdicts.keySet(), now);
        for (Tier tier : active) {
            List<BoardTarget> list = byTier.getOrDefault(tier.id(), List.of());
            Board board = build(tier, list, now, soonByTier.getOrDefault(tier.id(), List.of()));
            List<BoardTarget> back = new ArrayList<>();
            for (BoardTarget t : list) {
                if (backNow.contains(t.id()) || comingUp.containsKey(t.id())) {
                    back.add(t);
                }
            }
            back.removeIf(t -> openClaims.containsKey(t.id())); // someone already holds it: no ping
            for (BoardTarget t : list) {
                // A claim ran out without a hit: the target is free for everyone, so ping.
                if (sweep.expired().contains(t.id()) && BoardRules.verdict(t, now) == Verdict.SHOW
                        && back.stream().noneMatch(x -> x.id() == t.id())) {
                    back.add(t);
                }
            }
            if (!back.isEmpty()) {
                Map<Long, Long> est = bsp.estimates(back.stream().map(BoardTarget::tornId).toList());
                pings.targetsBack(tier, back.stream().map(t -> new PingService.Back(t, est.get(t.tornId()),
                        fromHospital.getOrDefault(t.id(), false), comingUp.containsKey(t.id())
                        ? BoardRules.hittableAt(t, now) : null)).toList());
            }
            updateOpenPages(board, now);
            if (tier.channelId() != null && tier.boardMessageId() != null) {
                List<Long> pages = pageIdsOf(tier.id());
                int inChannel = 1 + pages.size();
                MessageEditData data = editData(board, inChannel);
                updater.request("board:" + tier.id(), () -> Optional.of(
                        new MessageUpdater.Edit(tier.channelId(), tier.boardMessageId(), data)));
                for (int i = 0; i < pages.size(); i++) {
                    long pageId = pages.get(i);
                    MessageEditData pageData = pageEditData(board, i + 2);
                    updater.request("board:" + tier.id() + ":" + (i + 2), () -> Optional.of(
                            new MessageUpdater.Edit(tier.channelId(), pageId, pageData)));
                }
            }
        }
        drawTestBoard(allRunning.stream().filter(BoardTarget::test).toList(),
                allStarting.stream().filter(BoardTarget::test).toList(), now);
    }

    // ------------------------------------------------------------------ the test board (scope doc 11.1)

    /** The test board's stand-in tier: never a real tier id, so nothing else treats it as one. */
    public static final int TEST_TIER_ID = -1;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.familyx.mercbot.discord.Layout layout;

    private static List<BoardTarget> real(List<BoardTarget> list) {
        return list.stream().filter(t -> !t.test()).toList();
    }

    /** The test board's tier: every test contract, whatever its tier, claimable by testers. */
    public Tier testTier() {
        Long channel = layout == null ? null : layout.get(com.familyx.mercbot.discord.Layout.CH_TEST).orElse(null);
        Long message = layout == null ? null : layout.get(com.familyx.mercbot.discord.Layout.MSG_TEST_BOARD).orElse(null);
        return new Tier(TEST_TIER_ID, "🧪 Test", 0, 0xA78BFA, false, false, false, null, channel, message, true, false, 0);
    }

    /** The test board as it stands now (test contracts' targets only). */
    public Board testBoard(List<BoardTarget> running, List<BoardTarget> starting, Instant now) {
        return build(testTier(), running, now, starting);
    }

    private void drawTestBoard(List<BoardTarget> running, List<BoardTarget> starting, Instant now) {
        Tier tier = testTier();
        if (tier.channelId() == null || tier.boardMessageId() == null) {
            return;
        }
        // One message, no page messages: plenty for testing (the rows past the first page aren't drawn).
        MessageEditData data = editData(testBoard(running, starting, now), 100);
        updater.request("board:test", () -> Optional.of(new MessageUpdater.Edit(tier.channelId(), tier.boardMessageId(), data)));
    }

    /** Posts the test board in #merc-test if it isn't there; returns its message id. */
    public long ensureTestBoard(TextChannel channel) {
        Tier tier = testTier();
        if (tier.boardMessageId() != null) {
            try {
                Message m = channel.retrieveMessageById(tier.boardMessageId()).complete();
                if (m.isUsingComponentsV2()) {
                    return m.getIdLong();
                }
            } catch (ErrorResponseException e) {
                if (e.getErrorResponse() != ErrorResponse.UNKNOWN_MESSAGE) {
                    throw e;
                }
            }
        }
        Board empty = new Board(tier, List.of(), List.of(), 0, Map.of(), settings.claimsOn(), Map.of(), 0);
        long id = channel.sendMessage(new MessageCreateBuilder().useComponentsV2().setComponents(draw(empty, 100)).build())
                .complete().getIdLong();
        hashes.remember(id, editData(empty, 100));
        return id;
    }

    /**
     * Running targets by the board(s) they show on: their contract's tier, plus the lower tier a
     * revivable Gold target is billed at (it's the same row, so one claim covers both boards).
     */
    private Map<Integer, List<BoardTarget>> byTier(List<BoardTarget> running, List<Tier> active) {
        return moveOverrides(byTier(running, active, targets.mercMeContracts()), running, active);
    }

    /** A Stricken (Gold) override shows on that tier's board only, not on its contract's. */
    private Map<Integer, List<BoardTarget>> moveOverrides(Map<Integer, List<BoardTarget>> byTier, List<BoardTarget> running,
                                                          List<Tier> active) {
        Map<Long, Integer> moved = targets.overrideTiers();
        if (moved.isEmpty()) {
            return byTier;
        }
        for (BoardTarget t : running) {
            Integer to = moved.get(t.id());
            if (to == null || active.stream().noneMatch(x -> x.id() == to)) {
                continue;
            }
            byTier.values().forEach(l -> l.removeIf(x -> x.id() == t.id()));
            byTier.computeIfAbsent(to, k -> new ArrayList<>()).add(t);
        }
        return byTier;
    }

    private static Map<Integer, List<BoardTarget>> byTier(List<BoardTarget> running, List<Tier> active,
                                                          java.util.Set<Long> mercMe) {
        Map<Integer, List<BoardTarget>> byTier = new HashMap<>();
        for (BoardTarget t : running) {
            byTier.computeIfAbsent(t.tierId(), k -> new ArrayList<>()).add(t);
            BoardRules.alsoOn(t, active, mercMe.contains(t.contractId()))
                    .ifPresent(lower -> byTier.computeIfAbsent(lower.id(), k -> new ArrayList<>()).add(t));
        }
        return byTier;
    }

    /** The board for one tier, from its running targets. */
    public Board build(Tier tier, List<BoardTarget> list, Instant now) {
        return build(tier, list, now, startingSoon(tier));
    }

    /** As above, with the tier's targets of contracts starting within 15 minutes already to hand. */
    Board build(Tier tier, List<BoardTarget> list, Instant now, List<BoardTarget> soon) {
        boolean claimsOn = settings.claimsOn();
        java.time.Duration window = java.time.Duration.ofMinutes(settings.claimShowEarlyMinutes());
        List<BoardTarget> shown = new ArrayList<>();
        java.util.Set<Long> early = new java.util.HashSet<>();
        Map<Verdict, Integer> hidden = new EnumMap<>(Verdict.class);
        java.util.Set<Long> comingOut = new java.util.HashSet<>(); // target players, once each
        // Contracts starting soon count too. With claims on, their targets who'll be hittable at the
        // start are on the board already, claimable, so mercs can line up for the start.
        for (BoardTarget t : soon) {
            if (BoardRules.comingOut(t, now, COMING_OUT)) {
                comingOut.add(t.tornId());
            }
            if (claimsOn && BoardRules.preStart(t, now)) {
                shown.add(t);
                early.add(t.id());
            }
        }
        for (BoardTarget t : list) {
            Verdict v = BoardRules.verdict(t, now);
            if (BoardRules.comingOut(t, now, COMING_OUT)) {
                comingOut.add(t.tornId());
            }
            if (v == Verdict.SHOW) {
                shown.add(t);
            } else if (claimsOn && BoardRules.showEarly(t, now, window)) {
                shown.add(t); // coming out soon: claimable, Attack greyed out
                early.add(t.id());
            } else if (v.hiddenByConditions()) {
                hidden.merge(v, 1, Integer::sum);
            }
        }
        // Contract priority first, then the strongest targets (highest BSP estimate); no estimate goes last.
        Map<Long, Long> estimates = bsp.estimates(shown.stream().map(BoardTarget::tornId).toList());
        Map<Long, ClaimRepository.OpenClaim> held = claimsOn ? openClaims : Map.of();
        List<Row> all = new ArrayList<>(shown.stream().map(t -> new Row(t, estimates.get(t.tornId()),
                early.contains(t.id()), held.get(t.id()))).toList());
        // Targets of contracts that haven't started go after everything that's running.
        all.sort(Comparator.comparing((Row r) -> notStarted(r.target(), now))
                .thenComparing(Comparator.comparingInt((Row r) -> r.target().priority()).reversed())
                .thenComparing(Row::bsp, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(r -> r.target().contractCreated(), Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(r -> r.target().name() == null ? "" : r.target().name().toLowerCase()));
        int perPage = claimsOn ? MAX_ROWS_CLAIMS : MAX_ROWS;
        List<Row> rows = all.subList(0, Math.min(perPage, all.size()));
        Map<Long, String> borrowed = new HashMap<>();
        for (Row r : all) {
            if (tier.id() != TEST_TIER_ID && r.target().tierId() != tier.id()) {
                tiers.find(r.target().tierId()).ifPresent(own -> borrowed.put(r.target().id(), own.name()));
            }
        }
        return new Board(tier, List.copyOf(rows), List.copyOf(all), all.size() - rows.size(), hidden, claimsOn,
                Map.copyOf(borrowed), comingOut.size());
    }

    // ------------------------------------------------------------------ drawing

    public static MessageEditData editData(Board b) {
        return editData(b, 1);
    }

    /** The board message when {@code inChannel} messages (board + pages) show rows in the channel. */
    public static MessageEditData editData(Board b, int inChannel) {
        return new MessageEditBuilder().useComponentsV2().setComponents(draw(b, inChannel)).build();
    }

    /** Page message {@code page} (2 = rows 11-20) under the board. */
    public static MessageEditData pageEditData(Board b, int page) {
        return new MessageEditBuilder().useComponentsV2().setComponents(drawChannelPage(b, page)).build();
    }

    /**
     * A page message under the board: the next 10 rows in the tier's colour, or a near-invisible
     * line when the board doesn't reach it. It stays in place either way, so nothing below moves.
     */
    static List<MessageTopLevelComponent> drawChannelPage(Board b, int page) {
        int from = (page - 1) * b.perPage();
        if (from >= b.all().size()) {
            return List.of(TextDisplay.of(EMPTY_PAGE));
        }
        List<Row> rows = b.all().subList(from, Math.min(from + b.perPage(), b.all().size()));
        List<ContainerChildComponent> parts = new ArrayList<>();
        parts.add(TextDisplay.of("-# **" + b.tier().name().toUpperCase() + " CONTRACTS · " + (from + 1) + "–"
                + (from + rows.size()) + " OF " + b.all().size() + "**"));
        parts.add(Separator.createDivider(Separator.Spacing.SMALL));
        Instant now = Instant.now();
        for (Row r : rows) {
            addRow(parts, b, r, now);
        }
        return List.of(Container.of(parts).withAccentColor(b.tier().colour()));
    }

    static List<MessageTopLevelComponent> draw(Board b) {
        return draw(b, 1);
    }

    static List<MessageTopLevelComponent> draw(Board b, int inChannel) {
        Tier tier = b.tier();
        List<ContainerChildComponent> parts = new ArrayList<>();
        int n = b.rows().size() + b.more();
        String header = "-# **" + tier.name().toUpperCase() + " CONTRACTS**\n"
                + (n == 0 ? "## " + Panels.tierIcon(tier) + "  No targets right now\n" + comingOutLine(b).stripTrailing()
                : "## " + Panels.tierIcon(tier) + "  " + n + (n == 1 ? " target" : " targets") + " on the board\n"
                + comingOutLine(b)
                + (b.claims() ? "-# Claim a target before it's hittable · Click a name to attack in Torn"
                : "-# Click a name to attack in Torn"))
                + (tier.perkOrStricken() ? "\n-# ⚡ No hosp perk in your faction? Use Stricken on "
                + tier.name() + " targets, or the hit is billed at a lower tier." : "");
        parts.add(TextDisplay.of(header));
        if (!b.rows().isEmpty()) {
            parts.add(Separator.createDivider(Separator.Spacing.SMALL));
            Instant now = Instant.now();
            for (Row r : b.rows()) {
                addRow(parts, b, r, now);
            }
        }
        int inChannelRows = b.perPage() * Math.max(1, inChannel);
        if (n > inChannelRows) {
            // The rest, past the page messages below, on the private pages.
            int first = inChannel + 1;
            parts.add(ActionRow.of(Button.secondary(CustomId.of("board", "page", tier.id(), first),
                    (inChannel == 1 ? "See all " + n : "See the other " + (n - inChannelRows))
                            + " (page " + first + " of " + b.pages() + ") ▶").withEmoji(Emoji.fromUnicode("📄"))));
        }
        return List.of(Container.of(parts).withAccentColor(tier.colour()));
    }

    /**
     * One row; the target's name opens their attack page. On the right: Claim while the target is
     * coming up (claims on), then the claimer's name for as long as the claim lasts (the claimer
     * presses it to unclaim). No button otherwise.
     */
    private static void addRow(List<ContainerChildComponent> parts, Board b, Row r, Instant now) {
        Button button = null;
        if (r.claim() != null) {
            button = Button.secondary(CustomId.of("claim", "held", r.target().id()), claimLabel(r.claim(), now))
                    .withEmoji(Emoji.fromUnicode("🔒"));
        } else if (b.claims() && r.early()) {
            button = Button.primary(CustomId.of("claim", "take", r.target().id()), "Claim")
                    .withEmoji(Emoji.fromUnicode("🔒"));
        }
        TextDisplay text = TextDisplay.of(rowText(b, r, now));
        parts.add(button == null ? text : Section.of(button, text));
    }

    /** The claimer, plus the time left on the lock once it's running ("Hoezey · 3m left"). */
    public static String claimLabel(ClaimRepository.OpenClaim c, Instant now) {
        String name = ClaimService.name(c);
        if (!c.started(now) || c.expiresAt() == null) {
            return cap(name, 80);
        }
        long secs = java.time.Duration.between(now, c.expiresAt()).getSeconds();
        String left = secs < 60 ? "<1m left" : ((secs + 59) / 60) + "m left";
        return cap(name, 80 - left.length() - 3) + " · " + left;
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, Math.max(1, max - 1)) + "…";
    }

    public static String rowText(Board b, Row r, Instant now) {
        Tier tier = b.tier();
        BoardTarget t = r.target();
        String borrowedFrom = b.borrowed().get(t.id());
        boolean gold = tier.requiresStricken();
        boolean revivableOnGold = gold && Boolean.TRUE.equals(t.revivable()) && t.conditions().allowRevivable();
        String name = t.name() == null ? "Player " + t.tornId() : t.name();
        boolean claimed = r.claim() != null;
        // Claimed rows: 🔒 first, the name hidden behind a spoiler (a click to reveal, then the link),
        // and the whole row in small grey text so it reads as taken.
        String link = attackLink(name, t.tornId());
        // Line 1: who. Line 2: what to do (attack, Stricken). Line 3: when, small.
        String line1 = (claimed ? "🔒 ||" + link + "||" : link) + " [" + t.tornId() + "]"
                + (t.level() == null ? "" : " · Lv " + t.level()) + " · BSP **" + BspService.format(r.bsp()) + "** · "
                + contractLabel(t);
        List<String> what = new ArrayList<>();
        what.add(attackLabel(t));
        if (t.hasOverride()) {
            what.add("📌 **Requester Override** (1 hit)");
            if (gold) {
                what.add("⚡ **Stricken Required**"); // overrides on Gold always need Stricken
            }
        } else if (revivableOnGold) {
            what.add("🔴 **Don't Use Stricken** (billed at Silver)");
        } else if (gold) {
            what.add("⚡ **Stricken Required**");
        }
        if (borrowedFrom != null) {
            what.add("🥇 **" + borrowedFrom + " contract · billed at " + tier.name() + "**");
        }
        List<String> when = new ArrayList<>();
        if (r.early() && notStarted(t, now)) {
            when.add("⏰ contract starts <t:" + t.startsAt().getEpochSecond() + ":R>");
        } else if (r.early()) {
            if ("Traveling".equals(t.lastState())) {
                when.add("✈️ " + (t.statusDetails() == null ? "Flying" : t.statusDetails()) + ", lands <t:"
                        + BoardRules.hittableAt(t, now).getEpochSecond() + ":R>");
            } else {
                String where = "Hospital".equals(t.lastState()) ? "🏥 " : "Jail".equals(t.lastState()) ? "⛓️ " : "⚔️ ";
                when.add(where + "hittable <t:" + BoardRules.hittableAt(t, now).getEpochSecond() + ":R>");
            }
        } else {
            when.add("✅ hittable now · " + BoardRules.activity(t, now));
        }
        if ("Abroad".equals(t.lastState())) {
            when.add("🌴 **" + (t.statusDetails() == null ? "Abroad" : t.statusDetails()) + "**: fly there to attack");
        }
        if (t.hitsRequired() != null && t.hitsRequired() > 1) {
            when.add((t.hitsRequired() - t.hitsDone()) + " hits left");
        }
        when.add(t.ref());
        String p = claimed ? "-# " : "";
        return p + line1 + "\n" + p + String.join(" · ", what) + "\n-# " + String.join(" · ", when);
    }

    /** The player's name in bold, linking to their Torn attack page (board rows). */
    public static String attackLink(String name, long tornId) {
        return "[**" + linkText(name) + "**](" + ATTACK_URL + tornId + ")";
    }

    /** The player's name in bold, linking to their Torn profile. */
    public static String profileLink(String name, long tornId) {
        return "[**" + linkText(name) + "**](https://www.torn.com/profiles.php?XID=" + tornId + ")";
    }

    private static final char ZWSP = '\u200B';

    /**
     * A name made safe inside a link's text. Discord shows backslash escapes there literally
     * ("Avryll\\_Evelyn"), so nothing is escaped. Instead, a markdown character that could start or
     * end formatting gets an invisible zero-width space beside it: underscores and asterisks at the
     * start or end of a word, a tilde or pipe pair, and brackets (which would end the link text).
     */
    public static String linkText(String name) {
        StringBuilder out = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            boolean edge = i == 0 || i == name.length() - 1
                    || !Character.isLetterOrDigit(name.charAt(i - 1)) || !Character.isLetterOrDigit(name.charAt(i + 1));
            switch (ch) {
                case '_', '*' -> {
                    if (ch == '*' || edge) {
                        out.append(ZWSP).append(ch).append(ZWSP);
                    } else {
                        out.append(ch); // inside a word: Discord leaves it alone
                    }
                }
                case '~', '|', '`', '[', ']', '\\' -> out.append(ZWSP).append(ch).append(ZWSP);
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    /** The attack the contract wants. Mug is bold: finishing with Hospitalize instead doesn't count. */
    static String attackLabel(BoardTarget t) {
        return t.attack() == com.familyx.mercbot.request.Choices.Attack.MUG ? "💰 **Mug**" : "🏥 Hospitalize";
    }

    static String contractLabel(BoardTarget t) {
        if (t.factionTarget()) {
            return t.targetFactionName() == null ? "Faction" : t.targetFactionName();
        }
        return t.targetCount() <= 1 ? "Single-target contract" : t.targetCount() + "-player contract";
    }

    /** Targets of contracts starting within 15 minutes that show on this tier's board (as running ones do). */
    private List<BoardTarget> startingSoon(Tier tier) {
        try {
            return byTier(real(targets.startingWithin(COMING_OUT)), tiers.findActive()).getOrDefault(tier.id(), List.of());
        } catch (Exception e) {
            return List.of();
        }
    }

    static boolean notStarted(BoardTarget t, Instant now) {
        return t.startsAt() != null && t.startsAt().isAfter(now);
    }

    /** How far ahead the board's "coming out" line looks. */
    static final java.time.Duration COMING_OUT = java.time.Duration.ofMinutes(15);

    /** Under the board's title: big when someone's due out, a quiet line when nobody is. */
    static String comingOutLine(Board b) {
        int c = b.comingOut();
        return c == 0 ? "-# ⏳ Nobody coming out in the next 15 minutes\n"
                : "### ⏳  " + c + " coming out in the next 15 minutes\n";
    }

    static String footer(Board b) {
        List<String> lines = new ArrayList<>();
        Map<Verdict, String> labels = new LinkedHashMap<>();
        labels.put(Verdict.HIDDEN_REVIVABLE, "revivable");
        labels.put(Verdict.HIDDEN_ONLINE, "online (contract wants offline)");
        labels.put(Verdict.HIDDEN_OFFLINE, "offline (contract wants online)");
        labels.put(Verdict.HIDDEN_EARLY_DISCHARGE, "early discharge");
        labels.put(Verdict.HIDDEN_TRAVELLING, "abroad or travelling");
        List<String> parts = new ArrayList<>();
        labels.forEach((v, label) -> {
            int c = b.hidden().getOrDefault(v, 0);
            if (c > 0) {
                parts.add(c + " " + label);
            }
        });
        if (!parts.isEmpty()) {
            lines.add("Hidden by conditions: " + String.join(" · ", parts));
        }
        return lines.isEmpty() ? "" : "-# " + String.join("\n-# ", lines);
    }

    /** The board for one tier as it stands right now (for a merc's private pages). */
    public Board boardFor(int tierId) {
        Tier tier = tiers.find(tierId).orElse(null);
        if (tier == null) {
            return null;
        }
        List<BoardTarget> list = byTier(real(targets.running()), tiers.findActive()).getOrDefault(tierId, List.of());
        return build(tier, list, Instant.now());
    }

    /** Remembers a "See all" page so it keeps up with the board (replaces any earlier record of it). */
    public void trackPage(long messageId, int tierId, int page, net.dv8tion.jda.api.interactions.InteractionHook hook,
                          Board drawnFrom, Instant asOf) {
        openPages.put(messageId, new OpenPage(tierId, page, hook, Instant.now().plus(PAGE_LIVE_FOR),
                pageText(drawnFrom, page, asOf)));
    }

    /** Re-draws the open pages of this board whose content changed since they were last drawn. */
    private void updateOpenPages(Board board, Instant now) {
        openPages.entrySet().removeIf(e -> !e.getValue().until().isAfter(now));
        for (Map.Entry<Long, OpenPage> e : openPages.entrySet()) {
            OpenPage open = e.getValue();
            if (open.tierId() != board.tier().id()) {
                continue;
            }
            String text = pageText(board, open.page(), now);
            if (text.equals(open.lastDrawn())) {
                continue;
            }
            long messageId = e.getKey();
            openPages.put(messageId, open.drawn(text));
            open.hook().editOriginalComponents(drawPage(board, open.page(), now)).useComponentsV2()
                    .queue(null, failed -> openPages.remove(messageId)); // dismissed or expired
        }
    }

    /** What a page shows, without its timestamp, to tell whether it needs re-drawing. */
    private static String pageText(Board b, int page, Instant asOf) {
        int p = Math.max(1, Math.min(page, b.pages()));
        int from = (p - 1) * b.perPage();
        StringBuilder sb = new StringBuilder().append(p).append('/').append(b.pages()).append('/').append(b.all().size());
        for (Row r : b.all().subList(Math.min(from, b.all().size()), Math.min(from + b.perPage(), b.all().size()))) {
            sb.append('\n').append(rowText(b, r, asOf));
        }
        return sb.toString();
    }

    /** One private page of a board: rows {@code (page-1)*10} onwards, with page buttons. */
    public static List<MessageTopLevelComponent> drawPage(Board b, int page, Instant asOf) {
        Tier tier = b.tier();
        int pages = b.pages();
        int p = Math.max(1, Math.min(page, pages));
        int from = (p - 1) * b.perPage();
        List<Row> rows = b.all().subList(Math.min(from, b.all().size()), Math.min(from + b.perPage(), b.all().size()));
        List<ContainerChildComponent> parts = new ArrayList<>();
        String header = "-# **" + tier.name().toUpperCase() + " CONTRACTS · PAGE " + p + " OF " + pages + "**\n"
                + (rows.isEmpty() ? "### No targets on this page"
                : "### Targets " + (from + 1) + "–" + (from + rows.size()) + " of " + b.all().size())
                + "\n-# As of " + java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss").withZone(java.time.ZoneOffset.UTC)
                .format(asOf) + " TCT · updates automatically";
        parts.add(TextDisplay.of(header));
        if (!rows.isEmpty()) {
            parts.add(Separator.createDivider(Separator.Spacing.SMALL));
            for (Row r : rows) {
                addRow(parts, b, r, asOf);
            }
        }
        Button prev = Button.secondary(CustomId.of("board", "prev", tier.id(), p - 1), "Page " + (p - 1))
                .withEmoji(Emoji.fromUnicode("◀️"));
        Button next = Button.secondary(CustomId.of("board", "next", tier.id(), p + 1), "Page " + (p + 1))
                .withEmoji(Emoji.fromUnicode("▶️"));
        parts.add(ActionRow.of(
                p > 1 ? prev : Button.secondary(CustomId.of("board", "prev", tier.id(), 1), "Page 1")
                        .withEmoji(Emoji.fromUnicode("◀️")).asDisabled(),
                Button.primary(CustomId.of("board", "refresh", tier.id(), p), "Refresh").withEmoji(Emoji.fromUnicode("🔄")),
                p < pages ? next : Button.secondary(CustomId.of("board", "next", tier.id(), pages), "Page " + pages)
                        .withEmoji(Emoji.fromUnicode("▶️")).asDisabled()));
        return List.of(Container.of(parts).withAccentColor(tier.colour()));
    }

    // ------------------------------------------------------------------ setup

    private List<Long> pageIdsOf(int tierId) {
        return pageIds.computeIfAbsent(tierId, tiers::boardPageIds);
    }

    /**
     * Makes sure the tier channel has its board and page messages, in the newer layout, as one block:
     * the board, then each page message straight after it. If anything is missing, out of date or out of
     * order (say a ping slipped in between), the whole block is posted again at the bottom and the old
     * one deleted, once. Returns the board message's id; the page ids are saved with the tier.
     */
    public long ensureBoard(TextChannel channel, Tier tier) {
        Board empty = new Board(tier, List.of(), List.of(), 0, Map.of(), settings.claimsOn(), Map.of(), 0);
        List<Long> pages = tiers.boardPageIds(tier.id());
        if (tier.boardMessageId() != null && blockInPlace(channel, tier.boardMessageId(), pages)) {
            pageIds.put(tier.id(), pages);
            return tier.boardMessageId();
        }
        // Rebuild: the old messages go, a fresh block goes at the bottom.
        java.util.List<Long> old = new ArrayList<>(pages);
        if (tier.boardMessageId() != null) {
            old.add(0, tier.boardMessageId());
        }
        for (long id : old) {
            try {
                channel.deleteMessageById(id).complete();
            } catch (ErrorResponseException e) {
                if (e.getErrorResponse() != ErrorResponse.UNKNOWN_MESSAGE) {
                    throw e;
                }
            }
        }
        MessageEditData data = editData(empty, CHANNEL_MESSAGES);
        long id = channel.sendMessage(new MessageCreateBuilder().useComponentsV2()
                .setComponents(draw(empty, CHANNEL_MESSAGES)).build()).complete().getIdLong();
        hashes.remember(id, data);
        List<Long> fresh = new ArrayList<>();
        for (int page = 2; page <= CHANNEL_MESSAGES; page++) {
            MessageEditData pageData = pageEditData(empty, page);
            long pageId = channel.sendMessage(new MessageCreateBuilder().useComponentsV2()
                    .setComponents(drawChannelPage(empty, page)).build()).complete().getIdLong();
            hashes.remember(pageId, pageData);
            fresh.add(pageId);
        }
        tiers.setBoardPageIds(tier.id(), fresh);
        pageIds.put(tier.id(), List.copyOf(fresh));
        return id;
    }

    /** The board exists in the newer layout and the right number of page messages follow it, in order. */
    private boolean blockInPlace(TextChannel channel, long boardId, List<Long> pages) {
        if (pages.size() != CHANNEL_MESSAGES - 1) {
            return false;
        }
        try {
            Message m = channel.retrieveMessageById(boardId).complete();
            if (!m.isUsingComponentsV2()) {
                return false;
            }
            List<Long> after = channel.getHistoryAfter(boardId, pages.size()).complete().getRetrievedHistory()
                    .stream().map(Message::getIdLong).sorted().toList();
            return after.equals(pages.stream().sorted().toList()) && after.equals(pages);
        } catch (ErrorResponseException e) {
            if (e.getErrorResponse() == ErrorResponse.UNKNOWN_MESSAGE) {
                return false;
            }
            throw e;
        }
    }
}
