package com.familyx.mercbot.e2e;

import com.familyx.mercbot.torn.TornApiException;
import com.familyx.mercbot.torn.TornClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A pretend Torn: players, factions, attack logs and faction news held in memory and served in
 * the Torn API v2 shapes the bot reads. Keys are "fake-&lt;ownerTornId&gt;-&lt;factionId&gt;", so the
 * faction-scoped calls (attacks, news) know whose log to return.
 */
public class FakeTorn extends TornClient {

    private final ObjectMapper json;
    private final Map<Long, ObjectNode> players = new ConcurrentHashMap<>();
    private final Map<Long, String> factions = new ConcurrentHashMap<>();
    private final Map<Long, Long> discordLinks = new ConcurrentHashMap<>();
    private final Map<Long, List<ObjectNode>> attacks = new ConcurrentHashMap<>();
    private final Map<Long, List<ObjectNode>> news = new ConcurrentHashMap<>();
    private final Map<Long, ObjectNode> upgrades = new ConcurrentHashMap<>();
    private final Map<Long, long[]> rankedWars = new ConcurrentHashMap<>();

    /** A ranked war for this faction against {@code opponent}, starting at {@code start} (past = running, future = scheduled). */
    public void rankedWar(long faction, long opponent, Instant start) {
        rankedWars.put(faction, new long[]{start.getEpochSecond(), opponent});
    }

    /** A faction's /faction/upgrades: Hospitalization X (id 40, level 10) in the peace and/or war branch. */
    public void upgrades(long faction, String state, boolean hospXInPeace, boolean hospXInWar) {
        ObjectNode out = json.createObjectNode();
        ObjectNode u = out.putObject("upgrades");
        u.putObject("core").putArray("upgrades");
        for (String branch : List.of("peace", "war")) {
            boolean has = branch.equals("peace") ? hospXInPeace : hospXInWar;
            ObjectNode b = u.putArray(branch).addObject().put("name", "Suppression").put("order", 1).put("multiplier", 1);
            if (has) {
                b.putArray("upgrades").addObject().put("id", 40).put("name", "Hospitalization").put("level", 10);
            } else {
                b.putArray("upgrades");
            }
        }
        out.put("state", state);
        upgrades.put(faction, out);
    }
    /** A faction's /faction/upgrades with the Hospitalization upgrade (id 40) at this level, in peace. */
    public void hospLevel(long faction, int level) {
        ObjectNode out = json.createObjectNode();
        ObjectNode u = out.putObject("upgrades");
        u.putObject("core").putArray("upgrades");
        u.putArray("peace").addObject().put("name", "Suppression").put("order", 1).put("multiplier", 1)
                .putArray("upgrades").addObject().put("id", 40).put("name", "Hospitalization").put("level", level);
        u.putArray("war");
        out.put("state", "peace");
        upgrades.put(faction, out);
    }
    private final Map<Long, Boolean> stricken = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong(500_000);
    /** Paths that fail as if Torn were down, e.g. "/faction/attacks". */
    public final java.util.Set<String> failing = Collections.synchronizedSet(new java.util.HashSet<>());
    /** Factions whose own logs and news can't be read (as if their leader keys had no faction access). */
    public final java.util.Set<Long> failingFactions = Collections.synchronizedSet(new java.util.HashSet<>());
    /** Real-looking (16-character) keys and whose they are, for sign-up. */
    public final Map<String, Long> keyOwners = new ConcurrentHashMap<>();
    public final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    /** Torn error codes returned for any call made with this player's keys (e.g. 10: owner in jail). */
    public final Map<Long, Integer> ownerErrors = new ConcurrentHashMap<>();

    public FakeTorn(ObjectMapper json) {
        super(json);
        this.json = json;
    }

    /** Every player's Hospitalisation merit level (10 unless a test lowers it). */
    public volatile int hospMerits = 10;

    public void reset() {
        hospMerits = 10;
        players.clear();
        rankedWars.clear();
        upgrades.clear();
        factions.clear();
        discordLinks.clear();
        attacks.clear();
        news.clear();
        stricken.clear();
        failing.clear();
        failingFactions.clear();
        ownerErrors.clear();
        keyOwners.clear();
        calls.clear();
    }

    public static String key(long ownerTornId, Long factionId) {
        return "fake-" + ownerTornId + "-" + (factionId == null ? 0 : factionId);
    }

    // ------------------------------------------------------------------ the world

    public FakeTorn faction(long id, String name) {
        factions.put(id, name);
        return this;
    }

