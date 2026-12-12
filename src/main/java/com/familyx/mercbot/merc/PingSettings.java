package com.familyx.mercbot.merc;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;

/**
 * A merc's personal ping settings: which kinds of ping, the strongest target worth a ping, a
 * cooldown between target pings, and quiet hours (TCT).
 */
public record PingSettings(boolean newContracts, boolean startingSoon, boolean targetsBack, boolean comingUp,
                           Long maxBsp, int cooldownMinutes, Integer quietFrom, Integer quietTo,
                           Instant lastTargetPing) {

    public enum Kind { NEW_CONTRACT, STARTING_SOON, TARGETS_BACK, COMING_UP }

    public static final PingSettings DEFAULTS = new PingSettings(true, true, true, true, null, 0, null, null, null);

    public boolean wants(Kind kind) {
        return switch (kind) {
            case NEW_CONTRACT -> newContracts;
            case STARTING_SOON -> startingSoon;
            case TARGETS_BACK -> targetsBack;
            case COMING_UP -> comingUp;
        };
    }

    public boolean anyOn() {
        return newContracts || startingSoon || targetsBack || comingUp;
    }

    /** Inside quiet hours (minutes after midnight TCT; the range may wrap past midnight). */
    public boolean quiet(Instant now) {
        if (quietFrom == null || quietTo == null || quietFrom.equals(quietTo)) {
            return false;
        }
        LocalTime t = LocalTime.ofInstant(now, ZoneOffset.UTC);
        int m = t.getHour() * 60 + t.getMinute();
        return quietFrom < quietTo ? m >= quietFrom && m < quietTo : m >= quietFrom || m < quietTo;
    }

    /** Still inside the cooldown since the last target ping. */
    public boolean coolingDown(Instant now) {
        return cooldownMinutes > 0 && lastTargetPing != null
                && lastTargetPing.plus(Duration.ofMinutes(cooldownMinutes)).isAfter(now);
    }

    /** At least one target is within the BSP limit (an unknown BSP counts, so nobody misses out). */
    public boolean worthIt(java.util.Collection<Long> targetBsps) {
        if (maxBsp == null || targetBsps.isEmpty()) {
            return true;
        }
        return targetBsps.stream().anyMatch(b -> b == null || b <= maxBsp);
    }

    /**
     * Whether this merc is pinged for a ping of this kind. Target pings (back, coming up) also
     * respect the BSP limit and the cooldown; quiet hours silence every kind.
     */
    public boolean shouldPing(Kind kind, Instant now, java.util.Collection<Long> targetBsps) {
        if (!wants(kind) || quiet(now)) {
            return false;
        }
        if (kind == Kind.TARGETS_BACK || kind == Kind.COMING_UP) {
            return worthIt(targetBsps) && !coolingDown(now);
        }
        return true;
    }

    public static String hhmm(Integer minute) {
        return minute == null ? "--:--" : String.format("%02d:%02d", minute / 60, minute % 60);
    }
}
