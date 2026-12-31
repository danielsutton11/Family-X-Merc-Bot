package com.familyx.mercbot.board;

import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.bsp.BspService;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.MercRepository.Merc;
import com.familyx.mercbot.merc.PingSettings;
import com.familyx.mercbot.merc.RoleSync;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.MessageTopLevelComponent;
import net.dv8tion.jda.api.components.container.Container;
import net.dv8tion.jda.api.components.textdisplay.TextDisplay;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Pings in the tier channels (scope doc 5.3): a card when a contract starts and a card when a
 * target comes back. Only mercs whose Pings setting allows it are mentioned, pings within the
 * grouping window are combined, and each ping removes itself after a minute.
 */
@Service
public class PingService {

    private static final Logger log = LoggerFactory.getLogger(PingService.class);
    private static final long DELETE_AFTER_SECONDS = 60;
    private static final int MAX_ROWS = 10;

    /** A target that came back, with how to word it; {@code hittableAt} is set when it's only coming up. */
    public record Back(BoardTarget target, Long bsp, boolean fromHospital, Instant hittableAt) {
        boolean comingUp() {
            return hittableAt != null;
        }
    }

    private final ObjectProvider<JDA> jda;
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProvider<com.familyx.mercbot.discord.ChannelCards> cards;
    private final MercRepository mercs;
    private final RoleSync roles;
    private final TierRepository tiers;
    private final BspService bsp;
    private final com.familyx.mercbot.settings.BotSettings settings;
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProvider<com.familyx.mercbot.discord.Layout> layout;
    private final Map<Integer, Instant> lastSent = new ConcurrentHashMap<>();
    private final Map<Integer, List<Back>> pending = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    public PingService(ObjectProvider<JDA> jda, MercRepository mercs, RoleSync roles, TierRepository tiers,
                       BspService bsp, com.familyx.mercbot.settings.BotSettings settings) {
        this.bsp = bsp;
        this.settings = settings;
        this.jda = jda;
        this.mercs = mercs;
        this.roles = roles;
        this.tiers = tiers;
    }

    // ------------------------------------------------------------------ target back

    /** Targets on this tier's board that just became hittable again. */
    public synchronized void targetsBack(Tier tier, List<Back> back) {
        pending.computeIfAbsent(tier.id(), k -> new ArrayList<>()).addAll(back);
        Instant last = lastSent.get(tier.id());
        Instant now = Instant.now();
        Duration window = Duration.ofMinutes(settings.pingGroupMinutes());
        if (last == null || !last.plus(window).isAfter(now)) {
            scheduler.execute(() -> flush(tier.id())); // off the board thread: may wait for BSP
        } else if (pending.get(tier.id()).size() == back.size()) {
            // First item of a new group: send it when the window ends.
            long delay = Duration.between(now, last.plus(window)).toMillis();
            scheduler.schedule(() -> flush(tier.id()), Math.max(1, delay), TimeUnit.MILLISECONDS);
        }
    }

    private synchronized void flush(int tierId) {
        List<Back> items = pending.remove(tierId);
        if (items == null || items.isEmpty()) {
            return;
        }
        Tier tier = tiers.find(tierId).orElse(null);
        if (tier == null) {
            return;
        }
        lastSent.put(tierId, Instant.now());
        Map<Long, Long> bspFor = this.bsp.estimatesNow(items.stream().map(b -> b.target().tornId()).distinct().toList());
        List<Long> targetBsps = items.stream().map(b -> bspFor.getOrDefault(b.target().tornId(), b.bsp())).toList();
        boolean everyComing = items.stream().allMatch(Back::comingUp);
        String mentions = mentions(tier, everyComing ? PingSettings.Kind.COMING_UP : PingSettings.Kind.TARGETS_BACK,
                targetBsps);
        // A target that came back twice within the window is listed once.
        Map<Long, Back> unique = new java.util.LinkedHashMap<>();
        items.forEach(b -> unique.put(b.target().id(), b));
        List<Back> listed = new ArrayList<>(unique.values());
        send(tier, render(tier, listed, mentions, bspFor), DELETE_AFTER_SECONDS,
                m -> {
                    posted.put(m.getIdLong(), new Posted(m.getChannel().getIdLong(), tier.id(), listed, mentions, bspFor,
                            Instant.now().plusSeconds(DELETE_AFTER_SECONDS)));
                    // Sent just as one of its contracts stopped: take those targets off it too.
                    Instant since = Instant.now().minusSeconds(120);
                    listed.stream().map(b -> b.target().contractId()).distinct()
                            .filter(id -> stoppedAt.getOrDefault(id, Instant.MIN).isAfter(since))
                            .forEach(id -> scheduler.execute(() -> withdraw(id)));
                });
    }

