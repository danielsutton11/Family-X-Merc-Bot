package com.familyx.mercbot.payment;

import com.familyx.mercbot.settings.SettingsRepository;
import com.familyx.mercbot.torn.TornKeyPool;
import com.familyx.mercbot.torn.TornKeyPool.Scope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Reads a faction's money news (depositFunds) from where the last read left off, oldest first, a
 * page at a time, so a busy payout run or a bot restart never pushes entries past a single page
 * of 100 and out of sight. Each faction's cursor is kept in settings, like the attack-log cursors.
 * Callers get every entry since the cursor (with a few minutes' overlap, which they already
 * de-duplicate by news id) in the same {"news": [...]} shape a single call returns.
 */
@Component
public class FactionNewsReader {

    private static final Logger log = LoggerFactory.getLogger(FactionNewsReader.class);
    static final int PAGE = 100;
    static final int MAX_PAGES = 10;
    /** Re-read this much before the cursor, for entries Torn writes a little late. */
    static final long OVERLAP_S = 300;
    /** Never read further back than this (first run, or a cursor left stale by a long outage). */
    static final long MAX_LOOKBACK_S = 24 * 3600;

    private final TornKeyPool pool;
    private final SettingsRepository settings;
    private final ObjectMapper mapper;

    public FactionNewsReader(TornKeyPool pool, SettingsRepository settings, ObjectMapper mapper) {
        this.pool = pool;
        this.settings = settings;
        this.mapper = mapper;
    }

    public JsonNode read(long faction) throws Exception {
        String key = "news.cursor." + faction;
        long now = Instant.now().getEpochSecond();
        long cursor = settings.get(key, Long.class).orElse(now - 3600);
        long from = Math.max(now - MAX_LOOKBACK_S, cursor - OVERLAP_S);
        long newest = cursor;
        boolean complete = false;

        ObjectNode out = mapper.createObjectNode();
        ArrayNode all = out.putArray("news");
        Set<String> seen = new HashSet<>();
        for (int page = 0; page < MAX_PAGES; page++) {
            JsonNode res = pool.call(Scope.faction(faction), "/faction/news", Map.of("cat", "depositFunds",
                    "striptags", "false", "limit", Integer.toString(PAGE), "sort", "ASC", "from", Long.toString(from)));
            JsonNode batch = res.path("news");
            long last = from;
            int size = 0;
            int added = 0;
            for (JsonNode n : batch) {
                size++;
                last = Math.max(last, n.path("timestamp").asLong(from));
                String id = n.path("id").asText(null);
                if (id != null && seen.add(id)) {
                    all.add(n);
                    added++;
                }
            }
            newest = Math.max(newest, last);
            if (size < PAGE) {
                complete = true;
                break;
            }
            if (added == 0) {
                // A whole page in one second: paging by time can't get past it. Very unlikely; say so
                // rather than claim the news was read in full.
                log.warn("Faction {} has over {} money entries at {}; some may need matching by hand",
                        faction, PAGE, Instant.ofEpochSecond(last));
                newest = Math.max(newest, last + 1); // step past that second so the cursor can't stick
                break;
            }
            // Torn's "from" returns entries strictly after it, so go back one second to pick up the rest
            // of the last second on this page; entries already read are dropped by id.
            from = last - 1;
        }
        if (complete) {
            newest = Math.max(newest, now - OVERLAP_S);
        } else {
            log.warn("Faction {} news backlog is over {} entries; the rest will be read on the next pass",
                    faction, PAGE * MAX_PAGES);
        }
        if (newest != cursor) {
            settings.put(key, newest, null);
        }
        return out;
    }
}
