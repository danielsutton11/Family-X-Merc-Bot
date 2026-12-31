package com.familyx.mercbot.contract;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.request.Choices.Attack;
import com.familyx.mercbot.request.Choices.Posture;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Scenarios;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.tier.TierRepository;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * Changes a live contract between Hospitalize and Mug. Hits are judged by when the attack started, so
 * those made before the change still count. Open claims are kept and their mercs DMed, the tier's
 * mercs are tagged in the contract thread, and the change is logged. The price doesn't change.
 */
@Service
public class AttackSwitch {

    private static final Logger log = LoggerFactory.getLogger(AttackSwitch.class);

    public record Outcome(boolean ok, String message) { }

    private final JdbcClient jdbc;
    private final ContractRepository contracts;
    private final TierRepository tiers;
    private final BotSettings settings;
    private final AuditService audit;
    private final Dms dms;
    private final ObjectProvider<ContractThreads> threads;
    private final ObjectProvider<ResultsFeed> feed;

    public AttackSwitch(JdbcClient jdbc, ContractRepository contracts, TierRepository tiers, BotSettings settings,
                        AuditService audit, Dms dms, ObjectProvider<ContractThreads> threads,
                        ObjectProvider<ResultsFeed> feed) {
        this.jdbc = jdbc;
        this.contracts = contracts;
        this.tiers = tiers;
        this.settings = settings;
        this.audit = audit;
        this.dms = dms;
        this.threads = threads;
        this.feed = feed;
    }

    /**
     * Whether this contract's attack type can be changed now. Not Hit Me, and not contracts that
     * protect a faction: those only work by hospitalizing.
     */
    public static boolean canSwitch(Contract c) {
        return !c.mercMe() && !protects(c) && ("ACTIVE".equals(c.status()) || "PAUSED".equals(c.status()));
    }

    private static boolean protects(Contract c) {
        if (!c.factionTarget() || c.scenario() == null) {
            return false;
        }
        return switch (c.scenario()) {
            case "A", "D" -> true;
            case "G" -> c.posture() != Posture.OFFENSIVE;
            default -> false;
        };
    }

    public static Attack other(Contract c) {
        return c.attack() == Attack.MUG ? Attack.HOSPITALIZE : Attack.MUG;
    }

    public Outcome switchTo(long contractId, Attack to, long byDiscord, String byLabel) {
        Contract c = contracts.find(contractId).orElse(null);
        if (c == null || !canSwitch(c)) {
            return new Outcome(false, "This contract's attack type can't be changed now.");
        }
        Attack from = c.attack();
        if (from == to) {
            return new Outcome(false, c.ref() + " is already " + to.label + ".");
        }
        if (!contracts.switchAttack(c.id(), from, to, earlyDischarge(c, to))) {
            return new Outcome(false, "The contract changed in the meantime. Try again.");
        }
        int told = tellClaimers(c, to);
        audit.log(byDiscord, "CONTRACT_ATTACK_CHANGED", "contract:" + c.id(), Map.of("attack", from.name()),
                Map.of("attack", to.name()), "Changed **" + c.ref() + "** from " + from.label + " to **" + to.label + "**");
        try {
            threads.getObject().sendToRole(c.id(), tiers.find(c.tierId()).map(TierRepository.Tier::roleId).orElse(null),
                    new EmbedBuilder().setColor(Panels.WARN).setAuthor("CONTRACT " + c.ref())
                            .setTitle(icon(to) + "  Now " + to.label)
                            .setDescription(Character.toUpperCase(byLabel.charAt(0)) + byLabel.substring(1) + " changed this contract from " + from.label + " to **" + to.label
                                    + "**.\n" + finish(to) + " Attacks started before this message are still judged as "
                                    + from.label + ".")
                            .build());
        } catch (Exception e) {
            log.info("Couldn't post the attack change in {}'s thread: {}", c.ref(), e.getMessage());
        }
        try {
            feed.getObject().contract(contracts.find(c.id()).orElse(c), icon(to), "changed to " + to.label,
                    "from " + from.label);
        } catch (Exception e) {
            log.info("Couldn't post the attack change for {} in the feed: {}", c.ref(), e.getMessage());
        }
        return new Outcome(true, c.ref() + " is now **" + to.label + "**. Hits already made still count, and the price "
                + "is the same." + (told == 0 ? "" : " " + told + (told == 1 ? " claimer was" : " claimers were") + " told."));
    }

    /** Mug skips early-discharge targets; Hospitalize goes back to the request default for this kind of contract. */
    private boolean earlyDischarge(Contract c, Attack to) {
        if (to == Attack.MUG) {
            return false;
        }
        try {
            Scenarios.Key k = Scenarios.keyFor(Scenarios.Scenario.valueOf(c.scenario()), c.posture());
            return k == null || settings.requestDefaults(k).early() != Scenarios.Early.SKIP;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private int tellClaimers(Contract c, Attack to) {
        record Held(long discordId, String target) { }
        List<Held> held = jdbc.sql("""
                        SELECT m.discord_id, coalesce(ct.target_name, 'Player ' || ct.target_torn_id)
                        FROM claim cl JOIN contract_target ct ON ct.id = cl.contract_target_id
                        JOIN merc m ON m.torn_id = cl.merc_id
                        WHERE cl.outcome IS NULL AND ct.contract_id = ?""")
                .param(c.id()).query((rs, n) -> new Held(rs.getLong(1), rs.getString(2))).list();
        for (Held h : held) {
            try {
                dms.send(h.discordId(), new EmbedBuilder().setColor(Panels.WARN)
                        .setAuthor(c.ref() + " · NOW " + to.label.toUpperCase())
                        .setTitle(icon(to) + "  Your claimed target is now a " + to.label + " target")
                        .setDescription("**" + h.target() + "**: " + finish(to) + " Your claim is kept.")
                        .build());
            } catch (Exception e) {
                log.info("Couldn't DM a claimer about {}'s attack change: {}", c.ref(), e.getMessage());
            }
        }
        return held.size();
    }

    public static String icon(Attack a) {
        return a == Attack.MUG ? "💰" : "🏥";
    }

    private static String finish(Attack to) {
        return "Finish with **" + to.label + "** from now on, or the hit doesn't count.";
    }
}
