// ABOUTME: Unit tests for which stale claims a resolution may settle (issue 550): the exact age limit with a fixed clock,
// ABOUTME: a sender who now holds a different membership, a missing claim, and the reason each refusal logs.
package io.github.stevdrey.dokene.messaging.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.stevdrey.dokene.ai.domain.SemanticAction;
import io.github.stevdrey.dokene.ai.domain.SemanticTemplateIntent;
import io.github.stevdrey.dokene.customer.application.CustomerRepository;
import io.github.stevdrey.dokene.customer.domain.Customer;
import io.github.stevdrey.dokene.messaging.domain.MessageOrigin;
import io.github.stevdrey.dokene.messaging.domain.MessageStatus;
import io.github.stevdrey.dokene.messaging.domain.MessagingErrorCode;
import io.github.stevdrey.dokene.messaging.domain.MessagingRefusedException;
import io.github.stevdrey.dokene.messaging.domain.OutboundMessage;
import io.github.stevdrey.dokene.messaging.domain.ResolutionOutcome;
import io.github.stevdrey.dokene.messaging.domain.SendAttempt;
import io.github.stevdrey.dokene.messaging.domain.SendAttemptOutcome;
import io.github.stevdrey.dokene.tenant.application.AuthorizationAuditListener;
import io.github.stevdrey.dokene.tenant.application.CurrentMembershipAuthorizer;
import io.github.stevdrey.dokene.tenant.application.DefaultTenantAuthorizationService;
import io.github.stevdrey.dokene.tenant.application.TenantContext;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.application.TenantContextResolver;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipId;
import io.github.stevdrey.dokene.tenant.domain.TenantRole;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class StaleClaimResolutionTest {
    private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");
    private static final String NOTE = "Ana asked us to call her sister";
    private static final TenantId TENANT = TenantId.random();
    private static final TenantContext ACTOR = member(TenantRole.OWNER);
    private static final TenantContext SENDER = member(TenantRole.ADMIN);

    private final OutboundMessageRepository messages = mock(OutboundMessageRepository.class);
    private final MessageIdempotencyStore idempotency = mock(MessageIdempotencyStore.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final MessageCommandSupport support = mock(MessageCommandSupport.class);
    private final TenantContextProvider contexts = mock(TenantContextProvider.class);
    private final TenantContextResolver memberships = mock(TenantContextResolver.class);
    private final AuthorizationAuditListener denials = mock(AuthorizationAuditListener.class);
    private final MessageAuditPort audit = mock(MessageAuditPort.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final CurrentMembershipAuthorizer members = new CurrentMembershipAuthorizer(contexts, memberships,
            new DefaultTenantAuthorizationService(contexts, denials, clock), denials, clock);
    private OutboundMessage message;

    @BeforeEach
    void setUp() {
        UUID approver = ACTOR.membershipId().value();
        message = OutboundMessage.submit(new OutboundMessage.Submission(UUID.randomUUID(), TENANT.value(),
                UUID.randomUUID(), UUID.randomUUID(), "+50688880000", SemanticAction.GENERAL_CHECK_IN,
                SemanticTemplateIntent.GENERAL_FOLLOW_UP, "es-419", MessageOrigin.MANUAL, "Hola, ¿cómo le ha ido?", 1,
                UUID.randomUUID(), approver, ACTOR.identityId().value()), NOW).next()
                .approve(approver, NOW).next().requestSend(SENDER.membershipId().value(), NOW).next()
                .startAttempt(NOW).next();
        Customer customer = mock(Customer.class);
        when(customer.tenantId()).thenReturn(TENANT);
        when(support.currentContext()).thenReturn(ACTOR);
        when(support.ifMatch(any())).thenReturn(message.version());
        when(support.idempotencyKey(any())).thenReturn("k1");
        when(idempotency.find(any(), any(), any())).thenReturn(Optional.empty());
        when(contexts.current()).thenReturn(Optional.of(ACTOR));
        when(memberships.resolve(ACTOR.identityId(), TENANT)).thenReturn(ACTOR);
        when(customers.findByIdForUpdate(any(), any())).thenReturn(Optional.of(customer));
        when(messages.findById(TENANT.value(), message.id())).thenReturn(Optional.of(message));
        when(messages.findByIdForUpdate(TENANT.value(), message.id())).thenReturn(Optional.of(message));
        doAnswer(invocation -> invocation.getArgument(1)).when(messages).update(any(), any());
        doAnswer(invocation -> invocation.getArgument(0)).when(messages).insertResolution(any());
        senderNowHolds(new TenantContext(TENANT, SENDER.identityId(), SENDER.membershipId(), TenantRole.VIEWER));
    }

    /** The limit is the larger of the claim timeout and the send timeout plus one minute, here 10 seconds plus 60. */
    @ParameterizedTest
    @CsvSource({"PT10M, 595, false", "PT10M, 600, false", "PT10M, 605, true",
            "PT0S, 65, false", "PT0S, 70, false", "PT0S, 75, true"})
    void aClaimIsSettledOnlyWhenOlderThanTheLimit(Duration claimTimeout, long ageSeconds, boolean settled,
            CapturedOutput output) {
        SendAttempt claim = claimAged(Duration.ofSeconds(ageSeconds));
        if (!settled) {
            assertRefused(claimTimeout, "CLAIM_TOO_RECENT", output);
            return;
        }

        resolve(claimTimeout);

        ArgumentCaptor<SendAttempt> attempt = ArgumentCaptor.forClass(SendAttempt.class);
        verify(messages).updateAttempt(attempt.capture());
        assertThat(attempt.getValue().outcome()).isEqualTo(SendAttemptOutcome.OUTCOME_UNKNOWN);
        assertThat(attempt.getValue().finishedAt()).isEqualTo(NOW);
        ArgumentCaptor<OutboundMessage> stored = ArgumentCaptor.forClass(OutboundMessage.class);
        verify(messages, times(2)).update(any(), stored.capture());
        assertThat(stored.getAllValues()).extracting(OutboundMessage::status, OutboundMessage::outcomeUnknown,
                OutboundMessage::version).containsExactly(
                        tuple(MessageStatus.SENDING, true, message.version() + 1),
                        tuple(MessageStatus.FAILED, false, message.version() + 2));
        assertThat(output).contains("Stale claim settled for a sender who may no longer send; messageId="
                + message.id() + ", tenantId=" + TENANT.value() + ", attempt=1, senderMembershipId="
                + claim.requestedByMembershipId() + ", resolvedByMembershipId=" + ACTOR.membershipId().value());
        verifyNoInteractions(denials);
    }

    /** A removed and re-invited sender who holds a new membership is not the one who sent, whatever its role. */
    @Test
    void aSenderWithADifferentMembershipCountsAsGone() {
        claimAged(Duration.ofMinutes(11));
        senderNowHolds(new TenantContext(TENANT, SENDER.identityId(), TenantMembershipId.random(), TenantRole.OWNER));

        resolve(Duration.ofMinutes(10));

        verify(messages).updateAttempt(any());
        verify(audit).resolvedFailed(any());
    }

    /** Keeps the expected membership id, so only the tenant check can reject this sender. */
    @Test
    void aSenderWhoseMembershipIsInAnotherTenantCountsAsGone() {
        claimAged(Duration.ofMinutes(11));
        senderNowHolds(new TenantContext(TenantId.random(), SENDER.identityId(), SENDER.membershipId(),
                TenantRole.ADMIN));

        resolve(Duration.ofMinutes(10));

        verify(messages).updateAttempt(any());
        verify(audit).resolvedFailed(any());
    }

    @Test
    void aSenderWhoMayStillSendKeepsTheClaimForRecovery(CapturedOutput output) {
        claimAged(Duration.ofMinutes(11));
        senderNowHolds(SENDER);
        assertRefused(Duration.ofMinutes(10), "SENDER_STILL_AUTHORIZED", output);
    }

    @Test
    void aSendingMessageWithoutAnOpenClaimIsRefused(CapturedOutput output) {
        when(messages.findAttempts(TENANT.value(), message.id())).thenReturn(List.of());
        assertRefused(Duration.ofMinutes(10), "NO_OPEN_CLAIM", output);
    }

    @Test
    void aSettledClaimLogsNoPhoneBodyOrNote(CapturedOutput output) {
        claimAged(Duration.ofMinutes(11));

        resolve(Duration.ofMinutes(10), NOTE);

        assertThat(output).contains("Stale claim settled")
                .doesNotContain(message.recipientPhone(), message.body(), NOTE);
    }

    @Test
    void aRefusedClaimLogsNoPhoneBodyOrNote(CapturedOutput output) {
        claimAged(Duration.ofMinutes(9));

        assertThatThrownBy(() -> resolve(Duration.ofMinutes(10), NOTE))
                .isInstanceOf(MessagingRefusedException.class);

        assertThat(output).contains("Resolution refused; claim not eligible")
                .doesNotContain(message.recipientPhone(), message.body(), NOTE);
    }

    private void assertRefused(Duration claimTimeout, String reason, CapturedOutput output) {
        assertThatThrownBy(() -> resolve(claimTimeout)).isInstanceOf(MessagingRefusedException.class)
                .extracting(refusal -> ((MessagingRefusedException) refusal).code())
                .isEqualTo(MessagingErrorCode.INVALID_TRANSITION);
        assertThat(output).contains("Resolution refused; claim not eligible; messageId=" + message.id()
                + ", tenantId=" + TENANT.value() + ", reason=" + reason);
        verify(messages, never()).update(any(), any());
        verify(messages, never()).updateAttempt(any());
        verify(messages, never()).appendEvent(any());
        verify(messages, never()).insertResolution(any());
        verify(idempotency, never()).record(any());
        verifyNoInteractions(audit, denials);
    }

    private void resolve(Duration claimTimeout) {
        resolve(claimTimeout, null);
    }

    private void resolve(Duration claimTimeout, String note) {
        MessagingDispatchProperties dispatch = new MessagingDispatchProperties(null, null, Duration.ofSeconds(10));
        new OutboundMessageCommandService(messages, idempotency, customers, mock(MessageSendGuards.class),
                mock(ApprovalBindingAssembler.class), mock(OutboundSafetyControl.class), support, members, audit,
                new DispatchClaims(messages, members, audit, dispatch),
                new DispatchRecoveryProperties(false, claimTimeout, null, null), dispatch, clock,
                new EnglishOutboundProperties(true))
                .resolve(new ResolutionCommand(message.id(), ResolutionOutcome.FAILED, note, "4", "k1"));
    }

    private SendAttempt claimAged(Duration age) {
        SendAttempt claim = SendAttempt.started(message, SENDER.membershipId().value(), SENDER.identityId().value(),
                NOW.minus(age));
        when(messages.findAttempts(TENANT.value(), message.id())).thenReturn(List.of(claim));
        return claim;
    }

    private void senderNowHolds(TenantContext membership) {
        when(memberships.resolve(SENDER.identityId(), TENANT)).thenReturn(membership);
    }

    private static TenantContext member(TenantRole role) {
        return new TenantContext(TENANT, new IdentityId(UUID.randomUUID()), TenantMembershipId.random(), role);
    }
}
