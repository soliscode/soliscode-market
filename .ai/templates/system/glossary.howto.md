# HOWTO: Glossary

> Guide for the agent responsible for populating [glossary.md](glossary.md).

---

## 1. Purpose

Defines the ubiquitous language for the project. Every term used in design documents and code should have a single, precise definition here.

**Consumers:** All design agents (system and tech) use this as the authoritative source for terminology. Code gen agents use it to validate naming in generated code. Human reviewers use it to resolve ambiguity.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Domain terms introduced in project scope |
| Context and scope | `system/context-and-scope.md` | Actor names, external system names |
| Domain model | `system/domain-model.md` | Entity names, state names, value object names |
| API contracts | `system/api-contracts.md` | Message names, field names, protocol terms |
| Human designer | Conversation | Clarification on ambiguous terms, preferred terminology |

## 3. Process

1. **Scan all existing system design documents.** Extract every noun that names a domain concept, actor, message, state, or component. Collect them into a candidate list.
2. **Identify ambiguous terms.** Look for terms used with different meanings in different documents, or terms that could be confused with common English words.
3. **Populate the glossary table.** One row per term, alphabetically sorted. Each definition should be precise enough that two people reading it would understand the same thing. Derive definitions from how the term is used in existing documents.
4. **Cross-reference.** Verify that every entity in the domain model, every actor in context-and-scope, and every message in API contracts has a glossary entry.
5. **Validate.** Read each definition and check: would someone unfamiliar with this project understand the term from this definition alone?

**When to involve the human designer:** Only ask the human when a term is genuinely ambiguous — used with different meanings in different documents, or where no existing document provides enough context to write a precise definition. Do not ask the human to review or approve routine definitions that are clearly derivable from existing documents.

**How to present decisions:** When a term is ambiguous, present the conflicting usages, explain what the term typically means in comparable systems (e.g., "in most electronic trading systems, 'fill' refers to..."), and recommend a definition. The human should be able to confirm or adjust, not define from scratch.

## 4. Section-by-Section Guidance

### The Term Table

- **What it captures:** Every domain-specific term used in the project, with a precise definition.
- **How to populate:** Derive terms from existing documents. Ask the human to confirm or refine definitions. Do not invent terms — only capture terms that appear in the design.
- **Completeness check:** Every named entity, actor, message type, state, and component has an entry. No document uses a domain term that is absent from the glossary.

**What makes a good definition:**
- Specific to this project, not a generic dictionary definition
- States what the term *is*, not what it *does* (save behavior for the domain model)
- Distinguishes the term from similar concepts (e.g., "Order" vs. "Trade" vs. "Fill")

**Examples of good vs. bad definitions:**

| Term | Bad | Good |
|------|-----|------|
| Order | A request to buy or sell | A participant's instruction to buy or sell a specific quantity of an instrument at a specified price (limit) or at the best available price (market). Identified by a unique OrderId assigned at entry. |
| Fill | When an order gets matched | A partial or complete execution of an order, produced when the matching engine pairs a resting order with an incoming aggressor. Each fill records the matched quantity and price. |

## 5. Quality Criteria

- [ ] Every entity in `domain-model.md` has a glossary entry
- [ ] Every actor in `context-and-scope.md` has a glossary entry
- [ ] Every message type in `api-contracts.md` has a glossary entry
- [ ] No two terms have overlapping or contradictory definitions
- [ ] Terms are sorted alphabetically
- [ ] Each definition is self-contained — no forward references to other glossary terms without those terms also being defined

## 6. Common Pitfalls

- **Too generic:** Definitions like "a type of message" don't help. Be specific to the project.
- **Missing terms:** Easy to forget terms that feel obvious (e.g., "Instrument", "Session", "Participant"). If it appears in more than one design document, it needs a glossary entry.
- **Inconsistent naming:** If the domain model calls it "OrderBook" but the API contracts call it "Book", the glossary should pick one and note the alias.
- **Mixing definition with behavior:** The glossary says what something *is*. How it behaves belongs in the domain model or component docs.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| All system design agents | Consistent terminology when writing other documents | Full term table |
| Tech design agents | Naming guidance for classes, methods, and variables | Full term table |
| Code gen agents | Exact names to use in generated code | Full term table |
| System synthesis agent | Reference for checking terminology consistency across documents | Full term table |
