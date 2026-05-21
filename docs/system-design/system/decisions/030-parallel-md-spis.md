# Decision 030 — Two parallel MD plugin SPIs (SBE and FIX)

## Decision

The venue exposes **two parallel market-data plugin SPIs** — Feature 037's `MdSbeFormatPlugin` for SBE-shaped formats and Feature 038's FIX MD plugin SPI for FIX-shaped formats. The two SPIs share only upstream data sources (matching events, `DepthCacheStore` via `DepthCacheSnapshotProvider` from T-0104, the metric registry, the `AdminBroadcastChannel`). There is no shared interface, no shared `MdSbeChannelBinding` abstraction, and no plugin implements both SPIs.

## Consequences

- F-037 plugins keep their broadcast-shaped contract: own a multicast `MdSbeChannelBinding`, encode once per event, push to all subscribers via UDP multicast or Aeron IPC.
- F-038 plugins keep their per-session-shaped contract: own only body-encode and per-session-framing methods; the platform owns sessions, dispatcher, subscription registry, and writer pool.
- Each SPI is smaller and more honest than a hypothetical unified SPI would be. Plugin authors learn only the SPI matching their format's distribution model.
- Cross-format features (e.g., a metric counting events across both SPIs, an admin event naming any degraded plugin) are implemented by depending on the shared upstream data, not on a shared SPI interface.
- The total platform surface area is doubled — two SPIs, two `SafePluginProxy` implementations (or one parameterised across SPIs), two registry components — but each surface is smaller and self-consistent.
- Adding a third distribution model in the future (e.g., a WebSocket MD format) introduces a third parallel SPI rather than expanding either existing one. The pattern scales by addition rather than abstraction.

## Rationale

A unified SPI was considered. The shape mismatch between SBE multicast and FIX per-session is structural, not superficial:

| Dimension | SBE (F-037) | FIX (F-038) |
|-----------|-------------|--------------|
| Distribution | Broadcast (multicast) | Per-subscriber session |
| Encoding cost per event | Once | Once per session |
| Subscriber discovery | Multicast group | Logon + `35=V` request |
| Sequence number | Channel-local | Per-session, FIX-engine-managed |
| Control plane | Separate (`MdSbeControlPlane`) | Inseparable from session |
| Session lifecycle | None | Logon / heartbeat / gap-fill |

A unified `MdSbeChannelBinding` abstraction would need to cover Aeron multicast groups, TCP-per-subscriber, and FIX-session writes — three transports with three different ownership models (channel-owns-publication vs. session-owns-socket). Every callsite would carry conditionals on the channel kind, defeating the abstraction's purpose. The unified SPI also fights F-038's "translation-only" scope decision (Decision 029): a unified SPI would either force F-037 plugins to consume the platform-owned subscription registry (breaking F-037's plugin-owns-channel model) or force F-038 plugins to own their channels (breaking translation-only scope).

The accepted trade-off is double surface area. In practice, the SBE SPI is small (~7 methods) and the FIX SPI is small (~9 methods); maintaining both is cheaper than maintaining a leaky unified abstraction. Both SPIs already share their non-trivial dependencies (matching events, depth cache) via direct injection rather than via the SPI surface.

## Implementation

- F-037 design §4 defines `MdSbeFormatPlugin` (SBE plugin SPI). Unchanged by this decision.
- F-038 design §4 defines the FIX MD plugin SPI. Independent interface.
- F-038 design §4.8 documents the parallel-SPI relationship: shared upstream data, no shared interface.
- F-037 Rule CO-1 ("FIX MD path is not modified by F-037") is superseded by F-038 Rule MIG-1 (the strangler-fig migration) — that supersession is documented in F-038's dependency table and noted as a forward-reference task against F-037 requirements.

## Related

- Decision 029 — FIX MD plugin SPI is translation-only.
- Decision 031 — FIX MD strangler-fig migration via body-encoder cut.
- Feature 037 — SBE Market Data Feed.
- Feature 038 — FIX Market Data Plugins.
