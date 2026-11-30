// ABOUTME: Runs every ConfiguredRedirectOriginIntegrationTest case under the "framework" forwarded header strategy
// ABOUTME: (spec 0019 AC-1, AC-2, AC-6, issue 318), where Spring believes X-Forwarded-* for the request itself.
package io.github.stevdrey.dokene.identity.security;

import org.springframework.boot.web.server.autoconfigure.ForwardedHeaderStrategy;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "server.request.header.forwarded.strategy=framework")
class ConfiguredRedirectOriginFrameworkIntegrationTest extends ConfiguredRedirectOriginIntegrationTest {

    @Override
    ForwardedHeaderStrategy strategy() {
        return ForwardedHeaderStrategy.FRAMEWORK;
    }

    /**
     * Spring Boot 4.2 turns on relative redirects (server.tomcat.servlet.use-relative-redirects), and the forwarded
     * header filter then sends them as 303 See Other; a browser follows it with a GET, as it does a 302.
     */
    @Override
    int redirectStatus() {
        return 303;
    }
}
