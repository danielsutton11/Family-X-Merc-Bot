"""Merc Bot guide - Merc Managers.pdf"""
from guidekit import build

blocks = [
    ("h1", "1. Your role"),
    ("p", "Merc Managers run the service: approve requests, watch contracts, talk to requesters in their contract "
          "chats, handle mercs and requesters, set prices and settings, and keep an eye on the money. Almost "
          "everything happens from the pinned leader panel in <b>#merc-management</b> (its <b>Open…</b> dropdown), and "
          "from cards the bot posts there when something needs you."),
    ("table", ["Open… option", "What you do there"], [
        ["Contracts", "List by status; open one for targets, hits, conditions, notes, a link to its chat and any "
                      "messages from the old inbox; approve, reprioritise, pause, end or cancel"],
        ["Invoices &amp; payouts", "Pending, owed and credited totals; owed per faction with settlement status; "
                                   "invoices by Open, Overdue, Paid in 30 days and All; Mark paid…, Remind again, Re-issue (unpaid only: "
                                   "posts the invoice in the thread again, with every payee's trade button) and "
                                   "<b>Resend a copy</b> (any invoice, paid or not: DMed to the requester, and posted "
                                   "in the contract thread too if it's still there)"],
        ["Mercs", "Find a merc: roles, stats, claim history, no-shows; suspend or lift claiming, Re-check now, remove "
                  "(optionally blacklist)"],
        ["Requesters", "Reputation and history, adjust score, blacklist, personal discounts, faction discounts"],
        ["Tiers &amp; pricing", "Create, edit or retire tiers and set what each needs (Silver: hosp merits + hosp "
                                "perk or Stricken); every price change is a new version, so live contracts keep their "
                                "price"],
        ["Reports", "Revenue, mercs, contracts, hospital time, requesters, and the audit log, over 7 d, 30 d, 90 d or "
                    "all time"],
        ["Keys", "Key count and health per faction (also open to faction leaders). Re-check keys checks every leader "
                 "key now; a faction leader's press checks only their own"],
        ["Settings", "Every setting, by group (section 9)"],
    ], [0.27, 0.73]),

    ("h1", "2. Setting up"),
    ("ol", [
        "Run <b>/merc-setup</b> (the only slash command). It builds every channel, role and pinned panel, and repairs "
        "any that were deleted. Running it again changes nothing.",
        "<b>Settings → Factions</b>: set each family faction and its leader role, and any protected factions "
        "requesters can't target.",
        "Each faction's leaders add at least 2 leader keys with faction API access (<b>Keys</b>).",
        "<b>Settings → Payments</b>: choose the payees (who requesters pay: every invoice shows each of them as a "
        "Trade button with their Torn status), check the mercs pool account, the due time and the settlement period.",
        "<b>Tiers &amp; pricing</b>: check prices and expected hospital times.",
    ]),

    ("h1", "3. Requests, approvals and contracts"),
    ("p", "Requests from family members, and from requesters with a reputation score of 70 or more (a setting), go "
          "live straight away. Others post an <b>approval card</b> in #merc-management showing the contract, targets, "
          "conditions, total and the requester's reputation history:"),
    ("ul", [
        "<b>Approve</b>: the contract goes live and the requester is told in its thread.",
        "<b>Reject…</b>: a box asks for a reason, which is sent to the requester.",
        "<b>Priority ▾</b>: higher-priority contracts sit higher on the boards.",
    ]),
    ("h2", "What requesters choose"),
    ("p", "Requesters press New Contract, answer one question (Protect Faction, Attack Faction or Attack Player/s), "
          "or Hit Me for a Gold hit on themselves; they pick targets, and get a quote with everything filled in from the request defaults (Settings → "
          "Requests). Players get a hit count; factions get a start and end time. The tier and the conditions can be "
          "changed on the quote. The attack type is fixed for Protect Faction and Hit Me (Hospitalize) and a faction at war with someone else (protect = Hospitalize, hit = Mug); "
          "otherwise the requester chooses (their war enemy before the war starts on Mug). Whether it's a personal or a faction request (which discount applies) "
          "is decided by the bot: faction for their own faction, their war enemy or Family X players."),
    ("p", "<b>Hit Me sits outside the usual process.</b> It goes live as soon as the requester accepts (no "
          "approval), gets no thread, control panel, invoice or payout, and has no faction cut. The merc who makes "
          "the hit gets a DM to collect the money from the requester directly in Torn. The hit still counts on the "
          "board, leaderboard and the merc's stats."),
    ("h2", "War contracts"),
    ("p", "Protect Faction with a war still to come defaults to <b>Selected Members Pre-War, All Members After "
          "Start</b>. At the war's start the bot switches the contract to every member and notes it in "
          "#merc-results and the contract chat. Other faction contracts default to All Members. War contracts "
          "(including against the requester's war enemy) start 1 hour before the war; Duration contracts end 48 "
          "hours after the start unless the requester changes it. Requesters type and see times in UK format."),
    ("h2", "How a contract ends"),
    ("p", "The requester and delegates are tagged in the thread when 33% of the contract's time is left, with a "
          "<b>Change end time</b> button. Change the percentage, or turn it off with 0, in Settings → Requests."),
    ("p", "<b>Restart contract…</b> on a finished contract's panel (Merc Managers only) puts it back on the boards with a "
          "new end time, or more hits per target. If the final invoice has gone out and nothing is paid on it, it's "
          "cancelled, its messages are deleted and its hits go on the next invoice. An invoice with a payment on it "
          "stays. The requester is told in the thread and the tier's mercs are pinged. Attacks made while it was ended "
          "don't count unless you accept them. It's there until the thread is deleted."),
    ("p", "A contract ends at its end time, when its last hit is done, or when you or the requester press End now. "
          "The <b>final invoice waits</b> until every family faction's attack log has been read past the end plus 5½ "
          "minutes (a Torn fight lasts at most 5), so it never goes out short: usually about 6 minutes after the "
          "end. Meanwhile the contract's Invoice box says \"Final invoice in a few minutes\"."),
    ("h2", "Which hits count"),
    ("ul", [
        "An attack that starts a moment before the contract's start still counts if it ended at or after the start "
        "(the hospitalisation landed inside the window). One that was over before the start doesn't.",
        "On a whole-faction contract, hits by mercs who are in that faction aren't billed (\"own faction member\"), "
        "and they can't claim its targets. They're listed in a separate own-faction file with the invoice, so the "
        "faction can settle them inside if it wants. Player contracts and Hit Me aren't affected.",
        "The board keeps a record of how each target stood (for example away 30+ minutes, abroad, revivable) for "
        "7 days. Hits the bot only reads later are judged on how the target stood when the attack started. On an \"only if away\" contract, an attack "
        "started slightly early also counts if the target reached the away time before it ended. If the "
        "board wasn't watching the target then (the bot was restarting, for example), the hit is rejected with "
        "<b>no record of the target's status at the time</b>, for you to check and accept if it's right.",
    ]),
    ("note", "If a faction's attack log can't be read (for example its leader keys stopped working), the Invoice box "
             "changes to <b>\"Final invoice waiting for attack logs\"</b> after 10 minutes and the invoice holds until "
             "a working key is added. The KEY PROBLEM card tells you which faction."),

    ("h1", "4. Contract threads"),
    ("p", "Every contract gets a private thread in <b>#merc-contract-threads</b> as soon as the requester accepts "
          "the quote (so also while it waits for approval). The bot opens it with one message tagging the requester "
          "and <b>@Merc Managers</b>, plus the contract tier's merc role (for example @Gold Mercs), which adds you all and "
          "pings you once per new contract. Requesters can only see their own threads; Merc Managers can see them all. "
          "Talk to the requester there."),
    ("p", "15 minutes before a contract with a set start time begins, the tier's mercs get a \"Starting soon\" ping "
          "in their tier channel (the same people a new-contract ping reaches, so it follows each merc's Pings "
          "setting). From then, targets who'll be hittable at the start are on the board, ready to claim. The ping "
          "stays up until the contract starts, then it goes."),
    ("p", "At <b>09:00 TCT</b> each day, one \"Starting today\" message in <b>#mercs-chat</b> lists every contract "
          "starting later that day, by tier, and tags those tiers' mercs. It's deleted when the last one starts."),
    ("p", "The requester's <b>control panel</b> is always the last message: once the thread has been quiet for a "
          "minute it's moved back under the newest message (silently, so nobody is notified). It has two dropdowns: "
          "<b>Manage contract ▾</b> for the requester, their delegates and you (the thread says which Merc Manager "
          "changed what), and <b>Manage attacks ▾</b>, for Merc Managers only (below). Everything the bot used to DM the "
          "requester is posted in the thread instead: approval, invoices, payment notes, overdue reminders and the "
          "defensive pause notice. Requesters don't need DMs open any more."),
    ("p", "Threads clear themselves up: once a contract is over and every invoice is paid, the bot posts "
          "\"All settled\" in the thread and deletes it 72 hours later. When there was nothing to pay "
          "(cancelled, rejected or no hits), it goes 20 minutes after the note, within about 30 minutes of the end."),
    ("p", "<b>Change tier…</b> (Manage contract) moves a live or paused contract to another tier, for the requester, "
          "their delegates or you, with no approval. Hits from then on are billed at the new tier's current price (a "
          "Gold discount only on Gold); hits already made stay at their tier. Open claims are kept and move with "
          "their targets to the new board, and their mercs get a DM (including whether to use Stricken). The new "
          "tier's mercs are tagged in the thread."),
    ("p", "<b>Change attack type…</b> (Manage contract) switches a live or paused contract between Hospitalize and "
          "Mug, for the requester, their delegates or you. Each attack is judged by the type when it started, so hits "
          "already made still count. The price doesn't change. The contract's mercs are tagged in the thread and "
          "claimers get a DM. Not for Hit Me or contracts that protect a faction."),
    ("p", "<b>Pausing or ending early:</b> attacks started in the next 60 seconds still count, whoever makes them, and a "
          "claimer's hit counts until their lock ends (they get a DM saying so). Attacks started after a contract's set "
          "end time never count."),
    ("table", ["Manage attacks ▾ (Merc Managers only)", "What it does"], [
        ["Accept a rejected hit…", "Counts a hit the bot turned down. Billed as it would have been."],
        ["Reject an accepted hit…", "Pick the merc, then the hit, then confirm. It comes off the bill, the merc's "
                                    "share is removed, the target gets the hit back and a used override is put back. "
                                    "It then shows as rejected by you, so it can be accepted again. Hits already on "
                                    "an invoice can't be taken back."],
        ["Check a missed hit…", "Paste an attack log link the bot didn't count. It looks the attack up and runs it "
                                "through the usual checks, then says what it decided: counted, rejected (and why), or "
                                "why it can't count (not a merc, not a target, not a hospitalisation or mug)."],
    ], [0.3, 0.7]),
    ("p", "On a contract below Gold, <b>Hit specific user</b> asks for a standard hit or a <b>Stricken (Gold) hit</b>. "
          "A Stricken one shows on the Gold board only, flagged Override with Stricken required, and is billed at the "
          "Gold price when made with Stricken (otherwise at the contract's tier)."),
    ("p", "Unused <b>Hit specific user</b> overrides are removed after 2 hours (Settings → Boards), and the thread "
          "is told so the requester can ask again."),
    ("p", "Each tier board has an <b>Active contracts</b> thread listing that tier's open contracts as read-only cards "
          "(live first, then soonest start), updated as they change and removed when they end. The tier's mercs are "
          "added to it, so it stays in their channel list. <b>#all-active-contracts</b>, just below #merc-management, "
          "lists every tier's contracts for Merc Managers only. Cards don't show the requester, the price or the bill."),
    ("p", "The tier boards are for that tier's mercs only. Merc Managers don't see them unless they're signed up "
          "as mercs too: only signed-up mercs' hits count, so hits from the board by anyone else would be ignored. "
          "To follow a contract without signing up, use <b>#all-active-contracts</b> or its thread."),
    ("p", "Messages sent through the old inbox still show on the contract (Leader panel → Open… → Contracts). /merc-setup "
          "removes #merc-inbox once no request is waiting for approval."),

    ("h1", "5. Cards that need you"),
    ("p", "Cards that need someone to act tag <b>@Merc Managers</b>: approvals, and invoice, "
          "defensive-service and claim no-show cards, all in #merc-management. Information-only notes aren't "
          "tagged. A KEY PROBLEM card tags that faction's own leader role instead."),
    ("table", ["Card in #merc-management", "When", "What you can do"], [
        ["Approval", "A request needs approving", "Approve · Reject… · Priority ▾"],
        ["Claim no-shows", "A merc has 3 no-shows in 24 hours", "Suspend claiming ▾ · Ignore"],
        ["Possible defensive merc service", "Outsiders hospitalise 3 of a contract's targets in 30 minutes",
         "Pause contract (the requester is told) · Ignore for 6 h"],
        ["KEY PROBLEM", "A faction drops below 2 healthy keys", "Open Keys"],
        ["KEY POOL BUSY", "The bot's Torn API use passes 80% of what the keys allow. Single-player targets are then "
                          "checked every 20 s", "Open Keys (more keys = more capacity) · Board settings. Deleted once "
                                                "use stays under 60% for 10 minutes"],
        ["Unpaid a week", "An invoice is still unpaid after 7 days (−25 reputation)",
         "Blacklist… · Open requester · Not now. Nothing is blacklisted automatically"],
        ["Merc / Leader left the Discord", "A signed-up merc or a leader key owner leaves the server. Mercs are taken "
                                           "out of service; their merc key and any leader keys are removed. Earned "
                                           "shares stay owed",
         "Nothing needed (a KEY PROBLEM card follows if a faction drops below 2 keys). Deleted after 1 day"],
        ["Merc taken out of service / Leader key removed", "A key has been broken for 7 days. The merc is told by DM",
         "Nothing needed. Deleted after 1 day"],
        ["Invoice cards", "Overdue and undelivered invoices",
         "Handled by Capacity X leaders (and you)"],
    ], [0.27, 0.38, 0.35]),
    ("p", "Outsiders <i>mugging or attacking</i> 3 of a contract's targets in 30 minutes (a likely offensive service) "
          "doesn't make a card. Mugs only count while the target's faction has a ranked war scheduled or running, "
          "since everyday mugging is normal Torn play. Anonymous attacks (“by someone”) wait about 6 minutes and are "
          "dropped if one of our mercs' hits on that target matches, since that was one of ours with stealth on: the "
          "bot sends urgent pings to that tier's mercs instead, up to 3, 10 minutes apart. When a tier loses its last "
          "merc (or gets one back), each Merc Manager gets a DM and the tier leaves (or rejoins) the request panel."),

    ("h1", "6. Mercs and suspensions"),
    ("ul", [
        "<b>Mercs</b> → find a merc to see roles, stats, claim history, no-shows and suspensions.",
        "<b>Re-check now</b> re-reads their merits and faction perk from Torn and updates roles.",
        "<b>Suspend claiming</b> for 24 hours, 3 days, 7 days or until turned back on, with a reason. The merc gets a "
        "DM; they can still attack. Claiming comes back by itself when the time's up (with a DM and a note in "
        "#merc-management). For \"until turned back on\", you get a reminder card every 7 days with Lift now and "
        "Keep.",
        "<b>Remove</b> takes a merc off the service and their roles away. Tick blacklist to stop them signing up "
        "again; Mercs → Blacklist lists them.",
        "The bot handles small problems itself: 2 no-shows in a row stops a merc claiming for 10 minutes before "
        "you're involved.",
        "A merc who can't make a hit can unclaim by pressing their name on the board row (or Unclaim on the "
        "message they get when they claim). It's free (not a no-show) and shows as \"unclaimed\" in their claim history.",
        "A <b>no-show</b> is a claim whose lock ran out without the claimer attacking. The claimer gets 60 seconds' "
        "grace after the lock to start their attack, because the board shows the target a little late. If another "
        "merc hits the target during the lock, the claimer is still paid, but it's a no-show if they weren't in the "
        "fight.",
        "If a claim is dropped because the target stops meeting the conditions, goes back into hospital or leaves the "
        "contract, the claimer gets a DM with the reason, and it isn't a no-show. A dropped claim earns nothing from "
        "hits started after it was dropped.",
    ]),

    ("h1", "7. Requesters, reputation and discounts"),
    ("table", ["Reputation event", "Change"], [
        ["Invoice paid on time (within 48 hours)", "+5"],
        ["Contract's last invoice paid in full", "+2"],
        ["Paid in full after the due time", "−10"],
        ["Still only part paid at the due time", "−15"],
        ["Unpaid after 7 days", "−25, plus the blacklist suggestion card"],
        ["Your adjustment", "Any amount, with a reason (logged)"],
    ], [0.6, 0.4]),
    ("ul", [
        "Scores run from 0 to 100 and start at 50. All the values are settings.",
        "<b>Blacklist</b> a requester with a reason; they're told the reason when they try to request.",
        "<b>Discounts are Gold only.</b> Personal discounts apply to that player's personal requests (and Hit Me). "
        "Faction discounts (Requesters → Faction discounts) apply to that faction's members' faction requests. A "
        "discount is fixed when the quote is accepted.",
    ]),

    ("h1", "8. Money"),
    ("p", "Requesters trade any payee, who adds the money to Capacity X's mercs pool. A Capacity X leader marks "
          "the invoice paid (<b>Mark paid…</b>). The bot checks that a deposit within 10% of it reaches the mercs "
          "account within an hour either side, and flags it privately if not. Each merc's share then goes <b>Pending → Owed → Credited</b>. Capacity X "
          "credits its own mercs; other factions are credited by their own leaders once Capacity X has settled with "
          "them (Owed → Sent → Received)."),
    ("table", ["Thing", "How it works"], [
        ["Faction cut", "1% of each billed hit (Settings → Billing)"],
        ["Split", "Unclaimed: 75% to the merc who started the fight, 25% shared by joiners. Claimed: 100% to the "
                  "claimer, even if another merc hit the target during the lock (still a no-show if the claimer "
                  "wasn't in the fight)"],
        ["Due time", "48 hours, then a reminder DM and an overdue card"],
        ["Interim invoices", "Contracts with no end time are invoiced each settlement period for the hits so far"],
        ["Settlement period", "Per contract, weekly (Monday 00:00 TCT) or monthly"],
    ], [0.27, 0.73]),

    ("h1", "9. Settings"),
    ("p", "Leader panel → Open… → Settings. Pick a group from the dropdown, then a setting from <b>Change a "
          "setting…</b>: each value opens in its own box. A second dropdown jumps to another group. Every change is logged in #merc-audit with who made it and the before and after "
          "values. Numbers out of range are refused with nothing changed."),
    ("table", ["Group", "What's in it"], [
        ["Factions", "Family factions, their leader roles, protected factions; the hosp perk level that counts "
                     "(Hospitalization 8–10, default 10) and the hosp merits a merc needs (8–10/10, default 10). "
                     "Changing the merits level re-checks every merc"],
        ["Requests", "Auto-accept and its threshold, quote validity, and the defaults for each kind of request: tier, "
                     "attack type, conditions (including players abroad) and length"],
        ["Tiers", "Exclusive tiers (mercs hold only their highest), auto-disable empty tiers"],
        ["Boards", "Target checks (fast 5–60 s, default 10; slow 30–600 s, default 60), ping grouping window (default "
                   "0 = off: targets are pinged as soon as the board sees them; above 0, later targets wait for the "
                   "window to end), ranked-war outsider window (60 s), unused override removed after (1–72 h, default 2)"],
        ["Reputation", "Starting score and each +/− value"],
        ["Claims", "On or off, show-early minutes, lock length, max claims, cooldown and leader-alert thresholds"],
        ["Billing", "Faction cut, the starter's share of an unclaimed target, the claimer's share when they take no "
                    "part. Changes apply to new contracts only"],
        ["Payments", "Payees, mercs pool account, due time, reminders, settlement period"],
        ["Alerts", "Outside-service thresholds, urgent ping count and gap, availability reminder gap"],
        ["Hard reset…", "Section 11"],
    ], [0.2, 0.8]),

    ("h1", "10. Reports, leaderboard and audit"),
    ("ul", [
        "<b>Reports</b>: revenue (billed, paid, outstanding, faction cut), merc performance, contract performance, "
        "hospital time against each tier's expected range, and requesters, over 7 d, 30 d, 90 d or all time. The "
        "faction filter narrows Revenue, Mercs and Hospital time.",
        "<b>Audit</b>: every change to settings, prices, approvals, payments, credits, blacklists, discounts, keys and "
        "suspensions, filterable by area and searchable by contract number.",
        "<b>#merc-leaderboard</b>: this week and this month, edited every 10 minutes. <b>#merc-results</b>: a live "
        "feed of hits and contract events, never naming requesters.",
    ]),

    ("h1", "11. Hard reset"),
    ("p", "<b>Settings → Hard reset…</b> wipes data for good. Use it to clear test data before going live."),
    ("ol", [
        "Tick the groups: contracts and money, requesters, mercs, audit log, and every DM the bot has sent. Step 1 "
        "shows exactly how much would go.",
        "Press Continue and type the phrase: <b>RESET MERC BOT</b>, or <b>RESET WITH MONEY</b> if real payments would "
        "be deleted (the preview warns in red).",
        "Contract numbers restart at C-0001; boards, payouts and the leaderboard redraw empty; feeds, cards, contract "
        "chat threads and DMs are tidied in the background.",
    ]),
    ("p", "Settings, tiers, prices, factions, leader keys, payees and channels are kept. Take a Railway Postgres "
          "backup first if you might want anything back."),

    ("h1", "12. Behind the scenes"),
    ("table", ["What", "How often"], [
        ["Board targets checked", "Every 10 s (Settings → Boards), others every 60 s"],
        ["Attack logs read", "Every 30 s, and the last hour read again every 10 min to catch attacks Torn shows late"],
        ["Faction news read (deposit check, credits)", "Every 5 min"],
        ["Payee status on unpaid invoices", "About every minute"],
        ["Unused overrides removed", "After 2 h (checked every minute)"],
        ["Starting today list in #mercs-chat", "09:00 TCT"],
        ["Final invoice after a contract ends", "About 6 min, once every attack log is read"],
        ["War contracts switched to every member", "Within a minute of the war starting"],
        ["Contract thread opened", "When the quote is accepted (any missed are retried every minute)"],
        ["Control panel moved to the bottom", "Checked every minute; moves once the thread has been quiet a minute"],
        ["Finished, paid-up threads", "Checked every 5 minutes; \"All settled\" note, then deleted 72 hours later "
                                      "(20 minutes later when there were no hits)"],
        ["#all-active-contracts and tier Active contracts cards", "Updated as contracts change; added or removed "
                                                                   "within a minute"],
        ["Merits re-checked", "Daily"],
        ["Faction perks (hosp perk) re-checked, for the faction's current war or peace state", "Hourly"],
        ["Keys health-checked", "Daily, whenever Torn rejects one, and on Re-check keys"],
    ], [0.55, 0.45]),
    ("p", "Every deploy runs more than 350 automated tests first (money, boards and claims, war contracts, leader tools and "
          "every screen); a failing test stops the deploy, so a broken bot never goes live."),
]

if __name__ == "__main__":
    print(build("Merc Bot guide - Merc Managers.pdf", "Guide for Merc Managers", "Guide for Merc Managers",
                "Running the service: approvals, alerts, mercs, requesters, money and settings.",
                "people with the Merc Managers role.", blocks))
