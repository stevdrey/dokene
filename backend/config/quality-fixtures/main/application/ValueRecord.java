package fixtures.application;

/** A value, not a service: its private static helpers are not reported. */
record ValueRecord(String value) {

    ValueRecord {
        keptInRecord(value);
    }

    private static void keptInRecord(String value) {
        value.strip();
    }
}
