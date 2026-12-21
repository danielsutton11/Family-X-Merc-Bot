package com.familyx.mercbot.discord.handlers;

import com.familyx.mercbot.audit.AuditService;
import com.familyx.mercbot.board.TargetRepository;
import com.familyx.mercbot.board.TargetRepository.BoardTarget;
import com.familyx.mercbot.contract.TestContracts;
import com.familyx.mercbot.discord.Access;
import com.familyx.mercbot.discord.CustomId;
import com.familyx.mercbot.discord.InteractionHandler;
import com.familyx.mercbot.discord.Layout;
import com.familyx.mercbot.discord.Panels;
import com.familyx.mercbot.discord.Screen;
import com.familyx.mercbot.discord.SettingsMenu;
import com.familyx.mercbot.discord.setup.SetupService;
import com.familyx.mercbot.hit.HitService;
import com.familyx.mercbot.payment.InvoiceRepository;
import com.familyx.mercbot.payment.InvoiceService;
import com.familyx.mercbot.request.ContractRepository;
import com.familyx.mercbot.request.ContractRepository.Contract;
import com.familyx.mercbot.settings.BotSettings;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.components.selections.StringSelectMenu;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.GenericComponentInteractionCreateEvent;
import net.dv8tion.jda.api.events.interaction.component.StringSelectInteractionEvent;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Test contracts (scope doc 11.1).
 * <ul>
 *   <li>Settings → Testing (Merc Managers): who the testers are, the #merc-test channel, and Delete
 *       test contracts.</li>
 *   <li>Simulate hit (testers): a made-up hit on a test contract's target, opened from its control panel.</li>
 *   <li>Mark paid (test) (testers): on a test invoice in the test thread.</li>
 * </ul>
 */
@Component
public class TestingHandler implements InteractionHandler {

    private final BotSettings settings;
    private final Access access;
    private final AuditService audit;
    private final TestContracts tests;
    private final SetupService setup;
    private final ContractRepository contracts;
    private final TargetRepository targets;
    private final HitService hits;
    private final InvoiceRepository invoices;
    private final InvoiceService invoiceService;
    private final Layout layout;

    public TestingHandler(BotSettings settings, Access access, AuditService audit, TestContracts tests,
                          SetupService setup, ContractRepository contracts, TargetRepository targets, HitService hits,
                          InvoiceRepository invoices, InvoiceService invoiceService, Layout layout) {
        this.settings = settings;
        this.access = access;
        this.audit = audit;
        this.tests = tests;
        this.setup = setup;
        this.contracts = contracts;
        this.targets = targets;
        this.hits = hits;
        this.invoices = invoices;
        this.invoiceService = invoiceService;
        this.layout = layout;
    }

    @Override
    public String action() {
        return "testing";
    }

    /** Each sub checks its own: settings are Merc Manager only, simulate and mark paid are tester only. */
    @Override
    public Access.Level access() {
        return Access.Level.ANYONE;
    }

    private static boolean testerSub(String sub) {
        return "sim".equals(sub) || "simpick".equals(sub) || "simgo".equals(sub) || "paid".equals(sub);
    }

    private boolean allowed(GenericComponentInteractionCreateEvent event, String sub) {
        boolean ok = testerSub(sub) ? settings.isTester(event.getUser().getIdLong())
                : event.getMember() != null && access.isMercManager(event.getMember());
        if (!ok) {
            event.reply(testerSub(sub) ? "Only testers can do that." : "Only Merc Managers can change testing.")
                    .setEphemeral(true).queue();
        }
        return ok;
    }

    @Override
    public void button(ButtonInteractionEvent event, CustomId id) {
        act(event, id);
    }

