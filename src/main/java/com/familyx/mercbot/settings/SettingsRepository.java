package com.familyx.mercbot.settings;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Key/value store for leader settings and internal state (channel layout, poll cursors).
 * Every write bumps the version so changes can be audited (scope doc section 9).
 *
 * <p>Reads are kept in memory for {@link #CACHE_FOR}: the board watcher alone reads several
 * settings a second. Writes through {@link #put} update the copy straight away, so changes made
 * in the bot apply at once; a value changed by hand in the database applies within 30 seconds.
 */
@Repository
public class SettingsRepository {

    static final Duration CACHE_FOR = Duration.ofSeconds(30);

    /** The stored JSON (empty when the key has no row) and when the copy runs out. */
    private record Cached(Optional<String> json, Instant until) { }

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public SettingsRepository(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public <T> Optional<T> get(String key, TypeReference<T> type) {
        return raw(key)
                .map(json -> {
                    try {
                        return mapper.readValue(json, type);
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Bad JSON in setting " + key, e);
                    }
                });
    }

    public <T> Optional<T> get(String key, Class<T> type) {
        return raw(key)
                .map(json -> {
                    try {
                        return mapper.readValue(json, type);
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Bad JSON in setting " + key, e);
                    }
                });
    }

    public void put(String key, Object value, Long changedBy) {
        String json;
        try {
            json = mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Can't serialise setting " + key, e);
        }
        jdbc.sql("""
                        INSERT INTO settings (key, value, changed_by) VALUES (?, ?::jsonb, ?)
                        ON CONFLICT (key) DO UPDATE
                        SET value = EXCLUDED.value, version = settings.version + 1,
                            changed_by = EXCLUDED.changed_by, changed_at = now()""")
                .params(key, json, changedBy).update();
        cache.put(key, new Cached(Optional.of(json), Instant.now().plus(CACHE_FOR)));
    }

    /** The stored JSON text, from memory when the copy is under 30 seconds old. */
    private Optional<String> raw(String key) {
        Instant now = Instant.now();
        Cached c = cache.get(key);
        if (c != null && c.until().isAfter(now)) {
            return c.json();
        }
        Optional<String> json = jdbc.sql("SELECT value::text FROM settings WHERE key = ?").param(key)
                .query(String.class).optional();
        // Only store it if no write came in while reading: a put's newer value always wins.
        Cached fresh = new Cached(json, now.plus(CACHE_FOR));
        if (c == null) {
            cache.putIfAbsent(key, fresh);
        } else {
            cache.replace(key, c, fresh);
        }
        return json;
    }

    /** Forgets every copy, so the next reads go to the database (after the table was changed directly). */
    public void clearCache() {
        cache.clear();
    }
}
