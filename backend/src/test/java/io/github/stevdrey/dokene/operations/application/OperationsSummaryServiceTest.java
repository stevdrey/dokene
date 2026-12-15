// ABOUTME: Proves a failed provider health section is logged once (issue 545): a failure the reader already logged and
// ABOUTME: counted adds no second warning, while any other failure of the section is still logged by the summary.
package io.github.stevdrey.dokene.operations.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader;
import io.github.stevdrey.dokene.tenant.application.TenantContext;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipId;
import io.github.stevdrey.dokene.tenant.domain.TenantRole;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class OperationsSummaryServiceTest {
    private static final String PROVIDER_HEALTH_LINE = "Operations summary section unavailable; section=PROVIDER_HEALTH";

    private final TenantContextProvider contexts = mock(TenantContextProvider.class);
    private final FollowUpBacklogReader backlog = mock(FollowUpBacklogReader.class);
    private final SchedulerRunStore runs = mock(SchedulerRunStore.class);
    private final ProviderHealthReader providerHealth = mock(ProviderHealthReader.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(OperationsSummaryService.class);
    private OperationsSummaryService service;
    private Level levelBefore;

    @BeforeEach
    void setUp() {
        when(contexts.requireCurrent()).thenReturn(new TenantContext(TenantId.random(),
                new IdentityId(UUID.randomUUID()), TenantMembershipId.random(), TenantRole.VIEWER));
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        OperationsProperties properties = new OperationsProperties(null, null, null);
        OperationsTelemetry telemetry = new OperationsTelemetry(registry);
        service = new OperationsSummaryService(contexts,
                new OperationsSummaryLimiter(properties, telemetry, Clock.systemUTC()), backlog, runs, providerHealth,
                new FollowUpSchedulerProperties(null, null, null, null, null, null, null, null, null), properties,
                telemetry, jdbc, transactions);
        logs.start();
        logger.addAppender(logs);
        // The line that replaces the second warning is a debug line, so it is only seen at this level.
        levelBefore = logger.getLevel();
        logger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        logger.setLevel(levelBefore);
    }

    @Test
    void aReadFailureTheReaderAlreadyLoggedAddsNoSecondWarning() {
        when(providerHealth.read(OperationsSummaryService.PROVIDER))
                .thenThrow(new QueryTimeoutException("canceling statement due to statement timeout"));

        assertThat(service.summary().providerHealth()).isEmpty();

        assertThat(warnings()).noneMatch(line -> line.startsWith(PROVIDER_HEALTH_LINE));
        assertThat(logs.list).filteredOn(event -> event.getLevel() == Level.DEBUG)
                .extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(line -> line.startsWith(PROVIDER_HEALTH_LINE))
                .containsExactly(PROVIDER_HEALTH_LINE + ", exceptionClass=" + QueryTimeoutException.class.getName());
        assertThat(unavailable()).isEqualTo(1);
    }

    @Test
    void aFailureBeforeTheReaderRunsIsStillLoggedOnce() {
        // The statement timeout cannot be set, so no section reaches its reader and none logs on its own.
        when(jdbc.queryForList(anyString(), any(Object[].class)))
                .thenThrow(new QueryTimeoutException("statement timeout not set"));

        assertThat(service.summary().providerHealth()).isEmpty();

        assertThat(warnings()).filteredOn(line -> line.startsWith(PROVIDER_HEALTH_LINE)).containsExactly(
                PROVIDER_HEALTH_LINE + ", exceptionClass=" + QueryTimeoutException.class.getName());
        assertThat(unavailable()).isEqualTo(1);
    }

    @Test
    void aFailureOtherThanDataAccessFromTheReaderIsLoggedOnce() {
        when(providerHealth.read(OperationsSummaryService.PROVIDER)).thenThrow(new IllegalStateException("broken"));

        assertThat(service.summary().providerHealth()).isEmpty();

        assertThat(warnings()).filteredOn(line -> line.startsWith(PROVIDER_HEALTH_LINE)).containsExactly(
                PROVIDER_HEALTH_LINE + ", exceptionClass=" + IllegalStateException.class.getName());
        assertThat(unavailable()).isEqualTo(1);
    }

    private List<String> warnings() {
        return logs.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    private double unavailable() {
        return registry.counter(OperationsTelemetry.SUMMARY_SECTIONS, "section", "PROVIDER_HEALTH", "availability",
                "UNAVAILABLE").count();
    }
}
