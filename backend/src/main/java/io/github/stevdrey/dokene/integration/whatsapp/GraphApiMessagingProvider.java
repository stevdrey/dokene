// ABOUTME: Sends one approved WhatsApp template through Meta's Cloud API with the tenant's own credential (ADR 0027).
// ABOUTME: Transport only: no policy or approval authority, one POST and never a retry; exceptions never cross the port.
package io.github.stevdrey.dokene.integration.whatsapp;

import io.github.stevdrey.dokene.integration.application.IntegrationSecretResolver;
import io.github.stevdrey.dokene.integration.application.IntegrationSecretResolver.ResolvedSecret;
import io.github.stevdrey.dokene.integration.application.IntegrationSecretResolver.SecretPurpose;
import io.github.stevdrey.dokene.integration.application.IntegrationSecretResolver.SecretReference;
import io.github.stevdrey.dokene.integration.application.IntegrationSecretResolver.Tenant;
import io.github.stevdrey.dokene.integration.application.WhatsAppIntegrationRepository;
import io.github.stevdrey.dokene.integration.application.WhatsAppOutboundSafetyControl;
import io.github.stevdrey.dokene.integration.domain.WhatsAppIntegration;
import io.github.stevdrey.dokene.integration.whatsapp.GraphApiHttp.NotSent;
import io.github.stevdrey.dokene.integration.whatsapp.GraphApiHttp.PostOutcome;
import io.github.stevdrey.dokene.integration.whatsapp.GraphApiHttp.Responded;
import io.github.stevdrey.dokene.integration.whatsapp.GraphApiHttp.Unknown;
import io.github.stevdrey.dokene.messaging.application.MessagingProvider;
import io.github.stevdrey.dokene.messaging.application.OutboundSendCommand;
import io.github.stevdrey.dokene.messaging.domain.ApprovalFingerprint.ParameterFormat;
import io.github.stevdrey.dokene.messaging.domain.FailureCategory;
import io.github.stevdrey.dokene.messaging.domain.OutboundMessage;
import io.github.stevdrey.dokene.messaging.domain.ProviderSendResult;
import io.github.stevdrey.dokene.messaging.domain.ProviderSendResult.Accepted;
import io.github.stevdrey.dokene.messaging.domain.ProviderSendResult.FailedTransiently;
import io.github.stevdrey.dokene.messaging.domain.ProviderSendResult.OutcomeUnknown;
import io.github.stevdrey.dokene.messaging.domain.ProviderSendResult.RejectedPermanently;
import io.github.stevdrey.dokene.messaging.domain.ProviderSignalKind;
import io.github.stevdrey.dokene.template.domain.TemplateMapping;
import io.github.stevdrey.dokene.template.domain.TemplateParameterValues;
import io.github.stevdrey.dokene.tenant.application.TenantContextProvider;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@Component
public class GraphApiMessagingProvider implements MessagingProvider {
    /**
     * Meta documents the send response id only as a string ("WhatsApp message ID" in status webhooks); the
     * {@code wamid.} prefix appears in examples, not in the contract. The id is therefore treated as opaque: this
     * pattern only guarantees it can be stored and matched by exact equality, never its provider format (ADR 0027).
     */
    private static final Pattern MESSAGE_ID = Pattern.compile("^[A-Za-z0-9._:=+/-]{1,128}$");
    /** Statuses that mean Meta took the message; acceptance is never delivery, which only a webhook reports. */
    private static final Set<String> ACCEPTED_STATUSES = Set.of("accepted", "held_for_quality_assessment");

    private final WhatsAppIntegrationRepository integrations;
    private final ObjectProvider<IntegrationSecretResolver> secrets;
    private final TenantContextProvider contexts;
    private final GraphApiHttp http;
    private final JsonMapper json = JsonMapper.builder().build();

    public GraphApiMessagingProvider(WhatsAppIntegrationRepository integrations,
            ObjectProvider<IntegrationSecretResolver> secrets, TenantContextProvider contexts,
            GraphApiHttp http) {
        this.integrations = Objects.requireNonNull(integrations, "Integrations are required");
        this.secrets = Objects.requireNonNull(secrets, "Secrets are required");
        this.contexts = Objects.requireNonNull(contexts, "Tenant contexts are required");
        this.http = Objects.requireNonNull(http, "Graph API HTTP is required");
    }

    /** The outcome of everything done before the POST: a refusal, or what the single POST needs. */
    private sealed interface Preparation {
    }

    private record Refused(ProviderSendResult result) implements Preparation {
    }

