package com.familyx.mercbot.web;

import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.Choices.Posture;
import com.familyx.mercbot.request.Choices.Status;
import com.familyx.mercbot.request.Choices.TargetMode;
import com.familyx.mercbot.request.Conditions;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.request.RequestService;
import com.familyx.mercbot.request.RequestService.AcceptResult;
import com.familyx.mercbot.request.RequestService.Quote;
import com.familyx.mercbot.request.RequestService.QuoteResult;
import com.familyx.mercbot.request.Scenarios;
import com.familyx.mercbot.tier.TierRepository.Tier;
import com.familyx.mercbot.web.TornKeyAuth.TornUser;
import com.familyx.mercbot.web.WarPanelService.WebError;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * New contract from the war page: Protect Faction and Attack Faction, the same steps as the
 * Discord request panel (RequestHandler) on the same draft, defaults, quote and accept, laid out
 * as one form. The draft is kept per player for 15 minutes, like a Discord draft.
 */
@Service
public class WarPanelRequests {

    static final Duration KEEP = Duration.ofMinutes(15);
    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneOffset.UTC);

    private record Held(Draft draft, Quote quote, Instant at) { }

    private final RequestService service;
    private final WarPanelService panel;
    private final Map<Long, Held> drafts = new ConcurrentHashMap<>();

    public WarPanelRequests(RequestService service, WarPanelService panel) {
        this.service = service;
        this.panel = panel;
    }

    /** What the New contract form can offer before anything is picked: protect (if in a faction), and the war enemy. */
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.BotSettings settings;

    public Map<String, Object> options(TornUser u) throws Exception {
        Draft d = panel.draft(u);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("inFaction", d.requesterFactionId != null);
        out.put("factionName", d.requesterFactionName);
        var war = service.myWar(d);
        out.put("enemyId", war.map(Scenarios.War::opponentId).orElse(null));
        out.put("enemyName", war.map(w -> w.opponentName() == null ? "Faction " + w.opponentId() : w.opponentName()).orElse(null));
        return out;
    }

    /** Step 1: Protect Faction, or Attack Faction with the faction typed (war enemy filled in), then step 2's defaults and the times box's defaults. */
    public Map<String, Object> start(TornUser u, String kind, String faction) throws Exception {
        Draft d = panel.draft(u);
        d.outsiderTest = WarPanelService.outsider();
        if ("protect".equals(kind)) {
            if (d.requesterFactionId == null) {
                throw new WebError(422, "You're not in a faction.");
            }
            d.forTarget = Choices.ForTarget.MY_FACTION_MINE;
            d.factionRequest = true;
            String error = service.loadFaction(d, d.requesterFactionId);
            if (error != null) {
                throw new WebError(422, error);
            }
            service.applyStep1Defaults(d);
        } else if ("attack".equals(kind)) {
            d.forTarget = Choices.ForTarget.PERSONAL_FACTION;
            d.factionRequest = false;
            String error = service.resolveFaction(d, faction);
            if (error != null) {
                throw new WebError(422, error);
            }
            service.defaultBillTo(d);
            service.applyStep1Defaults(d);
        } else if ("players".equals(kind)) {
            // Attack Player from a profile page: that player (the Discord flow's Attack Player/s).
            d.forTarget = Choices.ForTarget.PERSONAL_PLAYERS;
            d.factionRequest = false;
            String error = service.loadPlayers(d, faction);
            if (error != null) {
                throw new WebError(422, error);
            }
            service.defaultBillTo(d);
            service.applyStep1Defaults(d);
        } else {
            throw new WebError(400, "Pick Protect Faction, Attack Faction or Attack Player.");
        }
        // Next: times, filled in with the defaults (the Discord flow's times box, accepted as shown).
        Scenarios.Defaults preview = service.previewDefaults(d);
        d.startInput = preview.start() == null || !preview.start().isAfter(Instant.now()) ? null : preview.start();
        d.endInput = preview.end();
        d.timesGiven = true;
        d.start = d.startInput != null ? d.startInput : Instant.now();
        d.end = d.endInput;
        return keepAndShow(u, d, null);
    }

    /** Any change on the form, as the Discord screens apply it, then a fresh quote. */
    public Map<String, Object> update(TornUser u, JsonNode b) {
        Draft d = held(u).draft();
        if (b.has("test")) { // a test contract (scope doc 11.1): testers only
            d.test = b.get("test").asBoolean() && settings.isTester(d.requesterDiscordId);
        }
        if (b.hasNonNull("targetMode")) {
            TargetMode m;
            try {
                m = TargetMode.valueOf(b.get("targetMode").asText());
            } catch (IllegalArgumentException e) {
                throw new WebError(400, "Pick who to target.");
            }
            if (!modes(d).contains(m)) {
                throw new WebError(422, "That option isn't available for this request.");
            }
            d.setTargetMode(m);
        }
        if (b.has("picked")) {
            Set<Long> members = new java.util.HashSet<>();
            d.factionMembers.forEach(p -> members.add(p.id()));
            d.picked.clear();
            b.get("picked").forEach(n -> {
                if (members.contains(n.asLong())) {
                    d.picked.add(n.asLong());
                }
            });
        }
        if (b.has("start") || b.has("end")) {
            String error = readTimes(d, b.path("start").asText(""), b.path("end").asText(""));
            if (error != null) {
                throw new WebError(422, error);
            }
            d.start = d.startInput != null ? d.startInput : Instant.now();
            d.end = d.endInput;
        }
        if (b.hasNonNull("mode") && d.forTarget.kind == Choices.Kind.PLAYERS) {
            Mode m = Mode.valueOf(b.get("mode").asText());
            if (m != d.mode) {
                d.mode = m;
                d.chosenInStep1.add("mode");
                d.quotedAt = null;
                if (m == Mode.DURATION) { // the times box's defaults, as on a new form
                    Scenarios.Defaults preview = service.previewDefaults(d);
                    d.startInput = preview.start() == null || !preview.start().isAfter(Instant.now()) ? null : preview.start();
                    d.endInput = preview.end();
                    d.timesGiven = true;
                    d.start = d.startInput != null ? d.startInput : Instant.now();
                    d.end = d.endInput;
                }
            }
        }
        if (b.hasNonNull("hits")) {
            int hits = b.get("hits").asInt(0);
            if (hits < 1 || hits > 100) {
                throw new WebError(422, "Hits should be a number from 1 to 100.");
            }
            d.hits = hits;
            d.hitsInput = hits;
        }
        if (b.hasNonNull("tierId")) {
            d.tierId = b.get("tierId").asInt();
            d.chosenInStep1.add("tier");
        }
        if (b.hasNonNull("attack") && service.fixedAttack(d) == null) {
            d.attack = Attack.valueOf(b.get("attack").asText());
            d.chosenInStep1.add("attack");
            d.conditions = null; // early discharge depends on the attack type: back to the defaults
            d.quotedAt = null;
        }
        if (b.hasNonNull("posture")) {
            d.posture = Posture.valueOf(b.get("posture").asText());
            d.conditions = null;
            d.scenario = null;
            d.quotedAt = null;
        }
        if (b.hasNonNull("conditions")) {
            JsonNode k = b.get("conditions");
            Status s = Status.valueOf(k.path("status").asText("ANY"));
            int minutes = k.path("awayMinutes").asInt(Conditions.DEFAULT_AWAY_MINUTES);
            if (s == Status.AWAY && (minutes < 1 || minutes > 1440)) {
                throw new WebError(422, "Enter a whole number of minutes from 1 to 1440.");
            }
            Conditions base = d.conditions != null ? d.conditions
                    : new Conditions(Status.ANY, Conditions.DEFAULT_AWAY_MINUTES, true, d.attack == Attack.HOSPITALIZE, false);
            Conditions c = base.withStatus(s, s == Status.AWAY ? minutes : Conditions.DEFAULT_AWAY_MINUTES)
                    .withRevivable(k.path("revivable").asBoolean(base.allowRevivable()))
                    .withOverseas(k.path("abroad").asBoolean(base.allowOverseas()));
            if (d.attack == Attack.HOSPITALIZE && k.has("early")) {
                c = c.withEarlyDischarge(k.path("early").asBoolean());
            }
            d.conditions = c;
        }
        if (b.path("confirmedNoWar").asBoolean(false)) {
            d.confirmedNoWar = true;
        }
        return keepAndShow(u, d, null);
    }

    /** Accept, with the quote last shown. */
    public Map<String, Object> accept(TornUser u) {
        Held h = held(u);
        if (h.quote() == null) {
            return keepAndShow(u, h.draft(), null);
        }
        AcceptResult result = service.accept(h.draft(), h.quote(), h.draft().requesterDiscordId);
        return switch (result) {
            case AcceptResult.Expired e -> {
                h.draft().quotedAt = null;
                yield keepAndShow(u, h.draft(), "⏱️ That quote expired, so here's a fresh one.");
            }
            case AcceptResult.Denied den -> throw new WebError(422, den.reason());
            case AcceptResult.Placed p -> {
                drafts.remove(u.tornId());
                Contract c = p.contract();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("placed", true);
                out.put("id", c.id());
                out.put("ref", c.ref());
                out.put("message", p.live() ? "✅ " + c.ref() + " is live. Its control panel and updates are in its thread in Discord."
                        : "⏳ " + c.ref() + " is waiting for a Merc Manager. You'll be told in its thread as soon as it's "
                        + "approved or rejected. The price is fixed at what you accepted.");
                yield out;
            }
        };
    }

    public void cancel(TornUser u) {
        drafts.remove(u.tornId());
    }

    // ------------------------------------------------------------------ helpers

    private Held held(TornUser u) {
        Held h = drafts.get(u.tornId());
        if (h == null || h.at().isBefore(Instant.now().minus(KEEP))) {
            drafts.remove(u.tornId());
            throw new WebError(410, "This request has expired. Start again.");
        }
        return h;
    }

    private Map<String, Object> keepAndShow(TornUser u, Draft d, String notice) {
        Instant now = Instant.now();
        drafts.values().removeIf(x -> x.at().isBefore(now.minus(KEEP)));
        QuoteResult result = service.quote(d);
        Quote q = result instanceof QuoteResult.Ready r ? r.quote() : null;
        drafts.put(u.tornId(), new Held(d, q, now));
        return state(d, result, notice);
    }

    /** What a tier means, shown under the tier box in the script. */
    static String about(Tier t) {
        if (t.requiresStricken()) return "Max hospitalisation time (Silver + Stricken)";
        if (t.perkOrStricken()) return "Standard (hosp merits and faction perk or Stricken)";
        if (t.requiresMerits()) return "Standard (hosp merits and faction perk)";
        return "Basic hospitalisation";
    }

    /** The target-mode options: the war one only for Protect Faction with a war to come (as Discord). */
    static List<TargetMode> modes(Draft d) {
        return d.warSwitchAt != null ? List.of(TargetMode.WAR_SWITCH, TargetMode.ALL, TargetMode.PICKED)
                : List.of(TargetMode.ALL, TargetMode.PICKED);
    }

    private Map<String, Object> state(Draft d, QuoteResult result, String notice) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notice", notice);
        out.put("tester", settings.isTester(d.requesterDiscordId));
        out.put("test", d.test);
        out.put("kind", d.forTarget.kind == Choices.Kind.OWN_FACTION ? "protect"
                : d.forTarget.kind == Choices.Kind.PLAYERS ? "players" : "attack");
        List<Map<String, Object>> players = new ArrayList<>();
        (d.players == null ? List.<com.familyx.mercbot.request.TornLookups.Player>of() : d.players)
                .forEach(p -> players.add(Map.of("id", p.id(), "name", p.name() == null ? "Player " + p.id() : p.name(),
                        "level", p.level())));
        out.put("players", players);
        out.put("modeChoice", d.forTarget.kind == Choices.Kind.PLAYERS); // hits or a time window, as Discord asks
        out.put("factionId", d.factionId);
        out.put("factionName", d.factionName);
        List<Map<String, Object>> members = new ArrayList<>();
        d.factionMembers.forEach(p -> members.add(Map.of("id", p.id(), "name", p.name(), "level", p.level())));
        out.put("members", members);
        out.put("modes", modes(d).stream().map(Enum::name).toList());
        if (!modes(d).contains(d.targetMode)) {
            d.setTargetMode(TargetMode.ALL);
        }
        out.put("targetMode", d.targetMode.name());
        out.put("warStart", d.warSwitchAt == null ? null : SHOW.format(d.warSwitchAt) + " TCT");
        out.put("picked", new ArrayList<>(d.picked));
        out.put("mode", d.mode == null ? null : d.mode.name());
        out.put("start", d.start == null || !d.start.isAfter(Instant.now()) ? "now" : INPUT.format(d.start.atOffset(ZoneOffset.UTC)));
        out.put("end", d.end == null ? "" : INPUT.format(d.end.atOffset(ZoneOffset.UTC)));
        out.put("hits", d.hits);
        out.put("tierId", d.tierId);
        List<Map<String, Object>> tiers = new ArrayList<>();
        for (Tier t : service.offeredTiers()) {
            tiers.add(Map.of("id", t.id(), "name", t.name(), "perHit", t.pricePerHit(), "who", Panels.tierWhoShort(t),
                    "icon", Panels.tierIcon(t), "colour", WarPanelService.colour(t.colour()),
                    "about", about(t)));
        }
        out.put("tiers", tiers);
        out.put("attack", d.attack == null ? null : d.attack.name());
        out.put("attackChoice", d.attack != null && service.fixedAttack(d) == null);
        out.put("postureChoice", d.scenario == Scenarios.Scenario.G);
        out.put("posture", (d.posture == null ? Posture.DEFENSIVE : d.posture).name());
        Conditions c = d.conditions;
        if (c == null) {
            out.put("conditions", null);
        } else {
            Map<String, Object> k = new LinkedHashMap<>();
            k.put("status", c.status().name());
            k.put("awayMinutes", c.awayMinutes());
            k.put("revivable", c.allowRevivable());
            k.put("early", d.attack == Attack.HOSPITALIZE ? c.allowEarlyDischarge() : null);
            k.put("abroad", c.allowOverseas());
            out.put("conditions", k);
        }
        out.put("hospitalize", d.attack == Attack.HOSPITALIZE);
        switch (result) {
            case QuoteResult.Denied den -> out.put("denied", den.reason());
            case QuoteResult.ConfirmNoWar w -> out.put("confirmNoWar", w.factionName() + " has no war scheduled or active. "
                    + "Are you sure? The contract will use war defaults, starting now.");
            case QuoteResult.Ready r -> {
                Quote q = r.quote();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("tier", q.tier().name());
                m.put("tierColour", WarPanelService.colour(q.tier().colour()));
                m.put("attack", d.attack.label);
                m.put("unitPrice", q.unitPrice());
                m.put("discountPct", q.discountPct().signum() > 0 ? q.discountPct().stripTrailingZeros().toPlainString() : null);
                m.put("discountLabel", q.discountLabel());
                m.put("perHit", q.perHit());
                m.put("silverPerHit", q.silverPerHit());
                m.put("targetCount", q.targetCount());
                m.put("total", q.total());
                m.put("expires", SHOW.format(q.expiresAt()) + " TCT");
                m.put("needsConditions", d.conditions == null);
                out.put("quote", m);
            }
        }
        return out;
    }

    /** As the times box reads them: blank or "now" start is now; blank or "none" end is no end. */
    static String readTimes(Draft d, String start, String end) {
        start = start == null ? "" : start.trim();
        end = end == null ? "" : end.trim();
        try {
            d.startInput = start.isBlank() || "now".equalsIgnoreCase(start) ? null
                    : LocalDateTime.parse(start, INPUT).toInstant(ZoneOffset.UTC);
            d.endInput = end.isBlank() || "none".equalsIgnoreCase(end) ? null
                    : LocalDateTime.parse(end, INPUT).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            return "Times should look like 12/12/2026 18:00 (TCT).";
        }
        d.timesGiven = true;
        Instant effectiveStart = d.startInput == null ? Instant.now() : d.startInput;
        if (d.endInput != null && !d.endInput.isAfter(effectiveStart)) {
            return "The end has to be after the start.";
        }
        return null;
    }
}
