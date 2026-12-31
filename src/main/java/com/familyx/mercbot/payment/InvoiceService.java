package com.familyx.mercbot.payment;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.contract.ControlPanelService;
import com.familyx.mercbot.contract.ResultsFeed;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.Dms;
import com.familyx.mercbot.discord.Layout;
import com.familyx.mercbot.discord.Money;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.merc.MercRepository;
import com.familyx.mercbot.merc.MercRepository.DmPref;
import com.familyx.mercbot.payment.InvoiceRepository.Deposit;
import com.familyx.mercbot.payment.InvoiceRepository.Invoice;
import com.familyx.mercbot.payment.InvoiceRepository.Line;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.request.RequestRepositories;
import com.familyx.mercbot.settings.BotSettings;
import com.familyx.mercbot.settings.BotSettings.Payee;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.utils.FileUpload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Invoices and payments (scope doc 4.6, 6.3, 6.6): the invoice DM when a contract ends (and an
 * interim one each settlement period for contracts with no end), cards for leaders when a
 * matching deposit shows in faction news or an invoice goes overdue, and shares moving from
 * Pending to Owed once an invoice is paid in full.
 */
@Service
public class InvoiceService {

    private static final Logger log = LoggerFactory.getLogger(InvoiceService.class);
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM HH:mm").withZone(ZoneOffset.UTC);
    private static final String TRADE = "https://www.torn.com/trade.php#step=start&userID=";
    private static final String ATTACK_LOG = "https://www.torn.com/page.php?sid=attackLog&ID=";
    private static final int LINES_SHOWN = 3;
    /** Most options a Discord select menu can hold. */
    private static final int PICK_MAX = 25;

    private final InvoiceRepository invoices;
    private final ContractRepository contracts;
    private final RequestRepositories requesters;
    private final MercRepository mercs;
    private final BotSettings settings;
    private final Dms dms;
    private final ResultsFeed feed;
    private final ControlPanelService panels;
    private final AuditService audit;
    private final Layout layout;
    private final ObjectProvider<JDA> jda;

    private final ObjectProvider<com.familyx.mercbot.payout.PayoutService> payouts;
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProvider<com.familyx.mercbot.contract.ContractThreads> threads;
    @org.springframework.beans.factory.annotation.Autowired
    private PayeeChooser payeeChooser;
    private final ObjectProvider<com.familyx.mercbot.reputation.ReputationService> reputation;
    private final TransactionTemplate tx;

    public InvoiceService(InvoiceRepository invoices, ContractRepository contracts, RequestRepositories requesters,
                          MercRepository mercs, BotSettings settings, Dms dms, ResultsFeed feed,
                          ControlPanelService panels, AuditService audit, Layout layout, ObjectProvider<JDA> jda,
                          ObjectProvider<com.familyx.mercbot.payout.PayoutService> payouts,
                          ObjectProvider<com.familyx.mercbot.reputation.ReputationService> reputation,
                          TransactionTemplate tx) {
        this.tx = tx;
        this.reputation = reputation;
        this.payouts = payouts;
        this.invoices = invoices;
        this.contracts = contracts;
        this.requesters = requesters;
        this.mercs = mercs;
        this.settings = settings;
        this.dms = dms;
        this.feed = feed;
        this.panels = panels;
        this.audit = audit;
        this.layout = layout;
        this.jda = jda;
    }

    // ------------------------------------------------------------------ issuing

    /**
     * A Torn fight lasts at most 5 minutes, so an attack started before the end has finished by
     * then. A little over that covers the attack log catching up.
     */
    static final java.time.Duration LONGEST_FIGHT = java.time.Duration.ofSeconds(330);

    /**
     * The contract has ended (end time, all hits done, or End now). The final invoice waits until
     * every family faction's attack log has been read past the last moment a fight started before
     * the end could finish, so it never goes out short.
     */
    public void contractEnded(Contract c) {
        if (c.mercMe()) {
            return; // Hit Me: the requester pays the merc directly, nothing to invoice
        }
        contracts.setFinalPending(c.id());
        panels.refresh(c.id());
    }

    /** Called after each attack-log pass with the point every faction's log has been read up to. */
    public void issueReadyFinals(Instant readThrough) {
        for (Contract c : contracts.finalsReady(readThrough.minus(LONGEST_FIGHT),
                java.time.Duration.ofSeconds(settings.claimLockSeconds()))) {
            if (contracts.claimFinal(c.id())) {
                try {
                    issueFinal(c);
                } catch (Exception e) {
                    contracts.setFinalPending(c.id()); // try again next pass
                    log.warn("Final invoice for {} failed: {}", c.ref(), e.getMessage());
                }
            }
        }
    }

    /** Invoices every hit not yet invoiced. Nothing to pay → no invoice. */
    private void issueFinal(Contract c) {
        issue(c, "FINAL", null, Instant.now());
        if (c.test()) {
            return; // a test contract (scope doc 11.1) never touches reputation
        }
        try {
            reputation.getObject().completedIfDone(c.id()); // nothing left to pay: +completed (scope doc 6.5)
        } catch (Exception e) {
            log.warn("Reputation check for {} failed: {}", c.ref(), e.getMessage());
        }
    }

