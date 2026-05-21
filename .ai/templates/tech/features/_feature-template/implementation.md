# Feature {NNN} — {Feature Name}: Implementation Design

> Implementation-level design across modules.
> Reference: [system feature design](../../../system/features/{NNN}-{name}/design.md)

---

## 1. Module Impact

| Module | Changes | New Classes / Interfaces |
|--------|---------|------------------------|
| {module} | {What changes} | {New types introduced} |

## 2. API Changes

### {Module}

| Type | Name | Change |
|------|------|--------|
| {Interface / Class} | {Name} | {New / Modified — description} |

## 3. Implementation Details

### {Module}: {Change Description}

{Detailed design for this module's changes. Include method signatures, data flow, and key algorithms.}

### {Module}: {Change Description}

{Detailed design.}

## 4. Configuration

| Property | Type | Default | Module | Description |
|----------|------|---------|--------|-------------|
| {property} | {type} | {default} | {module} | {what it controls} |

## 5. Migration / Rollout

<!-- If this feature requires data migration, feature flags, or phased rollout. -->

- {Step 1}
- {Step 2}

## 6. Dependencies on Other Features

| Feature | Dependency Type | Notes |
|---------|----------------|-------|
| [{NNN}](relative path) | {Requires / Extends / Conflicts} | {Details} |
