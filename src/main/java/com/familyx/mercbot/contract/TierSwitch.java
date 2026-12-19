package com.familyx.mercbot.contract;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.PingService;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.Pricing;
import com.familyx.mercbot.request.RequestRepositories;
import com.familyx.mercbot.tier.TierRepository;
import com.familyx.mercbot.tier.TierRepository.Tier;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Moves a live contract to another tier. Hits already made stay billed at the tier they were made
 * under; hits from now on are billed at the new tier's current price (a Gold discount only applies
 * on Gold). Open claims are kept and their mercs DMed, the targets move boards, the new tier's mercs
 * are tagged in the contract thread, and the change is logged.
 */
@Service
public class TierSwitch {

    private static final Logger log = LoggerFactory.getLogger(TierSwitch.class);

    public record Option(Tier tier, long perHit, BigDecimal discountPct) { }

    public record Outcome(boolean ok, String message) { }

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ContractRepository contracts;
    private final TierRepository tiers;
    private final RequestRepositories requesters;
    private final AuditService audit;
    private final ObjectProvider<BoardService> boards;
    private final ObjectProvider<PingService> pings;
    private final ObjectProvider<ContractThreads> threads;
    private final ObjectProvider<ControlPanelService> panels;
    private final ObjectProvider<ResultsFeed> feed;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.discord.Dms dms;

