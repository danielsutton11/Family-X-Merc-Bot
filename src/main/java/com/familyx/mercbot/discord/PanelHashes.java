package com.familyx.mercbot.discord;

import com.familyx.mercbot.settings.SettingsRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import net.dv8tion.jda.api.utils.messages.MessageEditData;
import jakarta.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Remembers what each bot message last looked like, so unchanged messages aren't edited again.
 * Discord limits how fast a bot can edit messages in one channel; skipping no-op edits keeps
 * /merc-setup and panel refreshes clear of that limit. Embed timestamps are ignored when
 * comparing, so a "Last updated" time alone never counts as a change.
 *
 * <p>Each entry is stored as {@code hash@epochSeconds}, the last time that message was edited.
 * Entries not edited for {@link #KEEP_FOR} are dropped (deleted messages, finished contracts),
 * so the list doesn't grow forever; a dropped message that's edited again just gets one edit
 * that might not have been needed.
 *
 * <p>The list lives in memory and is saved to the settings table at most once a minute (and on
 * shutdown), not on every edit: boards change many times a minute while a contract is live, and
 * each save rewrote the whole list. After a crash, at most a minute of edits might be sent once
 * more, which does no harm.
 */
@Component
public class PanelHashes {

    private static final String SETTINGS_KEY = "discord.messageHashes";
    static final java.time.Duration KEEP_FOR = java.time.Duration.ofDays(30);
    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() { };

    private final SettingsRepository settings;
    private volatile Map<String, String> cache;
    /** Something was remembered since the last save. */
    private volatile boolean dirty;

    public PanelHashes(SettingsRepository settings) {
        this.settings = settings;
    }

    /** True if this content differs from what was last sent to the message. */
    public boolean changed(long messageId, MessageEditData data) {
        String stored = hashes().get(Long.toString(messageId));
        return stored == null || !hash(data).equals(hashOf(stored));
    }

    /** Records what the message now shows. */
    public void remember(long messageId, MessageEditData data) {
        hashes().put(Long.toString(messageId), hash(data) + "@" + java.time.Instant.now().getEpochSecond());
        dirty = true;
    }

    /** Every minute: saves the list if anything changed, dropping entries unused for 30 days. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void saveIfChanged() {
        if (dirty) {
            save();
        }
    }

    /** On shutdown (a deploy or restart), so the latest edits aren't sent again. */
    @PreDestroy
    public void saveOnShutdown() {
        if (dirty) {
            save();
        }
    }

    /** Writes the list now. */
    public synchronized void save() {
        dirty = false; // set first: an edit remembered during the write marks it dirty again
        long now = java.time.Instant.now().getEpochSecond();
        long oldest = now - KEEP_FOR.toSeconds();
        Map<String, String> c = hashes();
        c.values().removeIf(v -> editedAt(v, now) < oldest);
        try {
            settings.put(SETTINGS_KEY, new HashMap<>(c), null);
        } catch (RuntimeException e) {
            dirty = true; // try again next minute
            throw e;
        }
    }

    private Map<String, String> hashes() {
        Map<String, String> c = cache;
        if (c != null) {
            return c;
        }
        synchronized (this) {
            if (cache == null) {
                Map<String, String> loaded = new ConcurrentHashMap<>(settings.get(SETTINGS_KEY, TYPE).orElseGet(Map::of));
                // Entries saved before timestamps were added: count them as edited now, so they're
                // dropped 30 days from here unless their message is edited again.
                String stamp = "@" + java.time.Instant.now().getEpochSecond();
                loaded.replaceAll((k, v) -> v.indexOf('@') < 0 ? v + stamp : v);
                cache = loaded;
            }
            return cache;
        }
    }

    /** The hash part of a stored entry (entries from before timestamps were added are the hash alone). */
    static String hashOf(String stored) {
        int at = stored.indexOf('@');
        return at < 0 ? stored : stored.substring(0, at);
    }

    /** When the entry was last edited (an unreadable time counts as now). */
    static long editedAt(String stored, long now) {
        int at = stored.indexOf('@');
        if (at < 0) {
            return now;
        }
        try {
            return Long.parseLong(stored.substring(at + 1));
        } catch (NumberFormatException e) {
            return now;
        }
    }

    static String hash(MessageEditData data) {
        String json = data.toData().toString().replaceAll("\"timestamp\"\\s*:\\s*\"[^\"]*\"", "");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
