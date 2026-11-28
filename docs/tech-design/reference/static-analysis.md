# Static Analysis (ErrorProne + NullAway + JSpecify)

ErrorProne runs as a `javac` plugin and catches a broad class of bugs at compile time. NullAway, layered on top, checks nullness. Nullness annotations come from JSpecify (`org.jspecify.annotations`).

These checks are build gates: a finding fails the compile. They come from the parent POM, `com.soliscode:soliscode-parent:0.1.19` (its `error-prone` profile: ErrorProne 2.52.0, NullAway 0.14.3, in JSpecify mode since 0.1.19), which fixes them so that no `-D` switch or child property demotes them; market adds nothing to their configuration. `CLAUDE.md` ("Static-analysis gates") states the policy. This page is the how-to.

## Scope

- **Modules:** every module with main code, each with an empty `.errorprone` marker file at its root, on which the parent's `error-prone` profile activates (`ls */.errorprone`). T-0371 added `admin-ui`, `market-cluster`, `market-event-feed-core`, `market-event-feed`, `market-orchestrator`, `market-perf-tests` and `market-test-support`.
- **Packages:** NullAway treats `com.soliscode` and `org.soliscode` as annotated (`AnnotatedPackages`). Inside them, an unannotated reference type is non-null. Spring's nullness hints are not read (the parent has no `AcknowledgePositiveNullable`), so a Spring value that can be null is annotated `@Nullable` where market reads it.
- **Excluded:** generated sources (`target/generated-sources`: SBE, Artio codecs) and all test code: the parent configures only the main compile (`default-compile`). Tests pass `null` on purpose to provoke validation, set fields in `@BeforeEach`, and stub interfaces to return `null`.
- **Severity:** NullAway runs at ERROR, and every ErrorProne warning is an error (`failOnWarning`). There is no per-check list: each check ErrorProne enables by default gates the build. `InvalidBlockTag` is off (the parent's decision; the Javadoc gate checks block tags).

## Running it

```bash
mvn -pl market-session -am compile          # one module and what it depends on
mvn -pl market-session compile 2>&1 | grep -E '\[NullAway\]|\[[A-Z][A-Za-z]+\]'   # findings only
```

Findings appear inline in the compiler output, prefixed with the check name:

```
.../SortedLongKeyMap.java:[77,8] [NullAway] returning @Nullable expression from method with @NonNull return type
```

A warning is an error, and javac stops once it has one, so a build shows the findings of the first classes it checks, not every finding in the module: fix and compile again until it is clean.

## Acting on a NullAway finding

Fix the nullability contract. In production code, never suppress NullAway (`@SuppressWarnings("NullAway")`).

| Situation | Fix |
|-----------|-----|
| The value can be absent: a lazily set field, a "find or null" method, an optional builder field | Annotate it: `private volatile @Nullable Session session;`, `public @Nullable Order find(long id)` |
| The value is always set before use, but NullAway can't prove it | Give it a default at the declaration (`private String clOrdId = "";`). Don't mark a required value `@Nullable`. |
| A `@Nullable` reference that is known to be non-null at this point | Use `Objects.requireNonNull(ref)`: it tells NullAway and checks at run time |
| A JMH `@State` field set in `@Setup` | Copy the initializer to the declaration |
| JSpecify mode (0.1.19): an array that holds or is cleared to `null` (a scratch array, a slot table) | Annotate the element type: `private @Nullable Order[] slots = new @Nullable Order[16];` (`Order @Nullable []` is an array that may itself be `null`) |
| JSpecify mode: a generic type argument whose nullability differs (`ToIntFunction<@Nullable String>` passed where `ToIntFunction<String>` is expected) | Make the two agree, at the declaration that is too narrow |
| Chronicle's `DocumentContext.wire()`, `@Nullable` (non-null on a writing document and on a reading one that `isPresent()`) | `Objects.requireNonNull(dc.wire())` |

Placement: `@Nullable` goes immediately before the type, after the modifiers (`private volatile @Nullable SessionID id;`), not before them.

## Acting on other ErrorProne findings

Fix the code. A general ErrorProne check (not NullAway) may be suppressed only where the analyzer is wrong and the code is deliberate. Use `@SuppressWarnings("<CheckName>")` on the narrowest element, with a `//` comment that says why, placed above the element's `///` doc comment (a comment between the doc comment and the declaration detaches it). For example, `NonAtomicVolatileUpdate` is suppressed on the seq-lock writers, which have a single writer; `ReferenceEquality` on the comparisons of pooled RFQ processors and of Artio `Session` objects, which mean identity; `EnumOrdinal` where an enum's ordinal is its wire code.

Traps under the parent's gates:

| Finding | Fix |
|---------|-----|
| `FutureReturnValueIgnored` on a call whose future has nothing to report | Keep the future in a field when something can use it (cancel it on close), or suppress on the method with the reason. Not a local named `_` or `unused`: Checkstyle's `LocalVariableName` refuses `_`, and ErrorProne's `UnnamedVariable` then flags `unused`. |
| `NotJavadoc` on a `///` comment inside a method body, on a member of an anonymous class, or on a banner (`/// -----`) | Make it a `//` comment: only a declaration that Javadoc documents takes a `///` comment. |
| `ParameterName` on an argument comment (`/*name=*/ value`) | Write the callee's parameter name, checking which overload the call resolves to. |

## Adding a module

1. Create the marker: `touch market-<name>/.errorprone`.
2. Add `org.jspecify:jspecify` to the module's dependencies (the version is managed by the parent).
3. Put `@NullMarked` on each top-level package's `package-info.java`. This is for JSpecify conformance: `AnnotatedPackages` already covers the package.

A module joins at zero findings: the parent leaves no way to lower the severity.

## References

- ErrorProne: https://errorprone.info/
- NullAway: https://github.com/uber/NullAway
- JSpecify: https://jspecify.dev/
