package com.familyx.mercbot.contract;

import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.discord.ChannelCards;
import com.familyx.mercbot.discord.Layout;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.RequestRepositories;
import com.familyx.mercbot.tier.TierRepository;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Each live contract's private thread in #merc-contract-chat, where the requester and Merc Managers
 * talk (replaces the inbox). Opened as soon as the contract goes live; a job every minute opens any
 * that are missing (contracts live before this existed, or a Discord hiccup).
 */
@Service
public class ContractThreads {

    private static final Logger log = LoggerFactory.getLogger(ContractThreads.class);
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneOffset.UTC);

    private final ContractRepository contracts;
    private final RequestRepositories requesters;
    private final TierRepository tiers;
    private final ResultsFeed feed;
    private final ChannelCards cards;
    private final Layout layout;
    private final BotProperties props;
    private final ObjectProvider<JDA> jda;

    public ContractThreads(ContractRepository contracts, RequestRepositories requesters, TierRepository tiers,
                           ResultsFeed feed, ChannelCards cards, Layout layout, BotProperties props,
                           ObjectProvider<JDA> jda) {
        this.contracts = contracts;
        this.requesters = requesters;
        this.tiers = tiers;
        this.feed = feed;
        this.cards = cards;
        this.layout = layout;
        this.props = props;
        this.jda = jda;
    }

    /** Opens the contract's thread in the background (it went live just now). */
    public void openSoon(long contractId) {
        Thread.ofVirtual().start(() -> contracts.find(contractId).ifPresent(this::open));
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void ensure() {
        try {
            if (chatChannel() == null) {
                return; // not set up yet: /merc-setup creates the channel
            }
            for (Contract c : contracts.withoutThread()) {
                open(c);
            }
        } catch (Exception e) {
            log.warn("Opening contract threads failed: {}", e.getMessage());
        }
    }

    /** Creates the thread and adds the requester and every Merc Manager. Does nothing if it already has one. */
    public synchronized void open(Contract c) {
        Contract now = contracts.find(c.id()).orElse(c);
        if (now.threadId() != null) {
            return;
        }
        TextChannel channel = chatChannel();
        if (channel == null) {
            return;
        }
        ThreadChannel thread;
        try {
            thread = channel.createThreadChannel(threadName(now), true)
                    .setInvitable(false)
                    .setAutoArchiveDuration(ThreadChannel.AutoArchiveDuration.TIME_1_WEEK)
                    .complete();
        } catch (Exception e) {
            log.warn("Couldn't open the thread for {}: {}", now.ref(), e.getMessage());
            return;
        }
        contracts.setThread(now.id(), thread.getIdLong());
        Long requester = requesters.requester(now.requesterId()).map(RequestRepositories.Requester::discordId).orElse(null);
        if (requester != null) {
            thread.addThreadMemberById(requester).queue(null,
                    e -> log.info("Couldn't add the requester of {} to its thread: {}", now.ref(), e.getMessage()));
        }
        addManagers(thread);
        thread.sendMessage(requester == null ? "" : "<@" + requester + ">")
                .setEmbeds(starter(now))
                .queue(null, e -> log.info("Couldn't post in the thread for {}: {}", now.ref(), e.getMessage()));
    }

    private void addManagers(ThreadChannel thread) {
        Guild guild = thread.getGuild();
        Role managers = guild.getRoleById(props.mercManagerRoleId());
        if (managers == null) {
            return;
        }
        guild.findMembersWithRoles(managers).onSuccess(list -> {
            for (Member m : list) {
                if (!m.getUser().isBot()) {
                    thread.addThreadMember(m).queue(null, e -> { });
                }
            }
        });
    }

    private MessageEmbed starter(Contract c) {
        String tier = tiers.find(c.tierId()).map(TierRepository.Tier::name).orElse("Tier");
        String when = c.mode() == Mode.HITS
                ? c.hitsPerTarget() + (c.hitsPerTarget() != null && c.hitsPerTarget() == 1 ? " hit" : " hits")
                : (c.startsAt() == null ? "now" : SHOW.format(c.startsAt())) + " → "
                + (c.endsAt() == null ? "no end" : SHOW.format(c.endsAt()) + " TCT");
        return new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                .setTitle("💬  Contract chat")
                .setDescription("Chat about this contract here. Merc Managers can read and reply.\n-# " + tier + " · "
                        + c.attack().label + " · " + when)
                .build();
    }

    private String threadName(Contract c) {
        String name = c.ref() + " · " + feed.targetName(c, contracts.targetCount(c.id()));
        return name.length() <= 100 ? name : name.substring(0, 99) + "…";
    }

    private TextChannel chatChannel() {
        JDA api = jda.getIfAvailable();
        return api == null ? null : layout.get(Layout.CH_CONTRACT_CHAT).map(api::getTextChannelById).orElse(null);
    }

    /** A link button to the contract's thread, for DMs to the requester; empty when it hasn't one yet. */
    public java.util.Optional<net.dv8tion.jda.api.components.buttons.Button> chatButton(long contractId) {
        return contracts.find(contractId).map(Contract::threadId).map(t -> net.dv8tion.jda.api.components.buttons.Button
                .link("https://discord.com/channels/" + props.guildId() + "/" + t, "Contract chat")
                .withEmoji(net.dv8tion.jda.api.entities.emoji.Emoji.fromUnicode("💬")));
    }

    /** The chat button as DM rows: none, or one row. */
    public net.dv8tion.jda.api.components.actionrow.ActionRow[] chatRows(long contractId) {
        return chatButton(contractId).map(b -> new net.dv8tion.jda.api.components.actionrow.ActionRow[] {
                net.dv8tion.jda.api.components.actionrow.ActionRow.of(b)})
                .orElse(new net.dv8tion.jda.api.components.actionrow.ActionRow[0]);
    }

    /** "<#id>" for the contract's thread, or null when it hasn't one yet. */
    public static String mention(Contract c) {
        return c.threadId() == null ? null : "<#" + c.threadId() + ">";
    }

    /**
     * A note about the contract: in its thread when it has one, otherwise a short-lived card in
     * #merc-management (deleted after {@code keep}).
     */
    public void note(Contract c, String kind, MessageEmbed embed, Duration keep) {
        JDA api = jda.getIfAvailable();
        Long threadId = contracts.find(c.id()).map(Contract::threadId).orElse(null);
        ThreadChannel thread = api == null || threadId == null ? null : api.getThreadChannelById(threadId);
        if (thread != null) {
            thread.sendMessageEmbeds(embed).queue(null, e -> cards.post(Layout.CH_LEADERS, kind, embed, keep));
            return;
        }
        cards.post(Layout.CH_LEADERS, kind, embed, keep);
    }
}
