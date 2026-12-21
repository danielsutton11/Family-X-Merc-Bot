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
import java.util.List;

/**
 * Each contract's private thread in #merc-contract-threads: the requester and Merc Managers talk
 * there, the control panel sits at the bottom, and everything the bot used to DM the requester
 * (approval, invoices, reminders, notices) is posted there. Opened when the quote is accepted; a
 * job every minute opens any that are missing (older contracts, or a Discord hiccup).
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
    @org.springframework.beans.factory.annotation.Autowired
    private ControlPanelService panels;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.discord.Dms dms;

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

    /**
     * Creates the thread, then posts one message tagging the requester and the Merc Managers role,
     * which adds them all (a tag in a private thread adds whoever it names) and pings them once,
     * then the control panel. Does nothing if it already has one.
     */
    public synchronized void open(Contract c) {
        Contract now = contracts.find(c.id()).orElse(c);
        if (now.threadId() != null) {
            return;
        }
        // A test contract's thread is in #merc-test, which only testers can see (scope doc 11.1).
        TextChannel channel = now.test() ? testChannel() : chatChannel();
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
        Long tierRole = tiers.find(now.tierId()).map(TierRepository.Tier::roleId).orElse(null);
        String tags = now.test() ? (requester == null ? "" : "<@" + requester + "> 🧪 Test contract: only testers see this.")
                : (requester == null ? "" : "<@" + requester + "> ")
                + (props.mercManagerRoleId() == 0 ? "" : "<@&" + props.mercManagerRoleId() + "> ")
                + (tierRole == null ? "" : "<@&" + tierRole + ">"); // the mercs who'll work it
        try {
            thread.sendMessage(tags.isBlank() ? "\u200b" : tags.trim()).setEmbeds(starter(now))
                    .setAllowedMentions(java.util.EnumSet.of(net.dv8tion.jda.api.entities.Message.MentionType.USER,
                            net.dv8tion.jda.api.entities.Message.MentionType.ROLE))
                    .complete();
        } catch (Exception e) {
            log.info("Couldn't post in the thread for {}: {}", now.ref(), e.getMessage());
        }
        panels.postInThread(now.id());
    }

    /**
     * Posts a message for the requester in the contract's thread (the panel then moves back under
     * it), or DMs it when the contract has no thread. {@code done} (may be null) says whether it got through.
     */
    public void send(long contractId, MessageEmbed embed, net.dv8tion.jda.api.utils.FileUpload file,
                     java.util.function.Consumer<Boolean> done, net.dv8tion.jda.api.components.actionrow.ActionRow... rows) {
        send(contractId, false, null, embed, file == null ? List.of() : List.of(file), done, rows);
    }

    /**
     * As {@link #send(long, MessageEmbed, net.dv8tion.jda.api.utils.FileUpload, java.util.function.Consumer,
     * net.dv8tion.jda.api.components.actionrow.ActionRow...)}, tagging the requester in the thread (invoices,
     * payments, reminders), with an optional line after the tag.
     */
    public void sendTagged(long contractId, String line, MessageEmbed embed, net.dv8tion.jda.api.utils.FileUpload file,
                           java.util.function.Consumer<Boolean> done, net.dv8tion.jda.api.components.actionrow.ActionRow... rows) {
        send(contractId, true, line, embed, file == null ? List.of() : List.of(file), done, rows);
    }

    /** As above, with several files (an invoice and its own-faction hits). */
    public void sendTaggedFiles(long contractId, String line, MessageEmbed embed, List<net.dv8tion.jda.api.utils.FileUpload> files,
                           java.util.function.Consumer<Boolean> done, net.dv8tion.jda.api.components.actionrow.ActionRow... rows) {
        send(contractId, true, line, embed, files, done, rows);
    }

    /**
     * An invoice (or reminder) carrying the payee buttons: as {@link #sendTaggedFiles}, also handing over
     * the message with the buttons, so they can be kept up to date. {@code sent} gets (message, wasDm).
     */
    public void sendInvoice(long contractId, String line, MessageEmbed embed, List<net.dv8tion.jda.api.utils.FileUpload> files,
                            java.util.function.BiConsumer<net.dv8tion.jda.api.entities.Message, Boolean> sent,
                            java.util.function.Consumer<Boolean> done, net.dv8tion.jda.api.components.actionrow.ActionRow... rows) {
        send(contractId, true, line, embed, files, done, sent, rows);
    }

    private void send(long contractId, boolean tag, String line, MessageEmbed embed,
                      List<net.dv8tion.jda.api.utils.FileUpload> files, java.util.function.Consumer<Boolean> done,
                      net.dv8tion.jda.api.components.actionrow.ActionRow... rows) {
        send(contractId, tag, line, embed, files, done, null, rows);
    }

    private void send(long contractId, boolean tag, String line, MessageEmbed embed,
                      List<net.dv8tion.jda.api.utils.FileUpload> files, java.util.function.Consumer<Boolean> done,
                      java.util.function.BiConsumer<net.dv8tion.jda.api.entities.Message, Boolean> sent,
                      net.dv8tion.jda.api.components.actionrow.ActionRow... rows) {
        Contract c = contracts.find(contractId).orElse(null);
        if (c != null && c.mercMe()) {
            if (done != null) {
                done.accept(true); // Hit Me has no thread and sends the requester nothing
            }
            return;
        }
        JDA api = jda.getIfAvailable();
        ThreadChannel thread = c == null || c.threadId() == null || api == null ? null : api.getThreadChannelById(c.threadId());
        if (thread == null) {
            Long requester = c == null ? null
                    : requesters.requester(c.requesterId()).map(RequestRepositories.Requester::discordId).orElse(null);
            if (requester == null) {
                if (done != null) {
                    done.accept(false);
                }
                return;
            }
            if (sent != null) {
                dms.send(requester, embed, files, m -> sent.accept(m, true), done == null ? ok -> { } : done, rows);
            } else if (!files.isEmpty()) {
                dms.send(requester, embed, files, done == null ? ok -> { } : done, rows);
            } else {
                dms.send(requester, (com.familyx.mercbot.discord.Dms.Clean) null, embed, done == null ? ok -> { } : done, rows);
            }
            return;
        }
        var msg = new net.dv8tion.jda.api.utils.messages.MessageCreateBuilder().setEmbeds(embed)
                .setComponents(java.util.List.of(rows));
        if (tag) {
            Long requester = requesters.requester(c.requesterId()).map(RequestRepositories.Requester::discordId).orElse(null);
            String content = (requester == null ? "" : "<@" + requester + ">")
                    + (line == null || line.isBlank() ? "" : (requester == null ? "" : " ") + line);
            if (!content.isBlank()) {
                msg.setContent(content).setAllowedMentions(java.util.EnumSet.of(
                        net.dv8tion.jda.api.entities.Message.MentionType.USER));
            }
        }
        if (!files.isEmpty()) {
            msg.setFiles(files);
        }
        thread.sendMessage(msg.build()).queue(m -> {
            if (sent != null) {
                sent.accept(m, false);
            }
            panels.moveToBottomSoon(contractId);
            if (done != null) {
                done.accept(true);
            }
        }, e -> {
            log.info("Couldn't post in the thread for {}: {}", c.ref(), e.getMessage());
            if (done != null) {
                done.accept(false);
            }
        });
    }

    /** Posts in the contract's thread tagging a role (which adds its members to the thread). Nothing if there's no thread. */
    public void sendToRole(long contractId, Long roleId, MessageEmbed embed) {
        Contract c = contracts.find(contractId).orElse(null);
        JDA api = jda.getIfAvailable();
        ThreadChannel thread = c == null || c.threadId() == null || api == null ? null : api.getThreadChannelById(c.threadId());
        if (thread == null) {
            return;
        }
        var msg = new net.dv8tion.jda.api.utils.messages.MessageCreateBuilder().setEmbeds(embed);
        if (roleId != null) {
            msg.setContent("<@&" + roleId + ">").setAllowedMentions(java.util.EnumSet.of(
                    net.dv8tion.jda.api.entities.Message.MentionType.ROLE));
        }
        thread.sendMessage(msg.build()).queue(m -> panels.moveToBottomSoon(contractId),
                e -> log.info("Couldn't post in the thread for {}: {}", c.ref(), e.getMessage()));
    }

    public void send(long contractId, MessageEmbed embed, net.dv8tion.jda.api.components.actionrow.ActionRow... rows) {
        send(contractId, embed, null, null, rows);
    }

    private MessageEmbed starter(Contract c) {
        String tier = tiers.find(c.tierId()).map(TierRepository.Tier::name).orElse("Tier");
        String when = c.mode() == Mode.HITS
                ? c.hitsPerTarget() + (c.hitsPerTarget() != null && c.hitsPerTarget() == 1 ? " hit" : " hits")
                : (c.startsAt() == null ? "now" : SHOW.format(c.startsAt())) + " → "
                + (c.endsAt() == null ? "no end" : SHOW.format(c.endsAt()) + " TCT");
        return new EmbedBuilder().setColor(Panels.PRIVATE).setAuthor("CONTRACT " + c.ref())
                .setTitle("💬  Contract chat")
                .setDescription("Chat about this contract here. Merc Managers can read and reply. Your control panel, "
                        + "invoices and updates are posted here too.\n-# " + tier + " · "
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

    private TextChannel testChannel() {
        JDA api = jda.getIfAvailable();
        return api == null ? null : layout.get(Layout.CH_TEST).map(api::getTextChannelById).orElse(null);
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
        // A test contract's notes never reach Merc Managers (scope doc 11.1).
        String fallback = c.test() ? Layout.CH_TEST : Layout.CH_LEADERS;
        if (thread != null) {
            thread.sendMessageEmbeds(embed).queue(m -> panels.moveToBottomSoon(c.id()),
                    e -> cards.post(fallback, kind, embed, keep));
            return;
        }
        cards.post(fallback, kind, embed, keep);
    }

    /**
     * Brings the contract's thread in line with its delegates: adds these people and removes
     * those, so they can see and use the panel. Unarchives the thread first if it was asleep.
     */
    public void syncMembers(Contract c, java.util.Collection<Long> add, java.util.Collection<Long> remove) {
        JDA api = jda.getIfAvailable();
        Long threadId = contracts.find(c.id()).map(Contract::threadId).orElse(null);
        ThreadChannel thread = api == null || threadId == null ? null : api.getThreadChannelById(threadId);
        if (thread == null) {
            return;
        }
        if (thread.isArchived()) {
            try {
                thread.getManager().setArchived(false).complete();
            } catch (Exception e) {
                log.info("Couldn't wake the thread for {}: {}", c.ref(), e.getMessage());
            }
        }
        add.forEach(id -> thread.addThreadMemberById(id).queue(null,
                e -> log.info("Couldn't add {} to the thread for {}: {}", id, c.ref(), e.getMessage())));
        remove.forEach(id -> thread.removeThreadMemberById(id).queue(null,
                e -> log.info("Couldn't remove {} from the thread for {}: {}", id, c.ref(), e.getMessage())));
    }
}
