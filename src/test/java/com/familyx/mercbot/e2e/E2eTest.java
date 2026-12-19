package com.familyx.mercbot.e2e;

import com.familyx.mercbot.contract.ContractClock;
import com.familyx.mercbot.discord.BotStarter;
import com.familyx.mercbot.discord.KeyAlerts;
import com.familyx.mercbot.discord.MessageUpdater;
import com.familyx.mercbot.hit.AttackPoller;
import com.familyx.mercbot.keys.KeyCipher;
import com.familyx.mercbot.payment.InvoiceService;
import com.familyx.mercbot.payment.NewsReconciler;
import com.familyx.mercbot.payout.PayoutService;
import com.familyx.mercbot.request.Choices;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Draft;
import com.familyx.mercbot.request.RequestService;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.settings.SettingsRepository;
import com.familyx.mercbot.torn.TornKeyPool;
import net.dv8tion.jda.api.JDA;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Base for the end-to-end tests: the whole bot runs against a real Postgres, a pretend Torn
 * ({@link FakeTorn}) and recorded DMs ({@link RecordingDms}). Discord itself is a mock, and the
 * background jobs are off, so each test runs the jobs it needs by calling them.
 */
@SpringBootTest(properties = {
        "mercbot.scheduling.enabled=false",
        "mercbot.discord.enabled=false",
        "mercbot.discord-token=test",
        "mercbot.guild-id=1",
        "mercbot.merc-manager-role-id=0",
        "mercbot.verified-role-id=0",
        "mercbot.key-master=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "logging.level.root=ERROR",
        "logging.level.com.familyx.mercbot=WARN"
})
@Import(E2eConfig.class)
public abstract class E2eTest {

    // Capacity X (the pool faction, seeded by V2) and a second family faction.
    public static final long CAPX = 9357;
    public static final long MEDX = 22932;
    public static final long POOL_ACCOUNT = 2311136;
    public static final long PAYEE = 1000001;
    public static final long PAYEE_DISCORD = 9000001;
    public static final long LEADER_DISCORD = 8000000 + CAPX;

    @Autowired protected JDA jda;
    @MockBean protected BotStarter botStarter;
    @MockBean protected MessageUpdater updater;
    @MockBean protected KeyAlerts keyAlerts;
    @org.springframework.boot.test.mock.mockito.SpyBean protected com.familyx.mercbot.board.PingService pings;

    @Autowired protected JdbcClient jdbc;
    @Autowired protected FakeTorn torn;
    @Autowired protected FakeBsp bsp;
    @Autowired protected com.familyx.mercbot.request.TornLookups lookups;
    @Autowired protected RecordingDms dms;
    @Autowired protected KeyCipher cipher;
    @Autowired protected TornKeyPool keyPool;
    @Autowired protected SettingsRepository settingsRepo;
    @Autowired protected BotSettings settings;
    @Autowired protected RequestService requests;
    @Autowired protected ContractRepository contracts;
    @Autowired protected ContractClock clock;
    @Autowired protected AttackPoller attackPoller;
    @Autowired protected InvoiceService invoices;
    @Autowired protected NewsReconciler news;
    @Autowired protected PayoutService payouts;
    @Autowired protected com.familyx.mercbot.discord.Layout layout;
    @Autowired protected com.familyx.mercbot.board.TargetWatcher watcher;
    @Autowired protected com.familyx.mercbot.board.BoardService boards;
    @Autowired protected com.familyx.mercbot.board.ClaimService claims;
    @Autowired protected com.familyx.mercbot.hit.HitService hitService;
    @Autowired protected com.familyx.mercbot.payout.PayoutRepository payoutRepo;
    @Autowired protected com.familyx.mercbot.discord.handlers.ApprovalHandler approvals;

    @Autowired protected com.familyx.mercbot.board.VerdictLog verdictLog;

    private static String seed;

