# T-0081 Custom Orchestrator Spike Report

**Date:** 2026-05-13
**Status:** Complete. Recommendation: **go** on the custom venue-specific orchestrator option for T-0080's ADR.

## Goal

Validate the **load-bearing architectural primitive** that makes a single-layer venue-specific custom orchestrator viable for non-stop rolling deploys: **sequence-number-fenced primary→standby handoff**, coordinated with both an etcd-lease-style consensus store *and* the sequencer's monotonic seq-num as a fencing token.

Specifically, the protocol's invariant:

> No item with seq-num ≤ F can be accepted by any process after the new primary has accepted seq-num F+1, where F is the seq-num the old primary actually stopped at.

If the protocol works, single-layer custom is viable. If it doesn't — or requires unbounded complexity to make safe — the recommendation flips back to Nomad raw_exec or systemd + Ansible (T-0080's other serious options).

## What was built

One Maven module (`market-orchestrator`, top-level), `1,195` lines of Java total:

| File | LoC | Purpose |
|---|---:|---|
| `HandoffState.java` | 31 | Enum: `STEADY / DRAINING / AWAITING_REPLAY / PROMOTING / COMPLETE` |
| `HandoffRecord.java` | 37 | Coordinator's authoritative record (epoch, state, primary/standby ids, fence, lease holder) |
| `WorkerReport.java` | 52 | Per-worker snapshot (last accepted seq-num, stopped flag, replayed seq-num, first-accepted-after-promotion) |
| `HandoffStore.java` | 43 | Interface — CAS read/write of the record + modRevision |
| `WorkerReportStore.java` | 22 | Interface — publish + read per-worker reports |
| `SeqNumFencedHandoff.java` | 211 | **The protocol.** Drives `STEADY → DRAINING → AWAITING_REPLAY → PROMOTING → COMPLETE → STEADY`. CAS-against-modRevision on every transition. |
| `EtcdHandoffStore.java` | 118 | Production binding — jetcd CAS on a well-known key. Not exercised by this spike. |
| `EtcdWorkerReportStore.java` | 83 | Production binding — jetcd publish/read. Not exercised by this spike. |
| `InMemoryHandoffStore.java` *(test)* | 68 | Spike substitute — synchronized in-process map with monotonic revision counter |
| `InMemoryWorkerReportStore.java` *(test)* | 42 | Spike substitute — `ConcurrentHashMap` |
| `StandinWorker.java` *(test)* | 193 | In-JVM stand-in for a real venue worker. Submit + log to disk + audit-log + obey drain/promote/fence |
| `SeqNumFencedHandoffIT.java` *(test)* | 295 | The validation harness — 50 trial handoffs, four property assertions |

## What was measured

`SeqNumFencedHandoffIT.fiftyHandoffs_propertiesHold` on dev hardware (same env as T-0071 / T-0072: Darwin 24.6.0, Intel i9-8950HK, OpenJDK 25.0.1, ZGC):

| Property | Threshold | Measured | Verdict |
|---|---|---|---|
| Exactly-once acceptance across both workers | union(W1.log, W2.log) == driver-accepted; no duplicates within either log; no seq-num in both logs | passed: 491 unique acceptances, no duplicates, no cross-worker overlap | ✓ |
| Strictly monotonic seq-num across handoff | for every handoff boundary, new-primary.firstAccepted > old-primary.lastAccepted | passed: every cross-handoff transition `lastSeq_W_old < firstSeq_W_new` (visible in the log — e.g. `W1 stopped at 370 (fence)`, `W2 accepted first seq-num 371`) | ✓ |
| Sub-50 ms submitter-visible pause | `max(t_i − t_{i-1}) < 50 ms` across all 491 consecutive accepts | **10.84 ms** observed maximum (4.6× headroom under the limit) | ✓ |
| Atomic lease+fence transition | `leaseHolder == primaryId` in STEADY/DRAINING/PROMOTING/COMPLETE; `null` in AWAITING_REPLAY | passed: all observed snapshots respect the invariant | ✓ |

Wall-clock runtime: **3.6 s** for the entire 50-handoff IT.

## Wall-clock effort (AI-agent-driven)

