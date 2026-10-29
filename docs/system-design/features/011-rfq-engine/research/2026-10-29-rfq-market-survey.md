> Research note for T-0299, 2026-10-29. A snapshot: claims tagged [src] cite a primary source; [practice] is market practice without a public document. Not maintained.

# RFQ market survey: what a venue must do to mimic most electronic RFQ markets

Prepared 2026-10-29 for the RFQ roadmap (FIX 4.4 CLOB + RFQ venue) and the RFQ market simulator.

**How to read this.** Claims tagged **[src]** are backed by the cited primary or near-primary source (rule text, venue spec, regulator page). Claims tagged **[practice]** are well-established market practice that I could not tie to a public primary document in this pass (most dealer-to-client platform rulebooks and FIX specs are behind member logins). Treat [practice] items as "expected behaviour to simulate", not as quotations.

---

## 0. The common skeleton

Every RFQ market surveyed is a variation on one state machine:

```
Requester ──QuoteRequest(R)──▶ Venue ──fan-out──▶ N responders (dealers / makers / LPs)
            ◀──Quote(S) × N ─── (aggregated, optionally with resting book prices)
Requester ──accept (QuoteResponse AJ hit/lift, or NewOrderSingle D referencing QuoteID)──▶ Venue
Venue ──(optional last look / dealer confirm)──▶ winning dealer
Venue ──ExecutionReport(8) to both, QuoteResponse/QuoteStatus "done away"/"cover" to losers──▶ all
Venue ──post-trade: trade publication (APA/TRACE/SDR), drop copy, clearing/STP──▶
```

The axes along which venues differ:

| Axis | Range seen in the wild |
|---|---|
| Initiator | client (D2C), any member (all-to-all), dealer on behalf of client (Eurex EnLight sales desks) |
| Fan-out | 1 (single-dealer/"callout"), selected N (typ. 3–5 for credit/rates, up to ~20 in FX), all participants (all-to-all, CME broadcast RFQ) |
| Identity | disclosed both ways; requester anonymous to dealers; fully anonymous with venue (or CCP) as matched principal; disclosed only post-trade to the winner |
| Side | one-way (buy or sell) or two-way (request for market; side withheld) |
| Size | disclosed, hidden, or ranged |
| Quote firmness | firm (executable), subject/indicative, firm with last look |
| Time | time-in-competition (RFQ lifetime, e.g. FXall multi-dealer 120 s), per-quote validity ("on-the-wire" timer), streaming until cancelled (RFS) |
| Execution | requester hits/lifts manually; rules-based auto-execution (Tradeweb AiEX, MarketAxess Auto-X); auction-style allocation across makers (Deribit multi-maker) |
| Post-trade feedback to dealers | done/traded away, cover, best/level, nothing |
| Instrument shape | single instrument; multi-leg package; list (N independent lines); portfolio (N lines priced as one) |
| Price convention | price, yield, spread to benchmark (with/without spotting), forward points, premium/vol, net package price |
| Hybrid with book | none; resting firm orders must be shown to requester (CFTC SEF); responses are orders into the book (CME); RFQ-to-book escalation |

---

## 1. Dealer-to-client fixed income (Tradeweb, Bloomberg, MarketAxess)

### 1.1 Workflow

