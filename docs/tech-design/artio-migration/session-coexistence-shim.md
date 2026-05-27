# Session-layer coexistence shim — T-0128 → T-0129 strategy

> **STATUS — RETIRED for the order-entry/session layer (2026-05-27, T-0129).**
> The big-bang per-layer switch described here is executed for order entry. The
> QFJ session-acceptor cluster (`MarketAcceptor`, `SessionHandler`,
> `OrderEntryFIXAcceptor`, `DropCopyFIXAcceptor`, `SecurityStatusBroadcaster`,
> `SecurityStatusRequestHandler`, `ForceLogoutIoFilter`, `RfqResponsePoller`,
> `SessionResponsePoller`, `MembershipAcceptorSessionProvider`,
> `TradeCaptureReportBuilder`, `OrderMassCancelReportBuilder`) and the three
> QFJ data-layer beans (`FIXTranslator`, `ExecutionReportBuilder`,
> `KillSwitchNotifier`) are **deleted** (commits `0480e09`, `e37be0e`);
> `market-app` and the OE session runtime are Artio-only.
>
> **Intentionally still QFJ (out of T-0129 scope):** the admin-FIX path
> (`market-admin` `AdminApplication` → `AdminFIXAcceptor`/`AdminFIXHandler`;
> `ArtioAdminHandler` is built but unwired — its Artio acceptor engine is
> **T-0131**), the MD-dialect `QfjMdRequestView` and the QFJ test clients
> (`FixTestClient`, `MarketDataTestClient`). The `quickfix` Maven dependency
> therefore remains on `market-session` (MD-dialect + Artio-translator test
> message construction) and `market-admin` (admin FIX) until those follow-ons land.

**Origin:** T-0127, the design pass that lets T-0128 (pure-data layer) land without disturbing T-0129's big-bang acceptor switch. Records the chosen coexistence shape, the seam location, the bean-wiring impact, and the T-0129 exit criteria.

**Sibling doc:** [test-support-coexistence.md](test-support-coexistence.md) — `FixTestClient` rewire strategy.

## 1. Decision in one paragraph

**The shim is not a runtime feature-flag.** T-0128 lands Artio-side encoders / decoders / SecurityStatus builders **side-by-side** with their QFJ counterparts in `market-session` and `market-admin`, with **no production bean wiring**. They are exercised exclusively by unit tests during T-0128. T-0129 then performs the big-bang per-layer switch: production beans flip from QFJ to Artio in one task, and the QFJ-side classes go on the deletion list. This is the simplest topology consistent with ADR 024 §"Why big-bang, not gradual" and ADR 032 — it deliberately avoids a long-lived dual-engine production runtime that would defeat the migration's value.

## 2. What the shim is NOT

- **Not dual-port-acceptor.** We do not stand up an Artio acceptor on a sibling port (e.g. 9101) and route between QFJ + Artio at the LB. That would require participant TCP-level reconnect and per-tag duplicate handling.
- **Not a session-layer feature flag.** No `market.session.artio.enabled=true|false` config-key with both implementations of `MarketAcceptor` constructed and Spring-selecting via `@ConditionalOnProperty`. The runtime sees exactly one acceptor wiring at any commit.
- **Not a `FixEngine` abstraction layer.** ADR 024 explicitly rejects a `FixEngine` shim between application code and the FIX library. The Artio classes T-0128 introduces have direct `uk.co.real_logic.artio.*` imports; QFJ classes still have direct `quickfix.*` imports. They share no abstract base.
- **Not a runtime parity probe.** No "fan out to both engines and diff" pattern. ADR 032 Q4 is field-level parity, validated via unit tests + system tests + `ArtioDualEngineParityIT` (a one-shot validation in T-0123 close, not a continuous probe).

## 3. What the shim IS — the seam, in three layers

### 3.1 Data layer (T-0128's territory)

The pure-data classes — `FIXTranslator`, `ExecutionReportBuilder`, `TradeCaptureReportBuilder`, `KillSwitchNotifier`, `SecurityStatusBroadcaster`, `SecurityStatusRequestHandler` — are migrated incrementally as **package-private new-class siblings** in the same Java package:

```
market-session/src/main/java/com/soliscode/market/session/
  FIXTranslator.java                  ← QFJ implementation (live)
  ArtioFixTranslator.java             ← T-0128 new sibling (not wired)
  ExecutionReportBuilder.java         ← QFJ (live)
  ArtioExecutionReportBuilder.java    ← T-0128 new sibling (not wired)
  ...
```

The Artio-named siblings are:

