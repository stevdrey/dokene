// ABOUTME: Proves V55 (issue 546) in a database of its own: it gives up on a busy ledger in bounded time and leaves V54
// ABOUTME: intact, succeeds when run again, and creates exactly the index the platform backlog count needs.
package io.github.stevdrey.dokene.tenant.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

class OpenFollowUpWorkIndexMigrationIntegrationTest {
    private static final String INDEX = "ix_follow_up_work_items_open_state";
    /** Well above V55's own lock timeout, and the reason a migration without one fails here instead of hanging. */
    private static final long GIVES_UP_WITHIN_SECONDS = 30;

    @Test
    void aBusyLedgerStopsTheMigrationInBoundedTimeAndARetryCompletesIt() throws Exception {
        String url = databaseAt("54");
        Flyway upgrade = flyway(url, "55");

        try (Connection writer = migrationConnection(url)) {
            writer.setAutoCommit(false);
            insertPendingItem(writer);

            CompletableFuture<Throwable> attempt = CompletableFuture.supplyAsync(() -> failureOf(upgrade));
            Throwable failure;
            try {
                failure = attempt.get(GIVES_UP_WITHIN_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException unbounded) {
                writer.rollback();
                attempt.get(GIVES_UP_WITHIN_SECONDS, TimeUnit.SECONDS);
                throw new AssertionError("V55 waited for the ledger lock without a bound", unbounded);
            }

            assertThat(sqlState(failure)).isEqualTo("55P03");
            assertThat(upgrade.info().current().getVersion().getVersion()).isEqualTo("54");
            try (Connection other = migrationConnection(url)) {
                assertThat(count(other, "SELECT count(*) FROM dokene.flyway_schema_history WHERE version = '55'"))
                        .isZero();
                assertThat(count(other, "SELECT count(*) FROM pg_class WHERE relname = ?", INDEX)).isZero();
                // Nothing of the attempt is left in the lock queue: another writer goes through at once.
                execute(other, "SET lock_timeout = '1s'");
                execute(other, "UPDATE dokene.follow_up_work_items SET updated_at = now() WHERE false");
            }
            writer.commit();
        }

        assertThat(upgrade.migrate().success).isTrue();
        assertThat(upgrade.info().current().getVersion().getVersion()).isEqualTo("55");
        try (Connection migration = migrationConnection(url)) {
            assertThat(hasTheOpenStateIndex(migration)).isTrue();
            assertThat(count(migration, "SELECT count(*) FROM dokene.follow_up_work_items WHERE state = 'PENDING'"))
                    .isEqualTo(1);
        }
    }

    /** The variants are what a check for the two state names alone would let through. */
    @Test
    void onlyTheExactIndexMeetsTheContract() throws Exception {
        try (Connection migration = migrationConnection(databaseAt("55"))) {
            assertThat(hasTheOpenStateIndex(migration)).isTrue();

            execute(migration, "DROP INDEX dokene." + INDEX);
            assertThat(hasTheOpenStateIndex(migration)).as("missing").isFalse();

            for (String variant : new String[] {
                    "(state) WHERE state NOT IN ('PENDING', 'RETRY_DUE')",
                    "(state) WHERE state IN ('PENDING', 'RETRY_DUE', 'COMPLETED')",
                    "(state) WHERE state IN ('PENDING')",
                    "(state)",
                    "(tenant_id) WHERE state IN ('PENDING', 'RETRY_DUE')",
                    "(state, tenant_id) WHERE state IN ('PENDING', 'RETRY_DUE')"}) {
                execute(migration, "CREATE INDEX " + INDEX + " ON dokene.follow_up_work_items " + variant);
                assertThat(hasTheOpenStateIndex(migration)).as(variant).isFalse();
                execute(migration, "DROP INDEX dokene." + INDEX);
            }
        }
    }

    /** One plain key on state, usable, for exactly the two open states, as the pinned PostgreSQL prints them back. */
    private static boolean hasTheOpenStateIndex(Connection connection) throws SQLException {
        return count(connection, """
                SELECT count(*) FROM pg_index AS i
                WHERE i.indexrelid = to_regclass(?) AND i.indrelid = 'dokene.follow_up_work_items'::regclass
                    AND i.indisvalid AND i.indisready AND i.indnatts = 1
                    AND pg_get_indexdef(i.indexrelid, 1, false) = 'state'
                    AND pg_get_expr(i.indpred, i.indrelid) = ?
                """, "dokene." + INDEX, "((state)::text = ANY ((ARRAY['PENDING'::character varying, "
                + "'RETRY_DUE'::character varying])::text[]))") == 1;
    }

    private static String databaseAt(String version) throws SQLException {
        String url = TenantSecurityIntegrationFixture.createEmptyDatabase(
                "open_index_" + UUID.randomUUID().toString().replace("-", ""));
        assertThat(flyway(url, version).migrate().success).isTrue();
        return url;
    }

    private static Throwable failureOf(Flyway flyway) {
        try {
            flyway.migrate();
            return null;
        } catch (RuntimeException failure) {
            return failure;
        }
    }

    private static String sqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static void insertPendingItem(Connection connection) throws SQLException {
        UUID tenant = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        UUID candidate = UUID.randomUUID();
        TenantSecurityIntegrationFixture.executeUpdate(connection, """
                INSERT INTO dokene.tenants (id, display_name, status, created_at, updated_at)
                VALUES (?, 'Index migration fixture', 'ACTIVE', now(), now())
                """, tenant);
        TenantSecurityIntegrationFixture.executeUpdate(connection, """
                INSERT INTO dokene.customers (id, tenant_id, display_name, status, created_at, updated_at)
                VALUES (?, ?, 'Index migration fixture', 'ACTIVE', now(), now())
                """, customer, tenant);
        TenantSecurityIntegrationFixture.executeUpdate(connection, """
                INSERT INTO dokene.follow_up_candidates (id, tenant_id, customer_id, due_date, timing_source,
                    effective_cadence_days, policy_version, generated_on, generated_at)
                VALUES (?, ?, ?, current_date, 'EXPLICIT_DATE', 7, 1, current_date, now())
                """, candidate, tenant, customer);
        TenantSecurityIntegrationFixture.executeUpdate(connection, """
                INSERT INTO dokene.follow_up_work_items
                    (candidate_id, tenant_id, customer_id, due_date, state, available_at, enqueued_at, updated_at)
                VALUES (?, ?, ?, current_date, 'PENDING', now(), now(), now())
                """, candidate, tenant, customer);
    }

    private static Flyway flyway(String url, String target) {
        return Flyway.configure()
                .dataSource(url, TenantSecurityIntegrationFixture.MIGRATION_ROLE,
                        TenantSecurityIntegrationFixture.MIGRATION_PASSWORD)
                .schemas("dokene")
                .defaultSchema("dokene")
                .createSchemas(true)
                .cleanDisabled(true)
                .target(target)
                .load();
    }

    private static Connection migrationConnection(String url) throws SQLException {
        return DriverManager.getConnection(url, TenantSecurityIntegrationFixture.MIGRATION_ROLE,
                TenantSecurityIntegrationFixture.MIGRATION_PASSWORD);
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static int count(Connection connection, String sql, Object... parameters) throws SQLException {
        return TenantSecurityIntegrationFixture.queryInt(connection, sql, parameters);
    }
}
