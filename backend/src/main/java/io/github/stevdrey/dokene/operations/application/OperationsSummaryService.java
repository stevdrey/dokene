// ABOUTME: Joins the tenant's follow-up backlog, the scheduler's last run state and the provider health into one
// ABOUTME: summary (issue 502, ADR 0042). Each section is read in its own bounded read only transaction.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.FollowUpBacklog;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader.ProviderHealthStatus;
import io.github.stevdrey.dokene.messaging.domain.MessagingProviderKey;
import io.github.stevdrey.dokene.operations.application.OperationsTelemetry.Section;
import io.github.stevdrey.dokene.tenant.application.TenantContext;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Not transactional on purpose: one transaction around all three reads would let one slow or failed section take the
 * others with it. The adapters only run their SQL and join the section's transaction.
 */
@Service
public class OperationsSummaryService {
    /** The only messaging provider; its health row is platform state with no tenant data. */
    public static final MessagingProviderKey PROVIDER = MessagingProviderKey.META_WHATSAPP;
    private static final Logger log = LoggerFactory.getLogger(OperationsSummaryService.class);

    private final TenantContextProvider contexts;
    private final OperationsSummaryLimiter limiter;
    private final FollowUpBacklogReader backlog;
    private final SchedulerRunStore runs;
    private final ProviderHealthReader providerHealth;
    private final FollowUpSchedulerProperties scheduler;
    private final OperationsProperties properties;
    private final OperationsTelemetry telemetry;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate sectionRead;
    private final String readTimeout;

    public OperationsSummaryService(TenantContextProvider contexts, OperationsSummaryLimiter limiter,
            FollowUpBacklogReader backlog, SchedulerRunStore runs, ProviderHealthReader providerHealth,
            FollowUpSchedulerProperties scheduler, OperationsProperties properties, OperationsTelemetry telemetry,
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.contexts = Objects.requireNonNull(contexts);
        this.limiter = Objects.requireNonNull(limiter);
        this.backlog = Objects.requireNonNull(backlog);
        this.runs = Objects.requireNonNull(runs);
        this.providerHealth = Objects.requireNonNull(providerHealth);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.properties = Objects.requireNonNull(properties);
        this.telemetry = Objects.requireNonNull(telemetry);
        this.jdbc = Objects.requireNonNull(jdbc);
        this.sectionRead = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.sectionRead.setReadOnly(true);
        this.readTimeout = properties.summary().readTimeout().toMillis() + "ms";
    }

    /** A section is empty when its read failed or timed out: unknown is never shown as zero or healthy. */
    public record OperationsSummary(Optional<FollowUpBacklog> backlog, Optional<LastRunState> lastRun,
            Optional<ProviderHealthStatus> providerHealth) {
    }

    /**
     * The summary of the tenant in context. The caller's permission is checked before this is reached.
     *
     * @throws OperationsRateLimitedException when the caller is over the call budget; no statement runs then
     */
    public OperationsSummary summary() {
        TenantContext caller = contexts.requireCurrent();
        limiter.admit(caller.tenantId(), caller.identityId());
        int countCap = properties.summary().countCap();
        boolean schedulerActiveHere = scheduler.generationActive() || scheduler.processingActive();
        return new OperationsSummary(
                read(Section.BACKLOG, () -> backlog.read(caller.tenantId(), countCap)),
                read(Section.LAST_RUN, () -> LastRunState.decide(runs.read(), properties.lastRunStaleAfter(),
                        schedulerActiveHere)),
                read(Section.PROVIDER_HEALTH, () -> providerHealth.read(PROVIDER)));
    }

    private <T> Optional<T> read(Section section, Supplier<T> reader) {
        try {
            T value = sectionRead.execute(status -> {
                jdbc.queryForList("SELECT set_config('statement_timeout', ?, true)", readTimeout);
                return reader.get();
            });
            telemetry.sectionRead(section, true);
            return Optional.of(value);
        } catch (RuntimeException failure) {
            telemetry.sectionRead(section, false);
            log.warn("Operations summary section unavailable; section={}, exceptionClass={}", section,
                    failure.getClass().getName());
            return Optional.empty();
        }
    }
}