The original T-0080 paper estimate projected ~4–8 weeks for "happy path + obvious failures" plus 4–8 weeks of incident-driven hardening. The spike was built in **one session** (sub-day). Effort breakdown:

| Chunk | Wall-clock | LoC | Notes |
|---|---|---:|---|
| Maven scaffolding (root pom + module pom + dirs) | ~10 min | ~120 | Three module attempt first; collapsed to one per user direction |
| `HandoffState`, `HandoffRecord`, `WorkerReport` types | ~5 min | 120 | Records + enum, straightforward |
| First-cut `EtcdHandoffStore` + `SeqNumFencedHandoff` with externally-supplied fence (later revised) | ~15 min | ~300 | TOCTOU race spotted on review — revised |
| Revised protocol: fence discovered from primary's report (no supplier) | ~10 min | -30 net | Cleaner; key correctness win |
| `StandinWorker` with submit-rules + reconcile + observer loop | ~15 min | 193 | Race-on-publish required moving all publishes to the observer tick |
| First IT attempt against Testcontainers etcd | ~10 min | ~310 | Hit a 37-minute Docker daemon hang (see below) |
| Pivot to interface + in-memory substitute (`HandoffStore`, `WorkerReportStore`, two in-memory impls) | ~15 min | +175 | Saved by an explicit user decision to defer real-etcd validation to a separate task (T-0082) |
| IT under in-memory substitute — clean run, all 4 properties green | ~5 min | minor | First green run; no protocol revision needed |
| Spike report (this doc) | ~10 min | 0 | |
| **Total** | **~95 min** | **1,195** | |

## Edge cases hit

1. **TOCTOU on fence supplier.** First-cut design had the coordinator call a `LongSupplier` to obtain the fence value before writing DRAINING. Race: primary could accept a higher seq-num between the supplier call and the DRAINING write, violating the fence. **Fix:** discover the fence from the primary's `lastAcceptedSeqNum` after it has observed DRAINING and reported stopped. Coordinator never pre-commits to a fence value. Documented in `SeqNumFencedHandoff` javadoc.
2. **Publish-ordering race on `WorkerReport`.** `StandinWorker.submit()` and the observer loop both updated the local `AtomicReference<WorkerReport>` and called `reportStore.publish()`. Interleaved publishes could let an earlier-computed value land in etcd after a later-computed one. **Fix:** move all `publish()` calls into the observer loop tick. `submit()` updates the local ref via `AtomicReference.getAndUpdate(UnaryOperator)`; the observer reads the current ref and publishes it every tick. Single publisher per worker — no ordering race.
3. **Testcontainers Docker daemon hang.** First IT run hung 37 minutes in Docker `/ping`. **Fix:** extract `HandoffStore` / `WorkerReportStore` interfaces; use in-memory substitutes in the IT. Real-etcd validation captured as T-0082 (bare-process etcd test harness — needed anyway for T-0079 / T-0076 / future B/C tests).

## Edge cases NOT yet hit (deferred follow-on work)

The spike's validation environment doesn't exercise these. Each is captured with an effort estimate; together they constitute the "incident-driven hardening" phase of any production-bound build.

