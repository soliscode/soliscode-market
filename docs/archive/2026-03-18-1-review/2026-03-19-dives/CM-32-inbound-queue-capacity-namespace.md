# CM-32 Dive: Config Key Inconsistency — inbound-queue-capacity Namespace

> Date: 2026-03-20
> Source: docs/tech-design/synthesis.md (2026-03-19 second pass)
> Severity: Tier 1 — Must Fix Before Implementation

---

## 1. Issue Statement (as recorded in synthesis)

`build-and-test.md` §3 queue sizing table and `framework-patterns.md` §3 JCTools
patterns use the config key `market.transport.inbound-queue-capacity` for the MPSC
inbound queue that feeds the sequencer. `market-sequencer.md` uses
`market.sequencer.inbound-queue-capacity` for what appears to be the same queue.
The synthesis recommends adopting `market.sequencer.inbound-queue-capacity` and
updating `build-and-test.md` and `framework-patterns.md` to match.

---

## 2. Actual State (re-read 2026-03-20)

**The synthesis conducted an incomplete search.** After a full scan of all
tech-design and system-design documents, the actual distribution is:

### Documents using `market.transport.inbound-queue-capacity`

| File | Location | Form |
|------|----------|------|
| `docs/system-design/system/architecture.md` | config schema table | explicit key |
| `docs/tech-design/concurrency.md` | config key table | explicit key |
| `docs/tech-design/reference/build-and-test.md` | queue sizing table | explicit key |
| `docs/tech-design/reference/framework-patterns.md` | JCTools code comment | explicit key |
| `docs/tech-design/reference/java-conventions.md` | inbound-queue-full note | explicit key |
| `docs/tech-design/integration-tests.md` | YAML test config | `transport.inbound-queue-capacity:` |
| `docs/tech-design/modules/market-session-tests.md` | YAML test config | `transport.inbound-queue-capacity:` |
| `docs/tech-design/modules/market-app-tests.md` | YAML test config | `transport.inbound-queue-capacity:` |
| `docs/tech-design/features/001-clob-matching-engine-tests.md` | YAML test config | `transport.inbound-queue-capacity:` |

**Total: 9 references** (5 explicit key references + 4 YAML config examples).

### Documents using `market.sequencer.inbound-queue-capacity`

| File | Location | Form |
|------|----------|------|
| `docs/tech-design/modules/market-sequencer.md` | config table | explicit key |

**Total: 1 reference.**

### Conclusion

The synthesis recommendation was **reversed**: `market.sequencer.inbound-queue-capacity`
is the outlier with 1 reference. `market.transport.inbound-queue-capacity` is the
dominant form with 9 references — including the language-agnostic architecture.md,
the concurrency design, and all four YAML test configurations. The correct fix is
to update `market-sequencer.md` (1 change), not to update the 9 other documents.

---

## 3. Deep Explanation of the Issue

### 3.1 What the Queue Is

The `MpscArrayQueue<MatchingCommand>` is the inbound command queue that sits
between multiple QFJ session threads (writers) and the `SequencerProcessor`
(sole reader). In Topology A (single-process), the queue is allocated by
`InProcessTransport` and drained by `SequencerProcessor`. In Topology B/C,
this in-process MPSC queue is local to the sequencer process; the network
transport delivers commands from the remote session process to the sequencer
process via socket, where they are enqueued into the same MPSC structure.

The queue sits at the boundary between the transport layer and the sequencer
layer. Both layers have a legitimate claim to "own" its configuration namespace.

### 3.2 Why `market.transport.*` Is Correct

Four independent lines of evidence all point to `market.transport.*`:

**1. Paired key symmetry.** The outbound queue (matching → session, one per
session) is universally configured as `market.transport.outbound-queue-capacity`
across all documents. Both queues are JCTools queue infrastructure; placing
one under `transport` and one under `sequencer` would break the symmetry of
the pair. Keeping both under `transport` is internally consistent:

```
market.transport.inbound-queue-capacity   ← MPSC session→sequencer
market.transport.outbound-queue-capacity  ← SPSC matching→session (per session)
```

**2. Spring Boot YAML binding.** All four YAML test configurations nest the
capacity under the `transport:` key, confirming the intended `MarketProperties`
structure:

```yaml
market:
  transport:
    type: IN_PROCESS
    inbound-queue-capacity: 128    # market.transport.inbound-queue-capacity
    outbound-queue-capacity: 64    # market.transport.outbound-queue-capacity
```

If `market.sequencer.inbound-queue-capacity` were the correct key, the YAML
would need to nest under `sequencer:`, which is inconsistent with all test
configurations. The test YAML files are the ground truth for the actual
`MarketProperties` binding structure.

**3. Architecture.md authority.** The language-agnostic `architecture.md`
(the authoritative cross-cutting design document) lists
`market.transport.inbound-queue-capacity` in its config schema table. Since
this is the canonical system-design document read before any tech-design
document, its key name sets the standard.

**4. Majority.** 9 documents vs 1. The burden of proof for the outlier
(`market-sequencer.md`) is high; it has no corresponding YAML evidence.

### 3.3 Why the Outlier Exists

`market-sequencer.md` was written with a "sequencer owns its inbound queue"
mindset: from the sequencer's perspective, the MPSC queue is its inbound queue
and its sizing depends on the sequencer's throughput and burst tolerance.
This is a reasonable semantic argument, but it conflicts with the established
pattern where the transport layer owns all JCTools queue config and the queue
capacity is a transport-level tuning parameter, not a sequencer-level one.

