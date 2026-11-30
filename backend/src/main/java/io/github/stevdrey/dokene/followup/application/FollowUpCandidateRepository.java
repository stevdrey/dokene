// ABOUTME: Persistence port for recurring follow-up candidates (issue 460, ADR 0036): an idempotent, bounded insert of
// ABOUTME: the due cycles the due queue derivation reports, and a tenant-scoped read in due order.
package io.github.stevdrey.dokene.followup.application;

import io.github.stevdrey.dokene.followup.domain.FollowUpCandidate;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;

public interface FollowUpCandidateRepository {

    /**
     * Records a candidate for at most {@code limit} due or overdue customers whose current cycle has none yet, in
     * {@code dueDate, customerId} order, using the same eligibility, cadence and tenant time zone as the due queue.
     * Runs in the caller's transaction under a trusted tenant scope. A cycle another run recorded first is skipped, so
     * concurrent runs together record each cycle once.
     * The insert records nothing when the tenant is not active at the time of the statement.
     *
     * @return the candidates this call recorded, in due order
     */
    List<FollowUpCandidate> recordDueCandidates(TenantId tenantId, Instant evaluatedAt, int limit);

    /**
     * The oldest {@code limit} of the tenant's candidates in {@code dueDate, customerId} order, for diagnostics and
     * tests. It is not paged: paging and claiming belong to the work ledger (issue 458).
     *
     * @throws IllegalArgumentException when {@code limit} is not positive
     */
    List<FollowUpCandidate> findCandidates(TenantId tenantId, int limit);

    /**
     * Runs {@code work} under a savepoint of the caller's transaction (issue 499). When it answers {@code false},
     * everything it wrote, candidates and budget admissions alike, is rolled back to the savepoint and the transaction
     * stays usable; when it answers {@code true}, the savepoint is released and its writes commit with the caller.
     * An exception from {@code work} rolls back to the savepoint as well and is then rethrown.
     *
     * @return what {@code work} answered
     * @throws IllegalStateException when no transaction is active
     */
    boolean underSavepoint(BooleanSupplier work);
}
