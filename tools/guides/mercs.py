"""Merc Bot guide - Mercs.pdf"""
from guidekit import build

blocks = [
    ("h1", "1. What you do as a merc"),
    ("p", "Requesters pay Family X to hit players. The bot puts their targets on a board in your tier's channel. "
          "You attack straight from the board, the bot checks every hit in Torn's attack log, and your share is "
          "paid to your faction balance once the requester has paid. You don't have to log anything yourself."),

    ("h1", "2. Signing up"),
    ("p", "In <b>#merc-signup</b>, press <b>Join</b> and enter a Limited API key. The bot checks:"),
    ("ul", [
        "the key belongs to a member of a Family X faction, and that Torn account is linked to your Discord account;",
        "your faction has at least 2 healthy leader keys. Without them the bot can't see your hits or pay you, so "
        "sign-up waits until a faction leader adds one;",
        "your <b>hosp merits</b> (merit 8, Hospitalisation) are at the level leaders set: 10/10 unless they've "
        "lowered it (8/10 at the lowest);",
        "whether your faction has the <b>hosp perk</b> (Hospitalization at the level leaders set, 10 unless they've "
        "lowered it): needed for Gold; for Silver, Stricken can stand in for it;",
        "that it can DM you, since hit results and alerts come by DM.",
    ]),
    ("p", "You see a check list with a green tick or a grey dash against each one, then My profile opens and your "
          "roles are given straight away. Merits are re-checked every day and the faction perk every hour (it only "
          "counts while active, so a perk your faction has only in war mode counts only during war); if one lapses, "
          "the affected roles are removed and you get a DM."),

    ("h1", "3. Which tier you get"),
    ("table", ["Tier", "You need"], [
        ["Bronze", "To be signed up"],
        ["Silver", "Hosp merits, plus either your faction holding the hosp perk or Stricken switched on in My profile"],
        ["Gold", "Hosp merits, your faction holding the hosp perk, and Stricken switched on in My profile"],
    ], [0.2, 0.8]),
    ("p", "No hosp perk in your faction? Turn on Stricken and you hold Silver. Use Stricken on Silver targets, or "
          "the hit is billed at Bronze; if you claim a Silver target without a Stricken weapon equipped, the claim "
          "warns you."),
    ("p", "By default each merc holds only their highest tier, so Gold mercs see the Gold board, not Silver or "
          "Bronze. One exception: when a Gold contract allows revivable targets, those targets also show on the "
          "Silver board, because they're billed at Silver anyway."),

    ("h1", "4. My profile"),
    ("table", ["Setting", "What it does"], [
        ["Stricken", "Only offered once your hosp merits are high enough. Needed for Gold, and gets you Silver if "
                     "your faction doesn't have the hosp perk."],
        ["Tiers", "Lists the tiers you qualify for right now. Switch off a tier you don't want; its role and channel "
                  "go."],
        ["Availability", "On, off, or off until a time. Off means no pings, but you can still attack and hits still "
                         "count. If you hit while it's off, you'll get a reminder DM at most once every 6 hours."],
        ["Pings", "All (new contracts and targets coming up), New contracts only, or Off. You keep the board either "
                  "way. The Starting soon option also covers the 09:00 TCT list in #mercs-chat."],
        ["Hit DMs", "Every hit (one DM per contract, edited as you land more hits) or an Hourly summary."],
        ["Key", "Replace your key, or leave the service. Leaving the Discord, or a key that stays broken for 7 "
                "days, also takes you out of service (earned shares are still paid); to come back, sign up again."],
    ], [0.2, 0.8]),

    ("h1", "5. The boards"),
    ("p", "Each tier channel has a board that edits itself, over three messages of up to 10 targets each; past "
          "30, <b>See the other …</b> pages through the rest privately. Each row shows the target (click the name "
          "to open their Torn profile), level, a battle-stats estimate, the attack type (Hospitalize, or Mug in "
          "bold: finish with the matching option or the hit doesn't count; it can change mid-contract, and the thread tags you), the contract and an Attack ↗ button "
          "that opens Torn's attack page. A hint line helps where it matters:"),
    ("table", ["Hint", "Meaning"], [
        ["Online now / Away 42m", "How the target stands against the contract's status condition"],
        ["Needs Stricken for Gold", "Without Stricken the hit is billed at Silver"],
        ["Revivable: billed at Silver", "A revivable target on a Gold contract that allows them"],
        ["Override, 1 hit", "The requester has allowed one hit on this member despite the conditions. On the Gold "
                            "board this can come from a lower tier's contract: use Stricken and it's billed at Gold"],
        ["hittable in 1:42", "Coming out of hospital or jail soon: claim it now (below)"],
    ], [0.35, 0.65]),
    ("ul", [
        "Only targets that meet their contract's conditions are shown; the rest appear as a hidden count and come "
        "back as soon as they qualify.",
        "Targets are checked every 10 seconds, so a hospitalised target usually drops off within 10–15 seconds.",
        "Your tier role is pinged for new contracts, and once for targets coming up, with a live countdown.",
        "<b>15 minutes before a contract starts</b>, a \"Starting soon\" ping goes to your tier channel, and the "
        "targets who'll be hittable at the start go on the board, ready to claim.",
        "At <b>09:00 TCT</b>, one message in <b>#mercs-chat</b> lists every contract starting later that day, by tier.",
        "Your tier board has an <b>Active contracts</b> thread: a read-only card for each of your tier's open "
        "contracts (live first, then soonest start), with its targets, hits so far and conditions.",
    ]),

    ("h1", "6. Claims"),
    ("p", "Claims stop mercs piling onto the same target. They're on unless leaders switch them off."),
    ("ol", [
        "A target with 2 minutes or less left in hospital or jail appears early with a <b>Claim</b> button and a "
        "countdown. Targets on a contract that starts within 15 minutes can be claimed too; the lock starts when "
        "the contract starts.",
        "Press Claim to reserve it. The button shows your name, greyed out, for everyone.",
        "When the target becomes hittable, your 60-second lock starts (after any 60-second ranked-war lock). The "
        "button becomes Attack ↗ for everyone, but the row says it's yours until the lock ends.",
        "If you don't hit before the lock ends, the claim is released and the target is pinged again.",
        "If your claim ends any other way (they come online, go back into hospital, someone else hits them), the bot "
        "DMs you why. If it says not to hit them, the hit won't count, even with the attack page already open.",
    ]),
    ("table", ["Rule", "Default"], [
        ["Claims you can hold at once", "Set by leaders"],
        ["Lock", "60 seconds from when the target is hittable"],
        ["No-show", "You claimed but took no part: the lock ran out, or someone else hit it without you. Attacking "
                    "during the lock and losing is not a no-show."],
        ["Cooldown", "2 no-shows in a row: no claiming for 10 minutes (you get a DM). Landing a claimed hit resets "
                     "the count."],
        ["Leader alert", "3 no-shows in 24 hours: leaders can suspend your claiming for 24 hours, 3 days, 7 days or "
                         "until they lift it. You get a DM with the reason and end time."],
        ["Own faction", "You can't claim a target on a whole-faction contract against your own faction"],
    ], [0.3, 0.7]),
    ("p", "During a cooldown or suspension you can still press Attack and earn. Only claiming is blocked."),
    ("p", "If a contract moves to another tier while you hold a claim on it, your claim is kept (on the new tier's "
          "board) and you get a DM saying whether to use Stricken."),

    ("h1", "7. After you hit"),
    ("p", "The bot reads the attack log every 30 seconds, so allow up to a minute. It also re-reads the last hour "
          "every 10 minutes, so a hit Torn shows late is still picked up."),
    ("h2", "Accepted"),
    ("p", "You get a DM for that contract showing the tier the hit was billed at and your share. Further hits on the "
          "same contract update that DM quietly; it's deleted 24 hours after your last hit. The hit also appears in "
          "#merc-results (requesters are never named there)."),
    ("h2", "Billed at a lower tier"),
    ("table", ["Billed at", "The hit needs"], [
        ["Gold", "Stricken in the finishing hit, your hosp merits, and your faction's hosp perk"],
        ["Silver", "Hosp merits, plus the faction perk or Stricken in the finishing hit. On a target the requester "
                   "allowed to be revivable, hosp merits are enough"],
        ["Bronze", "Anything else"],
    ], [0.2, 0.8]),
    ("p", "A hit is never billed above the contract's tier, and a revivable target on a Gold contract is billed at "
          "Silver at most. A missing Stricken never rejects a hit; it just lowers the tier."),
    ("h2", "Rejected"),
    ("p", "You get a DM straight away with the reason: wrong result for the attack type, status condition not met, "
          "target revivable, early discharge, outside the contract window, contract paused or ended, no hits left on "
          "that target, own faction member (a whole-faction contract against your own faction), or no record of the "
          "target's status at the time (the bot wasn't watching then; a Merc Manager checks it). Rejected hits "
          "are never billed or paid unless a Merc Manager accepts them."),
    ("p", "If a contract is paused or ended early, attacks started in the next 60 seconds still count. If you hold a "
          "claim on it, your hit counts until your lock ends. Neither applies when a contract reaches its set end time."),
    ("p", "An attack you start a moment before a contract's start counts if it ended at or after the start. The same goes "
          "for \"only if away\" contracts: it counts if the target had been away long enough by the time it ended, "
          "as long as they weren't online."),

    ("h1", "8. Getting paid"),
    ("p", "1% faction cut comes off each billed hit first. The rest is the merc share:"),
    ("table", ["Situation", "Who gets the merc share"], [
        ["Unclaimed target, you hit it alone", "100% to you"],
        ["Unclaimed target, others joined", "75% to whoever started the fight, 25% shared between joiners"],
        ["Claimed, and the claimer took part", "100% to the claimer"],
        ["Claimed, the claimer took no part, someone else hit", "100% to the claimer (and it's a no-show for them)"],
    ], [0.5, 0.5]),
    ("p", "Your share moves through three stages, with a DM at each step:"),
    ("table", ["Stage", "Meaning"], [
        ["Pending", "The requester hasn't paid yet"],
        ["Owed", "The requester has paid; your faction will credit you (\"Now owed to you\" DM)"],
        ["Credited", "Added to your faction balance (\"Credited\" DM, deleted after 7 days)"],
    ], [0.2, 0.8]),
    ("p", "Capacity X credits its own mercs straight away. Mercs in the other family factions are credited by "
          "their own leaders once Capacity X has passed the money to their faction."),

    ("h1", "9. Leaderboard and DMs"),
    ("p", "<b>#merc-leaderboard</b> shows this week and this month, ranked by hits you started, with earnings and "
          "the best average hospital time. It updates every 10 minutes. <b>#mercs-chat</b> is for signed-up mercs to "
          "talk to each other (Merc Managers can see it too)."),
    ("table", ["DM", "Deleted"], [
        ["\"DMs are working\" test", "After about a minute"],
        ["Hit accepted (one per contract)", "24 hours after your last hit on it"],
        ["Hit rejected", "After 24 hours"],
        ["Claim ended, with the reason", "After 1 hour"],
        ["Claim cooldown", "When the cooldown ends"],
        ["Credited", "After 7 days"],
    ], [0.5, 0.5]),
]

if __name__ == "__main__":
    print(build("Merc Bot guide - Mercs.pdf", "Guide for mercs", "Guide for mercs",
                "How to sign up, use the boards and claims, and get paid.",
                "members of Family X factions taking merc contracts.", blocks))
