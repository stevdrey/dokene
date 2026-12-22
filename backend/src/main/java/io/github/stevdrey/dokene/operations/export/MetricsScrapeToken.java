// ABOUTME: The bearer token of the metrics scrape (issue 547, ADR 0044): refuses a weak value at startup, keeps only
// ABOUTME: its digest and compares in constant time. Neither its messages nor toString show the value.
package io.github.stevdrey.dokene.operations.export;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

final class MetricsScrapeToken {
    static final int MIN_LENGTH = 32;
    private static final String SCHEME = "Bearer ";
    /** The bearer token alphabet of RFC 6750. It has no brace, so no accepted value reads as an expression. */
    private static final Pattern ALPHABET = Pattern.compile("[A-Za-z0-9._~+/-]+=*");

    private final byte[] digest;

    /** @throws IllegalStateException when the token is missing, short or outside the bearer token alphabet */
    MetricsScrapeToken(String token) {
        if (token == null || token.length() < MIN_LENGTH || !ALPHABET.matcher(token).matches()) {
            throw new IllegalStateException(MetricsExportEnvironment.TOKEN + " must be at least " + MIN_LENGTH
                    + " letters, digits or -._~+/ (= only at the end) when the metrics export is enabled");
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
