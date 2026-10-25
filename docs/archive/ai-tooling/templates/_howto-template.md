# HOWTO: {Template Name}

> Guide for the agent responsible for populating [{template-file.md}]({path}).

---

## 1. Purpose

{What this document is for — one or two sentences.}

**Consumers:** {Who reads this document and why — other agents, human reviewers, code gen agents, etc.}

## 2. Inputs

<!-- Documents and information the agent must read before starting. -->

| Input | Source | Why Needed |
|-------|--------|-----------|
| {document or information} | {path or "ask human"} | {What it provides for this template} |

## 3. Process

<!-- Step-by-step instructions for populating the template. -->

1. **Read inputs.** {Which documents to read and what to extract from each.}
2. **Populate sections.** {Section-by-section guidance — what goes where, what to derive vs. ask.}
3. **Cross-reference.** {What to verify against other documents for consistency.}
4. **Validate.** {How to check completeness and correctness before finishing.}

**When to involve the human designer:** Only escalate to the human when the answer is not obvious from the inputs or when there are multiple valid approaches with meaningful trade-offs. If the right answer is clear from existing documents, make the call and move on. Do not ask the human to validate routine elements — only involve them when a decision heavily impacts the design.

**How to present decisions:** When asking the human to decide, present the options clearly, explain what comparable systems typically do, and make a specific recommendation with reasoning. The human should be able to say "yes, go with your recommendation" or pick an alternative — not puzzle through the trade-offs from scratch.

## 4. Section-by-Section Guidance

### Section N: {Section Name}

- **What it captures:** {description}
- **How to populate:** {specific instructions — derive from X, ask human about Y}
- **Completeness check:** {how to know this section is done}

## 5. Quality Criteria

<!-- How to know the document is complete and correct. -->

- [ ] {Criterion 1 — e.g., "Every entity in the domain model has at least one field defined"}
- [ ] {Criterion 2}
- [ ] {Criterion 3}

## 6. Common Pitfalls

- {Pitfall 1: what goes wrong and how to avoid it}
- {Pitfall 2}

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| {Agent or phase} | {What they extract from this document} | {Which sections matter most} |
