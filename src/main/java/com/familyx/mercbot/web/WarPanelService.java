package com.familyx.mercbot.web;

import com.familyx.mercbot.config.BotProperties;
import com.familyx.mercbot.contract.ControlPanelService;
import com.familyx.mercbot.contract.DelegateRepository;
import com.familyx.mercbot.discord.handlers.ControlPanelHandler;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.request.Pricing;
import com.familyx.mercbot.request.RequestRepositories;
import com.familyx.mercbot.request.RequestService;
import com.familyx.mercbot.request.TornLookups;
import com.familyx.mercbot.web.TornKeyAuth.TornUser;
import com.fasterxml.jackson.databind.JsonNode;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The war panel userscript's side of the bot: which contracts a player controls for their
 * faction's war, the control panel as data, and the panel's actions (through the same handler the
 * Discord panel uses). Only the requester and their delegates can see or change a contract here.
 */
@Service
public class WarPanelService {

    /** A refusal the script shows as it is (HTTP status and message). */
    public static class WebError extends RuntimeException {
        final int status;

        public WebError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static final Set<String> FORMS = Set.of("conditions", "endtime", "start", "tier", "attack", "members", "override", "unoverride",
            "delegate", "simulate");

    private final ContractRepository contracts;
    private final DelegateRepository delegates;
    private final RequestRepositories requesters;
    private final ControlPanelService panels;
    private final ControlPanelHandler handler;
    private final RequestService requests;
    private final TornLookups lookups;
    private final BotProperties props;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<net.dv8tion.jda.api.JDA> jda;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.board.TargetRepository targetRepo;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.settings.BotSettings botSettings;

    public WarPanelService(ContractRepository contracts, DelegateRepository delegates, RequestRepositories requesters,
                           ControlPanelService panels, ControlPanelHandler handler, RequestService requests,
                           TornLookups lookups, BotProperties props) {
        this.contracts = contracts;
        this.delegates = delegates;
        this.requesters = requesters;
        this.panels = panels;
        this.handler = handler;
        this.requests = requests;
        this.lookups = lookups;
        this.props = props;
    }

    // ------------------------------------------------------------------ which contracts

    /**
     * The player's open faction contracts for their war: protecting their own faction, or against
     * the faction they're at war with (or about to be).
     */
    public List<Contract> warContracts(TornUser u) {
        if (u.factionId() == null) {
            return List.of();
        }
        Long opponent = lookups.war(u.factionId()).map(w -> w.opponentId()).orElse(null);
        return contracts.openControlledBy(u.tornId()).stream()
                .filter(c -> c.factionTarget() && c.targetFactionId() != null)
                .filter(c -> c.targetFactionId().equals(u.factionId()) || c.targetFactionId().equals(opponent))
                .toList();
    }

    public Map<String, Object> me(TornUser u) {
        return me(u, "war", null);
    }

    /** The page the script is on: its own list of contracts. */
    public enum Page { WAR, HOME, PLAYER, FACTION }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.faction.FamilyFactionRepository familyFactions;

