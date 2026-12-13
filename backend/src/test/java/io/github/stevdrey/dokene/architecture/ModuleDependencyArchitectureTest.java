// ABOUTME: Makes the ADR 0023 §1 dependency direction a build failure (AC-11 of spec 0001).
// ABOUTME: A new module adds its rule here; messaging.domain stays free of Spring, JDBC and other modules.
package io.github.stevdrey.dokene.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.AccessTarget;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.properties.HasName;
import com.tngtech.archunit.core.domain.properties.HasOwner;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import io.github.stevdrey.dokene.admission.archfixture.AdmissionDependsOnMessagingFixture;
import java.util.List;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpPlatformBacklogReader;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulerProperties;
import io.github.stevdrey.dokene.followup.application.FollowUpSchedulingCoordinator;
import io.github.stevdrey.dokene.followup.application.FollowUpTickObserver;
import io.github.stevdrey.dokene.followup.application.FollowUpWorkLedgerRepository;
import io.github.stevdrey.dokene.operations.application.LastRunState;
import io.github.stevdrey.dokene.operations.archfixture.OperationsReachesLedgerFixture;
import io.github.stevdrey.dokene.operations.archfixture.OperationsReachesSchedulerFixture;
import io.github.stevdrey.dokene.operations.archfixture.OperationsUsesReadPortsFixture;
import io.github.stevdrey.dokene.ai.application.AiDraftRequest;
import io.github.stevdrey.dokene.ai.application.AiProvider;
import io.github.stevdrey.dokene.ai.application.AiRecommendationRequest;
import io.github.stevdrey.dokene.followup.application.AiTokenBudget;
import io.github.stevdrey.dokene.followup.archfixture.DirectAiProviderCallFixture;
import io.github.stevdrey.dokene.followup.archfixture.UpstreamDependsOnMessagingFixture;
import io.github.stevdrey.dokene.followup.archfixture.UpstreamDependsOnSecretFailureFixture;
import io.github.stevdrey.dokene.followup.archfixture.UpstreamDependsOnSecretPortFixture;
import io.github.stevdrey.dokene.followup.archfixture.UpstreamDependsOnSecretSourceFixture;
import io.github.stevdrey.dokene.followup.archfixture.UpstreamDependsOnWebhookVerifyFixture;
import io.github.stevdrey.dokene.integration.application.IntegrationSecretResolver;
import io.github.stevdrey.dokene.integration.application.SecretUnavailableException;
import io.github.stevdrey.dokene.integration.application.VerifiedWebhookEvent;
import io.github.stevdrey.dokene.integration.application.VerifiedWebhookEventHandler;
import io.github.stevdrey.dokene.integration.archfixture.FabricatedWebhookEventFixture;
import io.github.stevdrey.dokene.integration.archfixture.RawReportBypassFixture;
import io.github.stevdrey.dokene.integration.secrets.SecretSourceType;
import io.github.stevdrey.dokene.integration.whatsapp.webhook.verify.ForgedVerifiedBodyFixture;
import io.github.stevdrey.dokene.integration.whatsapp.webhook.verify.ForgedVerifiedBodyReferenceFixture;
import io.github.stevdrey.dokene.integration.whatsapp.webhook.verify.VerifiedWebhookBody;
import io.github.stevdrey.dokene.integration.whatsapp.webhook.verify.WebhookSignatureVerifier;
import io.github.stevdrey.dokene.integration.whatsapp.webhook.verify.WebhookVerificationException;
import io.github.stevdrey.dokene.messaging.application.DeliveryStatusSink;
import io.github.stevdrey.dokene.messaging.application.MessagingProvider;
import io.github.stevdrey.dokene.messaging.application.OutboundDispatchService;
import io.github.stevdrey.dokene.messaging.application.OutboundMessageCommandService;
import io.github.stevdrey.dokene.messaging.domain.MessageStatus;
import io.github.stevdrey.dokene.tenant.application.MembershipRoleService;
import io.github.stevdrey.dokene.tenant.application.MembershipService;
import io.github.stevdrey.dokene.tenant.application.WorkspaceProvisioningService;
import io.github.stevdrey.dokene.tenant.domain.TenantMembership;
import io.github.stevdrey.dokene.tenant.domain.TenantMembershipRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ModuleDependencyArchitectureTest {
    private static final String ROOT = "io.github.stevdrey.dokene";
    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(ROOT);
    }

    private static final ArchRule MEMBERSHIPS_ARE_WRITTEN_ONLY_BY_KNOWN_USE_CASES = noClasses().that()
            .doNotBelongToAnyOf(MembershipService.class, MembershipRoleService.class,
                    WorkspaceProvisioningService.class)
            .should().callMethod(TenantMembershipRepository.class, "save", TenantMembership.class)
            .because("ADR 0031 §6: a membership mutation runs through MembershipChangeAuthorizer.change, so a new "
                    + "writer must be reviewed against it");

    private static final ArchRule FOLLOW_UP_REACHES_THE_AI_PROVIDER_ONLY_THROUGH_THE_RUNNER = noClasses().that()
            .resideInAPackage(ROOT + ".followup..")
            .and().doNotHaveFullyQualifiedName(ROOT + ".followup.application.AiInvocationRunner")
            .and(DescribedPredicate.not(JavaClass.Predicates.belongToAnyOf(AiTokenBudget.class)))
            .should().callMethod(AiProvider.class, "recommend", AiRecommendationRequest.class)
            .orShould().callMethod(AiProvider.class, "draft", AiDraftRequest.class)
            .because("ADR 0035: every follow-up AI call goes through AiInvocationRunner, which applies the rate limit "
                    + "and the tenant token budget and meters each attempt");

    private static final ArchRule UPSTREAM_NEVER_DEPENDS_ON_MESSAGING = noClasses().that().resideInAnyPackage(
                    ROOT + ".followup..", ROOT + ".customer..", ROOT + ".purchase..", ROOT + ".ai..",
                    ROOT + ".tenant..", ROOT + ".audit.domain..", ROOT + ".audit.persistence..")
            .should().dependOnClassesThat().resideInAPackage(ROOT + ".messaging..")
            .because("ADR 0023 §1: followup, customer, purchase, ai, tenant and the audit core never depend on messaging");

    private static final ArchRule MESSAGING_NEVER_DEPENDS_ON_INTEGRATION = noClasses().that()
            .resideInAPackage(ROOT + ".messaging..")
            .should().dependOnClassesThat().resideInAPackage(ROOT + ".integration..")
            .because("ADR 0023 §1: integration implements messaging ports, never the reverse");

    private static final ArchRule TEMPLATE_NEVER_DEPENDS_ON_MESSAGING_OR_INTEGRATION = noClasses().that()
            .resideInAPackage(ROOT + ".template..")
            .should().dependOnClassesThat().resideInAnyPackage(ROOT + ".messaging..", ROOT + ".integration..")
            .because("ADR 0023 §1 and ADR 0024 §3: messaging consumes the template port, never the reverse");

    private static final ArchRule ONLY_VERIFIED_HANDLERS_REACH_THE_DELIVERY_SINK = noClasses()
            .that().resideOutsideOfPackage(ROOT + ".messaging..")
            .and().areNotAssignableTo(VerifiedWebhookEventHandler.class)
            .should().dependOnClassesThat().areAssignableTo(DeliveryStatusSink.class)
            .because("ADR 0024 §3: provider reports reach the sink only as a VerifiedWebhookEvent");

    private static final ArchRule ONLY_THE_WEBHOOK_VERIFIER_BUILDS_VERIFIED_EVENTS = noClasses()
            .that().resideOutsideOfPackage(ROOT + ".integration..webhook..")
            .should().callConstructorWhere(JavaCall.Predicates.target(HasOwner.Predicates.With.owner(
                    JavaClass.Predicates.equivalentTo(VerifiedWebhookEvent.class))))
            .because("ADR 0024 §3: only the webhook verifier, after signature, tenant lookup and dedup, may build one");

    private static final ArchRule WEBHOOKS_NEVER_REACH_COMMANDS_OR_SENDS = noClasses().that()
            .resideInAPackage(ROOT + ".integration.whatsapp.webhook..")
            .should().dependOnClassesThat(JavaClass.Predicates.belongToAnyOf(OutboundMessageCommandService.class,
                    OutboundDispatchService.class, MessagingProvider.class))
            .because("issue 139: a webhook only reports delivery; it can never create, approve or send a message");

    private static final ArchRule PROVIDER_HEALTH_NEVER_SENDS = noClasses().that()
            .haveSimpleNameContaining("ProviderHealth").or().haveSimpleNameContaining("ReachabilityProbe")
            .should().dependOnClassesThat().areAssignableTo(MessagingProvider.class)
            .orShould().callMethodWhere(JavaCall.Predicates.target(HasName.Predicates.name("post"))
                    .and(JavaCall.Predicates.target(HasOwner.Predicates.With.owner(
                            JavaClass.Predicates.simpleName("GraphApiHttp")))))
            .because("ADR 0038: the health gate, its store and the recovery probe only read; no code path of the "
                    + "health feature reaches the send port or posts to the provider");

    private static final ArchRule RATE_LIMIT_PRIMITIVES_STAY_NEUTRAL = noClasses().that()
            .resideInAPackage(ROOT + ".ratelimit..")
            .should().dependOnClassesThat(
                    com.tngtech.archunit.base.DescribedPredicate.describe(
                            "another Dokene module",
                            javaClass -> javaClass.getPackageName().startsWith(ROOT + ".")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".ratelimit")))
            .because("issue 208: the shared sliding window is used by followup and integration, so it depends on neither");

    private static final List<String> OPERATIONS_MAY_READ = List.of(ROOT + ".operations", ROOT + ".tenant",
            ROOT + ".database", ROOT + ".ratelimit", ROOT + ".http", ROOT + ".messaging.domain");

    /**
     * The only {@code followup} classes the operations module may use, with their nested types (issue 545): the two
     * backlog read ports, the tick observer port with the tick summary it receives, and the scheduler settings the
     * summary reads. Nothing else of {@code followup.application} can claim, enqueue or process work from there.
     */
    private static final List<Class<?>> OPERATIONS_MAY_USE_FROM_FOLLOWUP = List.of(FollowUpBacklogReader.class,
            FollowUpPlatformBacklogReader.class, FollowUpTickObserver.class,
            FollowUpSchedulingCoordinator.TickSummary.class, FollowUpSchedulerProperties.class);

    /** The one messaging port, with its nested status record. */
    private static final List<Class<?>> OPERATIONS_MAY_USE_FROM_MESSAGING = List.of(ProviderHealthReader.class);

    private static boolean isOrNestsIn(JavaClass javaClass, List<Class<?>> allowed) {
        return allowed.stream().anyMatch(type -> javaClass.getName().equals(type.getName())
                || javaClass.getName().startsWith(type.getName() + "$"));
    }

    private static final ArchRule OPERATIONS_ONLY_READS = noClasses().that()
            .resideInAPackage(ROOT + ".operations..")
            .should().dependOnClassesThat(
                    com.tngtech.archunit.base.DescribedPredicate.describe(
                            "a Dokene class outside the read ports the operations module may use",
                            javaClass -> javaClass.getPackageName().startsWith(ROOT + ".")
                                    && OPERATIONS_MAY_READ.stream().noneMatch(allowed ->
                                            javaClass.getPackageName().equals(allowed)
                                                    || javaClass.getPackageName().startsWith(allowed + "."))
                                    && !isOrNestsIn(javaClass, OPERATIONS_MAY_USE_FROM_FOLLOWUP)
                                    && !isOrNestsIn(javaClass, OPERATIONS_MAY_USE_FROM_MESSAGING)))
            .orShould().dependOnClassesThat(JavaClass.Predicates.belongToAnyOf(FollowUpWorkLedgerRepository.class,
                    MessagingProvider.class, OutboundDispatchService.class))
            .orShould().dependOnClassesThat().haveSimpleNameContaining("Dispatch")
            .because("ADR 0042: the operations module only reads, through small ports; it never claims work, never "
                    + "sends and never reaches a dispatch class");

    private static final ArchRule NOTHING_DEPENDS_ON_OPERATIONS = noClasses().that()
            .resideOutsideOfPackage(ROOT + ".operations..")
            .should().dependOnClassesThat().resideInAPackage(ROOT + ".operations..")
            .because("ADR 0042: the operations module is a leaf; the scheduler reaches it only through its own "
                    + "FollowUpTickObserver port");

    private static final ArchRule ADMISSION_DEPENDS_ONLY_ON_TENANT_AND_DATABASE = noClasses().that()
            .resideInAPackage(ROOT + ".admission..")
            .should().dependOnClassesThat(
                    com.tngtech.archunit.base.DescribedPredicate.describe(
                            "another Dokene module than tenant and database",
                            javaClass -> javaClass.getPackageName().startsWith(ROOT + ".")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".admission")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".tenant")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".database")))
            .orShould().dependOnClassesThat().resideInAnyPackage("org.springframework.web..",
                    "org.springframework.http..", "jakarta.servlet..")
            .because("ADR 0041: the admission budget is called by the send path and the scheduler, so it depends "
                    + "on neither, makes no provider call and has no HTTP surface");

    private static final ArchRule HTTP_PRIMITIVES_STAY_NEUTRAL = noClasses().that()
            .resideInAPackage(ROOT + ".http..")
            .should().dependOnClassesThat(
                    com.tngtech.archunit.base.DescribedPredicate.describe(
                            "another Dokene module",
                            javaClass -> javaClass.getPackageName().startsWith(ROOT + ".")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".http")))
            .because("issue 209: every module's controllers share the If-Match grammar, so it depends on none of them");

    private static final ArchRule DATABASE_BOUNDARY_STAYS_NEUTRAL = noClasses().that()
            .resideInAPackage(ROOT + ".database..")
            .should().dependOnClassesThat(
                    com.tngtech.archunit.base.DescribedPredicate.describe(
                            "another Dokene module than ratelimit",
                            javaClass -> javaClass.getPackageName().startsWith(ROOT + ".")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".database")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".ratelimit")))
            .because("issue 246: every module's requests share the database-outage answer, so it depends on none of them");

    private static final ArchRule SECRET_MATERIAL_NEVER_LEAVES_INTEGRATION = noClasses().that()
            .resideOutsideOfPackage(ROOT + ".integration..")
            .should().dependOnClassesThat(JavaClass.Predicates.belongToAnyOf(IntegrationSecretResolver.class)
                    .or(JavaClass.Predicates.belongToAnyOf(SecretUnavailableException.class))
                    .or(JavaClass.Predicates.resideInAPackage(ROOT + ".integration.secrets..")))
            .because("ADR 0024 §3: the secret resolver port, its failure shape and the secret sources are reachable "
                    + "only from integration");

    private static final ArchRule MESSAGING_DOMAIN_IS_PURE = noClasses().that()
            .resideInAPackage(ROOT + ".messaging.domain..")
            .should().dependOnClassesThat(
                    com.tngtech.archunit.base.DescribedPredicate.describe(
                            "anything but java.*, messaging.domain and ai.domain",
                            javaClass -> !javaClass.getPackageName().startsWith("java.")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".messaging.domain")
                                    && !javaClass.getPackageName().startsWith(ROOT + ".ai.domain")))
            .because("spec 0001: the aggregate is pure; Spring, JDBC and other modules stay in application and persistence");

    private static final ArchRule ONLY_THE_SIGNATURE_VERIFIER_BUILDS_VERIFIED_BODIES = noClasses()
            .that(DescribedPredicate.not(JavaClass.Predicates.belongToAnyOf(WebhookSignatureVerifier.class)))
            // accessTargetWhere sees constructor references (VerifiedWebhookBody::new) as well as calls with new.
            .should().accessTargetWhere(JavaAccess.Predicates.target(AccessTarget.Predicates.constructor()
                    .and(HasOwner.Predicates.With.owner(JavaClass.Predicates.equivalentTo(VerifiedWebhookBody.class)))))
            .because("spec 0007 AC-9: a verified body exists only after the HMAC comparison in the signature verifier");

    private static final ArchRule WEBHOOK_VERIFY_STAYS_INSIDE_INTEGRATION = noClasses().that()
            .resideOutsideOfPackage(ROOT + ".integration..")
            .should().dependOnClassesThat().resideInAPackage(ROOT + ".integration.whatsapp.webhook.verify..")
            .because("spec 0007 AC-9: the verifier is an integration adapter detail; the route in integration composes it");

    private static final ArchRule WEBHOOK_VERIFY_IS_PLAIN = noClasses().that()
            .resideInAPackage(ROOT + ".integration.whatsapp.webhook.verify..")
            .should().dependOnClassesThat().resideInAnyPackage("com.fasterxml.jackson..",
                    "org.springframework.security..", "..api..")
            .because("spec 0007 AC-9 and AC-11: verification runs on raw bytes, adds no filter chain and touches no API");

    @Test
    void followUpReachesTheAiProviderOnlyThroughTheBudgetedRunner() {
        FOLLOW_UP_REACHES_THE_AI_PROVIDER_ONLY_THROUGH_THE_RUNNER.check(production);
    }

    /** Negative proof (ADR 0035): a follow-up class calling the provider directly is reported. */
    @Test
    void aDirectFollowUpProviderCallFailsTheRunnerRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(DirectAiProviderCallFixture.class, AiProvider.class);

        assertThat(FOLLOW_UP_REACHES_THE_AI_PROVIDER_ONLY_THROUGH_THE_RUNNER.evaluate(fixture).hasViolation()).isTrue();
    }

    @Test
    void membershipsAreWrittenOnlyByKnownUseCases() {
        MEMBERSHIPS_ARE_WRITTEN_ONLY_BY_KNOWN_USE_CASES.check(production);
    }

    @Test
    void providerHealthNeverReachesTheSendPortOrPostsToTheProvider() {
        PROVIDER_HEALTH_NEVER_SENDS.check(production);
    }

    /** Negative proof (ADR 0038): the send adapter itself, which does post, is reported once the rule looks at it. */
    @Test
    void aClassThatPostsToTheProviderFailsTheProviderHealthRule() {
        ArchRule sameRuleOverTheSendAdapter = noClasses().that().haveSimpleName("GraphApiMessagingProvider")
                .should().dependOnClassesThat().areAssignableTo(MessagingProvider.class)
                .orShould().callMethodWhere(JavaCall.Predicates.target(HasName.Predicates.name("post"))
                        .and(JavaCall.Predicates.target(HasOwner.Predicates.With.owner(
                                JavaClass.Predicates.simpleName("GraphApiHttp")))));

        assertThat(sameRuleOverTheSendAdapter.evaluate(production).hasViolation()).isTrue();
    }

    @Test
    void rateLimitPrimitivesDependOnNoModule() {
        RATE_LIMIT_PRIMITIVES_STAY_NEUTRAL.check(production);
    }

    @Test
    void admissionDependsOnlyOnTenantAndDatabase() {
        ADMISSION_DEPENDS_ONLY_ON_TENANT_AND_DATABASE.check(production);
    }

    /** Negative proof (ADR 0041): the package pattern really matches, so an admission class using messaging is reported. */
    @Test
    void anAdmissionClassThatDependsOnMessagingFailsTheAdmissionRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(AdmissionDependsOnMessagingFixture.class, MessageStatus.class);

        assertThat(ADMISSION_DEPENDS_ONLY_ON_TENANT_AND_DATABASE.evaluate(fixture).hasViolation()).isTrue();
    }

    @Test
    void operationsOnlyReadsThroughItsPortsAndNothingDependsOnIt() {
        OPERATIONS_ONLY_READS.check(production);
        NOTHING_DEPENDS_ON_OPERATIONS.check(production);
    }

    /** Negative proof (ADR 0042): an operations class reaching the work ledger repository is reported by both rules. */
    @Test
    void anOperationsClassThatReachesTheLedgerFailsTheReadRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(OperationsReachesLedgerFixture.class, FollowUpWorkLedgerRepository.class);
        JavaClasses dependent = new ClassFileImporter()
                .importClasses(DependsOnOperationsFixture.class, LastRunState.class);

        assertThat(OPERATIONS_ONLY_READS.evaluate(fixture).hasViolation()).isTrue();
        assertThat(NOTHING_DEPENDS_ON_OPERATIONS.evaluate(dependent).hasViolation()).isTrue();
    }

    /**
     * Negative proof (issue 545): the read rule allows only the named read ports of {@code followup.application}, so
     * an operations class reaching any other class of that package, here the scheduler itself, is reported.
     */
    @Test
    void anOperationsClassThatReachesAnotherFollowUpApplicationClassFailsTheReadRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(OperationsReachesSchedulerFixture.class, FollowUpSchedulingCoordinator.class);

        assertThat(OPERATIONS_ONLY_READS.evaluate(fixture).getFailureReport().getDetails())
                .anyMatch(line -> line.contains("<" + FollowUpSchedulingCoordinator.class.getName() + ">"));
    }

    /** The allowed read ports, the tick summary included, raise no violation on their own. */
    @Test
    void anOperationsClassThatUsesOnlyTheReadPortsPassesTheReadRule() {
        JavaClasses fixture = new ClassFileImporter().importClasses(OperationsUsesReadPortsFixture.class);

        assertThat(OPERATIONS_ONLY_READS.evaluate(fixture).hasViolation()).isFalse();
    }

    /** Stands for a class of another module that uses an operations type. */
    private static final class DependsOnOperationsFixture {
        @SuppressWarnings("unused")
        private LastRunState state;
    }

    @Test
    void httpPrimitivesDependOnNoModule() {
        HTTP_PRIMITIVES_STAY_NEUTRAL.check(production);
    }

    @Test
    void databaseOutageBoundaryDependsOnNoModule() {
        DATABASE_BOUNDARY_STAYS_NEUTRAL.check(production);
    }

    @Test
    void nothingUpstreamOfMessagingDependsOnIt() {
        UPSTREAM_NEVER_DEPENDS_ON_MESSAGING.check(production);
    }

    @Test
    void messagingNeverDependsOnIntegration() {
        MESSAGING_NEVER_DEPENDS_ON_INTEGRATION.check(production);
    }

    @Test
    void templateNeverDependsOnMessagingOrIntegration() {
        TEMPLATE_NEVER_DEPENDS_ON_MESSAGING_OR_INTEGRATION.check(production);
    }

    @Test
    void onlyVerifiedWebhookHandlersReachTheDeliverySink() {
        ONLY_VERIFIED_HANDLERS_REACH_THE_DELIVERY_SINK.check(production);
    }

    /** Negative proof: an integration class handing a raw report to the sink is reported. */
    @Test
    void aRawReportBypassFailsTheSinkRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(RawReportBypassFixture.class, DeliveryStatusSink.class);

        assertThat(ONLY_VERIFIED_HANDLERS_REACH_THE_DELIVERY_SINK.evaluate(fixture).hasViolation()).isTrue();
    }

    @Test
    void onlyTheWebhookVerifierBuildsVerifiedEvents() {
        ONLY_THE_WEBHOOK_VERIFIER_BUILDS_VERIFIED_EVENTS.check(production);
    }

    /** Negative proof: a class outside the verifier fabricating a verified event is reported. */
    @Test
    void aFabricatedVerifiedEventFailsTheConstructionRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(FabricatedWebhookEventFixture.class, VerifiedWebhookEvent.class);

        assertThat(ONLY_THE_WEBHOOK_VERIFIER_BUILDS_VERIFIED_EVENTS.evaluate(fixture).hasViolation()).isTrue();
    }

    @Test
    void webhooksNeverReachMessageCommandsOrTheSendPath() {
        WEBHOOKS_NEVER_REACH_COMMANDS_OR_SENDS.check(production);
    }

    @Test
    void messagingDomainIsPlainJavaPlusAiDomain() {
        MESSAGING_DOMAIN_IS_PURE.check(production);
    }

    @Test
    void onlyTheSignatureVerifierBuildsVerifiedBodies() {
        ONLY_THE_SIGNATURE_VERIFIER_BUILDS_VERIFIED_BODIES.check(production);
    }

    /** Negative proof (spec 0007 AC-9): a same package class forging a verified body is reported. */
    @Test
    void aForgedVerifiedBodyFailsTheConstructionRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(ForgedVerifiedBodyFixture.class, VerifiedWebhookBody.class);

        assertThat(ONLY_THE_SIGNATURE_VERIFIER_BUILDS_VERIFIED_BODIES.evaluate(fixture).hasViolation()).isTrue();
    }

    /** Negative proof (spec 0007 AC-9): forging through {@code VerifiedWebhookBody::new} is reported as well. */
    @Test
    void aForgedVerifiedBodyByConstructorReferenceFailsTheConstructionRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(ForgedVerifiedBodyReferenceFixture.class, VerifiedWebhookBody.class);

        assertThat(ONLY_THE_SIGNATURE_VERIFIER_BUILDS_VERIFIED_BODIES.evaluate(fixture).hasViolation()).isTrue();
    }

    @Test
    void webhookVerifyIsReachableOnlyFromIntegration() {
        WEBHOOK_VERIFY_STAYS_INSIDE_INTEGRATION.check(production);
    }

    /** Negative proof (spec 0007 AC-9): a followup class reaching the verifier's refusal is reported. */
    @Test
    void aClassOutsideIntegrationReachingWebhookVerifyFailsTheRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(UpstreamDependsOnWebhookVerifyFixture.class, WebhookVerificationException.class);

        assertThat(WEBHOOK_VERIFY_STAYS_INSIDE_INTEGRATION.evaluate(fixture).hasViolation()).isTrue();
    }

    @Test
    void webhookVerifyDependsOnNoJsonSecurityOrApiPackage() {
        WEBHOOK_VERIFY_IS_PLAIN.check(production);
    }

    @Test
    void secretMaterialNeverLeavesIntegration() {
        SECRET_MATERIAL_NEVER_LEAVES_INTEGRATION.check(production);
    }

    /** Negative proof (spec 0006 AC-7): each of the rule's three predicates is exercised by its own fixture. */
    @Test
    void aClassOutsideIntegrationReachingSecretMaterialFailsTheSecretRule() {
        JavaClasses port = new ClassFileImporter()
                .importClasses(UpstreamDependsOnSecretPortFixture.class, IntegrationSecretResolver.class);
        JavaClasses failure = new ClassFileImporter()
                .importClasses(UpstreamDependsOnSecretFailureFixture.class, SecretUnavailableException.class);
        JavaClasses source = new ClassFileImporter()
                .importClasses(UpstreamDependsOnSecretSourceFixture.class, SecretSourceType.class);

        assertThat(SECRET_MATERIAL_NEVER_LEAVES_INTEGRATION.evaluate(port).hasViolation()).isTrue();
        assertThat(SECRET_MATERIAL_NEVER_LEAVES_INTEGRATION.evaluate(failure).hasViolation()).isTrue();
        assertThat(SECRET_MATERIAL_NEVER_LEAVES_INTEGRATION.evaluate(source).hasViolation()).isTrue();
    }

    /** Negative proof (spec 0001 AC-11): the package patterns really match, so a violating fixture is reported. */
    @Test
    void anIntentionalFollowUpToMessagingImportFailsTheRule() {
        JavaClasses fixture = new ClassFileImporter()
                .importClasses(UpstreamDependsOnMessagingFixture.class, MessageStatus.class);

        assertThat(UPSTREAM_NEVER_DEPENDS_ON_MESSAGING.evaluate(fixture).hasViolation()).isTrue();
        assertThat(UPSTREAM_NEVER_DEPENDS_ON_MESSAGING.evaluate(production).hasViolation()).isFalse();
    }
}
