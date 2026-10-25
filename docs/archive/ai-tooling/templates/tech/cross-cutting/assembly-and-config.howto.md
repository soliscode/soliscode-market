# HOWTO: Assembly and Configuration

> Guide for the agent responsible for populating [assembly-and-config.md](assembly-and-config.md).

---

## 1. Purpose

Defines how the application is assembled — entry point, dependency injection wiring, configuration schema, runtime profiles, and startup/shutdown sequences. This is the blueprint for how independently designed modules are composed into a running system.

**Consumers:** Code generation agents use this to create the application entry point and DI configuration. Module design agents reference it for configuration property conventions. The test infrastructure agent uses profiles to configure test environments. Operators use startup/shutdown sequences for deployment.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Building block view | `system/building-block-view.md` | Components to wire together |
| Deployment view | `system/deployment-view.md` | Topologies that drive profile definitions |
| Module designs | `tech/modules/*/module-design.md` | Dependencies to inject, configuration properties |
| Concurrency | `tech/cross-cutting/concurrency.md` | Thread pools and queues to initialize |
| Tech stack | `tech/reference/tech-stack.md` | DI framework and configuration library |
| Human designer | Conversation | Profile definitions, startup preferences |

## 3. Process

1. **Define the entry point.** One main class in the app module that bootstraps the application.
2. **Map DI wiring.** For each module's dependencies, specify how they are injected — which concrete implementation, configured by which property or profile.
3. **Define the configuration schema.** Aggregate all configuration properties from module designs into a single schema with a hierarchical namespace.
4. **Define profiles/modes.** Derive from the deployment view's topologies — each topology may need different wiring (in-process vs. networked transport, binary vs. text codec).
5. **Design startup and shutdown sequences.** Order matters — dependencies must be initialized before their consumers. Derive from the module dependency graph and the concurrency document's shutdown protocol.

**When to involve the human designer:** Profile definitions depend on deployment strategy, which may need human input. Propose profiles based on the deployment view and confirm.

**How to present decisions:** "Based on the deployment view, I propose three profiles: (1) `dev` — in-memory transport, text codec, single-threaded matching, verbose logging. This is ideal for local development and debugging. (2) `test` — in-memory transport, binary codec, multi-threaded matching. Tests exercise the production code path without network overhead. (3) `prod` — network transport, binary codec, full threading model, structured logging. Most Spring Boot applications follow this three-profile pattern. Does this cover your deployment scenarios, or do you need additional profiles (e.g., a `staging` profile)?"

## 4. Section-by-Section Guidance

### Section 1: Application Entry Point

- **What it captures:** The main class, its module, and what it does.
- **How to populate:** One entry — the main class in the app module. For Spring Boot: "The `MarketApplication` class in `market-app` annotated with `@SpringBootApplication`. It initializes the Spring context, which triggers DI wiring." This is standard — present as settled.
- **Completeness check:** Exactly one entry point is defined. It lives in the app module.

### Section 2: Dependency Injection

- **What it captures:** How each component receives its dependencies.
- **How to populate:** For each module's injected dependency (from module designs), specify the concrete implementation and how it's selected. Common patterns: constructor injection with `@Bean` factory methods, profile-conditional beans, property-conditional beans. When multiple implementations exist (e.g., `InProcessTransport` vs. `NetworkTransport`), show how the profile selects the right one: "Transport is injected as `@Bean` in a `@Profile`-conditional configuration class. `dev` profile creates `InProcessTransport`. `prod` profile creates `NetworkTransport`. This is standard Spring Boot profile-based wiring."
- **Completeness check:** Every dependency listed in module designs has a wiring specification. Profile-conditional beans cover all profiles.

### Section 3: Configuration Schema

- **What it captures:** All configuration properties aggregated from module designs.
- **How to populate:** Collect every property from every module design's configuration section. Organize into a hierarchical namespace (e.g., `market.matching.threads`, `market.session.heartbeat-interval`). For each property, include type, default, and description. When properties overlap or conflict between modules, resolve: "Both the session and matching modules define a `timeout` property. I recommend namespacing: `market.session.timeout` and `market.matching.idle-timeout` to avoid ambiguity."
- **Completeness check:** Every configuration property from every module design appears here. The namespace is consistent and hierarchical.

### Section 4: Profiles / Modes

- **What it captures:** Runtime profiles with their purposes and key differences.
- **How to populate:** Derive from the deployment view. For each profile, list the key configuration differences from the default. Focus on what changes: transport type, codec type, thread count, logging level, persistence mode. When profiles are unclear, propose based on standard practice and confirm with the human.
- **Completeness check:** Every deployment topology from the deployment view has a corresponding profile. Key differences are explicit.

### Section 5: Startup Sequence

- **What it captures:** Ordered steps for application initialization.
- **How to populate:** Derive from the module dependency graph — initialize dependencies before consumers. Common sequence: load config → initialize persistence → create thread pools → start matching threads → open network listeners. When initialization order has constraints (e.g., "SBE codecs must be loaded before the FIX acceptor starts"), document them explicitly.
- **Completeness check:** Every module has an initialization step. Dependencies are initialized before consumers. The sequence ends with the system ready to accept traffic.

### Section 6: Shutdown Sequence

- **What it captures:** Ordered steps for graceful termination.
- **How to populate:** Derive from the concurrency document's shutdown protocol. Reverse the startup order, with draining steps for in-flight work. Each step should specify what happens and what signals completion. Reference the concurrency document's shutdown protocol for threading details.
- **Completeness check:** Every resource opened in startup is closed in shutdown. In-flight work is drained. Timeouts handle stuck components.

## 5. Quality Criteria

- [ ] Exactly one entry point is defined in the app module
- [ ] Every module dependency has a DI wiring specification
- [ ] Profile-conditional beans cover all profiles
- [ ] All module configuration properties are aggregated with consistent namespacing
- [ ] Every deployment topology has a profile
- [ ] Startup sequence initializes dependencies before consumers
- [ ] Shutdown sequence drains in-flight work and closes all resources
- [ ] Startup and shutdown sequences are consistent with the concurrency document

## 6. Common Pitfalls

- **Framework annotations outside the app module:** DI annotations (`@Bean`, `@Configuration`, `@Autowired`) must only appear in the app module. Other modules expose plain classes and interfaces — the app module wires them. This is the layer isolation rule.
- **Configuration property collisions:** Without namespacing, `timeout` could mean session timeout or matching timeout. Always use hierarchical namespaces.
- **Missing profile coverage:** If a profile doesn't configure a component, the default may not be appropriate. Explicitly configure every component for every profile.
- **Startup order dependencies:** If module A depends on module B at runtime, B must start first. Derive startup order from the dependency graph, not from alphabetical order.
- **Shutdown without draining:** Stopping threads without draining in-flight work loses data. Always drain queues before stopping threads.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Code generation agents | Entry point and DI configuration classes | Sections 1, 2 |
| Module design agents | Configuration property conventions | Section 3 |
| Test infrastructure agent | Test profile configuration | Section 4 |
| Operators | Startup and shutdown procedures | Sections 5, 6 |
| Concurrency agent | Consistency verification for startup/shutdown | Sections 5, 6 |
