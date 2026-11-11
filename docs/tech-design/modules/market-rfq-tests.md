# Test Design: market-rfq

> Source: `docs/tech-design/modules/market-rfq.md`, `docs/system-design/features/011-rfq-engine/requirements.md`, `docs/system-design/features/011-rfq-engine/design.md`, `docs/system-design/components/rfq/overview.md`, `docs/tech-design/reference/build-and-test.md`, `docs/tech-design/reference/java-conventions.md`
> Test framework: JUnit 5 + AssertJ + Mockito + JMH

---

## Test Class Inventory

| Test Class | Package | Category | Tests | Purpose |
|------------|---------|----------|-------|---------|
| `RfqProcessorTest` | `com.soliscode.market.rfq` | unit | ~55 | State machine transitions, window close, HitLift, Counter, Cancel, timer idempotency |
| `QuoteCollectorTest` | `com.soliscode.market.rfq` | unit | ~25 | Quote add/replace/withdraw/pass, tradeable count tracking, reset |
| `QuoteTypeEnforcerTest` | `com.soliscode.market.rfq` | unit | ~8 | QuoteType presence/default/invalid value handling |
| `QuoteWindowManagerTest` | `com.soliscode.market.rfq` | unit | ~10 | Strategy delegation, deadline capping, immediate-close detection |
| `QuoteSelectorTest` | `com.soliscode.market.rfq.strategy` | unit | ~12 | Tradeable-first ranking, indicative appended, boundary cases |
| `BestPriceStrategyTest` | `com.soliscode.market.rfq.strategy` | unit | ~8 | Buy/sell ranking, tie-breaking by submission order |
| `BestPriceAndSizeStrategyTest` | `com.soliscode.market.rfq.strategy` | unit | ~6 | Price-first, size second ranking |
| `WeightedStrategyTest` | `com.soliscode.market.rfq.strategy` | unit | ~8 | Score computation, normalization, single-quote edge case |
| `TimerWindowStrategyTest` | `com.soliscode.market.rfq.strategy` | unit | ~5 | Deadline computation, requester override, quote-count no-op |
| `MinDealerWindowStrategyTest` | `com.soliscode.market.rfq.strategy` | unit | ~6 | Threshold trigger, indicative-not-counted, timer fallback |
| `RequesterControlledStrategyTest` | `com.soliscode.market.rfq.strategy` | unit | ~4 | Never closes on quote receipt, max timer respected |
| `FirstResponseStrategyTest` | `com.soliscode.market.rfq.strategy` | unit | ~4 | Closes on first quote, max timer still set |
| `RfqEngineDisclosureTest` | `com.soliscode.market.rfq` | unit | 13 | T-0313: which events carry a counterparty under each model; the anonymous minimum (658=8); lists of one model and mixed models (658=99); an RFQ keeps its model |
| `DealerRouterTest` | `com.soliscode.market.rfq` | unit | ~5 | Per-instrument allowlist lookup, fallback to all dealers |
| `RfqProcessorPoolTest` | `com.soliscode.market.rfq` | unit | ~8 | Claim/release cycle, exhaustion rejection, available count |
| `RfqTradeReporterTest` | `com.soliscode.market.rfq` | unit | ~10 | Fill queue offer, drop-on-full, pool reclaim, null queue path |
| `RfqLeaseHolderTest` | `com.soliscode.market.rfq` | unit | ~6 | Delegated isHeld/token, heartbeat, acquire/release lifecycle |
| `RfqTimerCommandPublisherTest` | `com.soliscode.market.rfq` | unit | ~8 | Timer scheduling, batch drain, priority ordering |
| `RfqTimerStateTrackerTest` | `com.soliscode.market.rfq` | unit | ~6 | Standby recording, flush on acquisition, idempotency |
| `RfqEngineTest` | `com.soliscode.market.rfq` | unit | ~15 | Command dispatch, pool exhaustion, auto-best wiring |
| `RfqLifecycleIntegrationTest` | `com.soliscode.market.rfq` | integration | ~30 | End-to-end lifecycle flows with real RfqEngine, stubbed transports |
| `RfqNegotiationIntegrationTest` | `com.soliscode.market.rfq` | integration | ~12 | Negotiation sub-flows, timer interactions |
| `RfqDisconnectIntegrationTest` | `com.soliscode.market.rfq` | integration | ~10 | Requester and dealer disconnect scenarios |
| `RfqConfigValidationTest` | `com.soliscode.market.rfq` | unit | ~8 | Startup FATAL/WARN conditions via MarketConfigValidator |
| `RfqEngineAllocationBenchmark` | `com.soliscode.market.rfq` | perf | 3 | Allocation-free hot-path verification |

---

## Fixtures and Builders

### `RfqCommandFixtures`

**Purpose:** Creates `RfqCommand` test doubles (POJO implementations of the `RfqCommand` interface) for all command types without requiring SBE codec or transport infrastructure.
**Used by:** `RfqProcessorTest`, `RfqEngineTest`, `QuoteCollectorTest`, `RfqLifecycleIntegrationTest`, `RfqNegotiationIntegrationTest`
**Key methods:**
- `quoteRequest(long rfqId, int sessionId, int instrumentId, int side, long qty)` — builds a NEW_RFQ command
- `quoteRequestWithExpiry(long rfqId, int sessionId, int instrumentId, int side, long qty, long expireTimeEpochMs)` — includes requester-supplied ExpireTime
- `quote(long rfqId, int sessionId, long quoteId, long bidPx, long askPx, long qty, int quoteType)` — dealer SUBMIT_QUOTE
- `quoteWithValidUntil(long rfqId, int sessionId, long quoteId, long bidPx, long askPx, long qty, int quoteType, long validUntilEpochMs)` — quote with ValidUntilTime
- `quotePass(long rfqId, int sessionId, long quoteId)` — QuoteStatus=11 PASS
- `quoteCancel(long rfqId, int sessionId, long quoteId)` — WITHDRAW_QUOTE
- `hitLift(long rfqId, int sessionId, long quoteId)` — requester HIT_LIFT
- `counter(long rfqId, int sessionId, long quoteId, long counterBid, long counterAsk)` — requester COUNTER
- `requesterPass(long rfqId, int sessionId)` — QuoteRespType=6
- `cover(long rfqId, int sessionId, long quoteId)` — QuoteRespType=4
- `windowExpiredTimer(long rfqId)` — synthetic WINDOW_EXPIRED command
- `quoteExpiredTimer(long rfqId, long quoteId)` — synthetic QUOTE_EXPIRED command
- `selectionTimeoutTimer(long rfqId)` — synthetic SELECTION_TIMEOUT command
- `negotiationTimeoutTimer(long rfqId)` — synthetic NEGOTIATION_TIMEOUT command

### `RfqProcessorFixtures`

**Purpose:** Builds pre-wired `RfqProcessor` instances with controlled collaborators suitable for unit testing the state machine in isolation.
**Used by:** `RfqProcessorTest`
**Key methods:**
- `processor(int maxDealers, QuoteTypeEnforcer enforcer)` — minimal real processor for unit tests
- `openedProcessor(long rfqId, int requesterSessionId, int instrumentId, int side, long qty, QuoteWindowManager windowManager, RfqEventPublisher publisher)` — processor already in OPEN state, dealers invited

### `CapturingRfqEventPublisher`

