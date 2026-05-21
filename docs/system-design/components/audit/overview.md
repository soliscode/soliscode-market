# Audit (market-audit) — Overview

> Responsibilities, boundaries, and interfaces for Audit.

---

## 1. Responsibility

Off-critical-path trade recording and audit log writing. Never blocks or slows the matching thread. In Topology B/C, tails the matching-layer event log directly — the authoritative audit source per P-04 — with a durable watermark that ensures no fill record is lost across restarts.

## 2. Interfaces

### Provided

| Interface | Description |
|-----------|-------------|
| Fill record output | Writes fill records (both sides of each trade) to a log file or output stream |
| Async logging bridge | Bridges to the async logging infrastructure for significant events |

### Consumed

| Interface | Provider | Description |
|-----------|----------|-------------|
| Chronicle Queue event log | Matching layer | In Topology B/C: tails one independent tailer per shard; maintains durable watermark per shard; catches up from watermark on restart |
| In-memory `SpscArrayQueue` | Matching layer | In Topology A: drains events from in-memory queue |

## 3. Boundaries

- **Owns:** Fill record writing, audit event logging, durable watermark per matching shard
- **Does not own:** Matching logic, event production, order book state, FIX session management

## 4. Internal Structure

| Component | Responsibility |
|-----------|---------------|
| `AuditEventConsumer` | In Topology B/C: tails Chronicle Queue event log per shard via independent tailer; in Topology A: drains in-memory `SpscArrayQueue`; never touches the matching thread |
| `AuditEventLogWatermark` | In Topology B/C: reads/writes durable watermark recording last event log position successfully committed to the trade record, per matching shard; used to resume on restart |
| `TradeRecordWriter` | Writes fill records (both counterparties) to a log file or output stream; fully asynchronous |

## 5. Key Invariants

- The audit layer is a consumer of events only; it cannot affect the matching hot path
- The event log (Chronicle Queue) is the authoritative audit source — it buffers all events during any audit process downtime
- On restart, the audit layer catches up from its watermark before entering live-tail mode; no fills are silently omitted

## 6. Dependencies

| Dependency | Type | Notes |
|-----------|------|-------|
| `market-api` | Compile | Domain types and interfaces |
| Chronicle Queue | Runtime | Topology B/C: tails matching-layer event log |

---

**Key Classes:** See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-audit).
