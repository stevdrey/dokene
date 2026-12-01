// ABOUTME: Counters of the operations read model (issue 502, ADR 0042): failed run row writes, summary sections by
// ABOUTME: availability and refused summary calls. Tags come from closed sets only; no tenant or identity value.
package io.github.stevdrey.dokene.operations.application;

import io.micrometer.core.instrument.MeterRegistry;

public class OperationsTelemetry {
    static final String RUN_RECORD_FAILURES = "dokene.operations.run.record.failures";
    static final String SUMMARY_SECTIONS = "dokene.operations.summary.sections";
    static final String SUMMARY_REFUSALS = "dokene.operations.summary.refusals";

    /** The three sections of the tenant summary. */
    public enum Section {
        BACKLOG,
        LAST_RUN,
        PROVIDER_HEALTH
    }

    private final MeterRegistry registry;

    /** {@code registry} may be null: nothing is counted then. */
    public OperationsTelemetry(MeterRegistry registry) {
        this.registry = registry;
    }

    void runRecordFailed() {
        if (registry != null) {
            registry.counter(RUN_RECORD_FAILURES).increment();
        }
    }

    void sectionRead(Section section, boolean available) {
        if (registry != null) {
            registry.counter(SUMMARY_SECTIONS, "section", section.name(), "availability",
                    available ? "AVAILABLE" : "UNAVAILABLE").increment();
        }
    }

    void summaryRefused() {
        if (registry != null) {
            registry.counter(SUMMARY_REFUSALS).increment();
        }
    }
}
