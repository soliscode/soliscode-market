# docs/features/009-persistence/

Durable persistence and crash recovery: command/event log, snapshots, watermarks, and replay on startup.

| File | Contents |
|------|----------|
| [requirements.md](requirements.md) | Rules P-01..P-18: command log durability, event log durability, snapshot, watermark, audit segment retention guard (P-07a), recovery replay, SequenceNumberStore format (P-12), topology B/C only, recovery time bound, dedup guard (P-17d), Topology C event log relay (P-18); 47 ACs |
| [design.md](design.md) | Chronicle Queue configuration and fsync policy; command log and event log lifecycle; session OrderContext log format; snapshot file format and trigger; recovery orchestration; RecoveryHealthIndicator integration; Topology A no-op confirmation |
