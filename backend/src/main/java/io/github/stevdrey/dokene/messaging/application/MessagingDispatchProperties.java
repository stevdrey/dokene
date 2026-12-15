// ABOUTME: Send policy bounds for manual dispatch (issue 138, ADR 0023 §7, ADR 0024 §5): attempt cap, minimum
// ABOUTME: interval between messages to one customer and provider call deadline. Send rates are ADR 0041's.
package io.github.stevdrey.dokene.messaging.application;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code maxSendAttempts}: provider attempts per message before a transient failure becomes FAILED.
 * {@code minContactInterval}: no send while, within the interval, another message was sent to this customer or a
 * send attempt to this customer ended with an unknown outcome (ADR 0028 §3).
 * {@code sendTimeout}: the dispatch deadline on one provider call; past it the outcome is unknown.
 */
@ConfigurationProperties(prefix = "dokene.messaging")
public record MessagingDispatchProperties(Integer maxSendAttempts, Duration minContactInterval,
        Duration sendTimeout) {
    public static final int DEFAULT_MAX_SEND_ATTEMPTS = 3;
    public static final Duration DEFAULT_MIN_CONTACT_INTERVAL = Duration.ofHours(24);
    public static final Duration DEFAULT_SEND_TIMEOUT = Duration.ofSeconds(10);

    public MessagingDispatchProperties {
        maxSendAttempts = maxSendAttempts == null ? DEFAULT_MAX_SEND_ATTEMPTS : maxSendAttempts;
        minContactInterval = minContactInterval == null ? DEFAULT_MIN_CONTACT_INTERVAL : minContactInterval;
        sendTimeout = sendTimeout == null ? DEFAULT_SEND_TIMEOUT : sendTimeout;
        if (maxSendAttempts < 1) {
            throw new IllegalArgumentException("Maximum send attempts must be at least 1");
        }
        if (minContactInterval.isNegative()) {
            throw new IllegalArgumentException("Minimum contact interval cannot be negative");
        }
        if (sendTimeout.isZero() || sendTimeout.isNegative()) {
            throw new IllegalArgumentException("Send timeout must be positive");
        }
    }
}