### 3.4 Runtime Consequence

`MarketProperties` binds from `market.transport.inbound-queue-capacity` (as
evidenced by the YAML configs). If an operator sets `market.sequencer.inbound-queue-capacity`
(guided by `market-sequencer.md`), the value is silently ignored. The queue
initialises at its field default (likely 4096 from the `market-sequencer.md`
description, if that's also the field default). The mismatch is invisible at
startup and manifests only as unexpected queue-full rejections under load, with
no config-level trace of the misconfiguration.

### 3.5 The `market-sequencer.md` Default Is Also Informative

`market-sequencer.md` gives a default of `4096` for its (incorrect)
`market.sequencer.inbound-queue-capacity`. `concurrency.md` gives the same
default of `4096` for `market.transport.inbound-queue-capacity`. This
suggests the value was copied into `market-sequencer.md` and the key namespace
was incorrectly changed to `market.sequencer.*` at that time.

---

## 4. How Similar Systems Handle This

### Spring Boot Config Namespace Conventions

Spring Boot's own conventions group config keys by the component that **manages**
the resource, not the component that **reads** from it. Example: HikariCP
connection pool config lives under `spring.datasource.hikari.*` (managed by the
datasource/transport layer) even though the reading component is the application
service. Queue capacity is a transport resource; transport owns the key.

### Aeron Media Driver Configuration

Aeron uses a strict namespace scheme: all buffer and queue capacities live under
`aeron.rcv.*` and `aeron.snd.*` (receive/send channel namespaces, i.e., transport)
rather than under the subscriber or publisher namespaces. The subscriber reads
from the buffer but does not configure its capacity — the transport/channel does.
This directly parallels the pattern here.

### Chronicle Queue / Agrona Design

Chronicle Queue and Agrona documentation always place queue/buffer capacities
under the transport or channel config namespace, with the consuming component
receiving the capacity as a constructor parameter injected by the framework
layer. The consumer never independently sets its own queue capacity.

### Kafka Consumer Configuration

Kafka separates `max.poll.records` (consumer-side tuning) from
`queue.buffering.max.messages` (producer/transport-side tuning). The queue is
owned and configured by the producer/transport, not the consumer. The sequencer
(consumer) should not configure the MPSC queue it reads from.

### Key Lesson

In all production systems that use explicit queue capacity config, the rule is:
the layer that **writes to** or **owns** the queue configures its capacity, not
the reader. The session layer writes to the MPSC queue via the transport
abstraction; transport owns the queue and its config. The sequencer is the reader
and should receive the capacity as a constructor-injected parameter from the DI
layer (market-app), not configure it independently.

---

## 5. Recommended Fix

**Adopt `market.transport.inbound-queue-capacity`.** Update `market-sequencer.md`
(1 change). Do not change the 9 other documents.

> **Note:** This is the reverse of the synthesis recommendation. The synthesis
> was based on an incomplete scan (2 documents found vs 9 actual). The evidence
> from YAML test configs, architecture.md, paired key symmetry, and majority
> usage all indicate `market.transport.inbound-queue-capacity` is correct.

### Fix: market-sequencer.md config table

**Current:**
```
| `market.sequencer.inbound-queue-capacity` | int | `4096` | Capacity of the `MpscArrayQueue` (must be power of two) |
```

**Corrected:**
```
| `market.transport.inbound-queue-capacity` | int | `4096` | Capacity of the `MpscArrayQueue` inbound to this sequencer (must be power of two); configured under `market.transport.*` because both inbound and outbound queues are transport-layer resources |
```

### No Other Changes

| File | Status |
|------|--------|
| `architecture.md` | Already correct — no change |
| `concurrency.md` | Already correct — no change |
| `build-and-test.md` | Already correct — no change |
| `framework-patterns.md` | Already correct — no change |
| `java-conventions.md` | Already correct — no change |
| All 4 YAML test configs | Already correct — no change |
| `market-sequencer.md` | **Fix: update one row** |

### Optional Clarifying Note

Consider adding a design note to `market-sequencer.md` to explain why the
inbound queue capacity lives under `market.transport.*` rather than
`market.sequencer.*`:

> The `MpscArrayQueue` inbound to `SequencerProcessor` is allocated by the
> transport layer and its capacity is a transport-level tuning parameter. Both
> the MPSC inbound queue and the SPSC outbound queues (matching → session) are
> configured under `market.transport.*` for namespace consistency. The sequencer
> receives the constructed queue as a constructor parameter.

---

## 6. Impact Assessment

| Scope | Change | Risk |
|-------|--------|------|
| `market-sequencer.md` | Update 1 config key in the config table | Zero runtime impact; documentation only |
| All other documents | No change | — |

---

## 7. Summary

CM-32 is caused by one outlier reference in `market-sequencer.md` that uses
`market.sequencer.inbound-queue-capacity` while all other documents (9 total,
including architecture.md, all YAML test configs, and the paired
`outbound-queue-capacity` key) use `market.transport.inbound-queue-capacity`.

The synthesis recommendation was reversed: it identified only 2 documents using
`market.transport.*` and 1 using `market.sequencer.*`, but a full scan reveals
the true count is 9 vs 1. The YAML test configurations are the definitive
evidence — they confirm that `MarketProperties` binds the queue capacity from
`market.transport.inbound-queue-capacity`.

The fix is a single-row update to `market-sequencer.md`. All 9 other documents
are already correct.