- Annotation-free per the existing module rules (`market-session` is Spring-free).
- Covered by their own unit tests under `market-session/src/test/java/...` — same scenarios as the QFJ tests, exercised against Artio decoder/encoder fixtures.
- **Not** referenced from `MarketAcceptor`, `SessionHandler`, `OrderEntryFIXAcceptor`, or any other production wiring during T-0128.

The unit-test build for these classes is the gate that ensures the data layer is correct before T-0129 reaches for them.

### 3.2 Bean wiring (T-0129's territory)

T-0129 makes one structural change to `market-app/src/main/java/com/soliscode/market/app/config/SessionConfiguration.java`:

- Replace QFJ `OrderEntryFIXAcceptor` + `MarketAcceptor` + `DropCopyFIXAcceptor` + `AdminFIXHandler` beans with their Artio equivalents — `ArtioOrderEntryAcceptor` + `ArtioMarketAcceptor` + `ArtioDropCopyAcceptor` + `ArtioAdminHandler`.
- Replace `OrderEntryFIXAcceptor.SessionConfig` records with `ArtioProperties.FixSession` entries (already partially landed under T-0120/T-0121 for the MD engine; T-0129 extends the schema with the three new session configs: OE, Admin, DropCopy).
- The Artio engine bean count increases from one (MD-only, from T-0121) to **two**: the existing MD engine continues to bind port 9200; the new session engine binds the OE + Admin + DropCopy ports (9100/9400/9300) under a single `FixEngine` instance per ADR 032 Q1.

The QFJ-side beans (`SocketAcceptor`, `Application` impls, `SessionSettings`, `MemoryStoreFactory`) are deleted in the same commit. There is no period during which both are alive in the running app.

### 3.3 Test-support (overlaps `test-support-coexistence.md`)

`FixTestClient` rewrites in T-0129 alongside the production-side flip. There is no point in `FixTestClient` carrying a QFJ + Artio dual backend — the test process drives whichever acceptor the production beans wired, and `MarketApplication`-under-test holds exactly one.

## 4. Why this is the right shape

Three properties make the no-shim shim correct:

1. **The data classes have no socket dependency.** `FIXTranslator` decodes byte buffers into `MatchingCommand`. `ExecutionReportBuilder` encodes a `MatchingEvent` into wire bytes. These are pure functions of their inputs. There's no integration cost to landing them as siblings — they don't even open a port. Unit tests against fixture buffers validate them as completely as production wiring would.

2. **`market-app` is the only module that imports both QFJ and Artio.** Layer-isolation rule SES-1 — `market-session` and `market-matching` depend only on `market-api` and the FIX library. After T-0128, `market-session` imports both `quickfix.*` (live) and `uk.co.real_logic.artio.*` (new siblings). That's an intermediate-state allowance, narrow in scope: only `market-session` and `market-admin` need both during the T-0128 window. T-0129 retires QFJ from those modules entirely; T-0131's closure gate validates that.

3. **The big-bang lives in `market-app`, not in `market-session`.** ADR 024's "big-bang, not gradual" guidance is about the runtime substitution being decisive, not about the source-control rollout being a single commit. The substitution happens at one well-defined seam: the Spring configuration in `market-app`. Source-level coexistence in `market-session` for the T-0128 window does not violate the ADR.

## 5. SessionRegistry — the one cross-engine state question

`SessionRegistry` (`market-session/src/main/java/com/soliscode/market/session/SessionRegistry.java`) tracks logged-in participant sessions and is consulted by:

- `MarketAcceptor.routeRfqMessage` — RFQ session lookup.
- `SessionAdminCommandHandler` — admin queries for active sessions.
- `SecurityStatusBroadcaster` — push-to-all-logged-in iteration.

Today it's keyed on QFJ `SessionID`. Under Artio, the equivalent is `uk.co.real_logic.artio.session.Session.compositeKey()` which yields a `SessionKey` carrying `(beginString, senderCompId, targetCompId)`. The F-037 SBE control plane (T-0122) already synthesises `"FIX.4.4:VENUE->FIRMA"` strings from `Session.compositeKey()` to preserve compatibility with `MembershipServiceEntitlements.parseSessionId(...)`.

**The migration uses that same string-projection seam.** During T-0128, `SessionRegistry` remains keyed on QFJ `SessionID`. During T-0129, `SessionRegistry` is rewritten to key on the string projection (`"FIX.4.4:SENDER->TARGET"`); the lookup is by composed string from either side. Same data structure, neutral key type. Cost: one type change in `SessionRegistry`; ripples to ~5 call sites in `MarketAcceptor` / `SessionAdminCommandHandler` / `SecurityStatusBroadcaster`.