    /**
     * Interim invoices for contracts with no end, at the close of each settlement period (scope doc 4.6).
     * Runs hourly and only bills contracts with hits from before the latest period boundary that aren't
     * on an invoice yet, so it is safe to repeat and a run missed during a restart is caught up.
     */
    @Scheduled(cron = "0 5 * * * *", zone = "UTC")
    public void periodClose() {
        periodClose(Instant.now());
    }

    public void periodClose(Instant now) {
        boolean monthly = "MONTHLY".equals(settings.settlementPeriod());
        Instant boundary = lastPeriodStart(monthly, now);
        Instant periodStart = monthly
                ? boundary.atZone(ZoneOffset.UTC).minusMonths(1).toInstant()
                : boundary.minus(Duration.ofDays(7));
        for (long id : invoices.openEndedWithUninvoiced(boundary)) {
            try {
                contracts.find(id).ifPresent(c -> issue(c, "INTERIM", periodStart, now));
            } catch (Exception e) {
                log.warn("Interim invoice for contract {} failed: {}", id, e.getMessage());
            }
        }
    }

    /** Midnight UTC on the latest Monday (weekly) or 1st of the month (monthly) at or before {@code now}. */
    static Instant lastPeriodStart(boolean monthly, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        LocalDate start = monthly ? today.withDayOfMonth(1)
                : today.with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        return start.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    /** Runs this with no invoice being made meanwhile. */
    public synchronized <T> T whileNoneIssued(java.util.function.Supplier<T> work) {
        return work.get();
    }

    /** Deletes the Discord messages and cards of invoices a restart took back. */
    public void removePosted(InvoiceRepository.Cleared cleared) {
        cleared.cards().forEach(this::deleteCard);
        JDA api = jda.getIfAvailable();
        if (api == null || cleared.messages().isEmpty()) {
            return;
        }
        Long requester = contracts.find(cleared.contractId()).flatMap(c -> requesters.requester(c.requesterId()))
                .map(RequestRepositories.Requester::discordId).orElse(null);
        for (InvoiceRepository.PostedMessage m : cleared.messages()) {
            java.util.function.Consumer<Throwable> failed = e -> log.info("Couldn't delete a cancelled invoice's message: {}",
                    e.getMessage());
            try {
                if (m.dm()) {
                    if (requester != null) {
                        api.openPrivateChannelById(requester).flatMap(ch -> ch.deleteMessageById(m.messageId()))
                                .queue(null, failed);
                    }
                } else {
                    var thread = api.getThreadChannelById(m.channelId());
                    if (thread != null) {
                        thread.deleteMessageById(m.messageId()).queue(null, failed);
                    }
                }
            } catch (Exception e) {
                failed.accept(e);
            }
        }
    }

    private synchronized void issue(Contract c, String kind, Instant periodStart, Instant periodEnd) {
        if (c.mercMe()) {
            return;
        }
        if ("FINAL".equals(kind) && contracts.find(c.id()).map(Contract::open).orElse(true)) {
            return; // restarted just as its final invoice was due
        }
        List<Long> hitIds = invoices.uninvoicedHits(c.id());
        if (hitIds.isEmpty()) {
            panels.refresh(c.id());
            return;
        }
        long total = invoices.sumBilled(hitIds);
        long discount = invoices.discountOn(hitIds, c.id());
        Instant due = Instant.now().plus(Duration.ofHours(settings.paymentDueHours()));
        // Every payee is offered on the invoice (trade buttons with their status), so none is picked.
        long id = invoices.create(c.id(), kind, total, discount, null, null, due, periodStart, periodEnd, hitIds);
        Invoice inv = invoices.find(id).orElseThrow();
        deliver(c, inv, ok -> {
            if (!ok) {
                undelivered(c, inv, "invoice");
            }
        });
        if (settings.payees().isEmpty()) {
            log.warn("Invoice {} for {} has no payees to show: set payees in Settings → Payments", id, c.ref());
        }
        audit.log(null, "INVOICE_ISSUED", "invoice:" + id, null, Map.of("total", total, "kind", kind),
                ("INTERIM".equals(kind) ? "Interim invoice" : "Invoice") + " for **" + c.ref() + "**: " + Money.full(total));
        panels.refresh(c.id());
    }

    private MessageEmbed invoiceEmbed(Contract c, Invoice inv, List<Line> lines, List<Line> own) {
        Map<String, Long> byTier = new java.util.LinkedHashMap<>();
        lines.forEach(l -> byTier.merge(l.tier() == null ? "?" : l.tier(), 1L, Long::sum));
        String tiers = byTier.entrySet().stream().map(e -> e.getValue() + " " + e.getKey())
                .collect(java.util.stream.Collectors.joining(" · "));
        String how = settings.payees().isEmpty()
                ? "A Capacity X leader will tell you who to pay."
                : "Start a trade with **any of the payees below** and put **exactly " + Money.full(inv.total())
                + "** in it. 🟢 online · 🟠 idle · ⚫ offline: online is quickest.\n**Put `" + c.ref()
                + "` in the trade description** so we know which contract it's for.";
        StringBuilder preview = new StringBuilder("```\n");
        lines.stream().limit(LINES_SHOWN).forEach(l -> preview.append(line(l)).append('\n'));
        if (lines.size() > LINES_SHOWN) {
            preview.append("… ").append(lines.size() - LINES_SHOWN).append(" more in the spreadsheet below\n");
        }
        preview.append("```");
        EmbedBuilder eb = new EmbedBuilder().setColor(Panels.PRIVATE)
                .setAuthor(("INTERIM".equals(inv.kind()) ? "INTERIM INVOICE · " : "INVOICE · ") + c.ref() + " · "
                        + feed.targetName(c, contracts.targetCount(c.id())).toUpperCase())
                .setTitle("🧾  " + Money.full(inv.total()) + " to pay")
                .addField("✅  Hits", lines.size() + "\n-# " + tiers + Panels.GAP, true);
        if (inv.discountTotal() > 0) {
            eb.addField("🏷️  Discount", (c.discountPct() != null && c.discountPct().signum() > 0
                            ? c.discountPct().stripTrailingZeros().toPlainString() + "% off " : "On Gold hits ")
                    + "\n-# −" + Money.full(inv.discountTotal()) + Panels.GAP, true);
        }
        eb.addField("📅  Due", WHEN.format(inv.dueAt()) + " TCT\n-# within " + settings.paymentDueHours() + " h"
                        + Panels.GAP, true)
                .addField("💸  How to pay", how + "\n-# A Capacity X leader marks it paid once it's received.", false)
                .addField("", preview.toString(), false);
        if (!own.isEmpty()) {
            eb.addField("🤝  Own-faction hits · not billed", own.size() + (own.size() == 1 ? " hit" : " hits")
                    + " by mercs in " + c.targetFactionName() + " on their own faction. They're listed in the "
                    + "own-faction file below if you want to settle them inside your faction.", false);
        }
        return eb.build();
    }

    private static String line(Line l) {
        return WHEN.format(l.started()) + " · " + l.target() + " · " + (l.tier() == null ? "?" : l.tier())
                + (l.downgrade() == null ? "" : " (" + l.downgrade() + ")")
                + (l.hospSeconds() == null ? "" : " · " + hosp(l.hospSeconds())) + " · " + l.merc();
    }

    private static final DateTimeFormatter CSV_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC);

