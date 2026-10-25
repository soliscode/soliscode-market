# HOWTO: Building Block View

> Guide for the agent responsible for populating [building-block-view.md](building-block-view.md).

---

## 1. Purpose

Defines the static decomposition of the system into building blocks (components, modules, layers) with their responsibilities, interfaces, and dependency rules. This is the structural backbone of the architecture — it determines what exists, what each piece does, and what may depend on what.

**Consumers:** The runtime view agent uses blocks to define data flows. The component overview and domain model agents drill into individual blocks. The tech module design agent maps blocks to implementation modules. The deployment view agent maps blocks to deployment units. The traceability agent verifies every block has an tech counterpart.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Solution strategy | `system/solution-strategy.md` | Decomposition approach, key decisions, guiding principles |
| Context and scope | `system/context-and-scope.md` | External integrations that require interface blocks |
| Quality requirements | `system/quality-requirements.md` | Quality attributes that influence block boundaries (e.g., isolating hot path) |
| Domain model | `system/domain-model.md` | Entities and aggregates that suggest block boundaries |
| Goals and constraints | `system/goals-and-constraints.md` | Constraints that dictate isolation rules |
| Human designer | Conversation | Block boundary decisions, responsibility assignments |

## 3. Process

1. **Start from the solution strategy.** The decomposition approach in the strategy determines the coarse-grained blocks. If the strategy says "modular monolith with layer isolation," the top-level blocks are the layers/modules.
2. **Identify blocks from responsibilities.** Each block should have a single, clear responsibility. Derive candidate blocks from: domain model aggregates (each aggregate may map to a block), external integrations (each external system needs an adapter block), and cross-cutting concerns (logging, configuration, etc.).
3. **Define interfaces.** For each pair of blocks that need to communicate, define the interface at the providing block. Interfaces are the contracts — they should be described in terms of what data flows, not how.
4. **State dependency rules.** Explicitly state which blocks may depend on which, and which dependencies are forbidden. This is often the most important part of this document — it prevents architectural erosion.
5. **Identify cross-cutting concerns.** List concerns that span multiple blocks and how they are handled (dedicated block, shared library, framework, or convention).
6. **Draw the diagram.** Create a Mermaid diagram showing blocks and their interfaces. Keep it to one level of decomposition — sub-blocks go in component overview documents.

**When to involve the human designer:** Block boundaries are consequential architectural decisions. Present a proposed decomposition derived from the strategy, domain model, and quality requirements, then ask the human to validate. When boundaries are ambiguous (e.g., "should session management and protocol translation be one block or two?"), present both options with trade-offs.

**How to present decisions:** "Session management and protocol translation could be one block (simpler, fewer interfaces) or two blocks (session block is protocol-agnostic, protocol block handles wire format). Most financial systems separate them — the session layer manages connection state while a codec layer handles wire format translation. This allows swapping wire formats without touching session logic. I recommend two blocks. What do you think?"

## 4. Section-by-Section Guidance

### Section 1: Top-Level Decomposition

- **What it captures:** A diagram showing all building blocks and their interfaces.
- **How to populate:** Derive blocks from the solution strategy decomposition approach. Draw a Mermaid diagram with blocks as nodes and interfaces as labeled edges. Keep labels short — details go in Section 2.
- **Completeness check:** Every block defined in Section 2 appears in the diagram. Every edge in the diagram corresponds to an interface in Section 2.

### Section 2: Building Blocks

- **What it captures:** Per-block detail: responsibility, interfaces provided, interfaces consumed, and isolation rules.
- **How to populate:** For each block:
  - **Responsibility:** One sentence stating what this block does. If you need more than one sentence, the block may be doing too much — consider splitting.
  - **Interfaces provided:** What this block exposes to other blocks. Describe in terms of operations and data, not implementation.
  - **Interfaces consumed:** What this block depends on from other blocks.
  - **Isolation rule:** What this block must NOT depend on. This is critical for maintaining architectural integrity. Derive from constraints in goals-and-constraints and guiding principles in solution-strategy.
- **Completeness check:** Every block has all four attributes filled. No block's isolation rule contradicts its consumed interfaces.

### Section 3: Dependency Rules

- **What it captures:** The dependency graph rules — allowed and forbidden dependencies.
- **How to populate:** State both positive rules ("A depends only on B") and negative rules ("C must never depend on D"). Identify where all wiring and injection happens (typically one block, often called "app" or "assembly"). These rules should be enforceable at compile time in the tech design.
- **Completeness check:** Every block is mentioned. The rules form a directed acyclic graph (no circular dependencies). There is a clear "bottom" block with no dependencies and a clear "top" block that wires everything.

### Section 4: Cross-Cutting Concerns

- **What it captures:** Concerns that span multiple blocks and their handling strategy.
- **How to populate:** Common cross-cutting concerns include: logging, configuration, error handling, metrics, security, and transaction management. For each, state whether it is handled by a dedicated block, a shared library, a framework feature, or a convention. When the approach is unclear, present options: "Logging can be handled by (1) a dedicated logging block that other blocks push events to, (2) a shared logging library each block calls directly, or (3) framework-provided logging. Most systems use a shared library for log emission with a separate infrastructure concern for log collection. I recommend a shared logging approach with an off-path collector."
- **Completeness check:** At minimum, logging, configuration, and error handling are addressed.

## 5. Quality Criteria

- [ ] Every block has a single, clear responsibility expressible in one sentence
- [ ] Diagram and block descriptions are consistent — no blocks in one but not the other
- [ ] Dependency rules form a DAG — no circular dependencies
- [ ] Every external integration from context-and-scope maps to an interface on a block
- [ ] Isolation rules are stated as negations ("must never depend on X"), not just positive dependencies
- [ ] Cross-cutting concerns are addressed — at minimum logging, configuration, error handling
- [ ] No implementation details — blocks are described by responsibility and interface, not by class or technology

## 6. Common Pitfalls

- **Too many blocks:** If you have more than 10-12 top-level blocks, the diagram becomes unreadable and the decomposition may be too fine-grained. Consider grouping related blocks.
- **Too few blocks:** If you have fewer than 3 blocks, the decomposition probably isn't capturing real boundaries. Look for responsibilities that should be isolated (e.g., session management vs. business logic).
- **Missing isolation rules:** Listing dependencies without stating what is forbidden is incomplete. The forbidden dependencies are what prevent architectural erosion.
- **Circular dependencies:** If block A depends on B and B depends on A, the boundary is wrong. Extract the shared concern into a third block, or merge A and B.
- **Confusing blocks with deployment units:** A building block is a logical grouping of responsibility. It might deploy as a separate process, a module within a process, or a library. Deployment topology is in the deployment view.
- **Over-specifying interfaces:** At this level, interfaces should describe *what* data flows, not the method signatures. Method signatures belong in the tech design.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Runtime view agent | Blocks and interfaces to build sequence diagrams | Sections 1, 2 |
| Component overview agents | Block responsibilities and boundaries to drill into | Section 2 |
| Component domain model agents | Block scope to extract relevant entities | Section 2 |
| Deployment view agent | Blocks to map to deployment topology | Sections 1, 3 |
| Tech module design agents | Block-to-module mapping | Sections 2, 3 |
| Tech interface catalog agent | Interfaces to realize in code | Section 2 |
| Traceability agent | Complete block list to verify tech coverage | All sections |
| Synthesis agent | Dependency rules to verify consistency | Section 3 |
