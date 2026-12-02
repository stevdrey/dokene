// ABOUTME: JDBC store of the scheduler_runs row (issue 502, ADR 0042). The write is one UPDATE in its own transaction
// ABOUTME: with lock and statement timeouts, so a scheduler thread never waits on it longer than the read timeout.
package io.github.stevdrey.dokene.operations.persistence.jdbc;

import io.github.stevdrey.dokene.operations.application.OperationsProperties;
import io.github.stevdrey.dokene.operations.application.SchedulerRunStore;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.IncorrectResultSizeDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
public class JdbcSchedulerRunStore implements SchedulerRunStore {
    private static final String SCHEDULER = "FOLLOW_UP";
    /** Last writer wins across instances. The ran time and the cut short flag move only when the tick ran. */
    private static final String RECORD = """
            UPDATE dokene.scheduler_runs
            SET last_outcome = ?,
                last_recorded_at = statement_timestamp(),
                last_ran_at = CASE WHEN ? THEN statement_timestamp() ELSE last_ran_at END,
                last_cut_short = CASE WHEN ? THEN ? ELSE last_cut_short END
            WHERE scheduler = ?
            """;
    /** The age comes from the database in the same statement, so instances with clock skew still agree. */
    private static final String READ = """
            SELECT last_outcome,
                   floor(extract(epoch FROM statement_timestamp() - last_recorded_at) * 1000)::bigint AS recorded_ms_ago
            FROM dokene.scheduler_runs
            WHERE scheduler = ?
            """;
    private static final String SINCE_LAST_RAN = """
            SELECT floor(extract(epoch FROM statement_timestamp() - last_ran_at))::bigint AS ran_seconds_ago
            FROM dokene.scheduler_runs
            WHERE scheduler = ?
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate ownTransaction;
    private final String timeout;

    public JdbcSchedulerRunStore(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
            OperationsProperties properties) {
        this.jdbc = Objects.requireNonNull(jdbc, "JDBC template is required");
        this.ownTransaction = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        // Never part of a caller's transaction: the scheduler thread has none, and the timeouts must be this write's.
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.timeout = properties.summary().readTimeout().toMillis() + "ms";
    }

    @Override
    public void record(RunOutcome outcome, boolean cutShort) {
        boolean ran = outcome == RunOutcome.RAN;
        ownTransaction.executeWithoutResult(status -> {
            jdbc.queryForList("SELECT set_config('lock_timeout', ?, true), set_config('statement_timeout', ?, true)",
                    timeout, timeout);
            int updated = jdbc.update(RECORD, outcome.name(), ran, ran, cutShort, SCHEDULER);
            if (updated != 1) {
                // The migration seeds the row; without it nothing is recorded, which must count as a failure.
                throw new IncorrectResultSizeDataAccessException("The scheduler run row is missing", 1, updated);
            }
        });
    }

    @Override
    public SchedulerRun read() {
        return jdbc.queryForObject(READ, (row, index) -> {
            String outcome = row.getString("last_outcome");
            long recordedMillisAgo = row.getLong("recorded_ms_ago");
            Optional<Duration> sinceRecorded = row.wasNull() ? Optional.empty()
                    : Optional.of(Duration.ofMillis(recordedMillisAgo));
            return new SchedulerRun(Optional.ofNullable(outcome).map(RunOutcome::valueOf), sinceRecorded);
        }, SCHEDULER);
    }

    @Override
    public Optional<Duration> sinceLastRan() {
        return jdbc.queryForObject(SINCE_LAST_RAN, (row, index) -> {
            long ranSecondsAgo = row.getLong("ran_seconds_ago");
            return row.wasNull() ? Optional.<Duration>empty() : Optional.of(Duration.ofSeconds(ranSecondsAgo));
        }, SCHEDULER);
    }
}
