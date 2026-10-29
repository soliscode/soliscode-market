# ADR 047 — RFQ speaks standard FIX 4.4 on the order-entry sessions: QuoteRequest out to the dealers, Quote back to the requester, QuoteResponse for every outcome, no extension tags for the core

**Status:** Accepted (2026-10-29). Decisions 1, 2 and 6 were taken by the user; the rest were made
in T-0300 (#300). The simulator project reviews the contract before any RFQ code changes. Item RQ-0 of the RFQ roadmap
(`features/011-rfq-engine/roadmap.md`). The contract itself is the "RFQ over FIX 4.4" section of
`api-contracts.md`. This ADR records why it is shaped as it is.

## Context

Feature 011 specified RFQ over a dedicated FIX 4.4 port, with QuoteStatusReport (35=AI) as the
venue's message for nearly everything: the invitation to dealers (QuoteStatus 10), the
requester's acknowledgement and counters (16), done-away notices (17), with `Text` telling the
uses apart. The code check of 2026-10-29 (roadmap, research notes) found:

- **The values are not FIX 4.4.** The venue's own dictionary (`market-session/.../artio/FIX44.xml`)
  defines QuoteStatus 0–15 only: 16 (Active) and 17 (Canceled) are FIX 5.0. QuoteRespType stops at
  6, QuoteCancelType at 4, and QuoteRequestRejectReason has no 11. The FIX 4.4 Quote has no
  QuoteStatus field, so a dealer's "pass" as Quote with QuoteStatus 11 cannot be sent on 4.4.
- **A standard client can't use it.** An RFQ client written to FIX 4.4 (or to FXall, Bloomberg or
  Tradeweb conventions) expects a QuoteRequest to arrive at the dealer and a Quote at the
  requester. A QuoteStatusReport carrying an invitation in `Text` is a venue dialect.
- **The dedicated port was never built.** RFQ runs on the order-entry acceptor; the `rfq-port`
  setting is bound and unused.

The venue is an intermediary between requesters and dealers. The FIX 4.4 RFQ messages already
describe that: the requester's QuoteRequest is passed on to the dealers, each dealer's Quote is
passed on to the requester, and the requester's QuoteResponse (hit/lift, counter, cover, done
away, pass, expired) is how the quote providers learn the outcome.

## Decision

1. **Standard FIX 4.4 RFQ messages** (user, 2026-10-29). The venue sends each message type where
   FIX puts it: a QuoteRequest (35=R) to each dealer it invites, a Quote (35=S) to the requester
   for each dealer quote, a QuoteResponse (35=AJ) to each dealer when the RFQ ends or a counter
   is made, QuoteRequestReject (35=AG) for a refused request, QuoteStatusReport (35=AI) only for
   status (accepted, rejected, removed, expired, cancelled, not found), ExecutionReports for fills.
   - *Rejected:* keeping QuoteStatusReport as the carrier with `Text` to tell uses apart. It is a
     dialect, and it needs FIX 5.0 values.
2. **RFQ runs on the order-entry sessions** (user, 2026-10-29), governed by each session's RFQ
   role (REQUESTER, DEALER or BOTH, Feature 011 Rule RF-PR). The dedicated RFQ port is retired
   from the design, and the unused `rfq-port` setting with it.
   - *Rejected:* a separate RFQ acceptor. More to run and configure, and the FXall-style venues
     carry RFQ and orders on one session.
3. **No extension tags for the core.** Everything up to the roadmap's Phase 3 is expressed in the
   FIX 4.4 dictionary as it stands:
   - named dealers are Parties in the QuoteRequest's NoRelatedSym entry with PartyRole 35
     (Liquidity Provider); no named dealer asks all eligible dealers. (RespondentType 1172 and
     TargetParties, the FIX 5.0 ways, are not needed.)
   - a dealer declines with QuoteRequestReject (35=AG) and QuoteRequestRejectReason 10 (Pass), the
     FIX 4.4 way, not a Quote with QuoteStatus 11;
   - the RFQ's end reaches each dealer as a QuoteResponse with a FIX 4.4 QuoteRespType: 5 (Done
     Away), 4 (Cover), 3 (Expired) or 6 (Pass). QuoteRespType 7 and 8 (FIX 5.0) are not needed.
   Extensions are added only when a later phase needs one (request for stream, last look), each
   documented in the contract with the FIX version it comes from.
   - *Rejected:* adopting the FIX 5.0 SP2 RFQ tags up front, as the roadmap first assumed. The
     4.4 dictionary turned out to cover the core.
