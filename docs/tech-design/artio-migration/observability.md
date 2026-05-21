# Observability — Artio migration

Metric naming, log stream changes, and dashboard transitions across the migration.

## Metric naming convention

Today's QFJ-side metrics live under `market.fix.*`; Artio-side metrics live under `market.artio.*`. Both coexist during the migration window.

### QFJ-side (deprecated; retires at T-0124)

| Metric | Source | Status after migration |
|---|---|---|
| `market.fix.session.logon.count` | `MarketAcceptor` | Retires T-0124 |
| `market.fix.session.message.in.count` | `SessionHandler` | Retires T-0124 |
| `market.fix.session.message.out.count` | `MarketAcceptor` | Retires T-0124 |
| `market.fix.session.send.latency.{p50,p99}` | `MdFixWriter` | Retires T-0121 (MD side); T-0124 (rest) |
| `market.fix.session.disconnect.count` | `CancelOnDisconnectHandler` | Retires T-0124 |

### Artio-side (lands T-0120 onward)

| Metric | Source | Lands at |
|---|---|---|
| `market.artio.engine.session.active.count` | Artio engine | T-0120 |
| `market.artio.engine.session.logon.count` | Artio engine | T-0120 |
| `market.artio.session.message.in.count` | Artio session handler | T-0121 (MD); T-0123 (session) |
| `market.artio.session.message.out.count` | Artio session handler | T-0121 (MD); T-0123 (session) |
| `market.artio.session.send.latency.{p50,p99}` | Artio session library | T-0121 (MD); T-0123 (session) |
| `market.artio.archive.replay.lag` | Aeron Archive | T-0123 |
| `market.aeron.driver.subscriber.bytes` | Aeron Media Driver | T-0120 |
| `market.aeron.driver.publisher.bytes` | Aeron Media Driver | T-0120 |

Operators see both metric trees during the migration window. After T-0124, only the `market.artio.*` tree is live.

## Log streams

- **QFJ session log**: today's `quickfix.log` (configured via QFJ `SessionSettings`). Retires at T-0124.
- **Artio engine log**: `logs/artio-engine.log` (configurable via `market.artio.log-directory`). Lands at T-0120.
- **Aeron driver log**: `logs/aeron-driver.log` (configurable similarly). Lands at T-0120.

Dual logging during the migration window — operators set up log shipping for both. Document the transition in the operator runbook before T-0124.

## Dashboards

The venue's monitoring stack (Prometheus + Grafana per current operational profile) needs dashboard updates for each migration phase:

- **T-0120** — add Aeron Media Driver health panel (publisher/subscriber bytes, error counts).
- **T-0121** — add MD-side Artio panel (logon count, message rates, send latency p99). Keep the QFJ-MD panel side-by-side until T-0122 retires it.
- **T-0123** — add OE/Admin/DropCopy Artio panels; add Aeron Archive replay-lag panel for HA-topology. Retire QFJ-side OE/Admin/DropCopy panels.
- **T-0124** — retire all `market.fix.*` panels; cleanup.

Dashboard definitions live in the ops repository (out-of-tree for this venue). The migration tasks update them in lockstep with code, not as a separate workstream — each phase's tech-design doc references the dashboard updates as part of the acceptance.

## Failover-event observability

Today's failover model (cold restart with log replay, Feature 014) emits log lines but no first-class metric. After T-0123:

- **Failover-initiated event**: emitted by `ArtioWarmStandbyConfiguration` on Library `release` + `acquire`.
- **Failover RTO histogram**: `market.artio.failover.rto.{p50,p99,max}` — time from primary kill to first message served by standby.
- **Participant-reconnect counter**: should always be **zero** under warm-standby; any non-zero value indicates a virtual-IP failover bug.

The HA-topology smoke test (`ArtioWarmStandbySystemTest`) asserts the participant-reconnect counter stays zero through a full failover cycle.

## Migration-window alerts

During the window between T-0121 close and T-0123 close, both engines run. Alerts to add:

- **Dual-engine consistency**: if `market.artio.session.message.out.count` diverges from `market.fix.session.message.out.count` by more than 1% over a 5-minute window, raise an alert. Indicates the migrated path is dropping messages.
- **Aeron Media Driver health**: any `aeron.driver.error.count > 0` over 1 minute = pager-worthy.
- **MD-subscriber connection count**: should match the QFJ baseline within `±1`. Larger gaps mean the migrated acceptor is rejecting subscribers the QFJ side accepted (or vice versa) — investigate.

After T-0123 closes, only the Artio-side alerts remain. The dual-engine consistency alert retires.
