# .ai/agents/system-design/

System design agents. These agents guide a human designer through producing technology-neutral architecture documents. The orchestrator leads the process; specialist agents handle deep document work.

All outputs are language-agnostic — no framework imports, class names, or technology choices. Technology decisions belong to the tech-design team.

## Agents

| File | Role | Documents |
|------|------|-----------|
| [orchestrator.md](orchestrator.md) | Process owner | goals-and-constraints, glossary, changelog, decision records |
| [requirements-analyst.md](requirements-analyst.md) | Requirements specialist | context-and-scope, quality-requirements, feature requirements |
| [architect.md](architect.md) | Architecture specialist | solution-strategy, building-block-view, runtime-view, deployment-view, feature design, component overview |
| [domain-modeler.md](domain-modeler.md) | Domain specialist | domain-model, api-contracts, component domain model |
| [cross-cutting-analyst.md](cross-cutting-analyst.md) | Cross-cutting specialist | observability, security, risks |
| [synthesis-verifier.md](synthesis-verifier.md) | Consistency verifier | synthesis |

## Design Phases (Initial Mode)

```
Phase 1: Foundation                          → Orchestrator + Requirements Analyst
  goals-and-constraints → context-and-scope → quality-requirements

Phase 2: Strategy                            → Architect
  solution-strategy → glossary

Phase 3: Structure                           → Architect
  building-block-view → runtime-view → deployment-view

Phase 4: Domain                              → Domain Modeler
  domain-model → api-contracts

Phase 5: Cross-Cutting                       → Cross-Cutting Analyst
  observability, security, risks

Phase 6: Components                          → Architect + Domain Modeler
  component-overview → component-domain-model (per building block)

Phase 7: Features (iterative)                → Requirements Analyst + Architect
  requirements → design (per feature)

Phase 8: Decisions                           → Orchestrator (captured throughout)
  ADRs recorded as major choices arise

Phase 9: Validation                          → Synthesis Verifier
  synthesis → address findings → re-synthesis
```

## How to Use

_Slash command forthcoming. For now, invoke the orchestrator by reading `.ai/agents/system-design/orchestrator.md` and following its session start protocol._