**Purpose:** In-memory stub that records all published `RfqEvent`s for assertion in unit and integration tests. Implements `RfqEventPublisher` contract by appending to per-method call lists.
**Used by:** `RfqProcessorTest`, `RfqEngineTest`, `RfqLifecycleIntegrationTest`, `RfqNegotiationIntegrationTest`, `RfqDisconnectIntegrationTest`
**Key methods:**
- `quoteRequestBroadcasts()` — list of all dealer-invitation calls
- `quoteStatusUpdates()` — list of (targetSessionId, rfqId, quoteId, quoteStatus, text)
- `tradeExecutedEvents()` — list of (targetSessionId, rfqId, instrumentId, side, price, qty)
- `rfqExpiredEvents()` — list of (targetSessionId, rfqId, text)
- `rfqCancelledEvents()` — list of (targetSessionId, rfqId)
- `eventsByMethod("DealerNotice")` — the QuoteResponses to dealers (T-0314: `RfqEngineDealerFeedbackTest` reads them by QuoteRespType, price and text; T-0312: the side the requester traded in `side`)
- `eventsByMethod("Invitation")`, `("InvitationGroup")` — T-0312: an invitation hiding the size ends its `text` with "hidden"; `("StatusReport")` carries a counter's side in `side`
- `counterReceivedEvents()` — list of (targetSessionId, rfqId, quoteId, bidPx, askPx, qty)
- `rejectEvents()` — list of (targetSessionId, rfqId, text)
- `reset()` — clears all captured events

### `CapturingRfqTradeReporter`

**Purpose:** Records `reportTrade` calls for assertion; does not require a live fill queue.
**Used by:** `RfqProcessorTest`, `RfqLifecycleIntegrationTest`
**Key methods:**
- `trades()` — list of (instrumentId, price, quantity, side)
- `assertOneTrade(int instrumentId, long expectedPrice, long expectedQty)`

### `RfqEngineWiring`

**Purpose:** Creates a fully wired `RfqEngine` using real collaborators (no Spring context) for integration tests. Accepts strategy overrides.
**Used by:** `RfqLifecycleIntegrationTest`, `RfqNegotiationIntegrationTest`, `RfqDisconnectIntegrationTest`
**Key methods:**
- `withTimerWindow(long timerSeconds)` — wire TimerWindowStrategy
- `withMinDealerWindow(int count, long timerSeconds)` — wire MinDealerWindowStrategy
- `withFirstResponseWindow(long maxSeconds)` — wire FirstResponseStrategy
- `withRequesterControlledWindow(long maxSeconds)` — wire RequesterControlledStrategy
- `withBestPriceSelection()` / `withBestPriceAndSizeSelection()` / `withWeightedSelection(double pw, double sw)`
- `withNegotiationEnabled()` / `withAutobestMode()`
- `withSelectionTimeoutSeconds(int n)` / `withNegotiationTimeoutSeconds(int n)`
- `build()` — returns the configured RfqEngine with a CapturingRfqEventPublisher attached

---

## Unit Tests

### `RfqProcessorTest`

