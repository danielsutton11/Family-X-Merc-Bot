"""Merc Bot guide - Payments.pdf"""
from guidekit import build

blocks = [
    ("h1", "1. The money path at a glance"),
    ("p", "Every requester payment goes to one place: Capacity X's <b>mercs pool account</b>. From there each merc's "
          "share reaches them through their own faction: Capacity X credits its own mercs directly, and passes every "
          "other faction its mercs' total so that faction's leaders can credit them."),
    ("table", ["#", "Who", "Step"], [
        ["1", "Requester", "Gets the invoice in their contract thread, and trades the total to any payee"],
        ["2", "Payee", "A Capacity X leader: adds the money to the \"mercs\" balance in Capacity X"],
        ["3", "Capacity X leader", "Marks the invoice paid in the bot"],
        ["4", "Bot", "Checks the deposit reached the mercs pool account; shares now Owed"],
        ["5a", "Capacity X leaders", "Credit Capacity X's own mercs with a payout string"],
        ["5b", "Capacity X leader", "Sends each other faction its mercs' total (settlement)"],
        ["6", "That faction's leaders", "Deposit it in the vault, mark it received, credit their mercs"],
    ], [0.07, 0.25, 0.68]),
    ("p", "The bot never moves money itself. It keeps the books, checks deposits and credits in faction news, and "
          "tells each person what to do next. Everything below is what happens at each step, who does it, and what "
          "the bot shows."),

    ("h1", "2. Step by step"),
    ("table", ["#", "Who", "What happens", "What the bot shows"], [
        ["1", "Requester", "The contract ends. About 6 minutes later (once every hit is in Torn's attack log) they get "
                           "one invoice. They trade the total to <b>any payee</b>, with the contract number (e.g. "
                           "C-0143) in the trade description.",
         "Invoice in the contract thread with total, due time (48 h), a spreadsheet of hits, and a Trade button for "
         "every payee: a green circle for online, orange for idle, black for offline, online first. Kept up to date about every minute until paid."],
        ["2", "Payee (a Capacity X leader)", "Receives the trade, then adds the same amount to the mercs pool "
                                            "account's money balance in Capacity X.", "Nothing yet."],
        ["3", "Capacity X leader", "Marks it paid: Invoices &amp; payouts → the invoice → Mark paid… (or on its "
                                   "overdue card). Part payments too.",
         "Requester gets \"Paid in full\" (or \"Part payment received\"). Reputation updated. Payee buttons removed."],
        ["4", "Bot", "Reads Capacity X's news every 5 minutes for money into the mercs pool account. A payment marked "
                     "paid should be matched by a deposit within 10% of it, from an hour before to an hour after.",
         "Nothing when it matches. If no deposit arrives within the hour, the bot owner is told privately."],
        ["5", "Bot", "Each merc's share was worked out when the hit was accepted: the billed amount less the 1% "
                     "faction cut, split between the mercs who earned it. Now the invoice is paid, those shares are "
                     "released.",
         "Each merc's share moves Pending → Owed; mercs get a \"Now owed to you\" DM. Payouts embeds update."],
        ["6a", "Capacity X leaders", "Capacity X mercs' shares are ready straight away. Generate payout string in "
                                     "Capacity X's embed, run it through the payment script. Capacity X's string ends "
                                     "with one extra line taking the same total off the mercs pool account, since "
                                     "that's where the requesters' payments are held.",
         "Within about 5 minutes each credit is matched in Capacity X news: line Credited, merc DMed."],
        ["6b", "Bot, then a Capacity X leader", "At the end of the settlement period, the bot works out what each "
                                                "other faction's mercs are owed. A Capacity X leader sends the total to "
                                                "that faction's receiver, then presses Mark sent. To pay before the "
                                                "period closes, pick the faction's settle now line in Settle with a "
                                                "faction…: what's owed so far becomes a settlement straight away.",
         "Settlement shows Owed, then Sent. The faction's leader role is pinged in #merc-payouts with the amount."],
        ["7", "That faction's leaders", "Whoever received it deposits it into their faction vault. Then: Mark "
                                        "received, then Generate payout string and run it through their payment "
                                        "script.",
         "Within about 5 minutes each credit is matched in their faction news: line Credited, merc DMed "
         "(\"Credited\")."],
    ], [0.06, 0.17, 0.42, 0.35]),
    ("p", "Need the invoice again? Invoices &amp; payouts → the invoice → <b>Resend a copy</b> sends it to the "
          "requester by DM, and in the contract thread if it's still there, paid or not."),

    ("h1", "3. The settlement period"),
    ("p", "Settings → Payments → Settlement period decides how often Capacity X settles with the other factions. The "
          "bot checks every hour."),
    ("table", ["Setting", "When a settlement opens", "Suits"], [
        ["Per contract", "As soon as a contract's last invoice is paid", "Low volume, or testing"],
        ["Weekly", "Monday 00:00 TCT, for the week just gone", "Regular volume"],
        ["Monthly", "The 1st, 00:00 TCT, for the month just gone", "Few, larger transfers"],
    ], [0.2, 0.5, 0.3]),
    ("p", "A settlement covers only shares that were Owed (requester paid) when the period closed. Anything paid later "
          "goes in the next one. Capacity X's own mercs are never part of a settlement."),

    ("h1", "4. What each faction needs set up"),
    ("h2", "Capacity X (receives every payment)"),
    ("table", ["Needed", "Why", "Where"], [
        ["Mercs pool account", "The one account requesters' money is added to. Deposits are checked against payments "
                               "marked paid.", "Settings → Payments (Torn ID and name of the \"mercs\" member)"],
        ["Payees", "The leaders requesters trade with. Every invoice shows each of them as a Trade button with their "
                   "Torn status. Each needs a Discord account linked to Torn.", "Settings → Payments → Payees"],
        ["2+ leader keys with faction API access", "To read Capacity X's news (deposits in, credits to its mercs) "
                                                   "and its attack log.", "Leader panel → Open… → Keys"],
        ["Leader role", "Only Capacity X leaders can mark payments and settlements sent.", "Settings → Factions"],
        ["A payment script for payout strings", "Takes [[playerId,amount],…] and adds each amount to that member's "
                                                "faction balance; a negative amount takes it off (used for the mercs "
                                                "pool account line).", "Capacity X's own tool"],
        ["Money to settle with", "The pool's balance funds both Capacity X's payouts and the transfers to other "
                                 "factions.", "Capacity X vault"],
    ], [0.25, 0.48, 0.27]),
    ("h2", "Every other family faction"),
    ("table", ["Needed", "Why", "Where"], [
        ["Listed as a family faction", "So its members can sign up as mercs, and it gets its own payouts embed.",
         "Settings → Factions"],
        ["Leader role", "Only that faction's leaders can use its payouts embed and mark settlements received; the "
                        "role is pinged when money is sent.", "Settings → Factions"],
        ["2+ leader keys with faction API access", "To read its attack log (its mercs' hits) and its news (credits "
                                                   "to its mercs). Without them, hits from its mercs aren't seen and "
                                                   "final invoices wait.", "Leader panel → Open… → Keys"],
        ["Someone to receive and deposit it", "Capacity X sends the settlement to someone in the faction, who "
                                              "deposits it into their faction vault. The payout string then credits "
                                              "members' faction balances from there.",
         "Agreed with Capacity X; the faction's Torn vault"],
        ["A payment script (or credit by hand)", "Runs the payout string. Leaders can instead credit by hand and use "
                                                 "Mark credited….", "The faction's own tool"],
        ["Access to #merc-payouts and #merc-management", "Its embed and settlement pings are in #merc-payouts; the "
                                                         "leader panel and its Keys option in #merc-management.",
         "Discord channel permissions"],
    ], [0.25, 0.48, 0.27]),
    ("h2", "Mercs"),
    ("p", "A merc is paid by their own faction, into their faction balance. They need to be in a Family X faction "
          "(checked at sign-up and daily); a merc who leaves the family is removed from the service."),

    ("h1", "5. When something doesn't line up"),
    ("table", ["Situation", "What to do"], [
        ["The requester paid a different amount", "Mark paid… with what was actually received: a part payment leaves "
                                                  "the rest due, and the thread shows what's left."],
        ["A payment was marked paid but nothing went into the mercs account", "The bot owner gets a private alert an "
                                                                              "hour after it was marked. Check with the "
                                                                              "payee and the leader who marked it."],
        ["Invoice unpaid at the due time", "The requester gets a reminder in their thread and an INVOICE OVERDUE card "
                                           "appears. After 7 days unpaid: −25 reputation and a blacklist suggestion."],
        ["The requester didn't get the invoice", "Resend a copy on the invoice (DM, and the thread if it's still "
                                                 "there). If it couldn't be posted at all, an INVOICE NOT DELIVERED "
                                                 "card has Try again."],
        ["A credit wasn't picked up", "Credits are matched by exact amount to a line of an open payout string, within "
                                      "about 5 minutes. If it was paid another way, use Mark credited…."],
        ["A faction's news can't be read", "Its credits can't be matched and its mercs' hits aren't seen. KEY PROBLEM "
                                           "card: add a working leader key with faction API access."],
        ["A payout string won't be used", "Cancel this string: uncredited lines go back to Owed for the next one."],
    ], [0.38, 0.62]),

    ("h1", "6. Who sees what"),
    ("table", ["Where", "What"], [
        ["The requester's contract thread", "Invoice with payee buttons, reminders, part-payment notes, \"Paid in "
                                            "full\" (by DM if the thread has gone, and copies sent with Resend a copy)"],
        ["#merc-management", "INVOICE OVERDUE and INVOICE NOT DELIVERED cards; Leader panel → Open… → Invoices &amp; "
                             "payouts for the full picture, Mark paid…, Re-issue and Resend a copy"],
        ["#merc-payouts", "One embed per faction: pending, owed and credited totals, settlement status, payout string "
                          "buttons; settlement pings"],
        ["Mercs' DMs", "\"Now owed to you\" when the invoice is marked paid; \"Credited\" when it reaches their "
                       "faction balance"],
        ["#merc-audit", "Every payment marked, invoice copy sent, settlement sent and received, and credit, with who "
                        "did it"],
        ["The bot owner's DMs", "A payment marked paid with no matching deposit after an hour"],
    ], [0.3, 0.7]),
]

if __name__ == "__main__":
    print(build("Merc Bot guide - Payments.pdf", "Guide to payments", "Guide to payments",
                "How a requester's payment becomes every merc's share, across all the family factions.",
                "Capacity X leaders, every faction's leaders, and Merc Managers.", blocks))
