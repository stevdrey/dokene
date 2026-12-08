// ABOUTME: Audit observation I5 (epic 305): the tenant matcher exempts /api/account, /api/profile and /api/me, so a
// ABOUTME: production controller whose mapping can resolve there would skip tenant enforcement; this fails the build.
package io.github.stevdrey.dokene.tenant.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The global prefixes in {@link TenantScopedRequestMatcher} that no shipped controller uses. Adding a production
 * route that can resolve under one of them must come with removing the prefix from the matcher, or with an explicit
 * decision that the route is global, recorded where this list is changed.
 *
 * <p>The check is conservative: a mapping segment that holds a path variable, a wildcard or a property placeholder
 * counts as matching any segment, so a pattern that may overlap an exempt prefix fails even if no request would ever
 * reach it there.</p>
 */
class TenantScopeExemptPrefixCoverageTest {
    private static final List<String> UNUSED_EXEMPT_PREFIXES = List.of("/api/account", "/api/profile", "/api/me");

    @Test
    void theListedPrefixesAreStillExemptFromTenantScope() {
        TenantScopedRequestMatcher matcher = new TenantScopedRequestMatcher();
        for (String prefix : UNUSED_EXEMPT_PREFIXES) {
            assertThat(matcher.matches(new MockHttpServletRequest("GET", prefix + "/probe")))
                    .as("%s is exempt from tenant scope; if it no longer is, drop it from this test", prefix)
                    .isFalse();
        }
        assertThat(matcher.matches(new MockHttpServletRequest("GET", "/api/memberships")))
                .as("a tenant route is still tenant scoped")
                .isTrue();
    }

