// ABOUTME: Audit observation I5 (epic 305): the tenant matcher exempts /api/account, /api/profile and /api/me, so a
// ABOUTME: production controller mapped there would silently skip tenant enforcement; this test fails the build first.
package io.github.stevdrey.dokene.tenant.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The global prefixes in {@link TenantScopedRequestMatcher} that no shipped controller uses. Adding a production
 * route under one of them must come with removing the prefix from the matcher, or with an explicit decision that the
 * route is global, recorded where this list is changed.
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
    void noProductionControllerMapsARouteUnderAnExemptPrefix() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> offending = new ArrayList<>();
        int scannedPaths = 0;
        for (BeanDefinition definition : scanner.findCandidateComponents("io.github.stevdrey.dokene")) {
            Class<?> controller = ClassUtils.forName(definition.getBeanClassName(), getClass().getClassLoader());
            if (!isProductionClass(controller)) {
                continue;
            }
            List<String> bases = paths(AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping.class));
            for (Method method : controller.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                for (String base : bases) {
                    for (String path : paths(mapping)) {
                        String full = join(base, path);
                        scannedPaths++;
                        if (isUnderUnusedExemptPrefix(full)) {
                            offending.add(controller.getName() + "#" + method.getName() + " -> " + full);
                        }
                    }
                }
            }
        }
        assertThat(scannedPaths).as("scanned controller paths").isGreaterThanOrEqualTo(19);
        assertThat(offending)
                .as("routes under a prefix TenantScopedRequestMatcher exempts from tenant scope (remove the prefix "
                        + "from the matcher, or justify the route as global and update this test)")
                .isEmpty();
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

    private static boolean isUnderUnusedExemptPrefix(String path) {
        String normalized = path.startsWith("/") ? path : "/" + path;
        return UNUSED_EXEMPT_PREFIXES.stream()
                .anyMatch(prefix -> normalized.equals(prefix) || normalized.startsWith(prefix + "/"));
    }

    /** Test sources define throwaway {@code @RestController}s that are not part of the shipped API. */
    private static boolean isProductionClass(Class<?> type) {
        String location = type.getProtectionDomain().getCodeSource().getLocation().getPath();
        return !location.contains("/test");
    }
}
