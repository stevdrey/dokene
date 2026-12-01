// ABOUTME: Wires the operations read model (issue 502, ADR 0042): binds and validates dokene.operations, checks it
// ABOUTME: against the scheduler and datasource settings, and declares the telemetry, which counts only with a registry.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({OperationsProperties.class, FollowUpSchedulerProperties.class})
class OperationsConfiguration {

    @Bean
    OperationsTelemetry operationsTelemetry(ObjectProvider<MeterRegistry> registry) {
        return new OperationsTelemetry(registry.getIfAvailable());
    }

    @Bean
    OperationsSettingsValidator operationsSettingsValidator(OperationsProperties operations,
            FollowUpSchedulerProperties scheduler,
            @Value("${dokene.datasource.statement-timeout:25s}") Duration datasourceStatementTimeout) {
        return new OperationsSettingsValidator(operations, scheduler, datasourceStatementTimeout);
    }
}