    /** A player, okay and online, optionally in a faction and linked to a Discord account. */
    public FakeTorn player(long id, String name, Long factionId, Long discordId) {
        ObjectNode p = json.createObjectNode();
        p.put("id", id).put("name", name).put("level", 50).put("revivable", false);
        if (factionId == null) {
            p.putNull("faction_id");
        } else {
            p.put("faction_id", factionId);
        }
        p.putObject("status").put("state", "Okay").put("until", 0).put("description", "Okay").putNull("details");
        p.putObject("last_action").put("status", "Online").put("timestamp", Instant.now().getEpochSecond());
        players.put(id, p);
        if (discordId != null) {
            discordLinks.put(discordId, id);
        }
        return this;
    }

    public FakeTorn status(long id, String state, Instant until, String details) {
        ObjectNode s = (ObjectNode) players.get(id).get("status");
        s.put("state", state).put("until", until == null ? 0 : until.getEpochSecond());
        if (details == null) {
            s.putNull("details");
        } else {
            s.put("details", details);
        }
        return this;
    }

    public FakeTorn revivable(long id, boolean on) {
        players.get(id).put("revivable", on);
        return this;
    }

    public FakeTorn lastAction(long id, String status) {
        ((ObjectNode) players.get(id).get("last_action")).put("status", status);
        return this;
    }

    public FakeTorn lastAction(long id, String status, java.time.Instant at) {
        ((ObjectNode) players.get(id).get("last_action")).put("status", status).put("timestamp", at.getEpochSecond());
        return this;
    }

    public FakeTorn strickenEquipped(long tornId, boolean on) {
        stricken.put(tornId, on);
        return this;
    }

    /**
     * An attack in {@code logFaction}'s attack log. Returns its id. {@code result} is
     * Hospitalized, Mugged, Attacked, Lost, Assist and so on.
     */
    public long attack(long logFaction, long attacker, long defender, String result, Instant started, Instant ended,
                       boolean withStricken, String code) {
        long id = ids.incrementAndGet();
        ObjectNode a = json.createObjectNode();
        a.put("id", id).put("code", code == null ? "code" + id : code).put("started", started.getEpochSecond())
                .put("ended", ended == null ? 0 : ended.getEpochSecond()).put("result", result);
        ObjectNode att = a.putObject("attacker");
        att.put("id", attacker).put("name", name(attacker));
        Long af = factionOf(attacker);
        att.putObject("faction").put("id", af == null ? 0 : af);
        if (af == null) {
            ((ObjectNode) att.get("faction")).putNull("id");
        }
        a.putObject("defender").put("id", defender).put("name", name(defender));
        ArrayNode effects = a.putArray("finishing_hit_effects");
        if (withStricken) {
            effects.addObject().put("name", "stricken").put("value", 10);
        }
        attacks.computeIfAbsent(logFaction, k -> Collections.synchronizedList(new ArrayList<>())).add(a);
        return id;
    }

    /** "actor increased account's money balance by $amount" in a faction's news. Returns the news id. */
    public String deposit(long newsFaction, long actorId, long accountId, long amount) {
        return deposit(newsFaction, actorId, accountId, amount, Instant.now());
    }

    /** The same, at a given time (for filling a faction's news with a backlog). */
    public String deposit(long newsFaction, long actorId, long accountId, long amount, Instant at) {
        String id = "N" + ids.incrementAndGet();
        ObjectNode n = json.createObjectNode();
        n.put("id", id).put("timestamp", at.getEpochSecond());
        n.put("text", "<a href = \"http://www.torn.com/profiles.php?XID=" + actorId + "\">" + name(actorId) + "</a>"
                + " increased <a href = \"http://www.torn.com/profiles.php?XID=" + accountId + "\">" + name(accountId)
                + "</a>'s money balance by $" + String.format("%,d", amount) + " from $0 to $"
                + String.format("%,d", amount));
        news.computeIfAbsent(newsFaction, k -> Collections.synchronizedList(new ArrayList<>())).add(0, n);
        return id;
    }

    public String name(long id) {
        ObjectNode p = players.get(id);
        return p == null ? "Player" + id : p.path("name").asText();
    }

    private Long factionOf(long id) {
        ObjectNode p = players.get(id);
        return p == null || p.path("faction_id").isNull() ? null : p.path("faction_id").asLong();
    }

    // ------------------------------------------------------------------ the API