    /** Every hit on the invoice, one row each, for opening in a spreadsheet. */
    static String csv(List<Line> lines) {
        StringBuilder sb = new StringBuilder(
                "Time (TCT),Target,Target ID,Billed tier,Why billed at this tier,Hospital time,Merc,Amount,Attack log\n");
        for (Line l : lines) {
            sb.append(cell(CSV_TIME.format(l.started()))).append(',')
                    .append(cell(l.target())).append(',')
                    .append(l.targetId()).append(',')
                    .append(cell(l.tier() == null ? "" : l.tier())).append(',')
                    .append(cell(l.downgrade() == null ? "" : l.downgrade())).append(',')
                    .append(cell(l.hospSeconds() == null ? "" : hosp(l.hospSeconds()))).append(',')
                    .append(cell(l.merc())).append(',')
                    .append(l.billed()).append(',')
                    .append(cell(l.attackCode() == null ? "" : ATTACK_LOG + l.attackCode())).append('\n');
        }
        return sb.toString();
    }

    /** Own-faction hits on the invoice, for settling inside the faction. */
    static String ownFactionCsv(List<Line> lines) {
        StringBuilder sb = new StringBuilder("Time (TCT),Target,Target ID,Hospital time,Merc,Attack log\n");
        for (Line l : lines) {
            sb.append(cell(CSV_TIME.format(l.started()))).append(',')
                    .append(cell(l.target())).append(',')
                    .append(l.targetId()).append(',')
                    .append(cell(l.hospSeconds() == null ? "" : hosp(l.hospSeconds()))).append(',')
                    .append(cell(l.merc())).append(',')
                    .append(cell(l.attackCode() == null ? "" : ATTACK_LOG + l.attackCode())).append('\n');
        }
        return sb.toString();
    }

    private static String cell(String v) {
        if (v == null) {
            return "";
        }
        boolean quote = v.contains(",") || v.contains("\"") || v.contains("\n");
        return quote ? "\"" + v.replace("\"", "\"\"") + "\"" : v;
    }

    /** DMs the invoice and its spreadsheet to the requester; {@code done} says whether it got through. */
    private void deliver(Contract c, Invoice inv, java.util.function.Consumer<Boolean> done) {
        deliver(c, inv, null, done);
    }

