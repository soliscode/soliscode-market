# Dive: T1-10 — market-admin Transport Coupling Undocumented

## Synthesis Summary

> "`market-admin` depends on `market-api` + `market-transport`, making it a second exception to the layer isolation law. This exception has no rationale, no ADR, and no acknowledgment in the constitution. An implementor treating `market-transport` as off-limits to admin code would design the admin module incorrectly."

---

## The Issue in Detail

### What the law says

The constitution's anti-patterns section states: *"Add a transport or codec dependency to business-logic modules. The wiring of transports and codecs is a deployment concern, not a business-logic concern."*

ADR 001 formalises this: *"No layer has a compile-time dependency on any other layer's internals."* Its implementation section reads: *"`market-session` and `market-matching` depend only on `market-api` and never reference each other or any transport/codec implementation."*

ADR 010 names `market-sequencer` as the sole, explicitly justified exception: *"`market-sequencer` is the sole exception: it depends on both `market-api` and `market-transport` because it wraps Chronicle Queue directly."* `build-and-test.md` carries the same text verbatim.

### What market-admin actually does

Feature 021 requirements make the dependency necessary and explicit:

- **Rule AD-6**: `AdminCommand` and `AdminResponse` messages are **SBE-encoded** using admin-specific schemas defined in `market-transport`.
- **Rule AD-7**: `AdminTransport` dispatches these encoded messages over TCP (Topology B/C) or in-process (Topology A) to each target market process.
- The admin module's job is precisely to encode operator intent into the correct wire format and deliver it to the correct process endpoint. It is structurally a *transport consumer*, not a business-logic layer.

### Why the documentation is wrong, not the dependency

The real gap is that the law's stated scope is too broad. The constitution says "business-logic modules" must not depend on transport — and that is correct. But `market-admin` is **not a business-logic module**. It is an **operator-facing infrastructure tool**: it has no order book, no state machine, no matching logic, no FIX session. Its entire function is to translate operator gestures into SBE-encoded commands and deliver them over a dedicated channel. This is the same architectural role as `market-app`, which also depends on `market-transport` and is never accused of violating the law.

The documentation has three specific defects:

1. **ADR 001** — names only `market-sequencer` as the transport-dependent exception, implying all other modules are covered by the no-transport-dependency rule. `market-admin` is a second case with identical justification (direct wire-format and transport use) but no acknowledgment.

2. **`build-and-test.md`** — says `market-sequencer` is "the sole exception" (line 75), then two paragraphs later lists `market-admin` as also depending on `market-transport` (line 77) with only the sentence "It does not depend on any business-logic module — consistent with the layer isolation laws." That sentence tries to explain away the tension but does not resolve it — it does not address why a transport dependency is permitted.

3. **Constitution** — defines the law without scoping it. The intended scope is the core execution-path layers (session, matching, RFQ, market-data, audit). `market-admin` and `market-app` are out-of-scope by design but the document does not say so.

### Why option (b) — redesigning to avoid the dependency — is wrong

The synthesis offers two options. Option (b) (remove the dependency by interfacing through `market-api`) is technically possible but architecturally misguided:

- It would require moving `AdminCommand`, `AdminResponse`, and the SBE schemas into `market-api`, which is supposed to be annotation-free, framework-free, and transport-free.
- Or it would require creating a thin adapter interface in `market-api` that wraps `AdminTransport` — an empty abstraction serving only to satisfy a rule that does not apply to `market-admin` in the first place.
- The sequencer already has direct Chronicle Queue access in `market-transport` for identical reasons. Admin has direct SBE/TCP access for identical reasons. Both are infrastructure tools; neither is a business-logic layer.

---

## How Other Systems Handle This

### Apache Kafka — AdminClient

Kafka's `AdminClient` is a separate library (`kafka-clients`) that directly uses the same wire protocol infrastructure as `KafkaProducer` and `KafkaConsumer`. It has a hard compile-time dependency on the wire-format layer. There is no abstraction in the business-logic core that `AdminClient` must go through. The Kafka architecture documents this as intentional: admin tooling is infrastructure, not a bounded context.

### Aeron Cluster — ClusterControl