4. **Two id spaces, so no client learns another's ids.** The requester's QuoteReqID and the
   dealers' QuoteIDs are the clients' own, unique within their session, echoed back to them. The
   venue gives each RFQ its own id, which is the QuoteReqID the dealers see, and each quote
   revision a QuoteID of its own, which is the QuoteID the requester sees and accepts. A dealer's
   quote revision is a new venue QuoteID, so a requester never accepts a price it was not shown.
   Both legs of a trade carry one TradeReportID (571), the one drop copy reports.
5. **The QuoteCancel is the dealer's.** FIX 4.4 sends QuoteCancel from the originator of quotes;
   a requester ends its RFQ with QuoteResponse QuoteRespType 6 (Pass). This removes the ambiguity
   behind today's defect where any QuoteCancel cancels the RFQ.
6. **Quote presentation is a setting** (user, 2026-10-29): `LIVE`, each quote shown to the
   requester as it arrives and executable at once, or `SEALED`, all shown when the window closes.
   Per instrument or group, with a venue default of `LIVE`, which is how Tradeweb, Bloomberg,
   MarketAxess and FXall work.
7. **Refusals follow the message refused.** A refused QuoteRequest gets QuoteRequestReject; a
   refused Quote or QuoteCancel gets a QuoteStatusReport with QuoteStatus 5 (Rejected) or 9 (Quote
   Not Found); a QuoteResponse or NewOrderSingle that cannot trade gets an ExecutionReport with
   ExecType 8 (Rejected), as an order would; a message the session is not entitled to send, or
   that names nothing the venue knows, gets BusinessMessageReject (35=j) with BusinessRejectReason
   6 (Not Authorized) or 1 (Unknown ID). The reason is always in `Text` (58), since the 4.4
   QuoteStatusReport has no QuoteRejectReason.
8. **What losing dealers learn is a setting**, `NONE`, `TRADED_AWAY` (the default), `COVER` or
   `BEST`, replacing the boolean `done-away-notification`. Under `NONE` a losing dealer is told only
   that its quote was removed (QuoteStatusReport QuoteStatus 6); it is not told a trade happened.

9. **One id space per session, and RFQ reports marked** (after the simulator's review). A
   session's ClOrdIDs, the QuoteIDs it sends as a dealer and the QuoteRespIDs it sends as a
   requester are unique across all three, so an ExecutionReport's ClOrdID (the QuoteRespID for the
   requester, the QuoteID for the dealer) always names one thing the session sent; every RFQ
   ExecutionReport also carries OrdType `D` (Previously Quoted). The 4.4 ExecutionReport has no
   QuoteID field, so the dealer's quote can only be named through ClOrdID.
10. **RFQs follow the order book** (user, 2026-10-29). An RFQ is opened, quoted and accepted only
    while its instrument trades continuously; when the instrument leaves continuous trading (the
    close, a break, a halt, a suspension), its open RFQs end. Like Day orders, nothing of RFQ
    outlives the trading session, so the end of day has no RFQ step.
    - *Rejected:* separate RFQ trading hours per instrument. More to configure, and no market in
      the survey needs RFQ while the same instrument's book is closed.
11. **One trade per RFQ.** The first acceptance ends the RFQ and uses the accepted quote whole;
    `quantity-matching` only decides the traded quantity. Several quotes filling one request is
    RQ-28.

## Consequences

- Nearly every RFQ message the venue sends today changes shape: the invitation becomes a
  QuoteRequest, presentation becomes Quotes, notices become QuoteResponses. RQ-1 to RQ-3 build it;
  existing RFQ clients (the simulator, the venue's tests) move to the contract. Feature 011's
  rules that name 16, 17, Quote-with-11, the requester's QuoteCancel or the RFQ port are
  superseded where they differ, as its requirements note.
- The venue keeps two id maps per RFQ (requester ids, dealer ids, its own), bounded as the RFQ
  mappings are (ADR 044).
- `market.rfq.done-away-notification` is retired in favour of the feedback setting; start-up
  refuses it with the new key's name (RQ-4).
- A client written to FIX 4.4 RFQ, or to FXall's or Bloomberg's 4.4 conventions, needs no venue
  dictionary beyond the standard one.

## Related

Feature 011 (RFQ engine) and its roadmap; ADR 044 (bounded RFQ mappings); ADR 045 (ExecID from
the journal, which RQ-6 extends to RFQ); Feature 041 (naming an instrument by SecurityID);
T-0288 (prices held exactly or refused); `api-contracts.md`, "RFQ over FIX 4.4".
