# HOWTO: Solution Strategy

> Guide for the agent responsible for populating [solution-strategy.md](solution-strategy.md).

---

## 1. Purpose

Describes the high-level architectural approach — the fundamental decisions that shape the system before any detailed decomposition. This bridges the gap between "what the system must do" (goals, quality requirements) and "how the system is structured" (building blocks, runtime view).

**Consumers:** The building block agent uses the strategy to determine decomposition. The runtime view agent designs data flows consistent with the strategy. The tech design agents select technologies that realize the strategy. The synthesis agent verifies all downstream designs are consistent with it.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Goals the strategy must achieve, constraints it must respect |
| Quality requirements | `system/quality-requirements.md` | Quality scenarios the strategy must address |
| Context and scope | `system/context-and-scope.md` | External interfaces the strategy must accommodate |
| Domain model | `system/domain-model.md` | Domain structure that influences decomposition (if available) |
| Human designer | Conversation | Architectural preferences, experience, trade-off resolution |

## 3. Process

1. **Identify the driving quality attributes.** Read the quality requirements and identify the 2-3 scenarios with the highest priority that most constrain the architecture. These are the "architecturally significant requirements" that the strategy must address first.
2. **Select architectural tactics.** For each driving quality attribute, identify the tactic that addresses it. Present the human with options and comparable system approaches.
3. **Synthesize into a strategy overview.** Write one or two paragraphs explaining the overall approach — why this combination of tactics works together.
4. **Document key decisions.** Capture each major decision as a row in the decisions table: what was decided, and what was traded away.
5. **Map to technology concerns.** Without committing to specific technologies, describe how the strategy maps to technology categories (communication, persistence, processing model).
6. **State guiding principles.** Extract principles that should guide all downstream design decisions.
7. **Document alternatives considered.** For each major decision, record what was rejected and why.

**When to involve the human designer:** The strategy is the most architecturally consequential document. Every major decision should be presented to the human with options. However, do not present every decision as a blank slate — research the options, present them with pros/cons and comparable system precedents, and make a recommendation.

**How to present decisions:** For each decision, follow this pattern:
- State the problem
- Present 2-4 options with pros and cons
- Cite what comparable systems have done
- Make a specific recommendation with reasoning
- Let the human confirm or override

Example: "For inter-component communication, the main options are: (1) shared-memory queues (lowest latency, single-process only), (2) message broker (flexible, adds latency), (3) direct method calls (simplest, tightest coupling). Most low-latency trading systems use shared-memory queues (e.g., LMAX Disruptor pattern). I recommend shared-memory queues given the latency requirements, with an abstraction layer so the transport can be swapped. Does that align with your thinking?"

## 4. Section-by-Section Guidance

### Section 1: Strategy Overview

- **What it captures:** The overarching architectural approach in 1-2 paragraphs.
- **How to populate:** Synthesize from the key decisions made in Section 2. Explain why this combination of tactics addresses the driving quality attributes. Write this *after* the decisions table so it reflects the actual choices.
- **Completeness check:** A reader should understand the fundamental architecture from this section alone, without reading the details.

### Section 2: Key Decisions

- **What it captures:** Each major architectural decision as a row: decision area, choice, trade-off.
- **How to populate:** For each driving quality attribute, identify the decision area (e.g., "processing model," "communication," "persistence," "decomposition"). For each, present options to the human with comparable system precedents. Record the choice and what was sacrificed. Common decision areas include:
  - **Processing model:** Event-driven, request-response, batch, actor model
  - **Threading:** Single-threaded, thread-per-request, thread-per-entity, shared thread pool
  - **Communication:** In-process, shared-memory queue, network messaging
  - **Persistence:** Write-ahead log, event sourcing, RDBMS, none
  - **Decomposition:** Monolith, modular monolith, microservices
- **Completeness check:** Every driving quality attribute is addressed by at least one decision. Trade-offs are honest — they state what was lost, not just what was gained.

### Section 3: Technology Alignment

- **What it captures:** How the strategy maps to technology categories without committing to specific products.
- **How to populate:** For each decision, state the technology concern and the approach. Stay abstract: "append-only durable log" not "Chronicle Queue"; "binary zero-copy codec" not "SBE." This section bridges to the tech design phase where specific technologies are chosen.
- **Completeness check:** Every key decision has a technology alignment entry. No specific product names appear.

### Section 4: Guiding Principles

- **What it captures:** Rules that should govern all downstream design decisions.
- **How to populate:** Derive from the key decisions and constraints. Each principle should be actionable — not "keep it simple" but "no heap allocation on the critical path." When deriving principles, ask: "If a downstream designer faces an ambiguous choice, what rule should they apply?" Present candidate principles to the human for confirmation.
- **Completeness check:** Principles are specific enough to resolve ambiguous downstream decisions. No principle contradicts a key decision.

### Section 5: Alternatives Considered

- **What it captures:** Rejected approaches with reasons.
- **How to populate:** Populated naturally from the decision process — record the options that were not chosen. Be specific about why each was rejected, referencing the quality scenarios it would fail to satisfy.
- **Completeness check:** Every key decision has at least one alternative. Rejection reasons reference specific quality attributes or constraints.

## 5. Quality Criteria

- [ ] Every driving quality attribute (top 2-3) is addressed by at least one key decision
- [ ] Strategy overview is understandable without reading the detailed sections
- [ ] Key decisions state what was traded away, not just what was chosen
- [ ] Technology alignment stays abstract — no specific product or library names
- [ ] Guiding principles are actionable and specific
- [ ] Alternatives considered are genuine options, not straw men
- [ ] No key decision contradicts a constraint from goals-and-constraints

## 6. Common Pitfalls

- **Skipping trade-offs:** Every architectural choice sacrifices something. "We chose X because it's the best" is not a trade-off. State what X costs.
- **Premature technology commitment:** This document should say "durable append-only log" not "Chronicle Queue." Technology selection happens in the tech design phase.
- **Ignoring the second-most-important quality attribute:** If latency is the top priority, it's tempting to optimize only for latency. But if durability is second, the strategy must address both — and explain the tension.
- **Principles too vague to apply:** "Keep it simple" is not a guiding principle. "Prefer single-threaded processing per entity over shared-state concurrency" is.
- **Missing the decomposition decision:** How the system is divided into components is often the most impactful decision, yet it's easy to skip because it feels "obvious." State it explicitly.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Building block agent | Decomposition approach and component boundaries | Sections 1, 2, 4 |
| Runtime view agent | Processing model and communication approach | Sections 2, 3 |
| Deployment view agent | Topology implications of the strategy | Sections 2, 3 |
| Tech tech stack agent | Technology categories to select specific products for | Section 3 |
| Tech concurrency agent | Threading and communication model | Sections 2, 4 |
| Decision record agent | Key decisions that may warrant individual ADRs | Section 2 |
| Synthesis agent | Strategy as the anchor for consistency checking | All sections |
