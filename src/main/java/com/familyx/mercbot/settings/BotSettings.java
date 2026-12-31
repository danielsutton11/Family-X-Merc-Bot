package com.familyx.mercbot.settings;

import org.springframework.stereotype.Component;

/**
 * Typed access to leader settings, with the defaults from scope doc section 9.
 * Later phases add their own getters here as they need them.
 */
@Component
public class BotSettings {

    public static final String MIN_LEADER_KEYS = "keys.minLeaderPerFaction";
    public static final String EXCLUSIVE_TIERS = "tiers.exclusive";
    public static final String AUTO_DISABLE_EMPTY_TIERS = "tiers.autoDisableEmpty";

    private final SettingsRepository repo;

    public BotSettings(SettingsRepository repo) {
        this.repo = repo;
    }

    public int minLeaderKeysPerFaction() {
        return repo.get(MIN_LEADER_KEYS, Integer.class).orElse(2);
    }

    /** Each merc holds only their highest eligible tier (scope doc 5.2). */
    public boolean exclusiveTiers() {
        return repo.get(EXCLUSIVE_TIERS, Boolean.class).orElse(true);
    }

    /** A tier nobody holds is hidden from the request panel (scope doc 5.2). */
    public boolean autoDisableEmptyTiers() {
        return repo.get(AUTO_DISABLE_EMPTY_TIERS, Boolean.class).orElse(true);
    }

    // ---- requests (scope doc section 9, Requests group)

    public boolean autoAcceptFamily() {
        return repo.get("requests.autoAcceptFamily", Boolean.class).orElse(true);
    }

    public int autoAcceptScore() {
        return repo.get("requests.autoAcceptScore", Integer.class).orElse(70);
    }

    /** Capped at 15 minutes, Discord's limit for private interactive messages. */
    public int quoteMinutes() {
        return Math.min(15, repo.get("requests.quoteMinutes", Integer.class).orElse(10));
    }

    // ---- money (scope doc 7.5)

    public static final String MONEY_CUT = "money.factionCutPct";
    public static final String MONEY_STARTER = "money.starterPct";
    public static final String MONEY_CLAIMER = "money.claimerNoShowPct";

    public java.math.BigDecimal factionCutPct() {
        return repo.get("money.factionCutPct", java.math.BigDecimal.class).orElse(java.math.BigDecimal.ONE);
    }

    public java.math.BigDecimal starterPct() {
        return repo.get("money.starterPct", java.math.BigDecimal.class).orElse(java.math.BigDecimal.valueOf(75));
    }

    public java.math.BigDecimal claimerNoShowPct() {
        return repo.get("money.claimerNoShowPct", java.math.BigDecimal.class).orElse(java.math.BigDecimal.valueOf(100));
    }

    // ---- payments (scope doc 4.6, 6.6; Settings → Payments)

    /** A Capacity X leader requesters pay in Torn. */
    public record Payee(long tornId, String name, long discordId) { }

    public static final String PAYEES = "payments.payees";
    public static final String PAYEE_NEXT = "payments.nextPayee";
    public static final String POOL_ACCOUNT = "payments.poolAccountId";
    public static final String POOL_NAME = "payments.poolAccountName";
    public static final String DUE_HOURS = "payments.dueHours";
    public static final String SETTLEMENT = "payments.settlementPeriod";
    public static final String PAY_FACTION = "payments.factionId";

    public java.util.List<Payee> payees() {
        try {
            return repo.get(PAYEES, new com.fasterxml.jackson.core.type.TypeReference<java.util.List<Payee>>() { })
                    .orElse(java.util.List.of());
        } catch (RuntimeException e) {
            return java.util.List.of();
        }
    }

    /** The next payee in turn (rotates so one leader isn't always holding the money); empty when none are set. */
    public synchronized java.util.Optional<Payee> nextPayee() {
        java.util.List<Payee> list = payees();
        if (list.isEmpty()) {
            return java.util.Optional.empty();
        }
        int i = Math.floorMod(repo.get(PAYEE_NEXT, Integer.class).orElse(0), list.size());
        repo.put(PAYEE_NEXT, (i + 1) % list.size(), null);
        return java.util.Optional.of(list.get(i));
    }

    /** The faction balance account requester payments are added to (scope doc 6.6). */
    public long poolAccountId() {
        return repo.get(POOL_ACCOUNT, Long.class).orElse(2311136L);
    }

    public static final String ENDING_NOTICE_PCT = "requests.endingNoticePercent";

    /** Requesters and delegates are told a contract is ending once this % of its time is left (0 = never). */
    public int endingNoticePercent() {
        return Math.max(0, Math.min(90, repo.get(ENDING_NOTICE_PCT, Integer.class).orElse(33)));
    }

