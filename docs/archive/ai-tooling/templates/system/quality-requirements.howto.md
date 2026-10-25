# HOWTO: Quality Requirements

> Guide for the agent responsible for populating [quality-requirements.md](quality-requirements.md).

---

## 1. Purpose

Translates the goals and constraints from `goals-and-constraints.md` into measurable quality scenarios using the Source-Stimulus-Environment-Response-Measure format. These scenarios become the acceptance criteria for the architecture itself — if the system satisfies all quality scenarios, it meets its non-functional requirements.

**Consumers:** The solution strategy agent selects architectural tactics to address these scenarios. The tech design agents (concurrency, persistence, observability) use them to justify specific technology and pattern choices. The traceability agent verifies every scenario has an tech mechanism.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Goals and constraints | `system/goals-and-constraints.md` | Raw goals and constraints to formalize as scenarios |
| Context and scope | `system/context-and-scope.md` | Actors and integrations that generate stimuli |
| Human designer | Conversation | Priority ranking, threshold values, environment assumptions |

## 3. Process

1. **Extract quality-relevant goals.** Read `goals-and-constraints.md` and identify every goal or constraint that implies a measurable quality attribute — performance, reliability, scalability, availability, security, maintainability, etc.
2. **Draft the overview table.** List each quality attribute with an ID (Q-1, Q-2, ...), a priority (Must/Should/Could), and a one-line summary. Present to the human for priority confirmation.
3. **Write quality scenarios.** For each Q-N, expand into the Source-Stimulus-Environment-Response-Measure table. Derive sources from actors in `context-and-scope.md`. Derive stimuli from the interactions those actors perform. Measures must be specific numbers.
4. **Define success criteria.** For each scenario, write a corresponding success criterion with a concrete verification method (benchmark, test, review).
5. **Validate with the human.** Present the complete set and ask if any scenarios are missing, any thresholds are wrong, or any priorities need adjustment.

**When to involve the human designer:** Threshold values (latency targets, throughput minimums, availability percentages) almost always require human input. Do not guess. When presenting options, anchor with comparable systems: "Most CLOB matching engines target p99 latency under 10 microseconds for a single match. High-frequency trading venues aim for sub-microsecond. A mid-tier institutional platform typically targets 50-100 microseconds. What range is appropriate for this system?"

**How to present decisions:** When multiple quality attributes conflict (e.g., latency vs. durability), present the trade-off explicitly: "Writing every order to durable storage before matching adds 5-50 microseconds of latency. The alternative is to match first and log asynchronously, which gives lower latency but risks losing the last few orders on crash. Most production exchanges use synchronous write-ahead logging and accept the latency cost. I recommend synchronous durability. Which approach fits your requirements?"

## 4. Section-by-Section Guidance

### Section 1: Quality Attribute Overview

- **What it captures:** Summary table of all quality attributes with IDs and priorities.
- **How to populate:** Derive attributes from goals-and-constraints. Map each goal to a standard quality attribute (ISO 25010 is a useful checklist: performance efficiency, reliability, security, maintainability, compatibility, usability, portability, functional suitability). Not every attribute applies — only include those implied by the goals. Ask the human to confirm priorities.
- **Completeness check:** Every performance-related goal has a quality attribute. Every constraint that implies a quality concern has a corresponding attribute.

### Section 2: Quality Scenarios

- **What it captures:** Detailed Source-Stimulus-Environment-Response-Measure for each quality attribute.
- **How to populate:** For each Q-N:
  - **Source:** Who or what triggers the scenario? Derive from actors in context-and-scope.
  - **Stimulus:** What event or condition? Derive from the goal (e.g., "10,000 orders per second" → stimulus is "sustained order flow at 10,000 orders/sec").
  - **Environment:** What system state? Typically "normal operation" or "peak load" or "after failure."
  - **Response:** What the system does — not "be fast" but "processes each order and produces a fill or reject."
  - **Measure:** A specific number with a unit. This is where the human must weigh in. Present comparable system benchmarks as anchors.
- **Completeness check:** Every cell is filled. Measures are specific numbers, not qualitative ("fast", "reliable").

### Section 3: Success Criteria

- **What it captures:** Verifiable criteria derived from the quality scenarios.
- **How to populate:** For each Q-N, write a criterion that an automated test, benchmark, or review could verify. Specify the verification method. For performance scenarios, the method is typically a benchmark; for reliability, it might be a chaos test; for maintainability, it might be a code review checklist.
- **Completeness check:** Every Q-N has at least one success criterion. Every criterion names a verification method.

## 5. Quality Criteria

- [ ] Every goal or constraint with quality implications has a corresponding Q-N scenario
- [ ] Every scenario has all five elements filled in (Source, Stimulus, Environment, Response, Measure)
- [ ] Every Measure is a specific number with a unit — no qualitative measures
- [ ] Priorities (Must/Should/Could) are confirmed by the human
- [ ] Success criteria are verifiable — each names a method
- [ ] No two scenarios contradict each other
- [ ] Scenarios cover both normal and degraded/failure environments where relevant

## 6. Common Pitfalls

- **Qualitative measures:** "The system should respond quickly" is not a quality scenario. Push for numbers. If the human doesn't know, offer benchmarks from comparable systems.
- **Missing the degraded case:** Most systems only specify quality under normal conditions. Ask: "What should happen when the system is under 2x expected load? 5x? When a dependency fails?" These are separate scenarios.
- **Confusing quality requirements with functional requirements:** "The system must match orders" is functional. "The system must match orders within 100 microseconds p99" is a quality requirement. This document captures the latter.
- **Too many Must priorities:** If everything is Must, nothing is — the design has no flexibility. Push back if more than 60% of scenarios are Must. Present the trade-off: "If latency, throughput, and durability are all Must at their stated levels, the design space is very constrained. Which would you relax first if forced to choose?"
- **Single-point measures:** Latency should be specified as a percentile (p50, p99, p999), not an average. Throughput should specify sustained vs. burst. Availability should specify the measurement window.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Solution strategy agent | Quality scenarios to select architectural tactics | Sections 1, 2 |
| Building block agent | Quality attributes to assign to components | Sections 1, 2 |
| Tech concurrency agent | Latency and throughput targets | Section 2 (performance scenarios) |
| Tech persistence agent | Durability and recovery requirements | Section 2 (reliability scenarios) |
| Tech observability agent | Monitoring and diagnosis requirements | Section 2 (operability scenarios) |
| Traceability agent | Complete list of scenarios to verify tech coverage | All sections |
| Synthesis agent | Scenarios to cross-check against solution strategy | All sections |
