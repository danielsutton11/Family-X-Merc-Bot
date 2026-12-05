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
                // Postgres's own messages go to the build log, so a failure says why.
                pg = EmbeddedPostgres.builder().setOutputRedirector(ProcessBuilder.Redirect.INHERIT).start();
            } catch (Exception e) {
                String hint = "root".equals(System.getProperty("user.name"))
                        ? " (Postgres refuses to run as root: build as a normal user, as the Dockerfile does)" : "";
                throw new IllegalStateException("Couldn't start the test Postgres" + hint, e);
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
