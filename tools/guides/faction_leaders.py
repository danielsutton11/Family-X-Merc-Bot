"""Merc Bot guide - Faction leaders.pdf"""
from guidekit import build

blocks = [
    ("h1", "1. Your part in the Merc Bot"),
    ("p", "Each Family X faction's leaders look after two things for their own faction: <b>keys</b>, so the bot can "
          "read your faction's attacks and news, and <b>payouts</b>, crediting your mercs once the money arrives. You "
          "use <b>Keys</b> in the leader panel's <b>Open…</b> dropdown in #merc-management, and your faction's embed "
          "in #merc-payouts."),
    ("p", "Running contracts, approvals, settings and reports is for Merc Managers. If you pick one of their options, "
          "you'll see \"Only Merc Managers can use this.\""),

    ("h1", "2. Keys"),
    ("p", "The bot reads each faction's attack log (to see hits) and faction news (to see payments and credits) using "
          "that faction's leader keys. Each faction needs at least 2 healthy keys; with fewer, attack tracking and "
          "payment checks for your faction stall, and your members can't sign up as mercs until the keys are there."),
    ("ol", [
        "Leader panel → Open… → Keys → add your key.",
        "Use a Limited key with faction API access. The bot checks it's linked to your Discord account, comes from "
        "a family faction, and can read faction news.",
        "The Keys view shows each faction's healthy key count and battle-stats status. Your key is stored encrypted "
        "and never shown back.",
        "<b>Re-check keys</b> checks your keys with Torn straight away, for example after fixing a key's access, "
        "instead of waiting for the daily check. A key that works again counts as healthy at once.",
    ]),
    ("table", ["Alert", "When", "What to do"], [
        ["KEY PROBLEM card in #merc-management (tags your faction's leader role)",
         "A faction drops below 2 healthy keys", "Add a working key"],
        ["DM to you", "Torn rejects one of your keys (checked daily, and whenever it's used)",
         "Fix it on Torn, then Re-check keys; or replace it in Keys. A key still broken after 7 days is removed"],
    ], [0.34, 0.33, 0.33]),
    ("p", "If you leave the Discord, your leader keys are removed straight away, and Merc Managers get a note."),
    ("p", "If your faction's keys stop working, contracts that end still wait for your attack log before the final "
          "invoice goes out, so no hit is missed. The invoice is sent once a working key is added."),

    ("h1", "3. Your payouts embed"),
    ("p", "In <b>#merc-payouts</b>, each family faction has its own embed showing what its mercs are owed and "
          "credited, and its settlement status. Only your faction's leaders (and Merc Managers) can use your embed's "
          "buttons."),
    ("table", ["Share stage", "Meaning"], [
        ["Pending", "The requester hasn't paid yet"],
        ["Owed", "Paid in, ready for you to credit"],
        ["Credited", "Added to the merc's faction balance"],
    ], [0.25, 0.75]),
    ("h2", "Crediting your mercs"),
    ("ol", [
        "Press <b>Generate payout string</b>. You get [[playerId,amount],…] for your faction's mercs only, ready for "
        "your payment script. The amounts are frozen; anything owed later goes in the next string. Until it's "
        "finished, the button reads Show payout string.",
        "Run the string through your faction's payment script.",
        "Within about 5 minutes the bot sees each credit in your faction news, marks that line Credited and DMs the "
        "merc. The string closes once every line is done.",
    ]),
    ("table", ["Button", "Use it when"], [
        ["Mark credited…", "You paid a merc in a way the bot can't see. Pick who; they get the DM."],
        ["Mark all credited", "You paid everyone by hand. Asks to confirm first."],
        ["Cancel this string", "You won't use it. Uncredited lines go back to Owed for the next string."],
    ], [0.3, 0.7]),
    ("p", "Generate is greyed out when nothing is ready to pay."),

    ("h1", "4. Settlement with Capacity X"),
    ("p", "Requesters pay into Capacity X's mercs pool. Capacity X then passes each other faction its mercs' total. "
          "For factions other than Capacity X, owed shares can only be paid out once that money has arrived:"),
    ("table", ["Step", "Who", "What happens"], [
        ["Owed", "–", "Capacity X owes your faction its mercs' total for the period"],
        ["Sent", "A Capacity X leader", "Sends the money to your faction's receiver and presses Mark sent. Your "
                                        "leader role is pinged in #merc-payouts with the amount."],
        ["Received", "You", "Whoever received it deposits it into your faction vault. Then press Mark received in "
                            "your embed. The ping is deleted, and you can generate your payout string."],
    ], [0.15, 0.25, 0.6]),
    ("p", "How often this happens is a Merc Manager setting: per contract, weekly (Monday 00:00 TCT) or monthly."),

    ("h1", "5. Capacity X leaders only"),
    ("p", "Payments land in Capacity X's mercs pool, so Capacity X leaders record them and settle with the other "
          "factions. Other faction leaders get \"Only Capacity X leaders can handle payments.\""),
    ("h2", "Recording a payment"),
    ("p", "Requesters trade any payee on the invoice (each is a Trade button with a coloured circle: "
          "green online, orange idle, black offline). The payee adds the money to the mercs pool account. Then a Capacity X leader marks "
          "it paid: Leader panel → Open… → Invoices &amp; payouts → the invoice → <b>Mark paid…</b> (part payments "
          "too), or Mark paid… on its overdue card. The bot no longer spots or matches payments itself."),
    ("note", "Every payment marked paid is checked against deposits into the mercs pool account: one within 10% of "
             "the amount, from an hour before it was marked to an hour after. If none arrives, the bot owner is told "
             "privately."),
    ("table", ["Card in #merc-management", "When", "Buttons"], [
        ["INVOICE OVERDUE", "Unpaid at the due time (48 hours)",
         "Remind again · Mark paid… (including part payments) · Open requester"],
        ["INVOICE NOT DELIVERED", "The invoice or a reminder couldn't be posted or DMed",
         "Try again · Open requester · Handled"],
    ], [0.27, 0.35, 0.38]),
    ("p", "Cards tidy themselves up: overdue cards go once the invoice is paid. An undelivered card turns green and "
          "is deleted an hour after a retry gets through, goes straight away on Handled or payment, and after 7 days "
          "at most."),
    ("p", "On an invoice in Invoices &amp; payouts you can also <b>Re-issue</b> it (unpaid only: posts it in the thread "
          "again with every payee's button) or <b>Resend a copy</b> (paid or not: DMed to the requester, and posted in "
          "the contract thread if it's still there)."),
    ("h2", "Settling with a faction"),
    ("p", "In Capacity X's embed in #merc-payouts, pick the faction in <b>Settle with a faction…</b>, send the total to "
          "that faction's receiver (they deposit it into their own vault), then press <b>Mark sent</b>. That faction's "
          "leaders are pinged to mark it received. To pay a faction before the period closes, pick its <b>settle "
          "now</b> line in the same menu: what it's owed so far becomes a settlement straight away, and anything owed "
          "later goes into the next one. Capacity X's own mercs need no settlement: their shares are ready as soon as "
          "invoices are paid."),
]

if __name__ == "__main__":
    print(build("Merc Bot guide - Faction leaders.pdf", "Guide for faction leaders", "Guide for faction leaders",
                "Keys, payouts and settlement for your faction, plus payments for Capacity X leaders.",
                "leaders of each Family X faction who aren't Merc Managers. The last section is for Capacity X "
                "leaders.", blocks))