    /**
     * The player's contracts for the page the script is on:
     * <ul>
     *   <li>war (their faction's home and ranked war pages): contracts on their faction or its war enemy, and their Hit Me;</li>
     *   <li>home (index.php): every contract they run or are a delegate on, of any type, and their Hit Me;</li>
     *   <li>player (a profile page): their player contracts that include that player;</li>
     *   <li>faction (a faction's page): the war list for their own, a Family X or the war enemy's faction;
     *       otherwise every non-war faction contract they run.</li>
     * </ul>
     */
    public Map<String, Object> me(TornUser u, String pageName, Long id) {
        Page page;
        try {
            page = Page.valueOf(pageName == null || pageName.isBlank() ? "WAR" : pageName.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new WebError(400, "Unknown page.");
        }
        Long enemy = u.factionId() == null ? null : lookups.war(u.factionId()).map(w -> w.opponentId()).orElse(null);
        if (page == Page.FACTION) {
            java.util.Set<Long> war = new java.util.HashSet<>();
            if (u.factionId() != null) {
                war.add(u.factionId());
            }
            if (enemy != null) {
                war.add(enemy);
            }
            if (!outsider()) { // outside Family X, Family X factions are just other factions
                familyFactions.findActive().forEach(f -> war.add(f.tornFactionId()));
            }
            if (id != null && war.contains(id)) {
                page = Page.WAR; // their own, a Family X or the war enemy's faction: the war panel
            }
        }
        List<Contract> mine = switch (page) {
            case WAR -> warContracts(u);
            case HOME -> contracts.openControlledBy(u.tornId());
            case PLAYER -> contracts.openControlledBy(u.tornId()).stream()
                    .filter(c -> !c.factionTarget() && id != null
                            && targetRepo.forContract(c.id()).stream().anyMatch(t -> t.tornId() == id))
                    .toList();
            case FACTION -> contracts.openControlledBy(u.tornId()).stream()
                    .filter(c -> c.factionTarget() && c.targetFactionId() != null
                            && !c.targetFactionId().equals(u.factionId()) && !c.targetFactionId().equals(enemy))
                    .toList();
        };
        List<Map<String, Object>> list = new ArrayList<>();
        java.util.Set<Long> war = new java.util.HashSet<>();
        warContracts(u).forEach(c -> war.add(c.id()));
        for (Contract c : mine) {
            // What kind of contract, for its icon: war (on their faction or its war enemy), player or faction.
            String type = war.contains(c.id()) ? "war" : c.factionTarget() ? "faction" : "player";
            list.add(Map.of("id", c.id(), "ref", c.ref(), "target", targetLabel(c), "type", type,
                    "defensive", c.factionTarget() && c.targetFactionId() != null && c.targetFactionId().equals(u.factionId())));
        }
        // Their own Hit Me, while it's open: shown and run from the panel like their other contracts.
        boolean ownProfile = page == Page.PLAYER && id != null && id == u.tornId();
        if (page == Page.HOME || ownProfile) { // a personal Hit Me isn't a war contract: home and their own profile only
            for (Contract c : contracts.recentFor(u.tornId(), 5)) {
                if (c.mercMe() && c.open() && c.requesterId() == u.tornId()) {
                    list.add(Map.of("id", c.id(), "ref", c.ref(), "target", "Hit Me", "type", "hitme", "defensive", false));
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("page", page.name().toLowerCase(java.util.Locale.ROOT));
        out.put("protected", protectedLabel(u, page, id)); // the panel shows a pill there instead of ＋ New
        out.put("tornId", u.tornId());
        out.put("name", u.name());
        out.put("contracts", list);
        // Contracts protecting their faction that they don't control: shown as active or paused, nothing more.
        java.util.Set<Long> controlled = new java.util.HashSet<>();
        warContracts(u).forEach(c -> controlled.add(c.id()));
        Instant now = Instant.now();
        List<Map<String, Object>> faction = new ArrayList<>();
        boolean tester = tester(u);
        for (Contract c : page == Page.WAR || page == Page.HOME ? protectingFor(u, tester) : List.<Contract>of()) { // testers also see other testers' test contracts
            if (controlled.contains(c.id())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ref", c.ref());
            m.put("test", c.test());
            m.put("target", c.targetFactionName() == null ? "Your faction" : c.targetFactionName());
            m.put("state", "PAUSED".equals(c.status()) ? "Paused" : c.running(now) ? "Active"
                    : c.startsAt() != null && c.startsAt().isAfter(now)
                    ? "Starts " + java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(java.time.ZoneOffset.UTC)
                    .format(c.startsAt()) + " TCT" : "Ending");
            faction.add(m);
        }
        out.put("faction", faction);
        out.put("inDiscord", inDiscord(u));
        out.put("hitMeWaiting", waitingHitMe(u).map(w -> w.contract().ref())
                .or(() -> liveHitMe(u).map(Contract::ref)).orElse(null)); // either kind can be undone
        out.put("outsider", outsider());
        out.put("tester", tester); // testers get Testing mode in the script's settings (scope doc 11.1)
        out.put("invite", botSettings.discordInvite());
        return out;
    }

    /**
     * On a profile or another faction's page: "Protected faction" or "Protected person" when a new
     * request there would be refused by the same rules as Discord (a protected faction, or Family X from
     * outside it); null when ＋ New can be offered. Family X members are allowed from inside Family X:
     * those requests are billed to the requester's faction, as in Discord.
     */
    /** Set for one request: a tester has "Act as outside Family X" on (scope doc 11.1). */
    public static final ThreadLocal<Boolean> OUTSIDER = ThreadLocal.withInitial(() -> false);

    static boolean outsider() {
        return OUTSIDER.get();
    }

    String protectedLabel(TornUser u, Page page, Long id) {
        if (id == null || (page != Page.PLAYER && page != Page.FACTION) || (page == Page.PLAYER && id == u.tornId())) {
            return null;
        }
        Long faction = id;
        if (page == Page.PLAYER) {
            try {
                faction = lookups.player(id).factionId();
            } catch (Exception e) {
                return null; // can't tell: the request form still checks
            }
            if (faction == null) {
                return null;
            }
        }
        java.util.Set<Long> family = new java.util.HashSet<>();
        familyFactions.findActive().forEach(f -> family.add(f.tornFactionId()));
        boolean blocked = requesters.protectedFactions().contains(faction)
                || (family.contains(faction) && (outsider() || u.factionId() == null || !family.contains(u.factionId())));
        return !blocked ? null : page == Page.PLAYER ? "Protected person" : "Protected faction";
    }

    /** What a contract is on, for its row: the faction's name, or its players (first name and how many more). */
    String targetLabel(Contract c) {
        if (c.factionTarget()) {
            return c.targetFactionName() == null ? "Faction" : c.targetFactionName();
        }
        var rows = targetRepo.forContract(c.id());
        if (rows.isEmpty()) {
            return "Players";
        }
        var first = rows.getFirst();
        String name = first.name() == null ? "Player " + first.tornId() : first.name();
        return rows.size() == 1 ? name : name + " +" + (rows.size() - 1);
    }

    private record Seen(boolean in, Instant at) { }
    private final Map<Long, Seen> discordSeen = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Whether the player is in our Discord (their Torn-linked Discord account is a member), checked
     * at most every 10 minutes. New contract is only offered to members; the request gate checks again.
     */
    boolean inDiscord(TornUser u) {
        Instant now = Instant.now();
        Seen seen = discordSeen.get(u.tornId());
        if (seen != null && seen.at().isAfter(now.minus(java.time.Duration.ofMinutes(10)))) {
            return seen.in();
        }
        java.util.Optional<Long> discordId;
        try {
            discordId = lookups.discordIdForTorn(u.tornId());
        } catch (Exception e) {
            return true; // Torn didn't answer: don't hide anything (not remembered), the gate still checks
        }
        boolean in;
        try {
            var api = jda.getIfAvailable();
            var guild = api == null ? null : api.getGuildById(props.guildId());
            if (discordId.isEmpty()) {
                in = false;
            } else if (guild == null) {
                return true; // Discord not connected right now: don't hide anything, the gate still checks
            } else {
                in = guild.retrieveMemberById(discordId.get()).complete() != null;
            }
        } catch (Exception e) {
            in = false; // not a member (Discord: unknown member)
        }
        discordSeen.values().removeIf(x -> x.at().isBefore(now.minus(java.time.Duration.ofMinutes(10))));
        discordSeen.put(u.tornId(), new Seen(in, now));
        return in;
    }

    /** The Discord account acting for this player on the contract: as requester, else as delegate. */
    long actingAs(Contract c, TornUser u) {
        if (c.requesterId() == u.tornId()) {
            return requesters.requester(u.tornId()).map(RequestRepositories.Requester::discordId)
                    .orElseThrow(() -> new WebError(403, "Your Discord account isn't linked to this contract."));
        }
        return delegates.forContract(c.id()).stream().filter(d -> d.tornId() == u.tornId()).findFirst()
                .map(DelegateRepository.Delegate::discordId)
                .orElseThrow(() -> new WebError(403, "Only the requester and their delegates can use this contract."));
    }

    Contract contract(long id, TornUser u) {
        Contract c = contracts.find(id).orElseThrow(() -> new WebError(404, "That contract doesn't exist."));
        actingAs(c, u);
        return c;
    }

    // ------------------------------------------------------------------ the panel

    public Map<String, Object> panel(long id, TornUser u) {
        Contract c = contract(id, u);
        var drawn = panels.render(c);
        var embed = drawn.getEmbeds().get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", c.id());
        out.put("ref", c.ref());
        out.put("tierColour", tierRepo.find(c.tierId()).map(t -> colour(t.colour())).orElse(null));
        out.put("status", c.status());
        out.put("open", c.open());
        String author = embed.getAuthor() == null ? "" : embed.getAuthor().getName();
        out.put("state", author.replaceFirst("^CONTRACT \\S+ · ", ""));
        out.put("title", embed.getTitle());
        out.put("description", embed.getDescription() == null ? "" : embed.getDescription().strip());
        out.put("colour", embed.getColorRaw());
        out.put("role", c.requesterId() == u.tornId() ? "requester" : "delegate");
        out.put("test", c.test());
        out.put("tier", embed.getTitle() == null ? "" : embed.getTitle().replaceFirst(".* · ", ""));
        out.put("target", c.targetFactionName() == null ? "Faction" : c.targetFactionName());
        out.put("summary", panels.summary(c));
        // Same moment as the ending notice in the thread; gone once the end is changed or the notice is turned off.
        out.put("ending", !contracts.inItsLastPart(c.id(), botSettings.endingNoticePercent()) ? null
                : Map.of("at", c.endsAt().toEpochMilli(), "end", handler.webConditions(c).end()));
        out.put("thread", c.threadId() == null ? null
                : "https://discord.com/channels/" + props.guildId() + "/" + c.threadId());
        List<Map<String, Object>> fields = new ArrayList<>();
        for (var f : embed.getFields()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", f.getName() == null ? "" : f.getName());
            m.put("value", f.getValue() == null ? "" : f.getValue().strip());
            m.put("inline", f.isInline());
            fields.add(m);
        }
        out.put("fields", fields);
        out.put("actions", actions(drawn));
        out.put("at", Instant.now().toString());
        return out;
    }

    /** The panel's Manage menu, as Discord draws it right now (what can be done depends on the state). */
    static List<Map<String, String>> actions(net.dv8tion.jda.api.utils.messages.MessageEditData drawn) {
        List<Map<String, String>> out = new ArrayList<>();
        for (var top : drawn.getComponents()) {
            for (var child : top.asActionRow().getComponents()) {
                if (child instanceof StringSelectMenu menu && menu.getCustomId().contains("manage")) {
                    for (var o : menu.getOptions()) {
                        Map<String, String> m = new LinkedHashMap<>();
                        m.put("value", o.getValue());
                        m.put("label", o.getLabel());
                        m.put("description", o.getDescription() == null ? "" : o.getDescription());
                        m.put("emoji", o.getEmoji() == null ? "" : o.getEmoji().getFormatted());
                        out.add(m);
                    }
                }
            }
        }
        return out;
    }

    private boolean offered(Contract c, String action) {
        return actions(panels.render(c)).stream().anyMatch(a -> a.get("value").equals(action));
    }

    // ------------------------------------------------------------------ forms (what each modal shows)

    public Object form(long id, String action, TornUser u) throws Exception {
        Contract c = contract(id, u);
        long user = actingAs(c, u);
        if (!FORMS.contains(action) || !offered(c, formAction(action))) {
            throw new WebError(400, "That can't be changed on " + c.ref() + " now.");
        }
        return switch (action) {
            case "conditions" -> Map.of("conditions", handler.webConditions(c),
                    "hospitalize", c.attack() == com.familyx.mercbot.request.Choices.Attack.HOSPITALIZE);
            case "start" -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("start", c.startsAt() == null ? null : java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
                        .withZone(java.time.ZoneOffset.UTC).format(c.startsAt()));
                yield m;
            }
            case "tier" -> {
                // With each tier's colour and what it means, as on the new contract form.
                List<Map<String, Object>> list = new ArrayList<>();
                for (var t : handler.webTiers(c)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", t.id());
                    m.put("name", t.name());
                    m.put("perHit", t.perHit());
                    tierRepo.find(t.id()).ifPresent(full -> {
                        m.put("colour", colour(full.colour()));
                        m.put("about", WarPanelRequests.about(full));
                    });
                    list.add(m);
                }
                yield Map.of("tiers", list);
            }
            case "endtime" -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("end", handler.webConditions(c).end());
                yield m;
            }
            case "attack" -> {
                var to = com.familyx.mercbot.contract.AttackSwitch.other(c);
                yield Map.of("fromLabel", c.attack().label, "to", to.name(), "toLabel", to.label);
            }
            case "members" -> handler.webMembers(c, user);
            case "override" -> overrideChoices(c, user);
            case "unoverride" -> Map.of("targets", handler.webOverrides(c).targets().stream()
                    .filter(ControlPanelHandler.WebTarget::hasOverride).toList());
            case "delegate" -> {
                var d = handler.webDelegates(c, user);
                // Discord IDs are bigger than JavaScript numbers can hold exactly, so they go as text.
                List<Map<String, Object>> people = new ArrayList<>();
                for (var p : d.people()) {
                    people.add(Map.of("id", Long.toString(p.discordId()), "tornId", p.tornId(),
                            "name", p.name() == null ? "Player " + p.tornId() : p.name(), "chosen", p.chosen()));
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("factionName", d.factionName());
                m.put("people", people);
                m.put("invite", d.invite());
                yield m;
            }
            case "simulate" -> {
                tester(user);
                List<Map<String, Object>> rows = new ArrayList<>();
                for (var t : targetRepo.forContract(c.id())) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("rowId", t.id());
                    m.put("tornId", t.tornId());
                    m.put("name", t.name() == null ? "Player " + t.tornId() : t.name());
                    m.put("hitsDone", t.hitsDone());
                    m.put("hitsRequired", t.hitsRequired());
                    rows.add(m);
                }
                List<Map<String, Object>> mercs = new ArrayList<>();
                for (var m : hitService.simulateMercs()) {
                    mercs.add(Map.of("tornId", m.tornId(), "name", m.name()));
                }
                yield Map.of("targets", rows, "mercs", mercs);
            }
            default -> throw new WebError(400, "Unknown option.");
        };
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.hit.HitService hitService;

    /**
     * Who Hit specific user offers: only people not on the board because of the conditions (with the
     * reason), then faction members who aren't on the contract because they weren't picked. Nobody
     * already on the board, and nobody with an override waiting.
     */
    Map<String, Object> overrideChoices(Contract c, long user) throws Exception {
        var o = handler.webOverrides(c);
        Instant now = Instant.now();
        java.util.Set<Long> onContract = new java.util.HashSet<>();
        List<Map<String, Object>> hidden = new ArrayList<>();
        for (var t : targetRepo.forContract(c.id())) {
            onContract.add(t.tornId());
            var v = com.familyx.mercbot.board.BoardRules.verdict(t, now);
            if (t.hasOverride() || !v.hiddenByConditions()) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rowId", t.id());
            m.put("tornId", t.tornId());
            m.put("name", t.name() == null ? "Player " + t.tornId() : t.name());
            m.put("level", t.level());
            m.put("why", why(v, c, true).replaceFirst("^hidden: ", ""));
            hidden.add(m);
        }
        List<Map<String, Object>> notPicked = new ArrayList<>();
        if (c.factionTarget()) {
            for (var m : targetRepo.members(c.id())) {
                if (!m.chosen() && !onContract.contains(m.tornId())) {
                    Map<String, Object> x = new LinkedHashMap<>();
                    x.put("memberRowId", m.rowId());
                    x.put("tornId", m.tornId());
                    x.put("name", m.name() == null ? "Player " + m.tornId() : m.name());
                    x.put("level", m.level());
                    notPicked.add(x);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hidden", hidden);
        out.put("notPicked", notPicked);
        out.put("tierName", o.tierName());
        out.put("perHit", o.perHit());
        out.put("stricken", o.stricken());
        return out;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.tier.TierRepository tierRepo;

    /** A tier's Discord colour as CSS (#rrggbb), so the script can colour tier names the same way. */
    static String colour(int rgb) {
        return String.format("#%06x", rgb & 0xFFFFFF);
    }

    /** Whether this player's Torn-linked Discord account is a tester; false when that can't be told. */
    boolean tester(TornUser u) {
        try {
            return lookups.discordIdForTorn(u.tornId()).map(botSettings::isTester).orElse(false);
        } catch (Exception e) {
            return false;
        }
    }

    private void tester(long discordId) {
        if (!botSettings.isTester(discordId)) {
            throw new WebError(403, "Only testers can simulate hits.");
        }
    }

    /** The Manage menu's value for a form or action. */
    static String formAction(String action) {
        return switch (action) {
            case "conditions", "endtime" -> "edit"; // the end time is one of the conditions
            default -> action;
        };
    }

    // ------------------------------------------------------------------ actions

    public String act(long id, String action, JsonNode body, TornUser u) {
        Contract c = contract(id, u);
        long user = actingAs(c, u);
        if (!c.open()) {
            throw new WebError(409, c.ref() + " has finished, so it can't be changed.");
        }
        if (!offered(c, formAction(action))) {
            throw new WebError(409, "That can't be done on " + c.ref() + " now.");
        }
        String out = switch (action) {
            case "pause" -> handler.webPause(c, user, true);
            case "resume" -> handler.webPause(c, user, false);
            case "end" -> handler.webEnd(c, user);
            case "cancel" -> handler.webCancel(c, user);
            case "conditions" -> handler.webSaveConditions(c, user, new ControlPanelHandler.WebConditions(
                    body.path("status").asText(""), body.path("awayMinutes").asInt(0), body.path("revivable").asBoolean(false),
                    body.path("early").isBoolean() ? body.path("early").asBoolean() : null, body.path("abroad").asBoolean(false),
                    body.path("hits").isNumber() ? body.path("hits").asInt() : null,
                    body.path("end").isTextual() ? body.path("end").asText() : null));
            case "endtime" -> handler.webChangeEnd(c, user, body.path("end").asText("").trim());
            case "start" -> handler.changeStart(c, body.path("start").asText("").trim(), user).replace("**", "");
            case "tier" -> handler.webTier(c, user, body.path("tierId").asInt(0));
            case "attack" -> handler.webAttack(c, user, body.path("to").asText(""));
            case "members" -> {
                List<Long> chosen = new ArrayList<>();
                body.path("chosen").forEach(n -> chosen.add(n.asLong()));
                yield handler.webSaveMembers(c, user, body.path("mode").asText(""), chosen);
            }
            case "override" -> body.path("memberRowId").isNumber()
                    ? handler.webOverrideUnpicked(c, user, body.path("memberRowId").asLong(), body.path("stricken").asBoolean(false))
                    : handler.webOverride(c, user, body.path("rowId").isNumber() ? body.path("rowId").asLong() : null,
                    body.path("who").asText(""), body.path("stricken").asBoolean(false));
            case "unoverride" -> handler.webUnoverride(c, user, body.path("rowId").asLong(0));
            case "simulate" -> {
                tester(user);
                yield hitService.simulate(c, body.path("rowId").asLong(0), body.path("mercId").asLong(0),
                        body.path("stricken").asBoolean(false));
            }
            case "delegate" -> {
                List<Long> ids = new ArrayList<>();
                body.path("ids").forEach(n -> {
                    try {
                        ids.add(Long.parseLong(n.asText()));
                    } catch (NumberFormatException ignored) {
                        // not a Discord ID: left out
                    }
                });
                yield handler.webSaveDelegates(c, user, ids);
            }
            default -> throw new WebError(400, "Unknown option.");
        };
        if (out.startsWith("❌")) {
            throw new WebError(422, out.substring(1).strip());
        }
        return out;
    }

    // ------------------------------------------------------------------ targets in the war lists

    /**
     * Every target on the player's live or paused war contracts, for marking rows in Torn's war
     * lists: where each stands on the board now, and what a one-off hit (override) would cost.
     */
    public Map<String, Object> targets(TornUser u) {
        Instant now = Instant.now();
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> priced = new ArrayList<>();
        for (Contract c : warContracts(u)) {
            if (!"ACTIVE".equals(c.status()) && !"PAUSED".equals(c.status())) {
                continue;
            }
            actingAs(c, u);
            var o = handler.webOverrides(c);
            Map<String, Object> price = new LinkedHashMap<>();
            price.put("id", c.id());
            price.put("ref", c.ref());
            price.put("tier", o.tierName());
            price.put("perHit", o.perHit());
            price.put("stricken", o.stricken());
            priced.add(price);
            boolean started = c.startsAt() == null || !c.startsAt().isAfter(now);
            for (var t : targetRepo.forContract(c.id())) {
                var v = com.familyx.mercbot.board.BoardRules.verdict(t, now);
                String state = t.hasOverride() ? "override"
                        : "PAUSED".equals(c.status()) ? "paused"
                        : !started ? "notyet"
                        : v == com.familyx.mercbot.board.BoardRules.Verdict.SHOW ? "on"
                        : v.hiddenByConditions() ? "hidden"
                        : v == com.familyx.mercbot.board.BoardRules.Verdict.DONE ? "done" : "notyet";
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("tornId", t.tornId());
                m.put("rowId", t.id());
                m.put("contractId", c.id());
                m.put("state", state);
                m.put("why", why(v, c, started));
                m.put("hitsDone", t.hitsDone());
                m.put("hitsRequired", t.hitsRequired());
                m.put("canOverride", !t.hasOverride() && !c.mercMe());
                rows.add(m);
            }
        }
        return Map.of("contracts", priced, "targets", rows);
    }

    private static String why(com.familyx.mercbot.board.BoardRules.Verdict v, Contract c, boolean started) {
        if ("PAUSED".equals(c.status())) {
            return "contract paused";
        }
        if (!started) {
            return "contract hasn't started";
        }
        return switch (v) {
            case SHOW -> "on the board";
            case NOT_YET -> "not hittable yet (hospital, jail or war window)";
            case HIDDEN_REVIVABLE -> "hidden: revivable";
            case HIDDEN_ONLINE -> "hidden: not away long enough";
            case HIDDEN_OFFLINE -> "hidden: not online";
            case HIDDEN_EARLY_DISCHARGE -> "hidden: early discharge";
            case HIDDEN_TRAVELLING -> "hidden: abroad";
            case DONE -> "all hits done";
            default -> "not on the board";
        };
    }

    // ------------------------------------------------------------------ Merc Me

    /**
     * The contract protecting the player's faction that Hit Me joins: any member's Hit Me adds them to it
     * with a one-hit override, billed on that contract. One they control comes first. A tester in Testing
     * mode ({@code test}) only ever joins a test contract, and otherwise only ever a real one, so a test
     * never adds a billed hit and a real Hit Me never lands on a test.
     */
    Optional<Contract> defensive(TornUser u, boolean test) {
        // Paused contracts aren't joined (the Hit Me becomes a personal one); one not started yet is, ready for its start.
        return protectingFor(u, test).stream().filter(c -> c.test() == test)
                .filter(c -> "ACTIVE".equals(c.status())).findFirst();
    }

    Optional<Contract> defensive(TornUser u) {
        return defensive(u, false);
    }

    /** The faction's paused protect contract, when no running one can be joined. */
    Optional<Contract> pausedProtect(TornUser u, boolean test) {
        return protectingFor(u, test).stream().filter(c -> c.test() == test)
                .filter(c -> "PAUSED".equals(c.status())).findFirst();
    }

    /** Contracts protecting the player's faction: one they control first; nobody else's test contracts. */
    List<Contract> protectingFor(TornUser u) {
        return protectingFor(u, false);
    }

    /** As {@link #protectingFor(TornUser)}; {@code othersTests} also lists other testers' test contracts (for testers). */
    List<Contract> protectingFor(TornUser u, boolean othersTests) {
        if (u.factionId() == null) {
            return List.of();
        }
        List<Contract> all = contracts.protecting(u.factionId());
        java.util.Set<Long> mine = new java.util.HashSet<>();
        contracts.openControlledBy(u.tornId()).forEach(c -> mine.add(c.id()));
        List<Contract> out = new ArrayList<>(all.stream().filter(c -> mine.contains(c.id())).toList());
        all.stream().filter(c -> !mine.contains(c.id()) && (othersTests || !c.test())).forEach(out::add);
        return out;
    }

    /** Who to credit for a Hit Me override: the player's own control of the contract, if any (not needed otherwise). */
    private long hitMeActor(Contract c, TornUser u) {
        try {
            return actingAs(c, u);
        } catch (WebError notTheirs) {
            return 0L; // an ordinary member: the override is on themself, so no control is needed
        }
    }

    /** The player's one-off hit still waiting on their faction's contract (from their own Hit Me), if any. */
    record Waiting(Contract contract, com.familyx.mercbot.board.TargetRepository.BoardTarget row) { }

    Optional<Waiting> waitingHitMe(TornUser u) {
        for (Contract c : protectingFor(u, true)) {
            // Only a hit they asked for: one the requester added (Hit specific user) isn't theirs to undo.
            var row = targetRepo.forContract(c.id()).stream()
                    .filter(t -> t.tornId() == u.tornId() && t.hasOverride() && targetRepo.hasSelfOverride(t.id())).findFirst();
            if (row.isPresent()) {
                return Optional.of(new Waiting(c, row.get()));
            }
        }
        return Optional.empty();
    }

    public Map<String, Object> mercMe(TornUser u) throws Exception {
        return mercMe(u, false);
    }

    /** What Merc Me would do now, for the confirm box; {@code testMode} is the script's Testing mode (testers only). */
    public Map<String, Object> mercMe(TornUser u, boolean testMode) throws Exception {
        boolean test = testMode && tester(u);
        Map<String, Object> out = new LinkedHashMap<>();
        Optional<Waiting> waiting = waitingHitMe(u);
        if (waiting.isPresent()) {
            // Their hit is still outstanding: the button offers to take it back.
            out.put("kind", "undo");
            out.put("ref", waiting.get().contract().ref());
            return out;
        }
        Optional<Contract> personal = liveHitMe(u);
        if (personal.isPresent()) {
            // Their own Hit Me contract is open: the button offers to cancel it.
            out.put("kind", "undo");
            out.put("ref", personal.get().ref());
            out.put("personal", true);
            return out;
        }
        Optional<Contract> own = defensive(u, test);
        if (own.isPresent()) {
            Contract c = own.get();
            out.put("kind", "override");
            out.put("test", c.test());
            out.put("ref", c.ref());
            out.put("tier", panels.render(c).getEmbeds().get(0).getTitle().replaceFirst(".* · ", ""));
            out.put("perHit", Pricing.discounted(c.unitPrice(), c.discountPct()));
            return out;
        }
        Optional<Contract> live = liveHitMe(u);
        if (live.isPresent()) {
            out.put("kind", "none");
            out.put("reason", "Your Hit Me " + live.get().ref() + " is already live.");
            return out;
        }
        Draft d = draft(u);
        var q = requests.webHitMeQuote(d);
        if (q instanceof RequestService.QuoteResult.Ready r) {
            out.put("kind", "hitme");
            out.put("tier", r.quote().tier().name());
            out.put("perHit", r.quote().perHit());
            out.put("hits", d.hits);
            out.put("tester", botSettings.isTester(d.requesterDiscordId)); // may make it a test (scope doc 11.1)
            // The faction's contract isn't running: this Hit Me is a personal one, paid to the merc directly.
            pausedProtect(u, test).ifPresent(c -> out.put("pausedRef", c.ref()));
        } else {
            out.put("kind", "none");
            out.put("reason", q instanceof RequestService.QuoteResult.Denied den ? den.reason() : "Hit Me isn't available.");
        }
        return out;
    }

    /** Does what the confirm box said ({@code expect}), or refuses if that's changed since. */
    public String mercMeGo(TornUser u, String expect, boolean testMode) throws Exception {
        boolean test = testMode && tester(u);
        if ("undo".equals(expect)) {
            Optional<Waiting> w = waitingHitMe(u);
            if (w.isPresent()) {
                return handler.webUndoSelf(w.get().contract(), w.get().row());
            }
            Contract c = liveHitMe(u).orElseThrow(() -> new WebError(409, "There's no Hit Me of yours waiting any more."));
            String out = handler.webCancel(c, actingAs(c, u));
            if (out.startsWith("❌")) {
                throw new WebError(422, out.substring(1).strip());
            }
            return "↩️ Your Hit Me " + c.ref() + " is cancelled. Nothing is billed.";
        }
        Optional<Contract> own = defensive(u, test);
        if (own.isPresent()) {
            if (!"override".equals(expect)) {
                throw new WebError(409, "Your faction's contract " + own.get().ref() + " has just started. Try again.");
            }
            Contract c = own.get();
            String out = handler.webOverrideSelf(c, hitMeActor(c, u), u.tornId(), u.name(), u.level(), u.factionId());
            if (out.startsWith("❌")) {
                throw new WebError(422, out.substring(1).strip());
            }
            return out;
        }
        if (!"hitme".equals(expect)) {
            throw new WebError(409, "Your faction's contract isn't running any more. Try again.");
        }
        Optional<Contract> live = liveHitMe(u);
        if (live.isPresent()) {
            throw new WebError(409, "Your Hit Me " + live.get().ref() + " is already live.");
        }
        Draft d = draft(u);
        var q = requests.webHitMeQuote(d);
        if (!(q instanceof RequestService.QuoteResult.Ready r)) {
            throw new WebError(422, q instanceof RequestService.QuoteResult.Denied den ? den.reason() : "Hit Me isn't available.");
        }
        d.test = test;
        var result = requests.accept(d, r.quote(), d.requesterDiscordId);
        return switch (result) {
            case RequestService.AcceptResult.Placed p when p.contract().test() -> "🧪 Test Hit Me " + p.contract().ref()
                    + " is live. Use Simulate hit on its panel; mercs can't hit it.";
            case RequestService.AcceptResult.Placed p -> "🎯 Hit Me " + p.contract().ref() + " is live. When a Gold merc "
                    + "hits you, pay them $" + String.format("%,d", r.quote().perHit()) + " directly in Torn. They'll message you.";
            case RequestService.AcceptResult.Denied den -> throw new WebError(422, den.reason());
            default -> throw new WebError(409, "That quote expired. Try again.");
        };
    }

    private Optional<Contract> liveHitMe(TornUser u) {
        return contracts.recentFor(u.tornId(), 5).stream().filter(Contract::mercMe).filter(Contract::open).findFirst();
    }

    /**
     * The request panel's own gate for this player, found from Torn: their linked Discord account
     * (cached a day), then the same checks as in Discord (Verified role, blacklist).
     */
    Draft draft(TornUser u) throws Exception {
        long discordId = lookups.discordIdForTorn(u.tornId())
                .orElseThrow(() -> new WebError(403, "Link your Discord account in Torn (Settings → Discord) first."));
        net.dv8tion.jda.api.entities.Member member = null;
        var api = jda.getIfAvailable();
        var guild = api == null ? null : api.getGuildById(props.guildId());
        if (guild != null) {
            try {
                member = guild.retrieveMemberById(discordId).complete();
            } catch (Exception e) {
                throw new WebError(403, "Join our Discord first, then try again.");
            }
        }
        var gate = requests.gate(discordId, member);
        if (gate instanceof RequestService.Gate.Blocked b) {
            throw new WebError(403, b.reason());
        }
        return ((RequestService.Gate.Ok) gate).draft();
    }
}