The string-projection approach is preferred over a `SessionHandle` neutral type because:

- The string already exists in production (the SBE control plane uses it).
- It composes cleanly with `MembershipService` operations that take a session-id string.
- `SessionKey` introduction is testable in T-0128 in advance — purely a data refactor inside `market-session`.

## 6. ForceLogoutIoFilter — the one piece without a clean Artio analog

QFJ's MINA `IoFilter` machinery isn't present in Artio. `ForceLogoutIoFilter` performs two jobs today:

1. Authenticate the inbound Logon (via `PasswordAuthenticator`).
2. If the authenticating session already has a live session under the same CompID, mark the old `SessionID` for displacement so the next `onLogout` skips cancel-on-disconnect.

Artio's equivalent is the `AuthenticationStrategy` (already used by T-0121's MD engine), which:

- Runs synchronously in the engine's poll thread during Logon decode.
- Can accept / reject / defer the Logon.
- Has access to the engine's session registry to query for pre-existing sessions on the same `SessionKey`.

T-0129 retires `ForceLogoutIoFilter` and replaces it with an `OrderEntryAuthenticationStrategy` (Artio-side) that performs both jobs in the same callback. The "displaced session" set in `MarketAcceptor` retains its shape — only the writer changes from `ForceLogoutIoFilter` to `OrderEntryAuthenticationStrategy`.

No coexistence shim needed for this; it lands in T-0129 as a single class swap.

## 7. T-0129 exit criteria (when the shim retires)

The coexistence shim is "retired" when these are simultaneously true:

- `market-app/src/main/java/com/soliscode/market/app/config/SessionConfiguration.java` references no `quickfix.*` types (the QFJ-side beans are deleted, not commented out).
- `market-session/src/main/java/com/soliscode/market/session/MarketAcceptor.java` is deleted; replaced by `ArtioMarketAcceptor`.
- `market-session/src/main/java/com/soliscode/market/session/OrderEntryFIXAcceptor.java` is deleted; replaced by `ArtioOrderEntryAcceptor`.
- `market-session/src/main/java/com/soliscode/market/session/DropCopyFIXAcceptor.java` is deleted; replaced by `ArtioDropCopyAcceptor`.
- `market-session/src/main/java/com/soliscode/market/session/ForceLogoutIoFilter.java` is deleted; replaced by `OrderEntryAuthenticationStrategy`.
- `market-admin/src/main/java/com/soliscode/market/admin/fix/AdminFIXHandler.java` is deleted; replaced by `ArtioAdminHandler`.
- `SessionRegistry` keys on the string projection of the session key.
- The Artio-named sibling classes (`ArtioFixTranslator`, `ArtioExecutionReportBuilder`, …) shed their `Artio` prefix and adopt the canonical names — they are now the only implementations in their module.

The closing rename (Artio-prefixed siblings → canonical names) is a separate T-0131 cleanup commit — purely cosmetic, kept out of T-0129 to keep that task's diff focused on the substitution itself.

## 8. Things explicitly out of scope of T-0127

- **Aeron Archive setup** — deferred to T-0130 (HA-topology) per ADR 032 Q2's update; T-0121's in-memory persistence carries through T-0128 and T-0129.
- **External `MdFixFormatPlugin` SPI changes** — already covered by T-0119's `external-plugin-migration-note.md`; the session-layer migration does not touch the MD plugin SPI.
- **Performance tuning of the new session-layer Artio path** — T-0131. T-0129 only needs to hold the QFJ baseline.

## 9. Risks recorded for T-0129 to watch

1. **Two `FixEngine` instances in one JVM.** T-0122 already proved two engines can coexist under one Media Driver (the F-037 SBE control plane engine + the F-038 MD engine), with care around per-engine `monitoringFile` paths and distinct Aeron stream IDs (11/12 for control plane vs. defaults 1/2 for MD). T-0129's session engine adds a third — same pattern, third stream-ID pair. Document the stream-ID allocation table in `SessionConfiguration.java`'s javadoc to prevent future collisions.
2. **`MarketAcceptor.activeSessions` is read by multiple call sites.** Some (`SessionAdminCommandHandler`) hold the `SessionHandler` reference; others (`SecurityStatusBroadcaster`) iterate. The Artio rewrite must preserve "external map view stays a `ConcurrentHashMap`" so readers don't need adjustment. Pre-flagged because the easy refactor — making `activeSessions` a method that builds the map on demand — would defeat that.
3. **`SessionConfiguration.java` is the single file that touches every acceptor wiring.** Reviewing T-0129's diff there is the closest thing the migration has to a single "does the substitution land safely" gate. Worth a focused review pass before T-0129 closes.
