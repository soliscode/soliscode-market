# HOWTO: Feature Design

> Guide for the agent responsible for populating [design.md](design.md).

---

## 1. Purpose

Documents how a feature will work — the approach, key design choices, data flows, and error handling. This bridges the gap between requirements (what) and implementation (how), staying at the architectural level without specifying concrete classes or code.

**Consumers:** The tech feature design agent maps this to concrete module changes and class designs. The runtime view agent incorporates feature data flows into system-level sequence diagrams. The feature test design agent uses this to identify integration test scenarios.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Feature requirements | `system/features/{NNN}/requirements.md` | Rules and acceptance criteria to design against |
| Domain model | `system/domain-model.md` | Entities and state machines involved in this feature |
| Building block view | `system/building-block-view.md` | Components involved and their interfaces |
| Component overviews | `system/components/*/component-overview.md` | Component boundaries and responsibilities |
| Solution strategy | `system/solution-strategy.md` | Guiding architectural principles |
| Quality requirements | `system/quality-requirements.md` | NFRs that constrain the design approach |
| Other feature designs | `system/features/*/design.md` | Existing patterns and potential conflicts |
| Human designer | Conversation | Design trade-off decisions |

## 3. Process

1. **Read the feature requirements thoroughly.** Understand every rule, acceptance criterion, and edge case before designing.
2. **Identify the components involved.** From the building block view and component overviews, determine which components participate in this feature and what role each plays.
3. **Design the data flow.** Trace the path of data from actor interaction through the system. Build a sequence diagram showing which component handles each step. Start with the happy path, then layer in error paths.
4. **Make design decisions.** For each non-obvious choice, document the question, the options considered, and the chosen answer with rationale. Use the Derivation Notes table to capture these.
5. **Define error handling.** For every error condition from the requirements, specify which component detects it and what happens. Include the response to the actor.
6. **Identify open questions.** If any design aspect cannot be resolved from existing inputs, document it as an open question rather than guessing.

**When to involve the human designer:** Design decisions with meaningful trade-offs need human input. However, always present a recommended approach — never ask "How should we do this?" without providing options. The human should be choosing from well-analyzed alternatives, not designing from scratch.

**How to present decisions:** "For order validation placement, there are two viable approaches: (1) validate in the session component before forwarding to matching — this means invalid orders never reach the matching engine, keeping it simpler and faster, but duplicates some validation logic if multiple entry points exist; (2) validate in the matching component — centralizes validation but means the matching engine must handle invalid input on the hot path. Most low-latency trading systems validate at the session boundary (option 1) because it keeps the matching engine's hot path clean. I recommend option 1. Does this match your architecture?"

## 4. Section-by-Section Guidance

### Section: Summary

- **What it captures:** One paragraph describing what this feature does, the approach taken, and the key design choices.
- **How to populate:** Write this last, after all other sections are complete. Summarize the approach in plain language. A reader should understand the feature's design at a high level from this paragraph alone.
- **Completeness check:** The summary covers what the feature does, which components are involved, and the most important design choice.

### Section: Scope

- **What it captures:** Explicit in-scope and out-of-scope statements.
- **How to populate:** In-scope items derive from the feature requirements. Out-of-scope items prevent scope creep — identify related functionality that might be assumed to be part of this feature but belongs elsewhere. Link to the feature that covers out-of-scope items. When scope boundaries are unclear, propose a split: "Market data dissemination for matched trades could be in scope (this feature produces fills and broadcasts them) or out of scope (a separate market data feature handles broadcasting). Most systems separate matching from market data broadcasting because they have different latency and reliability requirements. I recommend keeping market data out of scope and linking to the market data feature."
- **Completeness check:** Every requirement from `requirements.md` maps to an in-scope item. Out-of-scope items link to the features that cover them.

### Section: Derivation Notes

- **What it captures:** Key design decisions as question/answer/rationale rows.
- **How to populate:** For each non-obvious design choice, create a row. The question should be specific: "Where does self-trade prevention check happen?" not "How does it work?" The answer states the decision. The rationale explains why, referencing requirements, quality attributes, or comparable system precedents. When presenting options to the human, fill in all three columns with your recommendation, then note the alternatives that were considered: "Question: Should stop orders be evaluated on every trade or only on trades that cross the stop price? Answer: Evaluate only on trades that cross the stop price (recommended). Rationale: Evaluating every trade is simpler but wasteful — most trades won't trigger stops. Most exchanges use price-crossing triggers. Alternative: evaluate every trade for correctness simplicity."
- **Completeness check:** Every design choice that isn't obvious from the requirements has an entry. At least 2-3 entries for any non-trivial feature.

