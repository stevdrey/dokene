# Issue #531: private static helpers of services

`PrivateStaticServiceHelper` is an **advisory** PMD rule for the guidance in the
[backend skill](../../.agents/skills/backend-java-spring/SKILL.md): `static` is a design choice, and helpers of domain and
application services are instance methods by default. It uses the report of the
[issue #530 pilot](issue-530-pmd-cpd-pilot.md): same command, same exit codes, and findings never fail anything.

```bash
node scripts/java-quality.mjs --base origin/main
```

The rule is a Java class in `backend/src/pmdRules/`, a source set that only PMD loads; it is not in the application JAR.
XPath rules cannot tell which overload a call means.

## What is reported

A `private static` method, when all of this holds:

- Its class, not a record, enum or interface, is in a package with a `domain` or `application` segment, or is annotated with
  `@Service`. Entities in such a package, for example `Customer`, are included.
- It is used at least once, by a call or a method reference, apart from its own recursion.
- Every use is at a place where an instance of that class is available: an instance method, constructor, instance field or
  instance initializer, including lambdas, anonymous classes and inner classes there.

## What is not reported

- **Needed in a static context:** at least one use in a static method, static field or static initializer, in a static
  nested type or a record, or in a constructor up to and including the arguments of `this(...)` or `super(...)`.
- **Factories:** the method returns the class that declares it.
- **Unresolved uses:** PMD cannot tell which method a use of the same name means, or an argument or a
  supertype of the class is unknown. PMD may pick an overload in that case, which would be a guess.
- **A stated reason**, in a comment line directly above the method or in its Javadoc:

  ```java
  // Static because the fingerprint must not depend on the state of the service.
  private static String fingerprint(String value) {
  ```

  The line must start with `Static because` and hold a reason. The rule cannot judge the reason; a reviewer does. This is
  the only suppression: `@SuppressWarnings("PMD…")` and `// NOPMD` do not work for this rule, because they need no reason.

There is no automatic fix. Fix a finding by removing `static`, or state the reason, in code the change is about. Leave
older findings alone.

## Baseline

Measured on 2026-12-29 on the code of `2e05e84b`: **47 findings** in 26 files. None was changed. The two older
`UnusedPrivateMethod` findings of the pilot are still reported, and nothing else is.

To check them, `static` was removed from all 47 in a throwaway copy. The production code still compiled, so none of them is
needed in a static context. The next runs then reported 4 and 1 more, whose only callers had been static until then, and
the last run none; the code also compiled after those. Whether some of the 47 deserve a stated reason was not judged.

## Controls

The control sources are in `backend/config/quality-fixtures/main/`, and
`node --test scripts/tests/java-quality.test.mjs` checks them. The name of each helper says whether it must be reported
(`reported…`) or not (`kept…`).

| Control source | Covers |
| --- | --- |
| `application/StaticHelpers.java` | Each context above, overloads and overloaded method references of which only one is reported, mixed use, recursion (also through a local record), nested types, factories, reasons, an empty reason, and PMD's own suppressions |
| `application/UnresolvedHelpers.java`, `application/UnknownSupertype.java` | Unknown receiver, argument, supertype, functional interface and functional input; a resolved helper next to them is still reported |
| `application/ValueRecord.java`, `NotAService.java`, `AnnotatedService.java` | The scope of the rule |

A further test covers findings that are older than the change: they are left out when their file did not change, and marked
`changed file, line not changed` when it did.

## Limitations

- A helper whose only caller is itself a reported helper appears only once that caller is an instance method. Two static
  helpers that call each other are therefore never reported.
- A service outside `domain` and `application` that has another annotation, such as `@Component`, is not covered.
- A factory of another type, such as a DTO or an exception, needs a stated reason or becomes an instance method.
- Uses by reflection are not seen.
- Test code is not covered.
