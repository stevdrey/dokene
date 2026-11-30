// ABOUTME: The result of one tenant's candidate scan (issue 460, ADR 0036): what it recorded, when, and whether the
// ABOUTME: batch filled so the caller knows more due cycles may remain for a later scan.
package io.github.stevdrey.dokene.followup.application;

import io.github.stevdrey.dokene.followup.domain.FollowUpCandidate;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * @param batchFull {@code true} when the scan recorded a full batch, so more due cycles may remain; {@code false} does
 *        not prove that none remain, because a concurrent scan may have recorded some of the cycles this one skipped
 * @param admissionDenied {@code true} when candidate admission denied or limited the scan (issue 499); {@code recorded}
 *        then holds only the admitted candidates and any refused cycle stays due. The first admission is asked before
 *        due cycles are evaluated, so a refusal of it does not prove that any cycle was due: it is not a backlog
 *        signal
 */
public record FollowUpCandidateGeneration(TenantId tenantId, Instant evaluatedAt, Outcome outcome,
        List<FollowUpCandidate> recorded, boolean batchFull, boolean admissionDenied) {

    public enum Outcome {
        /** The scan ran; {@code recorded} may be empty when every due cycle already has a candidate. */
        SCANNED,
        /** The tenant is missing or not active, so nothing was scanned. */
        TENANT_INACTIVE
    }

    public FollowUpCandidateGeneration {
        Objects.requireNonNull(tenantId);
        Objects.requireNonNull(evaluatedAt);
        Objects.requireNonNull(outcome);
        recorded = List.copyOf(recorded);
    }

    /** A scan the candidate budget did not limit. */
    public FollowUpCandidateGeneration(TenantId tenantId, Instant evaluatedAt, Outcome outcome,
            List<FollowUpCandidate> recorded, boolean batchFull) {
        this(tenantId, evaluatedAt, outcome, recorded, batchFull, false);
    }

    static FollowUpCandidateGeneration inactive(TenantId tenantId, Instant evaluatedAt) {
        return new FollowUpCandidateGeneration(tenantId, evaluatedAt, Outcome.TENANT_INACTIVE, List.of(), false);
    }
}