**Tests:** `RfqProcessor`
**Mocks:** `QuoteWindowManager` (stub returning fixed deadline), `RfqEventPublisher` (replaced by `CapturingRfqEventPublisher`), `RfqTradeReporter` (replaced by `CapturingRfqTradeReporter`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_transition_to_open_when_rfq_opened` | `open()` called with valid command | State == OPEN; dealer-invitation events emitted for each dealer |
| `should_accept_quote_when_rfq_is_open` | Quote arrives in OPEN state | `QuoteCollector.addOrReplace` succeeds; QuoteStatus=0 Accepted event emitted |
| `should_reject_quote_when_rfq_is_not_open` | Quote arrives in QUOTES_PRESENTED state | QuoteStatus=5 Rejected event emitted; state unchanged |
| `should_reject_quote_update_when_update_not_allowed` | Second quote, allowUpdate=false | QuoteStatus=5 Rejected with DuplicateQuote reason |
| `should_replace_quote_when_update_is_allowed` | Second quote, allowUpdate=true | QuoteCollector returns single entry for dealer; new quoteId accepted |
| `should_reject_quote_from_passed_dealer` | Dealer had previously passed | QuoteStatus=5 Rejected; PASSED state is terminal |
| `should_expire_rfq_when_window_closes_with_zero_tradeable_quotes` | `onWindowExpired()`, tradeableCount=0 | State == EXPIRED; requester receives RfqExpired event |
| `should_transition_to_quotes_presented_when_window_closes_with_tradeable_quotes` | `onWindowExpired()`, tradeableCount>=1 | State == QUOTES_PRESENTED |
| `should_reject_hitleft_on_indicative_quote` | HIT_LIFT targets ACTIVE_INDICATIVE quoteId | QuoteStatusReport Rejected emitted; state unchanged |
| `should_execute_on_hitleft_in_quotes_presented` | HIT_LIFT targets ACTIVE_TRADEABLE quoteId | State == EXECUTED; TradeExecuted event emitted for requester and dealer; reportTrade called |
| `should_reject_hitleft_on_withdrawn_quote` | HIT_LIFT targets WITHDRAWN quoteId | QuoteStatusReport rejection; state unchanged |
| `should_reject_hitleft_on_expired_quote` | HIT_LIFT targets QUOTE_EXPIRED quoteId | QuoteStatusReport rejection with "Quote no longer active" |
| `should_execute_buy_at_ask_price` | BUY RFQ, HIT_LIFT | resolveExecPrice returns askPrice of winning quote |
| `should_execute_sell_at_bid_price` | SELL RFQ, HIT_LIFT | resolveExecPrice returns bidPrice of winning quote |
| `should_reject_counter_when_negotiation_disabled` | COUNTER command, allowNegotiation=false | QuoteRequestReject emitted; state unchanged |
| `should_transition_to_negotiating_on_counter` | COUNTER in QUOTES_PRESENTED, negotiation enabled | State == NEGOTIATING; counterTargetDealerSessionId set; COUNTER_RECEIVED event to dealer |
| `should_reject_second_concurrent_counter` | COUNTER while already NEGOTIATING | BusinessMessageReject; state == NEGOTIATING |
| `should_reject_counter_to_indicative_quote` | COUNTER targeting ACTIVE_INDICATIVE quoteId | QuoteStatusReport rejection |
| `should_reject_second_counter_to_same_dealer` | Two COUNTER commands to same dealer in different cycles | Second COUNTER rejected with "Second counter to same dealer not permitted" |
| `should_return_to_quotes_presented_after_dealer_updates_quote` | Dealer replies to counter with Quote | State == QUOTES_PRESENTED; quoteCollector updated |
| `should_execute_hitleft_against_other_dealer_while_negotiating` | HIT_LIFT in NEGOTIATING state, non-counter dealer | State == EXECUTED; counter dealer notified |
| `should_reject_hitleft_against_counter_dealer_while_negotiating` | HIT_LIFT targets counter-target dealer while NEGOTIATING | QuoteRequestReject emitted |
| `should_cancel_on_requester_cancel` | `onRequesterCancel()` called | State == CANCELLED; all active-quote dealers notified |
| `should_cancel_on_requester_pass` | `onRequesterPass()` called | State == CANCELLED |
| `should_be_idempotent_when_window_expired_received_not_in_open` | `onWindowExpired()` in QUOTES_PRESENTED | State unchanged; no duplicate events |
| `should_be_idempotent_when_selection_timeout_not_in_quotes_presented` | `onSelectionTimeout()` in NEGOTIATING | State unchanged |
| `should_expire_rfq_on_selection_timeout` | `onSelectionTimeout()` in QUOTES_PRESENTED | State == EXPIRED; requester notified with "Selection timeout expired"; all active-quote dealers notified |
| `should_expire_rfq_on_negotiation_timeout_zero_quotes_remain` | `onNegotiationTimeout()`, no other ACTIVE_TRADEABLE | State == EXPIRED; both requester and counter dealer notified |
| `should_return_to_quotes_presented_on_negotiation_timeout_with_quotes_remaining` | `onNegotiationTimeout()`, other ACTIVE_TRADEABLE quotes exist | State == QUOTES_PRESENTED |
| `should_expire_individual_quote_on_quote_expiry_timer` | `onQuoteExpired(quoteId)` for ACTIVE_TRADEABLE quote | QuoteCollector entry marked QUOTE_EXPIRED; dealer notified |
| `should_expire_rfq_when_last_tradeable_quote_expires_in_quotes_presented` | All tradeable quotes expired in QUOTES_PRESENTED | State == EXPIRED |
| `should_notify_done_away_to_non_winning_dealers` | dealer-feedback TRADED_AWAY (T-0314; was doneAwayNotification=true), trade executes | Non-winner dealer receives DONE_AWAY; winner does not |
| `should_notify_expired_to_non_winning_dealers_when_done_away_disabled` | dealer-feedback NONE (T-0314; was doneAwayNotification=false), trade executes | Non-winner dealer receives QuoteStatusReport 6 (was: Expired); winner does not. As built: `RfqEngineDealerFeedbackTest` covers every level |
| `should_withdraw_dealer_quotes_on_dealer_disconnect_cod_enabled` | `onDealerWithdrawAll(dealerSessionId)` | Dealer's quotes marked WITHDRAWN; tradeableCount decremented |
| `should_expire_rfq_when_sole_dealer_withdraws_in_quotes_presented` | Dealer disconnect, last ACTIVE_TRADEABLE quote | State == EXPIRED |
| `should_return_to_quotes_presented_when_counter_dealer_disconnects` | Counter dealer disconnects, other quotes remain | State == QUOTES_PRESENTED; counterTargetDealerSessionId reset |
| `should_expire_rfq_when_counter_dealer_disconnects_no_other_quotes` | Counter dealer disconnects, no other tradeable quotes | State == EXPIRED |
| `should_reset_all_fields_after_terminal_state` | `reset()` called after EXECUTED | All fields zeroed; QuoteCollector cleared; state null |
| `should_report_is_terminal_for_all_terminal_states` | State == EXECUTED / EXPIRED / CANCELLED | `isTerminal()` == true |
| `should_report_is_not_terminal_for_non_terminal_states` | State == OPEN / QUOTES_PRESENTED / NEGOTIATING | `isTerminal()` == false |
| `should_accept_two_sided_quote_for_directional_rfq` | BUY RFQ, dealer submits bid+ask | Quote accepted; only ask price used for BUY execution |
| `should_reject_cover_while_negotiating` | `cover()` called in NEGOTIATING state | BusinessMessageReject; state unchanged |

---

### `QuoteCollectorTest`

**Tests:** `QuoteCollector`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_add_new_quote_from_dealer` | Fresh dealer, `addOrReplace()` | count=1, tradeableCount=1 (TRADEABLE), entry fields populated |
| `should_track_indicative_quote_separately_from_tradeable_count` | Dealer submits QuoteType=0 | count=1, tradeableCount=0 |
| `should_replace_quote_when_update_allowed` | Same dealer submits second quote, allowUpdate=true | count=1; quoteId updated; bidPrice updated |
| `should_reject_duplicate_when_update_not_allowed` | Same dealer submits second quote, allowUpdate=false | returns false; lastRejectReason contains "DuplicateQuote" |
| `should_reject_quote_from_passed_dealer` | Dealer marked PASSED, then submits | returns false; lastRejectReason contains "passed" |
| `should_mark_dealer_as_passed` | `passByDealer()` | passedDealers[sid]=true; tradeableCount decremented if was tradeable |
| `should_withdraw_dealer_quote` | `withdrawByDealer()` | quote.state == WITHDRAWN; tradeableCount decremented |
| `should_expire_individual_quote_by_quoteId` | `expireQuote(quoteId)` | quote.state == QUOTE_EXPIRED; tradeableCount decremented |
| `should_return_quote_by_quoteId` | `getByQuoteId()` on existing quote | Returns matching QuoteEntry |
| `should_return_null_for_unknown_quoteId` | `getByQuoteId()` on unknown id | Returns null |
| `should_track_countered_state` | `markCountered(sid)`, `wasCountered(sid)` | wasCountered returns true; false before marking |
| `should_iterate_only_active_dealers` | Mix of ACTIVE and terminal states | `forEachActiveDealer()` callback called only for ACTIVE_INDICATIVE and ACTIVE_TRADEABLE |
| `should_not_exceed_max_dealer_capacity` | Add maxDealers+1 quotes | returns false on the extra; lastRejectReason contains "Maximum dealer capacity" |
| `should_reset_all_state` | Populate, then `reset()` | count=0, tradeableCount=0, all per-dealer flags cleared |
| `should_allow_resubmit_after_quote_expiry` | Dealer's quote expires, then fresh submission | New quote accepted as fresh entry |
| `should_not_update_tradeable_count_for_indicative_to_indicative_update` | Indicative quote replaced with indicative | tradeableCount remains 0 |
| `should_update_tradeable_count_on_indicative_to_tradeable_upgrade` | Dealer updates from QuoteType=0 to QuoteType=1 | tradeableCount == 1 |

---

### `QuoteTypeEnforcerTest`

**Tests:** `QuoteTypeEnforcer`
**Mocks:** `RfqCommand` (stubbed)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_return_present_quotetype_when_specified` | Command has quoteType=1 | Returns 1 |
| `should_return_default_when_quotetype_absent_and_not_required` | requireSpecification=false, default=TRADEABLE | Returns 1 |
| `should_return_indicative_default` | requireSpecification=false, default=INDICATIVE | Returns 0 |
| `should_reject_when_quotetype_absent_and_required` | requireSpecification=true | Returns -1 |
| `should_reject_invalid_quotetype_value` | Command has quoteType=99 | Returns -1 |
| `should_accept_quotetype_2_as_tradeable` | Command has quoteType=2 (RestrictedTradeable) | Returns 2 (treated same as 1) |
| `should_treat_explicit_value_over_default` | requireSpecification=false, default=INDICATIVE but command specifies quoteType=1 | Returns 1 |
| `should_allow_quotetype_0_explicitly` | Command has quoteType=0 | Returns 0 |

---

### `QuoteWindowManagerTest`

**Tests:** `QuoteWindowManager`
**Mocks:** `QuoteWindowStrategy` (stubbed), `RfqTimerCommandPublisher` (Mockito mock)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_schedule_timer_when_strategy_returns_finite_deadline` | `openWindow()`, strategy returns t+30s | `timerPublisher.scheduleWindowExpiry()` called with rfqId and deadline |
| `should_not_schedule_timer_when_strategy_returns_max_value` | Strategy returns Long.MAX_VALUE | scheduleWindowExpiry not called |
| `should_cap_deadline_at_max_timer_seconds` | Strategy returns t+999s, maxTimerSeconds=120 | Scheduled deadline <= now+120s |
| `should_delegate_on_quote_received_to_strategy` | `onQuoteReceived()` | Returns strategy's result |
| `should_accept_requester_expiry_within_max` | Strategy accepts requestedExpiry < maxDeadline | deadline == requestedExpiry |
| `should_cap_requester_expiry_to_max_timer` | requestedExpiry > maxDeadline | deadline capped at maxDeadline |

---

### `BestPriceStrategyTest`

**Tests:** `BestPriceStrategy`
**Mocks:** none (pure function, uses stub `Quote` objects)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rank_buy_rfq_by_ascending_ask_price` | Three quotes with different askPx | Lowest ask ranked first |
| `should_rank_sell_rfq_by_descending_bid_price` | Three quotes with different bidPx | Highest bid ranked first |
| `should_break_tie_by_submission_order_for_buy` | Two equal-ask quotes | Earlier index in input list ranked first |
| `should_break_tie_by_submission_order_for_sell` | Two equal-bid quotes | Earlier index in input list ranked first |
| `should_handle_single_quote_list` | One-element list | Returned unchanged |
| `should_handle_empty_list` | Zero-element list | Returns empty list without exception |

---

### `BestPriceAndSizeStrategyTest`

**Tests:** `BestPriceAndSizeStrategy`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rank_buy_rfq_price_first_then_size` | Same ask price, different qty | Larger qty ranked first when prices equal |
| `should_prefer_better_price_over_larger_size` | Quote A: lower ask but smaller qty; Quote B: higher ask but larger qty | Quote A ranked first |
| `should_rank_sell_rfq_by_bid_descending_then_size` | Same bid, different qty | Larger qty ranked first |
| `should_rank_sell_rfq_price_over_size` | B has higher bid/smaller qty; A has lower bid/larger qty | B ranked first |

---

### `WeightedStrategyTest`

**Tests:** `WeightedStrategy`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_rank_by_weighted_score_for_buy_rfq` | Two quotes, price dominates (priceWeight=1.0, sizeWeight=0.0) | Lower ask ranked first |
| `should_rank_by_weighted_score_with_mixed_weights` | priceWeight=0.5, sizeWeight=0.5 | Score = avg of normalized metrics |
| `should_invert_price_normalization_for_buy_rfq` | Lower ask -> higher normalized price score | Lower ask maps to score=1.0 |
| `should_not_divide_by_zero_when_all_prices_equal` | All quotes have identical askPx | No exception; ranked arbitrarily but stably |
| `should_handle_single_quote` | One-element list | Returned unchanged; no normalization arithmetic error |
| `should_weight_size_correctly` | sizeWeight=1.0, priceWeight=0.0 | Larger qty ranked first for both BUY and SELL |

---

### `RfqEngineDisclosureTest`

**Tests:** `RfqEngine`, `RfqProcessor` under each `RfqDisclosure` model (T-0313, RQ-13), with a `DealerPolicy` answering the model and the anonymous minimum
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `fullDisclosureNamesEachSideToTheOtherWhileQuotingAndOnTheFill` | `FULL_DISCLOSURE` | Invitation, quote shown and both fills carry the counterparty |
| `postTradeNamesNoOneWhileQuotingAndEachSideOnTheFill` | `POST_TRADE` | Only the fills carry the counterparty |
| `anonymousNamesNoOneOnAnyEvent` | `ANONYMOUS` | Every event's `counterpartyId` is 0 |
| `underFullDisclosureOnlyTheInvitationTheQuoteTheStatusAnswersAndTheFillsNameAnyone` | `FULL_DISCLOSURE`, every other event | No other event names anyone |
| `anAnonymousRequestReachingFewerFirmsThanItsMinimumIsRefused8` | Too few eligible dealer firms | QuoteRequestReject 658=8 |
| `anAnonymousRequestNamingFewerFirmsThanItsMinimumIsRefused` | Too few firms named | Refused, k the firms named |
| `theAnonymousMinimumDoesNotApplyUnderPostTrade` | `POST_TRADE` with a minimum | Opens |
| `anAnonymousListNamingTooFewFirmsIsRefusedAsAWhole` | List naming too few | The whole list refused |
| `aListWhoseLinesHaveDifferentModelsIsRefusedAsAWhole99` | Mixed models | 658=99 for the list |
| `anRfqKeepsTheModelItOpenedUnder` | Model changes while open | The open RFQ keeps its model |

---

### `DealerRouterTest`

**Tests:** `DealerRouter`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_return_per_instrument_dealer_list_when_configured` | Instrument with allowlist | Returns configured dealer array |
| `should_fallback_to_all_dealers_when_no_per_instrument_list` | Instrument with no configured list | Returns allDealers array |
| `should_return_empty_array_for_instrument_with_no_dealers_and_no_fallback` | allDealers is empty, no per-instrument | Returns empty array |

---

### `RfqProcessorPoolTest`

**Tests:** `RfqProcessorPool`
**Mocks:** none

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_have_all_processors_available_at_startup` | Pool of size 5 constructed | available() == 5 |
| `should_decrement_available_on_claim` | claim() called | available() decremented |
| `should_return_null_when_pool_exhausted` | claim() called maxConcurrentRfqs+1 times | Returns null on exhaustion |
| `should_increment_available_on_release` | Claim then release | available() back to original |
| `should_reuse_released_processor` | Claim, release, claim again | Same or another valid processor returned |
| `should_not_return_unreset_processor` | Processor returned to pool without reset() | Caller's responsibility; pool does not reset internally — documented behavior |

---

### `RfqTradeReporterTest`

**Tests:** `RfqTradeReporter`
**Mocks:** `sessionTransport` (Mockito mock)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_offer_fill_event_to_queue_on_trade` | fillEventQueue non-null, space available | offer() called; pool top decremented |
| `should_return_fill_event_to_pool_when_queue_full` | offer() returns false | Pool top restored; fillsDropped counter incremented |
| `should_not_access_queue_when_null` | fillEventQueue == null | No pool access; no queue interaction |
| `should_emit_last_trade_price_update_to_session_transport` | `reportTrade()` | sessionTransport.publish() called |
| `should_record_source_rfq_on_fill_event` | Fill event populated | source == 1 (RFQ) |
| `should_increment_drops_counter_when_pool_exhausted` | fillEventPoolTop == 0 | fillsDropped incremented; no exception |

---

### `RfqEngineTest`

**Tests:** `RfqEngine` (orchestration dispatch)
**Mocks:** `RfqProcessorPool` (Mockito), `RfqRegistry` (real), `RfqEventPublisher` (`CapturingRfqEventPublisher`)

| Method | Scenario | Validates |
|--------|----------|-----------|
| `should_claim_processor_and_register_on_quote_request` | Valid QUOTE_REQUEST command | Pool.claim() called; processor registered in registry |
| `should_reject_with_quota_exceeded_when_pool_exhausted` | Pool returns null | publishReject() called with "RFQ capacity exceeded" |
| `should_dispatch_quote_to_registered_processor` | QUOTE command with known rfqId | processor.onQuote() called |
| `should_reject_quote_for_unknown_rfq_id` | QUOTE command, rfqId not in registry | publishQuoteReject() called with "Unknown RFQ" |
| `should_auto_execute_on_window_close_in_auto_best_mode` | executionMode=AUTO_BEST, window closes immediately | autoExecuteBest() called; terminal processor released from pool |
| `should_release_processor_on_terminal_state` | Processor reaches EXECUTED | registry.remove() called; pool.release() called; processor.reset() called |
| `should_dispatch_timer_to_appropriate_processor` | TIMER_EXPIRY command, WINDOW_EXPIRED type | processor.onWindowExpired() called |

---

## Integration Tests

### `RfqLifecycleIntegrationTest`

**Scope:** Full `RfqEngine` with real collaborators: `RfqProcessorPool`, `RfqRegistry`, `QuoteCollector`, `QuoteSelector`, `DealerRouter`, `CapturingRfqEventPublisher`, `CapturingRfqTradeReporter`. No Spring context.
**Setup:** `RfqEngineWiring.withTimerWindow(30).withBestPriceSelection().build()`. Dealers resolved by `DealerRouter` pre-loaded with instrument-dealer map.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_complete_explicit_buy_rfq_full_lifecycle` | Multi-dealer, W-1 window, EXPLICIT mode | QuoteRequest -> OPEN; 3 dealer quotes; WINDOW_EXPIRED timer -> QUOTES_PRESENTED; HIT_LIFT -> EXECUTED; ExecutionReport to requester + winner; DONE_AWAY/Expired to losers |
| `should_expire_rfq_when_no_tradeable_quotes_at_window_close` | All quotes INDICATIVE, W-1 fires | OPEN -> EXPIRED; requester notified |
| `should_auto_execute_in_auto_best_mode` | W-2 (2 dealers), AUTO_BEST | Two TRADEABLE quotes arrive -> window closes -> best-ranked auto-executed; no QUOTES_PRESENTED entered |
| `should_handle_min_dealer_window_close` | W-2, minDealerCount=2 | Second TRADEABLE quote triggers early window close -> QUOTES_PRESENTED |
| `should_not_close_window_on_indicative_quotes_alone_in_w2` | W-2, only INDICATIVE quotes arrive | Window does not close early; timer fires -> EXPIRED |
| `should_complete_first_response_single_dealer_rfq` | W-4, single dealer | QuoteRequest with one dealer; dealer quotes -> immediate window close; QUOTES_PRESENTED; HIT_LIFT -> EXECUTED |
| `should_expire_on_w4_single_dealer_pass` | W-4, dealer sends PASS | OPEN -> EXPIRED immediately |
| `should_handle_requester_cancel_while_open` | QuoteCancel while OPEN | OPEN -> CANCELLED; all active-quote dealers notified |
| `should_handle_requester_cancel_while_quotes_presented` | QuoteCancel while QUOTES_PRESENTED | QUOTES_PRESENTED -> CANCELLED |
| `should_execute_non_best_quote_on_explicit_selection` | Requester selects second-ranked quote | Trade executes at selected quote's price (QP-3 freedom of choice) |
| `should_present_tradeable_quotes_before_indicative` | Mix of TRADEABLE and INDICATIVE | QuoteStatusReport events ordered: TRADEABLE first (QP-1) |
| `should_enforce_exact_quantity_matching` | EXACT policy, dealer quotes wrong qty | QuoteStatusReport Rejected |
| `should_execute_at_quoted_quantity_with_dealer_quantity_policy` | DEALER_QUANTITY, dealer under-quotes | Trade executes at dealer's quoted quantity |
| `should_cap_at_requested_quantity_with_minimum_policy` | MINIMUM, dealer over-quotes | Trade executes at requested quantity |
| `should_emit_trade_print_to_market_data_on_execution` | Any execution | CapturingRfqTradeReporter records one trade with correct instrumentId/price/qty |
| `should_not_update_clob_slot_after_rfq_trade` | RFQ executes on BOTH-mode instrument | LastTradePriceCache RFQ slot updated; CLOB slot unchanged |
| `should_handle_pool_exhaustion_rejection` | max-concurrent-rfqs active, new request | QuoteRequestReject with "RFQ capacity exceeded"; pool unchanged |
| `should_release_processor_back_to_pool_on_expiry` | RFQ reaches EXPIRED | Pool.available() incremented |
| `should_release_processor_back_to_pool_on_execution` | RFQ reaches EXECUTED | Pool.available() incremented |
| `should_send_rfq_acceptance_acknowledgement_to_requester` | QuoteRequest accepted | QuoteStatusReport QuoteStatus=16 (Active) emitted to requester immediately |
| `should_expire_rfq_eagerly_when_all_dealers_terminal` | All dealers PASSED before timer fires | RFQ immediately EXPIRED; no wait for timer |
| `should_reset_selection_timer_on_reentry_from_negotiating` | NEG mode; dealer responds; re-enters QUOTES_PRESENTED | Selection timer reset from re-entry moment (not resumed) |
| `should_handle_per_quote_validuntiltime_expiry` | Quote with ValidUntilTime < window close | QUOTE_EXPIRED timer fires; dealer notified; RFQ continues if other quotes exist |
| `should_expire_rfq_when_all_tradeable_quotes_expire_individually` | All TRADEABLE quotes expire via per-quote timer | RFQ -> EXPIRED after last expiry |
| `should_cover_targeted_dealer_without_state_change` | Requester sends COVER | Targeted dealer receives informational QuoteStatusReport; RFQ remains QUOTES_PRESENTED |

---

### `RfqNegotiationIntegrationTest`

**Scope:** `RfqEngine` with negotiation enabled (`allowNegotiation=true`). Uses `RfqEngineWiring.withNegotiationEnabled()`.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_complete_full_negotiation_flow` | COUNTER -> dealer updates -> HIT_LIFT | QUOTES_PRESENTED -> NEGOTIATING -> QUOTES_PRESENTED -> EXECUTED; full event sequence verified |
| `should_reject_counter_while_negotiating` | Second COUNTER while already NEGOTIATING | BusinessMessageReject; state == NEGOTIATING |
| `should_execute_against_third_dealer_while_negotiating` | HIT_LIFT against non-counter dealer | NEGOTIATING -> EXECUTED; counter dealer receives QuoteStatusReport |
| `should_cancel_rfq_from_negotiating_state` | QuoteCancel while NEGOTIATING | NEGOTIATING -> CANCELLED; all dealers notified |
| `should_handle_negotiation_timeout_with_quotes_remaining` | Negotiation timer fires, other quotes active | NEGOTIATING -> QUOTES_PRESENTED; requester notified of timeout |
| `should_expire_rfq_on_negotiation_timeout_no_quotes` | Negotiation timer fires, no other quotes | NEGOTIATING -> EXPIRED |
| `should_expire_rfq_on_window_timer_while_negotiating` | Window timer fires while NEGOTIATING | NEGOTIATING -> EXPIRED unconditionally (even if neg timer not yet fired) |
| `should_reject_cover_while_negotiating` | COVER command in NEGOTIATING state | BusinessMessageReject; state unchanged |

*As built (T-0357):* `RfqEngineCounterTest` covers negotiation in place of these planned cases, to the
behaviour built (Feature 011 design "Counters"): a second counter is refused by QuoteStatusReport 5, not
BusinessMessageReject; a requester's QuoteCancel is refused (ADR 047), so the RFQ is cancelled by a pass;
the negotiation timeout ends the counter and the quote stands, so it never expires the RFQ; and the
window timer while negotiating closes quoting and leaves the RFQ negotiating.

*As built (T-0312):* `RfqEngineTwoWayTest` (a journal-backed publisher, like `RfqEngineCounterTest`)
covers two-way requests and size disclosure: each side of a two-way acceptance, a hit or counter naming
no side, the refusal's side, a two-way counter's one price, AUTO_BEST's refusal, invitations flagged
hidden, a sizeless quote and a stated one under hidden size, the stated sizes restated, a restart's
partial record. `TestRfqCommand.hitLift(rfqId, requester, quoteId, fixSide)` names a hit's side.

---

### `RfqDisconnectIntegrationTest`

**Scope:** `RfqEngine` with disconnect handlers. Simulates `onDealerWithdrawAll()` and requester cancel command.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_cancel_rfq_on_requester_disconnect` | `onRequesterCancel()` called for active RFQ | OPEN/QUOTES_PRESENTED/NEGOTIATING -> CANCELLED; all active-quote dealers notified |
| `should_withdraw_dealer_quotes_on_cod_true` | `onDealerWithdrawAll(dealerSid)`, CoD=true | All quotes from dealer marked WITHDRAWN; other dealers' quotes unaffected |
| `should_expire_rfq_when_sole_tradeable_dealer_disconnects_in_quotes_presented` | CoD=true, one dealer, QUOTES_PRESENTED | QUOTES_PRESENTED -> EXPIRED |
| `should_allow_remaining_quotes_when_one_dealer_disconnects` | CoD=true, multiple dealers, one disconnects | Remaining TRADEABLE quotes still eligible; HIT_LIFT succeeds |
| `should_not_expire_rfq_in_open_when_dealer_disconnects_cod_true` | CoD=true, dealer disconnects in OPEN | Window continues; other dealers may still quote |
| `should_return_to_quotes_presented_when_counter_dealer_disconnects_cod_true` | Counter dealer disconnects in NEGOTIATING, other quotes remain | NEGOTIATING -> QUOTES_PRESENTED |
| `should_expire_on_counter_dealer_disconnect_no_other_quotes` | Counter dealer disconnects in NEGOTIATING, no other quotes | NEGOTIATING -> EXPIRED |

---

### `RfqConfigValidationTest`

**Scope:** Tests for `MarketConfigValidator` startup checks related to RFQ configuration. Uses directly constructed `MarketProperties` objects.

| Method | Scenario | End-to-End Flow |
|--------|----------|----------------|
| `should_fail_startup_when_auto_best_with_indicative_default` | `AUTO_BEST` + `quote-type.default-value=INDICATIVE` | Config validation throws FATAL with exact error message text |
| `should_fail_startup_when_auto_best_with_negotiation_enabled` | `AUTO_BEST` + `allow-negotiation=true` | Config validation throws FATAL |
| `should_fail_startup_when_auto_best_with_requester_close_window` | `AUTO_BEST` + any instrument using `REQUESTER_CLOSE` | Config validation throws FATAL |
| `should_warn_but_not_fail_done_away_false_with_multi_dealer` | `dealer-feedback=NONE` (T-0314; was `done-away-notification=false`), multi-dealer instrument | WARN logged; validation succeeds |
| `should_warn_but_not_fail_auto_best_with_dealer_quantity` | `AUTO_BEST` + `DEALER_QUANTITY` | WARN logged; validation succeeds |
| `should_detect_requester_close_in_per_instrument_override` | Global strategy is TIMER, one instrument overrides to REQUESTER_CLOSE, mode=AUTO_BEST | FATAL; validator scans per-instrument overrides |

---

## Performance Tests (JMH)

### `RfqEngineAllocationBenchmark`

**Target:** `RfqEngine.onCommand()` hot path (claim processor, open RFQ, process quote, close window, execute trade, release processor)
**Metric:** Allocations per RFQ command (using JVM `-XX:+PrintGCDetails` or `jol` instrumentation in benchmark); throughput (ops/sec)
**Baseline:** Zero heap allocations per `RfqCommand` in Topology B/C simulation; >200,000 RFQ round-trips/second (end-to-end open→quote→execute) on a single thread

| Benchmark Method | What It Measures |
|-----------------|-----------------|
| `benchmarkSingleDealerRfqRoundTrip` | NEW_RFQ, one QUOTE, WINDOW_EXPIRED, HIT_LIFT — full processor lifecycle on a single pool instance |
| `benchmarkQuoteCollectorAddReplace` | `QuoteCollector.addOrReplace()` hot path for 10 dealers per RFQ session |
| `benchmarkQuoteSelectorRankTenQuotes` | `QuoteSelector.selectAndRank()` across 10 TRADEABLE quotes using BestPriceStrategy |

**Setup notes:**
- Pool pre-warmed to full capacity before benchmark loop
- `RfqProcessorPool` size = benchmark iteration count to prevent pool exhaustion from masking the allocation-free path
- JMH mode: `Throughput`; forks: 3; warmup iterations: 5; measurement iterations: 10
- `@Param` for strategy: `BEST_PRICE`, `BEST_PRICE_AND_SIZE`, `WEIGHTED` to compare strategy overhead

---

## Acceptance Criteria Coverage

| AC ID | Test Class | Test Method(s) | Notes |
|-------|-----------|----------------|-------|
| AC-RFQ-01 | `RfqEngineTest` | `should_reject_order_mode_instrument_quote_request` | Validated through instrument TradingMode check; mock InstrumentRegistry |
| AC-RFQ-02 | `RfqEngineTest` | `should_claim_processor_and_register_on_quote_request` | State == OPEN |
| AC-RFQ-03 | `RfqEngineTest` | `should_reject_dealer_participant_quote_request` | Role enforcement in FIXTranslator (session layer); noted as cross-module boundary |
| AC-RFQ-04 | `RfqProcessorTest` | `should_reject_quote_from_non_dealer_participant` | Role enforcement; mock RfqCommand with REQUESTER sessionId |
| AC-RFQ-05 | `RfqLifecycleIntegrationTest` | `should_reject_quote_from_dealer_not_in_per_instrument_allowlist` | DealerRouter returns empty allowlist; event captured |
| AC-RFQ-06 | `RfqProcessorTest` | `should_accept_quote_when_rfq_is_open` | QuoteStatus=0 accepted |
| AC-RFQ-07 | `RfqProcessorTest` | `should_reject_quote_when_rfq_is_not_open` | QuoteStatus=5, QuoteRejectReason=4 |
| AC-RFQ-08 | — | — | Integration test for dual FIX acceptors; covered in market-session module tests; gap noted |
| AC-RFQ-09 | `RfqLifecycleIntegrationTest` | `should_complete_explicit_buy_rfq_full_lifecycle` | Timer fires; quotes presented |
| AC-RFQ-10 | `QuoteWindowManagerTest` | `should_accept_requester_expiry_within_max` | Requester ExpireTime override |
| AC-RFQ-11 | `QuoteWindowManagerTest` | `should_cap_requester_expiry_to_max_timer` | Capped at max-timer-seconds |
| AC-RFQ-12 | `RfqLifecycleIntegrationTest` | `should_handle_min_dealer_window_close`, `should_not_close_window_on_indicative_quotes_alone_in_w2` | W-2 full flow |
| AC-RFQ-13 | `RfqLifecycleIntegrationTest` | `should_handle_requester_cancel_while_open` (W-3 variant) | W-3 stays open; QuoteCancel closes it |
| AC-RFQ-14 | `RfqLifecycleIntegrationTest` | `should_complete_first_response_single_dealer_rfq` | W-4 closes on first response |
| AC-RFQ-15 | `QuoteCollectorTest` | `should_replace_quote_when_update_allowed` | Second quote replaces first |
| AC-RFQ-16 | `QuoteCollectorTest` | `should_reject_duplicate_when_update_not_allowed` | Rejection |
| AC-RFQ-17 | `RfqProcessorTest` | `should_withdraw_dealer_quotes_on_dealer_disconnect_cod_enabled` (via QuoteCancel command) | WITHDRAWN state; QuoteStatusReport |
| AC-RFQ-18 | `QuoteCollectorTest` | `should_mark_dealer_as_passed` | PASSED; `passByDealer` |
| AC-RFQ-19 | `QuoteCollectorTest` | `should_reject_quote_from_passed_dealer` | Rejected |
| AC-RFQ-20 | `RfqLifecycleIntegrationTest` | `should_expire_rfq_when_no_tradeable_quotes_at_window_close` | EXPIRED |
| AC-RFQ-21 | `QuoteTypeEnforcerTest` | `should_reject_when_quotetype_absent_and_required` | Returns -1; rejection propagates |
| AC-RFQ-22 | `QuoteTypeEnforcerTest` | `should_return_default_when_quotetype_absent_and_not_required` (TRADEABLE) | Returns 1 |
| AC-RFQ-23 | `QuoteTypeEnforcerTest` | `should_return_indicative_default` | Returns 0 |
| AC-RFQ-24 | `RfqProcessorTest` | `should_reject_hitleft_on_indicative_quote` | Rejection |
| AC-RFQ-25 | `QuoteSelectorTest` | `should_present_tradeable_before_indicative` | Ranking order |
| AC-RFQ-26 | `RfqProcessorTest` | `should_accept_quote_with_valid_until_le_window_close` | Quote accepted |
| AC-RFQ-27 | `RfqProcessorTest` | `should_reject_quote_with_valid_until_exceeding_window_close` | Quote rejected |
| AC-RFQ-28 | `RfqLifecycleIntegrationTest` | `should_handle_per_quote_validuntiltime_expiry` | Dealer notified |
| AC-RFQ-29 | `RfqLifecycleIntegrationTest` | `should_expire_rfq_when_all_tradeable_quotes_expire_individually` | EXPIRED |
| AC-RFQ-30 | `BestPriceStrategyTest` | `should_rank_buy_rfq_by_ascending_ask_price` | Lower ask wins |
| AC-RFQ-31 | `RfqEngineDisclosureTest` | `anonymousNamesNoOneOnAnyEvent` | No event names the other side |
| AC-RFQ-32 | `RfqEngineDisclosureTest` | `postTradeNamesNoOneWhileQuotingAndEachSideOnTheFill` | Named on the fills only |
| AC-RFQ-33 | `RfqLifecycleIntegrationTest` | `should_complete_explicit_buy_rfq_full_lifecycle` | ExecutionReport to both |
| AC-RFQ-34 | `RfqProcessorTest` | `should_reject_hitleft_on_withdrawn_quote` | Rejection |
| AC-RFQ-35 | `RfqLifecycleIntegrationTest` | `should_auto_execute_in_auto_best_mode` | Top-ranked auto-executed |
| AC-RFQ-36 | `RfqLifecycleIntegrationTest` | `should_handle_per_quote_validuntiltime_expiry` + `done_away=true` variant | DONE_AWAY to non-selected |
| AC-RFQ-37 | `RfqLifecycleIntegrationTest` | `should_complete_explicit_buy_rfq_full_lifecycle` (default done-away=false) | QuoteStatusReport Expired to non-selected |
| AC-RFQ-38 | `RfqProcessorTest` | `should_notify_done_away_to_non_winning_dealers` | Winner excluded from DONE_AWAY list |
| AC-RFQ-39 | `RfqLifecycleIntegrationTest` | `should_handle_requester_cancel_while_open` (PASS variant) | CANCELLED; dealers notified |
| AC-RFQ-40 | `RfqLifecycleIntegrationTest` | `should_handle_requester_cancel_while_open` | CANCELLED immediately |
| AC-RFQ-41 | `RfqLifecycleIntegrationTest` | `should_handle_requester_cancel_while_quotes_presented` | CANCELLED |
| AC-RFQ-42 | `RfqLifecycleIntegrationTest` | `should_cover_targeted_dealer_without_state_change` | QUOTES_PRESENTED unchanged |
| AC-RFQ-43 | `RfqNegotiationIntegrationTest` | `should_complete_full_negotiation_flow` | Full COUNTER cycle |
| AC-RFQ-44 | `RfqProcessorTest` | `should_reject_second_counter_to_same_dealer` | Rejected |
| AC-RFQ-45 | `RfqNegotiationIntegrationTest` | `should_expire_rfq_on_negotiation_timeout_no_quotes` | EXPIRED |
| AC-RFQ-46 | `RfqLifecycleIntegrationTest` | `should_emit_trade_print_to_market_data_on_execution` | Trade event emitted |
| AC-RFQ-47 | `RfqProcessorTest` / `RfqLifecycleIntegrationTest` | `should_not_update_clob_slot_after_rfq_trade` | CLOB slot unchanged |
| AC-RFQ-48 | `RfqLifecycleIntegrationTest` | `should_not_update_clob_slot_after_rfq_trade` | Order book untouched |
| AC-RFQ-49 | `RfqLifecycleIntegrationTest` | `should_execute_non_best_quote_on_explicit_selection` | Non-best quote accepted |
| AC-RFQ-50 | `RfqLifecycleIntegrationTest` | `should_expire_on_w4_single_dealer_pass` | EXPIRED on PASS |
| AC-RFQ-51 | `RfqNegotiationIntegrationTest` | `should_execute_against_third_dealer_while_negotiating` | EXECUTED; counter dealer notified |
| AC-RFQ-52 | `RfqNegotiationIntegrationTest` | `should_cancel_rfq_from_negotiating_state` | CANCELLED |
| AC-RFQ-53 | `RfqProcessorTest` | `should_cancel_on_requester_pass` | CANCELLED from NEGOTIATING |
| AC-RFQ-54 | `RfqNegotiationIntegrationTest` | `should_expire_rfq_on_negotiation_timeout_no_quotes` | EXPIRED |
| AC-RFQ-54a | `RfqNegotiationIntegrationTest` | `should_handle_negotiation_timeout_with_quotes_remaining` | QUOTES_PRESENTED |
| AC-RFQ-55 | `RfqNegotiationIntegrationTest` | `should_expire_rfq_on_window_timer_while_negotiating` | EXPIRED |
| AC-RFQ-56 | `RfqProcessorTest` | `should_reject_quote_when_rfq_is_not_open` (NEGOTIATING with expired timer) | Rejected |
| AC-RFQ-57 | `RfqLifecycleIntegrationTest` | `should_expire_rfq_on_selection_timeout` (via `RfqProcessorTest.should_expire_rfq_on_selection_timeout`) | EXPIRED; text matches |
| AC-RFQ-58 | `RfqProcessorTest` | `should_be_idempotent_when_selection_timeout_not_in_quotes_presented` | No timer armed; no spurious EXPIRED |
| AC-RFQ-59 | `RfqDisconnectIntegrationTest` | `should_cancel_rfq_on_requester_disconnect` | CANCELLED |
| AC-RFQ-60 | `RfqDisconnectIntegrationTest` | `should_withdraw_dealer_quotes_on_cod_true` | Withdrawn; QuoteStatusReport stored |
| AC-RFQ-61 | `RfqDisconnectIntegrationTest` | `should_expire_rfq_when_sole_tradeable_dealer_disconnects_in_quotes_presented` | EXPIRED |
| AC-RFQ-62 | `RfqDisconnectIntegrationTest` | `should_allow_remaining_quotes_when_one_dealer_disconnects` | Remaining quotes executable |
| AC-RFQ-63 | `RfqDisconnectIntegrationTest` | `should_not_expire_rfq_in_open_when_dealer_disconnects_cod_true` + CoD=false variant | Quote survives; HIT_LIFT succeeds |
| AC-RFQ-64 | `RfqDisconnectIntegrationTest` | `should_return_to_quotes_presented_when_counter_dealer_disconnects_cod_true` | QUOTES_PRESENTED |
| AC-RFQ-65 | `RfqDisconnectIntegrationTest` | `should_expire_on_counter_dealer_disconnect_no_other_quotes` | EXPIRED via neg timer |
| AC-RFQ-66 | — | — | PendingWithdrawAll Logon gating is in market-session; gap noted |
| AC-RFQ-67 | — | — | FIX ResendRequest delivery is in market-session; gap noted |
| AC-RFQ-68 | `RfqProcessorTest` | `should_not_gate_logon_on_cod_false` | No PendingWithdrawAll created |
| AC-RFQ-69 | `RfqProcessorTest` | `should_be_idempotent_when_window_expired_received_not_in_open` | No duplicate transitions |
| AC-RFQ-70 | `RfqEngineTest` | `should_reject_unsupported_quote_resp_type_3` | BusinessMessageReject (session layer check; engine test validates command not forwarded) |
| AC-RFQ-71 | `RfqEngineTest` | `should_reject_unsupported_quote_resp_type_7` | BusinessMessageReject |
| AC-RFQ-72 | `RfqEngineTest` | `should_reject_inbound_done_away_quote_resp_type_5` | BusinessMessageReject |
| AC-RFQ-73 | `RfqNegotiationIntegrationTest` | `should_reject_counter_while_negotiating` | BusinessMessageReject |
| AC-RFQ-74 | `RfqProcessorTest` | `should_enforce_exact_quantity_matching` | QuoteStatusReport rejected |
| AC-RFQ-75 | `RfqLifecycleIntegrationTest` | `should_enforce_exact_quantity_matching` (passing case) | Quote accepted |
| AC-RFQ-76 | `RfqLifecycleIntegrationTest` | `should_execute_at_quoted_quantity_with_dealer_quantity_policy` (under) | Executes at dealer qty |
| AC-RFQ-77 | `RfqLifecycleIntegrationTest` | `should_execute_at_quoted_quantity_with_dealer_quantity_policy` (over) | Executes at dealer qty |
| AC-RFQ-78 | `RfqLifecycleIntegrationTest` | `should_cap_at_requested_quantity_with_minimum_policy` | Capped |
| AC-RFQ-79 | `RfqLifecycleIntegrationTest` | `should_cap_at_requested_quantity_with_minimum_policy` (under case) | Executes at dealer qty |
| AC-RFQ-80 | `RfqLifecycleIntegrationTest` | `should_auto_execute_in_auto_best_mode` with MINIMUM policy variant | min(quotedQty, requestedQty) |
| AC-RFQ-81 | `RfqProcessorTest` | `should_reject_hitleft_when_rfq_is_open` (W-1) | BusinessMessageReject |
| AC-RFQ-82 | `RfqProcessorTest` | `should_reject_hitleft_when_rfq_is_open` (W-2) | BusinessMessageReject |
| AC-RFQ-83 | `RfqProcessorTest` | `should_reject_hitleft_when_rfq_is_open` (W-4) | BusinessMessageReject |
| AC-RFQ-84 | `RfqProcessorTest` | `should_reject_counter_while_open_in_w1_strategy` | BusinessMessageReject |
| AC-RFQ-85 | `RfqProcessorTest` | `should_reject_quote_when_rfq_is_not_open` (QUOTES_PRESENTED, update) | QuoteRequestReject |
| AC-RFQ-86 | `RfqProcessorTest` | `should_reject_quote_when_rfq_is_not_open` (QUOTES_PRESENTED, new) | QuoteRequestReject |
| AC-RFQ-87 | `RfqEngineTest` | `should_reject_with_quota_exceeded_when_pool_exhausted` | Exact text "RFQ capacity exceeded" |
| AC-RFQ-88 | `RfqConfigValidationTest` | `should_fail_startup_when_auto_best_with_indicative_default` | FATAL at startup |
| AC-RFQ-89 | `RfqConfigValidationTest` | `should_warn_but_not_fail_done_away_false_with_multi_dealer` | WARN logged; no failure |
| AC-RFQ-90 | `RfqConfigValidationTest` | `should_warn_but_not_fail_auto_best_with_dealer_quantity` | WARN logged; no failure |

---

## Test Configuration

```yaml
# src/test/resources/application-test.yml (used by integration tests via @ActiveProfiles("test"))
market:
  rfq:
    enabled: true
    max-concurrent-rfqs: 32        # small pool for exhaustion testing
    max-dealers: 8
    quote-window:
      default-type: TIMER
      timer-seconds: 30
      max-timer-seconds: 120
      min-dealer-count: 2
    quote-type:
      require-dealer-specification: false
      default: TRADEABLE
    quote-selection:
      strategy: BEST_PRICE
    anonymization:
      strategy: ANONYMOUS
    execution-mode: EXPLICIT
    allow-dealer-quote-update: true
    allow-negotiation: false
    selection-timeout-seconds: 0
    negotiation-timeout-seconds: 0
    dealer-feedback: TRADED_AWAY
    show-size-to-dealers: true
  instruments:
    - id: 1
      symbol: AAPL
      trading-mode: BOTH
      rfq:
        dealers:
          - DEALER_A
          - DEALER_B
          - DEALER_C
    - id: 2
      symbol: MSFT
      trading-mode: RFQ
```

### JUnit 5 Tags

```java
// Applied at class level to enable selective execution
@Tag("unit")        // RfqProcessorTest, QuoteCollectorTest, strategy tests, etc.
@Tag("integration") // RfqLifecycleIntegrationTest, RfqNegotiationIntegrationTest, etc.
@Tag("perf")        // RfqEngineAllocationBenchmark (excluded from standard CI)
```

Maven Surefire / Failsafe configuration:
- `mvn test` — runs `@Tag("unit")` and `@Tag("integration")` only
- `mvn test -Dgroups=unit` — unit tests only
- JMH benchmarks run separately: `java -jar market-rfq/target/benchmarks.jar -f 3 -wi 5 -i 10`

---

## Gaps and Risks

| Gap | AC IDs Affected | Mitigation |
|-----|----------------|-----------|
| **FIX session layer boundary (AC-RFQ-03, AC-RFQ-04, AC-RFQ-08, AC-RFQ-66, AC-RFQ-67):** Participant role enforcement (`REQUESTER`/`DEALER`) and dual-port acceptor behavior live in `market-session`'s `FIXTranslator` and `MarketAcceptor`, not in `market-rfq`. These ACs cannot be satisfied by `market-rfq` unit tests alone. | AC-RFQ-03, AC-RFQ-04, AC-RFQ-08, AC-RFQ-66, AC-RFQ-67 | Covered by `market-session` test design (separate test design document). Cross-module integration tests in `market-app` tests verify the full FIX-to-RFQ-engine path. |
| **Timer wall-clock dependency:** `QuoteWindowManager.openWindow()` and `TimerWindowStrategy.onRfqOpened()` call `System.currentTimeMillis()` internally. Unit tests that assert absolute deadline values will be flaky unless a `Clock` abstraction is injected. | AC-RFQ-09, AC-RFQ-10, AC-RFQ-11 | `QuoteWindowManager` and timer strategies should accept a `java.time.Clock` (or a `LongSupplier` for `currentTimeMillis()`) for testability. Until that refactor is done, integration timer tests should use a generous tolerance window (e.g., ±500 ms) and assert relative ordering rather than absolute timestamps. |
| **HA / standby replay (RH-01 through RH-12):** Standby log tailing, timer promotion on failover, and lease acquisition behavior require Chronicle Queue and etcd in the test environment. | AC implied by RH rules | These are out of scope for `market-rfq` unit and integration tests. They belong in a Topology B/C system test harness. `RfqTimerStateTrackerTest` covers the standby timer-recording logic in isolation; the promotion flush is covered by `should_flush_pending_timers_to_sequencer_on_acquisition`. Full HA flows are deferred to integration suite. |
| **W-3 (RequesterControlledStrategy) closing mechanics:** W-3's window is controlled by the requester's `QuoteResponse`, which arrives as a command rather than a timer. Ensuring the window does not close on quote receipt requires a dedicated test that `onQuoteReceived()` never returns true in `RequesterControlledStrategy`. | AC-RFQ-13 | Covered by `RequesterControlledStrategyTest.should_never_close_on_quote_receipt`; the integration test `should_handle_requester_cancel_while_open` (W-3 variant) exercises the full flow. |
| **`QuoteCollector.dealerToIndex` sparse array (size 65536):** The parallel array `dealerToIndex[65536]` means the reset loop must zero all used indices efficiently. If reset() misses a slot, a subsequent RFQ session could see stale dealer state. The test `QuoteCollectorTest.should_reset_all_state` validates this, but a longer test with many sequential RFQ sessions (pool exhaustion and release cycle) would add confidence. | Allocation invariant (N-10) | Add a parametrized test that runs 200 sequential open/close/reset cycles on the same `QuoteCollector`, asserting all fields are clean at the start of each cycle. |
| **`BEST_PRICE_AND_SIZE` effective-qty with `MINIMUM` policy:** The ranking must use capped quantity (`min(quotedQty, requestedQty)`) when `quantity-matching=MINIMUM`. This interaction between `QuoteSelector`/`BestPriceAndSizeStrategy` and the quantity-matching policy is not fully tested by either class's unit tests alone. | AC-RFQ-78, AC-RFQ-80 | Add a dedicated integration test `should_rank_with_minimum_policy_effective_qty_in_best_price_and_size` that exercises this interaction. |