    @Override
    public void act(GenericComponentInteractionCreateEvent event, CustomId id) {
        if (!allowed(event, id.sub())) {
            return;
        }
        long user = event.getUser().getIdLong();
        switch (id.sub()) {
            case "remove" -> {
                long who = Long.parseLong(id.arg(0));
                List<Long> list = new ArrayList<>(settings.testers());
                if (list.remove(who)) {
                    settings.set(BotSettings.TESTERS, list, user);
                    audit.log(user, "SETTING_CHANGED", "settings:testers", null, list, "Removed tester <@" + who + ">");
                }
                var hook = Screen.deferInPlace(event);
                sync(event);
                screen("✅ <@" + who + "> is no longer a tester.").show(hook);
            }
            case "sync" -> {
                var hook = Screen.deferInPlace(event);
                SetupService.Report r = sync(event);
                screen(r == null || r.problems().isEmpty() ? "✅ #merc-test is up to date."
                        : "⚠️ " + String.join(" ", r.problems())).show(hook);
            }
            case "wipe" -> screen(null, true).show(event);
            case "wipeyes" -> {
                var hook = Screen.deferInPlace(event);
                int n = tests.deleteAll(user);
                screen(n == 0 ? "There were no test contracts." : "🗑️ Deleted " + n + " test contract" + (n == 1 ? "" : "s") + ".")
                        .show(hook);
            }
            case "sim" -> simScreen(Long.parseLong(id.arg(0)), null, null, null).show(event);
            case "simgo" -> {
                long contractId = Long.parseLong(id.arg(0));
                long row = Long.parseLong(id.arg(1));
                long merc = Long.parseLong(id.arg(2));
                boolean stricken = "1".equals(id.arg(3));
                var hook = Screen.deferInPlace(event);
                Contract c = contracts.find(contractId).orElse(null);
                String result = c == null ? "❌ That contract is gone." : hits.simulate(c, row, merc, stricken);
                simScreen(contractId, row, merc, result).show(hook);
            }
            case "paid" -> {
                long invoiceId = Long.parseLong(id.arg(0));
                var inv = invoices.find(invoiceId).orElse(null);
                Contract c = inv == null ? null : contracts.find(inv.contractId()).orElse(null);
                if (c == null || !c.test()) {
                    event.reply("Only test invoices can be marked paid here.").setEphemeral(true).queue();
                    return;
                }
                event.deferEdit().queue();
                if (inv.due() > 0) {
                    invoiceService.pay(invoiceId, inv.due(), null, user);
                }
                event.getHook().editOriginalComponents().queue(); // the button goes once it's paid
            }
            default -> screen(null).show(event);
        }
    }

    @Override
    public void entitySelect(EntitySelectInteractionEvent event, CustomId id) {
        if (!allowed(event, id.sub())) {
            return;
        }
        long user = event.getUser().getIdLong();
        List<Long> list = new ArrayList<>(settings.testers());
        List<String> added = new ArrayList<>();
        for (var u : event.getMentions().getUsers()) {
            if (!u.isBot() && !list.contains(u.getIdLong())) {
                list.add(u.getIdLong());
                added.add("<@" + u.getId() + ">");
            }
        }
        var hook = Screen.deferInPlace(event);
        if (!added.isEmpty()) {
            settings.set(BotSettings.TESTERS, list, user);
            audit.log(user, "SETTING_CHANGED", "settings:testers", null, list, "Added tester " + String.join(", ", added));
            sync(event);
        }
        screen(added.isEmpty() ? null : "✅ Added " + String.join(", ", added) + ". They can see #merc-test now.").show(hook);
    }

