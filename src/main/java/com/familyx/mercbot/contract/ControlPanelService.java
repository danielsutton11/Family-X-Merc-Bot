package com.familyx.mercbot.contract;

import com.familyx.mercbot.board.BoardRules;
import com.familyx.mercbot.board.BoardRules.Verdict;
import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.Money;
import com.familyx.mercbot.discord.PanelHashes;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.ContractRepository.HitStats;
import com.familyx.mercbot.request.Pricing;
import com.familyx.mercbot.request.RequestRepositories;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The contract's control panel (scope doc 4.4): kept at the bottom of the contract's thread, up to
 * date with progress, the bill so far and how many targets are on the board, with the Manage menu.
 * Also each contract's read-only card in #active-contracts.
 */
@Service
public class ControlPanelService {

    private static final Logger log = LoggerFactory.getLogger(ControlPanelService.class);
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneOffset.UTC);
    private static final Color GREY = new Color(0x6D6F78);

    private final ObjectProvider<JDA> jda;
    private final ContractRepository contracts;
    private final TargetRepository targets;
    private final TierRepository tiers;
    private final RequestRepositories requesters;
    private final PanelHashes hashes;
    private final Set<Long> pending = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    private final com.familyx.mercbot.hit.HitRepository hitLog;
    private final com.familyx.mercbot.payment.InvoiceRepository invoiceLog;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.discord.Layout layout;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.dm.DmRepository dmPanels;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.discord.ThreadActivity activity;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.familyx.mercbot.hit.RejectedHits rejectedHits;

    public ControlPanelService(ObjectProvider<JDA> jda, ContractRepository contracts, TargetRepository targets,
                               TierRepository tiers, RequestRepositories requesters, PanelHashes hashes,
                               com.familyx.mercbot.hit.HitRepository hitLog,
                               com.familyx.mercbot.payment.InvoiceRepository invoiceLog) {
        this.hitLog = hitLog;
        this.invoiceLog = invoiceLog;
        this.jda = jda;
        this.contracts = contracts;
        this.targets = targets;
        this.tiers = tiers;
        this.requesters = requesters;
        this.hashes = hashes;
    }

    /**
     * Posts the panel at the bottom of the contract's thread (silently: moving it notifies nobody),
     * deleting the previous one. A panel that was still a DM (contracts from before threads held it)
     * is deleted from the DM.
     */
    public synchronized void postInThread(long contractId) {
        Optional<Contract> found = contracts.find(contractId);
        JDA api = jda.getIfAvailable();
        if (found.isEmpty() || api == null || found.get().threadId() == null) {
            return;
        }
        Contract c = found.get();
        ThreadChannel thread = api.getThreadChannelById(c.threadId());
        if (thread == null) {
            return;
        }
        MessageEditData data = render(c);
        try {
            long id = thread.sendMessage(MessageCreateBuilder.fromEditData(data).setSuppressedNotifications(true).build())
                    .complete().getIdLong();
            Long old = c.panelMessageId();
            contracts.setPanelMessage(c.id(), id);
            hashes.remember(id, data);
            if (old != null) {
                thread.deleteMessageById(old).queue(null, ignored -> { });
            }
        } catch (Exception e) {
            log.info("Couldn't post the control panel for {}: {}", c.ref(), e.getMessage());
            return;
        }
        if (c.dmPanelMessageId() != null) {
            long requester = requesters.requester(c.requesterId()).map(RequestRepositories.Requester::discordId).orElse(0L);
            if (requester != 0) {
                api.openPrivateChannelById(requester).flatMap(ch -> ch.deleteMessageById(c.dmPanelMessageId()))
                        .queue(null, ignored -> { });
            }
            dmPanels.panelDeleted(c.id());
        }
    }

    /** After the bot posts in a thread itself, the panel goes back under it straight away. */
    public void moveToBottomSoon(long contractId) {
        scheduler.schedule(() -> postInThread(contractId), 1, TimeUnit.SECONDS);
    }

    /** How long a thread has to be quiet before the panel moves under the newest messages. */
    static final java.time.Duration QUIET = java.time.Duration.ofSeconds(60);
    /** A thread archives itself after a week without messages; reposting the panel before then keeps it open. */
    static final java.time.Duration KEEP_ALIVE = java.time.Duration.ofDays(5);

    /**
     * Every minute: open contracts' panels go back to the bottom of their thread once someone has
     * posted under them and the thread has been quiet for a minute (the bot hears every post, so this
     * check costs no API calls and does nothing while the panel is already last). Panels missing from
     * a thread are posted, and the #active-contracts cards are added or removed.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000, initialDelay = 50_000)
    public void keepPanelsAtBottom() {
        JDA api = jda.getIfAvailable();
        if (api == null) {
            return;
        }
        try {
            Instant now = Instant.now();
            for (Contract c : contracts.threadsWithoutPanel()) {
                postInThread(c.id());
            }
            for (Contract c : contracts.openThreadPanels()) {
                if (needsMoving(c.panelMessageId(), activity.lastPost(c.threadId()), now)) {
                    Instant seen = activity.lastPost(c.threadId());
                    postInThread(c.id());
                    if (seen != null) {
                        activity.handled(c.threadId(), seen);
                    }
                }
            }
            syncContractsCards(api);
        } catch (Exception e) {
            log.warn("Keeping control panels at the bottom failed: {}", e.getMessage());
        }
    }

    /**
     * Whether the panel goes back to the bottom: someone posted after it and the thread has since
     * been quiet for {@link #QUIET}, or the panel is {@link #KEEP_ALIVE} old (so the thread doesn't archive).
     */
    public static boolean needsMoving(long panelMessageId, Instant lastPersonPost, Instant now) {
        Instant panelAt = net.dv8tion.jda.api.utils.TimeUtil.getTimeCreated(panelMessageId).toInstant();
        boolean buried = lastPersonPost != null && lastPersonPost.isAfter(panelAt)
                && !lastPersonPost.isAfter(now.minus(QUIET));
        return buried || panelAt.isBefore(now.minus(KEEP_ALIVE));
    }

    // ------------------------------------------------------------------ #active-contracts

    private void syncContractsCards(JDA api) {
        List<Contract> open = cardOrder(contracts.openForCards(), Instant.now());
        TextChannel ch = contractsChannel(api);
        if (ch != null) {
            // Finished contracts' cards go.
            for (Contract c : contracts.contractsCardsToSync()) {
                if (c.contractsCardId() != null) {
                    ch.deleteMessageById(c.contractsCardId()).queue(null, ignored -> { });
                    contracts.setContractsCard(c.id(), null);
                }
            }
            Map<Long, Long> posted = new java.util.HashMap<>();
            open.forEach(c -> {
                if (c.contractsCardId() != null) {
                    posted.put(c.id(), c.contractsCardId());
                }
            });
            syncCards(ch, open, posted, false, (c, id) -> contracts.setContractsCard(c.id(), id), "#all-active-contracts");
        }
        syncTierThreads(api, open);
    }

    /**
     * Puts {@code desired}'s cards in {@code ch} in that order, top to bottom. Only the cards from the
     * first one out of place down are posted again, so most changes move little (a contract going live
     * is already next in line and doesn't move at all). {@code all} posts every card again.
     */
    private void syncCards(net.dv8tion.jda.api.entities.channel.middleman.MessageChannel ch, List<Contract> desired,
                           Map<Long, Long> posted, boolean all,
                           java.util.function.BiConsumer<Contract, Long> save, String where) {
        List<Long> current = posted.entrySet().stream().sorted(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey).toList();
        int from = all ? 0 : firstOutOfPlace(desired.stream().map(Contract::id).toList(), current);
        for (Contract c : desired.subList(from, desired.size())) {
            Long old = posted.get(c.id());
            if (old != null) {
                try {
                    ch.deleteMessageById(old).complete();
                } catch (Exception ignored) {
                    // already gone
                }
                save.accept(c, null);
            }
            MessageEditData data = new MessageEditBuilder().setEmbeds(mercCard(c)).build();
            try {
                long id = ch.sendMessage(MessageCreateBuilder.fromEditData(data).build()).complete().getIdLong();
                save.accept(c, id);
                hashes.remember(id, data);
            } catch (Exception e) {
                log.info("Couldn't post the {} card for {}: {}", where, c.ref(), e.getMessage());
                return; // keep the order: the rest go next minute
            }
        }
    }

    // ------------------------------------------------------------------ each tier's "Active contracts" thread

    static final String TIER_THREAD_NAME = "Active contracts";
    /** Cards older than this are posted again, so a quiet thread never archives (Discord: a week). */
    static final java.time.Duration TIER_KEEP_ALIVE = java.time.Duration.ofDays(5);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TierCards tierCards;

    private void syncTierThreads(JDA api, List<Contract> open) {
        if (tierCards == null) {
            return;
        }
        var active = tiers.findActive();
        // First every tier lets go of cards it shouldn't have (a contract that moved tier or finished),
        // then the cards are posted: a card a contract gets in its new tier never hides its old one.
        Map<Integer, Map<Long, Long>> postedByTier = new java.util.HashMap<>();
        for (var tier : active) {
            if (tier.channelId() == null) {
                continue;
            }
            try {
                Map<Long, Long> posted = tierCards.cards(tier.id());
                java.util.Set<Long> wanted = open.stream().filter(c -> c.tierId() == tier.id()).map(Contract::id)
                        .collect(java.util.stream.Collectors.toSet());
                Long threadId = tierCards.thread(tier.id()).orElse(null);
                var thread = threadId == null ? null : api.getThreadChannelById(threadId);
                for (var e : List.copyOf(posted.entrySet())) {
                    if (!wanted.contains(e.getKey())) {
                        if (thread != null) {
                            thread.deleteMessageById(e.getValue()).queue(null, ignored -> { });
                        }
                        tierCards.forgetCard(e.getKey(), tier.id());
                        posted.remove(e.getKey());
                    }
                }
                postedByTier.put(tier.id(), posted);
            } catch (Exception e) {
                log.info("Couldn't tidy the {} contracts thread: {}", tier.name(), e.getMessage());
            }
        }
        for (var tier : active) {
            Map<Long, Long> posted = postedByTier.get(tier.id());
            if (posted == null) {
                continue;
            }
            try {
                List<Contract> mine = open.stream().filter(c -> c.tierId() == tier.id()).toList();
                if (mine.isEmpty() && posted.isEmpty()) {
                    continue; // nothing to show: no Discord calls
                }
                var thread = tierThread(api, tier);
                if (thread == null) {
                    continue;
                }
                addTierMembers(thread, tier);
                removeStrays(thread, tier, posted);
                boolean stale = posted.values().stream().max(Long::compare)
                        .map(id -> net.dv8tion.jda.api.utils.TimeUtil.getTimeCreated(id).toInstant()
                                .isBefore(Instant.now().minus(TIER_KEEP_ALIVE)))
                        .orElse(false);
                syncCards(thread, mine, posted, stale, (c, id) -> tierCards.setCard(c.id(), tier.id(), id),
                        tier.name() + " thread");
            } catch (Exception e) {
                log.info("Couldn't update the {} contracts thread: {}", tier.name(), e.getMessage());
            }
        }
    }

    /** How often each thread is checked for the bot's own messages that aren't a current card. */
    static final java.time.Duration STRAYS_EVERY = java.time.Duration.ofHours(1);
    private final Map<Integer, Instant> straysChecked = new java.util.concurrent.ConcurrentHashMap<>();

    /** Deletes the bot's messages in a tier thread that aren't one of its cards (left by an older version). */
    private void removeStrays(net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel thread, TierRepository.Tier tier,
                              Map<Long, Long> posted) {
        Instant last = straysChecked.get(tier.id());
        if (last != null && last.isAfter(Instant.now().minus(STRAYS_EVERY))) {
            return;
        }
        straysChecked.put(tier.id(), Instant.now());
        java.util.Set<Long> keep = new java.util.HashSet<>(posted.values());
        long self = thread.getJDA().getSelfUser().getIdLong();
        thread.getIterableHistory().takeAsync(100).thenAccept(messages -> messages.stream()
                .filter(m -> m.getAuthor().getIdLong() == self && !keep.contains(m.getIdLong())
                        && m.getType() == net.dv8tion.jda.api.entities.MessageType.DEFAULT
                        && m.getTimeCreated().toInstant().isBefore(Instant.now().minusSeconds(60)))
                .forEach(m -> m.delete().queue(null, ignored -> { })));
    }

    /** How often each thread is checked for mercs of its tier who aren't in it. */
    static final java.time.Duration TIER_MEMBERS_EVERY = java.time.Duration.ofHours(1);
    /** Someone who couldn't be added (or left the thread) isn't tagged again for this long. */
    static final java.time.Duration TIER_MEMBER_RETRY = java.time.Duration.ofHours(24);
    /** Mercs tagged in one message. */
    private static final int TAGS_PER_MESSAGE = 50;
    private final Map<Integer, Instant> tierMembersChecked = new java.util.concurrent.ConcurrentHashMap<>();
    /** By thread: who was tagged to join it, and when. */
    private final Map<Long, Map<Long, Instant>> tierMembersTagged = new java.util.concurrent.ConcurrentHashMap<>();
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.familyx.mercbot.merc.RoleSync roleSync;

    /**
     * Makes the tier's mercs members of its thread, so it stays in their channel list (as contract
     * threads do). Who's in the tier comes from the database: the bot keeps no member cache, so asking
     * Discord's role for its members finds nobody.
     */
    private void addTierMembers(net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel thread,
                                TierRepository.Tier tier) {
        if (roleSync == null || tier.roleId() == null) {
            return;
        }
        Instant last = tierMembersChecked.get(tier.id());
        if (last != null && last.isAfter(Instant.now().minus(TIER_MEMBERS_EVERY))) {
            return;
        }
        tierMembersChecked.put(tier.id(), Instant.now());
        java.util.Set<Long> inTier = roleSync.holders(tier.id());
        if (inTier.isEmpty()) {
            return;
        }
        thread.retrieveThreadMembers().queue(members -> addToThread(thread, missing(inTier, members.stream()
                        .map(net.dv8tion.jda.api.entities.ThreadMember::getIdLong).collect(java.util.stream.Collectors.toSet()),
                        tierMembersTagged.getOrDefault(thread.getIdLong(), Map.of()), Instant.now())),
                e -> log.info("Couldn't read the {} contracts thread's members: {}", tier.name(), e.getMessage()));
    }

    /** Who should be in the thread but isn't, leaving out anyone tagged for it within {@link #TIER_MEMBER_RETRY}. */
    static List<Long> missing(java.util.Set<Long> inTier, java.util.Set<Long> joined, Map<Long, Instant> tagged, Instant now) {
        return inTier.stream().filter(id -> !joined.contains(id))
                .filter(id -> tagged.get(id) == null || !tagged.get(id).isAfter(now.minus(TIER_MEMBER_RETRY)))
                .sorted().toList();
    }

    /**
     * Adds these people to a thread with a silent tag: no "added" lines and no notification. The tag is
     * deleted a few seconds later.
     */
    private void addToThread(net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel thread, List<Long> people) {
        Map<Long, Instant> tagged = tierMembersTagged.computeIfAbsent(thread.getIdLong(),
                k -> new java.util.concurrent.ConcurrentHashMap<>());
        for (int i = 0; i < people.size(); i += TAGS_PER_MESSAGE) {
            List<Long> some = people.subList(i, Math.min(i + TAGS_PER_MESSAGE, people.size()));
            some.forEach(id -> tagged.put(id, Instant.now()));
            thread.sendMessage(some.stream().map(id -> "<@" + id + ">").collect(java.util.stream.Collectors.joining(" ")))
                    .setAllowedMentions(java.util.EnumSet.of(net.dv8tion.jda.api.entities.Message.MentionType.USER))
                    .setSuppressedNotifications(true)
                    .queue(m -> m.delete().queueAfter(5, java.util.concurrent.TimeUnit.SECONDS, null, ignored -> { }),
                            e -> {
                                some.forEach(tagged::remove); // try again at the next check
                                log.info("Couldn't add mercs to thread {}: {}", thread.getIdLong(), e.getMessage());
                            });
        }
    }

    /** A merc just got a tier's role: into its contracts thread straight away (the hourly check catches the rest). */
    @org.springframework.context.event.EventListener
    public void tierGained(com.familyx.mercbot.merc.RoleSync.TierGained e) {
        JDA api = jda.getIfAvailable();
        if (api == null || tierCards == null) {
            return;
        }
        for (int tierId : e.tierIds()) {
            try {
                Long id = tierCards.thread(tierId).orElse(null);
                var thread = id == null ? null : api.getThreadChannelById(id);
                if (thread != null && !thread.isArchived()) {
                    addToThread(thread, List.of(e.discordId()));
                }
            } catch (Exception ex) {
                log.info("Couldn't add a new merc to tier {}'s contracts thread: {}", tierId, ex.getMessage());
            }
        }
    }

    /** The tier's thread: from the cache, reopened if Discord archived it, or made afresh. */
    private net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel tierThread(JDA api, TierRepository.Tier tier) {
        TextChannel board = api.getTextChannelById(tier.channelId());
        if (board == null) {
            return null;
        }
        Long id = tierCards.thread(tier.id()).orElse(null);
        if (id != null) {
            var cached = api.getThreadChannelById(id);
            if (cached != null) {
                if (cached.isArchived()) {
                    cached.getManager().setArchived(false).complete();
                }
                return cached;
            }
            var archived = board.retrieveArchivedPublicThreadChannels().complete().stream()
                    .filter(t -> t.getIdLong() == id).findFirst();
            if (archived.isPresent()) {
                archived.get().getManager().setArchived(false).complete();
                return archived.get();
            }
            tierCards.forgetTier(tier.id()); // deleted: start again
        }
        var made = board.createThreadChannel(TIER_THREAD_NAME)
                .setAutoArchiveDuration(net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel.AutoArchiveDuration.TIME_1_WEEK)
                .complete();
        tierCards.setThread(tier.id(), made.getIdLong());
        tierMembersChecked.remove(tier.id()); // new: everyone needs adding now
        return made;
    }

    /** #active-contracts order, top to bottom: live contracts first, then the rest by start, soonest first. */
    public static List<Contract> cardOrder(List<Contract> open, Instant now) {
        java.util.function.Predicate<Contract> live = c -> !"PENDING_APPROVAL".equals(c.status())
                && (c.startsAt() == null || !c.startsAt().isAfter(now));
        return open.stream().sorted(java.util.Comparator
                        .comparing((Contract c) -> live.test(c) ? 0 : 1)
                        .thenComparing(Contract::startsAt, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                        .thenComparingLong(Contract::id))
                .toList();
    }

    /**
     * The first position where the cards as they sit (oldest message first) stop matching the wanted
     * order; a contract without a card counts as out of place. Everything from there is posted again.
     */
    public static int firstOutOfPlace(List<Long> wanted, List<Long> posted) {
        int i = 0;
        while (i < wanted.size() && i < posted.size() && wanted.get(i).equals(posted.get(i))) {
            i++;
        }
        return i;
    }

    private TextChannel contractsChannel(JDA api) {
        return layout.get(com.familyx.mercbot.discord.Layout.CH_CONTRACTS).map(api::getTextChannelById).orElse(null);
    }

    /** Members with an unused one-off hit, or null when there are none. Kept inside a field's 1024 characters. */
    public static String overridesLine(List<BoardTarget> list) {
        List<String> names = list.stream().filter(BoardTarget::hasOverride)
                .map(t -> t.name() == null ? String.valueOf(t.tornId()) : t.name())
                .sorted(String.CASE_INSENSITIVE_ORDER).toList();
        if (names.isEmpty()) {
            return null;
        }
        String foot = "\n-# one hit each, whatever the conditions";
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (String n : names) {
            String add = (shown == 0 ? "" : ", ") + n;
            if (sb.length() + add.length() + foot.length() + 20 > 1024) {
                break;
            }
            sb.append(add);
            shown++;
        }
        if (shown < names.size()) {
            sb.append(" and ").append(names.size() - shown).append(" more");
        }
        return sb + foot;
    }

    /**
     * Where the panel's title links: the target faction's page, the player's profile (one target,
     * or the requester for Hit Me), or nowhere for several players.
     */
    String targetUrl(Contract c) {
        if (c.mercMe()) {
            return "https://www.torn.com/profiles.php?XID=" + c.requesterId();
        }
        if (c.factionTarget()) {
            return c.targetFactionId() == null ? null
                    : "https://www.torn.com/factions.php?step=profile&ID=" + c.targetFactionId();
        }
        if (contracts.targetCount(c.id()) == 1) {
            return contracts.firstTargetTornId(c.id()).map(id -> "https://www.torn.com/profiles.php?XID=" + id)
                    .orElse(null);
        }
        return null;
    }

    /** The read-only card mercs see: no requester, price, bill or buttons. */
    public net.dv8tion.jda.api.entities.MessageEmbed mercCard(Contract c) {
        return mercCard(c, render(c));
    }

    /** As above, from the panel already drawn for this refresh. */
    net.dv8tion.jda.api.entities.MessageEmbed mercCard(Contract c, MessageEditData drawn) {
        var panel = drawn.getEmbeds().get(0);
        Tier tier = tiers.find(c.tierId()).orElse(null);
        String tierName = tier == null ? "Tier" : tier.name();
        EmbedBuilder eb = new EmbedBuilder().setColor(tier == null ? Panels.PRIVATE : new Color(tier.colour()));
        String state = panel.getAuthor() == null ? "" : panel.getAuthor().getName().replaceFirst("^CONTRACT \\S+ · ", "");
        eb.setAuthor(c.ref() + " · " + tierName.toUpperCase() + " · " + state);
        eb.setTitle(panel.getTitle(), panel.getUrl());
        eb.setDescription(panel.getDescription());
        boolean paused = "PAUSED".equals(c.status());
        boolean notStarted = c.startsAt() != null && c.startsAt().isAfter(Instant.now());
        for (var f : panel.getFields()) {
            String name = f.getName() == null ? "" : f.getName();
            if (name.contains("Bill") || name.contains("Invoice") || name.contains("Chat")) {
                continue;
            }
            if ((paused || notStarted) && (name.contains("Conditions") || name.contains("Overrides"))) {
                continue; // nothing to hit while paused or before the start, so they don't apply yet
            }
            eb.addField(f);
        }
        if (c.priority() > 0) {
            eb.addField(c.priority() >= 2 ? "⏫  Priority" : "🔼  Priority", c.priority() >= 2 ? "Top" : "High", true);
        }
        if (paused) {
            eb.setDescription("Off the boards until it's resumed.");
        }
        return eb.build();
    }

    /** Redraws a contract's panel within a couple of seconds (several calls in a row become one edit). */
    public void refresh(long contractId) {
        if (pending.add(contractId)) {
            scheduler.schedule(() -> {
                pending.remove(contractId);
                refreshNow(contractId);
            }, 1500, TimeUnit.MILLISECONDS);
        }
    }

    /** Redraws now even if nothing changed (resets the Manage menu after it's been used). */
    public void forceRefresh(long contractId) {
        Optional<Contract> c = contracts.find(contractId);
        c.map(x -> x.panelMessageId() != null ? x.panelMessageId() : x.dmPanelMessageId()).ifPresent(id -> hashes.remember(id,
                new MessageEditBuilder().setContent("·").build()));
        refreshNow(contractId);
    }

    public void refreshNow(long contractId) {
        try {
            Optional<Contract> found = contracts.find(contractId);
            JDA api = jda.getIfAvailable();
            if (found.isEmpty() || api == null) {
                return;
            }
            Contract c = found.get();
            MessageEditData data = render(c); // drawn once: the #active-contracts card is built from it
            refreshContractsCard(api, c, data);
            if (c.panelMessageId() != null) {
                ThreadChannel thread = c.threadId() == null ? null : api.getThreadChannelById(c.threadId());
                if (thread != null && hashes.changed(c.panelMessageId(), data)) {
                    thread.editMessageById(c.panelMessageId(), data)
                            .queue(m -> hashes.remember(c.panelMessageId(), data),
                                    e -> log.info("Couldn't update the control panel for {}: {}", c.ref(), e.getMessage()));
                }
                return;
            }
            if (c.dmPanelMessageId() == null || !hashes.changed(c.dmPanelMessageId(), data)) {
                return; // no thread panel yet: a DM panel from before threads, until it moves
            }
            long requester = requesters.requester(c.requesterId()).map(RequestRepositories.Requester::discordId).orElse(0L);
            if (requester == 0) {
                return;
            }
            api.openPrivateChannelById(requester)
                    .flatMap(ch -> ch.editMessageById(c.dmPanelMessageId(), data))
                    .queue(m -> hashes.remember(c.dmPanelMessageId(), data),
                            e -> log.info("Couldn't update the control panel for {}: {}", c.ref(), e.getMessage()));
        } catch (Exception e) {
            log.warn("Control panel refresh for {} failed: {}", contractId, e.getMessage());
        }
    }

    private void refreshContractsCard(JDA api, Contract c, MessageEditData panel) {
        if (!c.open()) {
            return;
        }
        TextChannel ch = c.contractsCardId() == null ? null : contractsChannel(api);
        MessageEditData data = new MessageEditBuilder().setEmbeds(mercCard(c, panel)).build();
        if (ch != null && c.contractsCardId() != null && hashes.changed(c.contractsCardId(), data)) {
            ch.editMessageById(c.contractsCardId(), data).queue(m -> hashes.remember(c.contractsCardId(), data),
                    e -> log.info("Couldn't update the #all-active-contracts card for {}: {}", c.ref(), e.getMessage()));
        }
        refreshTierCard(api, c, data);
    }

    private void refreshTierCard(JDA api, Contract c, MessageEditData data) {
        if (tierCards == null) {
            return;
        }
        try {
            Long card = tierCards.card(c.id()).orElse(null);
            Long thread = tierCards.thread(c.tierId()).orElse(null);
            var t = thread == null ? null : api.getThreadChannelById(thread);
            if (card != null && t != null && hashes.changed(card, data)) {
                t.editMessageById(card, data).queue(m -> hashes.remember(card, data),
                        e -> log.info("Couldn't update the tier thread card for {}: {}", c.ref(), e.getMessage()));
            }
        } catch (Exception e) {
            log.info("Couldn't update the tier thread card for {}: {}", c.ref(), e.getMessage());
        }
    }

    /** The same view for leaders: the panel's embed, with the priority and who the requester is. */
    public net.dv8tion.jda.api.entities.MessageEmbed leaderView(Contract c, String priorityLabel) {
        var embed = render(c).getEmbeds().get(0);
        EmbedBuilder eb = new EmbedBuilder(embed);
        eb.setAuthor(embed.getAuthor() == null ? c.ref() : embed.getAuthor().getName() + " · PRIORITY "
                + priorityLabel.toUpperCase());
        String chat = ContractThreads.mention(c);
        if (chat != null) {
            eb.addField("💬  Thread", chat, false);
        }
        var r = requesters.requester(c.requesterId());
        eb.addField("👤  Requester", r.map(x -> (x.name() == null ? "Player" : x.name()) + " [" + x.tornId() + "]")
                .orElse("Unknown") + "\n-# " + (c.myFaction() ? "Faction request" : "Personal request") + " · placed "
                + SHOW.format(c.createdAt()) + " TCT", false);
        return eb.build();
    }

    // ------------------------------------------------------------------ drawing

    public MessageEditData render(Contract c) {
        Instant now = Instant.now();
        Tier tier = tiers.find(c.tierId()).orElse(null);
        String tierName = tier == null ? "Tier" : tier.name();
        boolean scheduled = "ACTIVE".equals(c.status()) && c.startsAt() != null && c.startsAt().isAfter(now);

        String state;
        String icon;
        Color colour;
        switch (c.status()) {
            case "ACTIVE" -> {
                state = scheduled ? "STARTS " + SHOW.format(c.startsAt()).toUpperCase() + " TCT" : "LIVE";
                icon = scheduled ? "⏳" : "🟢";
                colour = scheduled ? Panels.PRIVATE : Panels.GOOD;
            }
            case "PAUSED" -> {
                state = "PAUSED";
                icon = "⏸️";
                colour = Panels.WARN;
            }
            case "PENDING_APPROVAL" -> {
                state = "WAITING FOR A LEADER";
                icon = "⏳";
                colour = Panels.PRIVATE;
            }
            case "COMPLETED" -> {
                state = "COMPLETED";
                icon = "✅";
                colour = GREY;
            }
            case "ENDED" -> {
                state = "ENDED EARLY";
                icon = "⏹️";
                colour = GREY;
            }
            case "REJECTED" -> {
                state = "NOT APPROVED";
                icon = "✖️";
                colour = GREY;
            }
            default -> {
                state = "CANCELLED";
                icon = "✖️";
                colour = GREY;
            }
        }

        String target = c.mercMe() ? "Hit me"
                : c.factionTarget() ? (c.targetFactionName() == null ? "Faction" : c.targetFactionName())
                : targetCountLabel(c);
        StringBuilder desc = new StringBuilder(c.attack().label).append(" · ");
        if (c.mode() == Mode.HITS) {
            desc.append(c.hitsPerTarget()).append(c.hitsPerTarget() != null && c.hitsPerTarget() == 1 ? " hit" : " hits")
                    .append(c.mercMe() ? "" : " per target");
        } else {
            desc.append(c.startsAt() == null || !c.startsAt().isAfter(now) ? "from " + SHOW.format(c.createdAt())
                    : "from " + SHOW.format(c.startsAt())).append(" TCT, ")
                    .append(c.endsAt() == null ? "no end" : "until " + SHOW.format(c.endsAt()) + " TCT");
        }

        EmbedBuilder eb = new EmbedBuilder().setColor(colour).setAuthor("CONTRACT " + c.ref() + " · " + state)
                .setTitle(icon + "  " + target + " · " + tierName, targetUrl(c)).setDescription(desc + Panels.GAP);

        // targets
        List<BoardTarget> list = targets.forContract(c.id());
        if (c.running(now) || "PAUSED".equals(c.status())) {
            int onBoard = 0;
            int hidden = 0;
            int notYet = 0;
            for (BoardTarget t : list) {
                Verdict v = BoardRules.verdict(t, now);
                if (v == Verdict.SHOW) {
                    onBoard++;
                } else if (v.hiddenByConditions()) {
                    hidden++;
                } else if (v == Verdict.NOT_YET) {
                    notYet++;
                }
            }
            String live = "PAUSED".equals(c.status()) ? stopsLive(c.id()) : "";
            eb.addField("🎯  Targets", ("PAUSED".equals(c.status()) ? "Off the boards\n-# while paused"
                    + (live.isEmpty() ? "" : "\n-# " + live + ": mercs who'd already claimed can still finish those hits")
                    : onBoard + " on the board\n-# " + hidden + " hidden · " + notYet + " not hittable yet")
                    + warLine(c) + Panels.GAP, true);
        } else {
            eb.addField("🎯  Targets", list.size() + (list.size() == 1 ? " target" : " targets") + warLine(c) + Panels.GAP, true);
        }

        // hits and bill
        HitStats stats = contracts.hitStats(c.id());
        var breakdown = hitLog.breakdown(c.id());
        String byTier = breakdown.byTier().isEmpty() ? "billed as they land" : breakdown.byTier().entrySet().stream()
                .map(e -> e.getValue() + " " + e.getKey()).collect(java.util.stream.Collectors.joining(" · "));
        if (c.mode() == Mode.HITS) {
            int[] progress = contracts.hitProgress(c.id());
            eb.addField("✅  Hits", progress[0] + " of " + progress[1] + "\n-# " + byTier + Panels.GAP, true);
        } else {
            eb.addField("✅  Hits", stats.accepted() + " so far\n-# " + byTier + Panels.GAP, true);
        }
        long perHit = Pricing.discounted(c.unitPrice(), c.discountPct());
        eb.addField("💰  Bill so far", Money.full(stats.billed()) + "\n-# " + Money.full(perHit) + " per hit"
                + Panels.GAP, true);
        var invoiceList = invoiceLog.forContract(c.id());
        var finalWaiting = contracts.finalPendingSince(c.id());
        if (finalWaiting.isPresent()) {
            boolean slow = finalWaiting.get().isBefore(Instant.now().minus(java.time.Duration.ofMinutes(10)));
            eb.addField("🧾  Invoice", (slow ? "Final invoice waiting for attack logs\n-# a faction's attack log can't be "
                    + "read yet; it goes out once it can" : "Final invoice in a few minutes\n-# once every attack "
                    + "started before the end is in Torn's log") + Panels.GAP, true);
        } else if (!invoiceList.isEmpty()) {
            long total = invoiceList.stream().mapToLong(i -> i.total()).sum();
            long paid = invoiceList.stream().mapToLong(i -> i.amountPaid()).sum();
            var latest = invoiceList.get(invoiceList.size() - 1);
            String text = paid >= total ? "✅ Paid\n-# " + Money.full(total)
                    : Money.full(total - paid) + " to pay\n-# due " + SHOW.format(latest.dueAt()) + " TCT"
                    + (latest.payeeName() == null ? "" : " · pay " + latest.payeeName());
            eb.addField("🧾  Invoice", text + Panels.GAP, true);
        } else if (("COMPLETED".equals(c.status()) || "ENDED".equals(c.status())) && stats.accepted() == 0) {
            eb.addField("🧾  Invoice", "Nothing to pay\n-# no hits were made" + Panels.GAP, true);
        }
        if (breakdown.lastAt() != null) {
            eb.addField("", "-# Last hit: " + breakdown.lastTarget() + " · " + breakdown.lastTier() + " · "
                    + SHOW.format(breakdown.lastAt()) + " TCT", false);
        }

        if (!c.mercMe()) {
            Conditions k = c.conditions();
            eb.addField("🎛️  Conditions", k.plainLines(c.attack() == Attack.HOSPITALIZE), false);
            String overrides = overridesLine(list);
            if (overrides != null) {
                eb.addField("📌  Overrides", overrides, false);
            }
        }
        if (c.notes() != null && !c.notes().isBlank()) {
            eb.addField("📝  Notes", c.notes(), false);
        }

        List<ActionRow> rows = new ArrayList<>();
        if (c.open()) {
            StringSelectMenu.Builder manage = StringSelectMenu.create(CustomId.of("cp", "manage", c.id()))
                    .setPlaceholder("Manage contract…");
            boolean pendingApproval = "PENDING_APPROVAL".equals(c.status());
            if ("ACTIVE".equals(c.status())) {
                manage.addOption("Pause", "pause", "Take it off the boards until you resume it", Emoji.fromUnicode("⏸️"));
            } else if ("PAUSED".equals(c.status())) {
                manage.addOption("Resume", "resume", "Put it back on the boards", Emoji.fromUnicode("▶️"));
            }
            if (!pendingApproval) {
                if (!c.mercMe()) {
                    manage.addOption("Hit specific user", "override", "Allow one hit on a user the conditions hide",
                            Emoji.fromUnicode("🎯"));
                    if (list.stream().anyMatch(BoardTarget::hasOverride)) {
                        manage.addOption("Remove override…", "unoverride", "Take back a one-off hit that hasn't been used",
                                Emoji.fromUnicode("📌"));
                    }
                }
                if (c.factionTarget() && !c.mercMe()) {
                    manage.addOption("Choose members…", "members", "All members, or only the ones you pick",
                            Emoji.fromUnicode("👥"));
                }
                manage.addOption("Change conditions", "edit", "Status, revivable, early discharge, abroad, hits or end time",
                        Emoji.fromUnicode("🎛️"));
                if (c.startsAt() != null && c.startsAt().isAfter(Instant.now())) {
                    manage.addOption("Change start time", "start", "Only before it starts. The end moves with it", Emoji.fromUnicode("🕒"));
                }
                if (TierSwitch.canSwitch(c)) {
                    manage.addOption("Change tier…", "tier", "Hits from now on at the new tier's price",
                            Emoji.fromUnicode("🔀"));
                }
                if (AttackSwitch.canSwitch(c)) {
                    manage.addOption("Change attack type…", "attack", "Hospitalize or Mug, for hits from now on",
                            Emoji.fromUnicode("🗡️"));
                }
                if (!c.mercMe()) {
                    manage.addOption("Delegate control…", "delegate", "Share control with members of your faction",
                            Emoji.fromUnicode("🤝"));
                }
                manage.addOption("End now", "end", "Close the contract and invoice the hits made so far",
                        Emoji.fromUnicode("⏹️"));
            }
            if (c.test() && ("ACTIVE".equals(c.status()) || "PAUSED".equals(c.status()))) {
                manage.addOption("Simulate hit (test)", "simulate", "A made-up hit by a merc you pick; nobody is paid",
                        Emoji.fromUnicode("🧪"));
            }
            if (stats.accepted() == 0) {
                manage.addOption("Cancel", "cancel", "Only before the first accepted hit; nothing is billed",
                        Emoji.fromUnicode("✖️"));
            }
            rows.add(ActionRow.of(manage.build()));
            if (!pendingApproval && !c.mercMe()) {
                StringSelectMenu.Builder attacks = StringSelectMenu.create(CustomId.of("cp", "attacks", c.id()))
                        .setPlaceholder("Manage attacks… (Merc Managers)");
                if (rejectedHits != null && !rejectedHits.list(c.id()).isEmpty()) {
                    attacks.addOption("Accept a rejected hit…", "accepthit", "Count a hit the bot turned down",
                            Emoji.fromUnicode("✅"));
                }
                if (rejectedHits != null && rejectedHits.anyAccepted(c.id())) {
                    attacks.addOption("Reject an accepted hit…", "rejecthit",
                            "Take a hit off the bill", Emoji.fromUnicode("🚫"));
                }
                attacks.addOption("Check a missed hit…", "missedhit", "Paste an attack log link the bot didn't count",
                        Emoji.fromUnicode("🔎"));
                rows.add(ActionRow.of(attacks.build()));
            }
            List<Button> last = new ArrayList<>(List.of(Button.secondary(CustomId.of("help", "contract", c.id()), "Help")
                    .withEmoji(Emoji.fromUnicode("❓"))));
            if (scriptLink != null) {
                scriptLink.button().ifPresent(last::add); // install the war panel script
            }
            rows.add(ActionRow.of(last));
        } else if (ContractRestart.canRestart(c)) {
            rows.add(ActionRow.of(Button.secondary(CustomId.of("cp", "restart", c.id()), "Restart contract… (Merc Managers)")
                    .withEmoji(Emoji.fromUnicode("🔄"))));
        }
        return new MessageEditBuilder().setReplace(true).setEmbeds(eb.build()).setComponents(rows).build();
    }

    /** The war panel userscript's one-line strip: the same counts the panel's fields are drawn from. */
    public record Summary(int onBoard, int hidden, int notYet, int targets, int hits, Integer hitsOf, long billed,
                          long perHit, String url) { }

    public Summary summary(Contract c) {
        Instant now = Instant.now();
        List<BoardTarget> list = targets.forContract(c.id());
        int onBoard = 0;
        int hidden = 0;
        int notYet = 0;
        if (c.running(now)) {
            for (BoardTarget t : list) {
                Verdict v = BoardRules.verdict(t, now);
                if (v == Verdict.SHOW) {
                    onBoard++;
                } else if (v.hiddenByConditions()) {
                    hidden++;
                } else if (v == Verdict.NOT_YET) {
                    notYet++;
                }
            }
        }
        HitStats stats = contracts.hitStats(c.id());
        Integer of = null;
        int hits = stats.accepted();
        if (c.mode() == Mode.HITS) {
            int[] progress = contracts.hitProgress(c.id());
            hits = progress[0];
            of = progress[1];
        }
        return new Summary(onBoard, hidden, notYet, list.size(), hits, of, stats.billed(),
                Pricing.discounted(c.unitPrice(), c.discountPct()), targetUrl(c));
    }

    /** "Before the war: picked · from 12 Dec 18:00 TCT: every member" for war contracts still to switch. */
    private static String warLine(Contract c) {
        return c.allMembersAt() == null ? ""
                : "\n-# Picked members until " + SHOW.format(c.allMembersAt()) + " TCT, then every member";
    }

    private String targetCountLabel(Contract c) {
        int n = contracts.targetCount(c.id());
        return n == 1 ? contracts.firstTargetName(c.id()).orElse("1 player") : n + " players";
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.board.ContractStops> stops;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.familyx.mercbot.discord.ScriptLink scriptLink;

    private String stopsLive(long contractId) {
        try {
            return stops.getObject().liveNote(contractId);
        } catch (Exception e) {
            return "";
        }
    }
}
