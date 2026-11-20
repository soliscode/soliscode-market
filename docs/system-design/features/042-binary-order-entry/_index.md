# Feature 042 — Binary Order Entry (FIXP + SBE)

The FIX Trading Community's binary order-entry standard on the venue's order-entry path: a **FIXP**
session (FIX Performance Session Layer 1.1: Negotiate, Establish, Sequence, Retransmit, Terminate)
framed by the **Simple Open Framing Header** and carrying **SBE**-encoded application messages
(new order, cancel, replace, mass cancel; execution report, cancel reject, mass cancel report,
business reject). It is semantically equal to the FIX 4.4 order entry: the same orders, the same
states, the same rejects and texts, because both protocols feed one protocol-neutral order-entry
core. It is usable on its own by any client that speaks the standard, and is the facility the
binary order-entry plugins (#414, NYSE Pillar among them) build on.

| Document | Purpose |
|----------|---------|
| [requirements.md](requirements.md) | Rules (FXS, SEQ, RTX, APP, SET, THR, PERF, TST) and the acceptance criteria mapped to the tasks |
| [design.md](design.md) | Session states and recovery, the SBE application schema and its mapping to the FIX 4.4 flow, per-session settings, threading and the no-allocation path, the benchmark and system-test method, open questions |

Tech design: [`docs/tech-design/features/042-binary-order-entry.md`](../../../tech-design/features/042-binary-order-entry.md).

## Key decision (ADR 050)

**FIXP is implemented by the venue, not by Artio.** Artio 0.177's only FIXP acceptor is B3's Binary
Entrypoint: B3's session messages and B3's application template ids, one FIXP protocol per engine,
no way to plug in a standard dialect short of a fork. B3 BE is a venue protocol and belongs in a
plugin (#414); the core implements only the published standard. The venue's FIXP acceptor runs on
the order-entry library poller's thread, so the order-context store keeps its single mutator.

## Tasks

| Task | Delivers |
|------|----------|
| T-0409 | This design (requirements, design, ADR 050, tech design) |
| T-0438 | The order-entry seams a second protocol plugs into, with no change for FIX: the session sink, the logon gates, the throttle's queued request |
| T-0432 | The FIXP session layer's foundation: the published session schema and its codec, SOFH framing, the message stores, the per-session FIXP state |
| T-0442 | The FIXP acceptor and session state machine: negotiate, establish, sequence, retransmit, terminate, keepalive, the logon gates, recovery after a reconnect |
| T-0443 | The FIXP per-session behaviour (throttle, cancel on disconnect, firm, participant and rate limits) and the FIXP session sink |
| T-0439 | The FIXP settings, the per-session protocol and the start-up refusals (with T-0433's field limits), the venue's wiring |
| T-0433 | The SBE application messages, semantically equal to FIX 4.4, through the order-entry core FIX shares; the allocation gate; api-contracts |
| T-0434 | The system test with a standard FIXP/SBE client (TST-1), the silverflash check (design §12, question 2) |
| T-0449 | The system-level parity test, FIX 4.4 against FIXP (TST-2, system; split from T-0434 on 2026-11-19, the user's decision) |
| T-0450 | The latency and throughput benchmark against FIX 4.4 (PERF-2; split from T-0434 on 2026-11-19) |
| T-0457 | Recording the PERF-2 benchmark's results in design §11 (split from T-0450 on 2026-11-20, the user's decision) |
| T-0435 | Follow-up: FIXP sessions survive the session host's loss |
| T-0436 | Follow-up: SecurityStatus over SBE on FIXP sessions |
| T-0437 | Follow-up: an allocation-free shared order-entry core, for FIX and FIXP |
