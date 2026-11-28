// ABOUTME: Supplies follow-up work processing (ADR 0039) with the platform-wide effective provider health of ADR 0038,
// ABOUTME: read through ProviderHealthReader only: it never probes, records, sends or mutates health.
package io.github.stevdrey.dokene.messaging.application;

import io.github.stevdrey.dokene.followup.application.FollowUpProviderHealth;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader.ProviderHealthStatus;
import io.github.stevdrey.dokene.messaging.domain.MessagingProviderKey;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthState;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Provider health is platform state (ADR 0038 decision 1): the tenant is only checked for presence, never looked up,
 * so this adapter reads no tenant data, credentials or integration settings. The reader already maps a stale
 * {@code HEALTHY} or {@code DEGRADED} row to {@code UNKNOWN}; this class adds no clock, cache, policy or query of its
 * own.
 *
 * <p>A read that fails, or a missing status, is {@code UNKNOWN}, never {@code HEALTHY}. The JDBC store behind
 * {@link ProviderHealthReader#read} already logs a data access failure at warn and counts it, so this adapter only adds
 * a debug line for it, which keeps the fallback visible whatever the reader; any other failure is logged at warn.
 * Every line carries the exception class only.
 */
@Component
class FollowUpProviderHealthAdapter implements FollowUpProviderHealth {
    private static final Logger log = LoggerFactory.getLogger(FollowUpProviderHealthAdapter.class);

    /** The only messaging provider follow-up work can depend on today. */
    static final MessagingProviderKey PROVIDER = MessagingProviderKey.META_WHATSAPP;

    private final ProviderHealthReader reader;

    FollowUpProviderHealthAdapter(ProviderHealthReader reader) {
        this.reader = Objects.requireNonNull(reader, "Reader is required");
    }

    @Override
    public Availability availability(TenantId tenantId) {
        Objects.requireNonNull(tenantId, "Tenant ID is required");
        ProviderHealthStatus status;
        try {
            status = reader.read(PROVIDER);
        } catch (DataAccessException unreadable) {
            log.debug("Provider health not readable for follow-up work; treating it as unknown; provider={}, "
                    + "errorType={}", PROVIDER, unreadable.getClass().getSimpleName());
            return Availability.UNKNOWN;
        } catch (RuntimeException failure) {
            log.warn("Provider health not readable for follow-up work; treating it as unknown; provider={}, "
                    + "errorType={}", PROVIDER, failure.getClass().getSimpleName());
            return Availability.UNKNOWN;
        }
        if (status == null) {
            return Availability.UNKNOWN;
        }
        return map(status.state());
    }

    private Availability map(ProviderHealthState state) {
        return switch (state) {
            case HEALTHY -> Availability.HEALTHY;
            case DEGRADED -> Availability.DEGRADED;
            case UNAVAILABLE -> Availability.UNAVAILABLE;
            case UNKNOWN -> Availability.UNKNOWN;
        };
    }
}
