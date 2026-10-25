# {Project Name} — Persistence

> Schema, migrations, storage engine, and caching strategy.

---

## 1. Storage Architecture

| Data | Storage Engine | Durability | Notes |
|------|---------------|-----------|-------|
| {e.g., Command log} | {e.g., Chronicle Queue} | {Synchronous / Async} | {Details} |
| {e.g., Snapshots} | {e.g., File-based} | {Periodic} | {Details} |
| {e.g., Reference data} | {e.g., RDBMS} | {Transactional} | {Details} |

## 2. Schema

### {Store Name}

| Field | Type | Indexed? | Description |
|-------|------|----------|-------------|
| {field} | {type} | Yes/No | {purpose} |

## 3. Migrations

| Strategy | Tool | Notes |
|----------|------|-------|
| {e.g., Versioned scripts} | {e.g., Flyway} | {Naming convention, rollback policy} |

## 4. Recovery

### Crash Recovery Protocol

1. {Step 1, e.g., "Replay command log from last snapshot"}
2. {Step 2, e.g., "Rebuild in-memory state"}
3. {Step 3, e.g., "Resume processing"}

### Snapshot Strategy

| Trigger | Format | Retention |
|---------|--------|-----------|
| {e.g., Every N commands} | {e.g., Binary dump} | {e.g., Keep last 3} |

## 5. Caching

| Cache | Scope | Eviction | Consistency |
|-------|-------|----------|------------|
| {cache name} | {Per-thread / Shared} | {LRU / TTL / Manual} | {How staleness is handled} |