- **Initiator / fan-out.** The buy-side client sends an RFQ for a specific bond (CUSIP/ISIN), side and size to a chosen set of dealers. Typical credit fan-out is 4–6 dealers; Treasuries 3–5 **[practice]**. Tradeweb's SEF filing describes a *Standard RFQ* (chosen providers) and an *All-RFQ (ARFQ)* "transmitted to all Participants" **[src: Tradeweb SEF rule filing, https://www.cftc.gov/filings/orgrules/rule011516twsefsef003.pdf]**.
- **Disclosure.** Classic D2C RFQ is fully disclosed both ways — Tradeweb describes its RFQ model as "a fully-disclosed trading protocol" **[src: https://www.sec.gov/comments/s7-16-10/s71610-132.pdf]**; Bloomberg describes RFQ as "a fully disclosed directed bilateral negotiation workflow" **[src: Bloomberg comment letter to FINRA RN 26-15, https://www.finra.org/sites/default/files/NoticeComment/Bloomberg_Gregory%20Babyak_26-15_9.29.2026.pdf]**. MarketAxess *Open Trading* is the counter-example: anonymous all-to-all, MarketAxess acting as matched-principal counterparty (risk-factor language on "matched principal trades") **[src: https://www.sec.gov/Archives/edgar/data/1278021/000156459019013062/R9.htm]**. A single Open Trading request can receive disclosed dealer responses *and* anonymous responses from other investors and dealers side by side **[src: https://www.fi-desk.com/marketaxess-rides-all-to-all-and-volume-growth-to-record-revenues-in-q1/]**.
- **One-way vs two-way.** One-way RFQ is the default in credit. *Request for Market* (two-way, side withheld) is common in rates/Treasuries and in packages, to hide direction **[practice]**. In FIX, omitting Side in QuoteRequest means a two-way quote is requested (FXall's FIX spec states this explicitly, and it is the FIX convention) **[src: FXall FIX API, https://developers.lseg.com/content/dam/devportal/api-families/fx-venues/cash-rfq-fix/refinitiv_fxall_fx_trading_fix_api.pdf]**.
- **Firmness and timers.** Quotes are firm for an "on-the-wire" (OTW) window shown next to each dealer's level; when the OTW timer lapses without action the dealer may refresh the quote and start a new window **[src: Tradeweb SEF filing above]**. The RFQ itself has a time-in-competition (client-set, typically seconds to a few minutes) **[practice]**. Dealers may also respond "subject" (indicative) and require a confirmation step on acceptance (dealer "last look" equivalent in bonds) **[practice]**.
- **Execution.** Client hits/lifts one quote; the dealer is usually given a short confirm/"dealer affirm" step in some protocols **[practice]**. Partial fills are not normal in single-bond RFQ — it's all-or-none on the requested size **[practice]**.
- **Auto-execution.** Tradeweb *AiEX* auto-executes RFQs against pre-programmed rules: "minimum number of quotes received, composite price tolerance, liquidity score, and quotes required to disregard composite"; a trade escalates to the trader if any rule fails; a list may contain both manual and AiEX-eligible lines **[src: https://cdn.tradeweb.com/sites/reimaginingRFQ/index.html ; https://www.tradeweb.com/newsroom/media-center/insights/blog/reimagining-rfq-for-credit-the-building-blocks-to-a-truly-flexible-approach/]**. AiEX was ~54% of IG RFQ tickets in 2021 **[src: https://www.marketsmedia.com/automated-etf-execution-grows-at-tradeweb/]**. MarketAxess *Auto-X* is the equivalent, and its 2019 auto-responder lets investors *respond* automatically to Open Trading requests — i.e. automation on the responder side too **[src: https://s201.q4cdn.com/767283836/files/doc_news/2019/06/21136pdf.pdf]**.
- **Counter / negotiation.** Supported in Bloomberg inquiry/negotiate and in some Tradeweb protocols (client counters a level, dealer accepts/refreshes) **[practice]**. FIX has first-class support: QuoteResponse QuoteRespType=2 Counter.

### 1.2 What dealers see

- Requester identity (disclosed protocols), side, size, number of dealers in competition **[practice]**.
- After the trade: **Done** (won), **Traded away / Done away** (lost), **Cover** (you were second-best) — and on many platforms the **cover price** or the winning level is fed back. FIX 4.4 QuoteRespType enumerates exactly these: 1 Hit/Lift, 2 Counter, 3 Expired, 4 Cover, 5 Done Away, 6 Pass; FIX 5.0 adds 7 End Trade and 8 Timed Out **[src: FXall FIX spec enum list, above]**.
- MarketAxess uses "best disclosed dealer cover price" as the benchmark for its price-improvement statistics **[src: https://www.businesswire.com/news/home/20230124006139/en/MarketAxess-Reports-Fourth-Quarter-and-Full-Year-2022-Results]** — the cover price is a first-class venue datum.

### 1.3 Price conventions

- **Credit IG**: quoted as spread to a benchmark Treasury (bps), then "spotted" — converted to price using a benchmark price snapped at execution; HY and distressed in price; munis in yield or price; Treasuries in price (32nds historically, decimals) or yield for bills **[practice]**. Tradeweb's European credit portfolio spread trading quotes each bond as "a spread to a government benchmark, with levels fixed at execution" **[src: https://www.tradeweb.com/newsroom/media-center/news-releases/tradeweb-launches-spread-trading-for-european-credit-portfolios/]**.
- **Net spotting**: hedge Treasuries for spread trades are netted and executed on the Treasury venue **[src: https://www.tradeweb.com/newsroom/media-center/news-releases/tradeweb-introduces-enhanced-functionality-for-portfolio-trading/]**.
- FIX fields: PriceType(423) (1 percentage-of-par, 6 spread, 9 yield, …), Spread(218), BenchmarkCurveName(221)/BenchmarkCurvePoint(222), BenchmarkSecurityID(699), BenchmarkPrice(662)/BenchmarkPriceType(663), Yield(236)/YieldType(235). A FIX 4.4 Quote carries one SpreadOrBenchmarkCurveData block (so one spread, not separate bid/offer spreads) plus BidYield(632)/OfferYield(634) and PriceType. Two-way spread quotes therefore need either two Quote messages or a venue extension.

### 1.4 Lists and portfolios

- **List RFQ**: N independent lines sent to dealers in one action; each line competes and executes independently; Tradeweb up to 200 lines **[src: Tradeweb AiEX page above]**. Bloomberg added ETF list trading to RFQe in 2023 **[src: https://www.thetradenews.com/?p=89180]**.
- **Portfolio trading**: a basket (typ. 10–100, Tradeweb now >2,000 line items) priced **as a whole** by one dealer; "executed in a single transaction with a single liquidity provider"; basket-level statistics displayed to guide a portfolio-level price **[src: https://www.thetradenews.com/deal-billion-dollar-credit-portfolio-trade/ ; https://www.tradeweb.com/newsroom/media-center/news-releases/tradeweb-expands-portfolio-trading-for-corporate-bonds/]**. Mechanically: dealers quote a single net level (price or spread delta vs a reference such as the venue composite) for the whole basket; on acceptance the venue explodes it into per-line trades and per-line prices for reporting **[practice]**.
- **Packages / switches / curve trades** in rates (buy one, sell another; Treasury rolls) are two-leg RFQs priced as a net spread **[practice]**.

### 1.5 Hybrid with an order book

- MarketAxess *Live Markets* adds a central order book over Open Trading ("a single view of two-way, actionable prices for the most active bonds") **[src: https://www.thetradenews.com/marketaxess-outlines-plans-open-trading-live-order-book/]**; Mid-X is a midpoint session **[src: https://www.fi-desk.com/marketaxess-mid-x-launches-in-us/]**.
- Treasury D2C RFQ on Tradeweb sits alongside D2D CLOBs; streams ("click to trade" on dealer streams) coexist with RFQ **[practice]**.

### 1.6 Treasury D2C specifics

- Same RFQ skeleton, faster (sub-second dealer auto-quoters), commonly two-way, quoted in price; packages for rolls and curve trades; strong demand for request-for-stream style executable dealer streams **[practice]**.
- Post-trade: FINRA TRACE Treasury reporting "as soon as practicable but no later than 60 minutes" (Rule 6730(a)(4), effective 2023-05-15) **[src: https://www.finra.org/rules-guidance/notices/22-27]**; end-of-day public dissemination of individual on-the-run nominal coupon trades with size caps **[src: https://www.finra.org/filing-reporting/trace ; https://www.finra.org/sites/default/files/2023-12/FINRA-2023-015-Response-to-Comments-12-14-2023.pdf]**.
- SEC Treasury central clearing mandate: eligible cash trades by 2026-12-31, repo by 2027-06-30 (per the Feb 2025 extension) **[src: https://www.broadridge.com/insights/broadridge-viewpoint-on-the-secs-response-to-sifmas-request-for-forbearance-on-the-us-treasury-rule-change]** — RFQ trades on a Treasury venue will need a "submit to FICC" STP path. (Confirm no further extension.)

---

## 2. Swap execution facilities (CFTC Part 37)

### 2.1 Rule text

- **RFQ definition, 17 CFR 37.9(a)(3)**: a system in which a participant transmits an RFQ "to no less than three market participants", who may not be affiliates of or controlled by the requester or each other **[src: https://www.law.cornell.edu/cfr/text/17/37.9]**.
- **Resting-order disclosure**, 37.9(a)(3)(i)–(ii): "At the same time that the requester receives the first responsive bid or offer", the SEF must communicate any firm bid or offer on its Order Book for the same instrument, and the requester must have "the ability to execute against such firm resting bids or offers along with any responsive orders" **[src: same]**. This is the regulatory origin of "hybrid RFQ".
- **Required vs permitted**: RFQ-to-3 and the order-book alternative apply to *Required Transactions* (swaps subject to the trade execution requirement — Made Available to Trade). *Permitted Transactions* may use any method **[src: same]**.
- **Pre-arranged crosses**: 37.9(b) — at least 15-second delay between a broker's/dealer's customer order and its own order into the Order Book **[src: same]**.
- **Package transactions**: 2020 final rule codified no-action relief allowing the swap components of certain packages to trade on-SEF via flexible means, and exempted new-issuance-bond packages from the trade execution requirement **[src: https://www.cftc.gov/LawRegulation/FederalRegister/finalrules/2020-26555.html]**.
- **Block trades**: Part 43 block thresholds by asset class/tenor; blocks may be executed away from the SEF's required methods and receive public-dissemination delays and notional caps **[practice — 17 CFR 43.6 / Appendix F; not fetched in this pass]**.
- **Live regulatory change (2026)**: CFTC NPR *SEF Order Book Requirement for Permitted Transactions*, 91 FR 55,030 (2026-08-26), proposes removing the order-book requirement for Permitted Transactions; ISDA/SIFMA (2026-09-25) support it and ask the CFTC to revisit RFQ-to-3 **[src: https://www.sifma.org/advocacy/letters/sef-order-book-requirement-for-permitted-transactions-npr ; https://www.sifma.org/wp-content/uploads/2026/10/ISDA-SIFMA-Comment-Letter-CFTC-NPR-on-SEF-Order-Book.pdf]**. Design for a configurable minimum fan-out rather than a hard-coded 3.

### 2.2 Workflow

- D2C rates SEFs (Tradeweb TW SEF, Bloomberg BSEF): client RFQs ≥3 dealers for MAT swaps (IRS, CDX index) and typically 1+ for permitted; disclosed; one-way or two-way; packages (spread-over, swap vs Treasury, curve/butterfly, compression lists) very common **[practice]**.
- Quote firmness: firm with OTW timers (Tradeweb, above); requester sees resting book bids/offers alongside dealer quotes (37.9).
- Post-trade: SEF reports to an SDR as soon as technologically practicable (Part 43 public, Part 45 regulatory) and routes to a DCO (LCH, CME) for clearing with pre-execution credit checks (37.702(b)) **[practice]**. FXall's FIX spec carries a USI/UTI ("unique swap identifier that will be reported on the trade") and LEI per allocation, and notes "SEF trades will always use the FXall supplied value" **[src: FXall FIX spec]** — venue assigns the trade identifier.

---

## 3. FX (360T, FXall, Bloomberg FXGO)

### 3.1 RFQ vs RFS

- **RFQ**: one-shot request, dealers return a quote, client accepts within a time-in-competition. FXall: "once successfully initiated, a multi-provider RFQ will last for 120 seconds … There is no timeout period for a single provider RFQ" **[src: FXall FIX spec, §Request for Quote States]**.
- **RFS (request for stream)**: the request opens a subscription; dealers *stream* continually refreshed firm prices until the client deals or cancels. 360T describes RFS as its traditional workflow, now complemented by streaming NDFs and resting orders **[src: https://www.360t.com/wp-content/uploads/2024/01/360T_FactCard_Streaming-NDFs.pdf]**; FXall offers "real-time streaming price quotes via a RFS (Request For Stream) from multiple fully disclosed liquidity providers" **[src: https://www.refinitiv.com/en/products/fxall-electronic-trading-platform]**. In FIX, both RFQ and RFS are initiated with QuoteRequest(35=R) **[src: FIX forum, https://forum.fixtrading.org/t/request-for-quote-rfs-vs-request-for-stream-rfs/13541]**; the difference is whether the dealer sends one Quote or a stream of replacing Quotes against the same QuoteReqID.
- **FXall FIX flow** (concrete, public): QuoteRequest(R) → optional QuoteStatusReport(AI) ("receipt of a quote request or forwarding the quote to dealer intervention", status 10 = Sent to Dealer Intervention) → Quote(S) (repeated) → client deals with NewOrderSingle(D) or NewOrderMultileg(AB) referencing QuoteID → ExecutionReport(8) from the provider (fill or reject) → venue mirrors an ExecutionReport with the MTF execution timestamp. Providers withdraw with QuoteCancel(Z): QuoteCancelType 1 = rescind this quote (more may follow) vs 4 = cancel (no more quotes). QuoteRequestReject(AG) reasons include 10 = Pass, 9 = No inventory. Client cancels the whole RFQ with QuoteCancel(Z) on the QuoteReqID; venue fans the cancel out to all providers. Absent Side = two-way request. Multi-provider batches, allocations with LEI/UTI per leg **[src: FXall FIX spec]**.
- **FXall "Forward First"**: negotiate forward points by RFQ, winner gets QuoteResponse(AJ) "End Trade", losers get QuoteCancel(Z), spot fixed later by a separate fixing order **[src: FXall FIX spec, Appendix]** — a real example of a two-stage (points now, spot later) RFQ.

### 3.2 Products and legs

- Spot, outright forward, FX swap (near/far legs; price = spot + swap points; quote carries forward points per leg), NDF (cash-settled, fixing date + source; 360T's SEF guide: NDFs traded by RFQ on the SEF **[src: https://www.cftc.gov/filings/orgrules/rule111620360tsef006.pdf]**), NDS, block/multi-leg (many legs with different dates/amounts, priced as a net), options (premium or vol quote; FXall "Request for Premium Quote"/"Request for Vol Quote" with leg deltas) **[src: FXall FIX spec]**.
- Allocations at RFQ time (fund-level splits) are routine **[src: FXall FIX spec]**.

### 3.3 Last look

- LPs may hold the client's acceptance for a price/validity check and reject. FX Global Code Principle 17 governs it; GFXC guidance says "any delay that is additional to what is required to complete the price and validity check is considered contrary to Principle 17" (no additional hold time), and recommends disclosing min/max last-look times **[src: https://e-forex.net/does-new-last-look-guidance-go-far-enough-to-allay-fx-market-concerns/ ; https://globalfxc.org/uploads/instructions_liquidity_provider_disclosure_cover_sheet.pdf]**. FXall offers a protocol letting users choose whether to use last-look liquidity **[src: https://www.marketsmedia.com/thomson-reuters-adopts-protocol-for-last-look-liquidity/]**.
- Venue implications: an acceptance can end in **Rejected by LP**; the venue must time the hold, record hold-time and reject-rate metrics per LP, and expose them for TCA.

### 3.4 Disclosure and book interaction

- RFQ/RFS are disclosed, relationship-based; the order book (ECN) is anonymous **[src: https://mondovisione.com/media-and-resources/news/thomson-reuters-to-champion-higher-industry-standards-for-fx-trading-new-provi-2015528/]**. 360T lets e-FX desks stream into the limit order book via FIX **[src: https://www.360t.com/wp-content/uploads/2020/10/360T_Market-Data-Services.pdf]**.
- What dealers see: requester identity, pair, amount, dates, side (or two-way); after the trade, usually only win/lose; cover is rarely disclosed in FX **[practice]**.

---

## 4. Listed derivatives, equity block, ETF, crypto

### 4.1 Exchange RFQ for derivatives (Eurex EnLight, Euronext)

- **Eurex EnLight**: on-exchange RFQ for equity/index/fixed-income options and futures and FX derivatives; buy-side requester controls who receives the RFQ and what responders see — "price, size, side, and identity"; full anonymity available; responders are Eurex liquidity providers; **only the buy side can aggress**; deals go straight to Eurex for immediate conclusion (no TES approval step, no failure risk); negotiation stage; "working delta" (delta-hedge leg) for options **[src: https://www.eurex.com/ex-en/trade/market-models/enlight]**. Requester flow over FIX: QuoteRequest(R) → Quote(S) → QuoteResponse(AJ) → confirmation **[src: TT FIX docs, https://library-test.tradingtechnologies.com/ja/tt-fix/tt-fix-order-routing/tt-fix-message-conversations/eurex-enlight-quoting-and-response-messages/]**. A FIX-forum thread notes FIX gives no standard way to *amend* a quote request and that QuoteResponse can "end a negotiation" **[src: https://forum.fixtrading.org/t/cancel-and-replace-rfq-quote-requests-for-xetra-enlight-autoexecution/16679]**.
- **Euronext**: published RFQ functional spec for cash markets (ETFs/funds) **[src: https://connect.euronext.com/sites/default/files/it-documentation/request-quote-detailed-functional-specification-euronext-cash-markets-external-v53550.pdf]**; Euronext Block MTF is an LIS conditional/firm-order dark book on Optiq (not RFQ) **[src: https://connect2.euronext.com/sites/default/files/it-documentation/Euronext%20Block%20MTF%202.0%20-%20functional%20overview%20%20service%20description%20-%20v3.1.pdf]**; derivatives wholesale/block trades are validated on Optiq **[src: https://www.euronext.com/en/news/extension-time-validate-pending-wholesale-orders-and-block-trades-for-all-euronext-derivatives]**.

### 4.2 Exchange broadcast RFQ (CME, Cboe)

- **CME Globex**: RFQ is an anonymous *market-wide broadcast* via market data; the requester may indicate one side or none; responders answer with ordinary orders or Mass Quotes **into the central book** — there is no private quote channel. Used for futures/spreads lacking depth; creating a user-defined spread (UDS: legs, ratios, deltas) via SecurityDefinitionRequest also triggers an RFQ **[src: https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/715686094/iLink+Request+for+Quote ; https://www.cmegroup.com/education/request-for-quote.html]**.
- **Cboe options**: RFQ-like price discovery is implemented as auctions — COA (complex order auction, "an automated request-for-responses process"), AIM/C-AIM (agency order price-improvement auction against a facilitation), SAM/C-SAM (solicitation) **[src: https://www.sec.gov/files/rules/sro/cboe/2025/34-104525-ex5.pdf ; https://www.govinfo.gov/content/pkg/FR-2012-09-17/pdf/2012-22788.pdf]**. These are "RFQ-shaped auctions" fully integrated with the book and subject to its priority rules.

### 4.3 ETF RFQ (Tradeweb ETF, Bloomberg RFQe)

- Disclosed D2C RFQ to selected LPs, one-way or two-way, list trading (Bloomberg RFQe added list trading in 2023) **[src: https://www.thetradenews.com/?p=89180]**; risk vs NAV-based pricing; auto-execution rules (Tradeweb automated ETF execution) **[src: https://www.marketsmedia.com/automated-etf-execution-grows-at-tradeweb/]**; Bloomberg FIX implementation builds on FIX 4.4 and 5.0 **[src: https://assets.bbhub.io/professional/sites/27/TB-Canada-Technological-Requirements-Disclosure-20260630.pdf]**.

### 4.4 Crypto block RFQ (Deribit, Paradigm)

- **Deribit Block RFQ** (public API): taker defines a multi-leg structure (instrument, direction, amount per leg) plus at most one **hedge leg** (price fixed by taker); optional target `makers` list (empty = all makers); `disclosed` default true, anonymous only if ≥5 makers targeted; `trade_allocations` to sub-accounts/broker clients; makers post bids/asks with `execution_instruction` `any_part_of` (default, partial-fillable) or `all_or_none`; AON wins ties at same price; **multi-maker** fills aggregate several makers' quotes and execute the whole block at the last matched price; RFQ states open/filled/cancelled/expired **[src: https://docs.deribit.com/api-reference/block-rfq/private-create_block_rfq.md ; https://support.deribit.com/hc/en-us/articles/25951371614621]**. A **taker rating** (how often the taker lets RFQs expire/cancel after receiving quotes) is shown to makers — a reputational control for anonymous requesters **[src: same support article]**.
- **Paradigm**: multi-dealer RFQ aggregator routing to CME/Deribit/Bit.com for clearing; anonymity per RFQ, anonymous requires ≥3 LPs; only the executed desk is revealed post-trade; multi-leg RFQs **[src: https://paradigm.co/help/getting-started/unified-markets]**.

### 4.5 Book interaction

- Exchange RFQs generally print as block/off-book trades (with LIS/block thresholds) or execute in the book (CME, Cboe auctions). Hybrid examples: Deribit lets RFQ quotes aggregate across makers; Cboe auctions allocate against book interest.

---

## 5. Regulatory and post-trade aspects common to RFQ venues

### 5.1 Pre-trade transparency (EU)

- Original MiFIR/RTS 2 Annex I required RFQ systems to publish quotes "no later than when they become executable" (subject to LIS/SSTI waivers) **[src: ESMA Q&A, https://www.handbook.fca.org.uk/L3G/MIFId/esma70-872942901-35_qas_transparency_issues.pdf]**.
- **Changed**: the MiFIR review (Reg. (EU) 2024/791) limits non-equity pre-trade transparency to CLOB and periodic-auction systems; ESMA: RFQ and voice systems in non-equity instruments "are no longer within the scope of mandatory pre-trade transparency", so no waiver is needed **[src: ESMA public statement, https://www.dirittobancario.it/wp-content/uploads/2024/03/ESMA74-2134169708-7163-Public-statement-on-specific-revised-MiFIR-provisions.pdf ; ESMA perimeter opinion 2026, https://www.regulationtomorrow.com/2026/05/esma-updates-opinion-on-the-trading-venue-perimeter/]**. Equity RFQ (ETFs) remains in scope under Art. 3/4 with the LIS waiver.
- Post-trade: new Article 11a deferral regime for bonds (size/liquidity buckets, fixed deferral periods) **[src: https://www.regulationtomorrow.com/2024/12/esma-mifir-review-final-report-review-of-rts-2-on-transparency-for-bonds-structured-finance-products-and-emission-allowances-and-rts-on-reasonable-commercial-basis/]**. Venue publishes (it is the trading venue, not an APA, for on-venue trades) with deferral flags.

### 5.2 US post-trade

- TRACE: corporate bonds within 15 minutes (Rule 6730(a)(1)), with a pending move to 1 minute **[src: https://www.finra.org/filing-reporting/trade-reporting-and-compliance-engine-trace/trace-reporting-timeframes ; https://www.sec.gov/files/rules/sro/finra/2024/34-100006.pdf]**; Treasuries within 60 minutes, end-of-day capped dissemination of on-the-runs (above). ATS trades carry ATS identifiers; both sides report (dealer-side) with the venue assisting **[practice]**.
- Swaps: Part 43/45 SDR reporting by the SEF; block delays and caps.
- Best-execution evidence: FINRA RN 26-15 (2026) is modernising best-ex guidance with fixed-income and RFQ evidence in view **[src: https://www.finra.org/rules-guidance/notices/comment/financial-information-forum-fif-comment-regulatory-notice-26-15]**.

### 5.3 Best execution evidence the venue is expected to keep and export

Per RFQ: requester, dealers asked (and who declined/passed), every quote with timestamps (received, refreshed, withdrawn), winning quote, **cover price**, number of responses, time in competition, composite/benchmark at time of request and execution, last-look hold time and outcome, counter history. Price-improvement statistics are computed against cover (MarketAxess, above). This is also the audit trail (CAT does not cover bonds; MiFID RTS 25 timestamps; CFTC 37.205 audit trail) **[practice / partly src]**.

### 5.4 Drop copy, clearing, STP

- Drop copy of RFQ executions to both sides' middle office and to clearing brokers; allocations (pre- or post-trade); UTI/USI and LEI on the trade (FXall); CCP submission (SEF → DCO; Treasuries → FICC from 2026-12-31; listed → exchange CCP; crypto → exchange); pre-trade credit/limit check before quotes go to the requester (SEF 37.702(b), FX prime-broker limits) **[mixed src/practice]**.

---

## 6. FIX message usage and FIX 4.4 vs 5.0 differences

| Step | FIX message | Key tags |
|---|---|---|
| Request | QuoteRequest 35=R | QuoteReqID 131; NoRelatedSym 146 group: Instrument, Side 54 (absent ⇒ two-way), OrderQty 38, QuoteType 537 (0 indicative, 1 tradeable, 2 restricted tradeable, 3 counter), QuoteRequestType 303 (1 manual, 2 automatic), ValidUntilTime 62 / ExpireTime 126, SettlType/SettlDate/SettlDate2/OrderQty2 (FX swap), PriceType 423, Spread/benchmark block, Stipulations, QuotReqLegsGrp (legs), Parties (target dealers via custom PartyRole in 4.4) |
| Reject | QuoteRequestReject 35=AG | QuoteRequestRejectReason 658 (incl. Pass, no inventory) |
| Ack / status | QuoteStatusReport 35=AI, (or QuoteAck 35=b in 4.2-style venues, CME) | QuoteStatus 297 |
| Quote | Quote 35=S | QuoteID 117, QuoteReqID, Bid/OfferPx, Bid/OfferSize, Bid/OfferSpotRate, Bid/OfferForwardPoints (FX), BidYield/OfferYield, ValidUntilTime, QuoteType, legs (LegBidPx/LegOfferPx in 5.0) |
| Withdraw | QuoteCancel 35=Z | QuoteCancelType 298 (1 by symbol/rescind, 4 all) |
| Accept / counter / pass | QuoteResponse 35=AJ | QuoteRespID 693, QuoteRespType 694 (1 hit/lift, 2 counter, 3 expired, 4 cover, 5 done away, 6 pass; 5.0: 7 end trade, 8 timed out), Side, price, QuoteID |
| Alternative accept | NewOrderSingle 35=D / NewOrderMultileg 35=AB with QuoteID 117, OrdType=D (previously quoted) | used by FXall, 360T |
| Execution | ExecutionReport 35=8 (or 35=AE TradeCaptureReport for block/off-book prints) | |
| Streaming | repeated Quote 35=S on one QuoteReqID, or MassQuote 35=i (dealer streams many instruments, CME responses) | |
| Lists | QuoteRequest with multiple NoRelatedSym entries (one per line), or venue-specific list grouping | |

**FIX 4.4 vs 5.0 SP2 differences that matter**

- **Target respondents**: 4.4 has no standard "who should receive this RFQ" field; venues use Parties with a custom role. 5.0SP1+ adds RespondentType(1172) (all participants / specified / all market makers / primary MM) and TargetParties; PrivateQuote(1171).
- **QuoteResponse** types 7 End Trade and 8 Timed Out only in 5.0 (FXall uses them on 4.4 sessions as a custom extension).
- **QuoteRequestType 3 = Confirm quote** (5.0SP2) — standardises a dealer-confirm/last-look step.
- **QuoteMsgID, QuoteResponseLevel, QuoteStatus values (e.g. 19 pending end trade, 20 too late to end)** — richer quote lifecycle reporting in 5.0.
- **Leg pricing in quotes**: 5.0 adds per-leg bid/offer price fields in Quote legs; 4.4 quotes a package only as a net price unless extended.
- **Negotiation identifiers** (NegotiationMode etc., later EPs) for multi-round negotiations; 4.4 relies on QuoteRespID chains.
- FIX forum: no standard amend/replace of a QuoteRequest — venues do cancel+new **[src: FIX forum thread above]**.

Practical implication for a FIX 4.4 venue: keep the 4.4 transport but adopt the handful of 5.0SP2 tags/enums as user-defined extensions (as FXall and Bloomberg do), documented in the venue's ROE.

---

## 7. Capability matrix

Columns: **FI-D2C** (Tradeweb/Bloomberg/MarketAxess credit, rates, munis, Treasuries), **SEF**, **FX**, **LD/EQ** (Eurex EnLight, CME, Cboe, ETF RFQ), **Crypto** (Deribit, Paradigm). Cells: **R** required (absent ⇒ not credible), **C** common, **r** rare/niche, **–** not applicable.

| # | Capability | FI-D2C | SEF | FX | LD/EQ | Crypto | Tier |
|---|---|---|---|---|---|---|---|
| 1 | RFQ to N selected responders (dealer selection, configurable min/max) | R | R (≥3 for MAT) | R | R | R | **Core** |
| 2 | Time in competition (RFQ expiry) + per-quote validity, quote refresh | R | R | R | R | R | **Core** |
| 3 | Requester accepts (hit/lift) one quote; losers told done away / expired | R | R | R | R | R | **Core** |
| 4 | Dealer pass / reject with reason; quote withdraw (rescind vs cancel) | R | R | R | R | C | **Core** |
| 5 | Requester cancel RFQ; venue fan-out cancel | R | R | R | R | R | **Core** |
| 6 | One-way and two-way (request for market, side hidden) | R | R | R | C | R | **Core** |
| 7 | Disclosed identity (both ways) | R | R | R | C | C | **Core** |
| 8 | Anonymous requester / responder with min-responder rule | C (Open Trading) | r | r | C (EnLight) | R | **Core-lite** (flag + min-N) |
| 9 | Firm vs indicative/subject quotes (QuoteType) | C | C | C | C | r | **Core** |
| 10 | Pre-trade credit/limit checks before execution | C | R | R | R | R | **Core** |
| 11 | Cover/best price feedback to dealers; trade-away notices | R | C | r | r | r | **Core** (feedback level configurable) |
| 12 | Audit trail + best-ex record (all quotes, cover, N dealers, timings) | R | R | R | R | C | **Core** |
| 13 | Post-trade publication (TRACE/APA/SDR) with deferral/cap flags; drop copy | R | R | C (SEF/MTF FX) | R | C | **Core** (adapter per regime) |
| 14 | Block/LIS thresholds (size gating, reporting delays) | C | R | r | R | R | **Core** |
| 15 | Auto-execute best quote under rules (min quotes, tolerance vs composite) | R (AiEX/Auto-X) | C | C | r | r | **Core** for FI mimicry |
| 16 | Multi-leg / package RFQ with net pricing | C (switches, curves) | R (packages) | R (swaps) | R (strategies) | R | **Core** |
| 17 | Yield / spread-to-benchmark quoting, spotting | R (credit/munis) | C (spread-over) | – | r | – | **Extension (FI)** |
| 18 | List RFQ (N independent lines) | R | C (compression lists) | C (batches) | C (ETF) | r | **Extension** (high priority) |
| 19 | Portfolio trading (one net price for whole basket, explode to lines) | R (credit) | r | r | r | r | **Extension** |
| 20 | Request for stream (RFS) | C (Treasuries) | r | R | r | r | **Extension (FX)** |
| 21 | Last look (hold + accept/reject, measured) | r | r | R | – | – | **Extension (FX)** |
| 22 | Counter / multi-round negotiation | C | C | r | C (EnLight) | r | **Extension** |
| 23 | All-to-all (any member may respond, incl. buy-side) | C | C (ARFQ) | r | C (CME broadcast) | C | **Extension** |
| 24 | Hybrid: resting CLOB orders shown to requester and executable | C (Live Markets) | R (37.9) | C | R (CME/Cboe) | C | **Core** for this venue (it has a CLOB) |
| 25 | Responses into book / RFQ broadcast to market | – | r | – | R (CME) | – | Extension |
| 26 | Multi-maker fill (aggregate several quotes to fill size), partial fills | r | r | r | r | R (Deribit) | Extension |
| 27 | Auto-responder for dealers (rules-based quoting) | C | C | R (streaming LPs) | C | C | Simulator-side; venue needs only throughput |
| 28 | Allocations (pre/post-trade, LEI/UTI per allocation) | C | R | R | C | C | Extension (STP) |
| 29 | Clearing/STP to CCP (DCO, FICC, exchange CCP) | C (FICC soon R for UST) | R | C | R | R | Extension (adapter) |
| 30 | Two-stage pricing (forward points now, spot/fixing later; spotting) | C (spotting) | r | C (Forward First, NDF fixing) | r | – | Extension |
| 31 | Delta-hedge / hedge leg attached to options RFQ | – | – | r | C | R | Extension (derivatives) |
| 32 | Requester reputation metrics (taker rating, hit ratio) shown to dealers | r | r | C (internal) | r | C | Extension |

### 7.1 Core set (enough to mimic "most" RFQ markets in their basic form)

1–7, 9–14, 15, 16, 24: targeted RFQ to configurable N responders with min-N; time in competition and quote validity with refresh; firm and indicative quote types; one-way and two-way; disclosed plus an anonymity flag with min-N; requester hit/lift with done-away/cover/expired notices and configurable cover-price feedback; dealer pass and quote rescind/cancel; requester cancel; credit checks; rules-based auto-execution; multi-leg/package with net price; resting CLOB orders shown and executable alongside quotes (SEF 37.9 semantics); full audit/best-ex record; post-trade publication and drop copy with block/deferral flags.

### 7.2 Specialized extensions (ordered by breadth of markets unlocked)

1. **List RFQ** (credit, ETF, FX batches) — cheap once multi-line requests exist.
2. **Yield/spread quoting with spotting** — required to be credible in IG credit and munis.
3. **Counter/negotiation rounds** — Bloomberg, EnLight, Tradeweb.
4. **Request for stream + last look** — FX family as a whole; RFS also used in Treasuries.
5. **Portfolio trading** — whole-basket single-dealer net price, explode to lines.
6. **All-to-all / anonymous matched-principal** — MarketAxess Open Trading, Tradeweb ARFQ.
7. **Allocations, UTI/LEI, CCP submission** — SEF, FX, Treasuries (FICC 2026).
8. **Derivatives specifics** — hedge leg, multi-maker aggregation, broadcast-RFQ-into-book, auction mechanics (Cboe).
9. **Two-stage pricing** (forward-first, NDF fixing).

---

## 8. Things that may surprise

1. **EU RFQ pre-trade transparency is gone for non-equities.** After the MiFIR review, bond/derivative RFQ systems no longer publish quotes and need no waivers; only CLOB and periodic auctions do. Building "quote publication" for EU non-equity RFQ is now unnecessary; post-trade deferrals (Art. 11a) matter instead. ETF (equity) RFQ still has pre-trade rules with LIS.
2. **SEF rules are moving.** A live CFTC NPR (Aug 2026) would drop the order-book requirement for Permitted Transactions, and industry is asking to revisit RFQ-to-3. Hard-coding "3" or "always show resting orders" would be wrong; make both configurable per instrument class.
3. **The CLOB-hybrid rule is about the requester, not the dealers.** 37.9 obliges the venue to show the requester firm resting orders *at the moment the first quote arrives* and let them execute against them "along with" quotes — i.e. a unified best-of view, not a fallback. The venue already has a CLOB, so this is a cheap differentiator.
4. **FIX 4.4 lacks standard "target dealers" and "end trade/timed out"** semantics; every major venue extends 4.4 with 5.0SP2 tags. Big venues still run 4.4 sessions (FXall's spec still supports 4.2 enums alongside 4.3+).
5. **Acceptance is often a NewOrderSingle, not a QuoteResponse.** FXall and others take D/AB with QuoteID; EnLight and Tradeweb-style use AJ. A venue mimicking "most" should accept both.
6. **Partial fills are atypical in D2C RFQ** (all-or-none on the requested size), but central in crypto block RFQ (multi-maker, `any_part_of` default).
7. **Anonymity is paired with a minimum responder count and a reputational metric** (Deribit ≥5 makers + taker rating; Paradigm ≥3) — anonymity needs guardrails against fishing.
8. **Automation dominates**: Tradeweb AiEX was already ~half of IG RFQ tickets in 2021. Auto-execution rules (min quotes, tolerance vs composite) are core, which means the venue needs a **composite/reference price** service to evaluate them.
9. **Cover price is a regulatory-grade datum** (MarketAxess reports price improvement vs cover), so it must be captured exactly even when not disclosed to dealers.
10. **Treasury clearing mandate (cash by 2026-12-31)** — a Treasury RFQ venue will need an FICC submission/STP path imminently (confirm current dates).

---

## 9. Implications for the simulator

Simulated actors should cover: requesters (disclosed client, anonymous all-to-all participant, automated AiEX-style rule executor, FX RFS subscriber); dealers (auto-quoter with configurable response latency, hit ratio, pass rate, skew by requester; subject-quote dealer needing confirm; last-look LP with configurable hold time and reject rate; streaming LP); and adversarial behaviour (fishing requester who never trades — exercises taker rating and min-N; dealer quoting outside tolerance — exercises auto-ex rules; stale quotes past validity; races between accept and rescind). Scenarios should assert: done-away/cover notices, best-ex record completeness, resting-order inclusion (37.9), block thresholds, and post-trade publication content.

---

## Sources (consolidated)

- 17 CFR 37.9: https://www.law.cornell.edu/cfr/text/17/37.9
- CFTC SEF package-transaction final rule (2020): https://www.cftc.gov/LawRegulation/FederalRegister/finalrules/2020-26555.html
- SIFMA/ISDA on CFTC SEF order-book NPR (2026): https://www.sifma.org/advocacy/letters/sef-order-book-requirement-for-permitted-transactions-npr ; https://www.sifma.org/wp-content/uploads/2026/10/ISDA-SIFMA-Comment-Letter-CFTC-NPR-on-SEF-Order-Book.pdf
- Tradeweb SEF rule filing (RFQ/ARFQ, OTW timer): https://www.cftc.gov/filings/orgrules/rule011516twsefsef003.pdf
- Tradeweb AiEX / RFQ: https://cdn.tradeweb.com/sites/reimaginingRFQ/index.html ; https://www.tradeweb.com/newsroom/media-center/insights/blog/reimagining-rfq-for-credit-the-building-blocks-to-a-truly-flexible-approach/ ; https://www.marketsmedia.com/automated-etf-execution-grows-at-tradeweb/
- Tradeweb portfolio trading: https://www.tradeweb.com/newsroom/media-center/news-releases/tradeweb-expands-portfolio-trading-for-corporate-bonds/ ; https://www.tradeweb.com/newsroom/media-center/news-releases/tradeweb-introduces-enhanced-functionality-for-portfolio-trading/ ; https://www.tradeweb.com/newsroom/media-center/news-releases/tradeweb-launches-spread-trading-for-european-credit-portfolios/ ; https://www.thetradenews.com/deal-billion-dollar-credit-portfolio-trade/
- Tradeweb disclosed RFQ (SEC comment): https://www.sec.gov/comments/s7-16-10/s71610-132.pdf
- MarketAxess: https://www.sec.gov/Archives/edgar/data/1278021/000156459019013062/R9.htm ; https://s201.q4cdn.com/767283836/files/doc_news/2019/06/21136pdf.pdf ; https://www.businesswire.com/news/home/20230124006139/en/MarketAxess-Reports-Fourth-Quarter-and-Full-Year-2022-Results ; https://www.thetradenews.com/marketaxess-outlines-plans-open-trading-live-order-book/ ; https://www.fi-desk.com/marketaxess-mid-x-launches-in-us/ ; https://www.fi-desk.com/marketaxess-rides-all-to-all-and-volume-growth-to-record-revenues-in-q1/
- Bloomberg: https://www.finra.org/sites/default/files/NoticeComment/Bloomberg_Gregory%20Babyak_26-15_9.29.2026.pdf ; https://www.thetradenews.com/?p=89180 ; https://assets.bbhub.io/professional/sites/27/TB-Canada-Technological-Requirements-Disclosure-20260630.pdf
- FXall FIX API v5.1: https://developers.lseg.com/content/dam/devportal/api-families/fx-venues/cash-rfq-fix/refinitiv_fxall_fx_trading_fix_api.pdf ; https://www.refinitiv.com/en/products/fxall-electronic-trading-platform ; https://www.marketsmedia.com/thomson-reuters-adopts-protocol-for-last-look-liquidity/
- 360T: https://www.360t.com/wp-content/uploads/2024/01/360T_FactCard_Streaming-NDFs.pdf ; https://www.360t.com/wp-content/uploads/2020/10/360T_Market-Data-Services.pdf ; https://www.cftc.gov/filings/orgrules/rule111620360tsef006.pdf
- FIX: https://forum.fixtrading.org/t/request-for-quote-rfs-vs-request-for-stream-rfs/13541 ; https://forum.fixtrading.org/t/cancel-and-replace-rfq-quote-requests-for-xetra-enlight-autoexecution/16679 ; https://fiximate.fixtrading.org/legacy/en/FIX.4.4/body_505583.html ; https://inforeachinc.com/fix-dictionary/FIX.5.0SP2_EP240/fields/QuoteRequestType.html
- FX Global Code last look: https://e-forex.net/does-new-last-look-guidance-go-far-enough-to-allay-fx-market-concerns/ ; https://globalfxc.org/uploads/instructions_liquidity_provider_disclosure_cover_sheet.pdf
- Eurex EnLight: https://www.eurex.com/ex-en/trade/market-models/enlight ; https://library-test.tradingtechnologies.com/ja/tt-fix/tt-fix-order-routing/tt-fix-message-conversations/eurex-enlight-quoting-and-response-messages/
- Euronext: https://connect.euronext.com/sites/default/files/it-documentation/request-quote-detailed-functional-specification-euronext-cash-markets-external-v53550.pdf ; https://connect2.euronext.com/sites/default/files/it-documentation/Euronext%20Block%20MTF%202.0%20-%20functional%20overview%20%20service%20description%20-%20v3.1.pdf
- CME RFQ: https://cmegroupclientsite.atlassian.net/wiki/spaces/EPICSANDBOX/pages/715686094/iLink+Request+for+Quote ; https://www.cmegroup.com/education/request-for-quote.html
- Cboe auctions: https://www.sec.gov/files/rules/sro/cboe/2025/34-104525-ex5.pdf ; https://www.govinfo.gov/content/pkg/FR-2012-09-17/pdf/2012-22788.pdf
- Deribit / Paradigm: https://docs.deribit.com/api-reference/block-rfq/private-create_block_rfq.md ; https://support.deribit.com/hc/en-us/articles/25951371614621 ; https://paradigm.co/help/getting-started/unified-markets
- MiFIR: https://www.handbook.fca.org.uk/L3G/MIFId/esma70-872942901-35_qas_transparency_issues.pdf ; https://www.dirittobancario.it/wp-content/uploads/2024/03/ESMA74-2134169708-7163-Public-statement-on-specific-revised-MiFIR-provisions.pdf ; https://www.regulationtomorrow.com/2026/05/esma-updates-opinion-on-the-trading-venue-perimeter/ ; https://www.regulationtomorrow.com/2024/12/esma-mifir-review-final-report-review-of-rts-2-on-transparency-for-bonds-structured-finance-products-and-emission-allowances-and-rts-on-reasonable-commercial-basis/
- FINRA TRACE: https://www.finra.org/rules-guidance/notices/22-27 ; https://www.finra.org/filing-reporting/trade-reporting-and-compliance-engine-trace/trace-reporting-timeframes ; https://www.sec.gov/files/rules/sro/finra/2024/34-100006.pdf ; https://www.finra.org/filing-reporting/trace ; https://www.finra.org/sites/default/files/2023-12/FINRA-2023-015-Response-to-Comments-12-14-2023.pdf ; RN 26-15 comments: https://www.finra.org/rules-guidance/notices/comment/financial-information-forum-fif-comment-regulatory-notice-26-15
- Treasury clearing: https://www.broadridge.com/insights/broadridge-viewpoint-on-the-secs-response-to-sifmas-request-for-forbearance-on-the-us-treasury-rule-change

### Gaps not closed in this pass
Tradeweb/Bloomberg/MarketAxess member FIX specs and dealer-side feedback rules (login-gated); Part 43 block thresholds text; Bloomberg FXGO and 360T FIX RFS specs; Eurex EnLight T7 message-level details; final TRACE 1-minute rule status; whether Treasury clearing dates moved again after Feb 2025.
