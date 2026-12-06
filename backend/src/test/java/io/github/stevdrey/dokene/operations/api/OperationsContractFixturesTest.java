// ABOUTME: Provider side of the operations summary v1 fixtures (issue 464, ADR 0042): every example is exactly what the
// ABOUTME: real controller writes for the same summary, and the closed value lists equal the Java enums.
package io.github.stevdrey.dokene.operations.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.stevdrey.dokene.database.DatabaseUnavailability;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.CappedCount;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.FollowUpBacklog;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader.ProviderHealthStatus;
import io.github.stevdrey.dokene.messaging.domain.MessagingProviderKey;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthState;
import io.github.stevdrey.dokene.operations.api.OperationsSummaryResponse.Availability;
import io.github.stevdrey.dokene.operations.application.LastRunState;
import io.github.stevdrey.dokene.operations.application.OperationsSummaryService;
import io.github.stevdrey.dokene.operations.application.OperationsSummaryService.OperationsSummary;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OperationsContractFixturesTest {
    private static final JsonMapper JSON = new JsonMapper();

    private final JsonNode fixture = load();
    private final OperationsSummaryService summaries = mock(OperationsSummaryService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new OperationsSummaryController(summaries))
            .setControllerAdvice(new OperationsExceptionHandler(new DatabaseUnavailability(Duration.ofSeconds(5))))
            .build();

    @TestFactory
    Stream<DynamicTest> everyValidExampleIsExactlyWhatTheControllerWrites() {
        return named(fixture.get("response").get("valid")).entrySet().stream()
                .map(entry -> dynamicTest("response.valid." + entry.getKey(), () -> {
                    when(summaries.summary()).thenReturn(summaryOf(entry.getValue()));
                    mvc.perform(get("/api/operations/summary")).andExpect(status().isOk())
                            .andExpect(content().json(entry.getValue().toString(), JsonCompareMode.STRICT));
                }));
    }

    @Test
    void closedValueListsEqualTheJavaEnums() {
        JsonNode enums = fixture.get("enums");
        assertThat(strings(enums.get("Availability"))).containsExactlyElementsOf(names(Availability.values()));
        assertThat(strings(enums.get("LastRunState"))).containsExactlyElementsOf(names(LastRunState.values()));
        assertThat(strings(enums.get("ProviderHealthState")))
                .containsExactlyElementsOf(names(ProviderHealthState.values()));
        assertThat(strings(enums.get("MessagingProviderKey")))
                .containsExactlyElementsOf(names(MessagingProviderKey.values()));
        assertThat(enums.propertyNames()).containsExactlyInAnyOrder("Availability", "LastRunState",
                "ProviderHealthState", "MessagingProviderKey");
    }

    /** The consumer renders each closed value, so the examples must show every one of them at least once. */
    @Test
    void theValidExamplesCoverEveryStateAndEdge() {
        Set<String> lastRunStates = new LinkedHashSet<>();
        Set<String> providerStates = new LinkedHashSet<>();
        Set<String> availabilities = new LinkedHashSet<>();
        boolean capped = false;
        boolean nothingDue = false;
        for (JsonNode example : named(fixture.get("response").get("valid")).values()) {
            for (String section : List.of("backlog", "lastRun", "providerHealth")) {
                availabilities.add(example.get(section).get("availability").asString());
            }
            if (available(example.get("lastRun")).isPresent()) {
                lastRunStates.add(example.get("lastRun").get("state").asString());
            }
            if (available(example.get("providerHealth")).isPresent()) {
                providerStates.add(example.get("providerHealth").get("state").asString());
            }
            if (available(example.get("backlog")).isPresent()) {
                JsonNode backlog = example.get("backlog");
                capped |= backlog.get("pending").get("capped").asBoolean();
                nothingDue |= backlog.get("oldestDueAgeSeconds").isNull();
            }
        }
        assertThat(lastRunStates).containsExactlyInAnyOrderElementsOf(names(LastRunState.values()));
        assertThat(providerStates).containsExactlyInAnyOrderElementsOf(names(ProviderHealthState.values()));
        assertThat(availabilities).containsExactlyInAnyOrderElementsOf(names(Availability.values()));
        assertThat(capped).isTrue();
        assertThat(nothingDue).isTrue();
    }

    private static OperationsSummary summaryOf(JsonNode example) {
        return new OperationsSummary(
                available(example.get("backlog")).map(OperationsContractFixturesTest::backlog),
                available(example.get("lastRun")).map(node -> LastRunState.valueOf(node.get("state").asString())),
                available(example.get("providerHealth")).map(node -> new ProviderHealthStatus(
                        ProviderHealthState.valueOf(node.get("state").asString()),
                        Instant.parse(node.get("stateChangedAt").asString()), Optional.empty())));
    }

    private static FollowUpBacklog backlog(JsonNode node) {
        JsonNode age = node.get("oldestDueAgeSeconds");
        return new FollowUpBacklog(count(node, "pending"), count(node, "due"), count(node, "claimed"),
                count(node, "expiredClaims"), count(node, "retry"), count(node, "exhausted"),
                age.isNull() ? Optional.empty() : Optional.of(Duration.ofSeconds(age.asLong())));
    }

    private static CappedCount count(JsonNode backlog, String name) {
        JsonNode count = backlog.get(name);
        return new CappedCount(count.get("count").asInt(), count.get("capped").asBoolean());
    }

    private static Optional<JsonNode> available(JsonNode section) {
        return "AVAILABLE".equals(section.get("availability").asString()) ? Optional.of(section) : Optional.empty();
    }

    private static List<String> strings(JsonNode array) {
        assertThat(array.isArray()).isTrue();
        return array.valueStream().map(JsonNode::asString).toList();
    }

    private static List<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }

    private JsonNode load() {
        try (InputStream in = getClass().getResourceAsStream("/contracts/operations/v1/summary.json")) {
            assertThat(in).isNotNull();
            return JSON.readTree(in);
        } catch (IOException exception) {
            throw new IllegalStateException("Cannot read operations summary fixture", exception);
        }
    }

    private static Map<String, JsonNode> named(JsonNode object) {
        var result = new LinkedHashMap<String, JsonNode>();
        object.properties().forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        assertThat(result).isNotEmpty();
        return result;
    }
}