    @Test
    void noProductionControllerMapsARouteThatMayResolveUnderAnExemptPrefix() throws Exception {
        URL testRoot = codeSource(TenantScopeExemptPrefixCoverageTest.class);
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> offending = new ArrayList<>();
        int scannedPaths = 0;
        for (BeanDefinition definition : scanner.findCandidateComponents("io.github.stevdrey.dokene")) {
            Class<?> controller = ClassUtils.forName(definition.getBeanClassName(), getClass().getClassLoader());
            if (!isProductionLocation(codeSource(controller), testRoot)) {
                continue;
            }
            for (String route : routes(controller)) {
                scannedPaths++;
                if (mayResolveUnderExemptPrefix(route)) {
                    offending.add(controller.getName() + " -> " + route);
                }
            }
        }
        assertThat(scannedPaths).as("scanned controller paths").isGreaterThanOrEqualTo(19);
        assertThat(offending)
                .as("routes that may resolve under a prefix TenantScopedRequestMatcher exempts from tenant scope "
                        + "(remove the prefix from the matcher, or justify the route as global and update this test)")
                .isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/account/settings", "/api/profile/settings", "/api/me/settings",
            "/api/account", "/api/profile", "/api/me", "/api/me/",
            "/api/{scope}/summary", "/api/{scope}", "/api/{scope:[a-z]+}/summary", "/api/m{suffix}/x", "/api/*/x",
            "/api/m?/x", "/api/**", "/**", "/{*path}", "/api/{*rest}", "/{area}/{scope}/x", "${dokene.api-base}/x",
            "api/me/settings"})
    void flagsMappingsThatMayResolveUnderAnExemptPrefix(String pattern) {
        assertThat(mayResolveUnderExemptPrefix(pattern)).as(pattern).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/accounting/summary", "/api/profiles", "/api/media/x", "/api/memberships", "/api/memberships/{id}",
            "/api", "/", "", "/webhooks/{provider}", "/api/tenants/{tenantId}/me"})
    void allowsMappingsThatCannotResolveUnderAnExemptPrefix(String pattern) {
        assertThat(mayResolveUnderExemptPrefix(pattern)).as(pattern).isFalse();
    }

    @Test
    void combinesClassAndInheritedMethodMappingsLikeSpringMvc() {
        List<String> parameterized = routes(ParameterizedScopeFixture.class);
        assertThat(parameterized).containsExactly("/api/{scope}/summary");
        assertThat(mayResolveUnderExemptPrefix(parameterized.getFirst())).isTrue();
        List<String> lookalike = routes(LookalikeFixture.class);
        assertThat(lookalike).containsExactly("/api/accounting/summary");
        assertThat(mayResolveUnderExemptPrefix(lookalike.getFirst())).isFalse();
    }

    @Test
    void tellsProductionFromTestOutputByRootNotByDirectoryName() throws Exception {
        URL testRoot = URI.create("file:/home/dev/test-checkout/backend/build/classes/java/test/").toURL();
        assertThat(isProductionLocation(
                URI.create("file:/home/dev/test-checkout/backend/build/classes/java/main/").toURL(), testRoot))
                .as("production output under a parent whose name starts with 'test'")
                .isTrue();
        assertThat(isProductionLocation(
                URI.create("file:/home/dev/test-checkout/backend/build/classes/java/test/./").toURL(), testRoot))
                .as("the test output root itself")
                .isFalse();
    }

    /** Every full path a controller maps, class-level and method-level paths joined as Spring MVC joins them. */
    static List<String> routes(Class<?> controller) {
        List<String> bases = paths(AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class));
        List<String> routes = new ArrayList<>();
        Method[] methods = ReflectionUtils.getUniqueDeclaredMethods(controller, ReflectionUtils.USER_DECLARED_METHODS);
        for (Method method : methods) {
            RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
            if (mapping == null) {
                continue;
            }
            for (String base : bases) {
                for (String path : paths(mapping)) {
                    routes.add(join(base, path));
                }
            }
        }
        return routes;
    }

    /**
     * True when the pattern may match a request path equal to or below an exempt prefix. A segment with a variable,
     * wildcard or placeholder matches any segment; {@code **}, a capture-the-rest variable or a placeholder (which may
     * expand to several segments) matches every remaining segment.
     */
    static boolean mayResolveUnderExemptPrefix(String pattern) {
        List<String> segments = segments(pattern);
        for (String prefix : UNUSED_EXEMPT_PREFIXES) {
            if (mayCover(segments, segments(prefix))) {
                return true;
            }
        }
        return false;
    }

    private static boolean mayCover(List<String> pattern, List<String> prefix) {
        for (int index = 0; index < prefix.size(); index++) {
            if (index >= pattern.size()) {
                return false;
            }
            String segment = pattern.get(index);
            if (matchesRest(segment)) {
                return true;
            }
            if (!isVariable(segment) && !segment.equals(prefix.get(index))) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesRest(String segment) {
        return segment.contains("**") || segment.startsWith("{*") || segment.contains("${");
    }

    private static boolean isVariable(String segment) {
        return segment.contains("{") || segment.contains("*") || segment.contains("?");
    }

    private static List<String> segments(String path) {
        return Arrays.stream(path.split("/")).filter(segment -> !segment.isEmpty()).toList();
    }

    /** An absent or empty mapping contributes the empty path, so a method-only mapping still joins to its own path. */
    private static List<String> paths(RequestMapping mapping) {
        if (mapping == null || mapping.path().length == 0) {
            return List.of("");
        }
        return List.of(mapping.path());
    }

    private static String join(String base, String path) {
        if (base.isEmpty()) {
            return path;
        }
        if (path.isEmpty()) {
            return base;
        }
        return base.replaceAll("/+$", "") + "/" + path.replaceAll("^/+", "");
    }

    /** Test sources define throwaway {@code @RestController}s; they share this test's output root. */
    static boolean isProductionLocation(URL candidate, URL testRoot) throws URISyntaxException {
        return !normalize(candidate).equals(normalize(testRoot));
    }

    private static Path normalize(URL location) throws URISyntaxException {
        return Path.of(location.toURI()).toAbsolutePath().normalize();
    }

    private static URL codeSource(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation();
    }

    /** Fixtures carry mappings but no stereotype, so neither component scanning nor Spring MVC registers them. */
    @RequestMapping("/api/{scope}")
    interface ScopedApi {
    }

    abstract static class SummaryEndpoint {
        @GetMapping("/summary")
        String summary() {
            return "";
        }
    }

    static final class ParameterizedScopeFixture extends SummaryEndpoint implements ScopedApi {
    }

    @RequestMapping("/api/accounting")
    static final class LookalikeFixture extends SummaryEndpoint {
    }
}
