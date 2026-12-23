// ABOUTME: What dispatch recovery and a resolution share about a STARTED claim (ADR 0028 §5, issue 550): finding it,
// ABOUTME: whether its sender may still send, and recording its outcome as unknown (T11). Never calls the provider.
package io.github.stevdrey.dokene.messaging.application;

import io.github.stevdrey.dokene.messaging.domain.OutboundMessage;
import io.github.stevdrey.dokene.messaging.domain.ProviderSendResult;
import io.github.stevdrey.dokene.messaging.domain.SendAttempt;
import io.github.stevdrey.dokene.messaging.domain.SendAttemptOutcome;
import io.github.stevdrey.dokene.messaging.domain.Transition;
import io.github.stevdrey.dokene.tenant.application.CurrentMembershipAuthorizer;
import io.github.stevdrey.dokene.tenant.application.TenantContext;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipId;
import io.github.stevdrey.dokene.tenant.domain.TenantPermission;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Recovery settles a claim only while its sender may still send; a resolution settles one only when they may not. Both
 * ask {@link #authorizedSender}, so they can never disagree about whose claim it is to settle.
 */
@Component
public class DispatchClaims {
    private static final ProviderSendResult UNKNOWN = new ProviderSendResult.OutcomeUnknown(Optional.empty());

    private final OutboundMessageRepository messages;
    private final CurrentMembershipAuthorizer currentMembers;
    private final MessageAuditPort audit;
    private final MessagingDispatchProperties dispatch;

    public DispatchClaims(OutboundMessageRepository messages, CurrentMembershipAuthorizer currentMembers,
            MessageAuditPort audit, MessagingDispatchProperties dispatch) {
        this.messages = Objects.requireNonNull(messages);
        this.currentMembers = Objects.requireNonNull(currentMembers);
        this.audit = Objects.requireNonNull(audit);
        this.dispatch = Objects.requireNonNull(dispatch);
    }

    /** The message's STARTED attempt; at most one exists (V25). */
    Optional<SendAttempt> findOpen(UUID tenantId, UUID messageId) {
        return messages.findAttempts(tenantId, messageId).stream()
                .filter(attempt -> attempt.outcome() == SendAttemptOutcome.STARTED).findFirst();
    }

    /**
     * The fresh context of the member who sent, while that same membership is active and holds MESSAGE_SEND. Nothing is
     * audited: a claim that stays blocked would write a denial row on every recovery run, and a resolution would record
     * a denial against someone who did nothing.
     */
    Optional<TenantContext> authorizedSender(SendAttempt claim) {
        return currentMembers.currentMember(new IdentityId(claim.requestedByActorId()),
                new TenantId(claim.tenantId()), new TenantMembershipId(claim.requestedByMembershipId()),
                TenantPermission.MESSAGE_SEND);
    }

    /**
     * T11 in the caller's transaction, audited under whatever member context is bound. The caller holds the customer
     * and message locks and has already decided that {@code claim} may be settled.
     */
    OutboundMessage recordUnknown(OutboundMessage lockedMessage, SendAttempt claim, Instant now) {
        Transition unknown = lockedMessage.completeAttempt(UNKNOWN, now, dispatch.maxSendAttempts());
        OutboundMessage stored = messages.update(lockedMessage, unknown.next());
        messages.appendEvent(unknown.event());
        messages.updateAttempt(claim.completed(UNKNOWN, now));
        audit.sendOutcomeUnknown(unknown.event());
        return stored;
    }
}