    /** The open secret is owned by {@link #dispatch}, which closes it. */
    private record Prepared(URI uri, byte[] payload, long deadline, ResolvedSecret secret) implements Preparation {
    }

    @Override
    public ProviderSendResult send(OutboundSendCommand command) {
        return exchange(command).result();
    }

    /** Everything that fails before the POST is a local cause: it gives a result and no health signal (ADR 0038). */
    @Override
    public Exchange exchange(OutboundSendCommand command) {
        Preparation preparation;
        try {
            preparation = prepare(command);
        } catch (RuntimeException | Error failure) {
            // Nothing can have left yet. No exception detail crosses the port.
            return unsignalled(new FailedTransiently(FailureCategory.PROVIDER_UNAVAILABLE));
        }
        return switch (preparation) {
            case Refused refused -> unsignalled(refused.result());
            case Prepared prepared -> dispatch(prepared);
        };
    }

    private Exchange unsignalled(ProviderSendResult result) {
        return new Exchange(result, Optional.empty());
    }

    /** Checks the command, the sender and the credential; resolving the secret is the last step, so none leaks. */
    private Preparation prepare(OutboundSendCommand command) {
        Optional<FailureCategory> invalid = validate(command);
        if (invalid.isPresent()) {
            return new Refused(new RejectedPermanently(invalid.get()));
        }
        TenantId tenantId = contexts.requireCurrent().tenantId();
        Optional<WhatsAppIntegration> found = integrations.findByTenant(tenantId);
        // The tenant switch, the integration state and the sender identity as they are now, after the claim committed.
        // Never send from a sender other than the one the approval bound, even if it was re-proven since.
        if (found.isEmpty() || !found.get().outboundEnabled() || !found.get().enabled()
                || !found.get().ownershipVerified()
                || !WhatsAppIntegration.isMetaId(found.get().phoneNumberId())
                || !WhatsAppOutboundSafetyControl.senderRevision(found.get()).equals(command.expectedSender())) {
            return new Refused(new RejectedPermanently(FailureCategory.POLICY_VIOLATION));
        }
        WhatsAppIntegration integration = found.get();
        IntegrationSecretResolver resolver = secrets.getIfAvailable();
        if (resolver == null) {
            return new Refused(new RejectedPermanently(FailureCategory.AUTHENTICATION));
        }
        URI uri = http.uri(integration.phoneNumberId() + "/messages");
        byte[] payload = json.writeValueAsBytes(payload(command));
        long deadline = http.deadline();
        try {
            return new Prepared(uri, payload, deadline,
                    resolver.resolve(new Tenant(tenantId, SecretPurpose.WHATSAPP_ACCESS_TOKEN),
                            new SecretReference(integration.secretRef())));
        } catch (RuntimeException unresolvable) {
            return new Refused(new RejectedPermanently(FailureCategory.AUTHENTICATION));
        }
    }

    /** The single POST; from here on any failure may follow a transmitted request, so it is uncertain. */
    private Exchange dispatch(Prepared prepared) {
        try (ResolvedSecret secret = prepared.secret()) {
            PostOutcome outcome = secret.withValue(
                    token -> http.post(prepared.uri(), token, prepared.payload(), prepared.deadline()));
            ProviderSendResult result = classify(outcome);
            return new Exchange(result, signal(outcome));
        } catch (RuntimeException | Error failure) {
            // The HTTP layer never throws for transport failures, so this is ours and says nothing about Meta.
            return unsignalled(new OutcomeUnknown(Optional.empty()));
        }
    }

    /**
     * What the exchange says about Meta, apart from what it means for the message. Any definitive answer shows Meta
     * was there to give it, a tenant's own refusal included; only throttling, an unusable status or no answer count
     * against it. A local cause, or our own deadline interrupting the call, says nothing. The pair rate limit is
     * about one recipient, not the sender, so it is an ordinary answer here (issue 497).
     */
    private Optional<ProviderSignalKind> signal(PostOutcome outcome) {
        return switch (outcome) {
            case NotSent notSent -> notSent.connectionTried() ? Optional.of(ProviderSignalKind.OUTAGE)
                    : Optional.empty();
            case Unknown unknown -> unknown.interrupted() ? Optional.empty() : Optional.of(ProviderSignalKind.OUTAGE);
            case Responded responded when responded.status() >= 200 && responded.status() < 300 ->
                    Optional.of(ProviderSignalKind.SUCCESS);
            case Responded responded when responded.status() >= 400 && responded.status() < 500 ->
                    Optional.of(GraphApiSendErrors.throttlesSender(responded.status(), errorCode(responded.body()))
                            ? ProviderSignalKind.THROTTLED : ProviderSignalKind.SUCCESS);
            case Responded _ -> Optional.of(ProviderSignalKind.OUTAGE);
        };
    }

