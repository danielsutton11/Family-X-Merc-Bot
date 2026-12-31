"""Merc Bot guide - Requesters.pdf"""
from guidekit import build

blocks = [
    ("h1", "1. What the Merc Bot does for you"),
    ("p", "The Merc Bot lets you pay Family X mercs to hit players for you. You ask privately, get an instant "
          "quote, and the bot does the rest: it puts your targets in front of the right mercs, checks every hit "
          "against Torn's attack log, and sends you one invoice when the contract ends. You only pay for hits "
          "that meet what you asked for."),
    ("p", "Everything after your first click happens in private messages that only you can see, and in your "
          "contract's private thread. Nobody else sees what you asked for, and you're never named in public "
          "channels. The bot only DMs you when it has to: an invoice copy you asked for, or anything for a contract "
          "whose thread has gone."),

    ("h1", "2. Before you start"),
    ("ul", [
        "The <b>Verified</b> role in the Family X Discord, with your Torn account linked to Discord.",
        "Money in Torn to pay the invoice when the contract ends.",
    ]),

    ("h1", "3. The request panel"),
    ("p", "Go to <b>#merc-requests</b>. The panel shows each tier's price and four buttons:"),
    ("table", ["Button", "What it does"], [
        ["New Contract", "The normal way to ask for hits (next section)."],
        ["Hit Me", "You become the target, for example to get yourself hospitalised. Always Gold, one hit (you can "
                   "change the hits on the quote). Goes straight to the quote and is live as soon as you accept. There's no "
                   "thread or invoice: pay the merc who hits you directly in Torn (they'll message you). Says so if "
                   "no Gold mercs are around."],
        ["Repeat Previous", "Pick one of your last 5 contracts. You get a fresh quote with the same choices at today's "
                        "prices, and it points out anything that changed."],
        ["Help", "A private guide to the options and tiers."],
    ], [0.3, 0.7]),

    ("h1", "4. Making a request"),
    ("p", "Three steps, all in one private message. Everything is filled in for you, so change only what you need."),
    ("h2", "Step 1: what do you need?"),
    ("table", ["Button", "What it's for"], [
        ["Protect Faction", "Hospitalize members of your own faction so a war enemy can't hit them. Only if "
                            "you're in a faction."],
        ["Attack Faction", "Any faction. Your war enemy is filled in if your faction has a ranked war; enter "
                           "another faction's ID, profile link or name to change it."],
        ["Attack Player/s", "Up to 25 player IDs or profile links, and the hits on each player."],
    ], [0.3, 0.7]),
    ("h2", "Step 2: targets"),
    ("p", "For Protect Faction and Attack Faction, one dropdown asks who the mercs should hit:"),
    ("table", ["Option", "What it means"], [
        ["Selected Members Pre-War, All Members After Start",
         "Protect Faction only, while your war is still to come, and picked for you then. Only the members you "
         "pick are targets until the war starts; from then on, every member who meets your conditions is."],
        ["All Members", "Every member, the whole time. The default otherwise."],
        ["Selected Only", "Only the members you pick, the whole time."],
    ], [0.36, 0.64]),
    ("p", "If you choose a Selected option, <b>Next: pick members</b> opens up to four alphabetical lists of 25 to "
          "tick members from. With All Members you go straight to the times."),
    ("p", "A box then asks for the start and end times, in TCT and UK format (for example 12/12/2026 18:00). "
          "They're filled in:"),
    ("ul", [
        "<b>Protect Faction</b> with a war coming starts 1 hour before the war, or now if that's already passed.",
        "<b>Your own war enemy</b> before the war: from 1 hour before the war until it starts.",
        "<b>Everything else</b> starts now.",
        "Contracts end <b>48 hours after they start</b> unless you change it. If you type a later start here, check the end too. Leave End blank for no end.",
    ]),
    ("p", "Attack Player/s and Hit Me skip this step."),
    ("h2", "Step 3: the quote"),
    ("p", "The quote shows your targets, tier, attack type, times or hits, the conditions, any discount and the "
          "price. Everything is filled in for you. It's valid for 10 minutes."),
    ("table", ["On the quote", "What it does"], [
        ["Tier ▾", "<b>Bronze</b>, <b>Silver</b> or <b>Gold</b>: the service level. Higher tiers mean stronger "
                   "mercs and longer hospital times, at a higher price. Help explains each one."],
        ["Attack ▾", "<b>Hospitalize</b> or <b>Mug</b>. Shown for Attack Player/s, and for Attack Faction with no "
                     "war or against your own war enemy; everywhere else it's decided for you (below)."],
        ["Protect them / Hit them ▾", "Only for a faction at war with someone else: protect them during their war "
                                      "(Hospitalize), or hit them before it (Mug)."],
        ["Conditions", "The conditions (below), and the times or hits."],
        ["Accept · Back · Cancel", "Accept places the contract. Back goes to the previous step."],
    ], [0.3, 0.7]),
    ("p", "The attack type is fixed for Protect Faction and Hit Me (Hospitalize). Your war enemy before the war starts "
          "on Mug, and you can change it. You can also change it once the contract is running."),
    ("h2", "Conditions"),
    ("p", "These decide which hits count. Players they rule out are hidden from the mercs, and hits on them are "
          "never billed."),
    ("table", ["Condition", "Choices"], [
        ["Status", "<b>Anyone</b>, <b>Only online</b>, or <b>Only if away</b> for a number of minutes."],
        ["Revivable", "Hit or Skip. On Gold, a revivable target is billed at the Silver price."],
        ["Early discharge", "Hit or Skip (Hospitalize only)."],
        ["Players abroad", "Hit (mercs fly out to them) or Skip. Players in the air can't be attacked until they "
                           "land."],
    ], [0.36, 0.64]),
    ("h2", "Some requests are refused"),
    ("p", "The quote tells you exactly why if a request can't go ahead. For example: a target in a protected "
          "faction, or a target in Family X when you're not in the family."),

    ("h1", "5. Approval"),
    ("p", "When you accept, the contract goes live straight away if you're in a Family X faction, or if your "
          "reputation score is 70 or more. Otherwise a Merc Manager approves it first. You're told in your "
          "contract's thread either way: \"approved and live\", or the reason it was turned down."),

    ("h1", "6. Your contract thread"),
    ("p", "As soon as you accept a quote, the contract gets a private thread in <b>#merc-contract-threads</b>. You "
          "and the Merc Managers are tagged in it, which adds you, along with the mercs of your contract's tier. Only the "
          "people in the thread can see it."),
    ("p", "Use it for questions, priorities or anything else about the contract. Everything about your contract "
          "is posted there: approval, your invoice, payment notes, reminders, and notes when a war contract switches "
          "to every member or the start time or members change. Your control panel always sits at the bottom."),

    ("h1", "7. Your control panel"),
    ("p", "Your <b>control panel</b> is the last message in your contract thread and updates itself. When people "
          "talk in the thread, it moves back to the bottom once things go quiet for a minute. It shows the hits so "
          "far, the bill so far, how many targets are on the boards and the conditions. Everything you can change is "
          "under <b>Manage contract ▾</b>. Merc Managers can use it too, and the thread says when they change something."),
    ("p", "Not sure what an option does? Press <b>Help</b> under the menu. It shows a short guide to every "
          "option and how to pay, and only you can see it."),
    ("p", "Once the contract is over and everything is paid, the bot says so in the thread and deletes it 72 "
          "hours later. If it ended with no hits, there's nothing to pay and the thread goes within about 30 "
          "minutes. Copy anything you want to keep before then."),
    ("table", ["Manage contract ▾", "What it does"], [
        ["Pause / Resume", "Takes your targets off the boards, or puts them back. Attacks started in the first 60 seconds of "
                            "a pause still count (mercs may be mid-attack); later ones are rejected."],
        ["Hit specific member", "Allows one hit on a member your conditions hide: pick them from the lists, or press "
                                "Enter ID, name or link. They show on the board marked Override. On a contract below Gold "
                                "you then choose a <b>standard hit</b> (your tier and price) or a <b>Stricken hit</b>: "
                                "shown to Gold mercs only and billed at the Gold price (your Gold discount applies), "
                                "or at your tier if it's made without Stricken. If nobody hits them within 2 hours, the "
                                "override is removed and your thread is told: ask again if you still need it."],
        ["Remove override…", "Takes back a one-off hit that hasn't been used yet. Only shows when there is one."],
        ["Choose members…", "Faction contracts only. The same dropdown as when you requested (All Members, Selected "
                            "Only and, on Protect Faction with a war coming, Selected Members Pre-War, All Members "
                            "After Start), then the member lists for the Selected options, then <b>Save</b>. Price "
                            "and discount don't change."],
        ["Change conditions", "Status, revivable, early discharge, players abroad, hit count or end time. Applies "
                              "to later hits, with no approval needed."],
        ["Change tier…", "Move a live or paused contract to another tier. Hits from then on are billed at the new "
                         "tier's current price (your discount only applies on Gold); hits already made stay at the "
                         "tier they were made under. The targets move to the new tier's board and its mercs are "
                         "tagged in your thread. Not for Hit Me."],
        ["Change attack type…", "Switch a live or paused contract between Hospitalize and Mug. Attacks started from "
                                "then on have to match the new type; hits already made still count and the price stays "
                                "the same. Its mercs are tagged in your thread. Not for Hit Me or contracts that "
                                "protect a faction."],
        ["Change start time", "Only before the contract starts. Enter a new start (TCT, e.g. 12/12/2026 18:00), or "
                              "<b>now</b>. The end moves by the same amount, so it runs just as long, unless "
                              "it ends when a war starts. Once it's started, use Pause instead."],
        ["Delegate control…", "Share control with members of your faction who are in our Discord: tick them in the "
                              "list and press <b>Save</b>. They're added to the thread and can do everything on the "
                              "panel except payment; the invoice stays in your name. Untick someone to take control "
                              "back. Not listed? They need to be in your faction and to join our Discord first."],
        ["End now", "Ends the contract. Attacks started in the next 60 seconds still count. The invoice follows a few minutes later. Ended by mistake? Ask in your thread: a "
                    "Merc Manager can restart it."],
        ["Cancel", "Only before the first accepted hit. Nothing is billed."],
    ], [0.3, 0.7]),
    ("p", "<b>Ending soon:</b> when a third of a contract's time is left (about 16 hours on a 48-hour contract), you and "
          "your delegates are tagged in the thread, with a <b>Change end time</b> button if you need longer. If you "
          "change the end, you're told again before the new one."),
    ("p", "There's a second dropdown, <b>Manage attacks ▾</b>, for Merc Managers only. Think a hit was wrongly "
          "rejected, or missed? Say so in your thread and they can check it."),

    ("h1", "8. Your invoice"),
    ("p", "When the contract ends (its end time, its last hit, or End now), the panel's Invoice box says \"Final "
          "invoice in a few minutes\". The bot waits until every attack that started before the end has reached "
          "Torn's attack log, usually about 6 minutes, so you get one invoice with every hit on it. There are no "
          "follow-up invoices."),
    ("p", "The invoice is posted in your contract thread, tagging you, and shows:"),
    ("ul", [
        "every hit: merc, target, time, the tier it was billed at (and why, if lower), and a link to the attack log;",
        "any discount, and the total;",
        "the due time (48 hours), and a <b>Trade</b> button for each payee with a circle for whether they're "
        "online (green), idle (orange) or offline (black) on Torn (kept up to date until you've paid; online payees are on the left);",
        "a spreadsheet of every hit, attached.",
    ]),
    ("note", "<b>To pay:</b> trade the total to any of the payees on the invoice (an online one is quickest) and put "
             "the contract number (e.g. C-0143) in the trade description. A Capacity X leader marks it paid and "
             "\"Paid in full\" is posted in your thread. You can pay in parts: the thread shows what's left each time."),
    ("p", "Lost your invoice, or didn't get it in time? Ask in your thread: a Merc Manager can send you a copy by "
          "DM, even after it's paid."),
    ("p", "If it's not paid by the due time, a reminder with the payee buttons is posted in your thread. If your contract has no end "
          "time, you get an interim invoice each week (Monday 00:00 TCT) for the hits so far."),

    ("h1", "9. What you're billed"),
    ("ul", [
        "<b>Only accepted hits are billed.</b> A hit is rejected if it breaks your conditions, comes outside your "
        "time window, is the wrong attack type, or happens while the contract is paused or ended.",
        "<b>A hit can be billed at a lower tier than you asked for.</b> On a Gold contract, a hit made without the "
        "Stricken bonus, or on a revivable target, is billed at the Silver price. The invoice says which and why.",
        "<b>Attacks that started before the end count</b>, even if they finish just after. Attacks that start after "
        "the end never do. An attack that starts a moment before your start time counts if it ended at or after it.",
        "<b>On a whole-faction contract, hits by mercs who are in that faction aren't billed.</b> They're listed in a "
        "separate file with your invoice, in case you want to settle them inside your faction.",
        "<b>Discounts are Gold only.</b> Your faction's discount applies when you protect your own faction, attack "
        "your war enemy, or attack Family X players; your personal discount applies to everything else (and Hit "
        "Me). The quote says which applied. A discount is fixed when you accept the quote.",
    ]),

    ("h1", "10. Your reputation"),
    ("p", "Every requester has a score from 0 to 100, starting at 50. At 70 or more, your requests go live without "
          "waiting for a Merc Manager."),
    ("table", ["What happens", "Change"], [
        ["Invoice paid on time (within 48 hours)", "+5"],
        ["Contract's last invoice paid in full", "+2"],
        ["Paid in full, but late", "−10"],
        ["Still only part paid at the due time", "−15"],
        ["Unpaid after 7 days", "−25"],
    ], [0.75, 0.25]),
    ("p", "Merc Managers can also adjust your score, give discounts, or blacklist a requester who doesn't pay. A "
          "blacklisted requester is told the reason when they try to request."),

]

if __name__ == "__main__":
    print(build("Merc Bot guide - Requesters.pdf", "Guide for requesters", "Guide for requesters",
                "How to ask Family X mercs for hits, follow your contract, and pay.",
                "anyone paying Family X mercs to hit players, in or outside the family.", blocks))
