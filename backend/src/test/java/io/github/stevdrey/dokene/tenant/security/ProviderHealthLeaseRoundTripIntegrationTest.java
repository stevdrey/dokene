// ABOUTME: Issue 477: a probe lease token survives the PostgreSQL round trip, so a probe result under a non-default
// ABOUTME: whole-millisecond probe-lease is applied by the real JDBC store instead of being discarded as superseded.
package io.github.stevdrey.dokene.tenant.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.stevdrey.dokene.messaging.application.ProviderHealthStore;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthStore.LeaseAttempt;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthStore.ProbeApplication;
import io.github.stevdrey.dokene.messaging.domain.MessagingProviderKey;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthState;
import io.github.stevdrey.dokene.messaging.domain.ProviderProbeResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {"dokene.ai.provider=fake", "dokene.messaging.provider-health.mode=enforce",
        "dokene.messaging.provider-health.probe-lease=10001ms"})
class ProviderHealthLeaseRoundTripIntegrationTest {
    private static final MessagingProviderKey PROVIDER = MessagingProviderKey.META_WHATSAPP;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        TenantSecurityIntegrationFixture.configure(registry);
    }

    @Autowired ProviderHealthStore store;

    /** The row is platform state shared by every suite: start from the V49 seed and leave it that way. */
    @BeforeEach
    void startFromTheSeededRow() throws Exception {
        FollowUpProviderHealthIntegrationTest.restoreSeededHealthRow();
    }

    @AfterEach
    void restoreSeededHealth() throws Exception {
        FollowUpProviderHealthIntegrationTest.restoreSeededHealthRow();
    }

    @Test
    void aProbeResultUnderAWholeMillisecondLeaseIsAppliedAfterTheDatabaseRoundTrip() {
        LeaseAttempt attempt = store.takeLease(PROVIDER);
        assertThat(attempt).isInstanceOf(LeaseAttempt.Taken.class);

        ProbeApplication result = store.finishProbe(PROVIDER, ((LeaseAttempt.Taken) attempt).token(),
                ProviderProbeResult.PASSED);

        assertThat(result).isInstanceOfSatisfying(ProbeApplication.Applied.class, applied -> {
            assertThat(applied.snapshot().row().state()).isEqualTo(ProviderHealthState.HEALTHY);
            assertThat(applied.snapshot().row().probeLeaseUntil()).isNull();
        });
    }
}
