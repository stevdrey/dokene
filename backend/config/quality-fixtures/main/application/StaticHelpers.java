package fixtures.application;

import java.util.List;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Private static helpers of a service. PrivateStaticServiceHelper reports exactly those named {@code reported...}. */
class StaticHelpers {

    private static final String PREFIX = keptForStaticField("a");
    private static final String SUFFIX;

    static {
        SUFFIX = keptForStaticInitializer("b");
    }

    private final String field = reportedFromInstanceField("c");
    private final String name;

    {
        reportedFromInstanceInitializer();
    }

    StaticHelpers(String name) {
        this(keptForConstructorCall(name), 1);
    }

    StaticHelpers(String name, int count) {
        String checked = keptBeforeConstruction(name);
        super();
        this.name = reportedFromConstructor(checked);
    }

    String calls(List<String> values) {
        UnaryOperator<String> reference = StaticHelpers::reportedByReference;
        Supplier<String> lambda = () -> reportedFromLambda(name);
        Runnable anonymous = new Runnable() {
            @Override
            public void run() {
                reportedFromAnonymousClass();
            }
        };
        anonymous.run();
        return reportedFromMethod(name) + StaticHelpers.reportedWhenQualified(name) + reportedRecursion(3)
                + reportedRecursionInAnonymousClass(3)
                + reference.apply(name) + lambda.get() + keptForMixedUse(name) + PREFIX + SUFFIX + field
                + values.stream().map(StaticHelpers::keptForMixedReference).toList();
    }

    static String staticEntry(List<String> values) {
        UnaryOperator<String> lambda = value -> keptForLambdaInStaticMethod(value);
        return keptForStaticMethod(lambda.apply("d")) + keptForMixedUse("e")
                + values.stream().map(StaticHelpers::keptForMixedReference).toList();
    }

    // Two overloads that differ in where they are used: only the one for instances is reported.
    String overloads() {
        return reportedOverload(1) + keptFactory().name + keptWithReason(name) + keptWithJavadocReason(name);
    }

    static String overloadsInStaticContext() {
        return reportedOverload("text");
    }

    // The same through method references, which only the functional type tells apart.
    List<String> overloadedReferences(List<Integer> numbers) {
        return numbers.stream().map(StaticHelpers::reportedOverloadedReference).toList();
    }

    static List<String> overloadedReferencesInStaticContext(List<Boolean> flags) {
        return flags.stream().map(StaticHelpers::reportedOverloadedReference).toList();
    }

    String localTypes() {
        record Local(String value) {
            String call() {
                return keptForLocalRecord(value);
            }
        }
        return new Local(name).call() + keptForRecursionInLocalRecord(3);
    }

    String weakReasons() {
        return reportedWithEmptyReason(name) + reportedDespiteSuppression(name) + reportedDespiteNoPmd(name)
                + reportedAfterTrailingComment(name);
    }

    private static String keptForStaticField(String value) {
        return value;
    }

    private static String keptForStaticInitializer(String value) {
        return value;
    }

    private static String reportedFromInstanceField(String value) {
        return value;
    }

    private static void reportedFromInstanceInitializer() {
    }

    private static String keptForConstructorCall(String value) {
        return value;
    }

    private static String keptBeforeConstruction(String value) {
        return value;
    }

    private static String reportedFromConstructor(String value) {
        return value;
    }

    private static String reportedByReference(String value) {
        return value;
    }

    private static String reportedFromLambda(String value) {
        return value;
    }

    private static void reportedFromAnonymousClass() {
    }

    private static String reportedFromMethod(String value) {
        return keptForStaticHelper(value);
    }

    /** Its caller is still static. It is reported once that caller is an instance method. */
    private static String keptForStaticHelper(String value) {
        return value;
    }

    private static String reportedWhenQualified(String value) {
        return value;
    }

    private static int reportedRecursion(int depth) {
        return depth == 0 ? 0 : reportedRecursion(depth - 1);
    }

    private static int reportedRecursionInAnonymousClass(int depth) {
        return new IntUnaryOperator() {
            @Override
            public int applyAsInt(int value) {
                return value == 0 ? 0 : reportedRecursionInAnonymousClass(value - 1);
            }
        }.applyAsInt(depth);
    }

    private static int keptForRecursionInLocalRecord(int depth) {
        record Step(int value) {
            int next() {
                return value == 0 ? 0 : keptForRecursionInLocalRecord(value - 1);
            }
        }
        return new Step(depth).next();
    }

    private static String keptForMixedUse(String value) {
        return value;
    }

    private static String keptForMixedReference(String value) {
        return value;
    }

    private static String keptForLambdaInStaticMethod(String value) {
        return value;
    }

    private static String keptForStaticMethod(String value) {
        return value;
    }

    private static String reportedOverload(int value) {
        return "number " + value;
    }

    private static String reportedOverload(String value) {
        return value;
    }

    private static String reportedOverloadedReference(Integer value) {
        return "number " + value;
    }

    private static String reportedOverloadedReference(Boolean value) {
        return "flag " + value;
    }

    private static StaticHelpers keptFactory() {
        return new StaticHelpers("f");
    }

    // Static because the result must not depend on the state of the service.
    private static String keptWithReason(String value) {
        return value;
    }

    /**
     * Returns the value.
     *
     * <p>Not at the start of the comment:
     * Static because the result must not depend on the state of the service.
     */
    private static String keptWithJavadocReason(String value) {
        return value;
    }

    // Static because ...
    private static String reportedWithEmptyReason(String value) {
        return value;
    }

    @SuppressWarnings("PMD.PrivateStaticServiceHelper")
    private static String reportedDespiteSuppression(String value) {
        return value;
    }

    private static String reportedDespiteNoPmd(String value) { // NOPMD
        return value;
    }

    private static final int LIMIT = 5; // Static because it is a constant, which says nothing about the next member.
    private static String reportedAfterTrailingComment(String value) {
        return value + LIMIT;
    }

    String usesNested() {
        return Nested.keptForOuterClass(name);
    }

    static class Nested {

        private static String keptForOuterClass(String value) {
            return value;
        }

        String call() {
            return keptForNestedStaticClass("g");
        }
    }

    record NestedRecord(String value) {

        String call() {
            return keptForNestedRecord(value);
        }
    }

    class Inner {

        String call() {
            return reportedFromInnerClass(name);
        }
    }

    private static String keptForNestedStaticClass(String value) {
        return value;
    }

    private static String keptForLocalRecord(String value) {
        return value;
    }

    private static String keptForNestedRecord(String value) {
        return value;
    }

    private static String reportedFromInnerClass(String value) {
        return value;
    }
}
