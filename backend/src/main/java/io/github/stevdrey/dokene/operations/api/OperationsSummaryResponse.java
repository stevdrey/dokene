// ABOUTME: The JSON contract of GET /api/operations/summary (issue 502, ADR 0042): three sections with closed values.
// ABOUTME: An unavailable section is exactly {"availability":"UNAVAILABLE"}; no identifier is ever part of it.
package io.github.stevdrey.dokene.operations.api;

import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.CappedCount;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.FollowUpBacklog;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader.ProviderHealthStatus;
import io.github.stevdrey.dokene.messaging.domain.MessagingProviderKey;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthState;
import io.github.stevdrey.dokene.operations.application.LastRunState;
import io.github.stevdrey.dokene.operations.application.OperationsSummaryService;
import io.github.stevdrey.dokene.operations.application.OperationsSummaryService.OperationsSummary;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

public record OperationsSummaryResponse(BacklogSection backlog, LastRunSection lastRun,
        ProviderHealthSection providerHealth) {

    public enum Availability {
        AVAILABLE,
        UNAVAILABLE
    }

    public sealed interface BacklogSection permits Backlog, Unavailable {
    }

    public sealed interface LastRunSection permits LastRun, Unavailable {
    }

    public sealed interface ProviderHealthSection permits ProviderHealth, Unavailable {
    }

    /** A section whose read failed or timed out. */
    public record Unavailable(Availability availability)
            implements BacklogSection, LastRunSection, ProviderHealthSection {
        static final Unavailable INSTANCE = new Unavailable(Availability.UNAVAILABLE);
    }

    public record Count(int count, boolean capped) {
        static Count of(CappedCount count) {
            return new Count(count.count(), count.capped());
        }
    }

    /** {@code oldestDueAgeSeconds} is null when no item is due. */
    public record Backlog(Availability availability, Count pending, Count due, Count claimed, Count expiredClaims,
            Count retry, Count exhausted, Long oldestDueAgeSeconds) implements BacklogSection {
    }

    /** The state only: no time, count or cut short flag, because those reflect all tenants' work together. */
    public record LastRun(Availability availability, LastRunState state) implements LastRunSection {
    }

    /** The time of the last signal is withheld: it moves whenever any tenant sends. */
    public record ProviderHealth(Availability availability, MessagingProviderKey provider, ProviderHealthState state,
            Instant stateChangedAt) implements ProviderHealthSection {
    }

    static OperationsSummaryResponse from(OperationsSummary summary) {
        return new OperationsSummaryResponse(
                summary.backlog().<BacklogSection>map(OperationsSummaryResponse::backlog)
                        .orElse(Unavailable.INSTANCE),
                summary.lastRun().<LastRunSection>map(state -> new LastRun(Availability.AVAILABLE, state))
                        .orElse(Unavailable.INSTANCE),
                summary.providerHealth().<ProviderHealthSection>map(OperationsSummaryResponse::providerHealth)
                        .orElse(Unavailable.INSTANCE));
    }

    private static Backlog backlog(FollowUpBacklog backlog) {
        return new Backlog(Availability.AVAILABLE, Count.of(backlog.pending()), Count.of(backlog.due()),
                Count.of(backlog.claimed()), Count.of(backlog.expiredClaims()), Count.of(backlog.retry()),
                Count.of(backlog.exhausted()), backlog.oldestDueAge().map(age -> age.toSeconds()).orElse(null));
    }

    private static ProviderHealth providerHealth(ProviderHealthStatus status) {
        return new ProviderHealth(Availability.AVAILABLE, OperationsSummaryService.PROVIDER, status.state(),
                status.stateChangedAt().truncatedTo(ChronoUnit.SECONDS));
    }
}
