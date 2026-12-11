package com.familyx.mercbot.payment;

import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.settings.BotSettings.Payee;
import com.familyx.mercbot.torn.TornKeyPool;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Picks who an invoice is paid to: the payee seen on Torn most recently, so the requester isn't
 * left waiting on someone who's away. Falls back to taking turns when Torn can't be asked.
 */
@Component
public class PayeeChooser {

    private static final Logger log = LoggerFactory.getLogger(PayeeChooser.class);

    private final BotSettings settings;
    private final TornKeyPool pool;

    public PayeeChooser(BotSettings settings, TornKeyPool pool) {
        this.settings = settings;
        this.pool = pool;
    }

    /** A payee and when they were last active on Torn (null when it couldn't be read). */
    public record Seen(Payee payee, Instant lastAction, boolean online) { }

    public Optional<Payee> choose() {
        List<Payee> list = settings.payees();
        if (list.isEmpty()) {
            return Optional.empty();
        }
        List<Seen> seen = new ArrayList<>();
        for (Payee p : list) {
            try {
                JsonNode last = pool.call(TornKeyPool.Scope.any(), "/user/" + p.tornId() + "/profile", Map.of())
                        .path("profile").path("last_action");
                long ts = last.path("timestamp").asLong(0);
                seen.add(new Seen(p, ts > 0 ? Instant.ofEpochSecond(ts) : null,
                        "Online".equalsIgnoreCase(last.path("status").asText(""))));
            } catch (Exception e) {
                log.info("Couldn't read payee {}'s last action: {}", p.tornId(), e.getMessage());
                seen.add(new Seen(p, null, false));
            }
        }
        return mostRecent(seen).or(settings::nextPayee);
    }

    /** Online first, then the latest last action; empty when nobody's last action could be read. */
    public static Optional<Payee> mostRecent(List<Seen> seen) {
        return seen.stream().filter(s -> s.lastAction() != null)
                .max(Comparator.comparing(Seen::online).thenComparing(Seen::lastAction))
                .map(Seen::payee);
    }
}
