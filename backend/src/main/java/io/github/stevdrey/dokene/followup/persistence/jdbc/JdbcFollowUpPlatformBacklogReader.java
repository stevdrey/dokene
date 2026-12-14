// ABOUTME: Reads the platform backlog totals through V54's function (issue 503, ADR 0042): a signed maintenance
// ABOUTME: capability for its own task lets it count past tenant RLS, and it hands back totals and one age only.
package io.github.stevdrey.dokene.followup.persistence.jdbc;

import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader;
import io.github.stevdrey.dokene.tenant.application.DatabaseContextSigner;
import io.github.stevdrey.dokene.tenant.application.MaintenanceTask;
import io.github.stevdrey.dokene.tenant.application.SignedDatabaseContext;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcFollowUpPlatformBacklogReader implements FollowUpPlatformBacklogReader {
    private static final String PLATFORM_BACKLOG = """
            SELECT pending, due, claimed, expired_claims, retry_due, exhausted, oldest_due_seconds
            FROM dokene.count_follow_up_backlog(?, ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final DatabaseContextSigner signer;

    public JdbcFollowUpPlatformBacklogReader(JdbcTemplate jdbc, DatabaseContextSigner signer) {
        this.jdbc = Objects.requireNonNull(jdbc, "JDBC template is required");
        this.signer = Objects.requireNonNull(signer, "Signer is required");
    }

    @Override
    public PlatformBacklog read(int maxCount) {
        if (maxCount < 1) {
            throw new IllegalArgumentException("Count cap must be positive");
        }
        if (maxCount > MAX_COUNT) {
            throw new IllegalArgumentException("Count cap must be at most " + MAX_COUNT);
        }
        SignedDatabaseContext capability = signer.issueMaintenanceContext(MaintenanceTask.OPERATIONS_BACKLOG);
        // The function returns no row when it refuses the capability; queryForObject raises that, so a refusal is
        // a failed read and never a backlog of zero.
        return jdbc.queryForObject(PLATFORM_BACKLOG, (row, index) -> map(row), capability.payload(),
                capability.signature(), maxCount);
    }

    private static PlatformBacklog map(ResultSet row) throws SQLException {
        long oldestDueSeconds = row.getLong("oldest_due_seconds");
        Optional<Duration> oldestDueAge = row.wasNull() ? Optional.empty()
                : Optional.of(Duration.ofSeconds(oldestDueSeconds));
        return new PlatformBacklog(row.getLong("pending"), row.getLong("due"), row.getLong("claimed"),
                row.getLong("expired_claims"), row.getLong("retry_due"), row.getLong("exhausted"), oldestDueAge);
    }
}
