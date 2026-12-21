package com.familyx.mercbot.discord.setup;

import com.familyx.mercbot.discord.Fancy;

import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.discord.Layout;
import com.familyx.mercbot.discord.PanelHashes;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Panels.Panel;
import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.faction.FamilyFactionRepository.FamilyFaction;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.IPermissionHolder;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.managers.channel.concrete.TextChannelManager;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditBuilder;
import net.dv8tion.jda.api.utils.messages.MessageEditData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Builds the Discord layout from scope doc section 3. Safe to re-run: existing channels,
 * roles and messages are found (by stored ID, then by name) and repaired rather than duplicated.
 * Runs off the gateway thread, so it uses blocking {@code complete()} calls.
 */
@Service
public class SetupService {

    private static final Logger log = LoggerFactory.getLogger(SetupService.class);

    private static final EnumSet<Permission> READ =
            EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY);
    private static final EnumSet<Permission> NO_POSTING =
            EnumSet.of(Permission.MESSAGE_SEND, Permission.CREATE_PUBLIC_THREADS, Permission.CREATE_PRIVATE_THREADS);
    private static final EnumSet<Permission> BOT = EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY,
            Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_MANAGE);
    /** Tier boards: the bot also runs the "Active contracts" thread there. */
    private static final EnumSet<Permission> BOARD_BOT = EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY,
            Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_MANAGE,
            Permission.CREATE_PUBLIC_THREADS, Permission.MESSAGE_SEND_IN_THREADS, Permission.MANAGE_THREADS);
    /** Mercs read their board and its contracts thread, and post in neither. */
    private static final EnumSet<Permission> BOARD_NO_POSTING = EnumSet.of(Permission.MESSAGE_SEND,
            Permission.CREATE_PUBLIC_THREADS, Permission.CREATE_PRIVATE_THREADS, Permission.MESSAGE_SEND_IN_THREADS);

    /** What setup did, for the reply to the leader. */
    public record Report(List<String> created, List<String> repaired, List<String> problems) {
        public Report() {
            this(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }
    }

    /** One permission override: who, what to allow, what to deny. */
    private record Override(IPermissionHolder holder, EnumSet<Permission> allow, EnumSet<Permission> deny) { }

    private final Layout layout;
    private final TierRepository tiers;
    private final FamilyFactionRepository factions;
    private final Panels panels;
    private final BotProperties props;
    private final PanelHashes hashes;
    private final com.familyx.mercbot.board.BoardService boards;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.request.ContractRepository contracts;

    private final org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.discord.GuidePoster> guides;

    public SetupService(Layout layout, TierRepository tiers, FamilyFactionRepository factions, Panels panels,
                        BotProperties props, PanelHashes hashes, com.familyx.mercbot.board.BoardService boards,
                        org.springframework.beans.factory.ObjectProvider<com.familyx.mercbot.discord.GuidePoster> guides) {
        this.guides = guides;
        this.hashes = hashes;
        this.boards = boards;
        this.layout = layout;
        this.tiers = tiers;
        this.factions = factions;
        this.panels = panels;
        this.props = props;
    }

    public Report run(Guild guild) {
        Report report = new Report();

        Role everyone = guild.getPublicRole();
        Role leaders = requiredRole(guild, props.mercManagerRoleId(), "FAMILY_X_MERC_MANAGER_ROLE_ID", report);
        Role familyX = requiredRole(guild, props.familyXRoleId(), "FAMILY_X_ROLE_ID", report);
        if (leaders == null || familyX == null) {
            return report;
        }
        IPermissionHolder bot = guild.getSelfMember();

        // ---- roles
        Role merc = ensureRole(guild, Layout.ROLE_MERC, "Merc", null, report);
        ensureRole(guild, Layout.ROLE_MERITS, "10/10 Merits", null, report);
        ensureRole(guild, Layout.ROLE_STRICKEN, "Stricken", new Color(0xD64545), report);

        // ---- categories
        Category service = ensureCategory(guild, Layout.CAT_SERVICE, "Family X Merc Service", report);
        Category leaderCat = ensureCategory(guild, Layout.CAT_LEADERS, "Family X Merc Managers", report);

        // ---- merc-facing channels
        TextChannel signup = ensureChannel(guild, Layout.CH_SIGNUP, "merc-signup", service, report, List.of(
                new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                new Override(familyX, READ, NO_POSTING),
                new Override(leaders, READ, NO_POSTING),
                new Override(bot, BOT, none())));

        syncTiers(guild, service, leaders, report);

        List<Override> mercsReadOnly = List.of(
                new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                new Override(merc, READ, NO_POSTING),
                new Override(leaders, READ, NO_POSTING),
                new Override(bot, BOT, none()));
        ensureChannel(guild, Layout.CH_RESULTS, "merc-results", service, report, mercsReadOnly);
        TextChannel leaderboard = ensureChannel(guild, Layout.CH_LEADERBOARD, "merc-leaderboard", service, report,
                mercsReadOnly);
        // Mercs' own chat: every signed-up merc (and Merc Managers) can talk. The bot doesn't post here.
        EnumSet<Permission> chat = EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY,
                Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_ATTACH_FILES,
                Permission.MESSAGE_ADD_REACTION, Permission.CREATE_PUBLIC_THREADS);
        ensureChannel(guild, Layout.CH_MERCS_CHAT, "mercs-chat", service, report, List.of(
                new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                new Override(merc, chat, none()),
                new Override(leaders, chat, none()),
                new Override(bot, READ, none())));

        // Contract chat: one private thread per contract with its requester and the Merc Managers.
        // Requesters must see the channel to see their thread, but can only post in their own threads;
        // Merc Managers can see every thread.
        Role requesterRole = props.verifiedRoleId() == 0 ? null : guild.getRoleById(props.verifiedRoleId());
        EnumSet<Permission> inThreads = EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY,
                Permission.MESSAGE_SEND_IN_THREADS, Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_ATTACH_FILES,
                Permission.MESSAGE_ADD_REACTION);
        EnumSet<Permission> managerThreads = EnumSet.copyOf(inThreads);
        managerThreads.add(Permission.MANAGE_THREADS);
        EnumSet<Permission> botThreads = EnumSet.copyOf(BOT);
        botThreads.addAll(EnumSet.of(Permission.MESSAGE_SEND_IN_THREADS, Permission.CREATE_PRIVATE_THREADS,
                Permission.MANAGE_THREADS));
        List<Override> contractChat = new ArrayList<>();
        if (requesterRole == null) {
            contractChat.add(new Override(everyone, inThreads, NO_POSTING));
        } else {
            contractChat.add(new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)));
            contractChat.add(new Override(requesterRole, inThreads, NO_POSTING));
        }
        contractChat.add(new Override(leaders, managerThreads, NO_POSTING));
        contractChat.add(new Override(bot, botThreads, none()));
        ensureChannel(guild, Layout.CH_CONTRACT_CHAT, "merc-contract-threads", service, report, contractChat);
        orderServiceChannels(guild, service);

        // ---- leader channels
        TextChannel leaderChannel = ensureChannel(guild, Layout.CH_LEADERS, "merc-management", leaderCat, report,
                leaderPanelOverrides(guild, everyone, leaders, bot));
        List<Override> leadersReadOnly = List.of(
                new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                new Override(leaders, READ, NO_POSTING),
                new Override(bot, BOT, none()));
        // Every open contract as a read-only card, for Merc Managers only (mercs see their own tier's
        // in the "Active contracts" thread on their board), just below merc management.
        TextChannel allContracts = ensureChannel(guild, Layout.CH_CONTRACTS, "all-active-contracts", leaderCat, report,
                leadersReadOnly);
        if (allContracts.getPermissionOverride(merc) != null) {
            allContracts.getManager().removePermissionOverride(merc).complete();
            report.repaired().add("#" + allContracts.getName() + ": mercs' access removed");
        }
        orderChannels(leaderCat, List.of(leaderChannel.getIdLong(), allContracts.getIdLong()));
        retireInbox(guild, report);
        ensureChannel(guild, Layout.CH_AUDIT, "merc-audit", leaderCat, report, leadersReadOnly);
        TextChannel payouts = ensureChannel(guild, Layout.CH_PAYOUTS, "merc-payouts", leaderCat, report,
                payoutOverrides(guild, everyone, leaders, bot));
        // Merc Managers' own chat: only they see it, and they can post. The bot doesn't post here.
        ensureChannel(guild, Layout.CH_MANAGERS_CHAT, "merc-managers-chat", leaderCat, report, List.of(
                new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                new Override(leaders, EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY,
                        Permission.MESSAGE_SEND, Permission.MESSAGE_EMBED_LINKS, Permission.MESSAGE_ATTACH_FILES,
                        Permission.MESSAGE_ADD_REACTION, Permission.CREATE_PUBLIC_THREADS), none()),
                new Override(bot, READ, none())));
        syncTesting(guild, report);

        // ---- pinned panels
        TextChannel requests = guild.getTextChannelById(props.requestsChannelId());
        if (requests == null) {
            report.problems().add("The request channel (MERC_REQUESTS_CHANNEL_ID) wasn't found, so the guide and "
                    + "request panel weren't posted.");
        } else {
            // Only the bot's own access is set here; everyone else's settings on this channel are left alone.
            requests.getManager().putPermissionOverride(guild.getSelfMember(), BOT, none()).complete();
            removeMessage(requests, Layout.MSG_GUIDE, "old request guide (now part of the request panel)", report);
            ensureMessage(requests, Layout.MSG_REQUEST_PANEL, panels.requestPanel(), "Request panel", report);
        }
        ensureMessage(signup, Layout.MSG_SIGNUP, panels.signupPanel(), "Sign-up panel", report);
        ensureMessage(leaderboard, Layout.MSG_LEADERBOARD, panels.leaderboard(), "Leaderboard", report);
        ensureMessage(leaderChannel, Layout.MSG_LEADERS, panels.leaderPanel(), "Leader panel", report);
        for (FamilyFaction f : factions.findActive()) {
            ensureMessage(payouts, Layout.payoutsMessage(f.tornFactionId()), panels.payouts(f),
                    f.name() + " payouts", report);
        }
        syncPayouts(guild); // drops access for any faction leader role that has since been replaced
        Thread.ofVirtual().start(boards::refresh); // fill the boards with any running contracts
        guides.ifAvailable(g -> Thread.ofVirtual().start(g::postAll)); // the PDF guides, if not there yet
        return report;
    }

    /**
     * Makes sure every active tier has its role, board channel and board message, named after
     * the tier. Called by setup and whenever a tier is added or renamed in Tiers & pricing.
     */
    public Report syncTiers(Guild guild) {
        Report report = new Report();
        Role leaders = guild.getRoleById(props.mercManagerRoleId());
        Category service = layout.get(Layout.CAT_SERVICE).map(id -> guild.getCategoryById(id)).orElse(null);
        if (leaders == null || service == null) {
            report.problems().add("Run /merc-setup first.");
            return report;
        }
        syncTiers(guild, service, leaders, report);
        orderServiceChannels(guild, service);
        return report;
    }

    /**
     * The service category's order: sign-up, mercs' chat, contracts, the tier boards (by rank),
     * results, leaderboard, contract threads. Anything else in the category goes after them.
     */
    private void orderServiceChannels(Guild guild, Category service) {
        List<Long> wanted = new ArrayList<>();
        layout.get(Layout.CH_SIGNUP).ifPresent(wanted::add);
        layout.get(Layout.CH_MERCS_CHAT).ifPresent(wanted::add);
        tiers.findActive().stream().sorted(java.util.Comparator.comparingInt(Tier::rank))
                .map(Tier::channelId).filter(java.util.Objects::nonNull).forEach(wanted::add);
        layout.get(Layout.CH_RESULTS).ifPresent(wanted::add);
        layout.get(Layout.CH_LEADERBOARD).ifPresent(wanted::add);
        layout.get(Layout.CH_CONTRACT_CHAT).ifPresent(wanted::add);
        List<TextChannel> now = service.getTextChannels(); // in their current order
        List<TextChannel> order = new ArrayList<>();
        for (long id : wanted) {
            now.stream().filter(c -> c.getIdLong() == id).findFirst().ifPresent(order::add);
        }
        now.stream().filter(c -> !order.contains(c)).forEach(order::add);
        if (order.equals(now)) {
            return; // already in order: no API call
        }
        try {
            var action = service.modifyTextChannelPositions();
            for (int i = 0; i < order.size(); i++) {
                action.selectPosition(order.get(i)).moveTo(i);
            }
            action.complete();
        } catch (Exception e) {
            log.warn("Couldn't reorder the merc service channels: {}", e.getMessage());
        }
    }

    /** Puts {@code first} at the top of the category, in that order; the rest keep theirs. */
    private void orderChannels(Category category, List<Long> first) {
        if (category == null) {
            return;
        }
        List<TextChannel> now = category.getTextChannels();
        List<TextChannel> order = new ArrayList<>();
        for (long id : first) {
            now.stream().filter(c -> c.getIdLong() == id).findFirst().ifPresent(order::add);
        }
        now.stream().filter(c -> !order.contains(c)).forEach(order::add);
        if (order.equals(now)) {
            return;
        }
        try {
            var action = category.modifyTextChannelPositions();
            for (int i = 0; i < order.size(); i++) {
                action.selectPosition(order.get(i)).moveTo(i);
            }
            action.complete();
        } catch (Exception e) {
            log.warn("Couldn't reorder the {} channels: {}", category.getName(), e.getMessage());
        }
    }

    private void syncTiers(Guild guild, Category service, Role leaders, Report report) {
        IPermissionHolder bot = guild.getSelfMember();
        for (Tier tier : tiers.findActive()) {
            Role tierRole = ensureTierRole(guild, tier, report);
            // Only the tier's mercs see its board. Merc Managers who aren't signed up as mercs don't:
            // they could attack from it, and hits by anyone who isn't a merc don't count.
            TextChannel board = ensureTierChannel(guild, tier, service, report, List.of(
                    new Override(guild.getPublicRole(), none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                    new Override(tierRole, READ, BOARD_NO_POSTING),
                    new Override(bot, BOARD_BOT, none())));
            if (leaders.getIdLong() != tierRole.getIdLong() && board.getPermissionOverride(leaders) != null) {
                board.getManager().removePermissionOverride(leaders).complete(); // boards set up before this
                report.repaired().add("#" + board.getName() + ": Merc Managers' access removed");
            }
            Long messageId = boards.ensureBoard(board, tier);
            tiers.setDiscordIds(tier.id(), tierRole.getIdLong(), board.getIdLong(), messageId);
            if (tierRole.getColorRaw() != tier.colour()) {
                tierRole.getManager().setColor(tier.colour()).complete();
            }
        }
    }

    /** Deletes a retired tier's role and board channel. */
    public void removeTier(Guild guild, Tier tier) {
        if (tier.channelId() != null) {
            TextChannel channel = guild.getTextChannelById(tier.channelId());
            if (channel != null) {
                channel.delete().complete();
            }
        }
        if (tier.roleId() != null) {
            Role role = guild.getRoleById(tier.roleId());
            if (role != null) {
                role.delete().complete();
            }
        }
    }

    // ------------------------------------------------------------------ test contracts (scope doc 11.1)

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.BotSettings settings;

    /**
     * #merc-test, in the leaders' category: only testers (and the bot) see it. It holds the test
     * board, test contracts' threads and their results lines. Called by setup and when the testers
     * list changes; anyone no longer a tester loses access.
     */
    public Report syncTesting(Guild guild) {
        Report report = new Report();
        syncTesting(guild, report);
        return report;
    }

    private void syncTesting(Guild guild, Report report) {
        Category leaderCat = layout.get(Layout.CAT_LEADERS).map(guild::getCategoryById).orElse(null);
        if (leaderCat == null) {
            report.problems().add("Run /merc-setup first.");
            return;
        }
        EnumSet<Permission> tester = EnumSet.of(Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY,
                Permission.MESSAGE_SEND, Permission.MESSAGE_SEND_IN_THREADS, Permission.MESSAGE_EMBED_LINKS,
                Permission.MESSAGE_ATTACH_FILES, Permission.MESSAGE_ADD_REACTION);
        EnumSet<Permission> bot = EnumSet.copyOf(BOT);
        bot.addAll(EnumSet.of(Permission.MESSAGE_SEND_IN_THREADS, Permission.CREATE_PRIVATE_THREADS,
                Permission.MANAGE_THREADS));
        List<Override> overrides = new ArrayList<>();
        overrides.add(new Override(guild.getPublicRole(), none(), EnumSet.of(Permission.VIEW_CHANNEL)));
        overrides.add(new Override(guild.getSelfMember(), bot, none()));
        Set<Long> testers = new HashSet<>();
        for (long id : settings.testers()) {
            try {
                overrides.add(new Override(guild.retrieveMemberById(id).complete(), tester, none()));
                testers.add(id);
            } catch (Exception e) {
                report.problems().add("Tester <@" + id + "> isn't in the server, so they can't see #merc-test.");
            }
        }
        TextChannel channel = ensureChannel(guild, Layout.CH_TEST, "merc-test", leaderCat, report, overrides);
        // Testers taken off the list lose access (other members' access is never set on this channel).
        var manager = channel.getManager();
        boolean removed = false;
        for (var o : channel.getMemberPermissionOverrides()) {
            if (o.getIdLong() != guild.getSelfMember().getIdLong() && !testers.contains(o.getIdLong())) {
                manager = manager.removePermissionOverride(o.getIdLong());
                removed = true;
            }
        }
        if (removed) {
            manager.complete();
        }
        layout.put(Layout.MSG_TEST_BOARD, boards.ensureTestBoard(channel));
        Thread.ofVirtual().start(boards::refresh);
    }

    /**
     * Re-applies the permissions that depend on faction leader roles (#merc-management and #merc-payouts)
     * and posts any missing faction payout embeds. Called after a family faction or its leader role changes.
     */
    public void syncPayouts(Guild guild) {
        Role leaders = guild.getRoleById(props.mercManagerRoleId());
        if (leaders == null) {
            return;
        }
        layout.get(Layout.CH_LEADERS).map(id -> guild.getTextChannelById(id)).ifPresent(ch ->
                applyOverridesExactly(ch, leaderPanelOverrides(guild, guild.getPublicRole(), leaders, guild.getSelfMember())));
        Optional<TextChannel> channel = layout.get(Layout.CH_PAYOUTS).map(id -> guild.getTextChannelById(id));
        if (channel.isEmpty()) {
            return;
        }
        Report ignored = new Report();
        applyOverridesExactly(channel.get(), payoutOverrides(guild, guild.getPublicRole(), leaders, guild.getSelfMember()));
        for (FamilyFaction f : factions.findActive()) {
            ensureMessage(channel.get(), Layout.payoutsMessage(f.tornFactionId()), panels.payouts(f),
                    f.name() + " payouts", ignored);
        }
    }

    /**
     * #merc-management: bot embeds only. Merc Managers and faction leaders can see it and use the panel,
     * but nobody can post. Each button still checks who clicked, so Settings etc. stay Merc Manager only.
     */
    private List<Override> leaderPanelOverrides(Guild guild, Role everyone, Role leaders, IPermissionHolder bot) {
        List<Override> list = new ArrayList<>(List.of(
                new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                new Override(leaders, READ, NO_POSTING),
                new Override(bot, BOT, none())));
        list.addAll(factionLeaderReadOnly(guild, leaders));
        return list;
    }

    private List<Override> payoutOverrides(Guild guild, Role everyone, Role leaders, IPermissionHolder bot) {
        List<Override> list = new ArrayList<>(List.of(
                new Override(everyone, none(), EnumSet.of(Permission.VIEW_CHANNEL)),
                new Override(leaders, READ, NO_POSTING),
                new Override(bot, BOT, none())));
        list.addAll(factionLeaderReadOnly(guild, leaders));
        return list;
    }

    /** Read-only access for every family faction's leader role (skipping the Merc Manager role itself). */
    private List<Override> factionLeaderReadOnly(Guild guild, Role leaders) {
        List<Override> list = new ArrayList<>();
        for (FamilyFaction f : factions.findActive()) {
            if (f.leaderRoleId() != null) {
                Role r = guild.getRoleById(f.leaderRoleId());
                if (r != null && !r.equals(leaders)) {
                    list.add(new Override(r, READ, NO_POSTING));
                }
            }
        }
        return list;
    }

    // ------------------------------------------------------------------ roles

    private Role requiredRole(Guild guild, long id, String envName, Report report) {
        Role role = id == 0 ? null : guild.getRoleById(id);
        if (role == null) {
            report.problems().add(envName + " doesn't point at a role in this server.");
        }
        return role;
    }

    private Role ensureRole(Guild guild, String key, String name, Color colour, Report report) {
        Optional<Role> existing = layout.get(key).map(id -> guild.getRoleById(id))
                .or(() -> guild.getRolesByName(name, false).stream().findFirst());
        if (existing.isPresent()) {
            layout.put(key, existing.get().getIdLong());
            return existing.get();
        }
        Role role = guild.createRole().setName(name).setColor(colour).setMentionable(false).complete();
        layout.put(key, role.getIdLong());
        report.created().add("@" + name);
        return role;
    }

    private Role ensureTierRole(Guild guild, Tier tier, Report report) {
        Optional<Role> existing = Optional.ofNullable(tier.roleId()).map(id -> guild.getRoleById(id))
                .or(() -> guild.getRolesByName(tier.name(), false).stream().findFirst());
        if (existing.isPresent()) {
            Role role = existing.get();
            if (!role.getName().equals(tier.name())) {
                role.getManager().setName(tier.name()).complete();
                report.repaired().add("@" + tier.name() + " renamed");
            }
            return role;
        }
        Role role = guild.createRole().setName(tier.name()).setColor(new Color(tier.colour()))
                .setMentionable(false).complete();
        report.created().add("@" + tier.name());
        return role;
    }

    // ------------------------------------------------------------------ channels

    private Category ensureCategory(Guild guild, String key, String name, Report report) {
        Optional<Category> existing = layout.get(key).map(id -> guild.getCategoryById(id))
                .or(() -> guild.getCategoriesByName(name, true).stream().findFirst())
                .or(() -> guild.getCategoriesByName(Fancy.category(name), true).stream().findFirst());
        if (existing.isPresent()) {
            Category cat = existing.get();
            String styled = Fancy.category(name);
            if (!cat.getName().equals(styled)) {
                cat.getManager().setName(styled).complete();
                report.repaired().add(styled + " category renamed");
            }
            layout.put(key, cat.getIdLong());
            return cat;
        }
        Category cat = guild.createCategory(Fancy.category(name)).complete();
        layout.put(key, cat.getIdLong());
        report.created().add(name + " category");
        return cat;
    }

    private TextChannel ensureChannel(Guild guild, String key, String name, Category category, Report report,
                                      List<Override> overrides) {
        Optional<TextChannel> existing = layout.get(key).map(id -> guild.getTextChannelById(id))
                .or(() -> guild.getTextChannelsByName(name, true).stream().findFirst())
                .or(() -> guild.getTextChannelsByName(Fancy.channel(name), true).stream().findFirst());
        TextChannel channel = existing.isPresent()
                ? repair(existing.get(), name, category, overrides, report)
                : create(guild, name, category, overrides, report);
        layout.put(key, channel.getIdLong());
        return channel;
    }

    /**
     * #merc-inbox was replaced by contract chat threads. It's deleted once no request is waiting for
     * approval (older approval cards may still be there; they also show in Leader panel → Contracts).
     */
    private void retireInbox(Guild guild, Report report) {
        Optional<TextChannel> inbox = layout.get(Layout.CH_INBOX).map(guild::getTextChannelById);
        if (inbox.isEmpty()) {
            layout.remove(Layout.CH_INBOX);
            return;
        }
        int waiting = contracts.countStatus("PENDING_APPROVAL");
        if (waiting > 0) {
            report.problems().add("#merc-inbox is kept until the " + waiting + " request" + (waiting == 1 ? "" : "s")
                    + " waiting for approval are handled (Leader panel → Contracts). Run setup again after.");
            return;
        }
        inbox.get().delete().complete();
        layout.remove(Layout.CH_INBOX);
        report.repaired().add("#merc-inbox removed (contract chat threads replace it)");
    }

    private TextChannel ensureTierChannel(Guild guild, Tier tier, Category category, Report report,
                                          List<Override> overrides) {
        String name = tier.channelName();
        Optional<TextChannel> existing = Optional.ofNullable(tier.channelId()).map(id -> guild.getTextChannelById(id))
                .or(() -> guild.getTextChannelsByName(name, true).stream().findFirst())
                .or(() -> guild.getTextChannelsByName(Fancy.channel(name), true).stream().findFirst());
        return existing.isPresent()
                ? repair(existing.get(), name, category, overrides, report)
                : create(guild, name, category, overrides, report);
    }

    private TextChannel create(Guild guild, String name, Category category, List<Override> overrides, Report report) {
        name = Fancy.channel(name);
        var action = guild.createTextChannel(name, category);
        for (Override o : overrides) {
            action = action.addPermissionOverride(o.holder(), o.allow(), o.deny());
        }
        TextChannel channel = action.complete();
        report.created().add("#" + name);
        return channel;
    }

    private TextChannel repair(TextChannel channel, String name, Category category, List<Override> overrides,
                               Report report) {
        // Channels are kept in the server's style ("┃ᴍᴇʀᴄ・ꜱɪɢɴᴜᴘ"); plain names are renamed to it.
        String styled = Fancy.channel(name);
        TextChannelManager manager = channel.getManager();
        boolean changed = false;
        if (!channel.getName().equals(styled)) {
            manager = manager.setName(styled);
            changed = true;
        }
        if (category != null && !category.equals(channel.getParentCategory())) {
            manager = manager.setParent(category);
            changed = true;
        }
        if (changed) {
            manager.complete();
            report.repaired().add("#" + styled + " moved or renamed");
        }
        applyOverrides(channel, overrides);
        return channel;
    }

    /**
     * Like {@link #applyOverrides} but also drops role overrides that aren't in the list, so a faction's
     * old leader role loses access when it changes. Only used on channels whose access the bot owns.
     */
    private void applyOverridesExactly(TextChannel channel, List<Override> overrides) {
        Set<Long> keep = new HashSet<>();
        for (Override o : overrides) {
            keep.add(o.holder().getIdLong());
        }
        TextChannelManager manager = channel.getManager();
        for (var existing : channel.getRolePermissionOverrides()) {
            if (!keep.contains(existing.getIdLong())) {
                manager = manager.removePermissionOverride(existing.getIdLong());
            }
        }
        for (Override o : overrides) {
            manager = manager.putPermissionOverride(o.holder(), o.allow(), o.deny());
        }
        manager.complete();
    }

    private void applyOverrides(TextChannel channel, List<Override> overrides) {
        TextChannelManager manager = channel.getManager();
        for (Override o : overrides) {
            manager = manager.putPermissionOverride(o.holder(), o.allow(), o.deny());
        }
        manager.complete();
    }

    // ------------------------------------------------------------------ messages

    private void ensureMessage(TextChannel channel, String key, Panel panel, String label, Report report) {
        Long id = ensureMessage(channel, layout.get(key), panel, label, report);
        layout.put(key, id);
    }

    /** Deletes a panel that is no longer used, if it is still there, and forgets its ID. */
    private void removeMessage(TextChannel channel, String key, String label, Report report) {
        Optional<Long> id = layout.get(key);
        if (id.isEmpty()) {
            return;
        }
        try {
            channel.deleteMessageById(id.get()).complete();
            report.repaired().add("Removed " + label);
        } catch (ErrorResponseException e) {
            if (e.getErrorResponse() != ErrorResponse.UNKNOWN_MESSAGE) {
                throw e;
            }
        }
        layout.remove(key);
    }

    /** Edits the stored message if it still exists, otherwise posts a new one. Returns its ID. */
    private Long ensureMessage(TextChannel channel, Optional<Long> storedId, Panel panel, String label, Report report) {
        MessageEditData data = new MessageEditBuilder().setEmbeds(panel.embed()).setComponents(panel.rows()).build();
        if (storedId.isPresent()) {
            try {
                if (hashes.changed(storedId.get(), data)) {
                    channel.editMessageById(storedId.get(), data).complete();
                    hashes.remember(storedId.get(), data);
                } else {
                    // Unchanged: only check it still exists (a read, which doesn't count towards the edit limit).
                    channel.retrieveMessageById(storedId.get()).complete();
                }
                return storedId.get();
            } catch (ErrorResponseException e) {
                if (e.getErrorResponse() != ErrorResponse.UNKNOWN_MESSAGE) {
                    throw e;
                }
                log.info("{} was deleted; posting it again", label);
            }
        }
        long id = channel.sendMessage(new MessageCreateBuilder()
                .setEmbeds(panel.embed()).setComponents(panel.rows()).build()).complete().getIdLong();
        hashes.remember(id, data);
        report.created().add(label);
        return id;
    }

    private static EnumSet<Permission> none() {
        return EnumSet.noneOf(Permission.class);
    }

    /** Small helper kept for readability in callers that build reports. */
    static String summarise(Report r) {
        Map<String, List<String>> parts = new LinkedHashMap<>();
        parts.put("Created", r.created());
        parts.put("Repaired", r.repaired());
        StringBuilder sb = new StringBuilder();
        parts.forEach((title, items) -> {
            if (!items.isEmpty()) {
                sb.append("**").append(title).append(":** ").append(String.join(", ", items)).append('\n');
            }
        });
        if (sb.isEmpty() && r.problems().isEmpty()) {
            sb.append("Everything was already in place; permissions and panels refreshed.\n");
        }
        Consumer<String> problem = p -> sb.append("⚠️ ").append(p).append('\n');
        r.problems().forEach(problem);
        return sb.toString().trim();
    }
}
