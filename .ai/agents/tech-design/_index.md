# .ai/agents/tech-design/

Java implementation design agents. These agents work as a coordinated team, executing in phased dependency order so that later agents build on earlier outputs. All agents produce design documents (structured markdown with code snippets), not compilable source code.

## Team Execution Phases

```
Phase 0: API Contract Designer
   ↓ market-api interface contracts available
Phase 1: Module Designers + Wiring Designer + Concurrency Designer + Serialization Designer (parallel)
   ↓ module designs + cross-cutting designs available
Phase 2: Feature Designers (parallel)
   ↓ feature designs available
Phase 3: Test Designers (parallel)
   ↓ test designs available
Phase 4: Synthesis
   ↓ if mismatches found
Phase 0 (reconcile): API Contract Designer re-runs with reconcile scope
```

## Agents

| File | Phase | Keyword | Domain | Output |
|------|-------|---------|--------|--------|
| [api-contract-designer.md](api-contract-designer.md) | 0 | `api` | Cross-module interfaces, domain types, enums | `docs/tech-design/modules/market-api.md` |
| [module-designer.md](module-designer.md) | 1 | `module` | Maven module internals | `docs/tech-design/modules/{name}.md` |
| [wiring-designer.md](wiring-designer.md) | 1 | `wiring` | Spring Boot DI and configuration (market-app) | `docs/tech-design/modules/market-app.md` |
| [concurrency-designer.md](concurrency-designer.md) | 1 | `concurrency` | Threading, queues, memory, allocation-free path | `docs/tech-design/concurrency.md` |
| [serialization-designer.md](serialization-designer.md) | 1 | `serialization` | SBE schema, codecs, buffers, wire format boundaries | `docs/tech-design/serialization.md` |
| [feature-designer.md](feature-designer.md) | 2 | `feature` | Feature implementation across modules | `docs/tech-design/features/{NNN}-{slug}.md` |
| [test-designer.md](test-designer.md) | 3 | `test` | Test strategy and test class design | `docs/tech-design/modules/{name}-tests.md` or `docs/tech-design/features/{NNN}-tests.md` |
| [synthesis.md](synthesis.md) | 4 | `synthesize` | Cross-design consistency check | `docs/tech-design/synthesis.md` |

## How to Use

Invoke via the `/tech-design` command. See `.claude/commands/tech-design.md` for full usage.

```
/tech-design all                    # full team run, all phases
/tech-design api                    # API contract design (market-api interfaces)
/tech-design api reconcile          # re-run API designer to resolve mismatches
/tech-design module market-session  # single module design
/tech-design concurrency            # threading/memory/allocation design
/tech-design serialization          # SBE/codec/wire format design
/tech-design feature 001            # single feature design
/tech-design synthesize             # cross-check existing designs
/tech-design update                 # synthesize first, then update affected designs
/tech-design update concurrency     # update concurrency design (skip synthesis)
/tech-design update module market-rfq  # update one module design (skip synthesis)
/tech-design update feature 011     # update one feature design (skip synthesis)
```
