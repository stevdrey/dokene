// ABOUTME: Answers a refused tenant selection on /api/operations/** with the status alone and no body (issue 502,
// ABOUTME: ADR 0042), so the route's errors are empty even when the tenant filter refuses before the controller.
package io.github.stevdrey.dokene.operations.api;

import io.github.stevdrey.dokene.tenant.security.TenantSelectionRejection;
import io.github.stevdrey.dokene.tenant.security.TenantSelectionRejectionResponder;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.stereotype.Component;

@Component
class OperationsTenantSelectionResponder implements TenantSelectionRejectionResponder {
    private static final RequestMatcher OWNED_ROUTES = PathPatternRequestMatcher.pathPattern("/api/operations/**");

    @Override
    public boolean handles(HttpServletRequest request) {
        return OWNED_ROUTES.matches(request);
    }

    /** Committing the response here keeps the container's error page, which has a JSON body, from being written. */
    @Override
    public void write(HttpServletResponse response, TenantSelectionRejection rejection) throws IOException {
        response.setStatus(rejection.status());
        response.setContentLength(0);
        response.flushBuffer();
    }
}
