# Market releases

Renumbered on 2026-10-20 (T-0268): these releases were made as `1.0.N` and are now `0.1.N`, with N unchanged, because versions starting `1.` are kept for public releases. Each was rebuilt from its original commit; the `Release 1.0.N` commit messages in the history keep the old numbers.

Each release is installed in the local Maven repository as `0.1.N` and tagged `v0.1.N`.
See docs/tech-design/reference/build-and-test.md, "Releases".

## Unreleased

Merged since the last release. The next `/release` uses the caller-visible changes below and
replaces this section with the release's own.

### Caller-visible changes

- **RFQ disclosure models name the other side (T-0313, RQ-13).** `market.rfq.anonymization.strategy` existed before but sent no identity under any value. Now it sets the model per venue, group or instrument, resolved when each RFQ opens. A side is named in Parties (453) by its firm id (`market.firms[*].id`), or by the CompID of a session with no firm, with PartyIDSource `D`.
  - **`FULL_DISCLOSURE`** names the requester on the dealer's invitation (inside NoRelatedSym, PartyRole 13) and on the dealer's QuoteStatusRequest answer about an open RFQ (13). It names the dealer on the Quote (35=S) shown to the requester and on the requester's QuoteStatusRequest answer naming a quote (35). On the fills, the requester's ExecutionReport names the dealer (35) and the dealer's names the requester (17, Contra Firm).
  - **`POST_TRADE`** names each side only on the fills, as above.
  - **`ANONYMOUS`, the default,** names no one, as before.
  - **No other RFQ message names anyone,** and losing dealers are never told the winner.
  - **The api-contracts Fills row changed:** the requester's fill names the dealer with PartyRole 35, not 17 as the contract said before it was built.
