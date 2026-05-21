# External plugin authors — migration note

**Audience:** authors of `MdFixFormatPlugin` implementations distributed as external JARs (i.e., not in-tree with this codebase).

**Bottom line:** your plugin continues to work after the QFJ → Artio migration with **one workflow change** and **two simplifications.** No Artio codegen pipeline of your own is required.

## What stays the same

- **Plugin discovery via `ServiceLoader`** — unchanged.
- **`encode*Body(...)` methods** — still produce raw FIX wire bytes; the runtime still consumes them.
- **`lastMdReqIdSpliceOffset()`** — still used for per-subscriber MDReqID injection.
- **`parseDialectMdReqExtensions(Session, MdRequestView)`** — still the hook for parsing your plugin's custom tags off inbound `35=V`. The buffer shape changes (Artio `DirectBuffer` slice instead of QFJ `Message`) but the contract — "here are the raw inbound bytes, extract your custom tags" — is identical.
- **`PluginManifest.applVerId` / `BeginString`** — unchanged.
- **`dictionarySource()`** — still returns your FIX XML dictionary. Its role narrows: under QFJ the dictionary was parsed at runtime for decoder generation; under Artio it serves as a **validation reference + documentation source**. The runtime uses it for diagnostics, not decoding.
- **All `Session` fields you read** (`senderCompId`, `targetCompId`, `targetSubId`, `sessionType`) — unchanged (`com.soliscode.market.api.Session` is engine-neutral).

## What simplifies

These methods/classes **retire** in T-0121. If your plugin implements any of them, delete the implementation; the SPI no longer requires it.

- **`frameForSession(...)`** — gone. Artio owns FIX framing natively (`8=…9=…10=…` + `49`/`56`/`34`/`52`). Your plugin's `encode*Body` only produces the body; the runtime handles the rest. This is a net deletion in the SPI.
- **Anything inheriting from `PreEncodedRawSnapshotMessage` / `PreEncodedRawIncrementalRefreshMessage` / `PreEncodedRawSecurityStatusMessage` / `PreEncodedRawTradingSessionStatusMessage`** — these classes existed only to bypass QFJ's `Message.toString` allocation. Artio writes raw bytes natively; the bypass is gone.

## What changes (workflow)

**Custom-tag parsing** under Artio uses the on-the-fly (`OtfFix`) decoder. The runtime hands your `parseDialectMdReqExtensions` implementation a `DirectBuffer` + offset + length identifying the inbound `35=V` body slice. You walk tags by iterating, looking up each tag's value, and pulling out the ones you care about.

A reference implementation lives in `market-marketdata/src/test/java/com/soliscode/market/marketdata/fixmd/ArtioPluginInboundOtfTest.java` (lands with T-0121); copy the pattern.

## What's the same constraint

A plugin **cannot** introduce entirely new `MsgType` values (e.g., `35=V-some-vendor-extension`) without venue-side engine work. This was already true under QFJ — QFJ's `MessageCracker` dispatch was keyed on `MsgType`. No regression.

## What workflow you might need to update

If your build pipeline relied on **runtime dictionary loading** for validation purposes (e.g., asserting that your plugin's emitted tags match the declared dictionary), the runtime no longer performs this check. You can:

- Move the validation into your plugin's own unit tests at build time.
- Use Artio's `OtfFix` to walk an emitted message and verify it against your dictionary.

Most plugins don't depend on runtime dictionary validation; this is a notice for the small set that do.

## When does this take effect

- **T-0121 (Phase 1)** — the MD-side migration. After T-0121 closes, the SPI changes described above are in force.
- **T-0124 (Phase 2 close)** — QFJ jar removed from the dependency tree. Plugins that have not migrated their `frameForSession` / `PreEncodedRaw*Message` code by this point will fail compilation.

## Where to ask for help

- Open an issue against the venue's repository tagged `artio-migration`.
- Reference implementation: `Fix44StandardPlugin` in `market-marketdata/src/main/java/com/soliscode/market/marketdata/fixmd/plugins/fix44standard/`.
- ADR 032 (this migration's decision document) and `docs/system-design/system/artio-migration.md` (the operational view) are the canonical references.
