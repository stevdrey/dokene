// ABOUTME: Wires the operations read model (issues 502 and 503, ADR 0042): binds and validates dokene.operations,
// ABOUTME: checks it against the scheduler and datasource settings, and declares the telemetry and the platform gauges.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
@EnableConfigurationProperties({OperationsProperties.class, FollowUpSchedulerProperties.class})
class OperationsConfiguration {

    @Bean
    OperationsTelemetry operationsTelemetry(ObjectProvider<MeterRegistry> registry) {
        return new OperationsTelemetry(registry.getIfAvailable());
    }

    /**
     * A meter binder: Spring Boot binds it to the registry when one exists, and it is inert otherwise. Each gauge
     * read runs in its own bounded read only transaction, with no tenant context.
     */
    @Bean
    OperationsPlatformGauges operationsPlatformGauges(FollowUpPlatformBacklogReader backlog, SchedulerRunStore runs,
            OperationsProperties properties, OperationsTelemetry telemetry, JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager) {
        BoundedReadTransaction reads = new BoundedReadTransaction(jdbc, transactionManager,
                properties.summary().readTimeout());
        return new OperationsPlatformGauges(properties.metrics().countCap(),
                countCap -> reads.read(() -> backlog.read(countCap)),
                () -> reads.read(runs::sinceLastRan), properties.metrics().refresh(), telemetry);
    }

    @Bean
    OperationsAlertGauges operationsAlertGauges(OperationsProperties properties,
            FollowUpSchedulerProperties scheduler) {
        return new OperationsAlertGauges(properties, scheduler);
    }

    @Bean
    OperationsSettingsValidator operationsSettingsValidator(OperationsProperties operations,
            FollowUpSchedulerProperties scheduler,
            @Value("${dokene.datasource.statement-timeout:25s}") Duration datasourceStatementTimeout) {
        return new OperationsSettingsValidator(operations, scheduler, datasourceStatementTimeout);
    }
}
