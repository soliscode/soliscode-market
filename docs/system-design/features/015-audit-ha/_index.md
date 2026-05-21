# docs/features/015-audit-ha/

Audit layer high availability: watermark-driven catch-up from the durable matching-layer event log; no lease, no warm standby, no quiescence gating required.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Rules AHA-01..AHA-08 (watermark-based catch-up, AuditEventLogWatermark persistence, event log retention floor, gap detection and alerting, planned restart with minimal gap, multi-shard handling); 8 acceptance criteria |
| [design.md](design.md) | Scope; derivation notes (no warm standby rationale, gap detection); normal-operation tailing; crash and planned restart catch-up sequence; retention-floor enforcement |