    public static final String INVITE_LINK = "general.discordInvite";

    /** The Family X Discord invite, for people who need to join (e.g. to be made a delegate). */
    public String discordInvite() {
        return repo.get(INVITE_LINK, String.class).orElse("https://discord.gg/pcRf9nkQZt");
    }

    public String poolAccountName() {
        return repo.get(POOL_NAME, String.class).orElse("mercs");
    }

    public int paymentDueHours() {
        return repo.get(DUE_HOURS, Integer.class).orElse(48);
    }

    /** PER_CONTRACT, WEEKLY or MONTHLY. */
    public String settlementPeriod() {
        return repo.get(SETTLEMENT, String.class).orElse("WEEKLY");
    }

    /** Capacity X: whose bank and news hold the payments, and whose leaders confirm them. */
    public long paymentFactionId() {
        return repo.get(PAY_FACTION, Long.class).orElse(9357L);
    }

    // ---- request defaults (scope doc 4.3; Settings → Requests)

    public static String requestDefaultsKey(com.familyx.mercbot.request.Scenarios.Key k) {
        return "requests.defaults." + k.name();
    }

    /** A scenario's defaults as leaders set them, or the scope doc's when never changed. */
    public com.familyx.mercbot.request.Scenarios.Entry requestDefaults(com.familyx.mercbot.request.Scenarios.Key k) {
        try {
            return repo.get(requestDefaultsKey(k), com.familyx.mercbot.request.Scenarios.Entry.class)
                    .orElseGet(() -> com.familyx.mercbot.request.Scenarios.scope(k));
        } catch (RuntimeException e) {
            return com.familyx.mercbot.request.Scenarios.scope(k); // unreadable: fall back rather than break requests
        }
    }

    // ---- claims (scope doc 5.4, 5.6, 7.7)

    /** Lowest level leaders can pick for the hosp perk and hosp merits settings. */
    public static final int HOSP_MIN_CHOICE = 8;

    /** The Hospitalization faction upgrade level that counts as having the hosp perk (8-10). */
    public static final String HOSP_PERK_MIN = "merits.hospPerkMinLevel";

    public int hospPerkMinLevel() {
        int v = repo.get(HOSP_PERK_MIN, Integer.class).orElse(10);
        return Math.max(HOSP_MIN_CHOICE, Math.min(10, v));
    }

    /** The Hospitalisation merit level a merc needs (8-10). */
    public static final String HOSP_MERITS_MIN = "merits.hospMeritsMinLevel";

    public int hospMeritsMinLevel() {
        int v = repo.get(HOSP_MERITS_MIN, Integer.class).orElse(10);
        return Math.max(HOSP_MIN_CHOICE, Math.min(10, v));
    }

    public static final String CLAIMS_ON = "claims.enabled";
    public static final String CLAIM_SHOW_EARLY_MIN = "claims.showEarlyMinutes";
    public static final String CLAIM_LOCK_S = "claims.lockSeconds";
    public static final String CLAIM_MAX = "claims.maxPerMerc";
    public static final String CLAIM_COOLDOWN_COUNT = "claims.cooldownNoShows";
    public static final String CLAIM_COOLDOWN_MIN = "claims.cooldownMinutes";
    public static final String CLAIM_ALERT_COUNT = "claims.alertNoShows";
    public static final String CLAIM_ALERT_HOURS = "claims.alertHours";

    public boolean claimsOn() {
        return repo.get(CLAIMS_ON, Boolean.class).orElse(true);
    }

    public int claimShowEarlyMinutes() {
        return repo.get(CLAIM_SHOW_EARLY_MIN, Integer.class).orElse(2);
    }

    public int claimLockSeconds() {
        return repo.get(CLAIM_LOCK_S, Integer.class).orElse(60);
    }

    public int maxClaims() {
        return repo.get(CLAIM_MAX, Integer.class).orElse(2);
    }

    public int claimCooldownNoShows() {
        return repo.get(CLAIM_COOLDOWN_COUNT, Integer.class).orElse(2);
    }

    public int claimCooldownMinutes() {
        return repo.get(CLAIM_COOLDOWN_MIN, Integer.class).orElse(10);
    }

    public int claimAlertNoShows() {
        return repo.get(CLAIM_ALERT_COUNT, Integer.class).orElse(3);
    }

    public int claimAlertHours() {
        return repo.get(CLAIM_ALERT_HOURS, Integer.class).orElse(24);
    }

    // ---- alerts (scope doc 7.8, 5.1; Settings → Alerts)

