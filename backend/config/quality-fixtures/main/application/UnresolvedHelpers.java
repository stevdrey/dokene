package fixtures.application;

import java.util.function.Function;
import missing.Unknown;

/** Uses that PMD cannot resolve, because {@code missing.Unknown} does not exist. Only the last helper is reported. */
class UnresolvedHelpers {

    String calls(Unknown unknown) {
        Function<Unknown, String> function = UnresolvedHelpers::keptForUnknownInput;
        return keptForUnknownArgument(unknown.value()) + keptForGuessedOverload(unknown.value())
                + keptForUnknownReceiver(1) + unknown.keptForUnknownReceiver(1)
                + unknown.accept(UnresolvedHelpers::keptForUnknownReference) + reportedNextToUnknown(1);
    }

    private static String keptForUnknownArgument(int value) {
        return "number " + value;
    }

    private static String keptForUnknownArgument(String value) {
        return value;
    }

    /** PMD picks the more specific overload for an unknown argument, which is a guess. */
    private static String keptForGuessedOverload(Object value) {
        return "object " + value;
    }

    private static String keptForGuessedOverload(String value) {
        return value;
    }

    private static String keptForUnknownReference(int value) {
        return "number " + value;
    }

    private static String keptForUnknownInput(Object value) {
        return "object " + value;
    }

    private static String keptForUnknownInput(String value) {
        return value;
    }

    private static String keptForUnknownReceiver(int value) {
        return "number " + value;
    }

    private static String reportedNextToUnknown(int value) {
        return "number " + value;
    }
}
