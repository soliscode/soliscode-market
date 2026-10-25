# Static Analysis (ErrorProne + NullAway + JSpecify)

ErrorProne runs as a `javac` plugin and catches a broad class of bugs at compile time. NullAway, layered on top, checks nullness. Nullness annotations come from JSpecify (`org.jspecify.annotations`).

These checks are build gates: a finding fails the compile. `CLAUDE.md` ("Static-Analysis Gates") states the policy, including the flags that are never used to get round them. This page is the how-to.

## Scope

- **Modules:** every module with a `.errorprone` marker file at its root. The parent POM's `error-prone` profile activates on that file. Today these are `market-api`, `-transport`, `-sequencer`, `-session`, `-matching`, `-rfq`, `-marketdata`, `-audit`, `-eod`, `-refdata`, `-admin` and `-app` (`ls */.errorprone`).
- **Packages:** NullAway treats `com.soliscode.market.*` as annotated (`AnnotatedPackages`). Inside it, an unannotated reference type is non-null.
- **Excluded:** generated sources (SBE codecs) and all test code (`src/test`). Tests pass `null` on purpose to provoke validation, set fields in `@BeforeEach`, and stub interfaces to return `null`.
- **Severity:** NullAway and the checks listed in the root POM's `errorprone.opts.checks` are errors. That list only grows: a check is promoted once every finding for it is fixed. Removing one is a regression.

## Running it

```bash
mvn -pl market-session -am compile          # one module and what it depends on
mvn -pl market-session compile 2>&1 | grep -E '\[NullAway\]|\[[A-Z][A-Za-z]+\]'   # findings only
```

Findings appear inline in the compiler output, prefixed with the check name:

```
.../SortedLongKeyMap.java:[77,8] [NullAway] returning @Nullable expression from method with @NonNull return type
```

## Acting on a NullAway finding

Fix the nullability contract. In production code, never suppress NullAway (`@SuppressWarnings("NullAway")`).

| Situation | Fix |
|-----------|-----|
| The value can be absent: a lazily set field, a "find or null" method, an optional builder field | Annotate it: `private volatile @Nullable Session session;`, `public @Nullable Order find(long id)` |
| The value is always set before use, but NullAway can't prove it | Give it a default at the declaration (`private String clOrdId = "";`). Don't mark a required value `@Nullable`. |
| A `@Nullable` reference that is known to be non-null at this point | Use `Objects.requireNonNull(ref)`: it tells NullAway and checks at run time |
| A JMH `@State` field set in `@Setup` | Copy the initializer to the declaration |

Placement: `@Nullable` goes immediately before the type, after the modifiers (`private volatile @Nullable SessionID id;`), not before them.

## Acting on other ErrorProne findings

Fix the code. A general ErrorProne check (not NullAway) may be suppressed only where the analyzer is wrong and the code is deliberate. Use `@SuppressWarnings("<CheckName>")` on the narrowest element, with a comment that says why. For example, `NonAtomicVolatileUpdate` is suppressed on the seq-lock writers, which have a single writer.

## Adding a module

1. Create the marker: `touch market-<name>/.errorprone`.
2. Add `org.jspecify:jspecify` to the module's dependencies (the version is managed by the parent).
3. Spring modules: set `<errorprone.extra.opts>-XepOpt:NullAway:AcknowledgePositiveNullable</errorprone.extra.opts>` in `<properties>`, so NullAway honours Spring's nullness hints.
4. Put `@NullMarked` on each top-level package's `package-info.java`. This is for JSpecify conformance: `AnnotatedPackages` already covers the package.

A module joins at zero findings. Don't merge one that relies on a lowered severity (`-Derrorprone.severity=WARN`).

## References

- ErrorProne: https://errorprone.info/
- NullAway: https://github.com/uber/NullAway
- JSpecify: https://jspecify.dev/
