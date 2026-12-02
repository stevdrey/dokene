// ABOUTME: Runs one read in its own read only transaction whose first statement sets the statement timeout (ADR 0042),
// ABOUTME: so a summary section or a gauge read can never run longer than the operations read timeout.
package io.github.stevdrey.dokene.operations.application;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class BoundedReadTransaction {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate readOnly;
    private final String timeout;

    BoundedReadTransaction(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Duration timeout) {
        this.jdbc = Objects.requireNonNull(jdbc, "JDBC template is required");
        this.readOnly = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.readOnly.setReadOnly(true);
        this.timeout = Objects.requireNonNull(timeout, "Timeout is required").toMillis() + "ms";
    }

    /** The adapters behind {@code reader} only run their SQL and join this transaction. */
    <T> T read(Supplier<T> reader) {
        return readOnly.execute(status -> {
            jdbc.queryForList("SELECT set_config('statement_timeout', ?, true)", timeout);
            return reader.get();
        });
    }
}
