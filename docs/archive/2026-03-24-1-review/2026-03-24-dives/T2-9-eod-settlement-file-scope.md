# T2-9 Dive: EOD Settlement File Is Position-Level Only; Clearing File Scope Boundary Undocumented

**Review date:** 2026-03-24
**Tag:** T2-9
**Reviewers:** EOD (condition 2, gap 2)
**Tier:** 2 — Resolve Before Feature Complete

## Issue Summary

The EOD settlement file is described in multiple places as a "settlement file for clearing submission," but its content is one row per `(accountId, instrumentId)` with aggregated net quantities and no individual trade records. A downstream clearing counterparty receiving this file will find no trade IDs, no execution prices, no execution timestamps, no counterparty identifiers, and no settlement instruction details. The file is a net position summary, not a trade-level clearing file. The design does not state this distinction, does not label the file accurately, and does not document that trade-level clearing data is sourced from drop copy (Feature 017) in v1.

---

## Detailed Explanation

### What the settlement file actually contains

The CSV format (Rule EOD-6) produces one row per `(accountId, instrumentId)` with:

| Column | Description |
|--------|-------------|
| `businessDate` | Calendar date |
| `accountId` | Integer account identity |
| `instrumentId` | Integer instrument identity |
| `symbol` | Human-readable symbol |
| `longQty` | Total buy-side filled quantity |
| `shortQty` | Total sell-side filled quantity |
| `netQty` | `longQty - shortQty` |
| `grossTraded` | `longQty + shortQty` |
| `settledFillCount` | Count of fills |
| `settlementDate` | Value date |

Absent from the file:
- Individual fill records
- Execution prices (no trade price, no VWAP, no gross notional)
- Trade IDs or execution reference identifiers
- Execution timestamps
- Counterparty identifiers (the "other side" of each trade)
- Settlement instructions (account numbers, SSIs, custodian details)
- Order references (ClOrdID, OrderID)

### Where the design misleads

**design.md design decision table (line 15):**
> "Settlement file format and delivery — Write settlement data to a configurable output directory... Operator is responsible for onward delivery to **clearing counterparty**."

**design.md scope section:**
> "Network submission to **clearing counterparty** (v2)"

**requirements.md Rule EOD-6 intro:**
> "The EOD processor writes one **settlement file** per business day per shard"

**requirements.md Rule EOD-6 file integrity note:**
> "**Downstream clearing systems** must validate RecordCount and ControlSum before processing."

The repeated use of "clearing counterparty" and "clearing systems" implies the file is suitable for clearing submission. A clearing counterparty (such as a CCP or a bilateral clearing broker) would not accept a net position summary as a clearing input without also receiving the underlying trade records. The current file cannot be submitted to any standard CCP without supplementary trade-level data.

### The semantic gap

There are two distinct post-trade information needs:

1. **Trade-level clearing:** Each individual fill must be submitted to the CCP with: execution price, execution timestamp, trade ID, buyer identity, seller identity, settlement instructions. CCPs match "alleged" trades (buyer reports to CCP; seller reports to CCP; CCP confirms match). This requires individual trade records. In v1, this is served by drop copy (Feature 017, `TradeCaptureReport` 35=AE), which delivers individual fill records in real time to connected clearing/compliance sessions.

2. **Position-level summary:** A daily net position aggregation is a risk and reconciliation tool — useful for compliance, margin computation, and risk review — but is not itself a clearing submission. The settlement file as designed serves this purpose.

By calling the position summary a "settlement file for clearing submission," the design conflates these two distinct post-trade needs.

---

## How Similar Systems Handle It

### DTCC (US equity clearing via NSCC)
DTCC NSCC clears US equities via trade-level submissions, not net positions. Member firms submit Compared Trade-Level data (CTL) with individual execution records. DTCC then nets internally. Net position statements are a derivative output, not an input. Clearing submissions are always trade-by-trade.

