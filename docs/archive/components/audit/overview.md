# Component: Audit (market-audit)

> Off-critical-path trade recording and audit log writing. Never blocks or slows the matching thread. In Topology B/C, tails the matching-layer event log directly — the authoritative audit source per P-04 — with a durable watermark that ensures no fill record is lost across restarts.

## Responsibilities

- In Topology B/C: tail the matching-layer Chronicle Queue event log via one independent tailer per shard; maintain a durable watermark per shard; catch up from watermark on restart
- In Topology A: drain an in-memory queue from the matching layer
- Write fill records (both sides of each trade) to a log file or output stream
- Bridge to the async logging infrastructure for significant events

## Component Breakdown

| Component | Responsibility |
|-----------|---------------|
| `AuditEventConsumer` | In Topology B/C: tails Chronicle Queue event log per shard via independent tailer; in Topology A: drains in-memory `SpscArrayQueue`; never touches the matching thread |
| `AuditEventLogWatermark` | In Topology B/C: reads/writes durable watermark recording last event log position successfully committed to the trade record, per matching shard; used to resume on restart |
| `TradeRecordWriter` | Writes fill records (both counterparties) to a log file or output stream; fully asynchronous |

## Key Classes

See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) §2 (market-audit).

## Isolation Guarantee

The audit layer is a consumer of events only; it cannot affect the matching hot path. The event log (Chronicle Queue) is the authoritative audit source — it buffers all events during any audit process downtime. On restart, the audit layer catches up from its watermark before entering live-tail mode; no fills are silently omitted.
