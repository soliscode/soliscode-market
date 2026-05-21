# Feature 036 — Production Orchestration

The venue's single-layer custom orchestrator (per ADR-026): a Java artifact in `market-orchestrator` that owns process supervision, multi-machine deploy, service discovery, health monitoring, rolling deploy, failover automation, instrument migration, observability fan-out, secret distribution, and the operational audit trail across the canonical topologies pinned by ADR-027.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Operational rules (ORC, AGT, CRD, MIG, ROLL, OBS, AUD, TOP) and acceptance criteria spanning the orchestrator's responsibilities |
| [design.md](design.md) | Component layout (agent, coordinator, migrator, CLI), etcd schema, state machines, lease integration with Feature 012, per-topology behaviour, observability pipeline, cold-spare session design, test strategy |

**Architectural origin:** [`ADR 026 — Production Orchestration`](../../system/decisions/026-production-orchestration.md). Closely paired with [`ADR 027 — Multi-Machine Deployment Topology`](../../system/decisions/027-multi-machine-deployment-topology.md) and [`ADR 028 — Instrument Migration`](../../system/decisions/028-instrument-migration.md).

**Status:** in progress under BOARD task **T-0080**. ADRs 026 / 027 / 028 landed 2026-05-13; this feature folder begins the operational requirements + design surface that supports the orchestrator's MVP build (revised estimate ~8–12 weeks AI-agent-driven per the T-0081 spike report).

**Cross-cutting impact:**
- New module `market-orchestrator` (already scaffolded by T-0081 spike with the handoff protocol; this feature extends it with agent + coordinator + migrator + CLI).
- New session-layer mode: cold-spare (FIX acceptor unbound; bind on signal) — required for Topology D.
- New per-instrument book snapshot + per-instrument event subscription channel in `market-matching` — required for ADR-028 migration.
- New OSS observability sink: Prometheus + Loki + Grafana — deployment artefacts and dashboards.
- Touches Feature 012 (matching failover lease — orchestrator integrates with it, doesn't replace it), Feature 013 (market-data HA — same lease pattern), Feature 014 (session-layer recovery — orchestrator drives the drain/restart sequence), Feature 015 (config service — orchestrator distributes config snapshots).

**Tracked tasks:**
- T-0080 — this feature's umbrella task.
- T-0081 — closed; load-bearing handoff protocol validated.
- T-0082 — bare-process etcd test harness (prerequisite for IT validation of `EtcdHandoffStore` and the orchestrator's own etcd bindings).
- T-0017 — sparse-instrument engine pool; integrates here as the engine-pool-manager policy component for instrument migration.
- T-0076 — failover RTO measurement; measures the SLOs this feature implements.

**Out of scope:**
- Active-active cross-region (would re-open ADR-010, ADR-025; ADR-027 documents this explicitly).
- Cloud-native deployment (ADR-026 assumes bare-metal / VM colo).
- HSM integration for production keys (this feature uses file-based secrets; HSM is a separate concern).
- RFQ flow migration mid-window (ADR-028 documents this).
