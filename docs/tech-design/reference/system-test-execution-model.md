# System-Test Parallel Execution Model

> Scope: how the `market-system-tests` suite runs under parallel forks, the
> supported CI invocation, and the harness mechanisms behind it. Origin: T-0129
> (Artio migration + per-class-green suite), T-0139 (full-suite parallelism
> hardening — thread-leak fix, idle-poller backoff, lease pool). Builds on
> T-0047/T-0053 (shared Aeron bundle) and T-0063 (per-fork port sub-ranges).
>
> **Current status:** the suite is fast (~12-16 min) and free of the
> `DUPLICATE_SESSION` / hang classes, but is **not yet 100% reliably green** —
> a residual ~11-14 market-data failures remain under the default fork config,
> caused by a market-data subscribe/delivery race surfaced (not caused) by
> contention. That work is tracked as a separate market-data feature (see
> [§4 Known residual](#4-known-residual--market-data-subscribedelivery-race)).

System tests run a full Spring Boot market application per context and drive it
over the Artio FIX wire. They are excluded from `mvn test` at the root and run
in a dedicated stage.

## Supported CI invocation

```bash
# 1. Install the reactor so the system tests run against the built jars.
#    (jacoco check is skipped here only; coverage gating runs in its own stage.)
mvn -DskipTests -DskipITs -Dskip.system.tests=true -Djacoco.check.skip=true install

# 2. Run the full system-test suite.
mvn -pl market-system-tests test -Dskip.system.tests=false -Djacoco.check.skip=true
```

Re-run step 1 after **any** change to a production module or to
`market-test-support`, because the suite loads the installed jars, not the
reactor's freshly-compiled classes.

The surefire configuration lives in
[`market-system-tests/pom.xml`](../../../market-system-tests/pom.xml):

| Setting | Value | Why |
|---------|-------|-----|
| `forkCount` | `2` | Two JVMs run test classes in parallel. On the reference 6-physical-core machine this saturates without oversubscribing. |
| `reuseForks` | `true` | Each fork keeps its JVM (and Spring test-context cache) warm across its batch of classes — Topology A classes share one `topology-a` context instead of paying a full Spring boot per class. |
| `runOrder` | `alphabetical` | Clusters same-bucket Topology C classes so the shared Aeron `MediaDriver` bundle is reused (T-0047/T-0053). |
| `rerunFailingTestsCount` | `2` | Bounded backstop for scheduling jitter (see §3). |
| `argLine` poll-idle props | see §2 | Idle-poller backoff under parallelism. |

> **Do not** switch to `forkCount=1 reuseForks=false` — it hangs for hours on a
> MediaDriver liveness race when the embedded driver is relaunched per
> sequential JVM (documented in the pom T-0053 comment).

## 1. Session-CompID collisions — eliminated by the member-ID lease pool

Tests historically reused a fixed CompID (`ARTIOCMDCLIENT1`, …). A re-logon then
raced the prior, not-yet-reaped Artio/Aeron session — both within a JVM
(cached-context bucket transitions) and across concurrent forks — producing
`DUPLICATE_SESSION` and `Disconnected before session active`.

[`MemberIdLeasePool`](../../../market-test-support/src/main/java/com/soliscode/market/test/MemberIdLeasePool.java)
leases **monotonic-unique, never-reused** CompIDs, partitioned per fork off
`surefire.forkNumber`, with distinct OE / MD / DC role sub-streams. Because a
CompID is never reused, same-CompID collisions are structurally impossible;
`release()` is a no-op.
[`PooledArtioClientSupport`](../../../market-test-support/src/main/java/com/soliscode/market/test/PooledArtioClientSupport.java)
starts the **cached** per-topology OE/MD clients through it, with a harness-level
fresh-CompID retry (12 attempts / 400 ms) on transient logon failure; OE CompIDs
are registered at runtime via `MembershipService`, MD CompIDs need none.

**Ad-hoc helpers keep fixed YAML CompIDs (deliberate — identity is load-bearing).**
The `additional*` / `fresh*` / drop-copy client helpers were *not* pooled. Their
CompID identity is depended on by tests in ways a leased CompID would break:

- **RFQ dealer routing** — the RFQ engine fans quotes to the *specific
  configured dealer CompID*; a leased CompID is never a registered dealer, so
  quotes are dropped (`no FIX session for target …`).
- **Drop-copy firm filtering** — delivery is firm-scoped and tests assert
  per-firm isolation, so the firm-bearing identity is the test subject.
- **Dynamic-session admin tests** — register a unique-per-test CompID via the
  admin API then connect as *that exact CompID* to prove the runtime-added
  session logs in; pooling would defeat the test.

Because these helpers connect against per-class venues / per-test-unique CompIDs,
they do not collide cross-fork, so leaving them on fixed CompIDs is safe.

## 2. CPU-contention tail — thread-leak fix + idle-poller backoff

Under `reuseForks=true` a fork accumulates cached + (formerly) **leaked** Spring
contexts, each spinning matching / outbound / book-change / sequencer / RFQ /
drop-copy / library / snapshot poll loops. The wake storm oversubscribed the
finite cores and pushed events past their await windows.

**(a) Daemon-thread leak (root cause; fixed).** Two `@Bean` daemon threads had
no `destroyMethod`, so every `@DirtiesContext`- and Topology-C-bundle-torn-down
context **leaked** its thread; thread dumps showed **42 `book-change-consumer` +
18 `rfq-engine` zombies in a single fork** (vs 3-10 for every properly-stopped
thread). Fixed:

- `MarketDataConfiguration.bookChangeConsumer` → `@Bean(destroyMethod = "stop")`
  (the in-process Topology-A/B MD consumer; `running` is `volatile`). The two
  `...Primary...` variants got the same hook.
- `RfqConfiguration.rfqEngineThread` → `@Bean(destroyMethod = "interrupt")`
  (`RfqEngine.run` loops until interrupted; `parkNanos` returns on interrupt).

This cut full-suite wall-clock from ~32 min to ~12 min and removed the
accumulation (verified: 0-1 of each after churn).

**(b) Idle-poller backoff (`PollIdle.Idler`).** The hot-path loops (matching,
outbound, book-change, sink, RFQ-engine, sequencer) call `idle(workCount)` per
iteration: non-zero work resets an idle streak; a sustained zero-work streak
escalates the park from the 50 µs base toward a cap, so a still-live but idle
context stops waking on its tight cadence. **Production is unaffected** —
escalation is gated on `market.poll.idle.park.max.nanos > 0`, set only in the
test argLine; production runs `market.poll.idle.park=false` (busy-spin) with the
cap unset, so the idler returns its exact prior behaviour.

| System property (test argLine) | Value | Meaning |
|--------------------------------|-------|---------|
| `market.poll.idle.park` | `true` | Hot-path `Idler` parks instead of busy-spinning. |
| `market.poll.idle.park.nanos` | `50000` (default) | Hot-path base park. |
| `market.poll.idle.park.max.nanos` | `5000000` | Backoff cap (5 ms). `0`/unset disables escalation. |
| `market.poll.idle.backoff.threshold` | `256` (default) | Consecutive idle cycles before escalation begins. |
| `market.artio.session.library-poll-idle-ms` | `1` | Session library poller base park (test). |
| `market.artio.market-data.library-poll-idle-ms` | `1` | MD library poller base park (test). |

> **Dead end (do not retry):** applying backoff to the Artio *library* pollers /
> RFQ-response poller / drop-copy consumer **regressed** the suite (~2× wall-clock,
> more failures). `library.poll() == 0` is the *normal* state of a connected
> session, so backing off on it starves inbound/outbound delivery rather than
> quieting a genuinely idle context. The backoff is hot-path-loops-only.

## 3. `rerunFailingTestsCount` backstop

`rerunFailingTestsCount=2` re-runs only failed method(s) — absorbs a rare
scheduling spike without masking real breaks (a genuine break fails all
attempts). It does **not** cover the §4 residual (those fail all attempts).

## 4. Known residual — market-data subscribe/delivery race

A reproducible ~11-14 market-data failures remain under the default fork config
(`No snapshot with N bids/M asks within PT20S`). Diagnosis (T-0139):

- The order **rests** (ExecReport acked) and the FIX MD writer is **not**
  dropping frames (no overflow/backpressure), yet the MD client receives only
  the initial (empty) snapshot and never one reflecting the order.
- Root cause is a **concurrency race in the subscribe ↔ order ↔ snapshot-delivery
  interplay** under contention (e.g. `onBookChanged` dispatching before the
  subscription is registered → zero subscribers → no send; racing the
  initial-snapshot drain). It is *surfaced* by contention, not caused by it.
- **Landed here:** the initial-snapshot drain now reads depth through the
  seq-lock-consistent `DepthCacheSnapshotProvider`
  ([`MdFixAcceptorBridge`](../../../market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/MdFixAcceptorBridge.java)),
  fixing a genuine cross-thread torn/stale-read bug — but not the race above.

The full fix (consistent subscribe-time capture or eventually-consistent
periodic refresh + MD sequencing, made configurable per simulated venue) is a
market-data feature, **not** test-infra; it is filed separately. A blanket
periodic 35=W refresh is *not* a valid quick fix — it breaks the sequence-exact
`MarketDataIncrementalSystemTest` assertions.

## Composed prior fixes (do not regress)

- **T-0047 / T-0053** — shared Aeron `MediaDriver` bundle reused across
  same-bucket Topology C classes; `clientLivenessTimeoutNs` and
  `publicationUnblockTimeoutNs` configured coherently.
- **T-0063** — per-fork port sub-ranges keyed off `surefire.forkNumber`.
- **T-0384** — the sub-ranges start at 10000 (1000 ports a fork, at most 10 forks: 10000–19999), below every
  operating system's ephemeral range and below the 21000–29999 that `OrderEntrySessionKeysIT` picks from. At 50000 and up they were inside macOS's, where a listener
  bound to port 0 between a port's reservation and its bind could be given that port: macOS hands
  ephemeral ports out in sequence. A topology C primary binds port 0 twice during its own boot (its
  market-data FIX engine, its event log relay), and so took its own admin HTTP port
  (`PortInUseException`). The allocator's probe also refuses a port that a loopback-only listener holds.
- **T-0129** — `ArtioMarketDataTestClient` clean-logout-await + transient-logon
  retry (backstop beneath the pool's fresh-CompID retry).
