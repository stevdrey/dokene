// ABOUTME: Proves the export allow-list (issue 547, ADR 0044): every value the provider health telemetry can emit is
// ABOUTME: listed, and an unlisted meter, tag key, tag value or extra tag is not exported.
package io.github.stevdrey.dokene.operations.export;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.stevdrey.dokene.messaging.application.MicrometerProviderHealthTelemetry;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthTelemetry.GateDecision;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthTelemetry.StoreOperation;
import io.github.stevdrey.dokene.messaging.domain.MessagingProviderKey;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthPolicy.RefusalReason;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthSettings.Mode;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthState;
import io.github.stevdrey.dokene.messaging.domain.ProviderProbeResult;
import io.github.stevdrey.dokene.messaging.domain.ProviderSignalKind;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.config.MeterFilterReply;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExportedMetersTest {
    private final ExportedMeters exported = new ExportedMeters();

    @Test
    void everyValueTheProviderHealthTelemetryCanEmitIsListed() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerProviderHealthTelemetry telemetry = new MicrometerProviderHealthTelemetry(registry);
        for (MessagingProviderKey provider : MessagingProviderKey.values()) {
            for (ProviderSignalKind kind : ProviderSignalKind.values()) {
                telemetry.signal(provider, kind);
            }
            for (ProviderHealthState from : ProviderHealthState.values()) {
                for (ProviderHealthState to : ProviderHealthState.values()) {
                    telemetry.transition(provider, from, to);
                }
            }
            for (StoreOperation operation : StoreOperation.values()) {
                telemetry.storeFailure(provider, operation);
            }
            for (Mode mode : Mode.values()) {
                for (GateDecision decision : GateDecision.values()) {
                    telemetry.decision(provider, mode, decision);
                }
            }
            for (RefusalReason reason : RefusalReason.values()) {
                telemetry.refusal(provider, reason);
            }
            for (ProviderProbeResult result : ProviderProbeResult.values()) {
                telemetry.probe(provider, result);
            }
        }

        assertThat(registry.getMeters()).isNotEmpty().allSatisfy(meter ->
                assertThat(exported.accept(meter.getId())).as("%s", meter.getId()).isEqualTo(MeterFilterReply.NEUTRAL));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jvm.memory.used", "http.server.requests", "hikaricp.connections", "dokene.ai.outcomes",
        "dokene.followup", "dokene.followup.backlog.items.by.tenant", "dokene.webhook.dropped"})
    void aMeterThatIsNotListedStaysInside(String name) {
        assertThat(accept(name, Tags.empty())).isEqualTo(MeterFilterReply.DENY);
    }

    @Test
    void aListedMeterWithAnyOtherTagStaysInside() {
        String name = "dokene.followup.backlog.items";

        assertThat(accept(name, Tags.of("state", "DUE"))).isEqualTo(MeterFilterReply.NEUTRAL);
        assertThat(accept(name, Tags.empty())).isEqualTo(MeterFilterReply.DENY);
        assertThat(accept(name, Tags.of("state", "a-tenant-name"))).isEqualTo(MeterFilterReply.DENY);
        assertThat(accept(name, Tags.of("tenant", "DUE"))).isEqualTo(MeterFilterReply.DENY);
        assertThat(accept(name, Tags.of("state", "DUE", "tenant", "x"))).isEqualTo(MeterFilterReply.DENY);
    }

    private MeterFilterReply accept(String name, Tags tags) {
        return exported.accept(new Meter.Id(name, tags, null, null, Meter.Type.GAUGE));
    }
}
