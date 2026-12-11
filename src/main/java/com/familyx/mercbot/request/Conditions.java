package com.familyx.mercbot.request;

import com.familyx.mercbot.request.Choices.Status;

/**
 * Who shows on the board and which hits count (scope doc 7.2). {@code awayMinutes} is only used
 * with {@link Status#AWAY}. {@code allowOverseas}: players abroad stay on the board (mercs fly to them).
 */
public record Conditions(Status status, int awayMinutes, boolean allowRevivable, boolean allowEarlyDischarge,
                         boolean allowOverseas) {

    public static final int DEFAULT_AWAY_MINUTES = 30;

    public Conditions(Status status, int awayMinutes, boolean allowRevivable, boolean allowEarlyDischarge) {
        this(status, awayMinutes, allowRevivable, allowEarlyDischarge, false);
    }

    public Conditions withStatus(Status s, int minutes) {
        return new Conditions(s, minutes, allowRevivable, allowEarlyDischarge, allowOverseas);
    }

    public Conditions withRevivable(boolean allow) {
        return new Conditions(status, awayMinutes, allow, allowEarlyDischarge, allowOverseas);
    }

    public Conditions withEarlyDischarge(boolean allow) {
        return new Conditions(status, awayMinutes, allowRevivable, allow, allowOverseas);
    }

    public Conditions withOverseas(boolean allow) {
        return new Conditions(status, awayMinutes, allowRevivable, allowEarlyDischarge, allow);
    }

    /** Short form for boards and feeds. */
    public String statusLabel() {
        return switch (status) {
            case ANY -> "Any";
            case ONLINE -> "Online";
            case AWAY -> "Idle/Offline " + awayMinutes + "+ min";
        };
    }

    // ---- plain wording for requesters (request flow, quote, control panel)

    /** For Status: "Anyone", "Only online", "Only if away 30+ min". */
    public String whoLabel() {
        return switch (status) {
            case ANY -> "Anyone";
            case ONLINE -> "Only online";
            case AWAY -> "Only if away " + awayMinutes + "+ min";
        };
    }

    /** The conditions as lines for a quote or control panel; early discharge only for Hospitalize. */
    public String plainLines(boolean hospitalize) {
        return "Status: **" + whoLabel() + "**"
                + "\nRevivable: **" + (allowRevivable ? "Hit" : "Skip") + "**"
                + (hospitalize ? "\nEarly discharge: **" + (allowEarlyDischarge ? "Hit" : "Skip") + "**" : "")
                + "\nPlayers abroad: **" + (allowOverseas ? "Hit" : "Skip") + "**";
    }
}
