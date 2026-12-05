package com.familyx.mercbot.e2e;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import javax.sql.DataSource;

/** One real Postgres for the whole test run, started on first use and stopped when the JVM exits. */
final class TestDatabase {

    private static EmbeddedPostgres pg;

    private TestDatabase() {
    }

    static synchronized DataSource dataSource() {
        if (pg == null) {
            try {
                pg = EmbeddedPostgres.builder().start();
            } catch (Exception e) {
                throw new IllegalStateException("Couldn't start the test Postgres", e);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    pg.close();
                } catch (Exception ignored) {
                    // shutting down anyway
                }
            }));
        }
        return pg.getPostgresDatabase();
    }
}