    /** Re-checks the shape Meta accepts with the contract's own rules, so a malformed command is refused, not sent. */
    private Optional<FailureCategory> validate(OutboundSendCommand command) {
        if (!OutboundMessage.E164.matcher(command.recipientPhone()).matches()) {
            return Optional.of(FailureCategory.INVALID_RECIPIENT);
        }
        boolean templateValid = TemplateMapping.PROVIDER_TEMPLATE_NAME.matcher(command.providerTemplateName()).matches()
                && TemplateMapping.LANGUAGE.matcher(command.language()).matches()
                && command.parameters().size() <= TemplateMapping.MAX_PARAMETERS
                && command.parameters().stream().allMatch(TemplateParameterValues::acceptable)
                && (command.parameterFormat() != ParameterFormat.NAMED || namesAcceptable(command.parameterNames()));
        return templateValid ? Optional.empty() : Optional.of(FailureCategory.TEMPLATE_REJECTED);
    }

    /** A named parameter is filled by its name, so each one must follow the mapping's grammar and be distinct. */
    private boolean namesAcceptable(List<String> names) {
        return names.stream().allMatch(name -> TemplateMapping.PARAMETER_NAME.matcher(name).matches())
                && new HashSet<>(names).size() == names.size();
    }

    /**
     * The only request this adapter sends: an approved template with its bound parameters, in order. A {@code NAMED}
     * template also names each parameter, as Meta requires for named placeholders; a positional one never does.
     */
    private ObjectNode payload(OutboundSendCommand command) {
        ObjectNode root = json.createObjectNode();
        root.put("messaging_product", "whatsapp");
        root.put("recipient_type", "individual");
        root.put("to", command.recipientPhone());
        root.put("type", "template");
        ObjectNode template = root.putObject("template");
        template.put("name", command.providerTemplateName());
        template.putObject("language").put("code", command.language());
        if (!command.parameters().isEmpty()) {
            ObjectNode body = template.putArray("components").addObject();
            body.put("type", "body");
            ArrayNode parameters = body.putArray("parameters");
            for (int index = 0; index < command.parameters().size(); index++) {
                ObjectNode parameter = parameters.addObject().put("type", "text");
                if (command.parameterFormat() == ParameterFormat.NAMED) {
                    parameter.put("parameter_name", command.parameterNames().get(index));
                }
                parameter.put("text", command.parameters().get(index));
            }
        }
        return root;
    }

    private ProviderSendResult classify(PostOutcome outcome) {
        return switch (outcome) {
            case NotSent _ -> new FailedTransiently(FailureCategory.PROVIDER_UNAVAILABLE);
            case Unknown _ -> new OutcomeUnknown(Optional.empty());
            case Responded responded when responded.status() >= 200 && responded.status() < 300 ->
                    accepted(responded.body());
            case Responded responded -> GraphApiSendErrors.classify(responded.status(), errorCode(responded.body()));
        };
    }

    /** A 2xx without a usable id is uncertain: Meta may have taken the message even though the answer is unusable. */
    private ProviderSendResult accepted(byte[] body) {
        JsonNode message = parse(body).path("messages").path(0);
        JsonNode idNode = message.path("id");
        String id = idNode.isString() ? idNode.asString() : null;
        if (id == null || !MESSAGE_ID.matcher(id).matches()) {
            return new OutcomeUnknown(Optional.empty());
        }
        JsonNode status = message.path("message_status");
        if (status.isMissingNode() || status.isNull() || ACCEPTED_STATUSES.contains(status.asString(""))) {
            return new Accepted(id);
        }
        // An id with another status (for example paused) is not acceptance, but webhooks may still report it.
        return new OutcomeUnknown(Optional.of(id));
    }

    /** Only the integer {@code error.code} is read; message, details and trace ids are provider text and dropped. */
    private OptionalInt errorCode(byte[] body) {
        JsonNode code = parse(body).path("error").path("code");
        return code.isInt() ? OptionalInt.of(code.intValue()) : OptionalInt.empty();
    }

    private JsonNode parse(byte[] body) {
        if (body == null) {
            return json.missingNode();
        }
        try {
            return json.readTree(body);
        } catch (JacksonException malformed) {
            return json.missingNode();
        }
    }
}
