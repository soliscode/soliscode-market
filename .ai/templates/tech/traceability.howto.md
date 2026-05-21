# HOWTO: Traceability

> Guide for the agent responsible for populating [traceability.md](traceability.md).

---

## 1. Purpose

Verifies that every element in the system (tech-neutral) design has a corresponding element in the tech (tech-aware) design. This is the completeness gate between phase 2 and phase 3 — if something is missing here, it will be missing from the generated code.

**Consumers:** Implementation planning agents use the coverage summary to determine readiness for code generation. The tech synthesis agent uses it to identify gaps. Human reviewers use it as a checklist before approving the transition to implementation.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Quality requirements | `system/quality-requirements.md` | Source list of quality scenarios to trace |
| Domain model | `system/domain-model.md` | Source list of entities, enums, state machines |
| API contracts | `system/api-contracts.md` | Source list of messages and operations |
| Feature requirements | `system/features/*/requirements.md` | Source list of features and their requirements |
| Building block view | `system/building-block-view.md` | Source list of building blocks and interfaces |
| All tech design docs | `tech/**/*.md` | Target documents to trace into |
| Module designs | `tech/modules/*.md` | Where entities and blocks map to classes |
| Interface catalog | `tech/interface-catalog.md` | Where cross-module interfaces are defined |
| Feature tech designs | `tech/features/*/implementation.md` | Where features map to tech tasks |

## 3. Process

1. **Build the source inventory.** Read each system design document and extract a flat list of traceable items:
   - From `quality-requirements.md`: each quality scenario (Q-1, Q-2, ...)
   - From `domain-model.md`: each entity, each enum, each state machine
   - From `api-contracts.md`: each inbound message, each outbound message
   - From `features/*/requirements.md`: each feature and its acceptance criteria
   - From `building-block-view.md`: each building block and each interface between blocks

2. **Search the tech design for each item.** For every source item, find the tech document, class, module, or cross-cutting mechanism that realizes it. Be thorough — an item might be addressed in a module design, a cross-cutting concern document, or a feature implementation design.

3. **Classify coverage.** For each item:
   - **Covered**: a clear, specific tech element addresses this item
   - **Partial**: the tech addresses part of it but not all (note what's missing)
   - **Missing**: no tech element addresses this item

4. **Populate the tables.** Fill in each section with the source items and their tech mappings. Use the exact IDs and names from the source documents — do not paraphrase.

5. **Compute the coverage summary.** Count items in each category and calculate percentages. Be honest — a partial is not a covered.

6. **Identify and list open gaps.** For every Partial or Missing item, create an entry in the Open Gaps table with a proposed resolution (add to tech design, defer with justification, or determine it's not needed).

7. **Do not ask the human during initial population.** This is a mechanical verification — read both sides and report what you find. Present the completed traceability document to the human only after it's fully populated, so they can see the full picture and make decisions about gaps.

## 4. Section-by-Section Guidance

### Section 1: Quality Requirements Traceability

- **What it captures:** Each quality scenario mapped to the tech mechanism that addresses it.
- **How to populate:** Read each Q-N scenario from `quality-requirements.md`. Search tech docs for the tactic or mechanism that addresses it. Common locations: `cross-cutting/concurrency.md` (for latency/throughput), `cross-cutting/persistence.md` (for durability), `cross-cutting/observability.md` (for monitoring), module designs (for component-specific quality attributes).
- **Completeness check:** Every Q-N has a row. No row has "Status: Missing" without an entry in Open Gaps.

### Section 2: Domain Model Traceability

- **What it captures:** Each entity, enum, and state machine mapped to its tech class and module.
- **How to populate:** Read `domain-model.md` entities. For each, search module designs (`tech/modules/*/module-design.md`) for the techementing class. Check `coding-conventions.md` for naming patterns that might help locate the tech class.
- **Completeness check:** Every entity has an tech class. Every enum has a tech type. Every state machine has an tech class managing transitions. Field counts should roughly match (tech may add internal fields, but should not drop system-level fields).

### Section 3: API Contract Traceability

- **What it captures:** Each message mapped to its codec and handler.
- **How to populate:** Read `api-contracts.md` messages. For each, find the codec in `cross-cutting/serialization.md` or the relevant module design, and the handler in the module that processes it. The field mapping subsection is only needed if tech field names or types differ from the system-level definitions — skip it if they match exactly.
- **Completeness check:** Every inbound message has a codec and a handler. Every outbound message has a codec and a producer.

### Section 4: Feature Traceability

- **What it captures:** Each feature's requirements mapped to tech feature design.
- **How to populate:** For each feature folder in `system/features/`, check that a corresponding folder exists in `tech/features/`. Then drill into the requirement-level detail: for each acceptance criterion in `requirements.md`, find the tech task or class that addresses it.
- **Completeness check:** Every feature has a tech design. Every acceptance criterion traces to an tech element.

### Section 5: Building Block Traceability

- **What it captures:** Each building block mapped to its tech module, and each inter-block interface mapped to its tech realization.
- **How to populate:** Read `building-block-view.md` blocks. Map each to a module in `tech/modules/`. For interfaces between blocks, check `tech/interface-catalog.md` for the concrete interface definition.
- **Completeness check:** Every block maps to a module. Every inter-block interface has an entry in the interface catalog.

### Section 6: Coverage Summary

- **What it captures:** Rollup counts and percentages across all categories.
- **How to populate:** Count the rows in each section. Tally Covered, Partial, and Missing. Calculate percentage as `Covered / Total * 100`. Do not count Partial as Covered.
- **Completeness check:** The numbers add up. The overall percentage accurately reflects the state of the tech design.

## 5. Quality Criteria

- [ ] Every traceable item from every system design document has a row in the appropriate section
- [ ] IDs and names match exactly between system and traceability documents (no paraphrasing)
- [ ] Every "Partial" or "Missing" item has an entry in Open Gaps with a proposed resolution
- [ ] Coverage summary numbers are accurate and add up
- [ ] No tech element is claimed to cover a system item without a specific reference (class name, document section, or mechanism)
- [ ] Field mapping section is populated only where tech diverges from system — not redundantly

## 6. Common Pitfalls

- **Claiming coverage without specifics:** "Addressed in module-matching" is not traceable. Name the class, the method, or the config property.
- **Counting partial as covered:** If the tech handles the happy path but not the edge cases from the system requirements, that's Partial, not Covered.
- **Missing indirect coverage:** A quality requirement might be addressed by a cross-cutting concern (e.g., concurrency model) rather than a specific module. Search broadly.
- **Outdated after design changes:** If a system or tech document is updated after traceability was written, the traceability becomes stale. Note the review date and flag when upstream docs have changed.
- **Inventing tech elements:** If the tech design doesn't address a system element, report it as Missing. Don't invent a tech mapping that doesn't exist in the actual tech documents.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Implementation planning agent | Overall coverage percentage to assess readiness | Section 6 (Coverage Summary) |
| Tech synthesis agent | Gap list to drive design completion | Section 6 (Open Gaps) |
| Human reviewer | Full traceability for sign-off before code gen | All sections |
| Change management | Baseline to compare against after design changes | All sections |