Aeron cluster's operator interface (`ClusterControl`) uses direct Aeron `Publication` channels — a transport dependency. It does not go through the cluster's own consensus protocol or business-logic interfaces. The Aeron documentation explicitly distinguishes the "cluster member" boundary (no transport dependency) from the "cluster tool" boundary (direct transport access permitted and required). `market-admin` maps exactly to the "cluster tool" category.

### CME iLink / STP Admin Channel

CME's matching engine exposes a separate admin channel (distinct from iLink order entry) that uses a different protocol (FIX Administrative messages or a proprietary binary protocol). The admin client is a separate process with a direct dependency on the binary encoding library. No layer-isolation law applies to it because it is not part of the trading execution pipeline.

### LMAX Disruptor / Exchange Admin

LMAX's open-source Disruptor-based exchange design separates the "ring buffer business logic" layer (which must have no dependencies) from the "management interface" layer, which uses direct Disruptor ring buffer publication APIs. The management layer has explicit compile-time access to the Disruptor transport classes. The LMAX architecture explicitly documents this as a different category from the core execution path.

### Universal pattern: "operator tool" is not "business module"

All production exchange architectures that enforce layer decoupling apply the rule to the **execution hot path** modules only. Operator tools, admin APIs, and monitoring clients are in a different category: they *require* transport access by definition, because their job is to send structured commands over a wire. Treating them as business-logic modules subject to layer isolation would require creating an abstraction without purpose.

---

## Recommendation

### Option A is correct. Write ADR 013.

The `market-admin` transport dependency is correct by design. The fix is entirely documentation: write a new ADR that formally recognises `market-admin` as a second explicitly authorized exception and explains precisely why it is justified, then update ADR 001 and `build-and-test.md`.

### What to document

#### 1. Write `docs/system-design/system/decisions/013-admin-transport-coupling.md`

New ADR covering: the decision (market-admin may depend on market-transport), the rationale (it is an operator tool, not a business layer; SBE encoding and AdminTransport are its core function), the consequences (market-admin is the second and final explicitly authorized exception alongside market-sequencer), and the scope clarification (the layer isolation law applies to the six core execution-path modules: market-session, market-matching, market-rfq, market-marketdata, market-audit; market-admin and market-app are operator/wiring layers explicitly outside this scope).

#### 2. Update `docs/system-design/system/decisions/001-layer-decoupling.md`

Add a **Scope** section clarifying which modules the law applies to:

> **Scope of the law:** This rule applies to the core execution-path modules: `market-session`, `market-matching`, `market-rfq`, `market-marketdata`, and `market-audit`. `market-sequencer` and `market-admin` are explicitly authorized exceptions (see ADR 010 and ADR 013 respectively) — both have direct transport dependencies that are intrinsic to their function, not incidental protocol leakage.

#### 3. Update `build-and-test.md`

Replace the current "sole exception" paragraph:

> *Current:* "`market-sequencer` is the sole exception: it depends on both `market-api` and `market-transport`..."

> *New:* "`market-sequencer` is one of two explicitly authorized transport-dependent modules (see ADR 010). `market-admin` is the other (see ADR 013). Both have direct SBE encoding and transport requirements intrinsic to their function. All other modules — `market-session`, `market-matching`, `market-rfq`, `market-marketdata`, `market-audit` — depend only on `market-api`."

---

## Summary

| Aspect | Finding |
|--------|---------|
| Is the design broken? | No — `market-admin` correctly depends on `market-transport`; this is required by its function |
| Is the dependency a law violation? | No — the law applies to execution-path business modules; `market-admin` is an operator infrastructure tool |
| What is the actual gap? | Three documentation locations state or imply `market-sequencer` is the "sole exception", which is false; `market-admin` is a second authorized exception with no ADR and no acknowledgment |
| Is redesign (option b) appropriate? | No — it would pollute `market-api` with transport/encoding concerns to satisfy a rule that was never meant to apply to this module |
| Fix required | Documentation only: write ADR 013, update ADR 001 scope section, update `build-and-test.md` exception claim |
| Files to change | `docs/system-design/system/decisions/013-admin-transport-coupling.md` (new), `docs/system-design/system/decisions/001-layer-decoupling.md` (scope section), `docs/tech-design/reference/build-and-test.md` ("sole exception" paragraph) |
