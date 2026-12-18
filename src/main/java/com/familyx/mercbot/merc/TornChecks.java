package com.familyx.mercbot.merc;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Reads merit and faction-upgrade levels out of Torn API responses. The checks search the
 * whole response for the entry by id, so small changes in Torn's nesting don't break them.
 */
public final class TornChecks {

    /** Merit 8 is Hospitalisation in Torn's merit list (scope doc 5.1). */
    public static final int HOSP_MERIT_ID = 8;
    /** Faction upgrade 40 is Hospitalization X, needed at level 10 (scope doc 5.1). */
    public static final int HOSP_X_UPGRADE_ID = 40;
    public static final int MAX_LEVEL = 10;

    private TornChecks() {
    }

    /** True if /user/merits shows merit 8 at level 10. */
    public static boolean hospMeritsMaxed(JsonNode merits) {
        return hospMerits(merits, MAX_LEVEL);
    }

    /** True if /user/merits shows merit 8 at {@code minLevel} or higher (the level leaders set). */
    public static boolean hospMerits(JsonNode merits, int minLevel) {
        return levelOf(merits, HOSP_MERIT_ID) >= minLevel;
    }

    /**
     * True if /faction/upgrades shows Hospitalization X (id 40) at level 10, or unlocked by name, in
     * the upgrades that apply right now: the core upgrades plus the branch matching the faction's
     * {@code state}. A faction in peace with Hospitalization X only in its war branch doesn't hold it
     * (it only applies while war mode is on). Without a state, only peace counts.
     */
    public static boolean hasHospitalizationX(JsonNode response) {
        return hasHospitalization(response, MAX_LEVEL);
    }

    /**
     * As {@link #hasHospitalizationX}, but counting the Hospitalization upgrade at {@code minLevel} or
     * higher (the level leaders set as enough), by level or by name ("Hospitalization VII").
     */
    public static boolean hasHospitalization(JsonNode response, int minLevel) {
        if (response == null || response.isMissingNode() || response.isNull()) {
            return false;
        }
        JsonNode upgrades = response.path("upgrades");
        if (!upgrades.isObject() || !(upgrades.has("peace") || upgrades.has("war"))) {
            // Not the branch layout we know: search what we were given.
            return held(response, minLevel);
        }
        String state = response.path("state").asText("peace").trim().toLowerCase(java.util.Locale.ROOT);
        String branch = "war".equals(state) ? "war" : "peace";
        return held(upgrades.path("core"), minLevel) || held(upgrades.path(branch), minLevel);
    }

    private static boolean held(JsonNode node, int minLevel) {
        return levelOf(node, HOSP_X_UPGRADE_ID) >= minLevel || namedLevel(node) >= minLevel;
    }

    private static final String[] ROMAN = {"I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"};

    /** The highest "Hospitalization &lt;I–X&gt;" found by name, as a number, or -1 if none. */
    static int namedLevel(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return -1;
        }
        int best = -1;
        if (node.isObject()) {
            String name = node.path("name").asText("").trim();
            if (name.regionMatches(true, 0, "Hospitalization ", 0, 16)) {
                String suffix = name.substring(16).trim().toUpperCase(java.util.Locale.ROOT);
                for (int i = 0; i < ROMAN.length; i++) {
                    if (ROMAN[i].equals(suffix)) {
                        best = i + 1;
                    }
                }
            }
        }
        for (JsonNode child : node) {
            best = Math.max(best, namedLevel(child));
        }
        return best;
    }

    /** The highest "level" found on any object with this id, or -1 if none. */
    static int levelOf(JsonNode node, int id) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return -1;
        }
        int best = -1;
        if (node.isObject()) {
            if (node.path("id").asInt(-1) == id && node.has("level")) {
                best = node.path("level").asInt(-1);
            }
            for (JsonNode child : node) {
                best = Math.max(best, levelOf(child, id));
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                best = Math.max(best, levelOf(child, id));
            }
        }
        return best;
    }
}