### LCH Clearnet (European derivatives and equity clearing)
LCH requires trade-level input via their clearing APIs (e.g., EquityClear). Each trade record must carry a unique Trade ID, execution venue, price, size, trade timestamp, and counterparty identifiers. LCH produces a net position statement as an output (for margin computation), but clearing input is always individual trades.

### Euronext Clearing
Euronext Clearing separates "trade confirmation" messages (individual fills, delivered in real time) from "end-of-day position reports" (net position summary, produced nightly). These are distinct deliverables with different consumers. Broker risk systems consume the position report; the CCP consumes the trade confirmation stream.

### CME Clearing
CME Clearing requires individual trade submissions via CME's clearing API or STP feed. Net position statements are produced by CME as a netting output for margin purposes.

### Bilateral clearing (OTC / smaller venues)
Some OTC venues and smaller MTFs do use net position files for bilateral clearing with a single clearing broker. In these arrangements, both counterparties agree on the net position and settle on a DVP (Delivery vs. Payment) basis. This is a legitimate use case — but it must be explicitly stated as the model because it is a design choice, not a universal clearing standard.

### Key observation
No major clearing counterparty accepts a net position summary as the sole clearing input. However, net position files *are* widely used as a secondary reporting and reconciliation artifact. The critical documentation requirement is: state which category this file is in.

---

## Why Feature 017 (Drop Copy) Is the Trade-Level Clearing Data Source in v1

Feature 017 drop copy delivers `TradeCaptureReport` (35=AE) messages in real time for every fill. Each message contains:
- Individual fill details (price, quantity, execution time)
- Both-side identifiers
- Trade IDs

This is the v1 trade-level clearing data source. A clearing counterparty integrating with this venue in v1 would:
1. Connect a drop copy session (Feature 017) to receive `TradeCaptureReport` messages in real time
2. Receive the EOD net position summary file as a reconciliation check

Neither alone is a "clearing submission" in the CCP sense, but together they provide the data a clearing counterparty needs for bilateral or CCP-mediated clearing.

---

## Recommendation

### 1. Rename and re-label the file throughout EOD documentation

Replace all uses of "settlement file for clearing submission" with "end-of-day net position summary file." This is accurate: the file summarizes net positions per (account, instrument) for a business day.

### 2. Add a scope boundary note to Rule EOD-6

Add a note immediately after the column table:

> **Scope boundary — net position summary only:** The settlement file is a **net position summary**, not a trade-level clearing file. It contains one row per `(accountId, instrumentId)` pair with aggregated quantities; it does not contain individual trade records, execution prices, trade IDs, counterparty identifiers, or settlement instruction details. This file is suitable for: (1) end-of-day position reconciliation, (2) daily risk reporting, (3) bilateral clearing arrangements where a clearing counterparty accepts net positions by agreement.
>
> **Trade-level clearing data:** Operators requiring individual trade records for CCP clearing submission must use the drop copy stream (Feature 017). The `TradeCaptureReport` (35=AE) messages delivered via drop copy carry individual fill details (price, quantity, execution timestamp, trade ID) and constitute the trade-level data source for clearing in v1. Network submission to a CCP is out of scope for v1; see design.md §2.4.

### 3. Update design.md scope section

Change: "Network submission to clearing counterparty (v2)"

To: "Trade-level CCP clearing submission (v2) — operators use drop copy (Feature 017) for trade-level clearing data in v1; the EOD net position summary file supplements but does not replace the trade-level record."

### 4. Update design.md design decision table (line 15)

Change: "Operator is responsible for onward delivery to clearing counterparty."

To: "Operator is responsible for onward delivery of the net position summary to their back-office or bilateral clearing counterparty. For trade-level CCP clearing, operators use the drop copy stream (Feature 017)."

---

## Summary of Recommended Changes

| Document | Location | Change |
|----------|----------|--------|
| `requirements.md` | Rule EOD-6, after column table | Add scope boundary note: net position summary only; drop copy is trade-level source |
| `design.md` | Scope section ("not in scope") | Update "Network submission to clearing counterparty" line |
| `design.md` | Design decision table row for settlement file format | Update "clearing counterparty" reference to clarify bilateral/net-position use |
