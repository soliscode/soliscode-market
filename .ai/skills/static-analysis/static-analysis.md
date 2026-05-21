# Static Analysis (ErrorProne + NullAway + JSpecify)

This project uses Google's **ErrorProne** as a `javac` plugin to catch a broad
class of bugs at compile time, with **NullAway** layered on top for fast
nullness analysis. Annotations come from **JSpecify**, the emerging industry
standard.

The combination is strict where it matters (NPE-prone hot paths in matching,
session, and sequencer modules) and pragmatic about boilerplate
(test code, generated SBE classes are excluded).

## Why this stack

- **NullAway** (vs. Checker Framework): much faster, designed for production
  codebases, false-positive rate low enough that whole-codebase enforcement is
  realistic.
- **ErrorProne core** (beyond NullAway): catches `equals` defects, missing
  `@Override`, concurrency mistakes, mutable Guice bindings, etc.
- **JSpecify** (vs. `javax.annotation`, `org.checkerframework.checker.nullness.qual`):
  decouples annotations from the analyzer; future-proofs migration if NullAway
  is ever replaced with a different tool.

## Rollout state

ErrorProne runs in **ERROR mode** on opted-in modules. Findings now fail
the build — regressions cannot land. New modules opt in starting in
warning mode (per the template below) and flip to ERROR once they reach
zero findings.

| Module           | ErrorProne enabled | Findings |
|------------------|--------------------|----------|
| `market-api`     | ✅ ERROR `@NullMarked` | 0 |
| `market-transport` | ✅ ERROR         | 0 (sub-packages rely on `AnnotatedPackages` flag; no top-level package-info yet) |
| `market-sequencer` | ✅ ERROR `@NullMarked` | 0 |
| `market-session` | ✅ ERROR `@NullMarked` | 0 |
| `market-matching` | ✅ ERROR `@NullMarked` | 0 |
| `market-rfq`     | ✅ ERROR `@NullMarked` | 0 |
| `market-marketdata` | ✅ ERROR `@NullMarked` | 0 |
| `market-audit`   | ✅ ERROR `@NullMarked` | 0 |
| `market-admin`   | ✅ ERROR `@NullMarked` (Spring) | 0 (AcknowledgePositiveNullable enabled) |
| `market-app`     | ✅ ERROR `@NullMarked` (Spring) | 0 (AcknowledgePositiveNullable enabled) |
| `market-eod`     | ✅ ERROR `@NullMarked` | 0 |

When a module reaches zero findings, flip the per-module `compilerArgs`
fragment from `-XepAllErrorsAsWarnings -Xep:NullAway:WARN` to remove
`-XepAllErrorsAsWarnings` and change `WARN` → `ERROR` so future regressions
fail the build.

## Running the analysis

```bash
# Build a single module with full ErrorProne output
mvn -pl market-api clean compile

# Build the whole reactor (only opted-in modules emit findings)
mvn clean compile

# Save findings to a file for triage
mvn -pl market-api clean compile 2>&1 | grep -E '\[NullAway\]|\[Error.*\]' > /tmp/ep-findings.txt
```

Findings appear inline in the compiler output, prefixed by the check name in
square brackets:

```
.../SortedLongKeyMap.java:[77,8] [NullAway] returning @Nullable expression
from method with @NonNull return type
    (see http://t.uber.com/nullaway )
```

## Reading and acting on findings

Each finding falls into one of three categories. Choose the right action;
do not default to `@SuppressWarnings`.

### 1. Fix the bug

If the analyzer is right and the code has a real defect, fix it. This is the
default — most NullAway findings reflect actual missing null checks.

```java
// Before (NullAway: returning @Nullable)
public Order findOrder(long id) {
    return cache.get(id);   // cache.get() returns @Nullable
}

// After
public @Nullable Order findOrder(long id) {
    return cache.get(id);
}
```

### 2. Annotate to make intent explicit

When the analyzer can't see the invariant the code relies on, annotate the
boundary so future readers and the analyzer agree. Use **JSpecify**
annotations:

```java
import org.jspecify.annotations.Nullable;
import org.jspecify.annotations.NonNull;

public @Nullable Order findOrder(long id) { ... }   // may return null
public Order requireOrder(long id) { ... }          // never returns null
public void cancel(@Nullable String reason) { ... } // null reason OK
```

For package-level defaults, prefer JSpecify's `@NullMarked` on the
`package-info.java`:

```java
@NullMarked
package com.soliscode.market.matching;

import org.jspecify.annotations.NullMarked;
```

Inside a `@NullMarked` package, every reference type is treated as
non-nullable unless explicitly annotated `@Nullable`.

### 3. Suppress with a reason

Reach for `@SuppressWarnings` only when the analyzer is wrong AND fixing the
analyzer (or annotating the dependency) is impractical. Always include a
comment explaining why:

```java
@SuppressWarnings("NullAway") // upstream library returns null only on
                              // first call before init; we guarantee init
                              // happens at startup
private Order tryGet() { ... }
```

For ErrorProne checks generally, use the check name as the suppression key:

```java
@SuppressWarnings("EqualsHashCode")  // intentionally non-symmetric for
                                     // performance; documented in ADR-007
public boolean equals(Object o) { ... }
```

## Adding ErrorProne to a new module

The full ErrorProne configuration lives in the parent pom's `error-prone`
profile. A module opts in with three small steps:

1. **Create the marker file** in the module root:

   ```bash
   touch market-yourmodule/.errorprone
   ```

   The parent profile is activated by the presence of this file. (POM-property
   activation cannot be used because Maven evaluates profile activation before
   POM properties merge — the marker file works around that.)

2. **Add JSpecify to the module's `<dependencies>`**:

   ```xml
   <dependency>
       <groupId>org.jspecify</groupId>
       <artifactId>jspecify</artifactId>
   </dependency>
   ```

3. **(Optional) Override defaults** in `<properties>`:

   ```xml
   <properties>
       <!-- Default is ERROR. New modules typically start with WARN until
            findings reach zero, then flip back to ERROR. -->
       <errorprone.severity>WARN</errorprone.severity>

       <!-- Spring modules: lets NullAway respect Spring's JSR-305 hints. -->
       <errorprone.extra.opts>-XepOpt:NullAway:AcknowledgePositiveNullable</errorprone.extra.opts>
   </properties>
   ```

That's it — no per-module plugin block, no `--add-exports` boilerplate.
The parent profile carries all of that.

### `@NullMarked` package-info

For full JSpecify compliance, add `@NullMarked` to each top-level package's
`package-info.java`. The `AnnotatedPackages` flag in the profile already
covers `com.soliscode.market.*`, so this is for documentation/JSpecify
standard-conformance — it doesn't change semantics.

```java
@NullMarked
package com.soliscode.market.yourmodule;

import org.jspecify.annotations.NullMarked;
```

## When NOT to use ErrorProne

- **Generated sources** (SBE codecs, JOOQ, etc.): excluded via
  `-XepExcludedPaths`. Don't fight it.
- **Test code**: NullAway adds noise in tests where intentional `null`s are
  used to provoke validation. Test sources are not currently in the
  `AnnotatedPackages` scope.
- **Hot-path code that can't tolerate annotation-driven boxing**: JSpecify
  annotations are erased at compile time, so this is rarely an issue —
  but if profiling shows it, document and suppress at the method level.

## References

- ErrorProne: https://errorprone.info/
- NullAway: https://github.com/uber/NullAway
- JSpecify: https://jspecify.dev/