| Edge case | Effort estimate | Notes |
|---|---|---|
| Real etcd CAS contention under concurrent coordinator races | 1–2 days | T-0082 harness, then a focused test that runs two coordinators against the same record and asserts only one advances per epoch |
| Coordinator crash mid-handoff (e.g. between DRAINING write and primary stop observation) | 2–3 days | Resume logic — next coordinator must read current state and continue from there; existing CAS makes this mostly safe but needs explicit testing |
| Primary crashes during DRAINING (never reaches stopped=true) | 2–3 days | Observer needs to detect via lease-expiry, fall through to a "fence = whatever was last published" path |
| Standby crashes during AWAITING_REPLAY | 2–3 days | Coordinator must time out and either retry with a different standby or surface the failure |
| Slow standby (replay can't reach fence within phase timeout) | 1 day | Already handled in protocol via `phaseTimeout`; needs explicit test |
| Network partition between coordinator and one worker | 3–4 days | Real-etcd watch/lease behavior; not addressable with in-memory substitute |
| Audit-log corruption during shared write | 1–2 days | The spike's two stand-ins write to a shared `audit-log` file; production uses per-process Chronicle Queue with replication — different semantics entirely |
| Realistic Spring Boot DI wiring (config, beans, Actuator integration) | 2–3 days | Coordinator main as a `@SpringBootApplication`; reuse `MarketApplication` patterns |
| Operator CLI (`apply`, `status`, `drain`, `promote`) | 1–2 days | picocli; trivial once the protocol is stable |
| Per-host agent daemon (process supervision) | 4–6 days | The other "Layer 1" piece deferred from spike scope |
| Venue state machine integration (refuse-during-trading, EOD coordination, kill-switch hooks) | 4–6 days | Single-layer's value proposition; design largely scoped in T-0080 already |
| Multi-machine real deployment (distinct hosts, real Aeron / drop-copy) | 6–10 days | Most of this is configuration, not code |
| Observability (logs/metrics fan-out, dashboards, alerts) | 3–5 days | Re-use Micrometer / Logback patterns from `market-app` |

## Revised build-cost estimate for T-0080's ADR

Replace the T-0080 "Custom" row's projected `~4–8 weeks for happy path + 4–8 weeks of hardening`:

- **Protocol primitive (validated in this spike): 1 day, done.**
- **Production-ready coordinator + agent (the items above): ~5–7 weeks for an AI-agent-driven team.** Bounded by the dozen edge cases listed above, most of which are 1–3 days each.
- **Operational maturity (runbooks, dashboards, incident response patterns): ~2–4 weeks** — much of it can be templated from the existing `market-app` observability story.
- **Total: ~8–12 weeks** for a production-grade custom venue-specific orchestrator, starting from this spike's protocol.

This is roughly half the original projection. The biggest unknowns are still the things you can't validate in a spike — real production traffic patterns, real cross-machine network behavior, real 3am incidents.

## Recommendation for T-0080's ADR

**Go** on the custom venue-specific orchestrator option. The load-bearing primitive works. The remaining effort is bounded, well-scoped, and consists of categories that AI agents handle effectively (state machines, RPC plumbing, integration tests). The strategic advantages of single-layer venue-specific (venue-aware preconditions cannot be bypassed; sequencer-fenced handoff; phase-coordinated rolling deploy) are not achievable on top of Nomad or systemd — they require the orchestrator to be the venue layer.

Key risks the ADR should weight against this recommendation:

1. **Operational maturity gap.** Nomad and systemd have accumulated production hardening from real incidents across many operators over years. A custom orchestrator starts that clock at zero. The 5–7 week build estimate assumes the protocol stays this clean under production load; if it doesn't, hardening could double.
2. **3am incident response is unproven for AI agents at venue scale.** Building this is solid agent territory; on-call response to a partition-induced handoff bug during continuous trading is a different problem. The ADR should be explicit about who responds to incidents in the first 12 months.
3. **No community.** When something breaks at 3am, a Nomad operator has a community that's seen similar issues. A custom orchestrator means owning every incident class.

If those risks are weighted against the strategic value of venue-aware single-layer orchestration, the answer plausibly tips either way. The spike's evidence is that **cost is not the deciding factor** — the build is tractable.

## What runs the spike

```bash
mvn -pl market-orchestrator verify \
  -P '!error-prone' \
  -Dcheckstyle.skip=true \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest='DoesNotExist' \
  -Dit.test=SeqNumFencedHandoffIT
```

Runs in 3.6 s. No Docker required.

## What does NOT run yet

- The `EtcdHandoffStore` and `EtcdWorkerReportStore` production bindings — they compile but have no integration test. They are validated under T-0082 once the bare-process etcd test harness exists.
- Any of the deferred-edge-case work listed above.

## Files

- Spike code: `market-orchestrator/src/{main,test}/java/com/soliscode/market/orchestrator/`
- This report: `docs/spikes/T-0081-custom-orchestrator-spike.md`
- Related task: [T-0080](https://gitlab.com/soliscode/soliscode-market/-/issues/80) production-orchestration ADR
- Test-infrastructure follow-on: [T-0082](https://gitlab.com/soliscode/soliscode-market/-/issues/82) bare-process etcd test harness
