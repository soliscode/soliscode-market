# HOWTO: Context and Scope

> Guide for the agent responsible for populating [context-and-scope.md](context-and-scope.md).

---

## 1. Purpose

Defines the system boundary — what is inside, what is outside, who interacts with it, and through what interfaces. This is the first document most other agents read to understand the landscape.

**Consumers:** Every downstream design agent uses this to understand who the system talks to and what it is responsible for. The domain model agent derives entities from actor interactions. The building block agent maps external integrations to internal components. The API contracts agent derives messages from actor-system interactions.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Scope boundaries and excluded capabilities |
| Human designer | Conversation | System purpose, actor identification, integration details |
| Existing documentation | Project briefs, RFPs, etc. | Context about the problem domain |

## 3. Process

1. **Start with the system description.** Ask the human to describe the system in one paragraph — what it does, who it serves, and where it fits. If the human gives a long answer, distill it to the essentials.
2. **Identify actors.** Extract every person or system that sends data to or receives data from the system. Classify each as Human or System. For each, describe *what* they do (not *how*).
3. **Identify external integrations.** For each actor, determine the direction (inbound, outbound, bidirectional) and the protocol or interface type. Don't commit to specific wire protocols here — stay at the logical level (e.g., "order submission interface" not "FIX 4.4 TCP socket").
4. **Draw the context diagram.** Create a Mermaid C4 Level 1 diagram showing the system in the center, actors around it, and labeled edges for interactions. Keep it simple — this diagram should fit on one screen.
5. **Define boundaries.** Pull scope from `goals-and-constraints.md` and restate it as in-scope / out-of-scope lists specific to system responsibility (not feature scope — that's in goals-and-constraints).

**When to involve the human designer:** Actor identification often requires domain expertise. Present your best guess of the actor list (derived from goals-and-constraints and any existing documentation), then ask the human to confirm, add missing actors, or remove incorrect ones. For ambiguous boundaries (e.g., "does the system manage user accounts or does an external system?"), present the options:

**How to present decisions:** When an actor or boundary is ambiguous, explain what comparable systems typically do. For example: "Most electronic trading platforms treat participant onboarding as an external administrative system, not part of the matching engine. I recommend keeping it out of scope. Should I proceed with that, or is onboarding in scope for this system?"

## 4. Section-by-Section Guidance

### Section 1: System Context

- **What it captures:** A one-paragraph description of the system and its place in the world.
- **How to populate:** Draft from goals-and-constraints, then refine with the human. Focus on *what* the system is, not *how* it works.
- **Completeness check:** A reader unfamiliar with the project should understand what the system does and why it exists from this paragraph alone.

### Section 2: Actors

- **What it captures:** Every entity (human or system) that interacts with the system.
- **How to populate:** Derive candidate actors from goals-and-constraints (who benefits from the goals?) and any feature requirements. Present the list to the human for validation. For each actor, write a description focused on their role, not their implementation.
- **Completeness check:** Every interaction the system supports has an actor on the other end. No orphan actors (actors listed but never referenced in integrations or features).

### Section 3: External Integrations

- **What it captures:** Protocols and data flows between actors and the system.
- **How to populate:** For each actor, identify what data flows in each direction. Stay at the logical level. When the protocol is unclear, present options with recommendations: "Trading systems typically expose order entry via a standard protocol like FIX, a proprietary binary API, or a REST API. FIX is the industry standard for institutional markets. I recommend FIX unless there's a reason to diverge."
- **Completeness check:** Every actor has at least one integration entry. Direction and protocol are specified for each.

### Section 4: Context Diagram

- **What it captures:** Visual representation of Section 2 and 3.
- **How to populate:** Mechanical — translate the actor and integration tables into a Mermaid graph. Keep labels short. Do not add internal details — this is a black-box view.
- **Completeness check:** Diagram matches the tables exactly. Every actor and integration appears.

### Section 5: Boundaries

- **What it captures:** Explicit in-scope and out-of-scope responsibilities.
- **How to populate:** Pull from goals-and-constraints scope section and reframe as system responsibilities. Add any boundary decisions made during actor identification. When boundaries are ambiguous, present both options with a recommendation: "User authentication could be handled internally or delegated to an external identity provider. Most modern systems delegate authentication to a dedicated service. I recommend external delegation unless this system has unique authentication requirements."
- **Completeness check:** Every out-of-scope item names who *does* handle it, or states it is not needed.

## 5. Quality Criteria

- [ ] System context paragraph is understandable without reading any other document
- [ ] Every actor has a type (Human/System) and a description
- [ ] Every integration has a direction and logical protocol
- [ ] Context diagram matches the actor and integration tables
- [ ] In-scope and out-of-scope lists are mutually exclusive and collectively exhaustive for the boundaries discussed
- [ ] No implementation details — protocols are logical, not specific technologies

## 6. Common Pitfalls

- **Too many actors:** If you have more than 8-10 actors, some may be sub-types of the same actor. Consolidate where the interaction pattern is the same (e.g., "Market Participant" rather than "Broker", "Dealer", "Market Maker" individually — unless they have genuinely different interactions).
- **Premature protocol commitment:** Saying "FIX 4.4 over TCP" is too specific. Say "order submission protocol" and let the solution strategy and tech design choose the specific protocol.
- **Missing the system's own outputs:** Actors include consumers of the system's outputs (e.g., market data consumers, audit systems), not just those who send input.
- **Confusing system scope with feature scope:** This document defines what the *system* is responsible for, not which features are in v1. A capability can be in-scope for the system but deferred to a later version.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Domain model agent | Actor types to derive entities and messages | Sections 2, 3 |
| Building block agent | External integrations to map to internal components | Sections 3, 5 |
| API contracts agent | Actor interactions to derive message types | Sections 2, 3 |
| Quality requirements agent | System scope to bound quality scenarios | Section 5 |
| Security agent | Trust boundaries implied by actor types | Sections 2, 3, 5 |
| Glossary agent | Actor names and integration terms to define | Sections 2, 3 |