    @BeforeEach
    void resetWorld() throws Exception {
        if (seed == null) {
            seed = new ClassPathResource("db/migration/V2__seed_tiers_and_factions.sql")
                    .getContentAsString(StandardCharsets.UTF_8).replaceAll("(?m)--.*$", "");
            // Later migrations that change seeded rows (not the schema) are replayed too.
            String v16 = new ClassPathResource("db/migration/V16__silver_via_stricken.sql")
                    .getContentAsString(StandardCharsets.UTF_8).replaceAll("(?m)--.*$", "");
            seed += ";" + v16.substring(v16.indexOf("UPDATE"));
        }
        List<String> tables = jdbc.sql("""
                        SELECT tablename FROM pg_tables WHERE schemaname = 'public'
                        AND tablename <> 'flyway_schema_history'""").query(String.class).list();
        // The last test may have left a background refresh running (the bot starts some on virtual
        // threads): if the wipe collides with it, wait a moment and try again.
        for (int attempt = 1; ; attempt++) {
            try {
                jdbc.sql("TRUNCATE " + String.join(", ", tables) + " RESTART IDENTITY CASCADE").update();
                break;
            } catch (org.springframework.dao.PessimisticLockingFailureException e) {
                if (attempt == 5) {
                    throw e;
                }
                Thread.sleep(200L * attempt);
            }
        }
        for (String statement : seed.split(";")) {
            if (!statement.isBlank()) {
                jdbc.sql(statement).update();
            }
        }
        settingsRepo.clearCache(); // the tables were wiped and re-seeded directly
        torn.reset();
        bsp.reset();
        dms.reset();
        // Beans that remember things between passes start each test fresh.
        forget(attackPoller, "readThrough");
        forget(attackPoller, "lastWarned");
        forget(attackPoller, "lastStallWarned");
        // Each test gets the keys' full per-minute allowance: earlier tests' calls mustn't use it up.
        forget(keyPool, "usage");
        forget(keyPool, "restingUntil");
        forget(attackPoller, "blockedSince");
        forget(attackPoller, "lastHeldAlert");
        keyPool.invalidate();
        forget(watcher, "lastFetch");
        forget(requests, "identities");
        forget(lookups, "wars"); // ranked wars are set per test
        forget(boards, "history");
        verdictLog.reset();
        assumeBoardWatched = true;
        forget(boards, "lastVerdict");
        forget(boards, "announcedEarly");
        forget(pings, "lastSent");
        forget(pings, "pending");
        org.mockito.Mockito.clearInvocations(pings);
        // Every channel exists, so cards and pings are "posted" (to the Discord mock).
        for (String ch : List.of(com.familyx.mercbot.discord.Layout.CH_LEADERS, com.familyx.mercbot.discord.Layout.CH_INBOX,
                com.familyx.mercbot.discord.Layout.CH_PAYOUTS, com.familyx.mercbot.discord.Layout.CH_RESULTS,
                com.familyx.mercbot.discord.Layout.CH_AUDIT, com.familyx.mercbot.discord.Layout.CH_SIGNUP,
                com.familyx.mercbot.discord.Layout.CH_LEADERBOARD)) {
            layout.put(ch, 100 + ch.hashCode() % 100);
        }
        // Mercs pool account and one payee; settlement per contract so money moves without waiting a week.
        torn.player(POOL_ACCOUNT, "mercs", CAPX, null);
        settingsRepo.put(BotSettings.PAYEES, List.of(new BotSettings.Payee(PAYEE, "Kestrel", PAYEE_DISCORD)), null);
        settingsRepo.put(BotSettings.SETTLEMENT, "PER_CONTRACT", null);
        family(CAPX, "Capacity X");
        family(MEDX, "Med X");
        keyPool.invalidate();
    }

    /** Clears a map or set a bean keeps between passes. */
    protected static void forget(Object bean, String field) {
        Object target = org.springframework.aop.support.AopUtils.isAopProxy(bean)
                ? org.springframework.test.util.AopTestUtils.getUltimateTargetObject(bean) : bean;
        Object value = org.springframework.test.util.ReflectionTestUtils.getField(target, field);
        if (value instanceof Map<?, ?> m) {
            m.clear();
        } else if (value instanceof java.util.Collection<?> c) {
            c.clear();
        }
    }

