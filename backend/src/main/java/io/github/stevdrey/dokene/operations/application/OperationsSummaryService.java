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
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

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
    private final BoundedReadTransaction sectionRead;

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
        this.sectionRead = new BoundedReadTransaction(jdbc, transactionManager, properties.summary().readTimeout());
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
                read(Section.PROVIDER_HEALTH, this::readProviderHealth));
    }

    private <T> Optional<T> read(Section section, Supplier<T> reader) {
        try {
            T value = sectionRead.read(reader);
            telemetry.sectionRead(section, true);
            return Optional.of(value);
        } catch (RuntimeException failure) {
            telemetry.sectionRead(section, false);
            if (failure instanceof ReportedByReader reported) {
                log.debug("Operations summary section unavailable; section={}, exceptionClass={}", section,
                        reported.getCause().getClass().getName());
            } else {
                log.warn("Operations summary section unavailable; section={}, exceptionClass={}", section,
                        failure.getClass().getName());
            }
            return Optional.empty();
        }
    }

    /**
     * {@link ProviderHealthReader#read} already logs its own data access failure at warn and counts it on the provider
     * health store's failure meter, so a second warning would double the line for one failure (issue 545). That meter
     * still moves: the store really failed a read, whoever asked. Only a failure thrown by the reader itself is marked;
     * any other failure of the section, such as the statement timeout that could not be set or a transaction that
     * could not begin, is logged here.
     */
    private ProviderHealthStatus readProviderHealth() {
        try {
            return providerHealth.read(PROVIDER);
        } catch (DataAccessException failure) {
            throw new ReportedByReader(failure);
        }
    }

    /** A section failure its reader has already logged at warn and counted. */
    private static final class ReportedByReader extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private ReportedByReader(DataAccessException cause) {
            super(null, cause, false, false);
        }
    }
}
