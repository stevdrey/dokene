// ABOUTME: Authenticates a metrics scrape by its bearer token (issue 547, ADR 0044). The resulting identity has no
// ABOUTME: authority, no tenant and no session; without the right token the request stays anonymous and is refused.
package io.github.stevdrey.dokene.operations.export;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/** Not a bean: Spring Boot would register a filter bean on the application port too. */
final class MetricsScrapeAuthenticationFilter extends OncePerRequestFilter {
    private static final String PRINCIPAL = "metrics-scrape";

    private final MetricsScrapeToken token;

    MetricsScrapeAuthenticationFilter(MetricsScrapeToken token) {
        this.token = token;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!token.accepts(request.getHeader(HttpHeaders.AUTHORIZATION))) {
            chain.doFilter(request, response);
            return;
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(
                new PreAuthenticatedAuthenticationToken(PRINCIPAL, null, AuthorityUtils.NO_AUTHORITIES));
        SecurityContextHolder.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