- **Anonymous requests need a minimum of dealers (T-0313).** Under `ANONYMOUS`, a request reaching or naming fewer dealer firms than `anonymization.min-dealers` (default 1) is refused: QuoteRequestReject 658=8, "Too few dealers for an anonymous request: *k* can be asked, at least *m* are needed". On a list, naming too few refuses the whole list ("Line *k*: ..."). A line short of logged-on dealers is refused alone.
- **A list has one disclosure model (T-0313).** A list whose lines' instruments resolve to different models is refused as a whole: 658=99, "Line *k*: lines *j* and *k* have different disclosure models".
- **Anonymous RFQ drop copy (T-0313).** Under `ANONYMOUS`, each firm's TradeCaptureReport of an RFQ trade leaves out the other side's ClOrdID and Account. OrderID and Side stay. RFQ trades journaled before this release are copied the same way. Order-book drop copy is unchanged (#382).
- **SBE schema version 13 (T-0313).** RfqEvent carries `counterpartyId` (offset 112; block 120). Entries of versions 10 to 12 are read by their own 112-byte block and name no one. A reader older than this release cannot read a schema 13 entry. Don't roll the venue back over an RFQ event journal that holds schema 13 entries, and upgrade the event feed together with the venue. From this release, the codec refuses an entry of a newer version, naming the version.
- **Database migration V17 (T-0313)** under persistence with a database: adds `rfq_anonymization_strategy` and `rfq_anonymization_min_dealers` to `market_instrument_groups`.
- **What losing dealers learn is a level per venue, group or instrument (T-0314, RQ-14).** When an RFQ trades, each other invited dealer is told by `market.rfq.dealer-feedback`, resolved when the RFQ opens and kept for its life:
  - **`NONE`:** a dealer with a live quote gets QuoteStatusReport 297=6 (Removed from Market), no Text; one that never quoted gets nothing.
  - **`TRADED_AWAY`, the default:** QuoteResponse 694=5 (Done Away), Text "Done away"; a dealer that never quoted gets QuoteStatusReport 297=6, Text "Done away".
  - **`COVER`:** the cover dealer gets QuoteResponse 694=4 (Cover), Text "Cover"; the others as `TRADED_AWAY`. The cover dealer is the dealer of the best-execution record's cover quote: the best other firm quote standing at the trade on the side traded, ties to the first received. With no such quote every loser gets 5.
  - **`BEST`:** as `COVER`, and each QuoteResponse 4 and 5 carries Price (44), the traded price.
  - **No level names the winner.** A dealer that passed, withdrew or let its quote expire is told nothing more, as before.
- **The default changed (T-0314).** Before, with `done-away-notification` left out (default `false`), a losing dealer with a live quote got QuoteStatusReport 297=6 and one that never quoted got nothing. Now the default `TRADED_AWAY` sends QuoteResponse 694=5 and QuoteStatusReport 297=6 "Done away". Set `market.rfq.dealer-feedback=NONE` for the old behaviour.
- **A cover or done-away QuoteResponse never carries BidPx or OfferPx (T-0314)**; a counter's are unchanged.
- **Database migration V18 (T-0314)** under persistence with a database: adds `rfq_dealer_feedback` to `market_instrument_groups`.

### Settings

- **Changed** `market.rfq.anonymization.strategy` (`FULL_DISCLOSURE`, `ANONYMOUS`, `POST_TRADE`; default `ANONYMOUS`): T-0313: decides which RFQ messages name the other side (above). Groups (`market.instrument-groups.groups[*].rfq-anonymization-strategy`) and instruments (`market.instruments[*].rfq.anonymization-strategy`; admin `POST` and `PATCH /admin/instruments/{id}` `rfqAnonymizationStrategy`) override it. Start-up warnings about losing dealers told nothing (now `dealer-feedback=NONE`, T-0314) use each instrument's own model.
- **Added** `market.rfq.anonymization.min-dealers` (1 to `market.rfq.max-dealers`, default 1): T-0313: the fewest dealer firms an `ANONYMOUS` request must reach. Groups set `rfq-anonymization-min-dealers` and instruments `rfq.anonymization-min-dealers` (admin `rfqAnonymizationMinDealers`). Start-up and every instrument or group change refuse a minimum out of range, and one above 1 under `ANONYMOUS` with a FIRST_RESPONSE window. Start-up warns of an anonymous minimum above the dealer firms an instrument could reach, or above its `dealers-per-request.max`.
- **Added** `market.rfq.dealer-feedback` (`NONE`, `TRADED_AWAY`, `COVER`, `BEST`; default `TRADED_AWAY`): T-0314: what losing dealers learn (above). Groups set `market.instrument-groups.groups[*].rfq-dealer-feedback` and instruments `market.instruments[*].rfq.dealer-feedback` (admin `POST` and `PATCH /admin/instruments` `rfqDealerFeedback`; `null` on a PATCH clears it).
- **Retired** `market.rfq.done-away-notification`: T-0314: start-up refuses it, naming `market.rfq.dealer-feedback` (`true` is `TRADED_AWAY`, `false` is `NONE`), whether or not RFQ is enabled.

### Tasks

- T-0313: RFQ disclosure models (RQ-13)
- T-0314: What losing dealers learn (RQ-14)

## 0.1.30 — 2026-11-10

Commit `4d1c0e23`. Full system suite: Tests run: 749, Failures: 0, Errors: 0, Skipped: 7, Flakes: 2.

Install coordinates: `com.soliscode:<module>:0.1.30`; the venue's executable jar is
`com.soliscode:market-app:0.1.30:jar:boot`.

### Caller-visible changes

- **Every RFQ's best-execution record is kept in audit and exported by the admin API (T-0309, RQ-9).** Before, nothing of an RFQ's competition was kept beyond its trade.
  - **The record:** every quote the venue accepted, in arrival order (a revision is a quote of its own), with its venue and dealer QuoteIDs, dealer, prices, sizes, ValidUntilTime, when it arrived and stopped standing, and how it ended; the dealers asked (sessions and firms) and answering (quoted or passed); the open, quoting-closed and end times and the time in competition; the outcome and the requester's Text; the trade.
  - **Ranks:** each quote standing at the end of competition is ranked on each side by price and by the venue's quote-selection strategy (user decision).
  - **The cover:** the best price, on the side the requester traded, of a standing quote other than the one executed (user decision), whatever losing dealers are told.
  - **Export:** `GET /admin/rfq/{rfqId}/best-execution` (`R` optional; 404 when none is kept, 400 for a bad id) and `GET /admin/rfq/best-execution?date=YYYY-MM-DD[&offset=n][&limit=m]` (`{date, offset, records, next}`, at most 5,000 a page, default 500), JSON with decimal prices and ISO-8601 UTC times; 500 `READ_FAILED` when the store cannot be read.
  - **Kept** in `{market.eod.output-dir}/audit/best-execution-<date>.log` (JSON lines), or, with persistence and a database, the new table `market_rfq_best_execution` (migration V16).
  - **A restart** (`restart.open-rfqs` END) gives each RFQ it ends a partial record, marked `incomplete`, until RQ-10 (#310) rebuilds open RFQs (user decision).
- **The RFQ event journal carries a journal-only event, type 15 (BEST_EXECUTION)**, its record after an ordinary entry (SBE schema version 11, message `RfqBestExecution`); a 0.1.29 reader decodes the entry and ignores it. `REQUEST_ACCEPTED` now carries the open time (`transactTimeMs`).
- **`market.rfq.max-dealers` above 1,024 is refused at start-up**, the most dealers a best-execution record lists.
- **Database migration V16 (T-0309)** under persistence with a database: adds `market_rfq_best_execution`.
- **RFQ lists: many securities in one QuoteRequest, each line quoted and traded on its own (T-0355, RQ-21).** A QuoteRequest whose NoRelatedSym (146) has 2 to `market.rfq.list.max-lines` entries is a list; each line is an RFQ of its own (its own id, `R` and digits), quoted, accepted, passed on and expired as a single request is, so one list may trade with several dealers. Before, NoRelatedSym was read as one entry.
  - **Answers:** one a line, QuoteStatusReport 297=0 (QuoteID the line's id) or a QuoteRequestReject naming the line; a refusal of the whole request is one QuoteRequestReject naming every line (the role, a duplicate QuoteReqID, more lines than the most (658=3), an instrument on two lines (99), a NoRelatedSym that is not the entries read (99), and under `reject-mode: WHOLE_LIST` any line refused, Text "Line k: …").
  - **Dealers:** `PER_LINE` (default), each line as a single request's invitation with the list's id (`L` and digits) in RFQReqID (644); or `WHOLE_LIST`, one QuoteRequest a dealer, QuoteReqID the list's id, the dealer quoting and passing by the list's id and the Instrument, and told about each line under the list's id.
  - **A QuoteResponse naming a list's QuoteReqID needs a QuoteID** (BusinessMessageReject 380=5). Cancel All and QuoteStatusRequest by the list's id cover its lines.
  - **Under AUTO_BEST** each line's fill carries the requester's QuoteReqID as ClOrdID, so a list's fills share it (OrderID and Symbol tell them apart).
  - **Named dealers (T-0379, Rule LS-6):** a list names its dealers as a whole, every line the same PartyRole 35 firms (any order, a firm twice counting once), invited to every line, or none (each line asks all). Lines naming different firms, or some none, refuse the list (658=99, "Lines j and k name different dealers"), as does naming more than `market.rfq.max-dealers` (658=8). On a list naming dealers, what follows from the named firms alone (a firm the requester may not ask; more named than a line's instrument's maximum, fewer than its minimum, more than one under Rule W-4) refuses the whole list ("Line k: …", k the line as sent) whatever `reject-mode` says; a firm with no dealer on one line's instrument's list, or too few named firms with a dealer logged on, refuses only that line. RfqCommand schema 12's line entry carries the line's number in the request (`lineNumber`, in its former padding).
  - **A single request naming dealers is checked in a new order (T-0379):** the maximum, each firm against the requester, the minimum and Rule W-4 on the firms named, then each firm against the instrument's dealer list, then the dealers logged on. A request failing two of these may be told a different one than before (for example, two firms named under FIRST_RESPONSE, one not on the instrument's list, is now 658=99 rather than 6). Under FIRST_RESPONSE, a request naming two or more firms is now refused (658=99) even when only one of them has a dealer logged on; before, it opened with that one. Too few firms named for the minimum is now told with *n* the firms named ("Fewer dealers than this instrument's minimum (3): 2 can be asked"), where before *n* was those with a dealer logged on.
- **SBE schema version 12 (T-0355):** RfqCommand carries a list's lines as a group after the named dealers (written only for a list, so a single request's command-log entry is as before); RfqEvent carries two group fields in its former padding (a reader of version 11 reads them as padding). The RFQ context log has a new record type, a list. Every process of a venue is upgraded together.
- **The order-entry engine's FIX message buffers are settings (T-0355):** `market.artio.engine.receiver-buffer-size` and `session-buffer-size` (Artio's 16 KB defaults). The order-entry SecurityList's fragments now follow the session buffer (the same size by default).
- **The message-rate throttle is per FIX session, with reject, drop or queue, disconnection, per-session overrides and a runtime switch (T-0375, Feature 027 RL-1 to RL-19).**
  - **Per session only:** the firm bucket is gone, and any `market.rate-limit.firm.*` property (`enabled`, `capacity`, `refill-per-second`, `allow-lazy-buckets`, or any other under that prefix) is refused at start-up, naming the key, whatever `market.rate-limit.enabled` says.
  - **Every order-entry message type is throttled:** `NewOrderSingle`, `OrderCancelRequest`, `OrderCancelReplaceRequest`, `OrderMassCancelRequest`, `QuoteRequest`, `Quote`, `QuoteResponse` and `QuoteCancel`. Before, cancels and the RFQ messages skipped the throttle. The cancel types weigh `0` by default, so they take no tokens, but they keep their place behind a queued order.
  - **Replies by type:** `ExecutionReport` `ExecType=8` `OrdRejReason=0` (35=D); `OrderCancelReject` `CxlRejReason=99` (35=F, 35=G); `OrderMassCancelReport` `MassCancelResponse=0` `MassCancelRejectReason=99` (35=q, new); `BusinessMessageReject` `380=4` with `BusinessRejectRefID` the `QuoteReqID`, `QuoteID` or `QuoteRespID` (35=R, S, AJ, Z, new). New texts: `…, queue full`, `…, message too large to queue`, `…, queued message expired`, `…, queued message discarded at logout`, and `; session will be disconnected` on the message that triggers a disconnection.
  - **Throttle action** `market.rate-limit.session.action`: `REJECT` (default, as before), `DROP` (no reply, logged at WARN and counted; no sequence gap) or `QUEUE` (held in arrival order, at most `queue.max-messages` messages of up to 2,048 bytes each, each for at most `queue.max-wait-millis`; released when the bucket has its tokens, then translated and checked again from the start, with its arrival as its time of receipt). While a session has messages queued, every message it sends joins the queue or gets the action, so a cancel never overtakes its order.
  - **Disconnection on sustained breach** (`market.rate-limit.session.disconnect.*`, off by default): past `max-throttled` throttled messages in `window-seconds`, the session gets the triggering reject, a reject for each queued message, then `Logout` with `Text="Message rate limit exceeded: session disconnected"`; cancel-on-disconnect runs. A client logout or lost connection discards queued messages without reply.
  - **Per-session overrides** of every setting but the weights: a `rate-limit` block on an entry of `market.sessions.list[]` or `market.firms[].sessions[]`, resolved field by field; an override out of range is refused at start-up, naming the session and the field.
  - **The master switch** `market.rate-limit.enabled` is read on each message and can be changed at runtime, for the venue and per session; the throttle is wired whatever its boot value. Off to on starts each session with a full bucket; on to off releases queued messages at once. Order-to-trade ratio monitoring now runs whenever `market.rate-limit.otr.max-ratio` is set, whatever the switch says.
  - **Runtime keys** (Feature 039, `VENUE_OPERATOR`): `rate-limit.enabled`, `rate-limit.session.{capacity, refill-per-second, action, queue.max-messages, queue.max-wait-millis, disconnect.enabled, disconnect.max-throttled, disconnect.window-seconds}`, `rate-limit.warning-threshold-pct`, `rate-limit.otr.max-ratio`, `rate-limit.otr.action`; and per configured order-entry session one key per field, `rate-limit.sessions.<sender>:<target>.<field>` (CompID characters other than letters, digits, `.`, `_`, `-` escaped as `~` and two hex digits), whose value is the field's value as text or `inherit`, RESET restoring the boot override. The `rate-limit.firm.*` keys are gone. A change resets only its own state: a capacity change keeps the bucket's tokens, capped; no change clears an OTR window.
  - **The warning is sent:** with `market.rate-limit.warning-threshold-pct` set, a `TradingSessionStatus` with `TradSesStatus=101` and `Text="Rate limit warning: <remaining>/<capacity> tokens remaining (<pct>%)"`, at most once per cycle. Before, it was decided but never sent.
  - **Metrics are registered** in Micrometer, tagged `session`: `rate-limit.session.{rejected, dropped, queued, queue.depth, queue.wait, queue.overflow, queue.expired, queue.discarded, disconnected, utilization}`, `rate-limit.warning.sent`, `rate-limit.otr.current`, `rate-limit.otr.breach`. `rate-limit.firm.rejected` is gone.
  - **The FIX 5.0 SP2 throttle extension is not built** (#376, after T-0182): `market.rate-limit.session.extension.*` and the per-session `rate-limit.extension.*` bind but have no effect.
  - **Start-up WARN** for the venue default and each configured session whose capacity is below the largest weight, repeated after a runtime capacity change.
- **The build is on the shared SolisCode parent, `com.soliscode:soliscode-parent:0.1.6` (T-0371).** It sets Java 25, the plugin versions (ErrorProne 2.52.0, NullAway 0.14.3, Checkstyle plugin 3.6.0, JaCoCo 0.8.16, OWASP dependency-check 13.0.0) and gates that no `-D` switch turns off: Checkstyle on main and test code, ErrorProne and NullAway on every module with main code (every warning an error), Javadoc, JaCoCo **line** coverage (floors restated per module), the enforcer and a licence gate. Market keeps its own Checkstyle rules (`config/checkstyle/market-rules.xml`, with a test per rule) and layer-isolation rules, `ban-kafka-clients` and the OWASP gate at CVSS 7. `-Dcheckstyle.skip`, `-Dmaven.javadoc.skip` and `-Derrorprone.severity` no longer do anything (build-and-test.md, "The parent build").
  - **Main classes renamed** (Checkstyle allows `main()` only in `*Main` and `*Application`; user decision): `com.soliscode.market.orchestrator.OrchestratorLauncher` is `OrchestratorMain` (the orchestrator boot jar's main class; `java -jar` is unchanged), the CLI's `main()` moved from `OrchestratorCli` to `cli.OrchestratorCliMain`, and `market-perf-tests`' `BenchmarkHarness` is `BenchmarkMain`.
  - **The orchestrator CLI writes through picocli's writers** (`CommandLine.getOut()`/`getErr()`, standard output and error as before; user decision).
  - **Coverage leaves out only generated classes.** The parent leaves out classes in packages named `generated`, `artiogen` and `jmh_generated` (SBE, Artio and JMH), as market's own list did, and its gate guard refuses a module's own JaCoCo `excludes`. So the Spring wiring classes of market-app and the acceptor and JDBC wiring of market-session, once left out of the check, now count, and their floors are restated over those classes too (0.52 and 0.85).
  - **One ErrorProne check market enforced is gone:** `UnnecessarilyFullyQualified` is off by default in ErrorProne 2.52.0 and the parent does not enable it.
  - **No installed javadoc jars:** the parent runs Javadoc as a gate at `verify` and attaches no `-javadoc.jar`; market no longer attaches one.
  - **Dependencies:** `chronicle-core` 2.25ea2, `guava` 33.6.0-jre and `asm` 9.7.1 are managed to one version each; `javax.annotation-api` is no longer on any class path (excluded from `vertx-grpc`); Vert.x 4.5.36 (was 4.5.34) and the PostgreSQL driver 42.7.14 (was 42.7.11), for CVEs that OWASP dependency-check 13.0.0 (was 10.0.4) scores at CVSS 7 or more by their CVSS v4 scores; `market-perf-tests` and `market-container-tests` log through Spring Boot's Logback alone (their extra Log4j binding removed).


### Settings

- **Added** `market.artio.engine.receiver-buffer-size` (integer, default `16384`): T-0355: the largest FIX message the order-entry engine reads (Artio's receiver buffer), 16,384 to 1,048,576 bytes and at least market.artio.engine.session-buffer-size, else refused at start-up. A longer message is never read, and its session stalls until its heartbeat times out: size it for the longest RFQ list clients send.
- **Added** `market.artio.engine.session-buffer-size` (integer, default `16384`): T-0355: the largest FIX message an order-entry session sends (Artio's session buffer, given to the order-entry engine and its library), 16,384 to 1,048,576 bytes, else refused at start-up. It bounds a WHOLE_LIST invitation and a whole-list QuoteRequestReject (see market.rfq.list.max-lines), and the fragments of a SecurityList (T-0343), less 2 KB for the header.
- **Added** `market.audit.best-execution-feed-capacity` (integer, default `4096`): T-0309 (RQ-9): the RFQ best-execution records the RFQ response poller's feed to audit holds, where the RFQ journal is not durable (Topology A, and Topology C without persistence). A power of two of at least 256; a full feed drops and counts (the poller never waits).
- **Added** `market.rate-limit.session.action` (enum, default `REJECT`): what happens to an over-limit message: REJECT, DROP (discarded without reply) or QUEUE (held until the bucket has tokens).
- **Added** `market.rate-limit.session.disconnect.max-throttled` (integer, default `100`): throttled messages allowed in the rolling window before the session is logged out.
- **Added** `market.rate-limit.session.disconnect.window-seconds` (integer, default `10`): the rolling window of the disconnection count, in seconds.
- **Added** `market.rate-limit.session.extension.enabled` (boolean, default `false`): the FIX 5.0 SP2 throttle extension, on FIX 5.0 SP2 sessions only; no dialect supports it yet (T-0182), so it has no effect. Read at boot only.
- **Added** `market.rate-limit.session.extension.notify-on-logon` (boolean, default `true`): with the throttle extension, announce the session's limits in a UserNotification after its logon. Read at boot only.
- **Added** `market.rate-limit.session.queue.max-messages` (integer, default `100`): the most messages a session's queue holds (action QUEUE); an arrival that would be queued when it is full is rejected.
- **Added** `market.rate-limit.session.queue.max-wait-millis` (integer, default `1000`): the longest a message waits in the queue before it is rejected as expired.
- **Added** `market.rate-limit.weights.mass-cancel` (decimal, default `0.0`): OrderMassCancelRequest (35=q) weight. A weight left out takes its type's default, whether or not the other weights are set: 0 for the cancel types (cancel, mass-cancel, quote-cancel), 1 for the others; 0 makes that message type cost nothing.
- **Added** `market.rfq.best-execution.max-quotes` (integer, default none): T-0309 (Feature 011 Rule BX-4): the quotes an RFQ's best-execution record lists. Once full, a new quote takes the place of the oldest no longer standing (a standing quote is always listed) and the record counts those left out. Unset: the larger of 64 and market.rfq.max-dealers. Refused at start-up below market.rfq.max-dealers or above 1,024.
- **Added** `market.rfq.list.invitation` (string, default `PER_LINE`): T-0355 (Rule RF-LS, LS-3): how dealers are invited to a list. PER_LINE (default): each line as a single request's invitation, QuoteReqID the line's id. WHOLE_LIST: one QuoteRequest a dealer, QuoteReqID the list's id (L and digits), NoRelatedSym the lines it is invited to; it quotes and passes by the list's id and the Instrument. Any other value is refused at start-up.
- **Added** `market.rfq.list.max-lines` (integer, default `50`): T-0355 (Feature 011 Rule RF-LS): the most lines an RFQ list (a QuoteRequest of several NoRelatedSym entries) may have, 1 to 300; a longer list is refused as a whole (QuoteRequestReject 658=3). 1 refuses every list. Start-up refuses a value whose whole-list QuoteRequestReject (160 bytes a line) or, under market.rfq.list.invitation=WHOLE_LIST, invitation (352 bytes a line) would not fit market.artio.engine.session-buffer-size less 2 KB, and warns when requester lines of 256 bytes would not fit market.artio.engine.receiver-buffer-size.
- **Added** `market.rfq.list.per-line-list-id` (string, default `RFQ_REQ_ID`): T-0355 (Rule RF-LS, LS-3): under market.rfq.list.invitation=PER_LINE, whether each line's invitation carries the list's id in RFQReqID (644): RFQ_REQ_ID (default) or NONE. Any other value is refused at start-up.
- **Added** `market.rfq.list.quote-window-seconds` (integer, default none): T-0355 (Rule RF-LS, LS-4): seconds after the request when a list's line without ExpireTime (126) closes, 1 to market.rfq.quote-window.max-timer-seconds; the line keeps its instrument's window type. Unset (the default): the line's instrument's window, as a single request's.
- **Added** `market.rfq.list.reject-mode` (string, default `INVALID_LINES`): T-0355 (Rule RF-LS, LS-2): INVALID_LINES (default) refuses only a list's invalid lines and takes the others; WHOLE_LIST refuses the whole list when any line is refused (one QuoteRequestReject naming every line, its Text "Line k: " and the line's reason). Any other value is refused at start-up.
- **Added** `market.rfq.list.selection-timeout-seconds` (integer, default none): T-0355 (Rule RF-LS, LS-4): seconds a list's line may wait for an acceptance once quoting has closed (Rule TE-8); 0 sets no limit. Unset (the default): market.rfq.selection-timeout-seconds.
- **Removed** `market.rate-limit.firm.allow-lazy-buckets`.
- **Removed** `market.rate-limit.firm.capacity`.
- **Removed** `market.rate-limit.firm.refill-per-second`.
- **Renamed** `market.rate-limit.firm.enabled` → `market.rate-limit.session.disconnect.enabled`.
- **Changed** `market.rate-limit.enabled`: now changeable at runtime.
- **Changed** `market.rate-limit.weights.cancel`: default `1.0` → `0.0`.
- **Changed** `market.rate-limit.weights.quote-cancel`: default `1.0` → `0.0`.

### Tasks

- T-0379: RFQ lists name their dealers as a whole (Rule LS-6): every line of a list QuoteRequest names the same PartyRole 35 firms in its Parties (453; PartyID 448 the firm id, PartyIDSource 447 D), in any order, a firm twice counting once, and those firms' dealers are invited to every line; a list naming none asks all, each line its own instrument's dealers (user's #379 proposal, after Tradeweb, Bloomberg, MarketAxess); the session layer refuses the list as a whole when lines with well-formed Parties name different firms or some none (658=99, "Lines j and k name different dealers") or name more than market.rfq.max-dealers (658=8, now counted once for the list), after the duplicate-QuoteReqID check; a line with malformed Parties stays an invalid line and takes no part; the engine counts the list's firms once: on a line naming dealers, RfqProcessor.prepare first makes the checks that follow from the named firms alone (the instrument's maximum, each firm against the requester: dealer firm, own firm, relationships; the minimum and Rule W-4 on the number named), marked refusalIsTheLists, and RfqEngine.onQuoteList then refuses every line as one group (#355's refuseList) whatever reject-mode says, "Line k" the line as sent; a firm with no dealer on one line's instrument's list, and too few named firms with a listed dealer logged on, refuse only that line; ask-all lists decide by line as before; RfqCommand schema 12's line entry carries lineNumber (uint16, offset 34, in its padding; schema 12 is unreleased; 0 reads as index + 1), since under INVALID_LINES the lines the session layer refused are not in the command; a single request naming dealers is checked in the same new order (RELEASES: a request failing two checks may be told the other one; under FIRST_RESPONSE two firms named are refused 99 even with one logged on; the minimum's n is the firms named). Docs: Feature 011 design ("Lists", "Named dealers on a list"; "Dealer selection" order), requirements (RF-LS, LS-2, LS-6, W-4 as implemented, AC-RFQ-142, 143), roadmap RQ-21, api-contracts ("Lists" request table 453, the refusals, "Named dealers on a list", "Who is invited"), module docs (market-rfq, market-session, market-transport), RELEASES Unreleased. Tests: RfqEngineListDealersTest (new), ArtioFixTranslatorRfqListTest, RfqCodecsTest and ChronicleRfqStoresTest additions; system test RfqListDealerSelectionSystemTest (profile topology-a-rfq-dealer-selection, standard FIX 4.4 dictionary, ForkGroup3Suite): a three-line list naming two of three dealer firms invites and is quoted by those two only, Gamma's quote refused; lines naming different firms, a firm outside the relationships, a line's maximum and W-4 (numbered after a line the session layer refused) refuse the list; an unlisted firm refuses its line alone. Design reviewed by the stand-in (three rounds, approved: round 1 two Majors, "Line k" numbered by the command not the request, and refusals that depend on who is logged on treated as the list's, and Minors on a duplicate rule number, "strictest" wording, the contract's whole-request table and stale statements; round 2 a Minor, W-4's as-implemented text and RELEASES for newly refused single requests; round 3 approved). MR reviewed by the stand-in (one round, approved; two Nits fixed: a test comment and a test of lineNumber 0). Codex (0.162.1, gpt-5.6-sol) at its usage limit, so the stand-in's approval stands. Unit tests green (rfq 361, transport 246, session 1,369), gated install green; suite green on the branch (749 tests, 0 failures, 0 errors, 7 skipped, 2 rerun-recovered flakes in #374's family); a run before it, on the commit before a test-only change, wedged the shared Topology-A venue in ForkGroup3 (40 errors, logons never acknowledged), a novel signature filed as #381 with forensics.
- T-0355: RFQ lists: many securities in one QuoteRequest, each line quoted and traded on its own (RQ-21): a QuoteRequest whose NoRelatedSym (146) has 2 to market.rfq.list.max-lines entries (default 50, at most 300) is a list; each line is an RFQ of its own (its own id, R and digits; the list's id L and digits from the same counter), quoted, accepted, passed on and expired as a single request is, so one list trades with several dealers; configurable to mimic real venues (user decision, after Tradeweb, Bloomberg, MarketAxess, Virtu RFQ-hub, Kalshi and FXall): market.rfq.list.invitation PER_LINE (default; each line as a single invitation, the list's id in RFQReqID 644 unless per-line-list-id NONE) or WHOLE_LIST (one QuoteRequest a dealer, QuoteReqID the list's id; dealers quote and pass by the list's id and the Instrument, Cancel All and QuoteStatusRequest by it, every dealer message about a line under it), market.rfq.list.reject-mode INVALID_LINES (default; a refused line refuses only itself) or WHOLE_LIST (one QuoteRequestReject naming every line, "Line k: ..."), the list's quote window and selection timeout (quote-window-seconds, selection-timeout-seconds; unset, the line's instrument's and the venue's); answers per line (QuoteStatusReport 297=0 with the line's id, or QuoteRequestReject naming the line), every check made before any answer (role, entries read, max-lines 658=3, an instrument on two lines 99, the QuoteReqID, each line's, the throttle once), line refusals sent only once the command reaches the engine; a QuoteResponse naming a list's QuoteReqID needs a QuoteID (380=5), a line's id passing it; one QUOTE_REQUEST command carries the list (SBE schema 12: RfqCommand lines group after namedDealers, written only for lists and passes of several lines; RfqEvent groupIndex and groupSize in its former padding); the engine decides a list in one step (RfqProcessor prepare/commit, a reused line view, processors released on a whole-list refusal, WHOLE_LIST invitations one consecutive group a dealer); the response poller sends a group as one message, the reported position held, a group cut short dropped (invitations) or sent as read (refusals); the QuoteRequest and QuoteRequestReject decoders read NoRelatedSym by entry (FixGroupFields from FIX44.xml; entries sized by what was read, a field twice in one entry refusing the list); RfqIds keeps a list as one unit and the RFQ context log records it (RECORD_LIST, with its invitation mode); market.artio.engine.receiver-buffer-size and session-buffer-size (Artio's 16 KB defaults) given to the order-entry engine, its library and the order-entry SecurityList fragments, start-up refusing a max-lines whose whole-list QuoteRequestReject or WHOLE_LIST invitation would not fit and warning on the receiver; found on the way and fixed: the RFQ response poller's start-up catch-up ran before the instruments were seeded, so a restart's ends carried the instrument id as Symbol (the poller now depends on instrumentBootstrap). Docs: Feature 011 design "Lists", Rule RF-LS, AC-RFQ-137 to 141, Configuration, roadmap RQ-21; api-contracts "Lists", the request table, Refusals, settings; module docs (market-rfq, market-session, market-transport); settings metadata, scope and catalog; RELEASES Unreleased. Tests: RfqEngineListTest, RfqCodecsTest and ChronicleRfqStoresTest additions, ArtioFixTranslatorRfqListTest, FixGroupFieldsTest, RfqListIdsTest, RfqListPollerTest, RfqListConfigTest; system tests RfqListSystemTest and RfqWholeListSystemTest (standard FIX 4.4 dictionary; ForkGroup3Suite) and a WHOLE_LIST list across a restart in RfqRestartSystemTest; FixView.getAll. Filed: #380 (list extras: dealer count, list name and comment, batches, reject mode per request); #379 (named dealers on a list) unblocked. Design reviewed by the stand-in (three rounds, approved: round 1 six Majors, among them grouped invitations not consecutive, partial groups, the answer order, the reservation, the allocation claim and invitation parts; round 2 three Minors; round 3 approved). MR reviewed by the stand-in (two rounds, approved: round 1 a Major, a list's entries sized by the client's NoRelatedSym (a remote OOM), and Minors on a field before Symbol, status by list id against disconnect-ended records, a dead list answered as R<n>, and a requester unable to pass an unquoted line, all fixed; round 2 approved, two nits fixed). Codex (0.162.1, gpt-5.6-sol) at its usage limit for both, so the stand-in's approval stands. Unit tests green (api, transport 246, rfq 351, session 1,365, app 693), gated install green; suite green on the branch (743 tests, 0 failures, 0 errors, 7 skipped, 3 rerun-recovered flakes in #374's family).
- T-0375: Feature 027 throttle: per-session overrides, reject/drop/queue, disconnection, runtime master switch (RL-1 to RL-19): the FIX session is the only key of the message-rate throttle (the firm bucket, FirmTokenBucket and FirmTokenBucketRegistry, removed; any market.rate-limit.firm.* property refused at start-up, naming it, whatever the switch says); every order-entry type reaches the throttle (35=D, F, G, q, R, S, AJ, Z), the cancel types weighing 0 by default (new weights.mass-cancel; weights.cancel and quote-cancel 1 -> 0), step 11 running for each type at its own checks before anything it changes (D and G in PreTradeValidator, F after its lookups, R/S/AJ/Z before their RFQ ids are registered, q after decode); the master switch read on each message and adjustable at runtime and per session, the throttle wired whatever its boot value, OTR monitoring on otr.max-ratio alone; per-session overrides of every setting but the weights, a rate-limit block on market.sessions.list[] and market.firms[].sessions[] entries, resolved field by field and refused at start-up out of range naming the session and field (RateLimitSettingsValidator); actions REJECT, DROP (no reply, logged, counted) and QUEUE: an arrival-order gate after the replay filter and catalog gate, before translation, so a cancel never overtakes its order; a bounded queue (queue.max-messages, queue.max-wait-millis, 2,048-byte slots), drained on each duty cycle of the order-entry library poller and each arrival, a released message translated and checked again from step 0 with its arrival as its time of receipt; rejections per type (ExecutionReport OrdRejReason 0, OrderCancelReject 99 with the order's id and status, OrderMassCancelReport 531=0 532=99, BusinessMessageReject 380=4 with BusinessRejectRefID) and texts per cause; disconnection after disconnect.max-throttled throttled messages in disconnect.window-seconds (the reject with "; session will be disconnected", the queued rejects, then Logout, cancel-on-disconnect); a venue logout rejects the queue first, a client logout discards it; runtime keys for the venue defaults and, per configured order-entry session, rate-limit.sessions.<sender>:<target>.<field> (CompIDs ~XX-escaped, String-typed, value or inherit, RESET to the boot override), one generation per concern so a change resets only its own state, a bucket change applied from when it was made; the test reset through its own generation on each session's thread, bumped before and after step 16, which resets only changed keys; the warning TradingSessionStatus 101 sent once per cycle; the RL-9 metrics in Micrometer, tagged session; the extension settings bind and resolve but have no effect until T-0182. Classes: ArtioThrottle (the throttle's runner on the OE poller thread), RateLimitSettings, SessionRateLimitOverride(s), SessionThrottleSettings, SessionOverrideField, ThrottleQueue, BreachCounter, ThrottleCause, RateLimitMetrics, MicrometerRateLimitMetrics, SessionRateLimitProperties; InboundOrderContext, OeRejectSender and OeOrderMappings moved out of the acceptor and translator unchanged (Checkstyle FileLength). Tests: unit tests in market-session and market-app for each class and rule; RateLimitSystemTest rewritten (burst and refill, switch off and on at runtime, DROP, QUEUE with a cancel and a replace behind their order, release re-checked against a kill switch and a duplicate ClOrdID, disconnection with cancel-on-disconnect and re-logon, client logout discarding the queue, runtime venue and per-session overrides); TopologyCRateLimitSystemTest's firm test replaced by sessions of one firm having their own buckets; topology-a boots the throttle off. Docs: Feature 027 requirements ("What is built") and design (the per-session key grammar), Feature 039, 004 and 018, architecture, the tech design and module docs, the settings catalog, RELEASES Unreleased. Not here: the FIX 5.0 SP2 throttle extension (#376, after T-0182) and the OTR gaps (#377). Found on the way and filed: #378 (an order's acknowledgement carries the ClOrdID of a cancel accepted before it). Unit tests green (market-session 1,328, market-app 686), gated install green. MR reviewed by the stand-in (three rounds, approved: round 1 a Blocker, a disconnection inside the duty cycle stopping the OE poller thread; two Majors, a throttled cancel or replace answered as for an unknown order, and an orphan resend after a takeover queued and entered twice; Minors on a capacity raise refilling the bucket, the test reset's order against step 16, the Logout and coverage; round 2 a Major, a Logout retry that could spin, removed; round 3 approved); Codex (0.162.1, gpt-5.6-sol) at its usage limit, so the stand-in's approval stands. Suite green on the branch (732 tests, 0 failures, 0 errors, 7 skipped, 2 rerun-recovered flakes in #374's family; a run before it failed on #374's dealer re-logon signature, noted there).
- T-0265: F-027 revision: per-session throttle, reject/drop/queue, disconnect, FIX throttle extension (design only): Feature 027 requirements and design revised in place; the FIX session is the only key of the message-rate throttle (the firm bucket, RL-4 and RL-5, removed and its market.rate-limit.firm.* keys refused at boot by MarketConfigValidator whatever the switch says); every order-entry type reaches the throttle (RL-1), cancels and RFQ messages included, the cancel types defaulting to weight 0 (user decision) and mass cancel added (RL-2, keys market.rate-limit.weights.*); every setting but the weights overridable per session, field by field (RL-3); the master switch read on each message and adjustable at runtime and per session, the throttle wired whatever its boot value (RL-11; Feature 039's row moved to class b); throttle action REJECT, DROP or QUEUE (RL-12 to RL-14), a queue bounded by length, age and a 2,048-byte slot, arrival order kept by a gate before translation so a cancel of a queued order waits behind it (RL-15), released messages translated and validated again from step 0 with their arrival as time of receipt (RL-16), queued messages rejected before a venue-initiated Logout and discarded at a client logout (RL-17); disconnection after N throttled messages in a rolling window (RL-18); runtime adjustment with one generation per concern, so a change resets only its own state and never the OTR window, and test reset through a separate generation applied on each session's thread (RL-19); the FIX 5.0 SP2 throttle extension (TX-1 to TX-8): ThrottleParamsGrp in UserNotification at logon (926=1), on change (926=9) and in UserResponse to UserRequestType 4 and 5, ThrottleInst on NewOrderSingle and OrderCancelReplaceRequest, throttle rejects as BusinessMessageReject 380=8, 9 or 10 for every order-entry type (user decision, as CME iLink does), ThrottleStatus=1 on ExecutionReports of released orders, the SPI types in market-api fixoe.spi, and Feature 040 Rule CAP-3 recording what the FIX 5.0 SP2 dialect (T-0182) must build; "What is built" restated against master (built texts and defaults since T-0280; RL-8, RL-9 and OTR-3 not built; RL-1, RL-2 and OTR-1 partly); AC-RL-38 to AC-RL-76 added; README and the feature index row updated. Design reviewed by the stand-in (four rounds, approved: round 1 seven Majors, among them the built state and defaults against master, a cancel of a queued order answered as unknown, a master switch that could not be turned on at runtime, a single generation refilling every bucket, ThrottleStatus=0 on throttle rejects and UserRequestType 5 refused, and Minors on the user messages' required fields, SPI layering, Quote and the queue's bounds; round 2 the gate draining after the switch check and the test reset; round 3 the test reset crossing threads; a final ordering nit fixed); Codex (0.162.1, gpt-5.6-sol) at its usage limit, so the stand-in's approval stands. Suite green on the branch (726 tests, 0 failures, 0 errors, 7 skipped, 2 rerun-recovered flakes in #374's family).
- T-0371: build on soliscode-parent 0.1.6: the root POM's parent is com.soliscode:soliscode-parent:0.1.6 (empty relativePath, market's own revision), and market no longer configures what the parent owns (plugin versions, the compiler, Surefire, JaCoCo, Javadoc, Checkstyle, enforcer, flatten; the error-prone profile, jacoco.surefireArgLine, java.version); .mvn/jvm.config holds the parent's add-exports/opens; the parent's gates run on every module with main code: Checkstyle on main and test code, ErrorProne 2.52.0 and NullAway 0.14.3 (.errorprone added to admin-ui, market-cluster, market-event-feed-core, market-event-feed, market-orchestrator, market-perf-tests, market-test-support), Javadoc, JaCoCo line coverage, the enforcer, the licence gate and the gate guard; market keeps its own rules as an additive Checkstyle execution (config/checkstyle/market-rules.xml: the venue clock, Spring outside the composition modules, javax/jakarta.inject, UniqueProperties, and new layer-isolation import rules for market-session, -matching, -rfq and -marketdata), tested by an invoker build per rule under config/checkstyle/rules-it (each must fail on its rule, a control must pass), ban-kafka-clients, and the OWASP aggregate at CVSS 7; code fixed to the parent's rules with no per-file suppression: 179 loggers renamed LOG, final catch and for-each variables, in-body /// comments made //, every ErrorProne/NullAway finding fixed (justified suppressions on one element each, with the reason); main() only in *Main/*Application (user decision: OrchestratorLauncher is OrchestratorMain, the CLI's main moved to cli.OrchestratorCliMain, BenchmarkHarness is BenchmarkMain); the orchestrator CLI writes through picocli's writers (user decision); dependencies: chronicle-core, guava and asm pinned for convergence, log4j-slf4j2-impl dropped from perf and container tests (duplicate classes), javax.annotation-api excluded from vertx-grpc, JMH excluded from artio-system-tests, junit-bom imported before Spring Boot's, Vert.x 4.5.36 and pgjdbc 42.7.14 (the parent's OWASP 13.0.0 scores CVSS v4); perf-tests appends JMH's processor and --enable-preview to the parent's compiler config; Surefire argLine is the argLine property or @{argLine}; coverage floors restated per module as LINE coverage, measured and rounded down, over every class but generated ones (the parent leaves out generated, artiogen and jmh_generated packages from 0.1.6; market's T-0164 excludes and the wiring-class excludes of market-app, -session and -admin are gone, the guard refusing them: app 0.52, session 0.85); dead JaCoCo overrides removed; the stray root src/ removed; switches that no longer work removed from CLAUDE.md, build-and-test.md, static-analysis.md and the pre-commit hook; docs say what comes from the parent and what market adds; RELEASES Unreleased. Parent tasks filed and released on the way: soliscode/soliscode-parent#8 (JMH licence, 0.1.4), #9 (Javadoc on jmh_generated, 0.1.5), #11 (generated classes out of coverage, 0.1.6), the user's decisions. Tier 1 unit tests green (the #368 flake seen once, resumed), gated install green with zero findings in every module, perf-tests included, OWASP gate passing; perf allocation gates green (seven perf tests fail identically on master, filed as #373); suite green (726 tests, 0 failures, 0 errors, 7 skipped, 4 rerun-recovered flakes: #297's family, and novel ones filed as #374). Reviewed by the stand-in (three rounds over two sessions, approved: one Major, JMH's processor dropped from perf-tests by the parent's compiler config, fixed; Minors and nits fixed); Codex (0.162.1) at its usage limit for both passes, so the stand-in's approval stands.
- T-0370: test methods in camelCase, as soliscode-parent requires: every method in test code with an underscore in its name (5,526 in 781 files, all test methods, none @Override, none in main code) renamed by script to camelCase (should_x_when_y becomes shouldXWhenY), each with @DisplayName holding its old name as a sentence (FIX MsgType case kept, e.g. 35=Y; 21 wrapped at 120 columns); six names that ran all-caps words together renamed by hand (AcImd18, SingleProcess, AtOpeningAuctionToContinuous...); references follow: Javadoc and comments, ForkStallWatchdogTest's stack-frame string, TestResetService's comment, and the old names in docs, YAML comments and RELEASES.md (docs/archive left as retired), with 027-rate-limiting-tests.md's -Dtest pointed at an existing test; Checkstyle's TestMethodName suppression removed, so MethodName holds in test code; ForkStallWatchdog logs each test's method name as well as its display name; java-conventions.md gives the rule. No behaviour change: unit tests per class identical to master (5,374, all green; the one market-rfq allocation flake seen once is filed as #372), suite green with master's count (726 tests, 0 failures, 0 errors, 7 skipped). MR reviewed by the stand-in (two rounds, approved: one Minor, three modules skipped in the branch's unit run after the flake, rerun; Nits: run-together acronym names, MsgType case in display names, a leftover main-code comment, a dead -Dtest reference, the watchdog's log) and by Codex (0.162.1, gpt-5.6-sol: no defects) (squash of T-0370-test-method-camelcase)
- T-0309: RFQ best-execution record (RQ-9): every RFQ the venue accepted has one record of its competition, kept in audit and exported by the admin API: every quote the venue accepted in arrival order (a revision a quote of its own, ending the dealer's previous REPLACED), with its venue and dealer QuoteIDs, dealer, type, prices, sizes, ValidUntilTime, when it arrived and stopped standing, and how it ended (STANDING, EXECUTED, REPLACED, WITHDRAWN_BY_DEALER, WITHDRAWN_BY_VENUE, DEALER_DISCONNECTED, EXPIRED at its ValidUntilTime, PASSED); each quote standing when competition ends (firm, live, its ValidUntilTime not passed) ranked by price on each side (ties by receipt, then arrival) and by the venue's quote-selection strategy (user decision: both), over standing quotes only; the cover, the best price on the side the requester traded of a standing quote other than the executed one (user decision), captured whatever losing dealers are told; the dealers asked (sessions and firms), answering (quoted or passed), quoting and passing, each dealer's first response; the open, quoting-closed and end times and the time in competition; the outcome (TRADED, EXPIRED, CANCELLED, ENDED_BY_VENUE, VENUE_RESTARTED) with the requester's Text; the trade; the clients' ids (requester CompID and QuoteReqID, dealer CompIDs and QuoteIDs, from the session layer's RfqIds, filled by audit); a refused request has none; the history capped by the new market.rfq.best-execution.max-quotes (default the larger of 64 and max-dealers, at most 1,024; user decision), a new quote taking the place of the oldest no longer standing and the record counting those left out; market.rfq.max-dealers now refused above 1,024; an RFQ a restart ends, and one a crash left between its end and its record, gets a partial record marked incomplete (user decision) until #310; the engine's per-processor BestExecutionLog is the record's view (RfqBestExecutionView), journaled when the RFQ is released as journal-only event type 15 through one reused event, allocation-free on the RFQ consumer (constitution N-10) but for the pre-existing participantByTarget boxing; the strategies sort allocation-free (QuoteSort insertion sort, AUTO_BEST too); SBE schema v11 message RfqBestExecution after an ordinary RfqEvent entry, so a 0.1.29 reader decodes and ignores it; REQUEST_ACCEPTED carries the open time; audit keeps the records from the durable RFQ journal (Topology B, C with persistence) or from the RFQ response poller's bounded feed (new market.audit.best-execution-feed-capacity, default 4,096), in {output-dir}/audit/best-execution-<date>.log (JSON lines, Jackson 3, now a dependency of market-audit) or the new table market_rfq_best_execution (V16), written once across a replay, an RFQ's complete record shown over its partial one, a record too long for the table kept without its quotes; admin API GET /admin/rfq/{rfqId}/best-execution and GET /admin/rfq/best-execution?date=&offset=&limit= (JSON, decimal prices, ISO times; 404, 400, 500 READ_FAILED), the reader wired with the admin API from the recorder's own store choice (AuditStores); docs: Feature 011 design ("The best-execution record"), requirements (Rule BX, AC-RFQ-128 to 136, settings), roadmap, api-contracts ("RFQ best-execution records"), tech design (market-audit, market-rfq §10.8, build-and-test §2), settings catalog, RELEASES Unreleased; tests: BestExecutionLogTest, RfqProcessorBestExecutionTest, RfqEngineBestExecutionTest, BestExecutionAllocationTest, QuoteSelectorTest, RfqBestExecutionCodecTest, ChronicleRfqStoresTest, InMemoryRfqEventJournalTest, RfqBestExecutionAllocationTest (transport), BestExecutionAuditTest, ArtioRfqResponsePollerTest, AdminRfqRestControllerTest, RfqSettingsValidatorTest, JdbcSchemaContract (H2 and PostgreSQL), TradeStatsProjectionTest, RfqBestExecutionSystemTest (ForkGroup3Suite), and best-execution checks in RfqAutoBestSystemTest, TopologyBRfqDownstreamSystemTest and RfqRestartSystemTest. Suite green (726 tests). Design reviewed by the stand-in (six rounds, approved: in round 1 one Major, RFQ ids reused across runs without persistence, and six Minors, among them the crash rule's floor and the caps' upgrade path; later rounds the reviewed Codex fixes) and by Codex (0.162.1, gpt-5.6-sol, four passes, each fixed and approved by the stand-in: the client ids on the exported record, complete over partial records in every export, the reader wired with the admin API, a record old readers skip, no allocation on the RFQ consumer, allocation-free ranking, position owners upgraded with the engine, expired-but-unprocessed quotes, feed records' positions); a fifth Codex pass at its usage limit. MR reviewed by the stand-in (two rounds, approved: three Minors, missing system tests for AUTO_BEST, the durable path and a restart's partial record, the cover with done-away notices off, and the allocation claim, plus nits and an oversized-record guard); Codex at its usage limit for the MR (squash of T-0309-rfq-best-execution-record)

## 0.1.29 — 2026-11-05

Commit `1c8da94e`. Full system suite: Tests run: 723, Failures: 0, Errors: 0, Skipped: 7.

Install coordinates: `com.soliscode:<module>:0.1.29`; the venue's executable jar is
`com.soliscode:market-app:0.1.29:jar:boot`.

### Caller-visible changes

- **RFQ trades are checked against both sides' risk limits, and the kill switch and suspension cover quotes and acceptances (T-0308, RQ-8).** Before, an RFQ was checked once, at the QuoteRequest (trading mode, the requester's suspension and kill switch, the instrument and the market), and the dealer side not at all.
  - **Limits, at execution:** just before an RFQ trade executes (an acceptance, or AUTO_BEST), each side's account meets the limits an order meets: MAX_ORDER_NOTIONAL on the trade's notional (the instrument's price basis and multiplier), the position limits on the side it takes, and the daily quantity and notional. RFQ trades not yet counted in positions and daily volume count. Accounts are named inside NoRelatedSym on the QuoteRequest and on the Quote, as for T-0307.
  - **The requester's limit:** ExecutionReport 150=8, OrdRejReason 3, Text the order's ("Order notional exceeds maximum", "Position limit exceeded", "Daily volume limit exceeded"); nothing trades and the RFQ stays open.
  - **The dealer's limit:** ExecutionReport 150=8, OrdRejReason 3, Text "Refused by the dealer's risk limits" (which limit is not said); the dealer is not told. Its quote stays live, or is withdrawn under `market.rfq.risk.dealer-limit-refusal: WITHDRAW_QUOTE` (below).
  - **A killed or suspended firm** (a kill switch on its session, firm or account) may not request (QuoteRequestReject 658=6, now also for a kill switch on the account the request names), quote (QuoteStatusReport 297=5, "Kill switch active" / "Firm suspended") or accept (ExecutionReport 150=8, OrdRejReason 2 by default, the order's code for a kill switch). A counter is not checked.
  - **A dealer that can no longer trade:** accepting its quote is refused, 150=8, OrdRejReason 0, "Quote no longer active: the dealer cannot trade", and its live quotes on every open RFQ are withdrawn: QuoteStatusReport 297=6, Text "Withdrawn by the venue", to the dealer, and to a requester that was shown the quote. Quotes are not withdrawn when the kill switch fires (Feature 020 Rule KS-6, not built), only when an acceptance or AUTO_BEST reaches one.
  - **AUTO_BEST** executes the best quote whose trade passes both sides' checks. With none, the RFQ ends with no trade: QuoteStatusReport 297=7 to the requester, Text "No quote within the risk limits: " and its own refusal, or the dealer's text; the dealers are told "No quote within the risk limits", with no reason.
  - **OrdRejReason** of these refusals comes from the venue's reject-code preset (ADR 021), as an order's does.
  - **A QuoteResponse refused by the session layer** (a kill switch or suspension, a price the venue refuses, an inexact price or size) now echoes its QuoteRespID as ClOrdID (11), as the engine's refusals do; before, the ExecutionReport carried no ClOrdID.
- **A QuoteRequest names the dealers it asks, or asks all (T-0311, RQ-11).** Before, every RFQ went to the instrument's whole dealer list and Parties on a QuoteRequest were ignored.
  - **Naming dealers:** Parties inside NoRelatedSym, one entry per dealer firm: PartyID (448) the firm's id (`market.firms[*].id`), PartyIDSource (447) `D`, PartyRole (452) 35. Only those firms' dealers logged on are invited, every quoting session of each. Entries with another PartyRole are ignored; a request with no PartyRole 35 entry asks all, as before.
  - **A dealer is a firm** for the bounds: a firm's sessions count once, a session with no firm (`market.sessions.list`) as one of its own.
  - **The requester's own firm is never invited**, named or not. Before, another session of the requester's firm whose RFQ role lets it quote was invited to its RFQs.
  - **New refusals (QuoteRequestReject):**
    - 658=6, "Dealer firm *f* may not be asked": a named firm that is no dealer firm, the requester's own, without a dealer on the instrument's list, or outside the requester firm's relationships;
    - 658=8, "More dealers named (*n*) than this instrument's maximum (*m*)" (or "than the venue's maximum", above `max-dealers`, before the QuoteReqID is taken);
    - 658=8, "Fewer dealers than this instrument's minimum (*m*): *k* can be asked";
    - 658=99 for a malformed Parties entry, naming the field ("PartyID (448) must begin each Parties entry", "PartyRole (452) is required on each Parties entry", "PartyIDSource (447) of a named dealer must be D (the venue's firm id)", "PartyID (448) of a named dealer must be a firm id: *x*").
  - **Rule W-4 is enforced:** under a FIRST_RESPONSE window a request that would reach more than one dealer firm is refused, 658=99, "FIRST_RESPONSE window type requires a single-dealer RFQ". A FIRST_RESPONSE instrument whose list spans several firms (or that has no list) now refuses every request that names none; start-up warns of one.
  - **Invitations fill `max-dealers` firm by firm** (one session of each firm first), so when more sessions are eligible than fit, no firm is left out for another firm's extra sessions.
- **The RFQ command log's entries carry the requester's firm and the named firms** (SBE schema version 10). An entry written by 0.1.28 reads as naming none.
- **RFQ trades reach every downstream consumer (T-0307, RQ-7, ADR 049).** Before, an RFQ trade reached its two parties as ExecutionReports and nothing else.
  - **Drop copy:** one TradeCaptureReport (35=AE) per RFQ trade to both firms' drop-copy sessions, the requester's side as the aggressor; sides' OrderIDs `R<n>-1` / `R<n>-2`, ClOrdIDs and Accounts as on the ExecutionReports.
  - **Market data:** a trade print (35=X, 269=2, 278 the RFQ trade id, 270, 271), marked by default MDMkt (275) = `RFQ`; a snapshot whose last trade is an RFQ trade carries the mark in that entry; a full-refresh subscriber that listed Trade is sent a snapshot. Nothing of the quotes or the dealer. The last-price RFQ slot is set (stop triggers never read it).
  - **Daily volume and positions** count each RFQ leg on its own account, so a later order's MAX_DAILY_QTY / MAX_DAILY_NOTIONAL includes it.
  - **Settlement:** RFQ trades are in the date's one settlement file with the order book's, on each side's account. The end-of-day run now also sends the RFQ engine an `EOD_CUT` (a full RFQ queue fails the run: "the RFQ end-of-day marker was not taken; try again"); its cuts are kept as `watermark_<date>_15.txt` and a `floor_15.txt`. RFQ trades journaled by 0.1.28 are not settled.
  - **Event feed:** see below.
- **Audit trade records are written (T-0307, ADR 049 §4, §9).** No audit trade record was written before, in any topology. Now one record per side of every trade: order-book fills, busts and corrections, and RFQ legs.
  - Topology B reads matching's event log (or, for the orchestrated `audit` role, the matching transport's events queue) and the RFQ journal with durable positions; Topologies A and C are fed by the session process's pollers through a bounded feed that drops and counts when full (durable C is #367). One process per venue records; the orchestrator sets which.
  - **The file line changed:** `{market.eod.output-dir}/audit/trades-<yyyy-mm-dd>.log`, CSV without header, columns `mechanism,execType,tradeId,refTradeId,orderId,accountId,instrumentId,side,price,quantity,cumulativeQuantity,leavesQuantity,transactTimeMs,tradeDate,source,position`.
  - **The table** `market_trade_records` gains `mechanism`, `exec_type`, `trade_id`, `ref_trade_id`, `account_id`, `transact_time_ms`, `trade_date` (migration V15).
  - A first start records from the queues' ends: trades from before the upgrade are not recorded.
- **Every TradeCaptureReport carries TrdType (828) 0, TrdSubType (829) and TrdMatchID (880) (T-0307).** 829 is 1 for an order-book trade and 2 for an RFQ trade by default (settings below). 880 is the id both sides share: the fill id, or the RFQ trade id (omitted for an auction fill). An RFQ report also carries SecondaryExecID (527), the trade id. TradeReportID (571) stays one increasing counter for every report, not the trade id (0.1.28's notes said RQ-7 would put the trade id there).
- **A drop-copy session gets reports from before its first logon (T-0307, Feature 017 Rule DC-7).** Every configured drop-copy session has a subscription from start-up; reports queue for it (up to `market.drop-copy.queue-size`) until it logs on. A clean logout keeps the queue for the next logon (before, it was discarded). Both mechanisms.
- **RFQ ExecutionReports state the trade's own time and each side's Account (T-0307).** TransactTime (60) and TradeDate (75) are the time the trade executed (the venue time logged with the executing RFQ command), the same on both reports and on a resend (before, the clock when the report was built). Account (1) is the one the side named: inside NoRelatedSym on the QuoteRequest, or on the Quote; absent when none or unknown.
- **SBE market-data schema version 3 (T-0307).** `TradeReport` gains `mechanism` (`ORDER_BOOK` 0, `RFQ` 1), appended: version 2 decoders skip it. The market-data relay sends RFQ trades in a frame type of its own; a relay of the previous release skips them with a WARN, so upgrade relays with the primary.
- **Event feed: RFQ trades in `trades` and `trade-stats` (T-0307, ADR 037 Amendment 10).** A fifth source, `rfq-events`, the RFQ event journal (optional). `trades` rows are version 3 and gain `mechanism`; an RFQ leg's row is keyed by `rfqEventSeqNo` and carries `tradeId`, `rfqId`, `quoteId`. `trade-stats` counts each RFQ trade once. `srcSeq` is per source: order and deduplicate within one `mechanism`.
- **The RFQ event journal's entries start with `0xFF` and the schema version (T-0307).** RFQ SBE schema version 10 adds `RfqEvent.accountId`, `RfqEvent.transactTimeMs` and `RfqCommand.accountId`; 0.1.28 entries read as account 0, time 0. A journal ending in a trade's requester leg alone (a crash between the two appends) gets the dealer's leg at start-up, logged at WARN.
- **Database migrations V13, V14 and V15 (T-0311, T-0307)** under `market.config.source=JDBC`: V13 adds `market_instrument_groups.rfq_dealers_per_request_min` and `_max`; V14 adds the `market_firm_rfq_dealer_firms` table (`market.firms[*].rfq-dealer-firms`); V15 adds `mechanism`, `exec_type`, `trade_id`, `ref_trade_id`, `account_id`, `transact_time_ms` and `trade_date` to `market_trade_records`. Start-up refuses a firm relationship naming no firm or the firm itself, an unknown `market.rfq.risk.dealer-limit-refusal`, and dealer bounds below 1, min above max, max above `max-dealers`, or min above 1 under FIRST_RESPONSE.

### Settings

- **Added** `market.audit.feed-capacity` (integer, default `65536`): T-0307 (ADR 049): the records the pollers' feed to audit holds, where audit is fed by the session process's pollers (Topology A; Topology C until #367). A power of two of at least 1,024; a full feed drops and counts (audit never makes the order path wait).
- **Added** `market.audit.record` (boolean, default `true`): T-0307 (ADR 049): whether this process records the audit trade records of every trade (order book and RFQ). One process of a venue records: the orchestrator sets it on every process (the audit role when it is on matching's host and the matching channel is CHRONICLE, else the session-active process). Default true.
- **Added** `market.drop-copy.trd-sub-type.order-book` (integer, default `1`): T-0307 (ADR 049): the TrdSubType (829) of an order-book trade's TradeCaptureReport, a venue-defined value; -1 leaves 829 off. Every report carries TrdType (828) 0.
- **Added** `market.drop-copy.trd-sub-type.rfq` (integer, default `2`): T-0307 (ADR 049): the TrdSubType (829) of an RFQ trade's TradeCaptureReport; -1 leaves 829 off.
- **Added** `market.market-data.rfq-trade-mark.field` (string, default `MD_MKT`): T-0307 (Feature 011 Rule MD-1, ADR 049): the field of an RFQ trade print (35=X, 269=2, and a snapshot's trade entry) that marks it: MD_MKT (MDMkt 275, default), TRADING_SESSION_SUB_ID (625), TRADE_CONDITION (277, a value outside FIX 4.4's enumeration) or NONE. Order-book prints are not marked.
- **Added** `market.market-data.rfq-trade-mark.value` (string, default `RFQ`): T-0307: the value of the RFQ trade print's mark, printable ASCII, not blank.
- **Added** `market.rfq.dealers-per-request.max` (integer, default none): T-0311 (RQ-11): the most dealer firms an RFQ may name, from the minimum to market.rfq.max-dealers; a request naming more is refused (QuoteRequestReject 658=8). A request that asks all is bounded only by market.rfq.max-dealers. Left out: market.rfq.max-dealers. An instrument's group (market.instrument-groups.groups[*].rfq-dealers-per-request-max) or the instrument (market.instruments[*].rfq.dealers-per-request-max, PATCH /admin/instruments/{id} rfqDealersPerRequestMax) overrides it.
- **Added** `market.rfq.dealers-per-request.min` (integer, default `1`): T-0311 (RQ-11): the fewest dealer firms an RFQ must reach, 1 or more; a request reaching fewer is refused (QuoteRequestReject 658=8). A firm counts once however many quoting sessions it has. An instrument's group (market.instrument-groups.groups[*].rfq-dealers-per-request-min) or the instrument (market.instruments[*].rfq.dealers-per-request-min, PATCH /admin/instruments/{id} rfqDealersPerRequestMin) overrides it. Start-up refuses an instrument it would leave with a minimum above its maximum, or above 1 under a FIRST_RESPONSE window (Rule W-4).
- **Added** `market.rfq.risk.dealer-limit-refusal` (string, default `KEEP_QUOTE`): T-0308 (Feature 011 Rule RK-4): what an RFQ acceptance refused for the dealer's risk limits does to its quote. KEEP_QUOTE (default): it stays live, the refusal being specific to that requester and size. WITHDRAW_QUOTE: the venue withdraws it. A dealer killed or suspended always has its quotes withdrawn. Any other value is refused at start-up.

### Tasks

- T-0308: RFQ risk for both sides (RQ-8): every RFQ trade is checked, just before it executes (an acceptance or AUTO_BEST), against the limits an order meets for each side's account (MAX_ORDER_NOTIONAL on the trade's notional with the instrument's price basis and multiplier, the position limits on the side each takes, daily quantity and notional), RFQ trades executed and not yet counted in the stores counting (RfqTradesInFlight: recorded before the trade's first event is published, settled after both legs are counted, read before the stores), the requester's side first (blocked, then limits) and then the dealer's; refusals: the requester's limit ExecutionReport 150=8 OrdRejReason 3 with the order's Text, the dealer's limit OrdRejReason 3 "Refused by the dealer's risk limits" (the dealer not told; its quote kept, or withdrawn under the new market.rfq.risk.dealer-limit-refusal: WITHDRAW_QUOTE; default KEEP_QUOTE, user decision), a dealer killed or suspended after quoting OrdRejReason 0 "Quote no longer active: the dealer cannot trade" with its live quotes on every open RFQ withdrawn (297=6 "Withdrawn by the venue", swept by the engine after the command); codes through the venue's reject-code mapper (ADR 021); a killed or suspended firm can neither request (658=6, now also a kill on the request's account), quote (297=5) nor accept (150=8, OrdRejReason 2); AUTO_BEST executes the best quote both sides pass (user decision) and, with none, ends the RFQ, 297=7 "No quote within the risk limits: <the requester's refusal or the dealer's text>", the dealers told without a reason; a two-way request is checked as the sell it trades; a session-layer QuoteResponse refusal now echoes its QuoteRespID as ClOrdID; RfqRiskCheck port (market-api), RfqPreTradeRisk/RfqTradesInFlight (market-session), BlockedDealers/RfqRisk and the processor and engine hooks (market-rfq), RfqConfiguration wiring (market-app; the requester's firm from its QuoteRequest, the dealer's session through SessionRegistry's CompID → session-id index, now concurrent); docs: Feature 011 design ("Risk for both sides"), requirements (Rule RK, TE-1, TE-2, AC-RFQ-121 to 127, settings), roadmap; Feature 004 RF-N-1, RF-N-1D, RF-N-3, RF-N-4 and AC-PT-128 to 137 superseded; Feature 020 KS-6 noted not built; api-contracts refusals and settings; tech design §10.7; settings catalog; RELEASES Unreleased; tests: RfqProcessorRiskTest, RfqPreTradeRiskTest, RfqTradesInFlightTest, ArtioFixTranslatorRfqTest, ArtioRfqResponsePollerTest, RfqRiskSettingsTest, RfqRiskSystemTest and RfqRiskAutoBestSystemTest (ForkGroup3Suite). Suite green (723 tests). Design reviewed by the stand-in (three rounds, approved: four Majors in round 1, among them a trade recorded in flight after publishing, the tally/stores read order, AUTO_BEST withdrawals ending the RFQ mid-loop, and Feature 004's RF-N rules, and one Minor in round 2, the blocked-dealer record on a processor reset first); Codex at its usage limit for the design. MR reviewed by the stand-in (two rounds, approved: tests that could not fail on the protocol order, test references in the docs); Codex reviewed the approved version (0.162.1, gpt-5.6-sol): a two-way request checked on the wrong dealer side, acceptor-only registry indexes read on the engine thread, and a blocked dealer reported before the requester's own limit, all fixed and approved by the stand-in; Codex's second pass found only a stale signature in the design, fixed (squash of T-0308-rfq-risk)
- T-0307: RFQ trades downstream (RQ-7, ADR 049)
- T-0311: RFQ dealer selection (RQ-11): a QuoteRequest names the dealer firms it asks (Parties inside NoRelatedSym: PartyID 448 the firm id, PartyIDSource 447 D, PartyRole 452 35; other roles ignored; a firm named twice counts once) or names none to ask all; only the named firms' dealers logged on are invited, every quoting session of each; a dealer is a firm for the bounds (a session with no firm counts as one of its own); the requester's own firm is never invited or counted, and naming it is refused; a requester firm's relationships (new market.firms[*].rfq-dealer-firms; JDBC table market_firm_rfq_dealer_firms, V14) limit whom it may ask, named or by asking all; market.rfq.dealers-per-request.min/.max are built (were refused at start-up), with group (rfq-dealers-per-request-min/-max) and instrument (rfq.dealers-per-request-min/-max) tiers as group-able fields RFQ_DEALERS_PER_REQUEST_MIN/MAX (Feature 033), changeable at runtime (PATCH /admin/instruments/{id} rfqDealersPerRequestMin/Max, the group service; group projection columns V13): the minimum applies to every request, the maximum to the firms a request names (asking all is bounded only by max-dealers, user decision); invitations fill max-dealers sessions firm by firm (one of each firm first, rotated by RFQ id); Rule W-4 enforced: under FIRST_RESPONSE more than one dealer firm is refused; refusals: 658=6 "Dealer firm f may not be asked" (one Text for every reason), 658=8 "More dealers named (n) than this instrument's maximum (m)" / "than the venue's maximum (m)" (session layer, before the QuoteReqID is taken), 658=8 "Fewer dealers than this instrument's minimum (m): k can be asked", 658=99 "FIRST_RESPONSE window type requires a single-dealer RFQ" and four for a malformed Parties entry; every instrument and group change is refused if it leaves an instrument's bounds below 1, min above max, max above max-dealers, or min above 1 under FIRST_RESPONSE (RfqDealerBoundsCheck in the services' ingress validation), and start-up refuses the same from the settings (RfqSettingsValidator) and over every instrument once seeded and restored from the database; start-up also refuses a relationship naming no firm or the firm itself, and warns of a minimum no request could reach and of a FIRST_RESPONSE instrument whose list spans several firms; DealerPolicy (market-rfq) with RfqDealerPolicy (market-app: a dealer's firm found on a miss through the shared dealer-id map and the session registry, the dealer firms rebuilt on the registry's new version()); SessionRegistry's CompID index concurrent; RfqCommand.firmId/namedDealerCount/namedDealer; SBE schema v10 (RfqCommand firmId at 92, group namedDealers; the command log reads each entry by its length, a 0.1.28 entry as naming none); inferValidationCause moved to ValidationCauses (the translator was at the 2,000-line limit); docs: Feature 011 design ("Dealer selection") and requirements (RF-WF, RF-7, W-4, AC-RFQ-14, AC-RFQ-103 to 111, settings), api-contracts (request, refusals, settings, who is invited), Feature 033 design (group-able fields), tech design, roadmap, settings catalog, RELEASES Unreleased; tests: RfqDealerSelectionTest, QuoteRequestPartiesReaderTest, ArtioFixTranslatorRfqTest, RfqCodecsTest, ChronicleRfqStoresTest (a version 9 entry read back), RfqDealerPolicyTest, RfqDealerRelationshipsTest, RfqSettingsValidatorTest, RfqDealerBoundsCheckTest, AdminInstrumentRfqDealerBoundsTest, RfqDealersPerRequestFieldsTest, InstrumentGroupConfigurationTest, RfqDealerSelectionSystemTest (15, an "RFQ to 3", ask-all, relationships, each refusal, W-4, runtime changes); RfqAcceptanceSystemTest's W-4 tests use Firm Beta's two sessions; RfqRestartSystemTest's dealer has a firm of its own. Suite green (713 tests). Design reviewed by the stand-in (three rounds, approved: five Majors in round 1, among them the firm/session capacity mix, the own firm, firmless sessions, W-4 and runtime bounds, and one in round 2, dealer ids given at logon missed by the policy); MR reviewed by the stand-in (two rounds, approved: its Minors, start-up not checking instruments restored from the database, a contract row, system-test coverage of the instrument tier, and its nits fixed); Codex at its usage limit (squash of T-0311-rfq-dealer-selection)

## 0.1.28 — 2026-11-03

Commit `0a1aea88`. Full system suite: Tests run: 698, Failures: 0, Errors: 0, Skipped: 7.

Install coordinates: `com.soliscode:<module>:0.1.28`; the venue's executable jar is
`com.soliscode:market-app:0.1.28:jar:boot`.

### Caller-visible changes

- **A QuoteRequest's QuoteType (537) is read and passed on (T-0342).** The venue ignored 537 on a QuoteRequest (35=R), sent invitations without it, and took a dealer's indicative quote whatever the request asked for.
  - **The invitation carries what the requester asked for:** 537=1 (Tradeable) or 537=0 (Indicative).
  - **A request for tradeable quotes refuses an indicative quote:** QuoteStatusReport 297=5, Text "Indicative quote refused: the request asked for tradeable quotes (QuoteType 1)". That covers a quote that says 537=0 and one without 537 under `quote-type.default-value: INDICATIVE`.
  - **A request without 537 asks for tradeable quotes by default**, so an indicative quote on it, taken before, is now refused. `market.rfq.quote-type.request-default: INDICATIVE` restores the old behaviour for requests that name no QuoteType. A request with 537=0 takes indicative quotes, shown with 537=0 and never executable, as before.
  - **A QuoteType other than 0 or 1 on a QuoteRequest is refused:** QuoteRequestReject 658=99, "QuoteType (537) must be 0 (Indicative) or 1 (Tradeable)".
  - Start-up warns of `quote-type.default-value: INDICATIVE` with `request-default: TRADEABLE`, under which every quote without 537 is refused on a request that names none.
- **A dealer's quotes are withdrawn at its disconnect after a takeover (T-0342).** A session taken over offline (T-0269) and handed to its participant's logon as a new session object was taken for a displacement, so the dealer's next disconnect neither cancelled its orders nor withdrew its RFQ quotes. It now does both, as `rfq-cancel-on-disconnect` says (Feature 011 Rule DC-2). Artio 0.177 reattaches the same object, so this was not seen in practice.
- **The settings list names every key an instrument may set (T-0354).** `market-settings.json`'s `market.instruments` entry named some of an instrument's keys in its description and left others out, `trading-mode` among them: an RFQ instrument must set `trading-mode: RFQ` or `BOTH`, since the default, `ORDER`, refuses every QuoteRequest.
  - **New in `market-settings.json`: `fields` on `market.instruments`**, one entry per key an instrument may set (43 in this release, a nested block's as `price-band.enabled`), each with `key`, `type`, `allowedValues` for an enum, `default` (what the venue does when the key is left out, or null), `required` (`id`, `symbol`, `tick`), `description`, and `deprecated` for a retired key (`tick-size`, `min-price`, `max-price`). The catalog's `format` stays 1: the field is added.
  - `trading-mode`: `ORDER` (default) refuses every QuoteRequest (QuoteRequestReject 658=2), `RFQ` refuses every order, `BOTH` takes both.
  - The settings page (`settings.md`) has the same as a table, "Each item of `market.instruments`".
- **QuoteStatusRequest answers a reconnecting session with what is open and what its disconnect ended (T-0363).** Before, a QuoteStatusRequest (35=a) was answered only with live quotes, and a requester that reconnected was told nothing of its RFQs (its disconnect ends them, and its new logon was not linked to them).
  - **Each open RFQ is reported**, not only its quotes: to the requester, QuoteStatusReport 297=0 with QuoteID the RFQ's id and ExpireTime when quoting closes; to an invited dealer, its invitation (297=0, or 297=11 once it passed). Clients that counted one report per quote now get one more per RFQ.
  - **What a disconnect ended is reported on later logons** of the same CompID, while the venue remembers the RFQ: the requester's RFQs (297=6, "Requester disconnected", under its own QuoteReqID) and, with `rfq-cancel-on-disconnect` on, the dealer's withdrawn quotes (297=6, "Quote withdrawn: the dealer disconnected", under its own QuoteID).
  - **Every way FIX 4.4 asks is taken:** QuoteID the RFQ's id (`R` and digits) for one request, a QuoteID for one quote, the Instrument, or Symbol `[N/A]` for every instrument (was refused as an unknown symbol). Parties, Account and TradingSessionID are taken and do not narrow the answer.
  - **SubscriptionRequestType (263):** 0 or 1 is answered as a snapshot; 2 and any other value are refused, 297=5.
  - **A Quote Not Found answer (297=9) from the engine echoes the QuoteID named** (was `R0`), with Text "No RFQ or quote of this session's found" (was "No live quote").

- **RFQ is sequenced and journaled, and survives a restart (T-0306, ADR 048).** Before, RFQ kept everything in memory: a restart lost every open RFQ without telling anyone, RFQ ids started again at 1, and ExecIDs (`R<n>-E1`, `R<n>-E2`, `R<n>-X<k>`) repeated across restarts.
  - **ExecIDs come from the RFQ event journal:** an RFQ ExecutionReport's ExecID (17) is now a decimal number, `(1 << 62) | (0x3FFF << 48) | position`, as order fills' are derived from the event journal (was `R<n>-E1`, `-E2`, `-X<k>`). OrderID stays `R<n>-1` and `R<n>-2`.
  - **Both fills of a trade carry one trade id, in SecondaryExecID (527)**, a decimal number (was absent). FIX 4.4's ExecutionReport has no TradeReportID; RQ-7's TradeCaptureReport will carry the same id as its TradeReportID.
  - **The venue's QuoteRespID on a dealer notice** is `R<n>-N<p>`, `p` the notice's journal position (was a counter that restarted).
  - **With persistence (Topology B/C), ids and ExecIDs never repeat across restarts:** the RFQ id, quote id and ExecIDs continue, a resend after a restart gives the original ExecIDs, and clients' own ids (QuoteReqID, QuoteID, QuoteRespID) are still echoed on reports about earlier RFQs.
  - **An RFQ open at a restart ends, Text "Venue restarted":** the requester is sent QuoteStatusReport 297=6 under its own QuoteReqID, and every dealer it invited QuoteStatusReport 297=6 about the RFQ, by resend at logon (PossDup Y). Everything else the venue had decided but not sent is delivered the same way. A QuoteStatusRequest after the restart reports it.
  - Matching's shards are 0 to 14 (was 0 to 15): shard 15's fill ids are RFQ's trade ids.
  - Three Chronicle queues and a position file are kept next to the event log: `<event-log-path>-rfq/commands`, `events`, `context` and `session-position`.


### Settings

- **Added** `market.rfq.quote-type.request-default` (enum, default `TRADEABLE`): T-0342 (Feature 011 Rule QT-1): what a QuoteRequest without QuoteType (537) asks for. TRADEABLE: firm quotes only, and a dealer's indicative quote on it is refused (QuoteStatus 5). INDICATIVE: dealers may send indicative quotes as well, as before T-0342. The invitation carries what was asked for. Start-up fails for any other value.
- **Added** `market.rfq.restart.open-rfqs` (string, default `END`): ADR 048 (T-0306): what a restart does with an RFQ that was open. END (default): each ends, Text "Venue restarted", told to its requester and every dealer it invited through their sessions held offline. REBUILD: restored from the RFQ command log; not built until RQ-10 (#310), refused at start-up. No effect without persistence (Topology A).

### Tasks

- T-0306: RFQ through a command log and an event journal of its own (ADR 048, RQ-6): the RFQ engine numbers every command it takes (clients' messages, timer expiries, sessions up and down, instruments opened and closed, the restart) gap-free and logs it with the venue time before applying it (with persistence a Chronicle queue, <event-log-path>-rfq/commands, numbering continuing across restarts; Topology A in memory); every event goes to the RFQ event journal (-rfq/events; Topology A an in-memory ring) and is never dropped (the outbound queue that dropped on full is gone), each naming its target's participant id (ParticipantIdAllocator, ADR 023, with a new reverse lookup; every RfqCommand now carries its sender's); the RFQ response poller reads it from its own reported position (-rfq/session-position), never past an ExecutionReport still pending, using the journal's own positions (a Chronicle index jumps at each daily roll); an RFQ ExecutionReport's ExecID is the decimal of (1<<62)|(0x3FFF<<48)|position (was R<n>-E1/-E2/-X<k>), both fills of a trade carry one trade id, (15<<59)|(seqNo<<20)|n, in SecondaryExecID (527; FIX 4.4's ExecutionReport has no TradeReportID), and the venue's QuoteRespID to dealers is R<n>-N<position>; matching's shards are 0 to 14 (FillIdAllocator.MAX_SHARD, shard 15 RFQ's); the session layer's RFQ records (requester CompID and QuoteReqID, dealer and its QuoteID, acceptance QuoteRespIDs) go to an RFQ context log (-rfq/context) before the command they belong to and are replayed at start-up, keyed by RFQ, quote and participant, never session id, so RFQ, quote and acceptance ids continue; new setting market.rfq.restart.open-rfqs (user): END (default) reads the journal at start-up and, by one logged VENUE_RESTARTED command, ends each RFQ that was open, "Venue restarted" (requester QuoteStatusReport 297=6 under its own QuoteReqID, every invited dealer 297=6 about the RFQ), REBUILD refused until #310 (which gets the box); at start-up, before logons, everything the last run journaled and did not send goes to the participants' sessions held offline, received by resend at logon; journal-only ENDED_RECORDs keep what disconnects and restarts ended for QuoteStatusRequest across restarts; SBE RfqCommand/RfqEvent laid out afresh (schema v9) with RfqCommandCodec/RfqEventCodec; RfqEngine.stop() ends its loop between commands (EngineThread joins at shutdown); ADR 048; api-contracts (identifiers, fills, restarts, settings), Feature 011 requirements (Rule RS, AC-RFQ-100 to 102, settings) and design, roadmap, tech design, settings catalog, RELEASES Unreleased; RfqCodecsTest, ChronicleRfqStoresTest, RfqRestartTest, RfqEventPublisherTest, RfqRestartSessionTest (incl. a daily-roll position), RfqSettingsValidatorTest, FillIdAllocatorTest, RfqRestartSystemTest (Topology B with persistence: ExecIDs stable across a restart after an RFQ trade, and an RFQ open at a restart ended and told by resend); ResumingOrderEntryClient keeps every application message. Suite green (698 tests). Design reviewed by the stand-in (two rounds, approved: its three Majors, the open set from session-side records, the start-up stretch's notices dropped, replayed records keyed by session id, and its Minors fixed); MR reviewed by the stand-in (two rounds, approved: its Major, a reported position computed as index-1 at a daily roll, its Minors and nits fixed); Codex at its usage limit (squash of T-0306-rfq-sequenced-journaled)
- T-0363: QuoteStatusRequest (35=a) answers a reconnecting session with what is still open and what its disconnect ended: each open RFQ is reported, not only its live quotes (to the requester QuoteStatusReport 297=0 with QuoteID the RFQ's id, its own QuoteReqID and ExpireTime while quoting is open; to an invited dealer its invitation, 297=0 or 11 Pass once it passed); what a participant's disconnect ended is reported on any later logon of the same CompID while the venue remembers the RFQ (ADR 044): the requester's RFQs (297=6, "Requester disconnected", under its own QuoteReqID) and, with rfq-cancel-on-disconnect on, the dealer's withdrawn quotes (297=6, "Quote withdrawn: the dealer disconnected", its own QuoteID and prices), kept by the engine under a new RfqCommand.participantId (RFQ's numbering of CompIDs, RfqIds.participantId; in the SBE RfqCommand's former padding) and recognised by the response poller by CompID; every way FIX 4.4 asks is taken: QuoteID the RFQ's id (R and digits) for one request, a QuoteID for one quote, the Instrument, Symbol [N/A] for every instrument (was an unknown symbol); Parties, Account and TradingSessionID taken without narrowing; SubscriptionRequestType 0 or 1 answered as a snapshot, 2 and other values refused 297=5; a Quote Not Found (297=9) echoes the QuoteID named (was R0), Text "No RFQ or quote of this session's found", and names no RFQ, so a session learns nothing of an RFQ it has no part in; no new settings; api-contracts "RFQ over FIX 4.4" 9 (request fields, the answer table), 10 and Refusals; Feature 011 requirements (T-0363 paragraph, AC-RFQ-91, 94, 95a-d) and design; tech design; RELEASES Unreleased; RfqLifecycleTest (narrowing, invitations, requester and dealer reconnect, cancel-on-disconnect off, retention), ArtioFixTranslatorRfqTest, ArtioRfqResponsePollerTest, RfqQuoteStatusSystemTest (standard FIX 4.4 dictionary: each way of asking, a dealer's and a requester's reconnect, nothing of another's RFQ); ArtioFixTestClient.awaitQuoteStatus skips a report without QuoteReqID. Suite green (696 tests). Reviewed by the stand-in (two rounds, approved; its Major, a Quote Not Found leaking another RFQ's instrument, its Minor, stale AC-RFQ-91/94, and its nits fixed); Codex at its usage limit (squash of T-0363-rfq-quote-status-after-reconnect)
- T-0354: the settings list names every key an instrument may set: market-settings.json's market.instruments entry gains fields, one per key the instrument record binds (43, a nested block's as price-band.enabled), each with key, type, allowedValues for an enum, default (what the venue does when it is left out, or null), required (id, symbol, tick), description, and deprecated for a retired key (tick-size, min-price, max-price); trading-mode among them: ORDER (default) refuses every QuoteRequest (658=2, "Instrument does not support RFQ trading mode"), RFQ refuses every order, BOTH takes both, so an RFQ instrument must set RFQ or BOTH; before, the entry's prose named some keys and left out trading-mode, shard, the quantity limits, price-band, the schedule times, eod, schedule-mode, group-id and the RFQ overrides; the keys and their descriptions are in META-INF/market-settings-fields.yml, their types come from InstrumentsProperties.InstrumentConfig, and SettingsCatalogGenerator fails the build when the two do not name the same keys; the settings page has a table "Each item of market.instruments"; catalog format stays 1; SettingsCatalogTest: every key the record binds is a field (independent reflection), trading-mode's values, default and refusals, the required and retired keys, and every published default equals what the venue applies to an instrument that sets only id, symbol and tick (bound by Spring's Binder, seeded by InstrumentBootstrap); docs: build-and-test (the settings catalog), settings.md, RELEASES Unreleased, Feature 011 requirements and design, api-contracts (RFQ over FIX 4.4), deployment-view (its shard-id row was wrong: the key is shard, default 0). Suite green (693 tests). Reviewed by the stand-in (two rounds, approved; its Minor, a test tying the published defaults to the code, and three nits fixed); Codex at its usage limit (squash of T-0354-instrument-settings-trading-mode)
- T-0342: a QuoteRequest's QuoteType (537) is read and passed on: the invitation carries what the requester asked for (1 Tradeable or 0 Indicative); under a request for tradeable quotes a dealer's indicative quote is refused (QuoteStatusReport 297=5, "Indicative quote refused: the request asked for tradeable quotes (QuoteType 1)"), whether the dealer said 537=0 or default-value made it indicative; under 537=0 it is taken, shown with 537=0 and never executable (QT-2); a request without 537 asks for market.rfq.quote-type.request-default (new; TRADEABLE default per the contract, INDICATIVE keeps the old behaviour, matched in any case; any other value fails start-up), and any other 537 on a QuoteRequest is refused 658=99 before its QuoteReqID is reserved; RfqSettingsValidator warns of default-value=INDICATIVE with request-default=TRADEABLE; a session registered while its participant was away (taken over offline, T-0269) and replaced by a new Session object at the logon is no longer marked displaced, so its next disconnect cancels its orders and withdraws its quotes (Rule DC-2); every session acquired offline, not only dealers', is tracked as registered away; api-contracts ("As built", request, invitation and Quote tables, Refusals, settings), Feature 011 requirements (QT-1, QT-2, DC-2, AC-RFQ-23a, 23b, 60a) and design, tech design, deployment view, settings catalog, RELEASES Unreleased; QuoteTypeEnforcerTest, RfqProcessorTest, RfqEventPublisherTest, ArtioFixTranslatorRfqTest, ArtioRfqResponsePollerTest, ArtioMarketAcceptorRfqTest (replaced-object cases for a dealer and a requester-only session, a genuine displacement still marked), RfqSettingsValidatorTest, RfqQuoteTypeDefaultTest, RfqQuoteTypeSystemTest (indicative taken under 537=0, refused with no 537 and under 537=1), RfqAcceptanceSystemTest (invitation 537=0); the rfq-lifecycle test profile sets request-default INDICATIVE. Suite green (693 tests). Reviewed by the stand-in (two rounds, approved; its two nits fixed); Codex at its usage limit (squash of T-0342-rfq-quotetype-stale-displacement)

## 0.1.27 — 2026-11-02

Commit `07b8c8e6`. Full system suite: Tests run: 692, Failures: 0, Errors: 0, Skipped: 7.

Install coordinates: `com.soliscode:<module>:0.1.27`; the venue's executable jar is
`com.soliscode:market-app:0.1.27:jar:boot`.

### Caller-visible changes

- **What an instrument with no dealer list gets is a setting (T-0352).** `market.rfq.no-dealer-list`: `EVERYONE` (the default) sends an RFQ on an instrument that names no dealer list (nor its `rfq_dealer_allowlist` rows, nor its group) to every dealer logged on, as since T-0304; `REJECT` refuses such a request, `QuoteRequestReject` 658=8, Text "No dealer list for this instrument", and start-up warns of each RFQ instrument naming no list. Release 0.1.26 refused every request on such an instrument ("No eligible dealers for this instrument") while dealers were logged on; T-0304, merged since, invites them, now shown over FIX for firm sessions (`market.firms[*].sessions`) and for a dealer logging on while the venue runs.
- **A dealer's QuoteIDs are its own across a reconnect (T-0353).** A dealer's QuoteIDs (117) were unique only within one logon. With `rfq-cancel-on-disconnect` off, a dealer's quotes survive a reconnect, but on its new logon the venue no longer knew them by their QuoteIDs: a QuoteStatusRequest or a QuoteCancel (QuoteCancelType 1) naming one was answered QuoteStatus 9 (Quote Not Found), and a new Quote reusing one was taken, after which two live quotes shared the QuoteID and a QuoteResponse or fill naming it did not say which it meant. A dealer's QuoteIDs are now kept per dealer (its CompID) for as long as the venue remembers their RFQ, as on one logon before: on a new logon, a Quote reusing one is refused (QuoteStatusReport 297=5, "QuoteID … has already been used") and the earlier quote is unaffected; a QuoteStatusRequest and a QuoteCancel type 1 find the earlier quote by it; and a NewOrderSingle may not use it as a ClOrdID. With `rfq-cancel-on-disconnect` on (the default) the quotes are withdrawn at the disconnect as before, but their QuoteIDs, too, stay used on the dealer's next logon while their RFQ is remembered. The refusals of a QuoteCancel naming no live quote of the dealer's now say "No live quote … of this dealer" and "No live quote of this dealer" (were "of this session").
- **RFQ speaks standard FIX 4.4 (T-0351).** A client encoding with the standard FIX 4.4 dictionary could not accept or pass, and read some of the venue's RFQ messages as malformed.
  - **An acceptance, a counter or a pass names the quote by the venue's QuoteID alone.** FIX 4.4's QuoteResponse (35=AJ) has no QuoteReqID (131); the venue required one, and refused a QuoteResponse without it ("Unknown QuoteReqID"). It now finds the RFQ from the QuoteID, which must be on one of the session's own RFQs (else 35=j, 380=1, "Unknown QuoteID"). A QuoteReqID is still read where a client sends one, and must then name that RFQ. A QuoteResponse with neither is refused with 35=j, 380=5.
  - **Every QuoteStatusReport (35=AI) carries a QuoteID (117) and the instrument**, both required by FIX 4.4. One about a whole RFQ (the request's acknowledgement, its end, a counter or pass refused after the end) carries the RFQ's id, `R` and digits, where it had none: a client tells it from a report about one quote by that, not by the QuoteID's absence. An answer about nothing found carries the QuoteID asked about, or `R0`, and the Symbol `[N/A]` where none was named.
  - **The QuoteResponse a dealer is told the outcome with no longer carries QuoteReqID**; its QuoteID, the dealer's own, names the quote. It goes only to a dealer with a quote: an invited dealer that never quoted is now told the RFQ's end by QuoteStatusReport, QuoteReqID and QuoteID both the venue's RFQ id, QuoteStatus 7 (expired), 4 (the requester passed) or 6 (ended by the venue, the reason in Text; or the RFQ traded, Text "Done away", where `done-away-notification` is on). Before, it was a QuoteResponse 3, 6 or 5 without a QuoteID.
- **A SecurityList for every instrument is answered on a venue of any size (T-0343).** The answer to a `SecurityListRequest (35=x)` with `SecurityListRequestType (559) = 4` was one `SecurityList (35=y)` holding every instrument. On a venue of more than about 700 instruments it did not fit the 16 KB in which the FIX engine encodes a message: it was never sent, and on the market-data port the error stopped the thread that serves every market-data session. The answer is now split into as many `SecurityList` messages as it needs, each under that size, on both ports. Each carries the request's `SecurityReqID (320)`, one `SecurityResponseID (322)`, and `TotNoRelatedSym (393)`, the number of instruments in all of them; `LastFragment (893)` is `N` on each but the last, which has `Y`. A client that reads only the first `SecurityList` of an answer now sees only part of the list on a large venue.
  - Any message too large for that buffer is now refused and logged ("Message not sent, too large for the session buffer"), and the session and its connection go on; it no longer stops the thread that sent it.
- **RFQ settings do what they say (T-0304, RQ-4 of the RFQ roadmap).** Several RFQ behaviours were hard-coded against Feature 011's defaults, about a dozen documented keys were not read, and the dealer lists were fixed at start-up.
  - **Negotiation is off by default.** A requester's counter (QuoteResponse QuoteRespType 2) was taken whenever the execution mode was EXPLICIT; it is now refused (QuoteStatusReport 297=5, "Negotiation not enabled") unless `market.rfq.allow-negotiation=true`.
  - **The quantity policy is a setting** (`market.rfq.quantity-matching`, default `EXACT` as before). `DEALER_QUANTITY` trades the quote's size and `MINIMUM` the smaller of the quote's and the request's; under either, a quote of any size above 0 is taken. Each fill's `OrderQty`, `LastQty` and `CumQty` are the traded quantity.
  - **Defaults now Feature 011's.** The quote window (`quote-window.timer-seconds`) is 30 s (was 15), the MIN_DEALER threshold (`quote-window.min-dealers`) is 2 (was 1), and the cap on a request's ExpireTime and the requester-closed window (`quote-window.max-timer-seconds`) is 120 s (was 300). A venue that relied on the old values sets them.
  - **Dealer lists follow the instrument and its group, and can change while the venue runs.** An RFQ is sent to the instrument's list (`market.instruments[*].rfq.dealers`, or `rfqDealers` through `PATCH /admin/instruments/{id}`), else the database's `rfq_dealer_allowlist` rows, else its group's (`market.instrument-groups.groups[*].rfq-dealers`, or the group's `rfqDealers` through the admin API), else every dealer logged on: every session whose RFQ role is `DEALER` or `BOTH` (the default), but never the requester itself. A change takes effect for the next RFQ. Before, the lists were read once at start-up, the group's list was never used, and an instrument with no list reached only the dealers named on some other instrument's list (often none, so the request was refused as "No eligible dealers for this instrument"). An empty list counts as none.
  - **A requester-only session (RFQ role `REQUESTER`) is no longer invited** to quote, even when a dealer list names it.
  - When more dealers are eligible than one RFQ may invite (`market.rfq.max-dealers`, 64), each RFQ starts at a different dealer, so all are asked in turn.
  - A dealer's next logon waits for its quotes to be withdrawn (Rule DC-3) only if it has sent a Quote; a session that may quote but has not is let straight back on.
  - **Start-up refuses contradictory RFQ settings** (Feature 011): `execution-mode=AUTO_BEST` with `quote-type.default-value=INDICATIVE`, with `allow-negotiation=true`, or with a `REQUESTER_CLOSE` window (the venue's or an instrument's); and `quote-selection.strategy=WEIGHTED` without both weights, or with one outside 0.0 to 1.0. It warns, per RFQ instrument, of `done-away-notification=false` on a multi-dealer instrument (and with `FULL_DISCLOSURE` or `POST_TRADE`), `AUTO_BEST` with `DEALER_QUANTITY`, and a MIN_DEALER threshold above the instrument's dealers, or of 1 with several.
- **Settings refused at start-up, naming the key (T-0304).** Retired: `market.artio.session.rfq-port` and `market.rfq.fix-port` (ADR 047: RFQ runs on the order-entry port), `market.rfq.quote-window.min-dealer-count` (the threshold is `min-dealers`), `market.rfq.id-retention`. Documented but not built yet, each refusal naming the task that builds it: `market.rfq.recovery-timeout-seconds` (T-0310), `market.rfq.dealer-feedback` (T-0314), `market.rfq.show-size-to-dealers` (T-0312), `market.rfq.dealers-per-request.min` and `.max` (T-0311). Newly read: `market.instruments[*].rfq.quote-window-type`.
- **`market.matching.max-instruments` was never read (T-0343).** The architecture document described it (default 1000); it no longer does, and no setting caps the number of instruments.

### Settings

- **Added** `market.rfq.allow-negotiation` (boolean, default `false`): T-0304 (Feature 011 Rule NEG-0): whether a requester may counter a quote (QuoteResponse QuoteRespType 2); false, the default, refuses a counter. Start-up fails if it is true with execution-mode AUTO_BEST
- **Added** `market.rfq.expiry-batch-size` (integer, default `50`): T-0304: the most quote expiries (ValidUntilTime) the timer thread fires per tick; the rest fire on the next ticks. 0 or less means the default, 50
- **Added** `market.rfq.negotiation-timeout-seconds` (integer, default `0`): T-0304 (Feature 011 Rule NEG): seconds a counter may wait for the dealer's answer; 0, the default, sets no limit. Any other value fails start-up until the negotiation timer is built (T-0318)
- **Added** `market.rfq.no-dealer-list` (enum, default `EVERYONE`): T-0352: what a QuoteRequest on an instrument that names no dealer list (nor its `rfq_dealer_allowlist` rows, nor its group) gets: EVERYONE (the default) invites every dealer logged on; REJECT refuses it (QuoteRequestReject 658=8)
- **Added** `market.rfq.quantity-matching` (enum, default `EXACT`): T-0304 (Feature 011 Rule TE-4): how a quote's size is matched against the request: EXACT (the default) refuses a quote of another size; DEALER_QUANTITY trades the quote's size; MINIMUM trades the smaller of the two
- **Added** `market.rfq.quote-selection.weighted.price-weight` (decimal, default none): T-0304 (Feature 011 Rule QP-1): the WEIGHTED strategy's weight on price, 0.0 to 1.0. Required when market.rfq.quote-selection.strategy=WEIGHTED; start-up fails without it. Was a hard-coded 0.7.
- **Added** `market.rfq.quote-selection.weighted.size-weight` (decimal, default none): T-0304 (Feature 011 Rule QP-1): the WEIGHTED strategy's weight on size, 0.0 to 1.0. Required when market.rfq.quote-selection.strategy=WEIGHTED; start-up fails without it. Was a hard-coded 0.3.
- **Added** `market.rfq.quote-type.require-dealer-specification` (boolean, default `false`): T-0304 (Feature 011 Rule QT-1): whether a dealer's Quote must state its QuoteType (537); one that does not is refused (QuoteStatus 5, Text QuoteType required). false applies market.rfq.quote-type.default-value. Was hard-wired false.
- **Added** `market.rfq.timer-batch-size` (integer, default `50`): T-0304: the most RFQ timers (window, selection and quote expiries) the timer thread fires per tick; the rest fire on the next ticks. 0 or less means the default, 50
- **Removed** `market.artio.session.rfq-port`.
- **Changed** `market.rfq.execution-mode`: default none → `EXPLICIT`.
- **Changed** `market.rfq.quote-window.max-timer-seconds`: default `300` → `120`.
- **Changed** `market.rfq.quote-window.min-dealers`: default `1` → `2`.
- **Changed** `market.rfq.quote-window.timer-seconds`: default `15` → `30`.

### Tasks

- T-0352: what an RFQ instrument with no dealer list gets is a setting, market.rfq.no-dealer-list: EVERYONE (default) invites every logged-on DEALER or BOTH session but the requester, as T-0304 built (release 0.1.26, before T-0304, fell back to the dealers named on any instrument's list, so with none anywhere it refused every request "No eligible dealers for this instrument"); REJECT refuses such a request (QuoteRequestReject 658=8, "No dealer list for this instrument") through DealerRouter.NO_DEALER_LIST from RfqDealerLists, and start-up warns of each RFQ instrument naming no list (RfqSettingsValidator); the instrument's list, the rfq_dealer_allowlist rows and the group's still come first; api-contracts (settings, "Who is invited", Refusals: the only reason-8 refusals for want of dealers), Feature 011 requirements (AC-RFQ-96a, 96b) and design, tech design, deployment view, settings catalog, RELEASES; RfqDealerListsTest, RfqSettingsBehaviourTest, RfqSettingsValidatorTest, RfqSettingsSystemTest.aDealerLoggingOnLaterIsInvitedToTheNextRfqOnAnInstrumentNamingNoList (a firm session logging on mid-run), RfqNoDealerListRejectSystemTest. Suite green (692 tests). Reviewed by the stand-in (one round, approved; its test nit fixed); Codex at its usage limit (squash of T-0352-rfq-no-dealer-list)
- T-0353: a dealer's QuoteIDs are its own across a reconnect: RfqIds keeps them by the dealer's CompID (SessionRegistry.participantOf), not by the per-logon session id, for as long as the venue remembers their RFQ (retention unchanged); with rfq-cancel-on-disconnect off, a Quote on the new logon reusing a QuoteID of a quote that survived is refused (297=5, "QuoteID … has already been used") and the surviving quote is unaffected, a QuoteStatusRequest or a QuoteCancel type 1 on the new logon finds it by its QuoteID (was 297=9), and a NewOrderSingle may not use it as a ClOrdID; its fill already reached the dealer's current session by the stable dealer id; with the setting on (default) quotes are withdrawn at the disconnect as before, and their QuoteIDs also stay used on the next logon while their RFQ is remembered (accepted by the user, noted in RELEASES); QuoteRespIDs and QuoteReqIDs stay per session; the refusal texts say "of this dealer"; api-contracts "Where the venue still differs" loses its two reconnect bullets, the Identifiers table, the id-space rule and the dealer-disconnect bullet state the contract; Feature 011 requirements and design, RELEASES; RfqIdsTest, ArtioFixTranslatorRfqTest (reconnect under a new session id), SessionRegistryTest, RfqLifecycleSystemTest.aDealersQuoteIdsStaysItsOwnAcrossAReconnect. Suite green (689 tests). Reviewed by the stand-in (one round, approved; its two nits fixed); Codex at its usage limit (squash of T-0353-dealer-quoteids-per-dealer)
- T-0351: RFQ in standard FIX 4.4: an acceptance, counter or pass (QuoteResponse 35=AJ) names the quote by the venue's QuoteID alone and the RFQ is found from it (QuoteReqID 131, not in FIX 4.4's QuoteResponse, is still read where sent and must agree; a quote on another session's RFQ is 380=1, neither id 380=5); every QuoteStatusReport carries QuoteID (117) and the Instrument as FIX 4.4 requires: the RFQ's id R<n> on a report about a whole RFQ, R0 and [N/A] where nothing is known (RfqStatusRefusals); dealer QuoteResponses carry no 131 and go only to dealers with a quote, and an invited dealer that never quoted is told the RFQ's end by QuoteStatusReport with the requester's status (6 "Done away" on a trade); venue FIX44.xml keeps 131 on AJ only as optional, AI QuoteID required; QuickFIX/J's standard FIX44.xml in market-test-support with Artio codecs generated from it and the StandardFix44 checker; RfqStandardFix44SystemTest sends every RFQ message with the standard codecs and checks every RFQ message received; api-contracts "RFQ over FIX 4.4", Feature 011 requirements and design, RELEASES and the fix-protocol reference corrected (it listed 131 as optional on AJ and 117 as conditional on AI); existing RFQ system tests updated. Suite green (688 tests). Reviewed by the stand-in (two rounds, approved); Codex at its usage limit (squash of T-0351-rfq-standard-fix44)
- T-0304: RFQ configuration that does what it says (RQ-4): hard-coded RFQ behaviour becomes settings with Feature 011's defaults: allow-negotiation (off; was on whenever EXPLICIT), quantity-matching (EXACT, DEALER_QUANTITY, MINIMUM, now executed and ranked as Rule TE-4 says), quote-type.require-dealer-specification, the WEIGHTED weights (were 0.7/0.3), timer- and expiry-batch-size, negotiation-timeout-seconds (only 0 until T-0318), instruments[*].rfq.quote-window-type; timer-seconds 15→30, min-dealers 1→2, max-timer-seconds 300→120; retired or unbuilt keys (fix-port, artio rfq-port, min-dealer-count, id-retention, recovery-timeout-seconds, dealer-feedback, show-size-to-dealers, dealers-per-request.*, lease.etcd.lease-key, window-timeout-max-seconds) refused at start-up naming the key; Feature 011's FATAL and WARN rules in RfqSettingsValidator, run by MarketConfigValidator; dealer lists resolved when each RFQ opens (instrument, rfq_dealer_allowlist, group, else every dealer logged on), so runtime changes apply to the next RFQ; every session that may quote gets a dealer id at logon, the requester is never invited, REQUESTER-only sessions never are, dealers beyond max-dealers are asked in turn, and only a dealer that has quoted waits at the DC-3 logon gate; Feature 011, api-contracts, architecture and deployment docs and the settings catalog as built; RfqSettingsBehaviourTest, RfqDealerListsTest, RfqSettingsValidatorTest, wiring test, RfqSettingsSystemTest. Suite green (686 tests). Reviewed by the stand-in (two rounds, approved); Codex at its usage limit (squash of T-0304-rfq-config-settings)
- T-0343: a SecurityList of any size reaches the client: InstrumentDiscovery.securityList now splits the answer into fragments that fit Artio's 16 KB session buffer (each instrument's entry measured, 2 KB left for the session header; every fragment carries SecurityReqID, one SecurityResponseID, 560=0 and TotNoRelatedSym 393 = the whole count; LastFragment 893 N on all but the last), sent in order on the order-entry and market-data ports; SessionOutboundWriter refuses a message too large for the session buffer (Artio's IndexOutOfBoundsException, thrown before a sequence number is taken) with MESSAGE_TOO_LARGE and an error log instead of throwing to the poller, and both discovery handlers catch what a request throws, so it can no longer stop md-artio-library-poller; architecture.md no longer describes market.matching.max-instruments (never read) and its thread count is per shard; api-contracts.md and Feature 041 design.md describe the fragments; InstrumentDiscoveryTest, SessionOutboundWriterRetryTest, MdArtioSessionHandlerInstrumentReferenceTest, LargeSecurityListSystemTest (1,202 instruments, both ports, market data served afterwards). Suite green (680 tests). Reviewed by the stand-in (one round, approved; its log-text nit fixed); Codex at its limit (squash of T-0343-security-list-fragments)

## 0.1.26 — 2026-11-01

Commit `9a677aef`. Full system suite: Tests run: 678, Failures: 0, Errors: 0, Skipped: 7.

Install coordinates: `com.soliscode:<module>:0.1.26`; the venue's executable jar is
`com.soliscode:market-app:0.1.26:jar:boot`.

### Caller-visible changes

- **An order sent the moment the Logon reply is read is no longer lost (T-0325).** The order-entry engine hands a new session to the venue just after its Logon reply, and a message that arrived in between was dropped without a reject. It happened on a session's first logon (the simulator lost up to 7 orders in 40 logons; the venue's own test, nearly every one). The venue now has those messages replayed to it as it takes the session, so each is processed or refused, once. A client no longer needs to check order entry with a first request before it trades.
- **The order-entry session layer keeps up with matching again (T-0346; a regression in 0.1.25).** Since 0.1.25 matching tells the session layer of each change to an instrument's best prices, and the session layer answered each by scanning every order it held, open or recently closed, for Cancel-If-Not-Best orders. On a busy venue (the simulator's 346 stocks and 22 clients) that took a few milliseconds a change, and the session layer fell ever further behind: execution reports arrived up to minutes late, so clients sent cancel/replace requests for orders already filled, which were refused as too late. The session layer now keeps the Cancel-If-Not-Best orders apart, by instrument, and looks only at those.
- **A time an instrument's schedule leaves out takes the venue's default (T-0338).** A `market.instruments[*].schedule` without `open-time` or `post-close-end-time` stopped the venue at start-up with a NullPointerException that named no setting. Each of the five times (`open-time`, `opening-uncross-time`, `pre-close-time`, `closing-uncross-time`, `post-close-end-time`) a schedule leaves out now takes the venue's default schedule's (09:30, 09:30:30, 15:55, 16:00 and 16:30, New York time), as for an instrument with no `schedule`, and start-up logs which times each instrument took.
  - **A change for a schedule that gives its open and end but not its calls.** With auctions on, such a schedule used to trade continuously from its open to its end. It now has the default calls: continuous trading until 15:55, a closing auction at 16:00, then closed until its end. A day that ends before 16:00 is refused at start-up ("post-close-end-time … is before the closing uncross"). Give the call times, or set `auctions: NONE`, to keep the old day.
  - With `auctions: NONE` (the instrument's or the venue's), the call times left out are the open and the post-close end, as before.
  - The start-up check of a schedule's order now checks it with the defaults in. A refusal of a schedule that leaves times out lists them: "(left out, so the venue's default: pre-close-time, …)".


### Settings

No setting added, removed, renamed, or changed in its default.

### Tasks

- T-0338: a time an instrument's schedule leaves out takes the venue's default: a schedule without open-time or post-close-end-time stopped the venue at start-up with a NullPointerException naming no setting; Schedule.withVenueDefaults now fills each omitted time from the default schedule (09:30, 09:30:30, 15:55, 16:00, 16:30; with auctions NONE the calls left out are still the open and the end); MarketConfigValidator checks the resolved schedule, logs the times each instrument left out, and lists them on a refusal; a schedule giving its open and end but not its calls now gets the default calls (noted in RELEASES.md); Feature 035's defaults table corrected (16:30, intraday-auction-times); PartialScheduleTest, validator tests, PartialScheduleSystemTest. Reviewed by the stand-in (three rounds); Codex at its limit (squash of T-0338-partial-instrument-schedule)
- T-0346: the order-entry session layer keeps up with matching's event journal again (a regression in 0.1.25): each best-price change (T-0323) made the CINB monitor scan every order context, open and retained, on the outbound poller's thread (about 5 ms an event at 120k contexts); OrderContextStore now keeps a per-instrument CINB index and the monitor reads only that; BestPricesPollerThroughputTest (97 s before, 0.09 s after); the simulator's regular-open trial on this build: 0 "behind matching" warnings, against 39 (up to 195 s) on 0.1.25 run minutes later. Reviewed by the stand-in (two rounds); Codex at its limit (squash of T-0346-session-journal-lag)
- T-0325: an order sent the moment the Logon reply is read is processed, never dropped: the order-entry library has the engine replay what arrived since the Logon as it takes a new session (was NO_MESSAGE_REPLAY; the engine logs inbound messages since T-0237); a replayed message is taken only on its own logged-on session and from its own participant; PostLogonOrderSystemTest (40 first logons, two orders at once after each, all answered once). Also: the stand-in reviewer runs at high effort; the T-0123 per-logon window is no longer a tolerated flake family. Reviewed by the stand-in (two rounds); Codex at its limit (squash of T-0325-oe-post-logon-window)

## 0.1.25 — 2026-11-01

Commit `c2404c0f`. Full system suite: Tests run: 676, Failures: 0, Errors: 0, Skipped: 7.

Install coordinates: `com.soliscode:<module>:0.1.25`; the venue's executable jar is
`com.soliscode:market-app:0.1.25:jar:boot`.

### Caller-visible changes

- **RFQ: who may do what (T-0301, RQ-1 of the RFQ roadmap; ADR 047).** Nothing checked this before: any session's QuoteCancel ended any RFQ, a dealer could hit or cancel the requester's RFQ, uninvited sessions could quote, and QuoteReqIDs were shared across sessions.
  - **Ids are per session, and RFQ ids are in two spaces.**
    - A requester's QuoteReqID is its own. Two sessions may use the same one, and a session may not use one twice ("Duplicate QuoteReqID").
    - Dealers now see the venue's RFQ id as the QuoteReqID, `R` followed by digits (was a bare number), and quote on it.
    - Messages to the requester carry its own QuoteReqID (was the venue's number).
    - QuoteIDs and QuoteRespIDs may be alphanumeric (a non-numeric QuoteID used to be refused) and are echoed as sent.
    - A session's ClOrdIDs, the QuoteIDs it sends as a dealer and the QuoteRespIDs it sends as a requester are one id space: an id used as one cannot be used again as any of them. Clients must send a fresh QuoteID for each quote, and a fresh QuoteRespID for each response.
  - **Only the requester may hit, counter or pass.** A QuoteResponse from any other session names an RFQ it does not have and is refused (BusinessMessageReject, 380=1).
  - **Only invited dealers may quote.** Another session's quote is refused (QuoteStatusReport 297=5). The requester is never invited to its own RFQ.
  - **A QuoteCancel is the dealer's.**
    - It withdraws the dealer's own quote: QuoteCancelType 1 with its QuoteID, or 4 for all its quotes, on the RFQ named or on every RFQ. The dealer is told (297=1, 4, or 9 when it has no such quote) and the requester is told the quote was removed (297=6).
    - A requester's QuoteCancel is refused (35=j, 380=6); a requester ends its RFQ with QuoteResponse QuoteRespType 6 (Pass).
  - **The winning dealer receives its fill under every anonymization strategy.** Under ANONYMOUS, the default, it was sent to an id derived from the quote, which could be another participant's.
  - **New: RFQ roles per session.** `rfq-role` is `REQUESTER`, `DEALER` or `BOTH` (the default). It can be set on `market.firms[*].sessions[*]` and `market.sessions.list[*]`, as the `rfq_role` column of `market_sessions` (migration V11) with the JDBC source, and as `rfqRole` on the admin API's session endpoints. A message the role does not allow is refused (35=j, 380=6).
  - **New: live RFQs per requester and instrument are capped** by `market.rfq.max-concurrent-rfqs-per-requester-instrument` (default 1; 0 for no limit). It is a documented setting that was not read before.
- **RFQ: the messages a FIX 4.4 client can use (T-0302, RQ-2 of the RFQ roadmap; ADR 047).** RFQ now speaks the contract in api-contracts "RFQ over FIX 4.4". Before, dealers were invited with a QuoteStatusReport they could not price, the requester was never shown the quotes, refusals were ExecutionReports, and a missing QuoteRespType was taken as a hit.
  - **Dealers are invited with a QuoteRequest (35=R)** carrying the venue's RFQ id (`R<n>`), the instrument (Symbol and its reference fields, SecurityID among them), Side, OrderQty, ExpireTime, TransactTime and `Text="Invitation to quote"` (was a QuoteStatusReport, 297=10).
  - **The requester is acknowledged** (QuoteStatusReport 297=0, with ExpireTime) and, when quoting closes, **shown each live quote as a Quote (35=S)** under the venue's QuoteID (`Q<n>`): BidPx, OfferPx, BidSize, OfferSize, QuoteType and ValidUntilTime. It accepts by that QuoteID only; the dealer's own QuoteID is no longer taken.
  - **A refused QuoteRequest gets QuoteRequestReject (35=AG)** with QuoteRequestRejectReason: 1 unknown instrument, 2 not in an RFQ mode or not trading, 3 inexact quantity or the per-requester cap, 6 the session's role or the firm is suspended, 8 no eligible dealer, 99 a duplicate QuoteReqID or the RFQ pool full. A dealer-only session's QuoteRequest is now 35=AG 658=6 (was 35=j).
  - **A quote must price the side the requester trades** (OfferPx for a buyer, BidPx for a seller, both for a two-way request) and is refused otherwise (297=5); nothing executes at a price of 0.
  - **QuoteRespType from a requester:** 1 (hit or lift), 2 (counter) and 6 (pass). A missing 694 is refused (35=j, 380=0, "QuoteRespType (694) is required"); any other value, 5 included, is refused (it was taken as a pass).
  - **Fills** carry OrdType `D`, Symbol and SecurityID, Side, OrderQty, LastQty, LastPx, CumQty, LeavesQty, AvgPx, TransactTime and TradeDate. OrderID is `R<n>-1` (requester) or `R<n>-2` (dealer). The requester's ClOrdID and QuoteRespID are its hit's QuoteRespID; the dealer's ClOrdID is its QuoteID.
  - **Dealers are told the outcome with QuoteResponse (35=AJ)**: 5 done away (with `done-away-notification`), 3 expired, 6 when the requester passed, 2 for a counter with both prices. The requester is told the RFQ's end with QuoteStatusReport without a QuoteID: 7 expired, 4 when it passed.
  - **Internal:** the `RfqEvent` SBE message changes (schema version 8). Processes of a topology must run the same release.
- **RFQ: the lifecycle as specified (T-0303, RQ-3 of the RFQ roadmap; ADR 047).** Much of it existed only in the engine; it now works over FIX.
  - **Quotes are shown as they arrive (`LIVE`, the new default) or when quoting closes (`SEALED`).** The setting is `market.rfq.quote-presentation`, an instrument's `rfq.quote-presentation`, a group's `rfq-quote-presentation`, or `rfqQuotePresentation` on `PATCH /admin/instruments/{id}`. Under `LIVE` the requester may accept a quote while quoting is open. Before, quotes were shown only at the close.
  - **Dealers can revise, withdraw and pass.**
    - A new Quote replaces the dealer's live one, and the requester is told the old one was removed (297=6). The new setting `market.rfq.allow-dealer-quote-update` (default true) controls this; revisions were refused before.
    - QuoteCancel withdraws one quote or all of the dealer's quotes.
    - A dealer declines with QuoteRequestReject (35=AG), reason 10 (Pass).
    - When every dealer has passed or withdrawn, the RFQ ends at once (297=7, "No quotes").
  - **Times are honoured.**
    - A request's ExpireTime (126) sets when quoting closes, capped by the new `market.rfq.quote-window.max-timer-seconds` (default 300). One already past is refused (35=AG, 658=4).
    - A quote's ValidUntilTime (62) expires it; both sides are told (297=7), and it can no longer be accepted.
    - `market.rfq.selection-timeout-seconds` now arms the selection timer. Its default is 0, meaning no limit; before, it was read as 10 s but never armed.
  - **The requester-closed window (`REQUESTER_CLOSE`) stays open until the requester accepts.** Before, it acted as a timer.
  - **AUTO_BEST executes at every window close.** Both sides get fills, and the other dealers get their notices. The requester's fill carries its QuoteReqID as ClOrdID. Before, AUTO_BEST sent no ExecutionReports and never executed under a timer window.
  - **A refused acceptance is an ExecutionReport reject** (150=8, OrdType D, ClOrdID the QuoteRespID); it was a QuoteStatusReport. This includes an acceptance that reaches an RFQ after it has ended. Each fill or refusal echoes the QuoteRespID of the acceptance it answers, however many are in flight. A dealer's Quote on an RFQ that has ended is refused naming its QuoteID ("Quote window has closed").
  - **An RFQ fill for a participant that is away is kept** on its session held offline and fetched by its resend request at its next logon, as order reports are (T-0237). It used to be dropped after 5 s.
  - **Disconnects.**
    - A requester's disconnect ends its RFQs: every dealer is told (35=AJ 694=6, "Requester disconnected"), and the engine slot is freed (it used to leak).
    - A dealer's disconnect withdraws its quotes, and the requester is told (297=6). Until the withdrawal is done the dealer's logon is refused (it is logged out and logs on again).
    - The new per-session `rfq-cancel-on-disconnect` controls the withdrawal (default true). It can be set in YAML, as JDBC column `rfq_cancel_on_disconnect` (migration V12), or as `rfqCancelOnDisconnect` on the admin API.
    - That refusal lasts at most 10 s. A session the membership removes has its quotes withdrawn.
    - Only dealers logged on are invited.
  - **RFQs follow the order book.** A QuoteRequest is taken only in continuous trading (it used to be refused only when halted, suspended or closed). Open RFQs end when their instrument leaves continuous trading ("Instrument halted" or "Instrument closed").
  - **QuoteStatusRequest (35=a)** reports a session's live RFQ quotes, echoing QuoteStatusReqID, or 297=9. `QUOTE_STATUS_REQUEST` is now an implemented `quote-management` feature.
  - **Internal:** the `RfqCommand` SBE message gains `expireTimeMs`, `requestRef` and `dealerId`, and `RfqEvent` gains `requestRef` (schema version 8, unreleased).
- **Market orders trade again when nothing has traded yet and a notional limit is set (T-0323, a 0.1.24 regression).** The session layer's best bid and ask were never updated after the QFJ layer was retired, so a market order before an instrument's first trade had no reference price and was refused (`OrdRejReason=3`, "No reference price for the market order's notional") under `market.pre-trade.market-order-notional.no-reference: REJECT`, the default. Matching now sends each instrument's best prices to the session layer whenever they change, and a market order is counted at the best opposite price, as 0.1.24's notes describe. The same prices now also reach the other checks that read them, each of which saw an empty book before:
  - a price band with `reference: BEST_OPPOSITE` is measured from the best opposite price (it was skipped);
  - a peg order is refused for want of a reference only when its reference side is really empty (with `unavailable-reference-action: REJECT`, every midpoint, bid, ask and market peg was refused);
  - `ExecInst=6` (PDI) refuses an order that would take the best opposite price (it never did);
  - `ExecInst=d` (CINB) orders are cancelled when they are no longer at the best ("CINB: no longer at best"; they never were).
- **RFQ on the wire (T-0305, RQ-5 of the RFQ roadmap).**
  - **Only RFQ ExecutionReports are kept for a participant who is away (#298).** Every other RFQ message for a session that is not logged on used to be held for 5 s, and a dealer who logged on again within that time received it on its new session, where an old RFQ's notice could be taken for a new one's. Those messages (invitations, Quotes, QuoteStatusReports, QuoteRequestRejects, QuoteResponses) are now dropped, as api-contracts "RFQ over FIX 4.4" §10 says, and without the "Dropping RFQ event" WARN; a participant that logs on again can ask with a QuoteStatusRequest (35=a). Fills and refused acceptances still go to the participant's session held offline, and one sent while the participant was between sessions now also reaches a requester that logs on again within 5 s.
  - **An acceptance naming a QuoteID the requester was not shown is refused with BusinessMessageReject (35=j) 380=1**, Text "Unknown QuoteID: …", BusinessRejectRefID the QuoteRespID, as api-contracts Refusals says (was an ExecutionReport reject carrying neither the QuoteRespID nor OrdType `D`). The RFQ goes on.
  - **A QuoteStatusRequest without the instrument covers every instrument** (now documented; the venue already took one).
- **Market data serves every instrument, whatever its id (T-0341).** A MarketDataRequest (35=V) for an instrument with an id of 1,000 or more was refused with `MDReqRejReason=0`, "Unknown symbol", because the symbol was looked up by scanning ids 0 to 999. Symbols are now looked up in an index, for FIX market data and for the SBE control plane.

### Settings

- **Added** `market.rfq.allow-dealer-quote-update` (boolean, default `true`): T-0303 (Feature 011 Rule Q-S-2): whether a dealer's new Quote on an RFQ replaces its live one; the requester is told the old quote was removed (QuoteStatus 6) and, when it sees quotes, shown the new one. false refuses the second quote (QuoteStatus 5). Was hard-wired false.
- **Added** `market.rfq.max-concurrent-rfqs-per-requester-instrument` (integer, default `1`): T-0301 (Feature 011 Rule RF-D-2): the most live RFQs one requester session may have open on one instrument; a QuoteRequest beyond it is refused. 0 means no limit.
- **Added** `market.rfq.quote-presentation` (enum, default `LIVE`): T-0303 (api-contracts RFQ over FIX 4.4, Presentation): when requesters are shown dealers' quotes. LIVE shows each quote (35=S) as it arrives, and it can be accepted at once; SEALED shows all live quotes together when quoting closes, and none can be accepted before. An instrument (market.instruments[*].rfq.quote-presentation, PATCH /admin/instruments/{id} rfqQuotePresentation) or its group (market.instrument-groups.groups[*].rfq-quote-presentation) overrides it.
- **Added** `market.rfq.quote-window.max-timer-seconds` (long, default `300`): T-0303 (Feature 011 Rule W-1): the latest a request's ExpireTime (126) may close quoting, in seconds from the request, and the safety bound of the requester-closed window (REQUESTER_CLOSE); a later ExpireTime is cut to it. 0 or less means 300.
- **Changed** `market.rfq.selection-timeout-seconds`: default `10` → `0`.

### Tasks

- T-0341: market data serves every instrument, whatever its id: a symbol is resolved through a symbol index in DepthCacheStore (the FIX market-data adapter scanned ids 0 to 999 only, so on a venue of 3,435 instruments every one from id 1,000 was refused "Unknown symbol"; the SBE control plane scanned every id per lookup); a 1,200-instrument venue serves SYM1150. Reviewed by the stand-in; Codex at its limit (squash of T-0341-md-symbol-lookup)
- T-0305: RFQ on the wire (RQ-5): Feature 011's six scenarios as content checks over FIX in topologies A and C, with done away re-enabled; every acceptance criterion a FIX client can observe names its system test (RfqAcceptanceSystemTest; AUTO_BEST capacity and revision; SEALED under W-2 and W-4; the W-3 cap; no selection timeout); #298 fixed: no RFQ message but an ExecutionReport is kept for, or published to, a participant that is away; an acceptance naming an unknown QuoteID is BusinessMessageReject 380=1. Reviewed by the stand-in (four rounds) and Codex (one round; at its limit for the second) (squash of T-0305-rfq-on-the-wire)
- T-0303: RFQ lifecycle as specified (RQ-3): LIVE/SEALED presentation per instrument, group and venue; dealer revision, withdrawal and pass (35=AG 658=10); ValidUntilTime and ExpireTime with the venue's cap; eager expiry; the selection timeout; the requester-closed window; AUTO_BEST at every window close; refused acceptances as ExecutionReport rejects echoing their own QuoteRespID; requester and dealer disconnects with a per-session rfq-cancel-on-disconnect (V12) and the DC-3 logon gate; only logged-on dealers invited; RFQ fills kept for participants that are away; RFQs follow the order book; QuoteStatusRequest (35=a). Also the review workflow (stand-in code-reviewer, then Codex CLI) (squash of T-0303-rfq-lifecycle)
- T-0302: RFQ messages a client can use (RQ-2): dealers invited with QuoteRequest (35=R), the requester acknowledged and shown each quote as a Quote (35=S) under the venue's QuoteID, QuoteRequestReject (35=AG) for refused requests, QuoteResponse (35=AJ) outcomes to dealers, FIX 4.4 QuoteStatus codes, TE-9 QuoteRespType handling, side checks and no execution at 0, complete fills; RfqEvent SBE schema version 8 (squash of T-0302-rfq-messages)
- T-0301: RFQ authorization (RQ-1): per-session ids and the venue's R/Q ids, RFQ roles per session, invited dealers only, requester-only responses, dealer-owned QuoteCancel, fills to their owners, the per-requester+instrument cap (squash of T-0301-rfq-authorization)
- T-0300: the RFQ wire contract (RQ-0): standard FIX 4.4 RFQ on the order-entry sessions, no extension tags for the core, two id spaces, RFQs follow the order book (api-contracts "RFQ over FIX 4.4", ADR 047; Feature 011 RF-FIX and RF-TS), reviewed by the simulator project (squash of T-0300-rfq-wire-contract)
- T-0323: the session layer's best bid and ask follow the book again: matching sends BEST_PRICES through the event journal; market orders before the first trade trade under notional limits; BEST_OPPOSITE bands, peg availability, PDI and CINB see the book (squash of T-0323-best-price-cache)
- T-0299: RFQ roadmap: where RFQ stands, the core and extensions needed to mimic most RFQ markets (RQ-0..RQ-33, tasks #300-#322), with the market survey and code audit (squash of T-0299-rfq-roadmap)

## 0.1.24 — 2026-10-29

Commit `2bfa1997`. Full system suite: Tests run: 618, Failures: 0, Errors: 0, Skipped: 8, Flakes: 2.

Install coordinates: `com.soliscode:<module>:0.1.24`; the venue's executable jar is
`com.soliscode:market-app:0.1.24:jar:boot`.

### Caller-visible changes

- **A replaced order's cancel is no longer refused as "Order already terminal" (T-0286).** After a replace that raised OrderQty, the session layer kept the original terms, so once the fills passed the original quantity it refused cancels itself while the order went on trading (the simulator's M-19). A confirmed replace now gives the session layer the new OrderQty, Price and TimeInForce and the engine's leaves. That also corrects the OrderQty, Price and TimeInForce echoed in reports, the OrdStatus on cancel rejects, and resting counts, mass cancel, cancel-on-disconnect and the kill switch for replaced orders.
- **A burst of aggressive orders from one session is answered in full (T-0273).** Every order of a burst is acknowledged and filled once, or refused with a reason when the inbound queue is full. No report is lost or sent twice. The cause was removed by ADR 045 (0.1.23); this release adds the test that holds it.
- **A settings block given in part no longer zeroes its other settings (T-0280).** A setting left out takes its default whether or not the other settings of its block are given:
  - `market.admin.transport.timeout-ms` is 5000 (was 0 when another transport setting was given, so health checks timed out at once).
  - `market.rate-limit.otr.window-seconds` is 60 (was 0 when `max-ratio` was set, and every logon failed).
  - Each `market.rate-limit.weights.*` left out is 1 (was 0, so that message type cost nothing). An explicit 0 still makes it free.
  - `market.market-data.incremental.max-delta-entries` is 32 and `relay-delta-queue-capacity` is 64 (start-up failed when only `enabled` was given).
  - `market.session.reference-price.store-type` is NONE when only `file-path` is given.
  - `market.rfq.quote-window.timer-seconds` is 15 when another quote-window setting is given (was 0).
- **Start-up no longer refuses settings left out that now have defaults:** `market.rfq.max-concurrent-rfqs` (1024), `market.matching.peg.enabled-types` (all four peg types) and `market.matching.peg.reprice-cascade-depth-limit` (8; still at most 64). Each reader uses the same default.
- **RFQ quote type (fix).** `market.rfq.quote-type.default-value` now maps to market-rfq's codes: INDICATIVE is 0, TRADEABLE is 1. Before, INDICATIVE behaved as tradeable and TRADEABLE sent an invalid code. The default is TRADEABLE, as the RFQ requirements state, which is how the venue already behaved; the published catalog said INDICATIVE. A venue that sets INDICATIVE now gets indicative quotes, which a requester cannot hit.
- **Risk limits default to off in every process.** Each `risk.*` key defaults to 0 (no limit), the same as `market.risk.*` left out; processes without a seeded provider used to report 1,000,000 to 10^13. All eight keys are in the typed admin API (three were). A limit can be set to 0 through `PUT /admin/config/{key}` to turn it off, and `DELETE /admin/config/{key}` (reset) turns it off rather than on. Negative values are refused.
- **Order-entry and drop-copy Logons are locked out after repeated failures.** After `market.sessions.max-auth-failures` (default 5) failed Logons within `auth-failure-window-seconds` (default 60), a SenderCompID's Logons are refused for `auth-lockout-seconds` (default 300), even with the right password. A successful Logon clears the count. The refusal is Artio's Logout with no Text. These settings were bound but not enforced. Failures only happen for sessions with a registered password.
- **The trading schedule's default timezone is America/New_York**, the zone the default equity schedule's 09:30–16:30 times are written in. A venue that left `market.trading-schedule.timezone` out traded those times in UTC; set it to `UTC` to keep that.
- **`market.admin.rest.roles` left out is the empty list everywhere.** The unused legacy constructors that granted `VENUE_OPERATOR` are removed (`AdminApiKeyFilter(String)`, the six-argument `AdminProperties.AdminRest`).
- Javadoc and catalog descriptions corrected: `relay-channel.aeron.driver-timeout-ms` (0 uses `market.artio.driver-timeout-seconds`), `market.eod.trigger` (also `ADMIN_CUT`), `market.md-fix.dialects` (SenderCompID to format id).
- **A venue's order-entry engine no longer starts on streams another engine's publications still use (T-0295).** Before, an engine that logs messages could stop for good if it was started on a media driver soon after another engine on the same Aeron streams closed or crashed: it joined that engine's unread messages, no session logged on, and the venue could not be stopped. Now such an engine waits until its streams are free, up to 30 s. If they aren't, start-up fails with an error that lists the publications (`Artio engine '<name>' cannot start: …`). This also catches two such engines configured on the same streams on one driver. Engines that log nothing (market data, the SBE control plane) are unchanged, and so is a venue with its own embedded media driver (the default).
- **A price or quantity the venue cannot hold exactly is rejected, never truncated (T-0288).** The venue holds prices to 9 decimals (T-0290, below) and quantities as whole numbers. Orders that used to be accepted after silent truncation are now refused with the reason in Text (58):
  - **Prices** (`Price`, `StopPx`, `PegPriceLimit`, and RFQ `BidPx`/`OfferPx`) with more decimals: `Price 99.5156250001 has more decimals than the venue's 9`, `OrdRejReason=0`. Before, extra decimals were dropped, so `100.010001` landed on a 0.01 tick and was accepted. Trailing zeros are fine (`99.50000`).
  - **Fractional quantities** (`OrderQty`, `MinQty`, `MaxFloor`, and on RFQ messages `BidSize`/`OfferSize`): `OrderQty 100.5 is not a whole number`. Before, `100.5` became 100.
  - **A peg offset that is not whole ticks** is rejected (`Peg offset must be a whole number of ticks`), as Feature 025 specified. It used to be rounded.
  - **A value too large to hold** is rejected with `OrdRejReason=3` and `… is too large for the venue to hold`. It used to be either "Internal error" or a value that had silently wrapped around.
  - **RFQ quote prices** are now checked like order prices: sign, the instrument's tick, and its minimum and maximum price. Before, they weren't checked at all. A `Quote` refused for its prices or sizes gets a `QuoteStatusReport` with `QuoteStatus=5 (Rejected)` and the reason in Text. A refused `QuoteResponse` gets an `ExecutionReport` reject, as it would as an order.
- **Notional limits count each instrument on its price basis and contract multiplier, and market orders now count against them (T-0289).**
  - **New per-instrument settings:** `price-basis` (`PER_UNIT`, the default, or `PERCENT_OF_PAR`) and `contract-multiplier` (1 or more, default 1). They can be set on `market.instruments[*]`, on `market.instrument-groups.groups[*]` as a group default, or at runtime with `PATCH /admin/instruments/{id}` (`priceBasis`, `contractMultiplier`). The instrument's own value wins, then its group's. Under `PERCENT_OF_PAR` the quantity is face value and the price is a percent of par: $1,000,000 face at 99.5 counts as $995,000. It used to count as $99,500,000, so bond orders hit limits 100× too early.
  - **Units stated:** every notional limit (`market.risk.max-order-notional`, `max-open-exposure`, `max-firm-open-exposure`, `max-daily-notional`, and their `risk.*` keys) is in currency × 10,000, whatever the price scale: $10,000,000 is 100000000000. Existing limits on per-unit instruments keep their meaning.
  - **Market orders count against the limits.** They are counted at their reference price, the highest they can fill at:
    - a buy at the market-order collar's upper bound when the collar is on, otherwise the best ask, otherwise the last trade;
    - a sell at the best bid, otherwise the last trade.

    Before, a market order counted as 0 and passed every notional limit.
  - **A market order with no reference price** (an empty book and no last trade or seeded previous close, as before the first trade of the day) is refused while a notional limit applies, with `No reference price for the market order's notional` and `OrdRejReason=3`. That includes MOO and MOC orders. The new setting `market.pre-trade.market-order-notional.no-reference` changes this: `REJECT` is the default, `MAX_PRICE` counts the order at the instrument's max price, and `ALLOW` counts it as 0. A venue with notional limits that takes auction orders before its first trade should configure the reference-price store (the previous close) or choose `MAX_PRICE`.
  - **A notional too large to hold is refused** (fails closed), instead of wrapping negative and passing the limit. Running totals saturate instead of wrapping.
- **An engine that waits too long says so.** A FIX engine thread that waits more than 2 s for an archive recording, or for its framer to close, is logged once at ERROR as `ARTIO ENGINE WAITING`, with its stack and the media driver's counters.
- **Prices are held to 9 decimals, venue-wide (T-0290, ADR 046).** Every binary tick down to 1/512 is exact, so Treasury prices such as 99-16½ (`99.515625`) and 1/256 ticks (`0.00390625`) trade as sent. Upgrade every venue process, the event feed and every SBE client together, and start the stores empty (below).
  - **Instrument settings are decimals under new names.** `tick-size`, `min-price` and `max-price` (integers × 10,000) are retired; set `tick` (required), `lowest-price` and `highest-price` as decimal strings, e.g. `tick: "0.01"`, `highest-price: "1000"`. Start-up refuses the old keys and names the decimal to set (`tick-size: 100` → `tick: "0.01"`). This applies to `market.instruments[*]` and to `-Dmarket.instruments[N].…` overrides.
  - **`market.matching.peg.default-tick-size` is retired;** pegs use the instrument's tick. Start-up refuses a value other than 0.
  - **FIX prints prices at full precision without trailing zeros**: Price, LastPx, AvgPx, StopPx, MDEntryPx, the TradeCaptureReport and RFQ prices. `100` is `100`, not `100.0000`.
  - **AvgPx is rounded half up** at 9 decimals (it was truncated at 4), from a sum that no longer overflows on large orders.
  - **The midpoint auction's tie-break reference is rounded to the instrument's tick** (to the nearest, ties to the lower), so every price the venue derives is on the tick.
  - **SBE market data is schema version 2:** each price is a `Price` composite (an int64 mantissa with a constant exponent of −9). Regenerate SBE clients from `md-sbe-v1.xml`.
  - **The internal transport schema is version 7** and the admin broadcast frame version 2; a process at the old versions cannot talk to one at the new.
  - **Data written at the old scale is refused, not misread.** The command, event and book-change logs, the order-context log and the archives each carry a `price-scale` marker; a store with data and no marker stops start-up with a message telling you to start it empty. Venue snapshots are now version 3 (versions 1 and 2 are refused), and an event-feed checkpoint without `@price-scale=9` cold-starts the feed.
  - **The reference-price store is migrated:** the file store is rewritten at the new scale on first start, and the JDBC store by the Flyway migration V8.
  - **Admin REST instrument JSON uses decimal strings:** `tick`, `lowestPrice` and `highestPrice` (e.g. `"tick": "0.01"`) on GET, POST and PATCH. `tickSize`, `minPrice` and `maxPrice` are refused with 400.
  - **Event-feed Kafka rows are version 2** and carry prices as decimal strings: the instruments' `tick`, `lowestPrice` and `highestPrice`, the book's `bidNPx`/`askNPx`, trade stats' `vwap` and `lastPx`, `referencePrice`, and the `trades` records' `px`.
  - **Audit trade records and EOD correction files carry decimal prices;** the audit JDBC `fill_price` column is `DECIMAL(19,9)`.
- **A venue with a JDBC config source starts (T-0296).** It never started before:
  - **Start-up:** Spring refused the JDBC configuration (event listeners with several parameters), so no venue with `market.config.source=JDBC` started, on any database.
  - **The start-up readers work:** firms and sessions are loaded from `market_firms` and `market_sessions`; they were read from a `firm_name` column and a `market_participants` table that don't exist. The RFQ dealer allowlist table `rfq_dealer_allowlist` is now created; operators fill it.
  - **PostgreSQL:** start-up failed with Flyway's "Unsupported Database"; Flyway's PostgreSQL module is now included.
  - **An empty database:** migration V6 failed because V1 had already created `market_sessions`. V6 now replaces V1's unused session tables.
  - **The JDBC writers' SQL runs on PostgreSQL and H2:** config, firms, accounts, sessions, instrument groups, reference prices, and the audit trade records and watermark. Their upserts used SQL that ran on only one of the two.
  - **Reference prices are written:** every write used to fail on a foreign key to the empty `market_instruments` table, and on two mistyped columns.
  - **The audit tables and `rfq_dealer_allowlist` are created** by migration V9; no migration created them before.
  - **The audit consumer keeps every trade:** it wrote each record with shard 0 and sequence 0, so all but the first were dropped as duplicates. Records are now keyed by their shard and event-log position, so a replay writes each once.
  - **A database that stopped at V5** (V6 failed on it) migrates on the next start. On PostgreSQL the failed V6 left nothing behind. On H2, run `flyway repair` first to clear the failed V6 entry.
- **Instruments can carry reference data, and clients can discover instruments and their ticks (T-0294, Feature 041).**
  - **New per-instrument settings:** `market.instruments[*].reference` with `security-type` (FIX 167, e.g. `TNOTE`), `security-id` and `security-id-source` (`CUSIP`, `SEDOL`, `ISIN`, `RIC`, `EXCHANGE_SYMBOL`), `coupon-rate` (a percent, as a decimal string), `maturity-date` and `issue-date` (`YYYY-MM-DD`) and `currency`. Start-up refuses a CUSIP or ISIN with a wrong check digit, a security id given to two instruments, and other malformed values, naming the field. Admin REST takes and shows the same as `reference` on `/admin/instruments` (`null` on PATCH clears it).
  - **Orders, cancels, replaces, mass cancels, RFQ requests and market-data requests may name the instrument by SecurityID (48) and SecurityIDSource (22)**, instead of or as well as Symbol. An unknown or mismatched pair is rejected with the reason.
  - **Outbound messages carry the Instrument component's reference fields** (48, 22, 167, 541, 225, 223) for instruments that have them: ExecutionReport, TradeCaptureReport, SecurityStatus and FIX market data. Instruments without reference data are unchanged on the wire.
  - **SecurityListRequest (35=x) and SecurityDefinitionRequest (35=c) are answered** on the order-entry and market-data ports. The answers are a SecurityList (35=y) and a SecurityDefinition (35=d), with each instrument's MinPriceIncrement (969, its tick), RoundLot and reference data. They are gated by the catalog values `SECURITY_LIST_REQUEST` (new) and `SECURITY_DEFINITION_REQUEST`, which are now implemented; the full feature profile enables both.
  - **With the JDBC config source, instrument edits survive a restart.**
    - Every instrument create and update is stored in `market_instruments` (migration V10).
    - At start-up, the stored configuration replaces the settings' for each instrument: tick, limits, trading mode, price band, group, overrides and reference data. Halted and suspended are not restored.
    - An empty table is first filled from the settings.
    - An instrument stored but missing from the settings is loaded with a warning; it cannot trade, because matching and market data are configured from the settings.
- **Sessions that open the evening before, without auctions: the U.S. Treasury week (T-0291, Feature 016 Rule PH-16).**
  - **New settings**, on `market.trading-schedule` for the venue and on `market.instruments[*].schedule` for one instrument:
    - `opens-previous-day` (default `false`): the open is on the calendar day before the trading date.
    - `auctions` (`ALL`, the default, or `NONE`): `NONE` has no calls and no pre-close. The instrument goes `CLOSED` → `CONTINUOUS` at the open and back to `CLOSED` at `post-close-end-time`.
    - `break-state` (`PRE_OPEN`, the default, or `CLOSED`): the state between the close and the next open.
    - A Treasury venue sets `open-time: "18:30"`, `post-close-end-time: "17:30"`, `opens-previous-day: true` and `auctions: NONE`. Monday's session then opens on Sunday at 18:30, and nothing opens on Friday evening. Example in `docs/tech-design/reference/instrument-configuration.md`.
  - **The trading date** is used for drop copy's `TradeDate (75)`, for the settlement rows, for the end of day's business date, and for good-till-date expiry. A trade at 19:00 on Sunday is dated Monday. `ExpireDate=D` expires when D's session ends, e.g. 17:30 on D for a Treasury. Same-day sessions behave as before.
  - **Schedules are checked at start-up.** Start-up fails when a schedule's times are out of session order, naming `market.instruments[<symbol>].schedule.<key>`. That covers an evening open without `opens-previous-day`, and a previous-day session of 24 hours or more.
- **`SecurityTradingStatus (326)` corrected (T-0291).** A closed instrument now reports 18 (Not available for trading), not 2 (Trading halt). A pre-open instrument reports 21 (Pre-open), not 20 (Unknown or invalid). This applies on order entry and FIX market data. A client that read 2 as "closed" must read 18; halted and suspended are still 2. These are the values Feature 016 always specified.

### Settings

- **Added** `market.pre-trade.market-order-notional.no-reference` (enum, default `REJECT`): What a market order counts at against the notional limits when it has no reference price: no collar bound or best opposite price, and no last trade or seeded previous close (T-0289). REJECT refuses it while a notional limit applies, as real venues do until a price exists; MAX_PRICE counts it at the instrument's max-price, the most it can fill at, and refuses it when the instrument has none; ALLOW counts it as 0, so it passes the notional limits.
- **Added** `market.trading-schedule.auctions` (enum, default `ALL`): T-0291: the default of an instrument schedule's `auctions` (`ALL` when left out)
- **Added** `market.trading-schedule.break-state` (enum, default `PRE_OPEN`): T-0291: the default of an instrument schedule's `break-state` (`PRE_OPEN` when left out)
- **Added** `market.trading-schedule.opens-previous-day` (boolean, default `false`): T-0291: the default of an instrument schedule's `opens-previous-day` (false when left out)
- **Changed** `market.instruments`: default `[{id: 1, symbol: AAPL, tick-size: 1, min-price: 1, max-price: 1000000, min-qty: 1, max-qty: 1000000, lot-size: 1, shard: 0}]` → `[{id: 1, symbol: AAPL, tick: 0.0001, lowest-price: 0.0001, highest-price: 100, min-qty: 1, max-qty: 1000000, lot-size: 1, shard: 0}]`.
- **Changed** `market.market-data.incremental.max-delta-entries`: default none → `32`.
- **Changed** `market.market-data.incremental.relay-delta-queue-capacity`: default none → `64`.
- **Changed** `market.matching.peg.default-tick-size`: default `1` → none.
- **Changed** `market.matching.peg.enabled-types`: default none → `[BID_PEG, ASK_PEG, MID_PEG, MARKET_PEG]`.
- **Changed** `market.matching.peg.reprice-cascade-depth-limit`: default none → `8`.
- **Changed** `market.rate-limit.otr.window-seconds`: default none → `60`.
- **Changed** `market.rfq.max-concurrent-rfqs`: default `0` → `1024`.
- **Changed** `market.rfq.quote-type.default-value`: default `INDICATIVE` → `TRADEABLE`.
- **Changed** `market.sessions.auth-failure-window-seconds`: default `0` → `60`.
- **Changed** `market.sessions.auth-lockout-seconds`: default `0` → `300`.
- **Changed** `market.trading-schedule.timezone`: default `UTC` → `America/New_York`.

### Tasks

- T-0291: the Treasury week: a session that opens the evening before its trading date, without auctions, with a configurable break state; the trading date for TradeDate, GTD and settlement; 326 CLOSED=18, PRE_OPEN=21 (squash of T-0291-treasury-week)
- T-0294: instrument reference data and discovery (Feature 041): CUSIP/ISIN, coupon, maturity; SecurityID on order entry and market data; SecurityList and SecurityDefinition with MinPriceIncrement; JDBC instrument store (squash of T-0294-bond-reference-data)
- T-0296: a venue on the JDBC config source starts, on an empty database and on PostgreSQL; JDBC writers and readers portable; audit keeps every trade (squash of T-0296-migrations-from-empty)
- T-0290: prices held to 9 decimals venue-wide (ADR 046); binary ticks to 1/512 exact, old data refused, settings in decimals (squash of T-0290-price-scale)
- T-0289: notional by instrument (price basis, contract multiplier), overflow-safe and failing closed; market orders counted (squash of T-0289-instrument-notional)
- T-0288: a price or quantity the venue cannot hold exactly is rejected with the reason, never truncated; RFQ prices checked like order prices (squash of T-0288-reject-inexact-prices)
- T-0295: a Topology C engine no longer wedges on its predecessor's publication; long engine waits are reported; a stalled test fork is stopped (squash of T-0295-artio-engine-wedge)
- T-0280: setting defaults that misbehave are fixed: partial blocks, RFQ quote type, risk limits, auth lockout, schedule zone (squash of T-0280-setting-defaults)
- T-0273: a burst of aggressive orders from one session is answered in full (squash of T-0273-burst-orders-verified)
- T-0286: a confirmed replace gives the session layer's order context the replacement's terms and the engine's leaves (squash of T-0286-replace-updates-order-context)
- T-0284: streamline the Claude Code setup: correct CLAUDE.md, retire the build-from-scratch agents and commands, real skills; releases only on /release (squash of T-0284-claude-setup-streamline)

## 0.1.23 — 2026-10-24

Commit `67f38bf9`. Full system suite: Tests run: 597, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.23`; the venue's executable jar is
`com.soliscode:market-app:0.1.23:jar:boot`.

### Caller-visible changes

- **Execution reports are never lost or repeated between matching and the session layer (T-0278, ADR 045; Topologies A, B and C).** See `docs/system-design/system/decisions/045-outbound-event-journal.md`.
  - Matching writes its events to a journal: the event log where persistence is on (Topologies B and C), or an in-memory ring in Topology A. The session layer reads it from its own position.
    - A burst no longer leaves orders unanswered or answered twice, which was the cause of T-0273's orders left open.
    - A busy session layer delays reports; it does not slow matching.
  - `ROLE_DRIVEN` deployments are unchanged until T-0283.
- **A restart reports what the previous run had not.** In Topologies B and C, the session layer keeps two positions in the journal, in a new file `<event-log-path>-session-position`:
  - At start-up it rebuilds its orders' fill state, then reports every event the previous run made but did not report, for example the fills made while it was down. Each goes to its participant's live session, or to the participant's held offline session to fetch by resend.
  - Before, those fills were applied to the orders but never reported.
  - The first start with 0.1.23 begins at the journal's current end, so nothing already reported is reported again. The old file `<event-log-path>-session-watermark` is read once and then no longer used.
- **`ExecID`s derive from the journal** in Topologies B and C. An event has the same `ExecID` in every run, so a report repeated after a machine failure carries the `ExecID` it had.
- **GTC and GTD orders survive the end of day after a restart (fix).**
  - Before, an order the venue recovered from its command log (Topologies B and C) or received from another process came back as a Day order. The end of day's Day-order cancel then cancelled recovered GTC and GTD orders too.
  - The command now carries its time in force: the SBE `MatchingCommand` is schema version 6, with `timeInForce` at offset 66. Command-log entries written before 0.1.23 still decode as DAY, so orders recovered from an older log behave as before until they are entered again.
- **Sends to clients are not dropped.**
  - A report the session layer's path to the engine refuses for a moment is sent again, for up to 10 s, instead of being logged and dropped.
  - A report to a session that has just disconnected goes to its held offline session, to fetch by resend.
- **A client too slow to read its reports is disconnected alone.** The order-entry engine disconnects a client that leaves more than `market.artio.engine.slow-consumer.max-buffer-bytes` (default 4 MiB, about 10,000 reports) unread, or stays behind for `market.artio.engine.slow-consumer.timeout` (default 30 s). Every report was numbered and kept, so the client gets them all by resend at its next logon.
- **New settings and metrics.**
  - Settings:
    - `market.transport.event-journal-capacity` (default 65,536): Topology A's in-memory journal. Matching waits only when the session layer is this many events behind.
    - `market.session.journal.lag-alert` (default `5s`).
    - `market.artio.engine.slow-consumer.max-buffer-bytes` and `.timeout`.
  - Metrics: `session.journal.lag.events` and `session.journal.lag.millis`.
  - A WARN log line `Slow client disconnected by the engine: …`.

### Settings

- **Added** `market.artio.engine.slow-consumer.max-buffer-bytes` (integer, default `4194304`): ADR 045: the bytes of messages an order-entry client may leave unread before the engine disconnects it, alone (about 10,000 execution reports at the default). Everything the engine accepted is numbered and kept, so the client receives it by resend at its next logon.
- **Added** `market.artio.engine.slow-consumer.timeout` (duration (e.g. 500ms, 30s, 10m, or ISO-8601 PT30S), default `30s`): ADR 045: how long an order-entry client may stay behind on its connection before the engine disconnects it, alone; it then recovers by resend at its next logon.
- **Added** `market.session.journal.lag-alert` (duration (e.g. 500ms, 30s, 10m, or ISO-8601 PT30S), default `5s`): ADR 045: past how long behind matching's event journal the session layer's outbound-event poller logs a warning (the lag is also the session.journal.lag.millis gauge).
- **Added** `market.transport.event-journal-capacity` (integer, default `65536`): ADR 045: the number of event slots of the in-memory event journal, through which matching's events reach the session layer in a process without an event log (Topology A); a power of two. Matching waits only when the session layer is this many events behind.

### Tasks

- T-0278: matching's events reach the session layer through the event journal (ADR 045) (squash of T-0278-outbound-exchange-model)

## 0.1.22 — 2026-10-23

Commit `3e43fd98`. Full system suite: Tests run: 595, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.22`; the venue's executable jar is
`com.soliscode:market-app:0.1.22:jar:boot`.

### Caller-visible changes

- **Every venue setting is published with each release (T-0277, the simulator's M-17).** See `docs/tech-design/reference/settings.md` and `docs/tech-design/reference/build-and-test.md`, "The settings catalog".
  - **New file `market-settings.json`:** in the venue's jar at `META-INF/market-settings.json`, and installed as its own artifact, `com.soliscode:market-app:0.1.N:json:settings` (`~/.m2/repository/com/soliscode/market-app/0.1.N/market-app-0.1.N-settings.json`).
  - **For each `market.*` setting the venue reads** (389 in this release), it gives:
    - `key`, as written in a settings file;
    - `type`, with `allowedValues` for an enum and the form of a duration;
    - `default`: what the venue uses when a settings file leaves the setting out, or `null` for none;
    - `description`;
    - `appliesTo`: the topology, profile or role that reads it, and the switch it needs;
    - `runtimeChangeable`;
    - `deprecated`, where it is.
  - **Settings that have no effect are marked.** The catalog's `appliesTo` says "bound, but no component reads it" for the settings that today have no effect: for example `market.trading-schedule`'s phase times, most of `market.sessions.*`, and `market.sequencer.*`. Setting them changes nothing; #279 retires or implements them.
  - **Defaults that misbehave are described as they are.** For example, giving one setting of a nested block zeroes or nulls its other settings. #280 fixes them.
  - **A new "Settings" section in each release's notes,** starting with this one, lists the settings added, removed, renamed, or whose default changed since the previous release.
  - No setting, default or behaviour of the venue changed.

### Settings

The first release with a published settings catalog: 389 settings, in `market-settings.json` (`META-INF/` in the venue's jar, and `com.soliscode:market-app:<version>:json:settings`). See docs/tech-design/reference/settings.md.

### Tasks

- T-0277: publish every venue setting, with its type, default and description, in each release (squash of T-0277-published-settings-catalog)

## 0.1.21 — 2026-10-23

Commit `889f2ffa`. Full system suite: Tests run: 595, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.21`; the venue's executable jar is
`com.soliscode:market-app:0.1.21:jar:boot`.

### Caller-visible changes

- **A cancel of a refused request's `ClOrdID` is answered from the order, not as unknown order (T-0274, the simulator's M-15).** See `docs/system-design/system/api-contracts.md`, "A refused request's `ClOrdID` still names the order", and ADR 044.
  - **Before:** when the matching engine refused a cancel/replace, most often because the order had just filled (`Order already terminal`), the request's `ClOrdID` was forgotten at once. A cancel of that `ClOrdID`, sent before the refusal arrived, was answered unknown order (`CxlRejReason=1`, `Unknown OrigClOrdID: <id>`) within the retention windows.
  - **Now:** the `ClOrdID` of the order's latest refused request still names the order, for as long as the order's own `ClOrdID` is kept (`market.session.closed-orders.clordid-retention`). A cancel of it is answered too late (`CxlRejReason=0`, with the order) if the order has closed, and accepted if the order is still working.
  - **Reuse:** a new order or a cancel/replace that reuses a refused request's `ClOrdID` is refused as a duplicate (`CxlRejReason=6` / a duplicate-`ClOrdID` reject). Before, that `ClOrdID` could be used again at once.
  - **Within the windows, unknown order is now answered only when the `OrigClOrdID` is not one the order answers to:**
    - a `ClOrdID` the order was renamed from by an accepted replace or cancel;
    - an earlier refused request's `ClOrdID`, after a later request of the same order was refused too;
    - after a restart, any `ClOrdID` except an open order's current one.
  - A request rejected by the session layer itself was never forwarded, and its `ClOrdID` is not kept, as before.

### Tasks

- T-0274: a cancel of a refused request's ClOrdID is answered from the order, not as unknown order (squash of T-0274-unknown-order-within-retention)

## 0.1.20 — 2026-10-23

Commit `e14aed0a`. Full system suite: Tests run: 595, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.20`; the venue's executable jar is
`com.soliscode:market-app:0.1.20:jar:boot`.

### Caller-visible changes

- **Order-entry sequence numbers are kept across logons, and reports made while a participant is logged off reach it (T-0237, the exchange model).** See `docs/tech-design/reference/standalone-venue.md`, "Sequence numbers across logons", and Feature 014 Rule 1.
  - **Kept across logons.** An order-entry session keeps its numbers across logons within a trading day. Before, every logon started the session again, whatever the client sent.
  - **Missed reports.** A report made while the participant was logged off is kept for it: a fill of a resting order, an expiry (at recovery, at the close, at the order's time), a Day-order or kill-switch cancel, a bust, a refused cancel's `OrderCancelReject`. A client that logs on continuing its numbers sees the gap, and its `ResendRequest` fetches the reports, marked `PossDupFlag=Y`, with their original `ExecID`s, once.
  - **Starting afresh, unchanged.** A Logon with `ResetSeqNumFlag=Y`, or at `MsgSeqNum=1`, starts afresh, as before, and receives nothing it missed. A client that logs on that way every time sees no change.
  - **Each end of day** (the `EOD_CUT` marker) every session's numbers start again at 1. A logged-on client is sent a Logon with `ResetSeqNumFlag=Y`, and must answer it as FIX requires. A logged-off one logs on at 1 and is resent what was made for it since. Reports from before the end of day that it had not fetched are no longer offered.
  - **New key `market.persistence.session-path`:** where the order-entry session state (the engine's state and its message archive) is kept across restarts. A directory of the process's own: two venues cannot share one. Without it, the state is kept in the working files for the process's life, and a restart starts every session afresh. It is not removed when the venue stops, and the archive is pruned to about a day at each end of day.
  - **F-009 AC-P-20b is met:** the `Expired` report of a good-till-date order expired at recovery reaches its owner when it logs on after the restart.

### Tasks

- T-0237: reports made while a participant is logged off reach it by resend (squash of T-0237-offline-execution-reports)

## 0.1.19 — 2026-10-22

Commit `3918cd5b`. Full system suite: Tests run: 592, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.19`; the venue's executable jar is
`com.soliscode:market-app:0.1.19:jar:boot`.

### Caller-visible changes

- **Administrative cut: end of day for a market that never closes (T-0248, Feature 029 Rule EOD-1a).** `market.eod.trigger: ADMIN_CUT` with `market.eod.admin-cut-time: "HH:mm"` runs the end of day at that time on each trading day of the venue's calendar, in the venue's time zone (`market.trading-schedule.timezone`), while the instruments keep trading.
  - The run cancels Day orders, settles the day and resets the daily volume counters.
  - What trades after the cut belongs to the next trading day.
  - A cut missed while the venue was down is run at start-up, once per business date.
  - A venue with no end of day on record starts from the last cut that passed.
  - **New keys:** `market.eod.admin-cut-time` (required with `ADMIN_CUT`; a missing value or one not in `HH:mm` form stops the venue at start-up, naming the key) and `market.eod.admin-cut-check-interval-ms` (default `60000`: the cut runs within that of its time). `market.eod.trigger` takes `ADMIN_CUT` besides `SCHEDULE` and `MANUAL`.
  - **Retired:** `market.eod.trigger-mode` and `market.eod.reset-time`, which were never read. Setting either now stops the venue at start-up, naming it. Each end-of-day run resets the daily volume counters.
- **The end of a business day is marked in the logs (T-0247, Feature 029 Rule EOD-2).** Each end-of-day run sends `CANCEL_ALL_DAY`, then an `EOD_CUT` command (business date `yyyymmdd` in `price`), through the normal command path.
  - **Command log:** the `EOD_CUT` is written there like any command.
  - **Event log and event streams:** the matching layer emits one event of the new type `EventType.EOD_CUT` (7): `fillPrice` is the business date, `eventSeqNo` the command's sequence number, `orderId` 0. A matching-cluster shard emits one each. Readers of the event log or the SBE event stream see the new type; readers of order events skip it.
  - **Settlement:** a date ends exactly at its marker, while trading continues. Before, it ended wherever the run happened to read. The run waits up to 30 s for the marker; if it does not come, the run fails and can be started again.
  - **Removed (internal API):** `SequencerInjectionPort`, `InjectionResult` and `EodController.runAdminCut`/`recoverOnStartup`. `EodController.settle(date)` replaces `runAdminCut`.
- **Soak tests (T-0272).** Long-running tests are now their own category, `market-soak-tests`. They run a release's jar by version, weekly and before a public release. `scripts/release/release.sh --public` marks a release public once a full-length soak of it has passed. Nothing changes for callers of the venue.

### Tasks

- T-0248: the administrative cut, the venue's own end-of-day timer (squash of T-0248-eod-admin-cut)
- T-0247: the EOD_CUT marker through the command path (squash of T-0247-eod-cut-marker)
- T-0272: soak tests as a fourth test category (squash of T-0272-soak-test-category)

## 0.1.18 — 2026-10-22

Commit `802d9c6c`. Full system suite: Tests run: 591, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.18`; the venue's executable jar is
`com.soliscode:market-app:0.1.18:jar:boot`.

### Caller-visible changes

- **Port 0 (T-0270).** `market.order-entry.port`, `market.market-data.port`, `market.drop-copy.port` and `server.port` may each be given as `0`. The venue binds a free port and reports the ports it bound.
  - **Readiness file and `VENUE_READY` line:** they give the ports actually bound, not the configured values.
    - New lines: `drop-copy-port` (where drop copy is enabled) and `http-port` (where the venue has an HTTP server).
    - Read the file by key: lines may be added.
  - **Changed:** an explicit `market.order-entry.port: 0` or `market.drop-copy.port: 0` no longer means the default (9876, 9879). The default applies only when the key is absent.
  - **Refused at start-up, naming the key:** `market.order-entry.port=0` on a cold-spare session process (Topology D), and `market.market-data.port=0` on a market-data process of a scaled-out layer (`market.market-data.slots.process`). Both bind only after the process is ready, so they could not report the port.
  - See `docs/tech-design/reference/standalone-venue.md`, "Ports".

### Tasks

- T-0270: port 0 for the venue's port keys; the readiness file reports the ports bound
- T-0223: @Override on MdArtioFixWriter.slotPool and offer

## 0.1.17 — 2026-10-22

Commit `843b6fc8`. Full system suite: Tests run: 590, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.17`; the venue's executable jar is
`com.soliscode:market-app:0.1.17:jar:boot`.

### Caller-visible changes

- **Memory bounded for continuous running (ADR 044, T-0271).** The venue's live heap levels off under a steady order flow instead of growing with every order since start. At about 1,000 orders a second, a 25-minute `HeapSoakIT` run levelled off at about 370 MB of live heap after 10 minutes, where it had grown about 34 MB a minute before. The 6.5-hour run follows this release, under T-0271.
- **Closed orders and ClOrdIDs are kept for a retention.** A closed order's context is kept for 60 s, and its `ClOrdID` for 10 minutes.
  - New keys: `market.session.closed-orders.context-retention` (default `60s`), `context-max` (`200000`), `clordid-retention` (`10m`) and `clordid-max` (`1000000`).
  - Within the windows, a new order reusing a closed order's `ClOrdID` is refused as a duplicate, as before, and a cancel or replace of it is answered too late (`CxlRejReason=0`).
  - **New:** after both windows, the `ClOrdID` may be reused, and a cancel or replace of it is answered unknown order (`CxlRejReason=1`).
  - **New:** a bust or correction more than the context window after its order closed is not sent to the participant as an execution report. It still reaches settlement, the drop copy and positions.
  - After a restart, only open orders' `ClOrdID`s are known.
- **Bust window.** Busts and corrections apply to the last `market.matching.order-state-pool-size` fills of each shard (default 10,000). When the window is full, the oldest fill leaves it: a bust of it is refused, as for an unknown fill. Before, new fills were not bustable once the pool was used up.
  - `FillEntryPool exhausted; fill N will not be bustable` is no longer logged for every fill. A single WARN, `Bust window full…`, is logged the first time, then a count every million fills.
- **Settlement.** Fills, busts and corrections carry their order's instrument, account and side, so settlement no longer needs the order's context; results are unchanged.
  - The SBE `MatchingEvent` is now schema version 5, block length 152, with new fields `instrumentId` (15), `accountId` (16) and `side` (17).
  - Event-log entries end with the same three fields. Entries written before are still read.
  - Without persistence, settlement records are freed once no end-of-day run reads them again. A venue that never runs end of day still keeps them (64 bytes a fill).
- **Venue snapshot format version 2.** The bust index's fills carry their instrument and accounts. Version 1 snapshots are still read.
- **Other bounds:**
  - RFQ QuoteReqID mappings keep the last 100,000 RFQs.
  - `QuoteWindowStrategy` gains a default method, `onRfqClosed(long)`.
  - After a session takeover (ADR 043), orders the replaced process sent that were never resent are forgotten after 10 minutes, with a WARN naming how many.
- **Not yet bounded:**
  - the admin broadcast history, which grows with admin changes;
  - the durable logs on disk (command, event and order-context logs, and the Artio archives).

### Tasks

- T-0271: bounded memory for continuous running (ADR 044)

## 0.1.16 — 2026-10-21

Commit `265dedc2`. Full system suite: Tests run: 590, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.16`; the venue's executable jar is
`com.soliscode:market-app:0.1.16:jar:boot`.

### Caller-visible changes

- **Order-entry FIX sessions survive the session host's loss (Topology D, ADR 043, T-0269).** The cold spare follows the active session process's journal. After a bind, participants log on to it **without** `ResetSeqNumFlag`: their sequence numbers continue, a resend request returns the original messages the spare holds (`PossDupFlag=Y`), and reports in the replication lag at the crash are sent again with `PossResend=Y` and their original `ExecID`. Clients drop repeats by `ExecID`.
- **ExecIDs (Topology D, the matching cluster).** A report of a matching event takes an `ExecID` derived from the event (`2^62` and above, the same in every session process). Reports the session layer makes itself (refusals, order status) are numbered from `epoch × 2^20`. ExecIDs are no longer small consecutive integers.
- **Sequence numbers kept across logons (Topology D).** Both session processes keep each order-entry session's numbers across logons. A Logon with `ResetSeqNumFlag=Y`, or one starting at `MsgSeqNum` 1, still starts the session afresh. A Logon at any other number continues from where the session was.
- **Orders stay on the book across a session failover**: cancel-on-disconnect does not run on a host failover.
- **New configuration keys** `market.session.replication.*` (`enabled`, `archive-dir`, `archive-control-endpoint`, `peer-archive-control-endpoint`, `replay-endpoint`, `archive-id`, `journal-stream-id`, `replay-stream-id`, `local-control-stream-id`, `outbound-margin`, `sequence-interval-ms`). The orchestrator sets them for both session roles of a cluster manifest that has a cold spare. Each session process has an Aeron Archive (under `<transport-root>/session-archive/`) and uses UDP ports from `aeronBasePort + 3000`.
- **New metrics**: `session.replication.lag.bytes`, `session.replication.lag.ms`, `session.replication.connected`, `session.replication.records`. The spare also logs a `Session replication:` status line every 5 s.
- **Cluster protocol**: a new ingress request kind, `FENCE` (7). The events of a command's order carry the command's ClOrdID on the output stream.

### Tasks

- T-0269: order-entry FIX sessions survive the session host's loss (ADR 043)

## 0.1.15 — 2026-10-20

Commit `43c9a6bc`. Full system suite: Tests run: 589, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.15`; the venue's executable jar is
`com.soliscode:market-app:0.1.15:jar:boot`.

### Caller-visible changes

- **T-0266 / ADR 042: in orchestrated deployments on the matching cluster, market data now flows, through a scaled-out market-data layer.** Before, no matching event reached the market-data processes of Topologies C, D and E.
  - **Manifest.** A new section, `marketData`: `actives` (the slots), `spares`, `processBasePort` (default 9900), `slotBasePort` (default 9800) and `sbe` (default false). It runs on hosts with the new `MARKET_DATA` role, needs `matching-member`s, and replaces `market-data-primary` and `market-data-standby`; the validator refuses the two together. Process `n` is supervised as `market-data-<n>` and listens on `processBasePort + n`, its port open only while it holds a slot.
  - **Clients reach a slot through the operator's L4 balancer** on `slotBasePort + s`, forwarded to the process that holds slot `s`; the venue ships no balancer.
  - **Reference data.** A new optional `market-data-slot` on a market-data session (`market.firms[].sessions[]`, `market.sessions.list[]`). In the layer, a process refuses a Logon from a participant of another slot, or with none.
  - **FIX market-data sessions survive a failover.** A participant that logs on again without `ResetSeqNumFlag` continues its session on the slot's new holder, its outbound numbers jumping by up to `market.market-data.slots.outbound-margin` (default 100000), the jump answered with a `SequenceReset-GapFill`, and its open subscriptions made again, each with a snapshot.
  - **SBE feed.** In the layer, each matching shard is its own live channel, line A from slot 0's holder and line B from slot 1's, stream ids `live-a-stream-id + 100 × shard` and `live-b-stream-id + 100 × shard`, sequence numbers from the shard's market-data numbers; `live-b` is required. The snapshot channel is published by line A's holder only. Retransmission is not served in this mode.
  - **Coordinator.** `POST /coordinator/v1/market-data/bind` (`slot`, `process`, `operator`) and `GET /coordinator/v1/market-data/slots`; CLI `md-bind` and `md-slots`. A slot whose holder is lost is rebound to a ready spare automatically, with an audit record (`kind=market-data-slot-bind`). A manifest applied with `roles: [market-data]` resizes the layer: it starts the added processes only and stops the dropped ones. It is refused (`manifest_invalid`, naming them) if a removed slot still has participants.
  - **New configuration keys** for a market-data process, set by the orchestrator: `market.market-data.slots.process`, `.etcd-endpoints`, `.key-prefix`, `.outbound-margin`, and `market.md-sbe.control-plane.inbound-library-stream` / `outbound-library-stream` (defaults 11 and 12, as before).
- **Matching cluster.** The output stream carries market-data records, a book refresh, and destinations added through the log; records are up to 1024 bytes, and the members' default `market.cluster.output-ring` is 32768 (was 65536). The service snapshot is version 3; version 2 still loads.
- **Admin broadcast (Aeron).** A reader the writer was not started with registers its endpoint and gets the history.
- No change for Topologies A and B.

### Tasks

- T-0266: market data from the matching cluster's output stream, scaled out horizontally (ADR 042)

## 0.1.14 — 2026-10-20

Commit `c957fe9e`. Full system suite: Tests run: 588, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.14`; the venue's executable jar is
`com.soliscode:market-app:0.1.14:jar:boot`.

### Caller-visible changes

- **T-0268: the market's releases are numbered `0.1.N`**, not `1.0.N`. Versions starting `1.` are kept for public releases. The releases `1.0.1` … `1.0.13` were rebuilt from their commits as `0.1.1` … `0.1.13` (N unchanged) and tagged `v0.1.N`. The `1.0.N` installs and `v1.0.*` tags no longer exist, so a project pinning `1.0.N` has to pin `0.1.N` instead.
- An ordinary build installs `0.1-SNAPSHOT`, not `1.0-SNAPSHOT`, so its jars are named `<module>-0.1-SNAPSHOT*.jar`, for example `market-app-0.1-SNAPSHOT-boot.jar`.
- No change to the venue's behaviour, configuration keys or defaults.

### Tasks

- T-0268: number the market's releases 0.1.N, not 1.0.N

## 0.1.13 — 2026-10-19

Commit `7314e793`. Full system suite: Tests run: 588, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.13`; the venue's executable jar is
`com.soliscode:market-app:0.1.13:jar:boot`.

### Caller-visible changes

- **T-0092 / ADR 041: in orchestrated Topologies C, D and E, the matching layer is an Aeron Cluster.** Each matching shard is a cluster of three `matching-member` processes, one per host, with fixed membership. In those topologies the manifest validator no longer accepts `matching-primary`, `matching-standby` or a sequencer, and requires three etcd members. Topology C is three full hosts. A cluster leader is elected by the cluster, not by the orchestrator. Each member writes its role (`LEADER`, `FOLLOWER`) to `role` beside its cluster directory. Topologies A and B are unchanged.
- **New manifest field `matchingShards`** (absent: 1). With more than one, each `matching-member` process is a member of every shard. Instruments are placed on shards by their existing `shard` setting.
- **New configuration keys:**
  - `market.cluster.*` for members: `member-id`, `hosts`, `base-port`, `dir`, `output-channel`, `output-destinations`, `output-stream-id`, `output-ring`, `idle`, `leader-heartbeat-timeout-ms` (default 10000), `shards`, and `shard-<n>.base-port|dir|output-destinations`.
  - `market.transport.matching-channel.type=CLUSTER` for the session and admin processes, with `market.transport.matching-channel.cluster.*`: `ingress-endpoints`, `output-channel`, `output-stream-id`, `egress-channel`, `producer-id`, `epoch`, `resend-after-ms`, `directory`, `shards`, and `shard-<n>.ingress-endpoints|output-channel`.
  - `market.migration.etcd-endpoints` and `market.migration.key-prefix`, for the session process of a venue with more than one shard.
  - `market.readiness-file`.
  - `market.transport.matching-channel.type=AERON` and `market.admin.broadcast-channel.type=AERON`, with their `aeron.*` settings (the Aeron variants of the cross-process channels).
  - `market.session.mode=COLD_SPARE`, with `market.session.cold-spare.*` (host id, region, etcd endpoints, key prefix).
  - `market.lease.type=ETCD`, with `market.lease.etcd.endpoints`, for role-driven matching primaries and standbys.

  The orchestrator's `ManifestHostResolver` sets all of these. A hand-written role configuration has to set them itself.
- **Instrument migration moves instruments.** `POST /coordinator/v1/migrations` (`instrumentId`, `sourceShardId`, `targetShardId`, `reason`, `operator`) moves an instrument from one shard to another while it trades. The pause is a few milliseconds at the cut-over; the whole move takes about 1.5 s. `GET /coordinator/v1/migrations/{id}` reports the phases. Before, the providers were stubs and a migration failed at INITIAL_SNAPSHOT. A migration the coordinator aborts on an error now reports `overall: FAILED`; only an operator's cancel reports `CANCELLED`, where every abort used to.
- **Fill ids (TradeReportID) carry the shard id** in bits 59–62. Shard 0's ids are unchanged, so a single-shard venue's ids are the same as before.
- **Order ids** of a session process on the cluster start above its producer epoch (`epoch << 20` in the 48-bit counter), so a cold spare's order ids never meet the replaced session's.
- **A session process accepts FIX connections only once its Artio library is connected.** Before, its acceptor was bound at launch: Artio's `bindTo` turned `bindAtStartup(false)` back on. A cold spare's acceptor is now really unbound until the orchestrator names its host active. A session process whose acceptor cannot be bound fails at start, instead of reporting itself ready without an acceptor.
- **Orchestrator agent:**
  - `GET /agent/v1/processes/{role}/status` reports `ready`: a matching member is ready once it has joined its cluster and caught up.
  - A rolling deploy (`POST /coordinator/v1/manifests/apply` with `roles`) restarts each matching member only after the one before has rejoined its cluster and caught up.
  - Members are deployed first.
- **Market data in orchestrated deployments is still not fed from the matching layer.** This was already so before the cluster.

### Tasks

- T-0092: orchestrator system tests on the matching cluster (ADR 041) — Topologies C and D, rolling deploy, failover RTO, migration during trading, chaos scenarios

## 0.1.12 — 2026-10-19

Commit `d43669b6`. Full system suite: Tests run: 583, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.12`; the venue's executable jar is
`com.soliscode:market-app:0.1.12:jar:boot`.

### Caller-visible changes

- **T-0267: the build depends on the webui release 0.1.1**, not `0.1.0-SNAPSHOT` (webui ADR-0043). To build the market, `~/.m2/settings.xml` must declare the webui release repository, with the active `webui-release` profile from the framework's `docs/consuming/README.md` §1. The POM names only the version. There is nothing to `mvn install` from a webui checkout any more.
- No change to the venue's behaviour, configuration keys or defaults.
- admin-ui (operators running the UI beside a venue):
  - `mvn -pl admin-ui -P webui-run process-resources` also fetches the Kafka plugin bundle, to `admin-ui/target/webui/plugins/webui-plugin-kafka.jar`.
  - The e2e browser shell is built from the `v<webui.version>` worktree at `~/.soliscode/webui-src/<version>` by `admin-ui/e2e/webui-shell.sh`. `buf` must be on `PATH`.
  - The e2e venue runs on the system tests' fixed clock; `VENUE_CLOCK_START=system` gives the wall clock.

### Tasks

- T-0267: depend on the webui release 0.1.1, not 0.1.0-SNAPSHOT

## 0.1.11 — 2026-10-16

Commit `cb79f124`. Full system suite: Tests run: 583, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.11`; the venue's executable jar is
`com.soliscode:market-app:0.1.11:jar:boot`.

### Caller-visible changes

- **T-0250: the schedule leaves a halted or suspended instrument alone.** The open, the opening uncross, a scheduled intraday auction, the pre-close, the closing auction and the end of day no longer move an instrument that is `HALTED` or `SUSPENDED`, whoever halted it (an operator, the circuit breaker's daily cap, an uncross that could not clear the book). Before, the scheduled open put a halted or suspended instrument back into trading, and so did the opening uncross and an intraday auction. Only an operator lifts a halt now.
- **T-0250: a halted instrument's day still ends.** At its post-close end a halted instrument stays halted, but its day is closed out as at a close:
  - Day orders are cancelled.
  - Good-till-date orders due before the next open expire (`ExecType=C`).
  - It counts as closed, so the venue's end of day runs: the settlement file is written and the daily counters are reset.

  It holds no closing auction and records no closing price. Before, a halted instrument kept its Day orders, and the venue's scheduled end of day did not run for any instrument; the end-of-day reset also lifted the halt.
- **T-0250: a resume follows the schedule.** Resuming a halted instrument (`POST /admin/instruments/{symbol}/resume`, `RESUME_INSTRUMENT`), resuming it via an auction, or unsuspending it puts it into the state its schedule gives for that moment:
  - in its session: `CONTINUOUS` (a resume via an auction: the auction), as before;
  - from its pre-close to its closing uncross: the closing auction call;
  - outside its trading hours: `CLOSED`. Before, it went to `CONTINUOUS` and traded after the close until the next boundary. The next open opens it.

  A resume over a book that cannot be uncrossed is answered `INVALID_STATE`, with the text `not resumed: instrument N stays HALTED`.
- **T-0250: unsuspend.** It behaves as a resume, as it always did in effect. Feature 016 Rule PH-10 used to say it went to `HALTED`; the rule was wrong.
- **T-0250: `PHASE_CHANGE` events.** A `PHASE_CHANGE` that announces an instrument held halted at the end of its trading day carries `cumulativeQuantity = 1`; every other `PHASE_CHANGE` carries 0, as before.

### Tasks

- T-0250: the schedule never moves a halted or suspended instrument; a resume follows the schedule

## 0.1.10 — 2026-10-15

Commit `281f25a5`. Full system suite: Tests run: 579, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.10`; the venue's executable jar is
`com.soliscode:market-app:0.1.10:jar:boot`.

### Caller-visible changes

- An order refused for exceeding a limit is sent with `OrdRejReason=3` (Order exceeds limit); it was `0`. The refusals: `Price below minimum`, `Price above maximum`, `Peg limit price below minimum`, `Peg limit price above maximum`, `Price outside allowed price band`, `Quantity below minimum` (also `OrderQty=0`), `Quantity above maximum`, `Order notional exceeds maximum`, `Position limit exceeded`, `Daily volume limit exceeded`. The open-order limits have been `3` since 0.1.2 (T-0260). The rate limits stay `0`.
- The same under every reject-code preset (`FIX_SPEC`, `NYSE_STYLE`, `NASDAQ_STYLE`, `CME_STYLE`); a venue can still change it with `market.session.reject-codes.overrides` on the cause `EXCEEDS_LIMIT`.
- No text changed. Feature 004's Rule-to-OrdRejReason Mapping now lists what the venue sends for every refusal; where it said otherwise, the table was wrong.

### Tasks

- T-0264: limit refusals are sent with OrdRejReason=3; Feature 004's refusal table checked against the venue

## 0.1.9 — 2026-10-15

Commit `0ca4570b`. Full system suite: Tests run: 578, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.9`; the venue's executable jar is
`com.soliscode:market-app:0.1.9:jar:boot`.

### Caller-visible changes

- The end of day catches up every missed trading day. At start-up, and when the schedule triggers the end of day, each trading day after the last completed one is run oldest first, each with its own settlement file (`settlement_<date>_*.csv`). Before, only the latest missed day ran, and the first missed day's fills were in the latest day's file under its date. A failing day stops the catch-up; the next trigger resumes from it.
- The events since the last end of day go to the first missed day: a venue that traded through several days without an end of day has that trading settled on the first of them.
- The end-of-day timed task's outcome ends with "up to date" or "behind: N trading day(s) not run".

### Tasks

- T-0254: end of day catches up every missed trading day, in order, each with its own file

## 0.1.8 — 2026-10-15

Commit `63adc5f4`. Full system suite: Tests run: 577, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.8`; the venue's executable jar is
`com.soliscode:market-app:0.1.8:jar:boot`.

### Caller-visible changes

- **T-0253 — settlement mode per instrument.** `market.eod.settlement-mode` (`EOD_BATCH`, the default, or `CONTINUOUS`) and `market.instruments[*].eod.settlement-mode` are now read; any other value stops the venue at start-up naming the key. The end-of-day run for a date writes one file, `settlement_<date>_<shard>.csv`: an `EOD_BATCH` instrument's fills of that date, and a `CONTINUOUS` instrument's fills that mature that date (trade date plus lag, in trading days), each fill in exactly one file. Venues that set neither key settle as before.
- **T-0253 — continuous settlement scan retired.** `continuous-settlement-<date>.csv` is no longer written (with the scan on, every fill was reported twice). The keys `market.eod.continuous-settlement-enabled` and `market.eod.continuous-settlement-interval-ms` now stop the venue at start-up, naming the key: remove them, and set `settlement-mode: CONTINUOUS` where rolling settlement is wanted. The `poll/settlement/continuous-scan` timed task is gone.

### Tasks

- T-0253: settlement mode per instrument, EOD batch or continuous, in one file per date

## 0.1.7 — 2026-10-15

Commit `0a2e9a72`. Full system suite: Tests run: 577, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.7`; the venue's executable jar is
`com.soliscode:market-app:0.1.7:jar:boot`.

### Caller-visible changes

- **T-0262 — working files.** New `market.work-dir`: every Artio and Aeron working file of the venue (the media driver's Aeron directory, each FIX engine's log directory and monitoring file, each FIX library's monitoring file) goes under it, and the venue removes them when it stops, and the directory too if it created it. Without it the files go in the temporary folder as before. The venue's FIX libraries no longer leave a `fix-library-<id>` directory (4 MB) in the temporary folder for every start. A venue killed from outside cannot remove its files: delete the work dir before starting it again. See `docs/tech-design/reference/standalone-venue.md`.

### Tasks

- T-0262: the venue's Artio and Aeron working files under one removable directory; tests leave nothing in the temporary folder

## 0.1.6 — 2026-10-14

Commit `7253a43`. Full system suite: Tests run: 576, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.6`; the venue's executable jar is
`com.soliscode:market-app:0.1.6:jar:boot`.

### Caller-visible changes

- **T-0259 — market data no longer stops under load.** Two faults stopped FIX market data without a reject or a log line a client could see, while trading carried on (simulator M-5 and M-11): the market-data writer sent on its Artio library's publication without the lock its poller sends under, which wedged the library's publication for every session; and a book deeper than `market.market-data.depth` (default 5) broke that instrument's snapshot cache, so its new subscribers were never served. Both are fixed. Measured after the fix: 200 sessions / 2,400 subscriptions over 100 instruments served within about 1.5 s while trading, 400 / 4,800 within 4 s; the simulator's M-11 run delivers market data for its whole duration.
- **T-0259 — per-session conflation.** A market-data session's entry in `market.firms[].sessions[]` or `market.sessions.list[]` may set `conflation-interval-millis`, overriding `market.market-data.profile.conflation-interval-millis` for that session in either direction (0 = every update). A conflated session receives each book as a `35=W` at most once per interval, when it has changed; it is not offered incrementals (`MDReqRejReason=6` under `update-type-mismatch=REJECT`). A negative value stops the venue at start-up naming the key.
- **T-0259 — venue limits.** New `market.market-data.max-sessions` (a market-data Logon past it is refused) and `market.market-data.max-subscriptions` (a request past it gets `35=Y`, `MDReqRejReason=2`, `Text=Venue subscription limit exceeded`). Both default to 0, no limit.

### Tasks

- T-0259: market data stopped under load; per-session conflation; venue limits on market-data sessions and subscriptions

## 0.1.5 — 2026-10-14

Commit `e855340`. Full system suite: Tests run: 574, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.5`; the venue's executable jar is
`com.soliscode:market-app:0.1.5:jar:boot`.

### Caller-visible changes

- **T-0256 — continuous trading mode.** New `market.trading-schedule.mode` (`DAILY`, the default, or `CONTINUOUS`) and `market.instruments[*].schedule-mode` (overrides it per instrument); any other value stops the venue at start-up naming the key. A continuous instrument is `CONTINUOUS` from start whatever the time and the calendar (an operator's halt stays), has no auctions and no close, takes no part in the scheduled or start-up end of day, and its good-till-date orders expire at their own time only. A venue with a continuous instrument opens the market at start (no `publish-market-open-on-start` needed). A venue whose instruments are all continuous has an end of day only when an operator runs one (`POST /admin/end-of-day`), for the venue-zone calendar date unless another is named; Day orders live until then. Venues that do not set the mode are unchanged.

### Tasks

- T-0256: continuous trading mode, for the venue or one instrument

## 0.1.4 — 2026-10-14

Commit `0605eeb`. Full system suite: Tests run: 573, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.4`; the venue's executable jar is
`com.soliscode:market-app:0.1.4:jar:boot`.

### Caller-visible changes

- **T-0257 — market data from logon.** The market-data engine hands each session to its library at logon (`market.artio.market-data.sole-library`, default `true`): a MarketDataRequest sent right after the Logon reply is served. Before, it could be dropped without a reject and had to be sent again. A process that connects its own Artio library to the venue's market-data engine (only the in-JVM test harness did) must set the setting to `false`.
- **T-0257 — readiness file.** New `market.readiness-file`: written once the venue takes logons (`ready=true`, pid, ports), removed when it stops; log line `VENUE_READY` (or `VENUE_NOT_READY` after `market.readiness-timeout-seconds`, default 60).
- **T-0257 — documentation.** `docs/tech-design/reference/standalone-venue.md`: how to start, configure and stop a single-process venue. It records that `market.risk.max-net-long-position`, `max-daily-qty` and `max-order-notional` must be positive (the venue does not start otherwise) and that a venue needs a feature catalog (none is enabled by default).

### Tasks

- T-0257: a single-process venue for an outside caller: HOWTO, readiness file, market data served from logon

## 0.1.3 — 2026-10-14

Commit `bfe0f56`. Full system suite: Tests run: 572, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.3`; the venue's executable jar is
`com.soliscode:market-app:0.1.3:jar:boot`.

### Caller-visible changes

- **T-0258 — instrument units.** Nothing about prices changed; what changed is that they are documented: every price-valued setting (`tick-size`, `min-price`, `max-price`, the notional and exposure limits) is in the venue's internal unit, the wire price × 10,000. See `docs/tech-design/reference/instrument-configuration.md` for a worked example and sizing.
- **T-0258 — start-up log.** The venue logs one INFO line per configured instrument with its tick and price bounds in wire terms.
- **T-0258 — instrument ids of 1,024 or more.** The closing auction (and the restore of a snapshot) of an instrument with such an id no longer crashes the matching thread.

### Tasks

- T-0258: the units of every price-valued setting, a start-up log in wire terms, and sizing for 100 instruments

## 0.1.2 — 2026-10-14

Commit `28b8a66`. Full system suite: Tests run: 572, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.2`; the venue's executable jar is
`com.soliscode:market-app:0.1.2:jar:boot`.

### Caller-visible changes

- **T-0260 — resting-order limits per session, per firm and for the venue.** `market.pre-trade.max-resting-orders` (default 1,000) now limits each session's own open orders; before, it was one count for the whole venue, applied only when an open-exposure limit was set. New: `market.pre-trade.max-firm-resting-orders` (default none) and `market.pre-trade.max-venue-resting-orders` (default `market.matching.order-state-pool-size`). The refusal reads `Maximum resting order count exceeded: session` (or `firm`, `venue`); before, it read `Open exposure limit exceeded`.
- **T-0260 — open exposure is counted per session** (`market.risk.max-open-exposure`); it was venue-wide.
- **T-0260 — `OrdRejReason=3` (Exceeds limit)** for the resting-order and open-exposure refusals (`Maximum resting order count exceeded: …`, `Open exposure limit exceeded`, `Firm open exposure limit exceeded`); they were sent with 0.
- **T-0260 — configuration check.** `order-state-pool-size` must be at least `max-venue-resting-orders`; it is no longer compared with `max-resting-orders`, so a per-session limit above the pool is valid.

### Tasks

- T-0260: resting orders are limited per session, per firm and for the venue; open exposure per session

## 0.1.1 — 2026-10-14

Commit `08adc8f`. Full system suite: Tests run: 570, Failures: 0, Errors: 0, Skipped: 8.

Install coordinates: `com.soliscode:<module>:0.1.1`; the venue's executable jar is
`com.soliscode:market-app:0.1.1:jar:boot`.

### Caller-visible changes

The first release. What a caller sees differently from a `1.0-SNAPSHOT` installed before 2026-10-14 (the simulator measured with the one installed on 2026-10-13 at 17:21):

- **T-0244 — illegal trading-state transitions are refused.** A transition the state table does not allow (for example `PRE_OPEN` → `CLOSED`, or `PRE_CLOSE` → `CONTINUOUS`) changes nothing; the instrument's current state is announced again, and an admin command answers `INVALID_STATE`. A scheduled open takes a `CLOSED` instrument to `PRE_OPEN` first.
- **T-0246 — the settlement file has content.** Each account's net position per instrument, from the day's fills, busts and corrections. `market.instruments[*].eod.settlement-lag-days` (default 2) is read, in trading days. Continuous settlement runs only where `market.eod.continuous-settlement-enabled` is `true`.
- **T-0252 — the settlement file's name and trailer.** It is `settlement_{businessDate}_{shardId}.csv` (was `settlement-{businessDate}.csv`) and ends with `TRAILER,RecordCount=N,ControlSum=S`; the continuous settlement file has the trailer too. Files under the old name are not looked for.
- **T-0251 — logons wait for an overdue good-till-date order's expiry at recovery** every time (a race could open the gate before the expiry was confirmed).
- **T-0255 — a trading-state move by the scheduler's helpers returns once the session layer holds the new state.** Every write to an Artio library (initiate, logout, disconnect) is serialised with the library's other sends, in the venue and in the test clients.
- **T-0261 — session-level messages are not reported or answered.** Heartbeats, Logouts and the like are no longer logged as "Unsupported MsgType", and a drop-copy session no longer answers its client's Heartbeats with a 35=j. An application message the venue does not handle is now refused with a BusinessMessageReject (35=j, reason 3) naming its type; before, it was logged and dropped.
- **T-0263 — versions.** This build is `com.soliscode:<module>:0.1.1`; the venue's executable jar is `com.soliscode:market-app:0.1.1:jar:boot`. `1.0-SNAPSHOT` keeps changing with every build and should no longer be depended on.

### Tasks

- The first release: the tasks before it are in the git log.
