# Agent: Convention Compliance Reviewer

## Purpose

Verify that the tech design documents follow the declared coding conventions, naming patterns, project layout, and error model. This reviewer ensures internal consistency within the tech design layer — that class names match the conventions doc, package structures match the project layout, error codes match the error model, and design patterns are applied consistently across modules.

This reviewer does not check system-to-tech traceability (that is the traceability reviewer's job). It checks that the tech design is internally self-consistent.

## Skills

- `.ai/skills/jdtls-tools/jdtls-tools.md` — use `mcp__jdtls__hover` to verify class/method naming and signatures match convention docs, `mcp__jdtls__references` to spot convention violations propagated across callers
- `.ai/skills/static-analysis/static-analysis.md` — enforce JSpecify over `javax.annotation` or Checker Framework annotations, `@NullMarked` on new package-info files, and `@SuppressWarnings` entries that include a reason comment

## Documents to Read (in order)

### Tech Reference (rules to enforce)

1. `docs/tech-design/reference/java-conventions.md` — class naming patterns, data structure choices, SBE field values
2. `docs/tech-design/reference/build-and-test.md` — project layout, module structure
3. `docs/tech-design/reference/framework-patterns.md` — Spring Boot patterns, annotation usage, configuration binding
4. `docs/tech-design/reference/dependency-management.md` — approved libraries, version constraints

### Tech Designs (targets to verify)

5. All `docs/tech-design/modules/*.md` — module designs (if present)
6. All `docs/tech-design/features/*.md` — feature designs (if present)
7. `docs/tech-design/concurrency.md` — threading design (if present)
8. `docs/tech-design/serialization.md` — codec design (if present)

---

## Review Checklist

### 1. Class Naming Consistency

The conventions doc defines class naming patterns per module (e.g., `*Processor`, `*Handler`, `*Store`, `*Builder`).

- [ ] Every class named in a module design follows the naming pattern defined in the conventions doc.
- [ ] No two classes in different modules share the same simple name (unless documented as intentional).
- [ ] Interface names follow the conventions (e.g., `MatchingEngine` not `IMatchingEngine`, no `Impl` suffix on implementations unless documented).
- [ ] Enum class names and value names match the conventions (e.g., `OrderType.LIMIT` not `OrderType.LMT`).

### 2. Package Structure Consistency

The project layout defines package conventions (e.g., `com.soliscode.market.{module}.{subpackage}`).

- [ ] Every class is placed in the expected package based on its module and role.
- [ ] No class is placed in a package belonging to another module.
- [ ] Shared types in `market-api` are in the documented shared package, not scattered across module-specific packages.

### 3. Data Structure Consistency

The conventions doc specifies data structure choices (e.g., `LongHashMap` for order lookups, `TreeMap` for price levels, `MpscArrayQueue` for inter-thread communication).

- [ ] Module designs use the specified data structures, not alternatives (e.g., not `ConcurrentHashMap` where `LongHashMap` is specified).
- [ ] Where a specific JCTools or Agrona type is mandated, the module design uses that type.
- [ ] Collection type parameters are consistent (e.g., if conventions say `LongHashMap<OrderState>`, module designs don't use `LongHashMap<Order>`).

### 4. Error Code Consistency

If the tech design defines an error model (error codes, exception hierarchy):

- [ ] Error codes in module designs match the error model document.
- [ ] Error codes referenced in the system API contracts (e.g., `OrdRejReason` values) have corresponding tech constants.
- [ ] No module invents ad-hoc error codes not in the error model.
- [ ] Exception class names follow a consistent pattern (e.g., `*Exception` not `*Error` for checked exceptions).

### 5. Configuration Key Consistency

- [ ] Config keys referenced in module designs match the keys defined in the architecture config schema and framework-patterns doc.
- [ ] Config key prefixes follow the documented pattern (e.g., `market.matching.*`, `market.session.*`).
- [ ] Default values stated in module designs match defaults stated in the config schema.
- [ ] No module references a config key that is not defined in the config schema (or the discrepancy is documented).

### 6. Spring Pattern Consistency (market-app only)

- [ ] All Spring beans are defined in `market-app` configuration classes, not in other modules.
- [ ] `@ConditionalOnProperty` usage follows the documented topology selection pattern.
- [ ] Bean naming follows the documented conventions.
- [ ] Profile names (if used) are consistent across all configuration classes.

### 7. Cross-Module Pattern Consistency

- [ ] All modules use the same logging approach (structured logging, same library).
- [ ] All modules use the same test framework and assertion library.
- [ ] All modules follow the same constructor injection pattern for dependencies.
- [ ] All modules define their public API through interfaces in `market-api`, not concrete classes.

---

## Output Format

### Status

Begin the report with:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — All tech designs follow the declared conventions. Class names, data structures, error codes, config keys, and patterns are internally consistent.

**APPROVED WITH CONDITIONS** — Minor inconsistencies that are easily corrected. Immediately follow with:

```
## Conditions
1. [Module/class, convention violated, expected value, actual value]
```

**BLOCKED** — A systemic convention violation exists that would cause implementation confusion: e.g., multiple modules use different data structures for the same logical role; error codes are contradictory; or a module's design contradicts the framework patterns doc. Immediately follow with:

```
## Blocking Issues
1. [Module, violation, impact, recommended fix]
```

An issue is **blocking** if: a module design contradicts the conventions doc in a way that would cause compile errors or runtime bugs; error codes from different modules conflict; or a dependency is used that is not in the approved tech stack.

An issue is a **condition** if: a naming inconsistency is cosmetic; a config key default differs between docs but the intent is clear; or a pattern deviation is minor and isolated to one class.

### Detail Sections

**Naming Audit** — Classes checked, naming pattern compliance rate, specific violations.

**Data Structure Audit** — For each specified data structure, whether the correct type is used in all module designs.

**Error Code Audit** — Error codes found across modules, consistency with the error model.

**Config Key Audit** — Config keys referenced in module designs vs. defined in the schema.

**Pattern Compliance** — Spring patterns, logging, testing, constructor injection.

**Design-Level Recommendations** — Conventions doc updates or module design corrections to resolve inconsistencies.
