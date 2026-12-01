// ABOUTME: Proves the JSON contract and the error answers of the operations summary route without a database
// ABOUTME: (spec 0025 AC-1, AC-11, AC-13): exact section shapes, and 403, 429 and 500 with an empty body.
package io.github.stevdrey.dokene.operations.api;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.stevdrey.dokene.database.DatabaseUnavailability;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.CappedCount;
import io.github.stevdrey.dokene.followup.application.FollowUpBacklogReader.FollowUpBacklog;
import io.github.stevdrey.dokene.messaging.application.ProviderHealthReader.ProviderHealthStatus;
import io.github.stevdrey.dokene.messaging.domain.ProviderHealthState;
import io.github.stevdrey.dokene.operations.application.LastRunState;
import io.github.stevdrey.dokene.operations.application.OperationsRateLimitedException;
import io.github.stevdrey.dokene.operations.application.OperationsSummaryService;
import io.github.stevdrey.dokene.operations.application.OperationsSummaryService.OperationsSummary;
import io.github.stevdrey.dokene.tenant.application.TenantAccessDeniedException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class OperationsSummaryControllerTest {
    private final OperationsSummaryService summaries = mock(OperationsSummaryService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new OperationsSummaryController(summaries))
            .setControllerAdvice(new OperationsExceptionHandler(new DatabaseUnavailability(Duration.ofSeconds(5))))
            .build();

    @Test
    void everyAvailableSectionHasExactlyItsContractFields() throws Exception {
        CappedCount none = new CappedCount(0, false);
        when(summaries.summary()).thenReturn(new OperationsSummary(
                Optional.of(new FollowUpBacklog(new CappedCount(12, false), new CappedCount(1000, true), none, none,
                        new CappedCount(2, false), none, Optional.of(Duration.ofMillis(340_900)))),
                Optional.of(LastRunState.STALE),
                Optional.of(new ProviderHealthStatus(ProviderHealthState.DEGRADED,
                        Instant.parse("2026-11-30T14:02:11.987654Z"), Optional.of(Instant.parse("2026-11-30T15:00:00Z"))))));

        mvc.perform(get("/api/operations/summary")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(content().json("""
                        {
                          "backlog": {
                            "availability": "AVAILABLE",
                            "pending": {"count": 12, "capped": false},
                            "due": {"count": 1000, "capped": true},
                            "claimed": {"count": 0, "capped": false},
                            "expiredClaims": {"count": 0, "capped": false},
                            "retry": {"count": 2, "capped": false},
                            "exhausted": {"count": 0, "capped": false},
                            "oldestDueAgeSeconds": 340
                          },
                          "lastRun": {"availability": "AVAILABLE", "state": "STALE"},
                          "providerHealth": {
                            "availability": "AVAILABLE",
                            "provider": "META_WHATSAPP",
                            "state": "DEGRADED",
                            "stateChangedAt": "2026-11-30T14:02:11Z"
                          }
                        }
                        """, JsonCompareMode.STRICT));
    }

    @Test
    void anUnavailableSectionIsExactlyItsAvailability() throws Exception {
        when(summaries.summary()).thenReturn(new OperationsSummary(Optional.empty(), Optional.empty(),
                Optional.empty()));

        mvc.perform(get("/api/operations/summary")).andExpect(status().isOk())
                .andExpect(content().json("""
                        {
                          "backlog": {"availability": "UNAVAILABLE"},
                          "lastRun": {"availability": "UNAVAILABLE"},
                          "providerHealth": {"availability": "UNAVAILABLE"}
                        }
                        """, JsonCompareMode.STRICT));
    }

    @Test
    void aDeniedCallerGetsAnEmptyForbidden() throws Exception {
        when(summaries.summary()).thenThrow(new TenantAccessDeniedException());

        mvc.perform(get("/api/operations/summary")).andExpect(status().isForbidden())
                .andExpect(content().string(""));
    }

    @Test
    void aCallOverTheBudgetGetsRetryAfterInWholeSecondsRoundedUp() throws Exception {
        when(summaries.summary()).thenThrow(new OperationsRateLimitedException(Duration.ofMillis(1200)));

        mvc.perform(get("/api/operations/summary")).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "2")).andExpect(content().string(""));
    }

    @Test
    void anUnexpectedFailureGetsAnEmptyInternalError() throws Exception {
        when(summaries.summary()).thenThrow(new IllegalStateException("tenant 123 detail that must not leak"));

        mvc.perform(get("/api/operations/summary")).andExpect(status().isInternalServerError())
                .andExpect(content().string(""));
    }
}