    private void deliver(Contract c, Invoice inv, String line, java.util.function.Consumer<Boolean> done) {
        var requester = requesters.requester(c.requesterId());
        if (requester.isEmpty()) {
            done.accept(false);
            return;
        }
        List<Line> lines = invoices.lines(inv.id());
        List<Line> own = invoices.ownFactionLines(inv.id());
        MessageEmbed embed = invoiceEmbed(c, inv, lines, own);
        String name = c.ref() + ("INTERIM".equals(inv.kind()) ? "-interim-" + inv.id() : "");
        List<FileUpload> files = new java.util.ArrayList<>(List.of(
                FileUpload.fromData(csv(lines).getBytes(StandardCharsets.UTF_8), name + "-invoice.csv")));
        if (!own.isEmpty()) {
            files.add(FileUpload.fromData(ownFactionCsv(own).getBytes(StandardCharsets.UTF_8),
                    name + "-own-faction-hits.csv"));
        }
        if (c.test()) {
            // A test invoice (scope doc 11.1): no payees (they're real leaders); the tester marks it paid.
            threads.getObject().sendInvoice(c.id(), "🧪 Test invoice: nothing to pay.", embed, files, (m, dm) -> { },
                    done, ActionRow.of(Button.success(CustomId.of("testing", "paid", inv.id()), "Mark paid (test)")
                            .withEmoji(Emoji.fromUnicode("🧪"))));
            return;
        }
        threads.getObject().sendInvoice(c.id(), line, embed, files, (m, dm) -> payeeButtons.track(inv.id(), m, dm),
                done, payeeButtons.rows().toArray(new ActionRow[0]));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private PayeeButtons payeeButtons;

    /**
     * A copy of the invoice for the requester, paid or not (they may not have got it in time): always by
     * DM, and in the contract thread too while it exists. Unpaid copies carry the payee buttons.
     */
    public boolean resendCopy(long invoiceId, long by) {
        Invoice inv = invoices.find(invoiceId).orElseThrow();
        Contract c = contracts.find(inv.contractId()).orElseThrow();
        var requester = requesters.requester(c.requesterId());
        if (requester.isEmpty()) {
            return false;
        }
        boolean paid = "PAID".equals(inv.status());
        List<Line> lines = invoices.lines(inv.id());
        List<Line> own = invoices.ownFactionLines(inv.id());
        MessageEmbed embed = invoiceEmbed(c, inv, lines, own);
        if (paid) {
            embed = new EmbedBuilder(embed).setColor(Panels.GOOD)
                    .setTitle("✅  " + Money.full(inv.total()) + " · paid" + (inv.paidAt() == null ? ""
                            : " " + WHEN.format(inv.paidAt()) + " TCT"))
                    .clearFields().addField("", "A copy of your invoice. Nothing more to pay.", false)
                    .build();
        }
        String name = c.ref() + ("INTERIM".equals(inv.kind()) ? "-interim-" + inv.id() : "");
        java.util.function.Supplier<List<FileUpload>> files = () -> {
            List<FileUpload> f = new java.util.ArrayList<>(List.of(
                    FileUpload.fromData(csv(lines).getBytes(StandardCharsets.UTF_8), name + "-invoice.csv")));
            if (!own.isEmpty()) {
                f.add(FileUpload.fromData(ownFactionCsv(own).getBytes(StandardCharsets.UTF_8), name + "-own-faction-hits.csv"));
            }
            return f;
        };
        ActionRow[] rows = paid ? new ActionRow[0] : payeeButtons.rows().toArray(new ActionRow[0]);
        java.util.concurrent.CompletableFuture<Boolean> dmDone = new java.util.concurrent.CompletableFuture<>();
        dms.send(requester.get().discordId(), embed, files.get(), m -> {
            if (!paid) {
                payeeButtons.track(inv.id(), m, true);
            }
        }, dmDone::complete, rows);
        JDA api = jda.getIfAvailable();
        if (api != null && c.threadId() != null && api.getThreadChannelById(c.threadId()) != null) {
            threads.getObject().sendInvoice(c.id(), "📄 A copy of this invoice, as asked for.", embed, files.get(),
                    (m, dm) -> {
                        if (!paid) {
                            payeeButtons.track(inv.id(), m, dm);
                        }
                    }, null, rows);
        }
        boolean ok;
        try {
            ok = dmDone.get(15, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            ok = false;
        }
        audit.log(by, "INVOICE_COPY_SENT", "invoice:" + invoiceId, null, Map.of("dm", ok),
                "Sent a copy of the " + (paid ? "paid " : "") + "invoice for **" + c.ref() + "** to the requester"
                        + (ok ? "" : " (the DM didn't get through)"));
        return ok;
    }

    // ------------------------------------------------------------------ invoice not delivered

    /** Kept a week at most; an hour once a retry gets through. */
    static final Duration UNDELIVERED_KEEP = Duration.ofDays(7);
    static final Duration DELIVERED_KEEP = Duration.ofHours(1);

    /** The requester couldn't be DMed: one card per invoice in the leaders channel. */
    private void undelivered(Contract c, Invoice inv, String what) {
        if (c.test() || invoices.undeliveredCard(inv.id()).isPresent()) {
            return; // already showing
        }
        Long card = postCard(undeliveredEmbed(c, invoices.find(inv.id()).orElse(inv), what, null),
                undeliveredRow(c, inv.id()));
        if (card != null) {
            invoices.setUndeliveredCard(inv.id(), card, Instant.now().plus(UNDELIVERED_KEEP));
        }
    }

    private MessageEmbed undeliveredEmbed(Contract c, Invoice inv, String what, String note) {
        String who = requesters.requester(c.requesterId()).map(r -> r.name() + " [" + r.tornId() + "]").orElse("the requester");
        return new EmbedBuilder().setColor(Panels.BAD).setAuthor("INVOICE NOT DELIVERED")
                .setTitle("📭  " + c.ref() + " · " + Money.full(inv.due()))
                .setDescription("The bot couldn't DM the " + what + " to **" + who + "**. They may have turned off DMs "
                        + "or left the server. It's still due " + WHEN.format(inv.dueAt()) + " TCT and will go overdue "
                        + "as normal." + (note == null ? "" : "\n\n" + note))
                .build();
    }

    private static ActionRow undeliveredRow(Contract c, long invoiceId) {
        return ActionRow.of(
                Button.primary(CustomId.of("pay", "resend", invoiceId), "Try again").withEmoji(Emoji.fromUnicode("🔁")),
                Button.secondary(CustomId.of("reqs", "open", c.requesterId()), "Open requester")
                        .withEmoji(Emoji.fromUnicode("👤")),
                Button.secondary(CustomId.of("pay", "handled", invoiceId), "Handled").withEmoji(Emoji.fromUnicode("✔️")));
    }

    /** Try again: resends the invoice; the card turns green and goes in an hour, or says it failed again. */
    public void resend(long invoiceId, long by) {
        Invoice inv = invoices.find(invoiceId).orElseThrow();
        Contract c = contracts.find(inv.contractId()).orElseThrow();
        Optional<Long> card = invoices.undeliveredCard(invoiceId);
        deliver(c, inv, ok -> {
            String at = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC).format(Instant.now());
            if (ok) {
                audit.log(by, "INVOICE_RESENT", "invoice:" + invoiceId, null, null,
                        "Resent the invoice for **" + c.ref() + "** to the requester");
                card.ifPresent(id -> {
                    editCard(id, new EmbedBuilder().setColor(Panels.GOOD).setAuthor("INVOICE NOT DELIVERED")
                            .setTitle("✅  " + c.ref() + " · delivered on retry")
                            .setDescription("-# Sent " + at + " TCT by <@" + by + ">. This card deletes itself in 1 hour.")
                            .build(), List.of());
                    invoices.setUndeliveredCard(invoiceId, id, Instant.now().plus(DELIVERED_KEEP));
                });
            } else {
                card.ifPresent(id -> editCard(id, undeliveredEmbed(c, inv, "invoice",
                        "-# Tried again at " + at + " TCT by <@" + by + ">: still couldn't DM them."),
                        List.of(undeliveredRow(c, invoiceId))));
            }
        });
    }

    /** Handled, or the invoice was paid: the card goes now. */
    public void clearUndelivered(long invoiceId) {
        invoices.undeliveredCard(invoiceId).ifPresent(this::deleteCard);
        invoices.setUndeliveredCard(invoiceId, null, null);
    }

    @Scheduled(fixedDelay = 5 * 60_000, initialDelay = 180_000)
    public void tidyUndeliveredCards() {
        try {
            for (InvoiceRepository.CardDue d : invoices.undeliveredCardsDue()) {
                deleteCard(d.cardId());
                invoices.setUndeliveredCard(d.invoiceId(), null, null);
            }
        } catch (Exception e) {
            log.warn("Couldn't tidy undelivered-invoice cards: {}", e.getMessage());
        }
    }

    private void editCard(long messageId, MessageEmbed embed, List<ActionRow> rows) {
        JDA api = jda.getIfAvailable();
        if (api == null) {
            return;
        }
        layout.get(Layout.CH_LEADERS).map(api::getTextChannelById).ifPresent(ch ->
                ch.editMessageEmbedsById(messageId, embed).setComponents(rows).queue(null, ignored -> { }));
    }

    // ------------------------------------------------------------------ deposits and payments

    /** A deposit into the mercs pool appeared in faction news: card for leaders if it matches an invoice. */
    public void depositSpotted(Deposit d) {
        List<Invoice> matches = invoices.openWithDue(d.amount());
        String when = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC).format(d.at()) + " TCT";
        if (matches.isEmpty()) {
            unmatched(d.newsId(), d.amount(), "By " + d.actorName() + " at " + when + ".");
            return;
        }
        if (matches.size() > 1) {
            // Several invoices are for exactly this amount: the trade description says which.
            Card card = pickCard(d.newsId(), d.amount(), matches, "PAYMENT SPOTTED",
                    "By " + d.actorName() + " at " + when + ". " + matches.size()
                            + " open invoices are for exactly this amount. Pick the one in the trade description.");
            invoices.linkDeposit(d.newsId(), null, postCard(card.embed(), card.rows()));
            return;
        }
        Invoice inv = matches.get(0);
        Contract c = contracts.find(inv.contractId()).orElse(null);
        if (c == null) {
            return;
        }
        Long card = postCard(new EmbedBuilder().setColor(Panels.LEADER).setAuthor("PAYMENT SPOTTED")
                        .setTitle("💰  " + c.ref() + " · " + Money.full(d.amount()))
                        .setDescription(d.actorName() + " added **" + Money.full(d.amount()) + "** to **"
                                + settings.poolAccountName() + "** at " + when + ". That matches " + c.ref()
                                + "'s invoice exactly.")
                        .build(),
                ActionRow.of(Button.success(CustomId.of("pay", "confirm", d.newsId()), "Confirm paid")
                                .withEmoji(Emoji.fromUnicode("✅")),
                        Button.secondary(CustomId.of("pay", "other", d.newsId()), "Not this invoice")
                                .withEmoji(Emoji.fromUnicode("✖️"))));
        invoices.linkDeposit(d.newsId(), inv.id(), card);
    }