    @Override
    public void stringSelect(StringSelectInteractionEvent event, CustomId id) {
        if (!allowed(event, id.sub())) {
            return;
        }
        String v = event.getValues().isEmpty() ? "" : event.getValues().getFirst();
        if ("rm".equals(id.sub())) {
            long who = Long.parseLong(v);
            long user = event.getUser().getIdLong();
            List<Long> list = new ArrayList<>(settings.testers());
            var hook = Screen.deferInPlace(event);
            String name = displayName(who);
            if (list.remove(who)) {
                settings.set(BotSettings.TESTERS, list, user);
                audit.log(user, "SETTING_CHANGED", "settings:testers", null, list, "Removed tester " + name);
                sync(event);
            }
            screen("✅ " + name + " is no longer a tester.").show(hook);
            return;
        }
        if ("simpick".equals(id.sub())) {
            // args: contract, row, merc, which ("t" or "m")
            long contractId = Long.parseLong(id.arg(0));
            Long row = "-".equals(id.arg(1)) ? null : Long.parseLong(id.arg(1));
            Long merc = "-".equals(id.arg(2)) ? null : Long.parseLong(id.arg(2));
            if ("t".equals(id.arg(3))) {
                row = Long.parseLong(v);
            } else {
                merc = Long.parseLong(v);
            }
            simScreen(contractId, row, merc, null).show(event);
        }
    }

    private SetupService.Report sync(GenericComponentInteractionCreateEvent event) {
        return event.getGuild() == null ? null : setup.syncTesting(event.getGuild());
    }

    // ------------------------------------------------------------------ screens

    private Screen screen(String notice) {
        return screen(notice, false);
    }

