# .ai/agents/implementation/

Implementation agents. These agents generate code from tech design documents and manage the build/test cycle. They follow the implementation order defined below, produce code that conforms to the coding conventions and module designs, and verify correctness through the test infrastructure.

## Agent Team

| Agent | File | Tier | Scope | Model |
|-------|------|------|-------|-------|
| **Foundation** | [foundation-builder.md](foundation-builder.md) | 0 | Multi-module POM, `market-api` (interfaces + domain types + enums), SBE XML schema + codegen plugin, `market-transport` (codec + transport impls), Flyway migration scripts | sonnet |
| **Core Engine** | [core-engine-builder.md](core-engine-builder.md) | 1 | `market-matching` (CLOB, order manager, stop list, instrument processor, state store), `market-session` (FIX acceptor, translator, pre-trade validator, order context store), `market-rfq` (RFQ engine, quote collector, dealer router, timer threads), `market-sequencer` (processor, log writer, embedded sequencer) | sonnet |
| **Infrastructure** | [infrastructure-builder.md](infrastructure-builder.md) | 2 | `market-marketdata` (depth cache, snapshot publisher, relay), `market-audit` (event consumer, trade record writer, watermark), `market-eod` (EOD controller, settlement, daily volume reset), `market-admin` (REST controller, FIX handler, command router, rate limiter) | sonnet |
| **Assembly** | [assembly-builder.md](assembly-builder.md) | 3 | `market-app` (all `@Configuration` classes, `MarketProperties`, `MarketConfigValidator`, topology wiring, startup/shutdown lifecycle), optional modules (`market-metrics-*`, `market-sink-*`) | sonnet |
| **Test** | [test-builder.md](test-builder.md) | 4 | `market-test-support` (harnesses, fixtures, custom assertions), `market-system-tests` (end-to-end FIX wire tests), module-level unit and integration test classes across all modules | sonnet |
| **Code Style** | [code-style-enforcer.md](code-style-enforcer.md) | 5 | Checkstyle plugin configuration, code style rule definitions, automated fixes for style violations across all modules | sonnet |
| **Documentation** | [documentation-writer.md](documentation-writer.md) | 5 | Javadoc for public APIs and interfaces, package-info.java files, README per module, inline code comments where logic is non-obvious | sonnet |

## Implementation Order

```
Tier 0: Foundation Builder
  └── market-api, market-transport, SBE codegen, Flyway schemas
       ↓ (must compile cleanly before Tier 1)

Tier 1: Core Engine Builder (4 modules in parallel — all depend only on market-api)
  ├── market-matching
  ├── market-session
  ├── market-rfq
  └── market-sequencer
       ↓ (must compile cleanly before Tier 2)

Tier 2: Infrastructure Builder (4 modules in parallel — all depend only on market-api)
  ├── market-marketdata
  ├── market-audit
  ├── market-eod
  └── market-admin
       ↓ (must compile cleanly before Tier 3)

Tier 3: Assembly Builder
  └── market-app (wires all modules), optional metrics/sink modules
       ↓ (must start and pass MarketConfigValidator before Tier 4)

Tier 4: Test Builder
  └── market-test-support, market-system-tests, all module *Test classes
       ↓ (all tests must pass before Tier 5)

Tier 5: Code Style Enforcer + Documentation Writer (parallel)
  ├── Checkstyle config + automated style fixes
  └── Javadoc, package-info, module READMEs
```

## Execution Model

### Per-Tier Protocol

Each tier follows a strict protocol:

1. **Read design docs:** The agent reads the relevant tech-design module and feature files before writing any code.
2. **Implement:** Write source files following `java-conventions.md` naming patterns and `framework-patterns.md` coding patterns.
3. **Compile:** Run `mvn compile` (or `mvn compile -pl {module}` for a specific module). Fix any compilation errors before proceeding.
4. **Test:** Run `mvn test -pl {module}`. Fix any test failures. All tests must pass before the tier is considered complete.
5. **Report:** Summarize what was implemented, which files were created/modified, and the compile/test results.

### Gate Between Tiers

A tier is **complete** when:
- All modules in the tier compile without errors (`mvn compile` succeeds)
- No circular dependencies exist (Maven enforces this)
- The tier's modules do not reference any module from a higher tier

A tier **cannot start** until the previous tier is complete. This is enforced by Maven's dependency graph — if `market-api` doesn't compile, none of the Tier 1 modules can compile.

### Parallelism Within Tiers

- **Tier 1:** All 4 core modules depend only on `market-api`. They can be implemented in parallel by the same agent (one module at a time within a conversation) or sequentially. The agent should implement them in this order for maximum context reuse: `market-matching` → `market-session` → `market-sequencer` → `market-rfq`.
- **Tier 2:** Same structure. Recommended order: `market-marketdata` → `market-audit` → `market-admin` → `market-eod`.
- **Tier 5:** Code style and documentation run in parallel — they touch non-overlapping concerns.

## Agent Interaction

Agents do not call each other. They communicate through the filesystem:

- **Input:** Each agent reads tech-design docs from `docs/tech-design/` and existing source code from `market/`.
- **Output:** Each agent writes Java source files to `market/{module}/src/main/java/` and test files to `market/{module}/src/test/java/`.
- **Verification:** Each agent runs Maven to verify its output compiles and tests pass.
- **No shared state:** No agent modifies files owned by another tier's agent. Tier 0 owns `market-api` and `market-transport`; Tier 1 owns the core modules; etc.

Exception: The Test Builder (Tier 4) writes test files into modules owned by earlier tiers (e.g., `market-matching/src/test/java/`). This is acceptable because test files are in the `test` source set and do not affect production compilation.

## How to Use

Invoke an agent by passing its file contents as the prompt to the Agent tool with `subagent_type=general-purpose`. The agent will read the specified design documents, implement the code, compile, test, and report results.

### Invoking via slash command

A `/implement` command (to be created) should orchestrate the agents tier by tier, gating each tier on the previous tier's completion.

### Invoking individually

Any agent can be run standalone:

```
/implement foundation     # Tier 0: POM + market-api + market-transport
/implement core           # Tier 1: matching + session + rfq + sequencer
/implement infra          # Tier 2: marketdata + audit + eod + admin
/implement assembly       # Tier 3: market-app + optional modules
/implement tests          # Tier 4: test support + system tests + unit tests
/implement style          # Tier 5a: Checkstyle config + fixes
/implement docs           # Tier 5b: Javadoc + package-info + READMEs
/implement all            # Tier 0 → 1 → 2 → 3 → 4 → 5 (full build)
```
