package com.familyx.mercbot.e2e;

import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.dm.DmRepository;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.utils.FileUpload;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Stands in for Discord DMs: records every DM instead of sending it, and tracks cleanup rows the
 * way the real one does. Users in {@link #closed} have DMs turned off, so sends to them fail.
 */
public class RecordingDms extends Dms {

    /** One DM as the bot would have sent it. */
    public record Sent(long to, Clean clean, String author, String title, String description, String text,
                       boolean withFile, int rows) {
        public String all() {
            return String.join(" | ", nz(author), nz(title), nz(description), nz(text));
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }
    }

    private final DmRepository tracked;
    private final List<Sent> sent = Collections.synchronizedList(new ArrayList<>());
    public final Set<Long> closed = Collections.synchronizedSet(new HashSet<>());
    private final AtomicLong nextId = new AtomicLong(1_000_000);

    public RecordingDms(JDA jda, DmRepository tracked) {
        super(jda, tracked);
        this.tracked = tracked;
    }

    public void reset() {
        fileNames.clear();
        sent.clear();
        closed.clear();
    }

    public List<Sent> all() {
        synchronized (sent) {
            return List.copyOf(sent);
        }
    }

    public List<Sent> to(long discordId) {
        return all().stream().filter(s -> s.to() == discordId).toList();
    }

    /** DMs to this user whose author, title, description or text contains {@code words}. */
    public List<Sent> to(long discordId, String words) {
        return to(discordId).stream().filter(s -> s.all().contains(words)).toList();
    }

    private boolean record(long to, Clean clean, MessageEmbed e, String text, boolean file, int rows) {
        if (closed.contains(to)) {
            return false;
        }
        sent.add(new Sent(to, clean, e == null || e.getAuthor() == null ? null : e.getAuthor().getName(),
                e == null ? null : e.getTitle(), e == null ? null : e.getDescription(), text, file, rows));
        if (clean != null) {
            if (clean.replaces() && clean.ref() != null) {
                tracked.expire(to, clean.kind(), clean.ref());
            }
            tracked.track(to, nextId.incrementAndGet(), clean.kind(), clean.ref(),
                    clean.after() == null ? null : java.time.Instant.now().plus(clean.after()));
        }
        return true;
    }

    @Override
    public void send(long discordId, MessageEmbed embed, ActionRow... rows) {
        record(discordId, null, embed, null, false, rows.length);
    }

    @Override
    public void send(long discordId, Clean clean, MessageEmbed embed, ActionRow... rows) {
        record(discordId, clean, embed, null, false, rows.length);
    }

    @Override
    public void sendText(long discordId, Clean clean, String text) {
        record(discordId, clean, null, text, false, 0);
    }

    @Override
    public void send(long discordId, MessageEmbed embed, FileUpload file, ActionRow... rows) {
        record(discordId, null, embed, null, true, rows.length);
    }

    @Override
    public void send(long discordId, Clean clean, MessageEmbed embed, Consumer<Boolean> done, ActionRow... rows) {
        done.accept(record(discordId, clean, embed, null, false, rows.length));
    }

    @Override
    public void send(long discordId, MessageEmbed embed, FileUpload file, Consumer<Boolean> done, ActionRow... rows) {
        done.accept(record(discordId, null, embed, null, true, rows.length));
    }

    /** File names of every DM sent with files, in order (an invoice and its own-faction list). */
    public final List<List<String>> fileNames = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void send(long discordId, MessageEmbed embed, List<FileUpload> files, Consumer<Boolean> done,
                     ActionRow... rows) {
        boolean ok = record(discordId, null, embed, null, true, rows.length);
        if (ok) {
            fileNames.add(files.stream().map(FileUpload::getName).toList());
        }
        done.accept(ok);
    }

    @Override
    public void send(long discordId, MessageEmbed embed, List<FileUpload> files,
                     Consumer<net.dv8tion.jda.api.entities.Message> sent, Consumer<Boolean> done, ActionRow... rows) {
        boolean ok = record(discordId, null, embed, null, !files.isEmpty(), rows.length);
        if (ok && !files.isEmpty()) {
            fileNames.add(files.stream().map(FileUpload::getName).toList());
        }
        done.accept(ok); // no real message to track in tests
    }

    @Override
    public boolean sendNow(long discordId, MessageEmbed embed) {
        return record(discordId, null, embed, null, false, 0);
    }

    @Override
    public boolean sendNow(long discordId, Clean clean, MessageEmbed embed) {
        return record(discordId, clean, embed, null, false, 0);
    }
}