    // ------------------------------------------------------------------ the world

    /** A family faction with hospital perk on and a leader key that can read its logs and news. */
    protected void family(long factionId, String name) {
        jdbc.sql("""
                        INSERT INTO family_faction (torn_faction_id, name, hosp_perk_ok, active) VALUES (?, ?, TRUE, TRUE)
                        ON CONFLICT (torn_faction_id) DO UPDATE SET name = EXCLUDED.name, hosp_perk_ok = TRUE, active = TRUE""")
                .params(factionId, name).update();
        torn.faction(factionId, name);
        long leader = 3_000_000 + factionId;
        torn.player(leader, name + " Leader", factionId, 8_000_000 + factionId);
        addKey(leader, 8_000_000 + factionId, factionId, "LEADER");
        settingsRepo.put("attacks.cursor." + factionId, 0L, null); // read the whole fake log
        keyPool.invalidate();
    }

    protected void addKey(long ownerTornId, long ownerDiscordId, Long factionId, String kind) {
        String plain = FakeTorn.key(ownerTornId, factionId);
        jdbc.sql("""
                        INSERT INTO api_key (owner_torn_id, owner_discord_id, faction_id, kind, key_enc, key_hash, healthy)
                        VALUES (?, ?, ?, ?, ?, ?, TRUE) ON CONFLICT DO NOTHING""")
                .params(ownerTornId, ownerDiscordId, factionId, kind, cipher.encrypt(plain), KeyCipher.hash(plain))
                .update();
    }

    /** An active merc with merits and Stricken switched on (Gold), in a family faction, with a merc key. */
    protected void merc(long tornId, long discordId, String name, long factionId) {
        merc(tornId, discordId, name, factionId, true);
    }

    /** As above; without Stricken the merc holds Silver. */
    protected void merc(long tornId, long discordId, String name, long factionId, boolean stricken) {
        torn.player(tornId, name, factionId, discordId);
        jdbc.sql("""
                        INSERT INTO merc (torn_id, discord_id, faction_id, merits_ok, stricken_opt_in, available, status,
                                          name, dm_pref, ping_pref, consecutive_noshows)
                        VALUES (?, ?, ?, TRUE, ?, TRUE, 'ACTIVE', ?, 'EVERY_HIT', 'ALL', 0)""")
                .params(tornId, discordId, factionId, stricken, name).update();
        addKey(tornId, discordId, factionId, "MERC");
        keyPool.invalidate();
    }

    /** A Torn player linked to Discord, who can request. */
    protected void requester(long tornId, long discordId, String name, Long factionId) {
        torn.player(tornId, name, factionId, discordId);
    }

    protected void target(long tornId, String name, Long factionId) {
        torn.player(tornId, name, factionId, null);
    }

    // ------------------------------------------------------------------ requests

    /** Gate → draft → quote → accept, as the request screens do. Personal request for players, by hits. */
    protected Contract placeHits(long requesterDiscord, String tier, int hitsPerTarget, long... targets) {
        Draft d = draft(requesterDiscord, tier, Choices.Mode.HITS);
        d.hitsInput = hitsPerTarget;
        return place(d, targets);
    }

    /** As {@link #placeHits}, for a time window instead of a hit count. */
    protected Contract placeDuration(long requesterDiscord, String tier, Instant start, Instant end, long... targets) {
        Draft d = draft(requesterDiscord, tier, Choices.Mode.DURATION);
        d.timesGiven = true;
        d.startInput = start;
        d.endInput = end;
        return place(d, targets);
    }

    protected Draft draft(long requesterDiscord, String tier, Choices.Mode mode) {
        RequestService.Gate gate = requests.gate(requesterDiscord, null);
        assertThat(gate).as("gate").isInstanceOf(RequestService.Gate.Ok.class);
        Draft d = ((RequestService.Gate.Ok) gate).draft();
        d.factionRequest = false;
        d.forTarget = Choices.ForTarget.PERSONAL_PLAYERS;
        d.tierId = tierId(tier);
        d.attack = Choices.Attack.HOSPITALIZE;
        d.mode = mode;
        d.chosenInStep1.addAll(List.of("tier", "attack", "mode"));
        return d;
    }

