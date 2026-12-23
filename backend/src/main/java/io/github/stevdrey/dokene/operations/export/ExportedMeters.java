// ABOUTME: The closed list of meters that may leave the process (issue 547, ADR 0044), with every tag key and value
// ABOUTME: each may carry. Anything else, a new meter or an unknown tag value included, is not registered for export.
package io.github.stevdrey.dokene.operations.export;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.config.MeterFilterReply;
import java.util.Map;
import java.util.Set;

/**
 * Applied to the Prometheus registry only. The JVM, HTTP, datasource, AI, audit, admission and webhook meters are
 * left out on purpose: exporting one needs an entry here, and so a review of its tags.
 */
final class ExportedMeters implements MeterFilter {
    private static final Set<String> BACKLOG_STATES =
            Set.of("PENDING", "DUE", "CLAIMED", "EXPIRED_CLAIM", "RETRY_DUE", "EXHAUSTED");
    private static final Set<String> PROVIDERS = Set.of("META_WHATSAPP");
    private static final Set<String> HEALTH_STATES = Set.of("HEALTHY", "DEGRADED", "UNAVAILABLE", "UNKNOWN");

    static final Map<String, Map<String, Set<String>>> ALLOWED = Map.ofEntries(
            Map.entry("dokene.followup.backlog.items", Map.of("state", BACKLOG_STATES)),
            Map.entry("dokene.followup.backlog.capped", Map.of("state", BACKLOG_STATES)),
            Map.entry("dokene.followup.backlog.oldest.due.age", Map.of()),
            Map.entry("dokene.followup.scheduler.active", Map.of("stage", Set.of("GENERATION", "PROCESSING"))),
            Map.entry("dokene.followup.scheduler.last.ran.age", Map.of()),
            Map.entry("dokene.followup.scheduler.run.expected", Map.of()),
            Map.entry("dokene.followup.scheduler.ticks", Map.of("outcome",
                    Set.of("RAN", "DISABLED", "STOPPED", "OVERLAPPING", "TENANTS_UNAVAILABLE", "FAILED"))),
            Map.entry("dokene.followup.scheduler.ticks.cut.short", Map.of()),
            Map.entry("dokene.followup.scheduler.tick.items", Map.of("kind",
                    Set.of("CANDIDATES_RECORDED", "ENQUEUED", "CLAIMED", "COMPLETED", "FAILURES"))),
            Map.entry("dokene.followup.scheduler.tick.tenants", Map.of("result",
                    Set.of("VISITED", "DEFERRED", "NOT_ADMITTED"))),
            Map.entry("dokene.operations.alert.threshold", Map.of("signal",
                    Set.of("LAST_RAN_AGE", "OLDEST_DUE_AGE"))),
            Map.entry("dokene.operations.metrics.read.failures", Map.of("source", Set.of("BACKLOG", "RUN"))),
            Map.entry("dokene.operations.run.record.failures", Map.of()),
            Map.entry("dokene.operations.summary.sections", Map.of(
                    "section", Set.of("BACKLOG", "LAST_RUN", "PROVIDER_HEALTH"),
                    "availability", Set.of("AVAILABLE", "UNAVAILABLE"))),
            Map.entry("dokene.operations.summary.refusals", Map.of()),
            Map.entry("dokene.messaging.provider.health.state", Map.of(
                    "provider", PROVIDERS, "state", HEALTH_STATES)),
            Map.entry("dokene.messaging.provider.health.signals", Map.of(
                    "provider", PROVIDERS, "kind", Set.of("SUCCESS", "THROTTLED", "OUTAGE"))),
            Map.entry("dokene.messaging.provider.health.transitions", Map.of(
                    "provider", PROVIDERS, "from", HEALTH_STATES, "to", HEALTH_STATES)),
            Map.entry("dokene.messaging.provider.health.store.failures", Map.of(
                    "provider", PROVIDERS, "operation", Set.of("READ", "RECORD", "LEASE", "RESULT"))),
            Map.entry("dokene.messaging.provider.health.decisions", Map.of(
                    "provider", PROVIDERS, "mode", Set.of("enforce", "observe"),
                    "decision", Set.of("ALLOW", "REFUSE", "PROBE"))),
            Map.entry("dokene.messaging.provider.health.refusals", Map.of(
                    "provider", PROVIDERS, "reason", Set.of("COOL_DOWN", "PROBE_IN_FLIGHT", "PROBE_FAILED",
                            "NO_CREDENTIAL", "REPROBE", "STORE_UNAVAILABLE"))),
            Map.entry("dokene.messaging.provider.health.probes", Map.of(
                    "provider", PROVIDERS, "result", Set.of("PASSED", "PASSED_THROTTLED", "FAILED", "NO_RESULT"))));

    @Override
    public MeterFilterReply accept(Meter.Id id) {
        Map<String, Set<String>> tags = ALLOWED.get(id.getName());
        boolean closed = tags != null && id.getTags().size() == tags.size() && id.getTags().stream()
                .allMatch(tag -> tags.getOrDefault(tag.getKey(), Set.of()).contains(tag.getValue()));
        return closed ? MeterFilterReply.NEUTRAL : MeterFilterReply.DENY;
    }
}