    /** A card's look: the embed and its rows. */
    public record Card(MessageEmbed embed, ActionRow[] rows) { }

    /**
     * A deposit that doesn't exactly match any invoice (a part payment, or a mix): a card where a
     * Capacity X leader picks the contract it's for (the requester puts the reference in the trade).
     */
    private void unmatched(String newsId, long amount, String by) {
        Card card = otherInvoices(newsId, amount, by);
        if (card != null) {
            invoices.linkDeposit(newsId, null, postCard(card.embed(), card.rows()));
        }
    }

    /** The "pick the contract" card over every open invoice; null when nothing is owed. */
    public Card otherInvoices(String newsId, long amount, String by) {
        List<Invoice> open = invoices.openNearest(amount, PICK_MAX);
        if (open.isEmpty()) {
            return null; // nothing is owed, so it isn't an invoice payment
        }
        int all = invoices.openCount();
        return pickCard(newsId, amount, open, "DEPOSIT TO MATCH", (by == null ? "" : by + " ")
                + "It doesn't match an open invoice exactly. Pick the contract it's for: the requester was asked "
                + "to put the reference in the trade description."
                + (all > open.size() ? "\n-# Showing the " + open.size() + " of " + all + " open invoices nearest this "
                + "amount. If it's for another, record it from **Invoices → Mark paid** and set this one aside." : ""));
    }

