package com.familyx.mercbot.contract;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.board.BoardService;
import com.familyx.mercbot.board.ContractStops;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.payment.InvoiceRepository;
import com.familyx.mercbot.payment.InvoiceRepository.Invoice;
import com.familyx.mercbot.payment.InvoiceService;
import com.familyx.mercbot.discord.Money;
import com.familyx.mercbot.request.Choices.Mode;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import net.dv8tion.jda.api.EmbedBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Puts a finished contract back to work with a new end time (or more hits). A final invoice nobody has
 * paid anything on is taken back, messages and all, and its hits go on the next one; an invoice with a
 * payment on it stays as it is. Attacks made while it was ended still don't count.
 */
@Service
public class ContractRestart {

    private static final Logger log = LoggerFactory.getLogger(ContractRestart.class);
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneOffset.UTC);

    public record Outcome(boolean ok, String message) { }

    private final ContractRepository contracts;
    private final InvoiceRepository invoices;
    private final InvoiceService invoiceService;
    private final ContractStops stops;
    private final AuditService audit;
    private final ResultsFeed feed;
    private final ContractThreads threads;
    private final ControlPanelService panels;
    private final ObjectProvider<ContractClock> clock;
    private final ObjectProvider<BoardService> boards;

    public ContractRestart(ContractRepository contracts, InvoiceRepository invoices, InvoiceService invoiceService,
                           ContractStops stops, AuditService audit, ResultsFeed feed, ContractThreads threads,
                           ControlPanelService panels, ObjectProvider<ContractClock> clock,
                           ObjectProvider<BoardService> boards) {
        this.contracts = contracts;
        this.invoices = invoices;
        this.invoiceService = invoiceService;
        this.stops = stops;
        this.audit = audit;
        this.feed = feed;
        this.threads = threads;
        this.panels = panels;
        this.clock = clock;
        this.boards = boards;
    }

    /** Ended or completed contracts; not Hit Me (no thread or invoice), nor ones that never ran. */
    public static boolean canRestart(Contract c) {
        return !c.mercMe() && ("COMPLETED".equals(c.status()) || "ENDED".equals(c.status()));
    }

    /** What a restart does to the contract's invoice, for the screen that asks first. */
    public String invoiceNote(Contract c) {
        List<Invoice> all = invoices.forContract(c.id());
        StringBuilder sb = new StringBuilder();
        long cleared = all.stream().filter(InvoiceRepository::clearable).mapToLong(Invoice::total).sum();
        if (cleared > 0) {
            sb.append("🧾 The unpaid invoice for **").append(Money.full(cleared)).append("** is cancelled and its messages "
                    + "are deleted. Those hits go on the next invoice.");
        } else if (contracts.finalPendingSince(c.id()).isPresent()) {
            sb.append("🧾 The final invoice hasn't gone out yet, so it won't be sent. Hits so far go on the next one.");
        }
        long kept = all.stream().filter(i -> !InvoiceRepository.clearable(i)).mapToLong(Invoice::total).sum();
        if (kept > 0) {
            sb.append(sb.isEmpty() ? "" : "\n").append("🧾 ").append(Money.full(kept)).append(" already invoiced ")
                    .append("(weekly, or with a payment on it) stays as it is. New hits go on a new invoice.");
        }
        return sb.isEmpty() ? "🧾 There's no invoice to clear." : sb.toString();
    }

    /**
     * @param end  the new end, or null for none (Duration contracts)
     * @param hits hits per target (Hit count contracts), else null
     */
    public Outcome restart(long contractId, Instant end, Integer hits, long by) {
        Contract c = contracts.find(contractId).orElse(null);
        if (c == null || !canRestart(c)) {
            return new Outcome(false, "That contract can't be restarted now.");
        }
        Instant now = Instant.now();
        if (c.mode() == Mode.HITS) {
            Integer least = contracts.fewestHitsDone(c.id());
            if (least == null) {
                return new Outcome(false, "It has no targets left to hit.");
            }
            if (hits == null || hits > 100 || hits <= least) {
                return new Outcome(false, "Hits per target should be from " + (least + 1) + " to 100: every target already has "
                        + least + ".");
            }
        } else if (end != null && !end.isAfter(c.startsAt() != null && c.startsAt().isAfter(now) ? c.startsAt() : now)) {
            return new Outcome(false, "The end has to be in the future, and after the start.");
        }
        // Never in the middle of an invoice being made, so none slips out for a contract that's running again.
        var done = invoiceService.whileNoneIssued(() -> invoices.restart(c.id(), end, c.mode() == Mode.HITS ? hits : null));
        if (done.isEmpty()) {
            return new Outcome(false, "The contract changed in the meantime. Try again.");
        }
        InvoiceRepository.Cleared cleared = done.get();
        stops.resumed(c.id());
        invoiceService.removePosted(cleared);
        String until = c.mode() == Mode.HITS ? hits + (hits == 1 ? " hit" : " hits") + " per target"
                : end == null ? "no end time" : "until " + SHOW.format(end) + " TCT";
        String bill = cleared.total() == 0 ? "" : " Unpaid invoice of " + Money.full(cleared.total()) + " cancelled.";
        audit.log(by, "CONTRACT_RESTARTED", "contract:" + c.id(), Map.of("status", c.status()),
                Map.of("status", "ACTIVE", "invoiceCleared", cleared.total()),
                "Restarted **" + c.ref() + "**: " + until + "." + bill);
        try {
            feed.contract(c, "🔄", "restarted by a Merc Manager", until);
            threads.sendTagged(c.id(), null, new EmbedBuilder().setColor(Panels.GOOD).setAuthor("CONTRACT " + c.ref())
                    .setTitle("🔄  " + c.ref() + " is running again")
                    .setDescription("A Merc Manager restarted this contract: **" + until + "**."
                            + (cleared.total() == 0 ? "" : "\n\n🧾 The invoice for **" + Money.full(cleared.total())
                            + "** has been cancelled, so please don't pay it. Those hits will be on your next invoice."))
                    .build(), null, null);
        } catch (Exception e) {
            log.info("Couldn't post the restart of {}: {}", c.ref(), e.getMessage());
        }
        panels.refresh(c.id());
        Thread.ofVirtual().start(() -> {
            clock.ifAvailable(ContractClock::tick); // announces it to the tier's mercs, as when it first started
            boards.ifAvailable(BoardService::refresh);
        });
        return new Outcome(true, "**" + c.ref() + "** is running again, " + until + "." + bill);
    }
}
