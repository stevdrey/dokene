// ABOUTME: Counts one tenant's follow-up work items by state in a single statement (issue 502, ADR 0042). Each count
// ABOUTME: stops at the cap plus one row, and the explicit tenant predicate runs under row level security as well.
package io.github.stevdrey.dokene.followup.persistence.jdbc;

import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcFollowUpBacklogReader implements FollowUpBacklogReader {
    /**
     * What each backlog count means. Times compare with the statement's database clock. V54's platform count function
     * repeats these predicates in SQL without the tenant filter; a test proves the two agree, so change both together.
     */
    static final String PENDING = "state = 'PENDING'";
    static final String DUE = "state IN ('PENDING', 'RETRY_DUE') AND available_at <= statement_timestamp()";
    static final String CLAIMED = "state = 'CLAIMED'";
    static final String EXPIRED_CLAIMS = "state = 'CLAIMED' AND lease_expires_at < statement_timestamp()";
    static final String RETRY = "state = 'RETRY_DUE'";
    static final String EXHAUSTED = "state = 'EXHAUSTED' AND collapsed_into IS NULL";

    private static final String TENANT_BACKLOG = "SELECT " + cappedCount(PENDING) + " AS pending, "
            + cappedCount(DUE) + " AS due, " + cappedCount(CLAIMED) + " AS claimed, "
            + cappedCount(EXPIRED_CLAIMS) + " AS expired_claims, " + cappedCount(RETRY) + " AS retry, "
            + cappedCount(EXHAUSTED) + " AS exhausted, "
            + "(SELECT floor(extract(epoch FROM statement_timestamp() - available_at))::bigint "
            + "FROM dokene.follow_up_work_items WHERE tenant_id = ? AND " + DUE
            + " ORDER BY available_at LIMIT 1) AS oldest_due_seconds";
    private static final int COUNTS = 6;

    private final JdbcTemplate jdbc;

    public JdbcFollowUpBacklogReader(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "JDBC template is required");
    }

    @Override
    public FollowUpBacklog read(TenantId tenant, int countCap) {
        Objects.requireNonNull(tenant, "Tenant is required");
        if (countCap < 1) {
            throw new IllegalArgumentException("Count cap must be positive");
        }
        Object[] arguments = new Object[COUNTS * 2 + 1];
        for (int count = 0; count < COUNTS; count++) {
            arguments[count * 2] = tenant.value();
            // One row past the cap is enough to know the count is capped.
            arguments[count * 2 + 1] = countCap + 1;
        }
        arguments[COUNTS * 2] = tenant.value();
        return jdbc.queryForObject(TENANT_BACKLOG, (row, index) -> map(row, countCap), arguments);
    }

    private static String cappedCount(String predicate) {
        return "(SELECT count(*) FROM (SELECT 1 FROM dokene.follow_up_work_items WHERE tenant_id = ? AND "
                + predicate + " LIMIT ?) matched)";
    }

    private static FollowUpBacklog map(ResultSet row, int countCap) throws SQLException {
        long oldestDueSeconds = row.getLong("oldest_due_seconds");
        Optional<Duration> oldestDueAge = row.wasNull() ? Optional.empty()
                : Optional.of(Duration.ofSeconds(oldestDueSeconds));
        return new FollowUpBacklog(capped(row, "pending", countCap), capped(row, "due", countCap),
                capped(row, "claimed", countCap), capped(row, "expired_claims", countCap),
                capped(row, "retry", countCap), capped(row, "exhausted", countCap), oldestDueAge);
    }

    private static CappedCount capped(ResultSet row, String column, int countCap) throws SQLException {
        int matched = row.getInt(column);
        return new CappedCount(Math.min(matched, countCap), matched > countCap);
    }
}
