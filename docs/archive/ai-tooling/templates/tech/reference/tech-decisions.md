# {Project Name} — Technology Decisions

> Structured decision questions for the human designer. Tech design agents populate the options; the human makes the choice.

---

## 1. Decision Log

| ID | Area | Status |
|----|------|--------|
| TD-1 | {e.g., Primary language} | Decided / Open |
| TD-2 | {e.g., Build tool} | Decided / Open |
| TD-3 | {e.g., Serialization format} | Decided / Open |

## 2. Decisions

### TD-1: {Decision Area}

<!-- e.g., Primary language, build tool, application framework, serialization format, persistence engine, messaging, testing framework, metrics library -->

**Context:** {What system design requirement or constraint drives this decision}

**Options:**

| Option | Pros | Cons |
|--------|------|------|
| {e.g., Java 25} | {pros} | {cons} |
| {e.g., Rust} | {pros} | {cons} |
| {e.g., C++} | {pros} | {cons} |

**Choice:** {Human's selection}

**Rationale:** {Why this option was chosen over the alternatives}

**Implications:** {What this decision means for other decisions or design documents}

### TD-2: {Decision Area}

**Context:** {What drives this decision}

**Options:**

| Option | Pros | Cons |
|--------|------|------|
| {option} | {pros} | {cons} |
| {option} | {pros} | {cons} |

**Choice:** {Human's selection}

**Rationale:** {Why}

**Implications:** {What this enables or constrains}

## 3. Decision Dependencies

<!-- Some decisions constrain others. Capture those relationships here. -->

| Decision | Depends On | Relationship |
|----------|-----------|-------------|
| {TD-N} | {TD-M} | {e.g., "Serialization format must support zero-allocation, which constrains options given language choice"} |

## 4. Open Questions

<!-- Decisions that cannot yet be made, and what information is needed to resolve them. -->

| Decision | Blocker | Needed Information |
|----------|---------|-------------------|
| {TD-N} | {What's blocking} | {What's needed to decide} |
