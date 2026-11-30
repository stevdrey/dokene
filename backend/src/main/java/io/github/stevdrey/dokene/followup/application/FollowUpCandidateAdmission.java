// ABOUTME: Port through which candidate generation counts each recorded candidate against the shared admission budget
// ABOUTME: (issue 499, ADR 0041 amendment). A denial is not a failure: the cycle stays due and a later scan records it.
package io.github.stevdrey.dokene.followup.application;

import io.github.stevdrey.dokene.tenant.domain.TenantId;

/**
 * Implemented over {@code AdmissionBudget.admitCandidate} by {@link FollowUpCandidateBudgetAdapter}. The generator
 * calls it once per candidate it recorded, in due order, inside the scan's read write transaction with
 * {@code tenantId} in the tenant context, so an admission counts only if the scan commits it.
 */
@FunctionalInterface
public interface FollowUpCandidateAdmission {

    /**
     * Whether one more candidate of {@code tenantId} may be recorded now. {@code false} for every denial, including a
     * budget switched off or a budget state that cannot be trusted.
     */
    boolean admit(TenantId tenantId);
}
