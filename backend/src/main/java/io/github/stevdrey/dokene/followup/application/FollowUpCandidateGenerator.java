// ABOUTME: Recurring follow-up candidate generation (issue 460, ADR 0036): one bounded, idempotent scan of a tenant's due
// ABOUTME: queue, budgeted per candidate (issue 499). Never approves, advances cadence, dispatches or calls a provider.
package io.github.stevdrey.dokene.followup.application;

import io.github.stevdrey.dokene.followup.domain.FollowUpCandidate;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The scan reuses the due queue derivation (ADR 0013), so archived, do-not-contact and unconsented customers, the
 * effective cadence and the tenant's IANA time zone are applied exactly as operators see them. It only inserts candidate
 * rows and their budget admissions: the customer policy, its version and every outbound record stay as they were.
 *
 * <p>The caller (the scheduler wiring, issue 463) chooses the tenant and the cadence of scans; this class takes no
 * tenant from ambient state and must start outside any tenant scope. A scan that records a full batch leaves the rest
 * for the next one, which skips the cycles already recorded, so every due cycle is reached in bounded steps.
 *
 * <p>Every recorded candidate is admitted by {@link FollowUpCandidateAdmission} in the same transaction (issue 499,
 * ADR 0041 amendment). The insert and its admissions run under a savepoint; when the budget admits only the first
 * {@code n} candidates, the savepoint is rolled back, taking the insert and those admissions with it, and the scan
 * records again at most {@code n}. So exactly the candidates that commit are counted, a denied cycle stays due for a
 * later scan, and a scan that records nothing spends nothing. The first admission is asked before the insert, so a
 * budget that is off or already full costs no insert.
 */
@Service
@EnableConfigurationProperties(FollowUpCandidateProperties.class)
public class FollowUpCandidateGenerator {
    private static final Logger log = LoggerFactory.getLogger(FollowUpCandidateGenerator.class);

    private final FollowUpCandidateRepository candidates;
    private final TenantRepository tenants;
    private final TenantContextProvider contexts;
    private final FollowUpCandidateProperties properties;
    private final FollowUpCandidateAdmission admission;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public FollowUpCandidateGenerator(FollowUpCandidateRepository candidates, TenantRepository tenants,
            TenantContextProvider contexts, FollowUpCandidateProperties properties,
            FollowUpCandidateAdmission admission, PlatformTransactionManager transactionManager, Clock clock) {
        this.candidates = Objects.requireNonNull(candidates);
        this.admission = Objects.requireNonNull(admission);
        this.tenants = Objects.requireNonNull(tenants);
        this.contexts = Objects.requireNonNull(contexts);
        this.properties = Objects.requireNonNull(properties);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    /** One bounded scan of {@code tenantId} at the injected clock's instant. */
    public FollowUpCandidateGeneration generate(TenantId tenantId) {
        Objects.requireNonNull(tenantId, "Tenant ID is required");
        if (contexts.currentTenantId().isPresent()) {
            throw new IllegalStateException("Candidate generation must start without a tenant scope");
        }
        Instant evaluatedAt = clock.instant();
        int batchSize = properties.batchSize();
        FollowUpCandidateGeneration result = contexts.callWithTenantId(tenantId,
                () -> transactions.execute(status -> scan(tenantId, evaluatedAt, batchSize)));
        if (!result.recorded().isEmpty()) {
            log.info("Follow-up candidates recorded; tenantId={}, recorded={}, batchFull={}, admissionDenied={}",
                    tenantId.value(), result.recorded().size(), result.batchFull(), result.admissionDenied());
        } else if (result.admissionDenied()) {
            // The budget writes its own rate-limited denial line; this one would repeat on every tick.
            log.debug("Follow-up candidate scan denied by the admission budget; tenantId={}", tenantId.value());
        }
        return result;
    }

    private FollowUpCandidateGeneration scan(TenantId tenantId, Instant evaluatedAt, int batchSize) {
        boolean active = tenants.findById(tenantId).filter(tenant -> tenant.status() == TenantStatus.ACTIVE)
                .isPresent();
        if (!active) {
            return FollowUpCandidateGeneration.inactive(tenantId, evaluatedAt);
        }
        int limit = batchSize;
        boolean denied = false;
        while (true) {
            Round round = new Round(limit);
            // A false answer undoes the insert and the admissions granted under it, so no candidate is kept without
            // its admission and no admission is spent on a candidate that is not kept.
            if (candidates.underSavepoint(() -> round.recordAndAdmit(tenantId, evaluatedAt))) {
                return new FollowUpCandidateGeneration(tenantId, evaluatedAt,
                        FollowUpCandidateGeneration.Outcome.SCANNED, round.recorded,
                        round.recorded.size() >= batchSize, denied);
            }
            if (round.nothingDue) {
                // The one admission asked before the insert was undone with the savepoint.
                return new FollowUpCandidateGeneration(tenantId, evaluatedAt,
                        FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false, denied);
            }
            denied = true;
            if (round.admitted == 0) {
                return new FollowUpCandidateGeneration(tenantId, evaluatedAt,
                        FollowUpCandidateGeneration.Outcome.SCANNED, List.of(), false, true);
            }
            // Strictly smaller than the previous limit, so the loop ends within batchSize rounds; usually one more.
            limit = round.admitted;
        }
    }

    /**
     * One insert of at most {@code limit} candidates and their admissions, under one savepoint. The first admission is
     * asked before the insert, so a budget that is off or full costs no insert at all.
     */
    private final class Round {
        private final int limit;
        private List<FollowUpCandidate> recorded = List.of();
        private int admitted;
        private boolean nothingDue;

        private Round(int limit) {
            this.limit = limit;
        }

        /** Whether every candidate recorded was admitted; {@code false} also undoes an admission nothing used. */
        private boolean recordAndAdmit(TenantId tenantId, Instant evaluatedAt) {
            if (!admission.admit(tenantId)) {
                return false;
            }
            recorded = candidates.recordDueCandidates(tenantId, evaluatedAt, limit);
            if (recorded.isEmpty()) {
                nothingDue = true;
                return false;
            }
            admitted = 1 + admittedPrefix(tenantId, recorded.size() - 1);
            return admitted == recorded.size();
        }
    }

    /** How many of {@code count} candidates, in due order, the budget admits before its first denial. */
    private int admittedPrefix(TenantId tenantId, int count) {
        for (int index = 0; index < count; index++) {
            if (!admission.admit(tenantId)) {
                return index;
            }
        }
        return count;
    }
}
