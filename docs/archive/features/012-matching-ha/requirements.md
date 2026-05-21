# Feature 012 — Matching Layer High Availability: Requirements

> See [../../system/architecture.md](../../system/architecture.md) §3.9 for the full three-phase rolling update sequence diagrams.
> See [../../system/decisions/010-sequencer.md](../../system/decisions/010-sequencer.md) and [../../system/decisions/011-lease-management.md](../../system/decisions/011-lease-management.md) for architectural rationale.
> Related persistence requirements (crash recovery, warm standby tailing): [../009-persistence/requirements.md](../009-persistence/requirements.md) §P-11..P-14.

---

## Warm Standby (Topology B/C)

| ID | Requirement |
|----|-------------|
| HA-01 | In Topology B/C, both primary and standby matching processes continuously tail the same sequencer log via `SequencerLogTransport`; the standby maintains a complete, up-to-date order book but routes all produced events to a null sink until it acquires the matching-layer lease |
| HA-02 | The standby matching process pre-establishes outbound `Transport<MatchingEvent>` connections to all session layer endpoints at startup; on lease acquisition no connection setup is required and event routing begins immediately |
| HA-03 | Stop orders whose trigger condition is met while the process is in standby role are held in `TRIGGERED_PENDING` state; on lease acquisition the new primary submits synthetic commands for all `TRIGGERED_PENDING` stops before processing further sequencer log entries; duplicate synthetic commands are made idempotent by the `OrderManager` state machine |
| HA-04 | Standby lag (distance behind the primary in the sequencer log) is continuously monitored and exposed as a metric; an alertable threshold is configurable |

---

## Rolling Update — Planned Handoff (operator-initiated, zero client interruption)

| ID | Requirement |
|----|-------------|
| RU-01 | Before a planned handoff can be initiated, a warm standby must be running and confirmed to be within the configured lag bound of the primary; the operator tooling must not allow handoff if the standby is absent or lagging beyond the bound |
| RU-02 | On planned handoff, the primary fully processes all cascading stop triggers from commands at or before the handoff sequence N; no `TRIGGERED_PENDING` stops remain in the stop list when the lease is released |
| RU-03 | The primary releases the lease at sequence N atomically with respect to the sequencer log; the standby acquires the lease and begins producing events from N+1; no sequence number is skipped and no event is double-produced |
| RU-04 | After lease release, the old primary shuts down cleanly; the operator deploys the updated binary; the updated process starts, loads the latest snapshot, replays the sequencer log, pre-establishes outbound connections, and registers as the new standby — re-entering steady-state warm-standby operation |
| RU-05 | The session layer and all FIX client connections remain intact throughout a planned update; no FIX Logout is sent and no sequence number reset is required |

---

## Rolling Update — Unplanned Failover (primary crash)

| ID | Requirement |
|----|-------------|
| RU-06 | When the primary crashes, the etcd lease TTL bounds the time before the standby detects expiry and acquires the lease; during this window the sequencer continues accepting and logging commands, which accumulate in the log |
| RU-07 | On lease acquisition after primary crash, the standby submits synthetic commands for any stops in `TRIGGERED_PENDING` state before processing further sequencer log entries; these submissions are idempotent if the crashed primary had already submitted them |
| RU-08 | FIX clients detect the primary crash via TCP disconnect; they reconnect and complete FIX sequence number resynchronisation via standard `ResendRequest` / `SequenceReset` exchange; no order state is lost |
| RU-09 | After the failed primary is repaired or replaced, the operator deploys it as a new standby; the system returns to warm-standby steady state without requiring a second disruption |

---

## Rolling Update — Sequencer

| ID | Requirement |
|----|-------------|
| RU-10 | The sequencer itself may be updated via an active-passive failover; the passive sequencer standby reads `SequenceNumberStore` to determine the last assigned sequence number and resumes appending from N+1 |
| RU-11 | During sequencer failover, the matching layer (primary and standby) continues tailing from its last confirmed log position; commands accumulate in the log during the brief sequencer gap and are applied in order when the new sequencer resumes |
