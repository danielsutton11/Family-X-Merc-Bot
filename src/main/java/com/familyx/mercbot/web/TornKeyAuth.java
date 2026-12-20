package com.familyx.mercbot.web;

import com.familyx.mercbot.torn.TornApiException;
import com.familyx.mercbot.torn.TornClient;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who is calling the war panel API: the player whose Torn API key came with the request. Torn is
 * asked once per key every 10 minutes; the key itself is never stored, only a hash of it in memory.
 */
@Component
public class TornKeyAuth {

    static final Duration GOOD_FOR = Duration.ofMinutes(10);
    static final Duration BAD_FOR = Duration.ofMinutes(1);

    public record TornUser(long tornId, String name, Integer level, Long factionId) { }

    /** Why a key wasn't accepted, as the script shows it. */
    public static class Refused extends Exception {
        private final int status;

        public Refused(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private record Cached(TornUser user, Instant at) { }
    private record Bad(String reason, Instant at) { }

    private final TornClient torn;
    private final Map<String, Cached> good = new ConcurrentHashMap<>();
    private final Map<String, Bad> bad = new ConcurrentHashMap<>();

    public TornKeyAuth(TornClient torn) {
        this.torn = torn;
    }

    public TornUser check(String key) throws Refused {
        if (key == null || !key.matches("[A-Za-z0-9]{16}")) {
            throw new Refused(401, "Add your Torn API key in the panel's settings.");
        }
        String id = hash(key);
        Instant now = Instant.now();
        Cached hit = good.get(id);
        if (hit != null && hit.at().isAfter(now.minus(GOOD_FOR))) {
            return hit.user();
        }
        Bad no = bad.get(id);
        if (no != null && no.at().isAfter(now.minus(BAD_FOR))) {
            throw new Refused(401, no.reason());
        }
        try {
            JsonNode p = torn.get("/user/profile", Map.of(), key).path("profile");
            long tornId = p.path("id").asLong(0);
            if (tornId == 0) {
                throw new TornApiException(-1, "no player in the answer");
            }
            JsonNode f = p.path("faction_id");
            Long factionId = f.isNull() || f.isMissingNode() || f.asLong() == 0 ? null : f.asLong();
            TornUser user = new TornUser(tornId, p.path("name").asText("Player " + tornId),
                    p.path("level").isMissingNode() ? null : p.path("level").asInt(), factionId);
            good.values().removeIf(x -> x.at().isBefore(now.minus(GOOD_FOR)));
            good.put(id, new Cached(user, now));
            return user;
        } catch (TornApiException e) {
            if (e.keyIsDead() || e.code() == TornApiException.INCORRECT_KEY || e.code() == TornApiException.ACCESS_TOO_LOW) {
                String reason = "Torn didn't accept that API key (" + e.getMessage() + ").";
                bad.values().removeIf(x -> x.at().isBefore(now.minus(BAD_FOR)));
                bad.put(id, new Bad(reason, now));
                throw new Refused(401, reason);
            }
            throw new Refused(503, "Torn didn't answer just now. Trying again shortly.");
        }
    }

    static String hash(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
