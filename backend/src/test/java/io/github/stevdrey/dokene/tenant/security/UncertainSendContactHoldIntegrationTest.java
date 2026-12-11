// ABOUTME: Proves the contact hold from an uncertain send attempt (issue 549, spec 0027) over HTTP against Postgres:
// ABOUTME: a new send to that customer waits out the interval counted from the attempt, whatever settled the message.
// ABOUTME: Also the lookup itself: the inclusive boundary, which outcomes count, and customer and tenant scoping.
package io.github.stevdrey.dokene.tenant.security;

import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.context;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.executeUpdate;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.migrationConnection;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.queryInt;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedMembership;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.seedTenant;
import static io.github.stevdrey.dokene.tenant.security.TenantSecurityIntegrationFixture.uniqueTestPhone;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.stevdrey.dokene.audit.application.AuditExecutionContext;
import io.github.stevdrey.dokene.audit.security.AuditRequestFilter;
import io.github.stevdrey.dokene.customer.application.ContactPolicyService;
import io.github.stevdrey.dokene.customer.application.CustomerService;
import io.github.stevdrey.dokene.customer.application.CustomerService.PhoneInput;
import io.github.stevdrey.dokene.customer.domain.ConsentStatus;
import io.github.stevdrey.dokene.customer.domain.ContactChannel;
import io.github.stevdrey.dokene.customer.domain.ContactIntentSource;
import io.github.stevdrey.dokene.customer.domain.Customer;
import io.github.stevdrey.dokene.followup.application.FollowUpService;
import io.github.stevdrey.dokene.messaging.application.DeliveryStatusResult;
import io.github.stevdrey.dokene.messaging.application.DeliveryStatusSink;
import io.github.stevdrey.dokene.messaging.application.OutboundMessageRepository;
import io.github.stevdrey.dokene.messaging.domain.DeliveryStatus;
import io.github.stevdrey.dokene.messaging.domain.DeliveryStatusReport;
import io.github.stevdrey.dokene.messaging.domain.FailureCategory;
import io.github.stevdrey.dokene.messaging.domain.MessageStatus;
import io.github.stevdrey.dokene.messaging.domain.OutboundMessage;
import io.github.stevdrey.dokene.messaging.domain.ProviderSendResult;
import io.github.stevdrey.dokene.messaging.domain.SendAttemptOutcome;
import io.github.stevdrey.dokene.messaging.persistence.jdbc.JdbcOutboundMessageRepository;
import io.github.stevdrey.dokene.purchase.application.PurchaseService;
import io.github.stevdrey.dokene.tenant.application.DatabaseContextSigner;
import io.github.stevdrey.dokene.tenant.application.ProviderContext;
import io.github.stevdrey.dokene.tenant.application.ProviderContextProvider;
import io.github.stevdrey.dokene.tenant.application.TenantContext;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.Tenant;
import io.github.stevdrey.dokene.tenant.domain.TenantMembership;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRepository;
import io.github.stevdrey.dokene.tenant.domain.TenantRole;
import io.github.stevdrey.dokene.tenant.security.MappedGeneralFollowUpGateConfiguration.StubSafetyControl;
import io.github.stevdrey.dokene.tenant.security.MappedGeneralFollowUpGateConfiguration.StubTemplateResolver;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "dokene.ai.provider=fake")
@Import({MappedGeneralFollowUpGateConfiguration.class, ScriptedMessagingProvider.Configuration.class})
class UncertainSendContactHoldIntegrationTest {
    private static final String BODY = "Hola, queríamos saber cómo le ha ido con su compra. Quedamos atentos.";
    private static final String PROBLEM = "application/problem+json";
    private static final String FAILED = "{\"outcome\":\"FAILED\",\"note\":\"Not in the Meta delivery log\"}";
    /** Longer than the default 24 hour contact interval these tests run under. */
    private static final String PAST_THE_INTERVAL = "25 hours";

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        TenantSecurityIntegrationFixture.configure(registry);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "3");
    }

    @Autowired WebApplicationContext webApplicationContext;
    @Autowired AuditRequestFilter auditRequestFilter;
    @Autowired TenantRepository tenants;
    @Autowired TenantMembershipRepository memberships;
    @Autowired TenantContextProvider contexts;
    @Autowired ProviderContextProvider providerContexts;
    @Autowired AuditExecutionContext auditExecution;
    @Autowired CustomerService customers;
    @Autowired ContactPolicyService contacts;
    @Autowired PurchaseService purchases;
    @Autowired FollowUpService followUps;
    @Autowired OutboundMessageRepository messages;
    @Autowired DeliveryStatusSink sink;
    @Autowired StubTemplateResolver templates;
    @Autowired StubSafetyControl safety;
    @Autowired ScriptedMessagingProvider provider;
    @Autowired DatabaseContextSigner signer;

    private final JsonMapper json = JsonMapper.builder().build();
    private MockMvc mvc;
    private Tenant tenantA;
    private Tenant tenantB;
    private Member ownerA;
    private Member ownerB;
    private Customer customer;
    private UUID contactId;

    private record Member(IdentityId identity, TenantContext context, Tenant tenant) {
    }

    @BeforeEach
    void setUp() throws Exception {
        MappedGeneralFollowUpGateConfiguration.reset(templates, safety);
        safety.blockedWith = null;
        provider.reset();
        mvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(auditRequestFilter).apply(springSecurity()).build();
        Instant now = Instant.now();
        tenantA = seedTenant(tenants, contexts, "Contact hold A " + UUID.randomUUID(), now);
        tenantB = seedTenant(tenants, contexts, "Contact hold B " + UUID.randomUUID(), now);
        ownerA = member(tenantA);
        ownerB = member(tenantB);
        customer = inContext(ownerA, () -> customers.create("Ana Pérez", null,
                List.of(new PhoneInput(uniqueTestPhone(), "CR", true))));
        contactId = customer.phones().getFirst().id();
        var policy = inContext(ownerA, () -> contacts.get(customer.id()));
        inContext(ownerA, () -> contacts.changeConsent(customer.id(), contactId, ContactChannel.WHATSAPP,
                ConsentStatus.GRANTED, ContactIntentSource.CUSTOMER_WRITTEN, policy.version()));
        inContext(ownerA, () -> purchases.record(customer.id(), now.minusSeconds(60), "Anchor purchase",
                "anchor-" + UUID.randomUUID()));
        inContext(ownerA, () -> followUps.configureTenant(30, ZoneId.of("UTC"), 0));
        inContext(ownerA, () -> followUps.configureCustomer(customer.id(), null, LocalDate.now(ZoneId.of("UTC")), 0));
    }

    @AfterEach
    void resetStubs() {
        MappedGeneralFollowUpGateConfiguration.reset(templates, safety);
    }

    /**
     * covers: AC-1, AC-2, AC-3 (resolved by a person), AC-4, AC-8. The uncertain message is resolved as FAILED and
     * never gets a sent time, yet the next message to that customer is refused until the attempt is one interval old.
     */
    @Test
    void aSendToACustomerWithAnUncertainAttemptResolvedAsFailedWaitsOutTheInterval() throws Exception {
        String uncertain = unknownOutcome(Optional.empty());
        assertThat(message(uncertain).sentAt()).isNull();
        resolve(uncertain, "\"" + message(uncertain).version() + "\"").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("FAILED")).andExpect(jsonPath("$.sentAt").isEmpty());
        assertThat(message(uncertain).sentAt()).isNull();

        String next = approvedMessage();

        assertHeld(next);
        assertThat(provider.calls()).isEmpty();

        backdateUncertainAttempt(uncertain);

        send(next).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("SENT"));
        assertThat(provider.calls()).hasSize(1);
    }

    /** covers: AC-3 (a FAILED delivery report settles the uncertain message and the hold stays). */
    @Test
    void aFailedDeliveryReportDoesNotLiftTheHold() throws Exception {
        String providerId = "wamid.HOLD-" + Long.toHexString(System.nanoTime());
        String uncertain = unknownOutcome(Optional.of(providerId));
        DeliveryStatusResult applied = asProvider(() -> sink.apply(new DeliveryStatusReport(providerId,
                DeliveryStatus.FAILED, Instant.now(), Optional.of(FailureCategory.UNKNOWN))));
        assertThat(applied).isEqualTo(new DeliveryStatusResult.Applied(MessageStatus.SENDING, MessageStatus.FAILED));
        assertThat(message(uncertain).sentAt()).isNull();

        String next = approvedMessage();

        assertHeld(next);
        assertThat(provider.calls()).isEmpty();

        backdateUncertainAttempt(uncertain);

        send(next).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("SENT"));
    }

    /**
     * covers: AC-3 (a sent delivery report settles the uncertain message and the hold stays). The report sets a sent
     * time and records a follow up touch, so the customer is made due again and the sent time is aged past the
     * interval: what refuses the send afterwards can only be the attempt.
     */
    @Test
    void aSentDeliveryReportDoesNotReplaceTheHoldWithItsOwnSentTime() throws Exception {
        String providerId = "wamid.HOLD-" + Long.toHexString(System.nanoTime());
        String uncertain = unknownOutcome(Optional.of(providerId));
        DeliveryStatusResult applied = asProvider(() -> sink.apply(new DeliveryStatusReport(providerId,
                DeliveryStatus.SENT, Instant.now(), Optional.empty())));
        assertThat(applied).isEqualTo(new DeliveryStatusResult.Applied(MessageStatus.SENDING, MessageStatus.SENT));
        dueAgain();
        try (Connection migration = migrationConnection()) {
            assertThat(executeUpdate(migration, "UPDATE dokene.outbound_messages "
                    + "SET sent_at = sent_at - ?::interval WHERE tenant_id = ? AND id = ?", PAST_THE_INTERVAL,
                    tenantA.id().value(), UUID.fromString(uncertain))).isEqualTo(1);
        }

        String next = approvedMessage();

        assertHeld(next);
        assertThat(provider.calls()).isEmpty();

        backdateUncertainAttempt(uncertain);

        send(next).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("SENT"));
    }

    /**
     * covers: AC-1, AC-2 (the boundary is inclusive, as it is for the sent time). PostgreSQL keeps microseconds, so the
     * boundary is cut to microseconds before it is stored and asked about.
     */
    @Test
    void anUncertainAttemptHoldsFromExactlyTheStartOfTheIntervalOnwards() throws Exception {
        Instant since = Instant.now().minus(Duration.ofHours(24)).truncatedTo(ChronoUnit.MICROS);
        UUID customerId = anotherCustomer(ownerA);
        try (Connection migration = migrationConnection()) {
            UUID attempt = insertAttempt(migration, insertClosedMessage(migration, customerId),
                    SendAttemptOutcome.OUTCOME_UNKNOWN, since);

            assertThat(held(ownerA, tenantA, customerId, since)).as("at the boundary").isTrue();
            restartAt(migration, attempt, since.plus(1, ChronoUnit.MICROS));
            assertThat(held(ownerA, tenantA, customerId, since)).as("after the boundary").isTrue();
            restartAt(migration, attempt, since.minus(1, ChronoUnit.MICROS));
            assertThat(held(ownerA, tenantA, customerId, since)).as("before the boundary").isFalse();
        }
    }

    /**
     * covers: AC-5 (no other outcome starts a hold). The same row then becomes OUTCOME_UNKNOWN and holds, which shows
     * that the false answer came from the outcome and not from a row the lookup could not reach.
     */
    @ParameterizedTest
    @EnumSource(value = SendAttemptOutcome.class, mode = EnumSource.Mode.EXCLUDE, names = "OUTCOME_UNKNOWN")
    void anAttemptWithAnyOtherOutcomeHoldsNothing(SendAttemptOutcome outcome) throws Exception {
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant since = started.minus(Duration.ofHours(24));
        UUID customerId = anotherCustomer(ownerA);
        try (Connection migration = migrationConnection()) {
            UUID attempt = insertAttempt(migration, insertClosedMessage(migration, customerId), outcome, started);

            assertThat(held(ownerA, tenantA, customerId, since)).isFalse();

            assertThat(executeUpdate(migration, "UPDATE dokene.outbound_send_attempts SET outcome = "
                    + "'OUTCOME_UNKNOWN', failure_category = NULL, finished_at = started_at WHERE id = ?", attempt))
                    .isEqualTo(1);
            assertThat(held(ownerA, tenantA, customerId, since)).isTrue();
        }
    }

    /**
     * covers: AC-6. Another customer of the tenant is not held. Asked with tenant B's id, the held customer of tenant
     * A is not held either: once in tenant B's row level security context, and once on the migration connection,
     * whose policy shows every tenant's rows, so there only the tenant_id predicate of the query can say no.
     */
    @Test
    void theHoldIsScopedToOneCustomerOfOneTenant() throws Exception {
        Instant started = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant since = started.minus(Duration.ofHours(24));
        UUID heldCustomer = anotherCustomer(ownerA);
        UUID otherCustomer = anotherCustomer(ownerA);
        try (Connection migration = migrationConnection()) {
            insertAttempt(migration, insertClosedMessage(migration, heldCustomer),
                    SendAttemptOutcome.OUTCOME_UNKNOWN, started);

            assertThat(held(ownerA, tenantA, heldCustomer, since)).isTrue();
            assertThat(held(ownerA, tenantA, otherCustomer, since)).isFalse();
            assertThat(held(ownerB, tenantB, heldCustomer, since)).isFalse();

            OutboundMessageRepository unrestricted = new JdbcOutboundMessageRepository(
                    new JdbcTemplate(new SingleConnectionDataSource(migration, true)), signer);
            assertThat(unrestricted.uncertainAttemptToCustomerSince(tenantA.id().value(), heldCustomer, since))
                    .as("the migration connection reads the row").isTrue();
            assertThat(unrestricted.uncertainAttemptToCustomerSince(tenantB.id().value(), heldCustomer, since))
                    .as("the tenant_id predicate alone").isFalse();
        }
    }

    private boolean held(Member member, Tenant tenant, UUID customerId, Instant since) throws Exception {
        return inContext(member,
                () -> messages.uncertainAttemptToCustomerSince(tenant.id().value(), customerId, since));
    }

    private UUID anotherCustomer(Member owner) throws Exception {
        return inContext(owner, () -> customers.create("Hold lookup", null,
                List.of(new PhoneInput(uniqueTestPhone(), "CR", true)))).id().value();
    }

    /** A FAILED row of tenant A straight into the table: closed, so one customer can carry any number of them. */
    private UUID insertClosedMessage(Connection migration, UUID customerId) throws Exception {
        UUID id = UUID.randomUUID();
        assertThat(executeUpdate(migration, """
                INSERT INTO dokene.outbound_messages
                    (id, tenant_id, customer_id, contact_id, recipient_phone, channel, status, action,
                     template_intent, locale, origin, body, source_policy_version, send_key, failure_category,
                     created_by_membership_id, created_by_actor_id, created_at, updated_at)
                VALUES (?, ?, ?, gen_random_uuid(), '+50688770000', 'WHATSAPP', 'FAILED', 'GENERAL_CHECK_IN',
                    'GENERAL_FOLLOW_UP', 'es-419', 'MANUAL', 'Hola', 0, gen_random_uuid(), 'UNKNOWN',
                    gen_random_uuid(), gen_random_uuid(), now(), now())
                """, id, tenantA.id().value(), customerId)).isEqualTo(1);
        return id;
    }

    /** One attempt row with only what each outcome's check constraints require. */
    private UUID insertAttempt(Connection migration, UUID messageId, SendAttemptOutcome outcome, Instant startedAt)
            throws Exception {
        UUID id = UUID.randomUUID();
        boolean failed = outcome == SendAttemptOutcome.FAILED_PERMANENT
                || outcome == SendAttemptOutcome.FAILED_TRANSIENT;
        assertThat(executeUpdate(migration, """
                INSERT INTO dokene.outbound_send_attempts
                    (id, tenant_id, message_id, attempt_number, send_key, outcome, failure_category, started_at,
                     finished_at, requested_by_membership_id, requested_by_actor_id)
                VALUES (?, ?, ?, 1, gen_random_uuid(), ?, CASE WHEN ? THEN 'UNKNOWN' END, ?,
                    CASE WHEN ? THEN now() END, gen_random_uuid(), gen_random_uuid())
                """, id, tenantA.id().value(), messageId, outcome.name(), failed, Timestamp.from(startedAt),
                outcome != SendAttemptOutcome.STARTED)).isEqualTo(1);
        return id;
    }

    private void restartAt(Connection migration, UUID attemptId, Instant startedAt) throws Exception {
        assertThat(executeUpdate(migration, "UPDATE dokene.outbound_send_attempts SET started_at = ? WHERE id = ?",
                Timestamp.from(startedAt), attemptId)).isEqualTo(1);
    }

    /** The refusal of the contact interval, and nothing left behind: still APPROVED at version 2, no attempt row. */
    private void assertHeld(String messageId) throws Exception {
        send(messageId).andExpect(status().isConflict()).andExpect(content().contentType(PROBLEM))
                .andExpect(jsonPath("$.type").value("about:blank")).andExpect(jsonPath("$.title").value("Conflict"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.code").value("CONTACT_FREQUENCY_EXCEEDED"));
        OutboundMessage held = message(messageId);
        assertThat(held.status()).isEqualTo(MessageStatus.APPROVED);
        assertThat(held.version()).isEqualTo(2);
        try (Connection migration = migrationConnection()) {
            assertThat(queryInt(migration, "SELECT count(*) FROM dokene.outbound_send_attempts "
                    + "WHERE tenant_id = ? AND message_id = ?", tenantA.id().value(), UUID.fromString(messageId)))
                    .isZero();
        }
    }

    /** The integration tests run on the real clock, so the uncertain attempt is aged past the interval instead. */
    private void backdateUncertainAttempt(String messageId) throws Exception {
        try (Connection migration = migrationConnection()) {
            assertThat(executeUpdate(migration, "UPDATE dokene.outbound_send_attempts "
                    + "SET started_at = now() - ?::interval "
                    + "WHERE tenant_id = ? AND message_id = ? AND outcome = 'OUTCOME_UNKNOWN'", PAST_THE_INTERVAL,
                    tenantA.id().value(), UUID.fromString(messageId))).isEqualTo(1);
        }
    }

    /**
     * Submit, approve and send with the provider answering an unknown outcome: SENDING with outcomeUnknown set. The
     * provider double is reset afterwards, so the calls a test counts are only those made after the uncertain one.
     */
    private String unknownOutcome(Optional<String> providerMessageId) throws Exception {
        String messageId = approvedMessage();
        provider.next = () -> new ProviderSendResult.OutcomeUnknown(providerMessageId);
        send(messageId).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("SENDING"))
                .andExpect(jsonPath("$.outcomeUnknown").value(true));
        assertThat(provider.calls()).hasSize(1);
        provider.reset();
        return messageId;
    }

    private String approvedMessage() throws Exception {
        long policyVersion = inContext(ownerA, () -> followUps.evaluateSnapshot(customer.id())).policyVersion();
        String content = "{\"contactId\":\"" + contactId + "\",\"action\":\"GENERAL_CHECK_IN\","
                + "\"templateIntent\":\"GENERAL_FOLLOW_UP\",\"body\":\"" + BODY + "\",\"locale\":\"es-419\","
                + "\"origin\":\"MANUAL\"}";
        var submitted = mvc.perform(command(post("/api/customers/" + customer.id().value() + "/messages"),
                        "s-" + UUID.randomUUID(), "\"" + policyVersion + "\"", content))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String messageId = json.readTree(submitted).get("messageId").asString();
        var detail = mvc.perform(get("/api/messages/" + messageId).with(user(ownerA))
                .header("X-Tenant-Id", tenantA.id().value().toString())).andReturn().getResponse()
                .getContentAsString();
        String revision = json.readTree(detail).path("template").path("revision").asString();
        mvc.perform(command(post("/api/messages/" + messageId + "/approvals"), "a-" + UUID.randomUUID(), "\"1\"",
                        "{\"decision\":\"APPROVE\",\"templateRevision\":\"" + revision + "\"}"))
                .andExpect(status().isCreated());
        return messageId;
    }

    private ResultActions send(String messageId) throws Exception {
        return mvc.perform(command(post("/api/messages/" + messageId + "/sends"), "s-" + UUID.randomUUID(), "\"2\"",
                null));
    }

    private ResultActions resolve(String messageId, String ifMatch) throws Exception {
        return mvc.perform(command(post("/api/messages/" + messageId + "/resolutions"), "r-" + UUID.randomUUID(),
                ifMatch, FAILED));
    }

    private MockHttpServletRequestBuilder command(MockHttpServletRequestBuilder request, String key, String ifMatch,
            String content) {
        request.with(user(ownerA)).with(csrf()).header("X-Tenant-Id", tenantA.id().value().toString())
                .header("Idempotency-Key", key).header("If-Match", ifMatch);
        if (content != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(content);
        }
        return request;
    }

    /** An operator schedules the next follow up for today, which makes the customer due again after a send. */
    private void dueAgain() throws Exception {
        long version = inContext(ownerA, () -> followUps.evaluateSnapshot(customer.id())).policyVersion();
        inContext(ownerA, () -> followUps.configureCustomer(customer.id(), null, LocalDate.now(ZoneId.of("UTC")),
                version));
    }

    private OutboundMessage message(String messageId) throws Exception {
        return inContext(ownerA, () -> messages.findById(tenantA.id().value(), UUID.fromString(messageId)))
                .orElseThrow();
    }

    private Member member(Tenant tenant) {
        IdentityId identity = new IdentityId(UUID.randomUUID());
        TenantMembership membership = seedMembership(memberships, contexts, tenant.id(), identity, TenantRole.OWNER,
                Instant.now());
        return new Member(identity, context(membership), tenant);
    }

    private <T> T asProvider(Callable<T> operation) throws Exception {
        return auditExecution.callWithCorrelation(UUID.randomUUID(),
                () -> providerContexts.callWithContext(new ProviderContext(tenantA.id()), operation::call));
    }

    private <T> T inContext(Member member, Callable<T> operation) throws Exception {
        return auditExecution.callWithCorrelation(UUID.randomUUID(),
                () -> contexts.callWithContext(member.context(), operation::call));
    }

    private static RequestPostProcessor user(Member member) {
        var principal = new TestPrincipal(member.identity());
        return authentication(new UsernamePasswordAuthenticationToken(principal, "test", List.of()));
    }

    private record TestPrincipal(IdentityId identityId) implements AuthenticatedTenantIdentity { }
}
