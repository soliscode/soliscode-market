# HOWTO: Persistence

> Guide for the agent responsible for populating [persistence.md](persistence.md).

---

## 1. Purpose

Maps system-level data durability requirements to concrete storage engines, schemas, migration strategies, recovery protocols, and caching. Defines how state is persisted, recovered after crashes, and cached for performance.

**Consumers:** Module design agents use storage abstractions in their designs. The assembly-and-config agent wires storage engines. The test infrastructure agent creates test storage configurations. The traceability agent verifies durability quality requirements are addressed.

## 2. Inputs

| Input | Source | Why Needed |
|-------|--------|-----------|
| Domain model | `system/domain-model.md` | Entities that need persistence |
| Quality requirements | `system/quality-requirements.md` | Durability and recovery guarantees |
| Solution strategy | `system/solution-strategy.md` | Persistence approach (event sourcing, snapshots, RDBMS) |
| Tech stack | `tech/reference/tech-stack.md` | Storage technologies (Chronicle Queue, RDBMS, etc.) |
| Deployment view | `system/deployment-view.md` | Storage location and replication requirements |
| System ADRs | `system/decisions/*.md` | Persistence-related architectural decisions |
| Human designer | Conversation | Recovery requirements, snapshot strategy |

## 3. Process

1. **Identify what persists.** From the domain model, determine which data needs durable storage. Not everything does — transient session state may live only in memory.
2. **Map data to storage engines.** Assign each persistent data type to a storage engine from the tech stack. Consider the access pattern: append-only logs, random access, key-value lookup.
3. **Define schemas.** For each store, define the field layout. For append-only logs, this is the message format. For databases, this is the table schema.
4. **Design the migration strategy.** How are schema changes applied? Versioned scripts, automatic migration tools, or manual processes?
5. **Design recovery.** Define the crash recovery protocol: what's replayed, what's rebuilt, and in what order.
6. **Define caching.** For data that's read frequently but changes rarely, define caching strategy.

**When to involve the human designer:** Persistence architecture decisions (event sourcing vs. CRUD, snapshot frequency) are significant. Present options with trade-offs.

**How to present decisions:** "For the command log, the options are: (1) Chronicle Queue — append-only, memory-mapped, zero-GC, designed for exactly this use case. Used by LMAX and most Java-based trading systems. (2) Kafka — distributed, replicated, excellent for multi-consumer scenarios but adds deployment complexity. (3) Custom file-based log — maximum control but significant development effort. Given the tech stack already includes Chronicle Queue and the system runs as a single process, I recommend Chronicle Queue for the command log. It provides persistence with zero-allocation writes, which aligns with our hot-path constraints."

## 4. Section-by-Section Guidance

### Section 1: Storage Architecture

- **What it captures:** Each persistent data type with its storage engine and durability guarantee.
- **How to populate:** For each type of persistent data (command log, snapshots, reference data, audit records), specify the storage engine, durability level (synchronous, async, periodic), and any notes on access patterns. Derive from the domain model (what needs to persist) and the quality requirements (what durability level). When durability levels could vary, recommend based on criticality: "The command log must be synchronously durable — every command persisted before acknowledgement. Audit records can be async — eventual consistency is acceptable. Snapshots are periodic — taken every N commands."
- **Completeness check:** Every entity from the domain model that requires persistence has a storage assignment. Durability levels are specified.

### Section 2: Schema

- **What it captures:** Per-store field definitions.
- **How to populate:** For append-only logs, the schema is the serialized message layout — reference the serialization document. For databases, define table schemas with columns, types, and indices. When index choices could go multiple ways, recommend: "The order audit table needs lookup by OrderId (primary key) and by timestamp range (for reporting). I recommend a B-tree index on OrderId and a secondary index on timestamp. Most audit systems index by both."
- **Completeness check:** Every store from Section 1 has a schema. Indexed fields are identified.

### Section 3: Migrations

- **What it captures:** How schema changes are applied.
- **How to populate:** For databases, recommend versioned migration scripts. For append-only logs, schema evolution follows the serialization versioning rules. When the tech stack includes a migration tool, reference it: "Database migrations use Flyway with versioned SQL scripts in `src/main/resources/db/migration/`. Naming convention: `V{NNN}__{description}.sql`. Rollback policy: forward-only — destructive rollback scripts are not used. This is the standard Flyway approach."
- **Completeness check:** Every store with a schema has a migration strategy. The strategy handles both forward migration and rollback (or explicitly states rollback is not supported).

### Section 4: Recovery

- **What it captures:** Crash recovery protocol and snapshot strategy.
- **How to populate:** Define the step-by-step recovery process. Common pattern for event-sourced systems: (1) load the latest snapshot, (2) replay the command log from the snapshot's position, (3) rebuild in-memory state, (4) resume processing. For each step, specify what happens and how long it takes. For snapshots, define the trigger, format, and retention. Recommend based on comparable systems: "Most trading systems snapshot every 100,000 commands and retain the last 3 snapshots. Recovery replays from the latest snapshot, which limits replay time to the interval between snapshots. I recommend this approach."
- **Completeness check:** Recovery steps cover the full path from crash to operational. Snapshot trigger, format, and retention are specified.

### Section 5: Caching

- **What it captures:** Caches with scope, eviction, and consistency strategy.
- **How to populate:** Identify data that benefits from caching: reference data (instruments, participants) that changes rarely but is read on every operation. For each cache, specify scope (per-thread, shared), eviction (LRU, TTL, manual invalidation), and consistency (how staleness is handled). For hot-path caches, note allocation behavior: "Instrument cache: per-thread copy, no eviction (instruments are loaded at startup and rarely change). Invalidated by admin command. No allocation on cache reads — instruments are stored as pre-allocated objects."
- **Completeness check:** Every frequently-read, rarely-changed data set has a caching strategy. Cache consistency is addressed.

## 5. Quality Criteria

- [ ] Every entity requiring persistence has a storage assignment
- [ ] Durability levels match quality requirements
- [ ] Schemas are defined for every store
- [ ] Migration strategy is specified for schema-bearing stores
- [ ] Recovery protocol covers the full crash-to-operational path
- [ ] Snapshot strategy specifies trigger, format, and retention
- [ ] Caches have scope, eviction, and consistency strategies
- [ ] Hot-path storage operations are allocation-free where required

## 6. Common Pitfalls

- **Persisting everything:** Not all data needs durable storage. Transient session state, in-memory caches, and derived data can be rebuilt from the durable source. Only persist data that can't be reconstructed.
- **Missing recovery testing:** A recovery protocol that's never tested is wishful thinking. Note that recovery tests should be part of the integration test suite.
- **Snapshot-less recovery:** Without snapshots, crash recovery replays the entire command log from the beginning. For a system with millions of commands, this could take hours. Define snapshots early.
- **Cache consistency gaps:** If cached data becomes stale and the system doesn't detect it, operations use outdated information. Define how staleness is detected and handled.
- **Synchronous writes on the hot path:** Synchronous disk writes add latency. If the hot path requires durability, use memory-mapped files (Chronicle Queue) or batched async writes with group commit.

## 7. Downstream Consumers

| Consumer | What They Need | Critical Sections |
|----------|---------------|-------------------|
| Module design agents | Storage abstractions and cache interfaces | Sections 1, 5 |
| Assembly-and-config agent | Storage engine initialization and configuration | Sections 1, 3 |
| Test infrastructure agent | Test storage configuration and in-memory alternatives | Sections 1, 5 |
| Traceability agent | Durability quality requirement coverage | All sections |
| Concurrency agent | Storage threading contracts | Section 1 |
