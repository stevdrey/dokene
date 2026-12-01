// ABOUTME: Pins the paths the error-dispatch filter treats as Phase 3 routes (issue 293): every message, messaging,
// ABOUTME: template and integration route plus the submit route under a customer, and nothing from Phase 1 or 2.
package io.github.stevdrey.dokene.messaging.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class Phase3ErrorPageFilterTest {
    @Test
    void phase3RoutesAreMatched() {
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/messages")).isTrue();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/messages/7a5c0000-0000-4000-8000-000000000001/sends"))
                .isTrue();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/messaging/locales")).isTrue();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/templates/GENERAL_FOLLOW_UP/approval-refresh")).isTrue();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/integrations/whatsapp/outbound")).isTrue();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/customers/7a5c0000-0000-4000-8000-0000000c0001/messages"))
                .isTrue();
    }

    @Test
    void otherRoutesAreNot() {
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/customers")).isFalse();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/customers/7a5c0000-0000-4000-8000-0000000c0001")).isFalse();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/customers/x/purchases")).isFalse();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/follow-up-queue")).isFalse();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/webhooks/whatsapp")).isFalse();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/messagesx")).isFalse();
    }

    @Test
    void anOperationsRouteIsAnEmptyBodyPathAndNotAPhase3Path() {
        assertThat(Phase3ErrorPageFilter.isEmptyBodyPath("/api/operations/summary")).isTrue();
        assertThat(Phase3ErrorPageFilter.isPhase3Path("/api/operations/summary")).isFalse();
        assertThat(Phase3ErrorPageFilter.isEmptyBodyPath("/api/operationsx")).isFalse();
        assertThat(Phase3ErrorPageFilter.isEmptyBodyPath("/api/messages")).isFalse();
    }

    /** ADR 0042: a filter failure on an operations route answers 500 with nothing written, not Spring's error page. */
    @Test
    void aFilterFailureOnAnOperationsRouteAnswersAnEmptyInternalError() throws Exception {
        MockHttpServletResponse response = errorDispatch("/api/operations/summary", 500);

        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(response.getContentType()).isNull();
    }

    @Test
    void aPhase3RouteKeepsItsProblemBodyAndOtherStatusesPassThrough() throws Exception {
        MockHttpServletResponse problem = errorDispatch("/api/messages", 500);
        assertThat(problem.getStatus()).isEqualTo(500);
        assertThat(problem.getContentAsString()).contains("INTERNAL_ERROR");

        // Not a 500: the filter leaves the dispatch to the rest of the chain and writes nothing.
        MockHttpServletResponse notFound = errorDispatch("/api/operations/summary", 404);
        assertThat(notFound.getStatus()).isEqualTo(200);
        assertThat(notFound.getContentAsByteArray()).isEmpty();
    }

    private static MockHttpServletResponse errorDispatch(String uri, int status) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/error");
        request.setDispatcherType(DispatcherType.ERROR);
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
        request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, uri);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new Phase3ErrorPageFilter(JsonMapper.builder().build()).doFilter(request, response, new MockFilterChain());
        return response;
    }
}
