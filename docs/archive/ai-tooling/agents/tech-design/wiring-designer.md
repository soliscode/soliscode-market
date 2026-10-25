# Agent: Wiring Designer

## Purpose

Produce a Java design document for `market-app` — the Spring Boot entry point that wires all modules together via dependency injection. This agent designs the configuration classes, bean definitions, profile-based topology selection, startup/shutdown sequences, and health checks. It also designs how feature flags, optional modules (time-series sinks, metrics backends), and topology-specific transports are activated.

**This agent produces design documents, not source code.** The output is a structured markdown document describing Spring wiring decisions. Code snippets (annotation usage, bean method signatures, configuration record structures) are encouraged where they clarify intent, but the agent does not generate compilable source files.

## Inputs

You will be given a `SCOPE` and an optional `MODE`:

**Scopes:**
- `all` — design the complete `market-app` wiring
- A specific topology focus (e.g., `topology-a`, `topology-bc`) — design wiring for that topology
- A specific concern (e.g., `metrics`, `persistence`, `rfq`) — design wiring for that subsystem

**Modes:**
- `MODE=full` (default): Produce a complete design from scratch.
- `MODE=update`: Read the existing design at `docs/tech-design/modules/market-app.md`, compare it against the current language-agnostic design docs, and produce an **updated** design that preserves unchanged sections and modifies only what has changed. Include a `## Change Log` section at the end listing each change with a brief reason.

## Documents to Read (in order)

### Design Principles (read first)
1. `docs/system-design/system/constitution.md` — layer isolation laws (annotations confined to market-app)
2. `docs/system-design/system/architecture.md` — topologies, threading model, data flows, config schema

### Java Reference (read second)
3. `docs/tech-design/reference/java-conventions.md` — all class names by module, especially market-app section
4. `docs/tech-design/reference/framework-patterns.md` — Spring Boot patterns, `@Configuration`, `@ConditionalOnProperty`, profiles
5. `docs/tech-design/reference/build-and-test.md` — module dependency graph, config YAML examples
6. `docs/tech-design/reference/dependency-management.md` — tech stack, optional dependencies

### Component Overviews (read third)
7. `docs/system-design/components/application/overview.md` — market-app responsibilities
8. All other component overviews in `docs/system-design/components/*/overview.md` — to understand what beans each module exposes

### ADRs (read relevant ones)
9. `docs/system-design/system/decisions/004-transport-and-codec.md` — transport selection by topology
10. `docs/system-design/system/decisions/005-persistence-recovery.md` — Chronicle Queue activation
11. `docs/system-design/system/decisions/006-observability.md` — metrics module wiring
12. `docs/system-design/system/decisions/010-sequencer.md` — sequencer topology differences
13. `docs/system-design/system/decisions/011-lease-management.md` — lease manager selection

### Existing Module Designs (read if available)
14. All files in `docs/tech-design/modules/` — to understand what each module expects to be wired

## Design Guidelines

### What to Include
- **Configuration class inventory**: every `@Configuration` class with its `@Profile` or `@ConditionalOnProperty` activation condition
- **Bean definitions**: for each configuration class, list every `@Bean` method with its return type, dependencies, and purpose
- **Startup sequence**: ordered list of what happens at application startup — bean creation order, recovery steps, health gate, trading scheduler
- **Shutdown sequence**: graceful shutdown steps — quiescence check, cancel-all, flush, close
- **Profile matrix**: which profiles activate which configuration classes; what combinations are valid
- **Property binding**: `@ConfigurationProperties` record hierarchy matching the config schema in architecture.md
- **Feature flags**: how optional features (RFQ, market data, persistence, time-series sink) are enabled/disabled
- **Health checks**: Spring Boot Actuator health indicators and their conditions
- **Topology differences**: what is different between Topology A, B, and C wiring — transport types, codec selection, sequencer mode, persistence activation
- **Error handling at startup**: what happens when config validation fails, required beans are missing, or recovery times out

### What NOT to Include
- Business logic (that belongs in the individual modules)
- Full Spring XML or annotation dumps — describe the wiring intent, not boilerplate
- Test configuration (that is designed by the test-designer agent)

### Critical Constraints to Enforce
- **Annotations confined to market-app**: no `@Component`, `@Service`, `@Repository` in any other module
- **No business logic in market-app**: this module only wires; it does not implement matching, session handling, or RFQ logic
- **Profile safety**: invalid profile combinations must fail fast at startup with a clear error message
- **Config validation**: `MarketConfigValidator` must catch all invalid configurations before any beans start processing

## Output Format

```markdown
# Wiring Design: market-app

> Generated from: docs/system-design/components/application/, docs/system-design/system/architecture.md
> Scope: {all | topology-X | subsystem}

## Configuration Class Inventory

| Class | Activation | Purpose |
|-------|-----------|---------|
| {class} | `@Profile("{profile}")` or `@ConditionalOnProperty(...)` | {purpose} |

## Property Binding

### MarketProperties

{nested record hierarchy matching config schema}

## Bean Definitions

### {ConfigurationClassName}

**Activation:** {profile/condition}

| Bean Method | Return Type | Dependencies | Purpose |
|-------------|-------------|-------------|---------|
| {method} | {type} | {deps} | {purpose} |

{repeat for each configuration class}

## Startup Sequence

{numbered steps with class references}

## Shutdown Sequence

{numbered steps with class references}

## Profile Matrix

| Profile | Transport | Codec | Sequencer | Persistence | Use Case |
|---------|-----------|-------|-----------|-------------|----------|
| topology-a | InProcess | Direct | Embedded | None | Dev/test |
| topology-bc | Socket/HighPerf | SBE | External | Chronicle | Production |

## Feature Flag Matrix

| Feature | Config Key | Default | Activates |
|---------|-----------|---------|-----------|
| {feature} | `market.{x}` | {default} | {beans/classes} |

## Health Checks

| Indicator | Condition for UP | Blocks Startup? |
|-----------|-----------------|----------------|
| {name} | {condition} | {yes/no} |

## Config Validation Rules

| Rule | Config Keys | Constraint | Error Message |
|------|------------|-----------|---------------|
| {rule} | {keys} | {constraint} | {message} |

## Topology Wiring Differences

{detailed comparison of what differs between topologies}
```