### Section: Implementation Approach

- **What it captures:** Bullet points describing the high-level approach.
- **How to populate:** Describe the approach in terms of components and their interactions, not classes and methods. Each bullet should convey a distinct aspect: data flow, validation strategy, concurrency approach, persistence approach. Keep it at the system design level — tech details go in the tech feature design. When the approach follows a well-known pattern, name it: "The matching engine uses a price-time priority CLOB — incoming orders walk the opposite side of the book, filling at resting prices. This is the standard approach used by most lit equity exchanges."
- **Completeness check:** A reader can understand how the feature works without reading the data flow diagram. The approach covers happy path, error handling, and relevant quality attributes.

### Section: Data Flow

- **What it captures:** A Mermaid sequence diagram showing the path of data through components.
- **How to populate:** Start with the actor initiating the feature's primary operation. Show each component that handles the data, the messages passed between them, and the final response to the actor. Include error paths as `alt` blocks in the sequence diagram. Use component names from the building block view, not class names. When the flow involves asynchronous steps, show them clearly: "The sequencer assigns a sequence number and writes to the command log before forwarding to matching. This is an async step — the session does not wait for matching to complete." Avoid semicolons in Mermaid diagrams — they break rendering.
- **Completeness check:** Every component involved in this feature appears in the diagram. The diagram covers the happy path and at least the most common error path. Messages match the commands and events from the domain model.

### Section: Error Handling

- **What it captures:** Per-condition error behavior with rationale.
- **How to populate:** Derive from the requirements' edge cases and error scenarios. For each condition, specify: what triggers it, which component detects it, what the system does, and what the actor sees. When error behavior could go multiple ways, propose the standard approach: "When an order references an unknown instrument, the options are: (1) reject immediately at the session layer — fastest feedback; (2) forward to matching and let it reject — centralizes business logic. I recommend option 1 because instrument validation is a trust-boundary concern that should be handled before the order reaches the hot path."
- **Completeness check:** Every edge case from `requirements.md` has a corresponding error handling entry. Every error specifies the actor-visible response.

### Section: Open Questions

- **What it captures:** Unresolved design issues that need input before implementation.
- **How to populate:** If any aspect of the design cannot be resolved from existing inputs, document it here with context about what's blocking resolution. Do not leave implicit gaps — if something is unclear, make it explicit. For each question, note what information would resolve it: "Open: Should the system support order amendment (modify price/quantity of a resting order)? This is common in equity exchanges but adds complexity to the matching engine. Resolution depends on whether amendment is in the feature scope — check with the human designer."
- **Completeness check:** Ideally empty — all questions resolved during design. If items remain, each clearly states what's needed to resolve it.

## 5. Quality Criteria

- [ ] Summary accurately reflects the design in the rest of the document
- [ ] Every requirement from `requirements.md` is addressed by the design
- [ ] Scope clearly distinguishes in-scope from out-of-scope
- [ ] Data flow diagram covers the happy path and primary error path
- [ ] Derivation notes capture every non-obvious design decision
- [ ] Error handling covers every edge case from the requirements
- [ ] Component names match the building block view exactly
- [ ] No implementation-level detail (no class names, no method signatures)

## 6. Common Pitfalls

- **Designing before reading requirements:** Every design decision must trace to a requirement. If the design includes behavior not in the requirements, either the requirements are incomplete (flag it) or the design is over-specified.
- **Jumping to implementation:** This document describes the approach in terms of components and data flows, not classes and code. "The session component validates and forwards" is appropriate. "The FIXSessionHandler class calls validate() then send()" is too detailed.
- **Missing error paths in the data flow:** The sequence diagram often shows only the happy path. Add `alt` blocks for the most important error scenarios — at minimum, the most common rejection reason.
- **Derivation notes that don't explain "why":** "We chose approach A" without explaining why approach B was rejected is not useful. Future maintainers need the rationale.
- **Scope creep:** If the design grows beyond the requirements, push the extra functionality to a separate feature. Don't gold-plate.
- **Mermaid semicolons:** Mermaid interprets `;` as a statement terminator. Use commas or rephrase instead.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech feature design agent | Approach and data flow to realize in code | Implementation Approach, Data Flow |
| Runtime view agent | Sequence diagrams to incorporate into system-level views | Data Flow |
| Feature test design agent | Scenarios and error paths to test | Data Flow, Error Handling |
| Traceability agent | Design coverage of requirements | All sections |
| Implementation planning agent | Open questions that may block implementation | Open Questions |