    private Card pickCard(String newsId, long amount, List<Invoice> list, String author, String text) {
        net.dv8tion.jda.api.components.selections.StringSelectMenu.Builder pick =
                net.dv8tion.jda.api.components.selections.StringSelectMenu.create(CustomId.of("pay", "pick", newsId))
                        .setPlaceholder("Pick the contract it's for…");
        for (Invoice inv : list.subList(0, Math.min(list.size(), PICK_MAX))) { // Discord allows 25 options
            contracts.find(inv.contractId()).ifPresent(c -> pick.addOption(
                    trim(c.ref() + " · " + feed.targetName(c, contracts.targetCount(c.id())), 100),
                    Long.toString(inv.id()),
                    trim(Money.full(inv.due()) + " due" + ("PARTIAL".equals(inv.status()) ? " (part paid)" : "")
                            + " · since " + WHEN.format(inv.createdAt()) + " TCT", 100),
                    Emoji.fromUnicode("🧾")));
        }
        return new Card(new EmbedBuilder().setColor(Panels.LEADER).setAuthor(author)
                .setTitle("💰  " + Money.full(amount) + " added to " + settings.poolAccountName())
                .setDescription(text).build(),
                new ActionRow[] {ActionRow.of(pick.build()),
                        ActionRow.of(Button.secondary(CustomId.of("pay", "not", newsId), "Not an invoice payment")
                                .withEmoji(Emoji.fromUnicode("✖️")))});
    }

