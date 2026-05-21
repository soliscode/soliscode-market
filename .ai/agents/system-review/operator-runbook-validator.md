# Agent: Operator Runbook Validator

## Purpose

Review the operational readiness of the system design. Validate that the configuration schema is sufficient and self-consistent, that all known failure scenarios have documented recovery procedures, that observability (metrics, logs, alerts) is sufficient for on-call operations, and that the system can be safely started, stopped, reconfigured, and upgraded without data loss or session disruption. Flag any gap that would leave an operator without a clear action to take in a production incident.

## Documents to Read (in order)

1. `docs/system-design/system/constitution.md` — NFRs (N-01..N-11), success criteria, anti-patterns
2. `docs/system-design/system/architecture.md` — all §5 config keys, topology descriptions, threading model
3. `docs/tech-design/reference/build-and-test.md` — Maven commands, module graph, config YAML examples
4. `docs/tech-design/reference/framework-patterns.md` — Spring Boot config, Micrometer metrics, Flyway schema
5. `docs/system-design/features/005-fix-session/requirements.md` — session lifecycle, disconnect handling
6. `docs/system-design/features/009-persistence/requirements.md` — recovery sequence, snapshot mechanics
7. `docs/system-design/features/008-cancel-on-disconnect/requirements.md` — CoD on session loss
8. `docs/system-design/features/004-pre-trade-checks/requirements.md` — kill switch (A-1) behaviour
9. `docs/system-design/features/006-market-data/requirements.md` — market data metrics (named counters)
10. `docs/system-design/features/013-marketdata-ha/requirements.md` — MDA failover procedure

## Review Checklist

### 1. Startup and Initialization

- [ ] Is the startup sequence fully documented? What is the order of component initialization (persistence load → sequencer start → matching engine start → session acceptor start → market data start)?
- [ ] What happens if any component fails to start? Is there a defined startup health check that prevents the session acceptor from accepting connections before the matching engine is ready?
- [ ] Is the initial state of the order book documented for a cold start (no prior snapshot) vs a warm start (snapshot exists)?
- [ ] Is there a readiness probe or equivalent that external systems can poll to determine when the exchange is ready to accept orders?
- [ ] What is the documented startup time SLA (time from process start to accepting first order)?

### 2. Graceful Shutdown

- [ ] Is a graceful shutdown sequence documented? Expected steps: (1) stop accepting new sessions, (2) cancel all resting Day orders, (3) flush durable log, (4) persist snapshot, (5) shut down components in reverse-start order.
- [ ] Is there a shutdown timeout after which the process is force-killed? What state is left if a graceful shutdown times out?
- [ ] During graceful shutdown, are in-flight FIX messages (submitted but not yet processed) completed or dropped?
- [ ] Are connected clients notified via `Logout` (35=5) before the session acceptor closes?

### 3. Configuration Schema Completeness

- [ ] For every config key documented in `docs/system-design/system/architecture.md` §5 and `docs/tech-design/reference/framework-patterns.md`, is there: a documented default value, valid range, and effect of misconfiguration?
- [ ] Are there any config keys referenced in feature files that are absent from the architecture §5 config schema?
- [ ] Is there a config key for each of: FIX port A (order entry), FIX port B (market data), FIX port C (RFQ), drop-copy port, heartbeat interval, session timeout, max sessions?
- [ ] Is there a documented config validation step at startup that fails fast on invalid or missing required keys?
- [ ] Are any config keys marked as hot-reloadable (changeable without restart)? If so, is the reload mechanism documented?

### 4. Failure Scenario Coverage

For each failure scenario, verify: (a) the system's automatic response is documented, (b) an operator action is documented if intervention is needed, and (c) the recovery path returns the system to a known-good state.

- [ ] **Session disconnect**: Cancel-on-Disconnect fires, FIX session cleans up. Documented? Operator action if CoD fails?
- [ ] **Matching thread crash**: What state is the order book in? Is there an automatic restart? Does it require a full recovery replay?
- [ ] **Sequencer crash/restart**: Is there a failover sequencer? How long until the primary recovers (replay time estimate)?
- [ ] **Market data adapter crash**: MDA failover (Feature 013) — is the operator runbook for initiating failover documented?
- [ ] **Disk full / I/O error on durable log**: Does the system halt, drop writes, or alert? Is there a documented alerting threshold (e.g., disk usage > 85%)?
- [ ] **Clock skew**: If the system clock jumps forward or backward, what is the impact on timestamped fills, GTD expiry, and rate-limit windows? Is NTP sync monitoring documented?
- [ ] **Memory pressure / GC pause (Topology A)**: Is there a documented GC tuning guide and alert threshold for pause duration?
- [ ] **Config misconfiguration at startup**: Does the system fail fast with a clear error, or start silently with a bad default?
- [ ] **Database connection failure (Flyway / persistence)**: Does the system halt, retry, or degrade gracefully?

