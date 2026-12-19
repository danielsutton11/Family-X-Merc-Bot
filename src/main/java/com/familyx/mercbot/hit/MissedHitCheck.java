package com.familyx.mercbot.hit;

import com.familyx.mercbot.faction.FamilyFactionRepository;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.MercRepository.Merc;
import com.familyx.mercbot.torn.TornKeyPool;
import com.familyx.mercbot.torn.TornKeyPool.Scope;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A leader pastes an attack log link the bot didn't count. The log tells us when the attack was and
 * who made it; the attacker's faction log around then is read again and run through the usual checks,
 * so the hit is accepted or rejected exactly as if the bot had seen it at the time.
 */
@Service
public class MissedHitCheck {

    private static final Pattern CODE = Pattern.compile("([0-9a-fA-F]{32})");
    /** The faction log is read from just before the attack to this long after it. */
    private static final long WINDOW_AFTER_S = 900;

    public record Outcome(boolean found, String message) { }

    private final TornKeyPool pool;
    private final MercRepository mercs;
    private final FamilyFactionRepository factions;
    private final AttackPoller poller;
    private final JdbcClient jdbc;

    public MissedHitCheck(TornKeyPool pool, MercRepository mercs, FamilyFactionRepository factions,
                          AttackPoller poller, JdbcClient jdbc) {
        this.pool = pool;
        this.mercs = mercs;
        this.factions = factions;
        this.poller = poller;
        this.jdbc = jdbc;
    }

    /** The 32-character code from an attack log link (or the code on its own), or null. */
    public static String code(String input) {
        if (input == null) {
            return null;
        }
        Matcher m = CODE.matcher(input.trim());
        return m.find() ? m.group(1).toLowerCase() : null;
    }

    public Outcome check(String input) {
        String code = code(input);
        if (code == null) {
            return new Outcome(false, "That doesn't look like an attack log link. Paste the whole link from Torn.");
        }
        Optional<Outcome> known = recorded(code);
        if (known.isPresent()) {
            return known.get();
        }
        JsonNode log;
        try {
            log = pool.call(Scope.any(), "/torn/attacklog", Map.of("log", code));
        } catch (Exception e) {
            return new Outcome(false, "Torn couldn't find that attack log (" + e.getMessage() + ").");
        }
        long started = earliestTimestamp(log);
        Long attackerId = firstId(log, "attacker");
        if (started == Long.MAX_VALUE || attackerId == null) {
            return new Outcome(false, "Torn's attack log didn't say when the attack was or who made it"
                    + " (a stealthed attack hides the attacker).");
        }
        Merc merc = mercs.findByTorn(attackerId).orElse(null);
        if (merc == null || !merc.active()) {
            return new Outcome(false, "The attacker [" + attackerId + "] isn't an active merc, so the hit can't count.");
        }
        if (merc.factionId() == null || factions.findActive().stream()
                .noneMatch(f -> f.tornFactionId() == merc.factionId())) {
            return new Outcome(false, merc.name() + " isn't in a Family X faction the bot reads attacks for.");
        }
        try {
            poller.lookBack(merc.factionId(), started - 60, started + WINDOW_AFTER_S);
        } catch (Exception e) {
            return new Outcome(false, "Couldn't read " + merc.name() + "'s faction attack log: " + e.getMessage());
        }
        return recorded(code).orElse(new Outcome(false, "Torn's faction log has nothing the bot can count for that attack."
                + " The target isn't on a live contract, it wasn't a hospitalisation or mug, or Torn doesn't"
                + " show it in the faction log yet (try again in a few minutes)."));
    }

    /** What the bot made of this attack, if it has it. */
    private Optional<Outcome> recorded(String code) {
        return jdbc.sql("""
                        SELECT h.accepted, h.reject_reason, h.billed_amount, t.name AS tier, c.ref,
                               coalesce(ct.target_name, 'Player ' || ct.target_torn_id) AS target
                        FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        JOIN contract c ON c.id = ct.contract_id
                        LEFT JOIN tier t ON t.id = h.billed_tier_id
                        WHERE h.attack_code = ?""")
                .param(code)
                .query((rs, n) -> rs.getBoolean("accepted")
                        ? new Outcome(true, "✅ " + rs.getString("ref") + " · " + rs.getString("target") + " · counted at "
                                + rs.getString("tier") + " · $" + String.format("%,d", rs.getLong("billed_amount")))
                        : new Outcome(true, "✖️ " + rs.getString("ref") + " · " + rs.getString("target")
                                + " · rejected: " + rs.getString("reject_reason")
                                + ". Use \"Accept a rejected hit\" to count it anyway."))
                .optional();
    }

    /** The earliest "timestamp" anywhere in the log (epoch seconds), or Long.MAX_VALUE. */
    static long earliestTimestamp(JsonNode node) {
        long min = Long.MAX_VALUE;
        if (node == null) {
            return min;
        }
        if (node.isObject()) {
            JsonNode ts = node.get("timestamp");
            if (ts != null && ts.canConvertToLong() && ts.asLong() > 0) {
                min = ts.asLong();
            }
        }
        for (JsonNode child : node) {
            min = Math.min(min, earliestTimestamp(child));
        }
        return min;
    }

    /** The first non-null {@code <field>.id} anywhere in the log. */
    static Long firstId(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        if (node.isObject()) {
            JsonNode f = node.get(field);
            if (f != null && f.isObject() && f.path("id").canConvertToLong() && f.path("id").asLong() > 0) {
                return f.path("id").asLong();
            }
        }
        for (JsonNode child : node) {
            Long id = firstId(child, field);
            if (id != null) {
                return id;
            }
        }
        return null;
    }
}
