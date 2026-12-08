package com.familyx.mercbot.discord;

import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.settings.SettingsRepository;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.utils.FileUpload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Posts the PDF guides (src/main/resources/guides) in their channels: requesters in #merc-requests,
 * mercs in #merc-signup, faction leaders, Merc Managers and payments in #merc-management. Each is posted once and
 * replaced (old message deleted, new one posted) only when its files or text change, so restarts
 * and ordinary deploys leave the channels alone. Runs on start-up and after /merc-setup.
 */
@Component
@ConditionalOnProperty(name = "mercbot.discord.enabled", havingValue = "true", matchIfMissing = true)
public class GuidePoster {

    private static final Logger log = LoggerFactory.getLogger(GuidePoster.class);

    /** One guide message: where it goes, what it says, which PDFs it carries. */
    record Guide(String key, String text, List<String> files) { }

    static final List<Guide> GUIDES = List.of(
            new Guide("requesters", "📘  **Requester guide:** how to request, follow your contract and pay.",
                    List.of("Merc Bot guide - Requesters.pdf")),
            new Guide("mercs", "📘  **Merc guide:** signing up, boards, claims and getting paid.",
                    List.of("Merc Bot guide - Mercs.pdf")),
            new Guide("leaders", "📘  **Leader guides:** faction leaders (keys, payouts, settlement), Merc Managers "
                    + "(running the service) and payments (from requester to every merc, across the factions).",
                    List.of("Merc Bot guide - Faction leaders.pdf", "Merc Bot guide - Merc Managers.pdf",
                            "Merc Bot guide - Payments.pdf")));

    private final ObjectProvider<JDA> jda;
    private final Layout layout;
    private final BotProperties props;
    private final SettingsRepository settings;

    public GuidePoster(ObjectProvider<JDA> jda, Layout layout, BotProperties props, SettingsRepository settings) {
        this.jda = jda;
        this.layout = layout;
        this.props = props;
        this.settings = settings;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStart() {
        Thread.ofVirtual().start(this::postAll);
    }

    public synchronized void postAll() {
        for (Guide g : GUIDES) {
            try {
                post(g);
            } catch (Exception e) {
                log.warn("Couldn't post the {} guide: {}", g.key(), e.getMessage());
            }
        }
    }

    private Optional<Long> channelFor(String key) {
        return switch (key) {
            case "requesters" -> props.requestsChannelId() == 0 ? Optional.empty() : Optional.of(props.requestsChannelId());
            case "mercs" -> layout.get(Layout.CH_SIGNUP);
            default -> layout.get(Layout.CH_LEADERS);
        };
    }

    private void post(Guide g) throws Exception {
        JDA api = jda.getIfAvailable();
        Optional<Long> channelId = channelFor(g.key());
        if (api == null || channelId.isEmpty()) {
            return; // not set up yet: /merc-setup posts it
        }
        TextChannel ch = api.getTextChannelById(channelId.get());
        if (ch == null) {
            return;
        }
        List<byte[]> bytes = new ArrayList<>();
        for (String f : g.files()) {
            bytes.add(new ClassPathResource("guides/" + f).getContentAsByteArray());
        }
        String hash = hash(g, bytes);
        String hashKey = "guides." + g.key() + ".hash";
        String msgKey = "guides." + g.key() + ".message";
        Optional<Long> existing = settings.get(msgKey, Long.class);
        Optional<String> postedHash = settings.get(hashKey, String.class);
        Optional<Long> postedIn = settings.get("guides." + g.key() + ".channel", Long.class);
        if (existing.isPresent() && postedHash.filter(hash::equals).isPresent()
                && postedIn.filter(channelId.get()::equals).isPresent() && stillThere(ch, existing.get())) {
            return; // unchanged
        }
        existing.ifPresent(id -> postedIn.map(api::getTextChannelById).orElse(ch).deleteMessageById(id)
                .queue(null, ignored -> { }));
        List<FileUpload> uploads = new ArrayList<>();
        for (int i = 0; i < g.files().size(); i++) {
            uploads.add(FileUpload.fromData(bytes.get(i), g.files().get(i)));
        }
        long id = ch.sendMessage(g.text()).addFiles(uploads).complete().getIdLong();
        settings.put(msgKey, id, null);
        settings.put(hashKey, hash, null);
        settings.put("guides." + g.key() + ".channel", channelId.get(), null);
        log.info("Posted the {} guide in #{}", g.key(), ch.getName());
    }

    private static boolean stillThere(TextChannel ch, long id) {
        try {
            ch.retrieveMessageById(id).complete();
            return true;
        } catch (Exception e) {
            return false; // deleted by hand: post it again
        }
    }

    static String hash(Guide g, List<byte[]> files) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(g.text().getBytes(StandardCharsets.UTF_8));
        for (byte[] b : files) {
            md.update(b);
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
