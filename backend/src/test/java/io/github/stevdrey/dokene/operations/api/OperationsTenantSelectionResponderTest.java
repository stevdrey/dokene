// ABOUTME: Proves a refused tenant selection on an operations route is answered with the status alone and committed
// ABOUTME: at once (spec 0025 AC-6), so the container's error page, which has a JSON body, can never be written.
package io.github.stevdrey.dokene.operations.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.stevdrey.dokene.tenant.security.TenantSelectionRejection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class OperationsTenantSelectionResponderTest {
    private final OperationsTenantSelectionResponder responder = new OperationsTenantSelectionResponder();

    @Test
    void claimsOnlyOperationsRoutes() {
        assertThat(responder.handles(new MockHttpServletRequest("GET", "/api/operations/summary"))).isTrue();
        assertThat(responder.handles(new MockHttpServletRequest("GET", "/api/operationsx"))).isFalse();
        assertThat(responder.handles(new MockHttpServletRequest("GET", "/api/templates"))).isFalse();
        assertThat(responder.handles(new MockHttpServletRequest("GET", "/api/follow-up-work/recovery"))).isFalse();
    }

    @ParameterizedTest
    @EnumSource(TenantSelectionRejection.class)
    void writesTheStatusWithNoBodyAndCommitsTheResponse(TenantSelectionRejection rejection) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        responder.write(response, rejection);

        assertThat(response.getStatus()).isEqualTo(rejection.status());
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(response.getContentType()).isNull();
        // Not sendError: that would hand the answer to the error page.
        assertThat(response.getErrorMessage()).isNull();
        assertThat(response.isCommitted()).isTrue();
    }
}
