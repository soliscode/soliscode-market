# Decision 012 — Reference Price Persistence

## Decision

Persist per-instrument last-trade reference prices at shutdown and market close; reload them into `LastTradePriceCache` at startup as a fallback for the price-protection collar (R9), pre-trade price band (P-3), notional check (N-1), and stop-price sanity (C-1). When no reference price is available at any fallback level, the terminal action is REJECT (not bypass).

Reference price persistence is independent of `market.persistence.enabled` and is active in all topologies, including Topology A.

## Consequences

- **Cold-start protection:** Market orders on cold instruments (no fills since startup) are protected by the persisted reference price from the prior session. This resolves the collar cold-start gap (T2-1) and the compound risk where both pre-trade notional and matching collar are simultaneously absent (CR-1).
- **Terminal action is REJECT:** If the collar is active and no reference price exists at any fallback level (no live `LAST_TRADE`, no `BEST_OPPOSITE`, no persisted reference), the market order is rejected. This applies at both the session layer (pre-trade N-1) and the matching layer (R9). Operators who do not want rejections on cold instruments can (a) disable the collar entirely, (b) seed reference prices via the persistence mechanism before startup, or (c) use `REJECT_IF_EMPTY` mode which fires before the collar is evaluated.
- **Transparent integration:** Persisted values are loaded directly into `LastTradePriceCache` at startup. The existing fallback chain (`LAST_TRADE` → `BEST_OPPOSITE`) picks them up automatically — no special "persisted reference" branch is needed in pre-trade check code. Event-log catch-up fills override persisted values for instruments with recent trades.
- **No cross-layer data passing:** The matching layer's R9 collar continues to use its own internal `lastPx` (populated from sequencer log replay). The session-layer pre-trade checks catch the cold-start case before orders reach the matching layer; R9's REJECT is defense-in-depth. The `MatchingCommand` payload is not affected.
- **Storage backend selectable by config:** `FILE` (CSV) or `JDBC` (database table), following the existing `YamlMarketConfigLoader`/`JdbcMarketConfigLoader` conditional-bean pattern. Default is `NONE` (no persistence), preserving backward compatibility.
- **Write triggers:** (a) Market close — after CancelAll completes, when the cache reflects all final fills. (b) Graceful shutdown — after all outbound SPSC queues drain (step 6a), when the cache is fully up to date.
- **Topology A benefits:** Even in the single-process, fully in-memory topology, a process restart clears `LastTradePriceCache`. File-based reference price persistence is lightweight and eliminates the cold-start gap after restart.

## Rationale

The `LastTradePriceCache` already lives in the session layer and is the single source of truth for pre-trade reference prices. Persisting its contents at shutdown and reloading at startup is the minimal change that closes the cold-start gap. Loading persisted values into the same cache avoids any new fallback logic in `PreTradeValidator` — the existing code path works unchanged. The FILE backend (a single CSV file) is trivially simple and introduces no Chronicle Queue dependency, making it suitable for all topologies.

Making the terminal action REJECT rather than configurable avoids a three-way interaction between collar mode, reference availability, and a bypass flag. The existing `market-order-price-protection: NONE` config already provides an explicit opt-out path for operators who accept the risk.

## Implementation

- New interface `ReferencePriceStore` in `market-session`: `loadInto(LastTradePriceCache)` / `persist(LastTradePriceCache)`.
- `FileReferencePriceStore`: reads/writes CSV at `market.session.reference-price.file-path`. Format: `instrumentId,clobLastPx,rfqLastPx,lastUpdateSource,epochMillis`.
- `JdbcReferencePriceStore`: reads/writes `market_reference_prices` table via existing datasource.
- `ReferencePriceStoreConfiguration` in `market-app`: `@ConditionalOnProperty` wiring.
- See [../../../tech-design/reference/java-conventions.md](../../../tech-design/reference/java-conventions.md) for class definitions.
- See [../../../tech-design/reference/framework-patterns.md](../../../tech-design/reference/framework-patterns.md) for Flyway migration.
