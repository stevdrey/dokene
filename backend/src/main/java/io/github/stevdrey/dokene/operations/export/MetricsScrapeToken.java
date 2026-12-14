// ABOUTME: The bearer token of the metrics scrape (issue 547, ADR 0044): refuses a weak value at startup, keeps only
// ABOUTME: its digest and compares in constant time. Neither its messages nor toString show the value.
package io.github.stevdrey.dokene.operations.export;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class MetricsScrapeToken {
    static final int MIN_LENGTH = 32;
    private static final String SCHEME = "Bearer ";

    private final byte[] digest;

    /** @throws IllegalStateException when the token is missing, short or not printable ASCII without spaces */
    MetricsScrapeToken(String token) {
        if (token == null || token.length() < MIN_LENGTH || !token.chars().allMatch(c -> c > ' ' && c < 127)) {
            throw new IllegalStateException(MetricsExportEnvironment.TOKEN + " must be at least " + MIN_LENGTH
                    + " printable ASCII characters without spaces when the metrics export is enabled");
        }
        this.digest = sha256(token);
    }

    /** @param authorization the raw {@code Authorization} header, or null */
    boolean accepts(String authorization) {
        return authorization != null && authorization.regionMatches(true, 0, SCHEME, 0, SCHEME.length())
                && MessageDigest.isEqual(digest, sha256(authorization.substring(SCHEME.length())));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", impossible);
        }
    }
}
