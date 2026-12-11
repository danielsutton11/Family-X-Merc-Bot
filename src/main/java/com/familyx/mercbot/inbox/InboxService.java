package com.familyx.mercbot.inbox;

import com.familyx.mercbot.inbox.InboxRepository.Message;
import com.familyx.mercbot.request.ContractRepository.Contract;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Messages sent through the old inbox, before contract chat threads replaced it (Dec 2026). Kept
 * so leaders can still read them on the contract's page; nothing new is written.
 */
@Service
public class InboxService {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.UK)
            .withZone(ZoneOffset.UTC);

    private final InboxRepository repo;

    public InboxService(InboxRepository repo) {
        this.repo = repo;
    }

    /** The latest five messages as a field value, or null when there are none. */
    public String conversation(Contract c) {
        List<Message> recent = repo.recent(c.id(), 5);
        if (recent.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Message m : recent) {
            sb.append("**").append(m.authorName() == null ? (m.toLeaders() ? "Requester" : "Leader") : m.authorName())
                    .append("** · ").append(WHEN.format(m.createdAt())).append('\n')
                    .append(quote(m.text(), 150)).append('\n');
        }
        int total = repo.count(c.id());
        sb.append("-# ").append(total > recent.size() ? "last " + recent.size() + " of " + total
                : total + (total == 1 ? " message" : " messages")).append(" from before contract chat");
        String out = sb.toString();
        return out.length() <= 1024 ? out : out.substring(out.length() - 1020);
    }

    static String quote(String s, int max) {
        String t = s == null ? "" : s.strip();
        return t.length() <= max ? t : t.substring(0, Math.max(1, max - 1)) + "…";
    }
}
