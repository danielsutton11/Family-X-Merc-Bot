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
        return levelOf(merits, HOSP_MERIT_ID) >= MAX_LEVEL;
    }

    /**
     * True if /faction/upgrades shows Hospitalization X (id 40) at level 10, or unlocked by name, in
     * the upgrades that apply right now: the core upgrades plus the branch matching the faction's
     * {@code state}. A faction in peace with Hospitalization X only in its war branch doesn't hold it
     * (it only applies while war mode is on). Without a state, only peace counts.
     */
    public static boolean hasHospitalizationX(JsonNode response) {
        if (response == null || response.isMissingNode() || response.isNull()) {
            return false;
        }
        JsonNode upgrades = response.path("upgrades");
        if (!upgrades.isObject() || !(upgrades.has("peace") || upgrades.has("war"))) {
            // Not the branch layout we know: search what we were given.
            return held(response);
        }
        String state = response.path("state").asText("peace").trim().toLowerCase(java.util.Locale.ROOT);
        String branch = "war".equals(state) ? "war" : "peace";
        return held(upgrades.path("core")) || held(upgrades.path(branch));
    }

    private static boolean held(JsonNode node) {
        return levelOf(node, HOSP_X_UPGRADE_ID) >= MAX_LEVEL || hasNamed(node, "Hospitalization X");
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

    private static boolean hasNamed(JsonNode node, String name) {
        if (node == null) {
            return false;
        }
        if (node.isObject() && name.equalsIgnoreCase(node.path("name").asText(""))) {
            return true;
        }
        for (JsonNode child : node) {
            if (hasNamed(child, name)) {
                return true;
            }
        }
        return false;
    }
}