    public static final String ALERT_OFFENSIVE_COUNT = "alerts.offensiveCount";
    public static final String ALERT_OFFENSIVE_MIN = "alerts.offensiveMinutes";
    public static final String ALERT_PING_COUNT = "alerts.urgentPings";
    public static final String ALERT_PING_GAP_MIN = "alerts.urgentPingGapMinutes";
    public static final String ALERT_DEFENSIVE_COUNT = "alerts.defensiveCount";
    public static final String ALERT_DEFENSIVE_MIN = "alerts.defensiveMinutes";
    public static final String ALERT_AVAIL_HOURS = "alerts.availabilityOffHours";

    public int offensiveCount() {
        return repo.get(ALERT_OFFENSIVE_COUNT, Integer.class).orElse(3);
    }

    public int offensiveMinutes() {
        return repo.get(ALERT_OFFENSIVE_MIN, Integer.class).orElse(30);
    }

    public int urgentPings() {
        return repo.get(ALERT_PING_COUNT, Integer.class).orElse(3);
    }

    public int urgentPingGapMinutes() {
        return repo.get(ALERT_PING_GAP_MIN, Integer.class).orElse(10);
    }

    public int defensiveCount() {
        return repo.get(ALERT_DEFENSIVE_COUNT, Integer.class).orElse(3);
    }

    public int defensiveMinutes() {
        return repo.get(ALERT_DEFENSIVE_MIN, Integer.class).orElse(30);
    }

    /** Minimum gap between "your availability is off" DMs. */
    public int availabilityOffHours() {
        return repo.get(ALERT_AVAIL_HOURS, Integer.class).orElse(6);
    }

    // ---- reputation (scope doc 6.5; Settings → Reputation)

    public static final String REP_START = "reputation.start";
    public static final String REP_ON_TIME = "reputation.paidOnTime";
    public static final String REP_COMPLETED = "reputation.completed";
    public static final String REP_LATE = "reputation.late";
    public static final String REP_PARTIAL = "reputation.partialAtDue";
    public static final String REP_UNPAID_WEEK = "reputation.unpaidWeek";

    public int repStart() {
        return repo.get(REP_START, Integer.class).orElse(50);
    }

    public int repOnTime() {
        return repo.get(REP_ON_TIME, Integer.class).orElse(5);
    }

    public int repCompleted() {
        return repo.get(REP_COMPLETED, Integer.class).orElse(2);
    }

    /** Positive number; taken off. */
    public int repLate() {
        return repo.get(REP_LATE, Integer.class).orElse(10);
    }

    public int repPartial() {
        return repo.get(REP_PARTIAL, Integer.class).orElse(15);
    }

    public int repUnpaidWeek() {
        return repo.get(REP_UNPAID_WEEK, Integer.class).orElse(25);
    }

    // ---- boards (scope doc 5.3, 7.2, 10.4; Settings → Boards)

    public static final String BOARD_FAST_S = "boards.fastCheckSeconds";
    public static final String BOARD_SLOW_S = "boards.slowCheckSeconds";
    public static final String BOARD_GROUP_MIN = "boards.pingGroupMinutes";
    public static final String BOARD_WAR_S = "boards.warLockSeconds";

    /** Targets on a board or about to come out: checked this often. */
    public int boardFastSeconds() {
        return repo.get(BOARD_FAST_S, Integer.class).orElse(10);
    }

    /** Everything else. */
    public int boardSlowSeconds() {
        return repo.get(BOARD_SLOW_S, Integer.class).orElse(60);
    }

    /** TARGETS BACK pings within this window are combined; 0 pings each on its own. */
    public int pingGroupMinutes() {
        return repo.get(BOARD_GROUP_MIN, Integer.class).orElse(0); // 0: ping as soon as the board sees them
    }

    /** Hours an unused "Hit specific user" override stays before it's removed (1-72). */
    public static final String OVERRIDE_EXPIRY_H = "boards.overrideExpiryHours";

    public int overrideExpiryHours() {
        int v = repo.get(OVERRIDE_EXPIRY_H, Integer.class).orElse(2);
        return Math.max(1, Math.min(72, v));
    }

    /** How long after a ranked-war target leaves hospital before outsiders can attack. */
    public int warLockSeconds() {
        return repo.get(BOARD_WAR_S, Integer.class).orElse(60);
    }

    // ---- testing (scope doc 11.1)

    public static final String TESTERS = "testing.testers";

    /** Discord accounts that can make test contracts and see #merc-test. */
    public java.util.List<Long> testers() {
        try {
            return repo.get(TESTERS, new com.fasterxml.jackson.core.type.TypeReference<java.util.List<Long>>() { })
                    .orElse(java.util.List.of());
        } catch (RuntimeException e) {
            return java.util.List.of();
        }
    }

    public boolean isTester(long discordId) {
        return testers().contains(discordId);
    }

    public void set(String key, Object value, long changedBy) {
        repo.put(key, value, changedBy);
    }
}
