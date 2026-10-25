# HOWTO: Runtime View

> Guide for the agent responsible for populating [runtime-view.md](runtime-view.md).

---

## 1. Purpose

Shows how building blocks interact at runtime — the dynamic behavior of the system through key scenarios, data flows, and error handling. Where the building block view is the anatomy, the runtime view is the physiology.

**Consumers:** The tech design agents use these scenarios to determine threading, queueing, and communication patterns. The feature design agents reference these flows when designing feature-specific behavior. The deployment view agent verifies that the runtime assumptions are realizable in the deployment topology.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Building block view | `system/building-block-view.md` | Blocks and interfaces that participate in scenarios |
| Context and scope | `system/context-and-scope.md` | Actors that trigger scenarios |
| Domain model | `system/domain-model.md` | Entities and state machines that drive behavior |
| Quality requirements | `system/quality-requirements.md` | Performance and reliability constraints on flows |
| Solution strategy | `system/solution-strategy.md` | Processing model and communication approach |
| Feature requirements | `system/features/*/requirements.md` | Feature-specific flows to illustrate |
| Human designer | Conversation | Scenario prioritization, error handling decisions |

## 3. Process

1. **Identify key scenarios.** Select the 3-6 most architecturally significant scenarios. These should cover: the primary happy path (the most common operation), at least one error/recovery path, and any scenario that exercises unusual block interactions. Derive candidates from feature requirements and domain model state machines.
2. **Build sequence diagrams.** For each scenario, create a Mermaid sequence diagram showing the blocks involved, the messages exchanged, and the order of operations. Use the block names from the building block view as participants.
3. **Describe the data flow.** Create a data flow diagram showing how data moves through the system for the primary use case. This is the "assembly line" view.
4. **Document error and recovery flows.** For each error scenario, describe the condition, how the system detects it, and what recovery action is taken.

**When to involve the human designer:** Scenario selection matters — ask the human which scenarios are most important to get right. Error handling decisions often require human input. When the correct error behavior is ambiguous, present options: "When a matching engine receives an order for an unknown instrument, it can (1) reject immediately with an error code, (2) queue until the instrument is loaded, or (3) drop silently. Most exchanges reject immediately with a specific reason code. I recommend option 1. What fits your requirements?"

**How to present decisions:** For error and recovery flows, present the options with precedent from comparable systems. For ordering and synchronization questions, explain the trade-offs: "Should the session layer wait for the matching engine's response before acknowledging to the client? Synchronous acknowledgment is simpler and guarantees the client knows the outcome immediately, but adds latency. Asynchronous acknowledgment returns faster but the client must handle the possibility of a late reject. Most traditional exchanges use synchronous acknowledgment on the submission path. I recommend synchronous for correctness, with the latency addressed by fast matching."

## 4. Section-by-Section Guidance

### Section 1: Key Scenarios

- **What it captures:** Sequence diagrams for the most architecturally significant flows.
- **How to populate:** For each scenario:
  - State the trigger (what initiates it) and outcome (what the system produces).
  - Draw a Mermaid sequence diagram using building block names as participants.
  - Add notes for timing, ordering, or error handling details.
  - Keep each diagram to 10-15 messages maximum. If it's longer, split into sub-scenarios.
- **How to select scenarios:** Start with the primary happy path (e.g., "order submitted, matched, fill reported"). Add at least one error path (e.g., "order submitted, rejected"). Add any scenario that crosses unusual block boundaries or has complex ordering. Confirm the list with the human.
- **Completeness check:** Every building block appears in at least one scenario. The primary happy path is covered. At least one error path is covered.

### Section 2: Data Flow

- **What it captures:** How data moves through the system for the primary use case, as a flow diagram.
- **How to populate:** Create a Mermaid left-to-right graph showing input → processing stages → output. This is a simplified, high-level view — not every block, just the main pipeline.
- **Completeness check:** The flow covers the most common path from external input to external output.

### Section 3: Error and Recovery Flows

- **What it captures:** How the system handles failure conditions.
- **How to populate:** For each error scenario, document:
  - **Condition:** What goes wrong (e.g., downstream block unavailable, invalid input, internal invariant violation).
  - **Detection:** How the system detects it (e.g., timeout, validation check, exception).
  - **Recovery:** What happens next (e.g., reject to client, retry, circuit break, failover).
  When the recovery behavior is unclear, present options with recommendations from comparable systems.
- **Completeness check:** At minimum, cover: invalid input, component failure, and resource exhaustion. Each error has all three elements (condition, detection, recovery).

## 5. Quality Criteria

- [ ] Every building block from the building block view appears in at least one scenario
- [ ] Sequence diagrams use building block names as participants — no undefined participants
- [ ] The primary happy path is fully illustrated
- [ ] At least one error/recovery flow is documented
- [ ] Diagrams are readable — no more than 10-15 messages per diagram
- [ ] Data flow diagram covers the main pipeline from input to output
- [ ] Error recovery actions are specific — not "handle the error" but "reject with code X"

## 6. Common Pitfalls

- **Too many scenarios:** 3-6 is the sweet spot. More than that and the document becomes a specification, not an architecture view. Save detailed flows for feature design documents.
- **Scenarios that don't match the blocks:** If a sequence diagram references a component that isn't in the building block view, either the block is missing or the scenario is wrong. Fix the inconsistency.
- **Missing error paths:** It's tempting to only show happy paths. But error handling is architecturally significant — it determines where validation happens, how errors propagate, and what the client sees.
- **Over-detailed diagrams:** A sequence diagram with 30 messages is unreadable. Break it into sub-scenarios or zoom in to the architecturally interesting part.
- **Confusing runtime with deployment:** This document shows how blocks interact logically. Whether they're in the same process or across a network is a deployment concern.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Tech concurrency agent | Threading and message flow patterns | Section 1 (sequence diagrams) |
| Tech serialization agent | Messages exchanged between blocks | Section 1 (message types) |
| Feature design agents | Canonical flows to reference and extend | Sections 1, 3 |
| Deployment view agent | Runtime assumptions to validate against topology | Section 2 |
| Synthesis agent | Scenarios to cross-check against building blocks | All sections |