    protected Contract place(Draft d, long... targets) {
        StringBuilder ids = new StringBuilder();
        for (long t : targets) {
            ids.append(t).append(' ');
        }
        assertThat(requests.loadPlayers(d, ids.toString())).as("loadPlayers").isNull();
        RequestService.QuoteResult q = requests.quote(d);
        assertThat(q).as("quote").isInstanceOf(RequestService.QuoteResult.Ready.class);
        RequestService.AcceptResult a = requests.accept(d, ((RequestService.QuoteResult.Ready) q).quote(),
                d.requesterDiscordId);
        assertThat(a).as("accept").isInstanceOf(RequestService.AcceptResult.Placed.class);
        return ((RequestService.AcceptResult.Placed) a).contract();
    }

    /** A Merc Manager approves a request waiting for approval. */
    protected Contract approve(Contract c) {
        approvals.decide(c.id(), true, LEADER_DISCORD, null, null);
        assertThat(reload(c).status()).as("approved").isEqualTo("ACTIVE");
        return reload(c);
    }

    /** Places and approves (outside requesters wait for a leader). */
    protected Contract live(Contract c) {
        return "PENDING_APPROVAL".equals(c.status()) ? approve(c) : c;
    }

    protected int tierId(String name) {
        return jdbc.sql("SELECT id FROM tier WHERE name = ?").param(name).query(Integer.class).single();
    }

    protected Contract reload(Contract c) {
        return contracts.find(c.id()).orElseThrow();
    }

    // ------------------------------------------------------------------ time travel

    /** Moves a contract's own times back, as if it had been placed {@code ago}. */
    protected void placedAgo(Contract c, Duration ago) {
        jdbc.sql("""
                        UPDATE contract SET created_at = created_at - ?::interval,
                               starts_at = starts_at - ?::interval, ends_at = ends_at - ?::interval WHERE id = ?""")
                .params(ago.toSeconds() + " seconds", ago.toSeconds() + " seconds", ago.toSeconds() + " seconds", c.id())
                .update();
    }

    /** Moves when a contract ended back, so the final-invoice hold can pass. */
    protected void endedAgo(Contract c, Duration ago) {
        jdbc.sql("UPDATE contract SET ended_at = now() - ?::interval WHERE id = ?")
                .params(ago.toSeconds() + " seconds", c.id()).update();
    }

    // ------------------------------------------------------------------ attacks and money

    /** A finished hospitalisation of {@code target} by {@code merc}, logged in the merc's faction. */
    protected long hosp(long merc, long mercFaction, long target, Instant started) {
        return torn.attack(mercFaction, merc, target, "Hospitalized", started, started.plusSeconds(30), true, null);
    }

    /** One target-watcher pass, reading every target again (as if its check interval had passed). */
    protected void watch() {
        wakeWatcher();
        forget(watcher, "lastFetch");
        forget(requests, "identities");
        watcher.tick();
        boards.refresh();
    }

    /** Takes the watcher out of its idle slow-down, so the next tick looks straight away. */
    protected void wakeWatcher() {
        Object target = org.springframework.aop.support.AopUtils.isAopProxy(watcher)
                ? org.springframework.test.util.AopTestUtils.getUltimateTargetObject(watcher) : watcher;
        org.springframework.test.util.ReflectionTestUtils.setField(target, "idle", false);
        org.springframework.test.util.ReflectionTestUtils.setField(target, "nextIdleLook", null);
    }

    /** The board for a tier as it stands now. */
    protected com.familyx.mercbot.board.BoardService.Board board(String tier) {
        return boards.boardFor(tierId(tier));
    }

    protected long rowId(Contract c, long targetTornId) {
        return one("SELECT id FROM contract_target WHERE contract_id = ? AND target_torn_id = ?", Long.class, c.id(),
                targetTornId);
    }

