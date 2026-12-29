// ABOUTME: Binds dokene.operations (issue 502, ADR 0042) with its defaults and validates it at startup: a value
// ABOUTME: outside its bounds stops the application. Rules that need other settings are in OperationsSettingsValidator.
package io.github.stevdrey.dokene.operations.application;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Read once at startup, so a change needs a restart of every instance. */
@ConfigurationProperties(prefix = "dokene.operations")
public record OperationsProperties(Summary summary, Duration lastRunStaleAfter, Metrics metrics) {
    public static final Duration DEFAULT_LAST_RUN_STALE_AFTER = Duration.ofMinutes(5);
    public static final Duration MAX_LAST_RUN_STALE_AFTER = Duration.ofHours(24);

    public OperationsProperties {
        summary = summary == null ? new Summary(null, null, null, null) : summary;
        lastRunStaleAfter = lastRunStaleAfter == null ? DEFAULT_LAST_RUN_STALE_AFTER : lastRunStaleAfter;
        metrics = metrics == null ? new Metrics(null, null, null) : metrics;
        if (lastRunStaleAfter.isNegative() || lastRunStaleAfter.isZero()
                || lastRunStaleAfter.compareTo(MAX_LAST_RUN_STALE_AFTER) > 0) {
            throw new IllegalArgumentException(
                    "dokene.operations.last-run-stale-after must be positive and at most 24h");
        }
    }

    public record Summary(Integer countCap, Duration readTimeout, Integer actorCallsPerMinute,
            Integer tenantCallsPerMinute) {
        public static final int DEFAULT_COUNT_CAP = 1000;
        public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(2);
        public static final int DEFAULT_ACTOR_CALLS_PER_MINUTE = 30;
        public static final int DEFAULT_TENANT_CALLS_PER_MINUTE = 600;

        public Summary {
            countCap = countCap == null ? DEFAULT_COUNT_CAP : countCap;
            readTimeout = readTimeout == null ? DEFAULT_READ_TIMEOUT : readTimeout;
            actorCallsPerMinute = actorCallsPerMinute == null ? DEFAULT_ACTOR_CALLS_PER_MINUTE : actorCallsPerMinute;
            tenantCallsPerMinute = tenantCallsPerMinute == null ? DEFAULT_TENANT_CALLS_PER_MINUTE
                    : tenantCallsPerMinute;
            requireBetween(countCap, 1, 10_000, "dokene.operations.summary.count-cap");
            if (readTimeout.compareTo(Duration.ofMillis(100)) < 0
                    || readTimeout.compareTo(Duration.ofSeconds(10)) > 0) {
                throw new IllegalArgumentException(
                        "dokene.operations.summary.read-timeout must be between 100ms and 10s");
            }
            requireBetween(actorCallsPerMinute, 1, 600, "dokene.operations.summary.actor-calls-per-minute");
            if (tenantCallsPerMinute < actorCallsPerMinute) {
                throw new IllegalArgumentException("dokene.operations.summary.tenant-calls-per-minute must be at "
                        + "least dokene.operations.summary.actor-calls-per-minute");
            }
        }
    }

    /**
     * The platform gauges (issue 503): how often they may read their source, and the ceiling of each total.
     *
     * @param oldestDueAgeLimit the age of the oldest due work item above which the alert rules fire (issue 547); it
     *        is only published as a gauge and changes nothing in the application
     */
    public record Metrics(Duration refresh, Integer countCap, Duration oldestDueAgeLimit) {
        public static final Duration DEFAULT_REFRESH = Duration.ofSeconds(60);
        public static final int DEFAULT_COUNT_CAP = 100_000;
        public static final Duration DEFAULT_OLDEST_DUE_AGE_LIMIT = Duration.ofHours(1);

        public Metrics {
            refresh = refresh == null ? DEFAULT_REFRESH : refresh;
            countCap = countCap == null ? DEFAULT_COUNT_CAP : countCap;
            oldestDueAgeLimit = oldestDueAgeLimit == null ? DEFAULT_OLDEST_DUE_AGE_LIMIT : oldestDueAgeLimit;
            if (refresh.compareTo(Duration.ofSeconds(10)) < 0 || refresh.compareTo(Duration.ofMinutes(10)) > 0) {
                throw new IllegalArgumentException("dokene.operations.metrics.refresh must be between 10s and 10m");
            }
            requireBetween(countCap, 1, 100_000, "dokene.operations.metrics.count-cap");
            if (oldestDueAgeLimit.compareTo(Duration.ofMinutes(1)) < 0
                    || oldestDueAgeLimit.compareTo(Duration.ofDays(7)) > 0) {
                throw new IllegalArgumentException(
                        "dokene.operations.metrics.oldest-due-age-limit must be between 1m and 7d");
            }
        }
    }

    private static void requireBetween(int value, int low, int high, String name) {
        if (value < low || value > high) {
            throw new IllegalArgumentException(name + " must be between " + low + " and " + high);
        }
    }
}