    private static String trim(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    /**
     * Re-issues an unpaid invoice: picks the payee again (whoever's been on Torn most recently) and
     * posts the invoice in the thread once more, saying it replaces the earlier one. Same hits, total
     * and due time.
     */
    public synchronized Invoice reissue(long invoiceId, long by) {
        Invoice before = invoices.find(invoiceId).orElseThrow();
        if (!"OPEN".equals(before.status()) || before.amountPaid() > 0) {
            throw new IllegalStateException("only an unpaid invoice can be re-issued");
        }
        Contract c = contracts.find(before.contractId()).orElseThrow();
        Invoice inv = before;
        deliver(c, inv, "🔄 This invoice has been re-issued and replaces the earlier one.", ok -> {
                    if (!ok) {
                        undelivered(c, inv, "invoice");
                    }
                });
        audit.log(by, "INVOICE_REISSUED", "invoice:" + invoiceId, null, null,
                "Re-issued the invoice for **" + c.ref() + "**");
        return inv;
    }

    /** What happened when a leader tried to record a payment. */
    public enum PayOutcome {
        RECORDED,
        /** Someone else already confirmed or set aside this deposit. */
        DEPOSIT_ALREADY_HANDLED,
        /** The invoice was paid in full before this payment could be recorded. */
        INVOICE_ALREADY_PAID
    }

    public record PayResult(PayOutcome outcome, Invoice invoice) {
        public boolean recorded() {
            return outcome == PayOutcome.RECORDED;
        }
    }

    /**
     * A Capacity X leader confirmed a spotted deposit against an invoice. Claiming the deposit and
     * adding the payment happen together: if either has already happened, nothing changes.
     */
    public PayResult confirmDeposit(String newsId, long invoiceId, long amount, long leader) {
        Invoice before = invoices.find(invoiceId).orElseThrow();
        PayResult result = tx.execute(status -> {
            if (!invoices.claimDeposit(newsId, "CONFIRMED", invoiceId)) {
                return new PayResult(PayOutcome.DEPOSIT_ALREADY_HANDLED, null);
            }
            Optional<Invoice> paid = invoices.pay(invoiceId, amount, newsId, leader);
            if (paid.isEmpty()) {
                status.setRollbackOnly(); // leave the deposit unhandled so it can go to another invoice
                return new PayResult(PayOutcome.INVOICE_ALREADY_PAID, invoices.find(invoiceId).orElse(null));
            }
            return new PayResult(PayOutcome.RECORDED, paid.get());
        });
        if (result.recorded()) {
            announcePayment(before, result.invoice(), amount, leader);
        }
        return result;
    }

    /** A leader typed in a payment by hand (no news entry behind it). */
    public PayResult payByHand(long invoiceId, long amount, long leader) {
        PayResult r = pay(invoiceId, amount, null, leader);
        if (r.recorded() && depositCheck != null) {
            depositCheck.marked(invoiceId, amount, leader);
        }
        return r;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DepositCheck depositCheck;

    /** Records a payment; refused, with nothing changed, if the invoice is already paid or the news entry already counted. */
    public PayResult pay(long invoiceId, long amount, String newsId, long leader) {
        Invoice before = invoices.find(invoiceId).orElseThrow();
        Optional<Invoice> paid = invoices.pay(invoiceId, amount, newsId, leader);
        if (paid.isEmpty()) {
            return new PayResult(PayOutcome.INVOICE_ALREADY_PAID, invoices.find(invoiceId).orElse(null));
        }
        announcePayment(before, paid.get(), amount, leader);
        return new PayResult(PayOutcome.RECORDED, paid.get());
    }

    /** Audit, thread message, reputation, shares Pending → Owed and card tidy-up after a recorded payment. */
    private void announcePayment(Invoice before, Invoice inv, long amount, long leader) {
        long invoiceId = inv.id();
        Contract c = contracts.find(inv.contractId()).orElseThrow();
        audit.log(leader, "PAYMENT_RECORDED", "invoice:" + invoiceId, Map.of("paid", before.amountPaid()),
                Map.of("paid", inv.amountPaid(), "status", inv.status()),
                "Recorded " + Money.full(amount) + " for **" + c.ref() + "** (" + inv.status().toLowerCase() + ")");
        String author = "INVOICE · " + c.ref() + " · " + feed.targetName(c, contracts.targetCount(c.id())).toUpperCase();
        threads.getObject().sendTagged(c.id(), null, "PAID".equals(inv.status())
                ? new EmbedBuilder().setColor(Panels.GOOD).setAuthor(author).setTitle("✅  Paid in full · thank you")
                .setDescription(Money.full(inv.amountPaid()) + " received. Nothing more to pay on this invoice.").build()
                : new EmbedBuilder().setColor(Panels.WARN).setAuthor(author).setTitle("🧾  Part payment received")
                .setDescription(Money.full(inv.amountPaid()) + " of " + Money.full(inv.total()) + " received. **"
                        + Money.full(inv.due()) + "** still to pay.").build(), null, null);
        if ("PAID".equals(inv.status()) && !c.test()) {
            // The guarded update means only one caller ever moves an invoice to PAID.
            reputation.getObject().paid(c, inv);
            sharesNowOwed(c, inv);
            if (inv.overdueCardId() != null) {
                deleteCard(inv.overdueCardId());
            }
            clearUndelivered(inv.id());
        }
        panels.refresh(c.id());
    }

    private void sharesNowOwed(Contract c, Invoice inv) {
        Map<Long, Long> owed = invoices.sharesOwed(inv.id());
        String target = feed.targetName(c, contracts.targetCount(c.id())).toUpperCase();
        owed.forEach((mercId, amount) -> mercs.findByTorn(mercId).filter(m -> m.dmPref() != DmPref.OFF)
                .ifPresent(m -> {
                    int n = invoices.hitsOn(inv.id(), mercId);
                    dms.send(m.discordId(), com.familyx.mercbot.discord.Dms.Clean.when("SHARES_OWED", "invoice:" + inv.id() + ":merc:" + mercId),
                            new EmbedBuilder().setColor(Panels.GOOD)
                            .setAuthor(c.ref() + " · " + target + " · PAID")
                            .setTitle("💰  " + Money.full(amount) + " now owed to you")
                            .setDescription("The requester has paid. Your shares from " + n + (n == 1 ? " hit" : " hits")
                                    + " move from Pending to **Owed** until your faction credits them.")
                            .build());
                }));
        try {
            payouts.getObject().sharesOwed(); // settles per contract, and updates the payouts embeds
        } catch (Exception e) {
            log.warn("Couldn't update payouts after {} was paid: {}", c.ref(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ overdue

    @Scheduled(fixedDelay = 15 * 60_000, initialDelay = 120_000)
    public void overdue() {
        for (Invoice inv : invoices.overdueUnreminded()) {
            try {
                reputation.getObject().overdue(inv);
                remind(inv, true);
            } catch (Exception e) {
                log.warn("Overdue reminder for invoice {} failed: {}", inv.id(), e.getMessage());
            }
        }
    }

    /** DMs the requester a reminder; the first time, also posts the overdue card for leaders. */
    public void remind(Invoice inv, boolean withCard) {
        Contract c = contracts.find(inv.contractId()).orElseThrow();
        var requester = requesters.requester(c.requesterId());
        threads.getObject().sendInvoice(c.id(), null,
                new EmbedBuilder().setColor(Panels.WARN)
                .setAuthor("REMINDER · " + c.ref() + " · " + feed.targetName(c, contracts.targetCount(c.id())).toUpperCase())
                .setTitle("⏰  " + Money.full(inv.due()) + " is overdue")
                .setDescription("This invoice was due " + WHEN.format(inv.dueAt()) + " TCT. "
                        + (settings.payees().isEmpty() ? "A Capacity X leader will tell you who to pay."
                        : "Start a trade with any of the payees below and put it in, with `" + c.ref()
                        + "` in the trade description."))
                .build(), List.of(), (m, dm) -> payeeButtons.track(inv.id(), m, dm), ok -> {
                    if (!ok) {
                        undelivered(c, inv, "overdue reminder");
                    }
                }, payeeButtons.rows().toArray(new ActionRow[0]));
        Long card = null;
        if (withCard) {
            long daysLate = Math.max(1, Duration.between(inv.dueAt(), Instant.now()).toDays());
            card = postCard(new EmbedBuilder().setColor(Panels.LEADER).setAuthor("INVOICE OVERDUE")
                            .setTitle("⏰  " + c.ref() + " · " + Money.full(inv.due()) + " · " + daysLate
                                    + (daysLate == 1 ? " day late" : " days late"))
                            .setDescription("Requester: **" + requester.map(r -> r.name() + " [" + r.tornId() + "]")
                                    .orElse("unknown") + "** · reminded " + WHEN.format(Instant.now()) + " TCT")
                            .build(),
                    ActionRow.of(Button.secondary(CustomId.of("pay", "remind", inv.id()), "Remind again")
                                    .withEmoji(Emoji.fromUnicode("🔔")),
                            Button.secondary(CustomId.of("pay", "mark", inv.id()), "Mark paid…")
                                    .withEmoji(Emoji.fromUnicode("✏️")),
                            Button.secondary(CustomId.of("reqs", "open", c.requesterId()), "Open requester")
                                    .withEmoji(Emoji.fromUnicode("👤"))));
        }
        invoices.reminded(inv.id(), card);
    }

    // ------------------------------------------------------------------ helpers

    private Long postCard(MessageEmbed embed, ActionRow... rows) {
        JDA api = jda.getIfAvailable();
        TextChannel ch = api == null ? null : layout.get(Layout.CH_LEADERS).map(api::getTextChannelById).orElse(null);
        if (ch == null) {
            return null;
        }
        try {
            // Every invoice card needs someone to act (chase, check, match), so Merc Managers are tagged.
            return ch.sendMessage(com.familyx.mercbot.discord.Tags.managers()).setEmbeds(embed).setComponents(rows)
                    .setAllowedMentions(com.familyx.mercbot.discord.Tags.ROLES).complete().getIdLong();
        } catch (Exception e) {
            log.warn("Couldn't post a card in the leaders channel: {}", e.getMessage());
            return null;
        }
    }

    public void deleteCard(long messageId) {
        JDA api = jda.getIfAvailable();
        if (api == null) {
            return;
        }
        layout.get(Layout.CH_LEADERS).map(api::getTextChannelById)
                .ifPresent(ch -> ch.deleteMessageById(messageId).queue(null, ignored -> { }));
    }

    private static String hosp(int seconds) {
        long m = seconds / 60;
        return m < 60 ? m + "m" : (m / 60) + "h " + (m % 60) + "m";
    }
}