    @Override
    public JsonNode get(String path, Map<String, String> params, String apiKey) throws TornApiException {
        calls.add(path);
        if (failing.contains(path) || failing.contains("*")) {
            throw new TornApiException(9, "API disabled (fake)");
        }
        Integer ownerError = ownerErrors.get(keyOwner(apiKey));
        if (ownerError != null) {
            throw new TornApiException(ownerError, "Error " + ownerError + " (fake)");
        }
        long keyFaction = keyFaction(apiKey);
        if ((path.equals("/faction/attacks") || path.equals("/faction/news")) && failingFactions.contains(keyFaction)) {
            throw new TornApiException(16, "Access level of this key is not high enough (fake)");
        }
        String[] p = path.split("/");
        try {
            if (path.equals("/user/discord") || path.equals("/user/profile")) {
                long owner = keyOwners.getOrDefault(apiKey, keyOwner(apiKey));
                ObjectNode pl = players.get(owner);
                if (pl == null) {
                    throw new TornApiException(2, "Incorrect key (fake)");
                }
                ObjectNode out = json.createObjectNode();
                if (path.equals("/user/profile")) {
                    out.set("profile", pl.deepCopy());
                } else {
                    String discord = discordLinks.entrySet().stream().filter(e -> e.getValue() == owner)
                            .map(e -> e.getKey().toString()).findFirst().orElse("");
                    out.putObject("discord").put("discord_id", discord).put("player_id", owner);
                }
                return out;
            }
            if (path.matches("/user/\\d+/discord")) {
                long asked = Long.parseLong(p[2]);
                // Asked by Torn ID: answer with the linked Discord account
                java.util.Optional<Long> byTorn = discordLinks.entrySet().stream().filter(e -> e.getValue() == asked)
                        .map(java.util.Map.Entry::getKey).findFirst();
                if (!discordLinks.containsKey(asked) && byTorn.isPresent()) {
                    ObjectNode out = json.createObjectNode();
                    out.putObject("discord").put("player_id", asked).put("discord_id", byTorn.get().toString());
                    return out;
                }
                Long torn = discordLinks.get(asked);
                if (torn == null) {
                    throw new TornApiException(6, "Incorrect ID (fake: not linked)");
                }
                ObjectNode out = json.createObjectNode();
                out.putObject("discord").put("player_id", torn).put("discord_id", p[2]);
                return out;
            }
            if (path.matches("/user/\\d+/profile")) {
                ObjectNode pl = players.get(Long.parseLong(p[2]));
                if (pl == null) {
                    throw new TornApiException(6, "Incorrect ID (fake)");
                }
                ObjectNode out = json.createObjectNode();
                out.set("profile", pl.deepCopy());
                return out;
            }
            if (path.equals("/user/equipment")) {
                long owner = keyOwner(apiKey);
                ObjectNode out = json.createObjectNode();
                ArrayNode eq = out.putArray("equipment");
                if (stricken.getOrDefault(owner, false)) {
                    eq.addObject().put("name", "Example Gun").put("slot", 1).putArray("bonuses").addObject().put("title", "Stricken")
                            .put("value", 10);
                }
                return out;
            }
            if (path.matches("/faction/\\d+/basic")) {
                ObjectNode out = json.createObjectNode();
                out.putObject("basic").put("id", Long.parseLong(p[2])).put("name",
                        factions.getOrDefault(Long.parseLong(p[2]), "Faction " + p[2]));
                return out;
            }
            if (path.matches("/faction/\\d+/members")) {
                long f = Long.parseLong(p[2]);
                ObjectNode out = json.createObjectNode();
                ArrayNode arr = out.putArray("members");
                players.values().stream().filter(pl -> pl.path("faction_id").asLong(-1) == f).forEach(pl -> {
                    ObjectNode m = arr.addObject();
                    m.put("id", pl.path("id").asLong()).put("name", pl.path("name").asText())
                            .put("level", pl.path("level").asInt()).put("is_revivable", pl.path("revivable").asBoolean());
                    m.set("status", pl.get("status").deepCopy());
                    m.set("last_action", pl.get("last_action").deepCopy());
                });
                return out;
            }
            if (path.matches("/faction/\\d+/wars")) {
                ObjectNode out = json.createObjectNode();
                long faction = Long.parseLong(path.replaceAll("\\D", ""));
                long[] war = rankedWars.get(faction);
                if (war == null) {
                    out.putObject("wars").putNull("ranked");
                } else {
                    ObjectNode ranked = out.putObject("wars").putObject("ranked");
                    ranked.put("start", war[0]).put("end", 0);
                    ranked.putArray("factions").addObject().put("id", faction).put("name", "Them");
                    ranked.withArray("factions").addObject().put("id", war[1]).put("name", "Enemy");
                }
                return out;
            }
            if (path.equals("/torn/attacklog")) {
                String code = params.get("log");
                ObjectNode found = null;
                synchronized (attacks) {
                    for (List<ObjectNode> l : attacks.values()) {
                        for (ObjectNode a : l) {
                            if (a.path("code").asText().equals(code)) {
                                found = a;
                            }
                        }
                    }
                }
                if (found == null) {
                    throw new TornApiException(6, "Incorrect ID-entity relation (fake)");
                }
                ObjectNode out = json.createObjectNode();
                ArrayNode lines = out.putObject("attacklog").putArray("log");
                long t = found.path("started").asLong();
                for (String text : List.of("initiated an attack", "hit", found.path("result").asText())) {
                    ObjectNode line = lines.addObject().put("text", text).put("timestamp", t);
                    line.set("attacker", found.get("attacker").deepCopy());
                    line.putObject("defender").put("id", found.path("defender").path("id").asLong());
                    t += 4;
                }
                return out;
            }
            if (path.equals("/faction/attacks")) {
                long from = Long.parseLong(params.getOrDefault("from", "0"));
                int limit = Integer.parseInt(params.getOrDefault("limit", "100"));
                ObjectNode out = json.createObjectNode();
                ArrayNode arr = out.putArray("attacks");
                List<ObjectNode> log;
                synchronized (attacks) {
                    log = new ArrayList<>(attacks.getOrDefault(keyFaction, List.of()));
                }
                // Like Torn: attacks strictly after "from", by start time, or by attack id with sortby=id.
                String field = "id".equals(params.get("sortby")) ? "id" : "started";
                log.stream().filter(a -> a.path(field).asLong() > from)
                        .sorted(java.util.Comparator.comparingLong(a -> a.path(field).asLong()))
                        .limit(Math.min(100, limit)).forEach(arr::add);
                return out;
            }
            if (path.equals("/faction/upgrades")) {
                ObjectNode u = upgrades.get(keyFaction);
                return u == null ? json.createObjectNode() : u.deepCopy();
            }
            if (path.equals("/faction/news")) {
                ObjectNode out = json.createObjectNode();
                ArrayNode arr = out.putArray("news");
                // Like Torn: entries after "from" and up to and including "to", sorted by time, 100 a page at most.
                long from = Long.parseLong(params.getOrDefault("from", "0"));
                long to = Long.parseLong(params.getOrDefault("to", Long.toString(Long.MAX_VALUE)));
                int limit = Math.min(100, Integer.parseInt(params.getOrDefault("limit", "100")));
                java.util.Comparator<ObjectNode> byTime = java.util.Comparator.comparingLong(n -> n.path("timestamp").asLong());
                List<ObjectNode> entries;
                synchronized (news) {
                    entries = new ArrayList<>(news.getOrDefault(keyFaction, List.of()));
                }
                entries.stream().filter(n -> n.path("timestamp").asLong() > from && n.path("timestamp").asLong() <= to)
                        .sorted("ASC".equalsIgnoreCase(params.get("sort")) ? byTime : byTime.reversed())
                        .limit(limit).forEach(arr::add);
                return out;
            }
            if (path.equals("/user/merits") || path.equals("/user")) {
                ObjectNode out = json.createObjectNode();
                out.putArray("merits").addObject().put("id", 8).put("name", "Hospitalisation").put("level", hospMerits);
                return out;
            }
            if (path.equals("/key/info")) {
                ObjectNode out = json.createObjectNode();
                out.putObject("info").putObject("access").put("level", 3).put("faction", true);
                return out;
            }
        } catch (NumberFormatException e) {
            throw new TornApiException(6, "Incorrect ID (fake)");
        }
        return json.createObjectNode();
    }

    private static long keyFaction(String key) {
        String[] k = key == null ? new String[0] : key.split("-");
        return k.length == 3 ? Long.parseLong(k[2]) : 0;
    }

    private static long keyOwner(String key) {
        String[] k = key == null ? new String[0] : key.split("-");
        return k.length == 3 ? Long.parseLong(k[1]) : 0;
    }

    public Map<Long, List<ObjectNode>> attackLogs() {
        return new LinkedHashMap<>(attacks);
    }
}
