// ABOUTME: Production candidate admission (issue 499): one AdmissionBudget.admitCandidate call per recorded candidate,
// ABOUTME: so the tenant's daily candidate budget (ADR 0041) bounds what recurring generation can record.
package io.github.stevdrey.dokene.followup.application;

import io.github.stevdrey.dokene.admission.AdmissionBudget;
import io.github.stevdrey.dokene.admission.AdmissionDecision;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Every denial reason, {@code SWITCH_OFF} and {@code STATE_UNAVAILABLE} included, answers {@code false}: the budget
 * fails closed, so generation does too. The reason stays in the budget's own counters and logs. A lost database
 * connection is raised by the budget and fails the scan, which the scheduler counts as a stage failure.
 */
@Component
class FollowUpCandidateBudgetAdapter implements FollowUpCandidateAdmission {
    private final AdmissionBudget budget;

    FollowUpCandidateBudgetAdapter(AdmissionBudget budget) {
        this.budget = Objects.requireNonNull(budget, "Admission budget is required");
    }

    @Override
    public boolean admit(TenantId tenantId) {
        return budget.admitCandidate(tenantId) instanceof AdmissionDecision.Admitted;
    }
}