    /** One attack-log pass, as the 30-second job does. */
    protected void pollAttacks() {
        boardWatchedEverything();
        attackPoller.tick();
    }

    /** Off: hits on targets the board never watched get "no record of the target's status". */
    protected boolean assumeBoardWatched = true;

    /**
     * Most tests make hits without running the board: every target is taken to have been watched as
     * hittable up to the board's first real verdict on it (or all along if it has none).
     */
    protected void boardWatchedEverything() {
        if (!assumeBoardWatched) {
            return;
        }
        jdbc.sql("""
                INSERT INTO target_verdict (target_id, verdict, from_at, seen_until)
                SELECT ct.id, 'SHOW', now() - interval '30 days',
                       coalesce((SELECT min(v.from_at) FROM target_verdict v WHERE v.target_id = ct.id),
                                now() + interval '1 day')
                FROM contract_target ct
                WHERE NOT EXISTS (SELECT 1 FROM target_verdict v WHERE v.target_id = ct.id
                                  AND v.from_at < now() - interval '29 days')""").update();
    }

    /** End now by a leader, as the leader Contracts screen does. */
    protected void endNow(Contract c) {
        if (contracts.setStatus(c.id(), List.of("ACTIVE", "PAUSED"), "ENDED")) {
            invoices.contractEnded(reload(c));
            return;
        }
        // Its last hit already completed it (the contract clock got there first).
        clock.run();
        assertThat(reload(c).status()).as("already finished").isEqualTo("COMPLETED");
    }

    protected <T> T one(String sql, Class<T> type, Object... params) {
        return jdbc.sql(sql).params(params).query(type).single();
    }

    protected long count(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query(Long.class).single();
    }

    protected List<Map<String, Object>> rows(String sql, Object... params) {
        return jdbc.sql(sql).params(params).query().listOfRows();
    }

    /**
     * The money rules that must always hold (the developer's SQL checks Q3, Q4, Q6, plus shares
     * adding up): call at the end of every money test.
     */
    protected void moneyAddsUp() {
        assertThat(rows("""
                        SELECT h.id FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        JOIN contract c ON c.id = ct.contract_id
                        WHERE h.accepted AND h.invoice_id IS NULL AND c.status IN ('COMPLETED','ENDED') AND NOT c.final_pending""")
        ).as("accepted hits never invoiced").isEmpty();
        assertThat(rows("""
                        SELECT h.id FROM hit h JOIN contract_target ct ON ct.id = h.contract_target_id
                        JOIN contract c ON c.id = ct.contract_id
                        WHERE h.accepted AND h.started >= coalesce(least(c.ends_at, c.ended_at), c.ended_at, 'infinity')
                          AND NOT (c.ended_at IS NOT NULL AND (c.ends_at IS NULL OR c.ends_at > c.ended_at)
                               AND h.started < c.ended_at + make_interval(secs => """ + settings.claimLockSeconds() + """
                          ))
                          AND NOT EXISTS (SELECT 1 FROM claim cl WHERE cl.contract_target_id = h.contract_target_id
                                AND cl.kept_after_stop AND cl.merc_id = h.attacker_id)""")
        ).as("accepted hits after the end (other than the grace or a claim kept through it)").isEmpty();
        assertThat(rows("""
                        SELECT i.id FROM invoice i JOIN hit h ON h.invoice_id = i.id
                        GROUP BY i.id, i.total HAVING i.total <> sum(h.billed_amount)""")
        ).as("invoice totals").isEmpty();
        assertThat(rows("""
                        SELECT h.id FROM hit h JOIN hit_share s ON s.hit_id = h.id JOIN contract_target ct
                        ON ct.id = h.contract_target_id JOIN contract c ON c.id = ct.contract_id
                        GROUP BY h.id, h.billed_amount, c.faction_cut_pct
                        HAVING abs(h.billed_amount - sum(s.amount)
                                   - round(h.billed_amount * c.faction_cut_pct / 100)) > 1""")
        ).as("billed = shares + faction cut").isEmpty();
    }
}