    /** Hittable now: their name links to their Torn profile. Only claimable: plain, so nobody goes to attack too early. */
    static String nameOn(Back b, String name) {
        return b.comingUp() ? "**" + net.dv8tion.jda.api.utils.MarkdownSanitizer.escape(name) + "**"
                : BoardService.profileLink(name, b.target().tornId());
    }

    /** A targets-back / coming-up card for these targets. */
    private List<MessageTopLevelComponent> render(Tier tier, List<Back> items, String mentions, Map<Long, Long> bsp) {
        List<MessageTopLevelComponent> parts = new ArrayList<>();
        if (!mentions.isEmpty()) {
            parts.add(TextDisplay.of(mentions));
        }
        List<Back> sorted = new ArrayList<>(items);
        sorted.sort(java.util.Comparator.comparing((Back b) -> bsp.getOrDefault(b.target().tornId(), b.bsp()),
                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())));
        List<Back> shown = sorted.stream().limit(MAX_ROWS).toList();

        List<net.dv8tion.jda.api.components.container.ContainerChildComponent> rows = new ArrayList<>();
        boolean allComing = items.stream().allMatch(Back::comingUp);
        String are = items.size() == 1 ? "1 target is" : items.size() + " targets are";
        String count = items.size() == 1 ? "1 target" : items.size() + " targets";
        rows.add(TextDisplay.of(allComing
                ? "-# **TARGETS COMING UP · @" + tier.name().toUpperCase() + "**\n### " + Panels.tierIcon(tier) + "  " + are
                + " coming up\n-# Claim them on the board before they're hittable"
                : "-# **TARGETS BACK · @" + tier.name().toUpperCase() + "**\n### " + Panels.tierIcon(tier) + "  " + count
                + " now on the board\n-# " + (items.stream().anyMatch(Back::comingUp)
                ? "Attack them from the board, or claim the ones coming up" : "Attack them from the board")));
        Instant now = Instant.now();
        for (Back b : shown) {
            BoardTarget t = b.target();
            String name = t.name() == null ? "Player " + t.tornId() : t.name();
            String where = "Hospital".equals(t.lastState()) ? "🏥 " : "Jail".equals(t.lastState()) ? "⛓️ " : "⚔️ ";
            String line3 = b.comingUp()
                    ? t.ref() + " · " + where + "hittable <t:" + b.hittableAt().getEpochSecond() + ":R>"
                    + (t.hitsRequired() == null ? "" : " · " + (t.hitsRequired() - t.hitsDone()) + " hits left")
                    : t.ref() + " · " + (b.fromHospital() ? "out of hospital" : "now on the board") + " · "
                    + BoardRules.activity(t, now)
                    + (t.hitsRequired() == null ? "" : " · " + (t.hitsRequired() - t.hitsDone()) + " hits left");
            rows.add(TextDisplay.of(
                    nameOn(b, name) + " [" + t.tornId() + "]" + (t.level() == null ? "" : " · Level " + t.level())
                            + "\nBSP **" + BspService.format(bsp.getOrDefault(t.tornId(), b.bsp())) + "** · "
                            + BoardService.contractLabel(t) + "\n-# " + line3));
        }
        if (items.size() > MAX_ROWS) {
            rows.add(TextDisplay.of("-# +" + (items.size() - MAX_ROWS) + " more: see the board"));
        }
        parts.add(Container.of(rows).withAccentColor(tier.colour()));
        return parts;
    }

    // ------------------------------------------------------------------ paused or ended

    /** A targets ping already in a tier channel, kept until it deletes itself so it can be withdrawn. */
    private record Posted(long channelId, int tierId, List<Back> items, String mentions, Map<Long, Long> bsp,
                          Instant until) { }

    private final Map<Long, Posted> posted = new ConcurrentHashMap<>();
    private final Map<Long, Instant> stoppedAt = new ConcurrentHashMap<>();

    /**
     * A contract was paused or ended: its targets come out of pings still waiting to be sent and
     * pings already up (deleted when nothing else is left on them), so nobody hits from a stale
     * ping. Returns the tiers whose channels had one of its targets in a ping.
     */
    public synchronized Set<Integer> withdraw(long contractId) {
        Instant stoppedNow = Instant.now();
        stoppedAt.values().removeIf(t -> t.isBefore(stoppedNow.minus(Duration.ofDays(1)))); // long over
        stoppedAt.put(contractId, stoppedNow);
        Set<Integer> touched = new java.util.HashSet<>();
        pending.forEach((tierId, list) -> {
            if (list.removeIf(b -> b.target().contractId() == contractId)) {
                touched.add(tierId);
            }
        });
        Instant now = Instant.now();
        posted.values().removeIf(p -> !p.until().isAfter(now));
        JDA api = jda.getIfAvailable();
        for (Map.Entry<Long, Posted> e : new ArrayList<>(posted.entrySet())) {
            Posted p = e.getValue();
            if (p.items().stream().noneMatch(b -> b.target().contractId() == contractId)) {
                continue;
            }
            touched.add(p.tierId());
            List<Back> left = p.items().stream().filter(b -> b.target().contractId() != contractId).toList();
            TextChannel channel = api == null ? null : api.getTextChannelById(p.channelId());
            Tier tier = tiers.find(p.tierId()).orElse(null);
            if (channel == null || tier == null) {
                posted.remove(e.getKey());
                continue;
            }
            if (left.isEmpty()) {
                posted.remove(e.getKey());
                channel.deleteMessageById(e.getKey()).queue(null, ignored -> { });
            } else {
                posted.put(e.getKey(), new Posted(p.channelId(), p.tierId(), left, p.mentions(), p.bsp(), p.until()));
                channel.editMessageById(e.getKey(), new net.dv8tion.jda.api.utils.messages.MessageEditBuilder()
                        .useComponentsV2().setComponents(render(tier, left, p.mentions(), p.bsp()))
                        .setAllowedMentions(EnumSet.noneOf(Message.MentionType.class)).build())
                        .queue(null, ignored -> { });
            }
        }
        return touched;
    }

    /** Resumed: its targets can be pinged again. */
    public void resumed(long contractId) {
        stoppedAt.remove(contractId);
    }

    /** Tells a tier's mercs a contract was paused or ended. Removed after 10 minutes. */
    public void stopped(Tier tier, String ref, String title, boolean ended, String graceUntil, String detail) {
        List<MessageTopLevelComponent> parts = new ArrayList<>();
        String mentions = mentions(tier, PingSettings.Kind.NEW_CONTRACT, List.of());
        if (!mentions.isEmpty()) {
            parts.add(TextDisplay.of(mentions));
        }
        parts.add(Container.of(TextDisplay.of("-# **" + (ended ? "CONTRACT ENDED" : "CONTRACT PAUSED") + " · @"
                        + tier.name().toUpperCase() + "**\n### " + (ended ? "⏹️  " : "⏸️  ") + ref + " · " + title
                        + "\n" + (ended ? "It's over." : "Off the boards until it's resumed.")
                        + " Attacks started by " + graceUntil + " TCT still count; don't start new ones after that."
                        + (detail == null || detail.isBlank() ? "" : "\n-# " + detail)))
                .withAccentColor(Panels.WARN));
        send(tier, parts, 600);
    }

    // ------------------------------------------------------------------ new contract

    public void newContract(Tier tier, String ref, String title, String details) {
        List<MessageTopLevelComponent> parts = new ArrayList<>();
        String mentions = mentions(tier, PingSettings.Kind.NEW_CONTRACT, List.of());
        if (!mentions.isEmpty()) {
            parts.add(TextDisplay.of(mentions));
        }
        parts.add(Container.of(TextDisplay.of("-# **NEW CONTRACT · @" + tier.name().toUpperCase() + "**\n### "
                        + Panels.tierIcon(tier) + "  " + ref + " · " + title + "\n-# " + details))
                .withAccentColor(tier.colour()));
        send(tier, parts);
    }

    /** A contract starts soon: pings the tier's mercs (same people as a new-contract ping). */
    public void startsSoon(Tier tier, String ref, String title, String details, long secondsToStart) {
        List<MessageTopLevelComponent> parts = new ArrayList<>();
        String mentions = mentions(tier, PingSettings.Kind.STARTING_SOON, List.of());
        if (!mentions.isEmpty()) {
            parts.add(TextDisplay.of(mentions));
        }
        parts.add(Container.of(TextDisplay.of("-# **STARTING SOON · @" + tier.name().toUpperCase() + "**\n### ⏰  "
                        + ref + " · " + title + "\n-# " + details))
                .withAccentColor(tier.colour()));
        send(tier, parts, Math.max(60, secondsToStart)); // stays up until the contract starts
    }

    /** One tier's part of the 09:00 round-up: its contracts starting later today, a line each. */
    public record TodaySection(Tier tier, List<String> lines) { }

    /**
     * The 09:00 TCT round-up in #mercs-chat: every tier's contracts starting later today, grouped by
     * tier. Tags the mercs of those tiers who get Starting soon pings, and goes when the last starts.
     */
    public void startingToday(List<TodaySection> sections, long secondsToLastStart) {
        JDA api = jda.getIfAvailable();
        Long channelId = layout.getObject().get(com.familyx.mercbot.discord.Layout.CH_MERCS_CHAT).orElse(null);
        TextChannel channel = api == null || channelId == null ? null : api.getTextChannelById(channelId);
        if (channel == null || sections.isEmpty()) {
            return;
        }
        java.util.LinkedHashSet<Long> who = new java.util.LinkedHashSet<>();
        int count = 0;
        StringBuilder body = new StringBuilder();
        for (TodaySection s : sections) {
            whoToPing(s.tier(), PingSettings.Kind.STARTING_SOON, List.of()).forEach(m -> who.add(m.discordId()));
            count += s.lines().size();
            body.append("\n**").append(Panels.tierIcon(s.tier())).append(" ").append(s.tier().name()).append("**\n")
                    .append(String.join("\n", s.lines())).append("\n");
        }
        List<MessageTopLevelComponent> parts = new ArrayList<>();
        if (!who.isEmpty()) {
            parts.add(TextDisplay.of("-# 🔔 " + String.join(" ", who.stream().map(id -> "<@" + id + ">").toList())));
        }
        parts.add(Container.of(TextDisplay.of("-# **STARTING TODAY**\n### 📅  " + count
                        + (count == 1 ? " contract starts" : " contracts start") + " later today\n" + body
                        + "-# You'll get the usual ping in your tier's channel 15 minutes before each one starts."))
                .withAccentColor(Panels.GOOD));
        send(channel, "starting today", parts, Math.max(60, secondsToLastStart), m -> { });
    }

    // ------------------------------------------------------------------ urgent (scope doc 7.8)

    /** Another merc service is hitting a contract's targets: pings the tier, deleted after 10 minutes. */
    public void urgent(Tier tier, String ref, String title, String body, String footer) {
        List<MessageTopLevelComponent> parts = new ArrayList<>();
        String mentions = mentions(tier, PingSettings.Kind.NEW_CONTRACT, List.of());
        if (!mentions.isEmpty()) {
            parts.add(TextDisplay.of(mentions));
        }
        parts.add(Container.of(TextDisplay.of("-# **⚠️ URGENT · " + ref + " · " + title.toUpperCase() + "**\n### "
                        + "Another merc service is hitting this contract's targets\n" + body + "\n-# " + footer))
                .withAccentColor(Panels.BAD));
        send(tier, parts, 600);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Mercs holding this tier whose settings allow the ping, as mentions. Discord can only ping
     * a whole role or listed people, so the bot lists the people who want it.
     */
    private String mentions(Tier tier, PingSettings.Kind kind, List<Long> targetBsps) {
        List<Merc> who = whoToPing(tier, kind, targetBsps);
        if (kind == PingSettings.Kind.TARGETS_BACK || kind == PingSettings.Kind.COMING_UP) {
            mercs.markTargetPinged(who.stream().map(Merc::tornId).toList()); // their cooldown starts now
        }
        return who.isEmpty() ? "" : "-# 🔔 " + String.join(" ", who.stream().map(m -> "<@" + m.discordId() + ">").toList());
    }

    /** The tier's mercs whose availability and ping settings allow this ping. */
    public List<Merc> whoToPing(Tier tier, PingSettings.Kind kind, List<Long> targetBsps) {
        List<Merc> active = mercs.findActive();
        Map<Long, Set<Integer>> optOuts = mercs.allOptedOut();
        Map<Long, PingSettings> settingsOf = mercs.pingSettings();
        var tierList = tiers.findActive();
        Instant now = Instant.now();
        List<Merc> out = new ArrayList<>();
        for (Merc m : active) {
            PingSettings p = settingsOf.getOrDefault(m.tornId(), PingSettings.DEFAULTS);
            if (!m.available() || !p.shouldPing(kind, now, targetBsps)) {
                continue;
            }
            if (roles.tiersFor(m, tierList, optOuts.getOrDefault(m.tornId(), Set.of())).contains(tier.id())) {
                out.add(m);
            }
        }
        return out;
    }

    private void send(Tier tier, List<MessageTopLevelComponent> parts) {
        send(tier, parts, DELETE_AFTER_SECONDS);
    }

    private void send(Tier tier, List<MessageTopLevelComponent> parts, long deleteAfterSeconds) {
        send(tier, parts, deleteAfterSeconds, m -> { });
    }

    private void send(Tier tier, List<MessageTopLevelComponent> parts, long deleteAfterSeconds,
                      java.util.function.Consumer<Message> sent) {
        JDA api = jda.getIfAvailable();
        TextChannel channel = api == null || tier.channelId() == null ? null : api.getTextChannelById(tier.channelId());
        if (channel == null) {
            return;
        }
        send(channel, tier.name(), parts, deleteAfterSeconds, sent);
    }

    private void send(TextChannel channel, String what, List<MessageTopLevelComponent> parts, long deleteAfterSeconds,
                      java.util.function.Consumer<Message> sent) {
        channel.sendMessage(new MessageCreateBuilder().useComponentsV2().setComponents(parts)
                        .setAllowedMentions(EnumSet.of(Message.MentionType.USER)).build())
                .queue(m -> {
                            sent.accept(m);
                            m.delete().queueAfter(deleteAfterSeconds, TimeUnit.SECONDS, null, ignored -> { });
                            // Backstop: a restart loses the delete above, so the bot's tidy-up does it instead.
                            try {
                                cards.getObject().deleteLater(channel.getIdLong(), m.getIdLong(), "PING",
                                        java.time.Instant.now().plusSeconds(deleteAfterSeconds + 30));
                            } catch (Exception e) {
                                log.info("Couldn't record ping {} for tidying: {}", m.getId(), e.getMessage());
                            }
                        },
                        e -> log.warn("Ping in {} failed: {}", what, e.getMessage()));
    }
}
