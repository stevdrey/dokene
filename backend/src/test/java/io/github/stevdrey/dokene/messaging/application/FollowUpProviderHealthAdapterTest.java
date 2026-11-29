// ABOUTME: Pins how the follow-up provider health adapter (issue 481) maps ADR 0038's effective state onto ADR 0039's
// ABOUTME: port: all four states, a missing status and read failures, reading only the supported provider.
package io.github.stevdrey.dokene.messaging.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.github.stevdrey.dokene.followup.application.FollowUpProviderHealth.Availability;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader.ProviderHealthStatus;
import io.github.stevdrey.dokene.messaging.domain.MessagingProviderKey;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthState;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.EmptyResultDataAccessException;

class FollowUpProviderHealthAdapterTest {
    private static final TenantId TENANT = new TenantId(UUID.randomUUID());
    private static final Instant AT = Instant.parse("2026-11-28T10:00:00Z");

    private final ProviderHealthReader reader = mock(ProviderHealthReader.class);
    private final FollowUpProviderHealthAdapter adapter = new FollowUpProviderHealthAdapter(reader);

    @ParameterizedTest
    @EnumSource(ProviderHealthState.class)
    void eachEffectiveStateMapsToTheAvailabilityOfTheSameName(ProviderHealthState state) {
        when(reader.read(MessagingProviderKey.META_WHATSAPP))
                .thenReturn(new ProviderHealthStatus(state, AT, Optional.of(AT)));

        assertThat(adapter.availability(TENANT)).isEqualTo(Availability.valueOf(state.name()));
        verify(reader).read(MessagingProviderKey.META_WHATSAPP);
        verifyNoMoreInteractions(reader);
    }

    @Test
    void theMappingCoversEveryStateAndNothingElse() {
        assertThat(Arrays.stream(ProviderHealthState.values()).map(Enum::name))
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(Availability.values()).map(Enum::name).toList());
    }

    @Test
    void aMissingStatusIsUnknownNeverHealthy() {
        when(reader.read(MessagingProviderKey.META_WHATSAPP)).thenReturn(null);

        assertThat(adapter.availability(TENANT)).isEqualTo(Availability.UNKNOWN);
    }

    @Test
    void aStoreFailureIsUnknownNeverHealthy() {
        when(reader.read(MessagingProviderKey.META_WHATSAPP))
                .thenThrow(new DataAccessResourceFailureException("connection to db.internal:5432 refused"));

        assertThat(adapter.availability(TENANT)).isEqualTo(Availability.UNKNOWN);
    }

    @Test
    void aMissingRowIsUnknownNeverHealthy() {
        when(reader.read(MessagingProviderKey.META_WHATSAPP)).thenThrow(new EmptyResultDataAccessException(1));

        assertThat(adapter.availability(TENANT)).isEqualTo(Availability.UNKNOWN);
    }

    @Test
    void anyOtherReadFailureIsUnknownNeverHealthy() {
        when(reader.read(MessagingProviderKey.META_WHATSAPP)).thenThrow(new IllegalStateException("unexpected"));

        assertThat(adapter.availability(TENANT)).isEqualTo(Availability.UNKNOWN);
    }

    @Test
    void anErrorIsNotSwallowed() {
        when(reader.read(MessagingProviderKey.META_WHATSAPP)).thenThrow(new OutOfMemoryError("synthetic"));

        assertThatThrownBy(() -> adapter.availability(TENANT)).isInstanceOf(OutOfMemoryError.class);
    }

    @Test
    void aMissingTenantIsRefusedBeforeAnyRead() {
        assertThatThrownBy(() -> adapter.availability(null)).isInstanceOf(NullPointerException.class);
        verifyNoInteractions(reader);
    }

    /** Health is platform state: every tenant reads the same row, and no tenant data is looked up for it. */
    @Test
    void everyTenantReadsTheSamePlatformWideProvider() {
        when(reader.read(MessagingProviderKey.META_WHATSAPP))
                .thenReturn(new ProviderHealthStatus(ProviderHealthState.DEGRADED, AT, Optional.empty()));

        assertThat(adapter.availability(TENANT)).isEqualTo(Availability.DEGRADED);
        assertThat(adapter.availability(new TenantId(UUID.randomUUID()))).isEqualTo(Availability.DEGRADED);
        verify(reader, times(2)).read(MessagingProviderKey.META_WHATSAPP);
        verifyNoMoreInteractions(reader);
    }
}