    public TierSwitch(JdbcClient jdbc, TransactionTemplate tx, ContractRepository contracts, TierRepository tiers,
                      RequestRepositories requesters, AuditService audit, ObjectProvider<BoardService> boards,
                      ObjectProvider<PingService> pings, ObjectProvider<ContractThreads> threads,
                      ObjectProvider<ControlPanelService> panels, ObjectProvider<ResultsFeed> feed) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.contracts = contracts;
        this.tiers = tiers;
        this.requesters = requesters;
        this.audit = audit;
        this.boards = boards;
        this.pings = pings;
        this.threads = threads;
        this.panels = panels;
        this.feed = feed;
    }

    /** Whether this contract's tier can be changed now. */
    public static boolean canSwitch(Contract c) {
        return !c.mercMe() && ("ACTIVE".equals(c.status()) || "PAUSED".equals(c.status()));
    }

    /** The tiers it could move to, with what a hit would cost there from now on. */
    public List<Option> options(Contract c) {
        return tiers.findActive().stream()
                .filter(t -> t.id() != c.tierId() && t.offered())
                .map(t -> option(c, t))
                .toList();
    }

    /** What a hit at tier {@code t} costs on this contract now (its Gold discount only on Gold). */
    public Option option(Contract c, Tier t) {
        BigDecimal pct = Pricing.applicableDiscount(t.requiresStricken(), discountFor(c));
        return new Option(t, Pricing.discounted(t.pricePerHit(), pct), pct);
    }

    /** The discount the requester would get on a Gold quote for this contract (personal or faction). */
    private BigDecimal discountFor(Contract c) {
        if (c.discountPct() != null && c.discountPct().signum() > 0) {
            return c.discountPct();
        }
        try {
            if (!c.myFaction()) {
                return requesters.personalDiscount(c.requesterId()).orElse(BigDecimal.ZERO);
            }
            Long faction = requesters.requester(c.requesterId()).map(RequestRepositories.Requester::factionId).orElse(null);
            return faction == null ? BigDecimal.ZERO : requesters.factionDiscount(faction).orElse(BigDecimal.ZERO);
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    public Outcome switchTo(long contractId, int tierId, long byDiscord, String byLabel) {
        Contract c = contracts.find(contractId).orElse(null);
        if (c == null || !canSwitch(c)) {
            return new Outcome(false, "This contract's tier can't be changed now.");
        }
        Tier from = tiers.find(c.tierId()).orElse(null);
        Tier to = tiers.find(tierId).filter(Tier::offered).orElse(null);
        if (to == null || to.id() == c.tierId()) {
            return new Outcome(false, "That tier isn't available.");
        }
        Option o = option(c, to);
        int changed = jdbc.sql("""
                        UPDATE contract SET tier_id = ?, price_version_id = ?, unit_price = ?, discount_pct = ?
                        WHERE id = ? AND tier_id = ? AND status IN ('ACTIVE', 'PAUSED')""")
                .params(to.id(), tiers.currentPriceVersionId(to.id()), to.pricePerHit(), o.discountPct(),
                        c.id(), c.tierId())
                .update();
        if (changed == 0) {
            return new Outcome(false, "The contract changed in the meantime. Try again.");
        }
        // Open claims are kept (they move to the new board with their targets); each claimer is told.
        record Held(long discordId, String target) { }
        List<Held> held = jdbc.sql("""
                        SELECT m.discord_id, coalesce(ct.target_name, 'Player ' || ct.target_torn_id)
                        FROM claim cl JOIN contract_target ct ON ct.id = cl.contract_target_id
                        JOIN merc m ON m.torn_id = cl.merc_id
                        WHERE cl.outcome IS NULL AND ct.contract_id = ?""")
                .param(c.id()).query((rs, n) -> new Held(rs.getLong(1), rs.getString(2))).list();
        int released = held.size();
        for (Held h : held) {
            try {
                dms.send(h.discordId(), new EmbedBuilder().setColor(Panels.WARN)
                        .setAuthor(c.ref() + " · NOW " + to.name().toUpperCase())
                        .setTitle("🔀  Your claimed target moved to " + to.name())
                        .setDescription("**" + h.target() + "** is now on a **" + to.name() + "** contract. Your claim "
                                + "is kept, on the " + to.name() + " board. "
                                + (to.requiresStricken() ? "Use **Stricken** on the finishing hit, or it's billed lower."
                                : "Don't use Stricken: it's billed at " + to.name() + " either way."))
                        .build());
            } catch (Exception e) {
                log.info("Couldn't DM a claimer about {}'s tier change: {}", c.ref(), e.getMessage());
            }
        }
        String fromName = from == null ? "its old tier" : from.name();
        String price = money(o.perHit()) + " per hit" + (o.discountPct().signum() > 0
                ? " (" + o.discountPct().stripTrailingZeros().toPlainString() + "% off)" : "");
        audit.log(byDiscord, "CONTRACT_TIER_CHANGED", "contract:" + c.id(),
                Map.of("tier", fromName, "unitPrice", c.unitPrice()), Map.of("tier", to.name(), "unitPrice", to.pricePerHit()),
                "Moved **" + c.ref() + "** from " + fromName + " to **" + to.name() + "** (" + price + ")");
        try {
            pings.getObject().withdraw(c.id());
        } catch (Exception e) {
            log.info("Couldn't withdraw old pings for {}: {}", c.ref(), e.getMessage());
        }
        try {
            threads.getObject().sendToRole(c.id(), to.roleId(), new EmbedBuilder().setColor(Panels.PRIVATE)
                    .setAuthor("CONTRACT " + c.ref())
                    .setTitle("🔀  Now " + to.name())
                    .setDescription(byLabel + " moved this contract from " + fromName + " to **" + to.name()
                            + "**. Hits from now on are billed at " + price + "; hits already made stay at the tier "
                            + "they were made under." + (released > 0 ? " Open claims are kept and their mercs have been told." : ""))
                    .build());
        } catch (Exception e) {
            log.info("Couldn't post the tier change in {}'s thread: {}", c.ref(), e.getMessage());
        }
        try {
            feed.getObject().contract(contracts.find(c.id()).orElse(c), "🔀", "moved to " + to.name(), "from " + fromName);
        } catch (Exception e) {
            log.info("Couldn't post the tier change for {} in the feed: {}", c.ref(), e.getMessage());
        }
        panels.ifAvailable(p -> p.refresh(c.id()));
        boards.ifAvailable(b -> Thread.ofVirtual().start(b::refresh));
        return new Outcome(true, c.ref() + " is now **" + to.name() + "**: " + price + " from now on. Hits already made "
                + "stay at " + fromName + "." + (released > 0 ? " " + released + (released == 1 ? " claimer was" : " claimers were")
                + " told; their claims are kept." : ""));
    }

    private static String money(long v) {
        return "$" + String.format("%,d", v);
    }
}