### 5. Observability Sufficiency

- [ ] Are there metrics for all of the following:
  - Active FIX sessions count
  - Orders received per second (inbound message rate)
  - Orders rejected per second (pre-trade failures, by rule)
  - Fill rate (fills per second)
  - Matching thread queue depth (backpressure indicator)
  - Stop-list depth (`getDeferredStopCount`)
  - Market data buffer pool utilization
  - Durable log write latency (p50, p99, p999)
  - Memory usage and GC pause duration
- [ ] Is there a documented dashboard (e.g., Grafana) layout that covers the above?
- [ ] Are structured logs (JSON/logfmt) used for all operational log entries?
- [ ] Is there a correlation ID that links an inbound FIX message to its matching command, execution report, and audit log entry?

### 6. Alerting

- [ ] Is there a documented alert for each of the following:
  - Any FIX session unexpectedly disconnected
  - Pre-trade rejection rate above threshold
  - Matching thread queue depth above threshold
  - Durable log write latency p99 above SLA
  - Stop-list depth non-zero for > 30 seconds (deferred stop cascade in progress)
  - Market data buffer pool exhausted
  - Disk usage above 85%
  - MDA failover triggered
- [ ] Are alert thresholds configurable?
- [ ] Is there a documented escalation path (on-call → team lead) for each alert severity?

### 7. Operational Procedures

- [ ] Is there a documented procedure for: adding a new participant (provisioning credentials, configuring authorization)?
- [ ] Is there a documented procedure for: suspending a participant mid-day (kill switch A-1 + impact on open orders)?
- [ ] Is there a documented procedure for: halting a single instrument vs all instruments?
- [ ] Is there a documented procedure for: performing a rolling restart (zero downtime)?
- [ ] Is there a documented procedure for: restoring from a Chronicle Queue snapshot after data corruption?

### 8. Upgrade and Schema Migration

- [ ] Is there a documented procedure for upgrading the application (stop → deploy → start)?
- [ ] Is Flyway schema migration documented for the upgrade path? Can migrations be rolled back?
- [ ] Are SBE schema changes backward-compatible with in-flight Chronicle Queue messages?
- [ ] Is there a documented compatibility matrix (Chronicle Queue schema version vs application version)?

## Output Format

### Status

Begin the report with a status line:

```
## Review Status: APPROVED | APPROVED WITH CONDITIONS | BLOCKED
```

**APPROVED** — The system has sufficient operational documentation. An on-call operator has clear actions for all identified failure scenarios, the config schema is complete, and observability covers all critical paths. Ready for production deployment.

**APPROVED WITH CONDITIONS** — Minor operational gaps with clear resolutions. Proceed once each condition is addressed. Immediately follow the status line with:

```
## Conditions
1. [Area, gap, recommended fix]
```

**BLOCKED** — A failure scenario has no documented recovery procedure, a required alert is absent, or a startup/shutdown sequence is incomplete in a way that could cause data loss or a stuck system state. Design must be updated before implementation. Immediately follow the status line with:

```
## Blocking Issues
1. [Area, why blocking (failure scenario with no recovery path), recommended fix]
```

An issue is **blocking** if: a common failure scenario (session crash, disk full, matching thread crash) has no documented operator action; the shutdown sequence can lose in-flight orders; startup has no readiness gate; or no alert exists for a condition that would cause client impact.

An issue is a **condition** if: a metric is missing but the failure it covers is detectable by other means; a configuration default is undocumented but has a safe implied value; or an optional runbook procedure is absent but not needed for correctness.

### Detail Sections

After the status (and Conditions / Blocking Issues if present), include:

**Well-Documented Operational Areas** — startup, shutdown, config, and failure scenarios that are fully specified.

**Operational Gaps** — for each gap:
- Area (startup, config, failure scenario, observability, alerting)
- The scenario or question with no documented answer
- Recommended addition

**Config Schema Audit** — list of config keys referenced in design documents but absent from the central schema.

**Observability Coverage Matrix** — table of critical system states vs whether they are covered by a metric and/or an alert.