    private Screen screen(String notice, boolean confirmWipe) {
        List<Long> testers = settings.testers();
        int count = tests.count();
        String channel = layout.get(Layout.CH_TEST).map(ch -> "<#" + ch + ">").orElse("not made yet (run setup)");
        String body = (notice == null ? "" : notice + "\n\n")
                + "Testers can tick **🧪 Test contract** when they request a contract, here or in the war panel script. "
                + "A test contract shows only on the test board in " + channel + ", pings and DMs nobody, can't be "
                + "claimed by mercs, and no real hit counts on it. Use **Simulate hit** on its control panel instead.\n"
                + "-# Test hits and invoices never reach payouts, reputation, stats or the leaderboard. Each test "
                + "contract is deleted 24 hours after it ends.\n\n"
                + "**Testers:** " + (testers.isEmpty() ? "none yet" : String.join(", ",
                testers.stream().map(t -> "<@" + t + ">").toList())) + "\n"
                + "**Test contracts:** " + count + Panels.GAP;
        List<ActionRow> rows = new ArrayList<>();
        rows.add(ActionRow.of(EntitySelectMenu.create(CustomId.of("testing", "add"), EntitySelectMenu.SelectTarget.USER)
                .setPlaceholder("Add testers…").setRequiredRange(1, 10).build()));
        if (confirmWipe) {
            rows.add(ActionRow.of(
                    Button.danger(CustomId.of("testing", "wipeyes"), "Yes, delete all " + count + " test contracts"),
                    Button.secondary(CustomId.of("testing", "view"), "Keep them")));
        } else {
            if (!testers.isEmpty()) {
                // Testers by their Discord name: picking one takes them off the list.
                StringSelectMenu.Builder rm = StringSelectMenu.create(CustomId.of("testing", "rm")).setPlaceholder("Remove a tester…");
                for (Long t : testers.stream().limit(25).toList()) {
                    rm.addOption(cut(displayName(t)), Long.toString(t), null, Emoji.fromUnicode("➖"));
                }
                rows.add(ActionRow.of(rm.build()));
            }
            List<Button> buttons = new ArrayList<>();
            buttons.add(Button.secondary(CustomId.of("testing", "sync"), "Fix #merc-test").withEmoji(Emoji.fromUnicode("🔧")));
            buttons.add(Button.danger(CustomId.of("testing", "wipe"), "Delete test contracts").withDisabled(count == 0)
                    .withEmoji(Emoji.fromUnicode("🗑️")));
            rows.add(ActionRow.of(buttons.subList(0, Math.min(5, buttons.size()))));
        }
        rows.add(SettingsMenu.groups("testing"));
        return new Screen(new EmbedBuilder().setColor(Panels.LEADER).setAuthor("SETTINGS").setTitle("🧪  Testing")
                .setDescription(body).build(), rows);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<net.dv8tion.jda.api.JDA> jda;
    @org.springframework.beans.factory.annotation.Autowired
    private com.familyx.mercbot.config.BotProperties props;

    /** A tester's name in the server (nickname, else Discord name); "User 1234" if they can't be found. */
    private String displayName(long id) {
        try {
            var api = jda.getIfAvailable();
            var guild = api == null ? null : api.getGuildById(props.guildId());
            if (guild != null) {
                var m = guild.getMemberById(id);
                if (m == null) {
                    m = guild.retrieveMemberById(id).complete();
                }
                if (m != null) {
                    return m.getEffectiveName();
                }
            }
        } catch (Exception e) {
            // not in the server any more
        }
        String s = Long.toString(id);
        return "User …" + s.substring(Math.max(0, s.length() - 4));
    }

    private Screen simScreen(long contractId, Long row, Long merc, String notice) {
        Contract c = contracts.find(contractId).orElse(null);
        EmbedBuilder eb = new EmbedBuilder().setColor(0xA78BFA).setTitle("🧪  Simulate hit");
        if (c == null || !c.test()) {
            return Screen.of(eb.setDescription("Only test contracts take simulated hits.").build());
        }
        eb.setAuthor("CONTRACT " + c.ref());
        List<BoardTarget> rows = targets.forContract(c.id());
        List<HitService.SimMerc> mercs = hits.simulateMercs();
        StringSelectMenu.Builder t = StringSelectMenu.create(CustomId.of("testing", "simpick", c.id(),
                dash(row), dash(merc), "t")).setPlaceholder("Target…");
        for (BoardTarget b : rows.stream().limit(25).toList()) {
            String left = b.hitsRequired() == null ? b.hitsDone() + " hits" : b.hitsDone() + "/" + b.hitsRequired() + " hits";
            t.addOption(cut((b.name() == null ? "#" + b.tornId() : b.name()) + " [" + b.tornId() + "]"),
                    Long.toString(b.id()), left, null);
        }
        if (row != null && rows.stream().anyMatch(b -> b.id() == row)) {
            t.setDefaultValues(Long.toString(row));
        }
        StringSelectMenu.Builder m = StringSelectMenu.create(CustomId.of("testing", "simpick", c.id(),
                dash(row), dash(merc), "m")).setPlaceholder("Merc who hits…");
        for (HitService.SimMerc s : mercs.stream().limit(25).toList()) {
            m.addOption(cut(s.name()), Long.toString(s.tornId()));
        }
        if (merc != null && mercs.stream().anyMatch(s -> s.tornId() == merc)) {
            m.setDefaultValues(Long.toString(merc));
        }
        boolean ready = row != null && merc != null;
        List<ActionRow> out = new ArrayList<>();
        if (!rows.isEmpty()) {
            out.add(ActionRow.of(t.build()));
        }
        if (!mercs.isEmpty()) {
            out.add(ActionRow.of(m.build()));
        }
        out.add(ActionRow.of(
                Button.primary(CustomId.of("testing", "simgo", c.id(), dash(row), dash(merc), "0"), "Simulate hit")
                        .withDisabled(!ready),
                Button.secondary(CustomId.of("testing", "simgo", c.id(), dash(row), dash(merc), "1"), "Simulate Stricken hit")
                        .withDisabled(!ready)));
        String body = (notice == null ? "" : notice + "\n\n")
                + "A made-up hit goes through the same steps as a real one: billing, the claim, the results line, "
                + "the control panel and the invoice. Nobody is paid and no stats change."
                + (rows.isEmpty() ? "\n\n❌ This contract has no targets." : "")
                + (mercs.isEmpty() ? "\n\n❌ There are no signed-up mercs to pick." : "");
        return new Screen(eb.setDescription(body).build(), out);
    }

    private static String dash(Long v) {
        return v == null ? "-" : Long.toString(v);
    }

    private static String cut(String s) {
        return s.length() <= 100 ? s : s.substring(0, 99) + "…";
    }
}
