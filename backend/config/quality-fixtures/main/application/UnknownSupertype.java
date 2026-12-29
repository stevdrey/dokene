package fixtures.application;

/** {@code missing.Base} does not exist, and may declare a method that fits the call better. */
class UnknownSupertype extends missing.Base {

    String call() {
        return keptForUnknownSupertype(1);
    }

    private static String keptForUnknownSupertype(Object value) {
        return "object " + value;
    }
}
