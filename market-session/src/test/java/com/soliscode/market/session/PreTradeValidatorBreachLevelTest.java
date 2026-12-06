/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587 (ADR 059, section 5): step 0's lookup of the firm's breach level, for a new order, a
/// replace, a cancel and an RFQ party.
@Tag("unit")
class PreTradeValidatorBreachLevelTest {

    private static final int FIRM = 7;

    private KillSwitchRegistry killSwitches;
    private LogBlocks blocks;
    private PreTradeValidator validator;
    private final AtomicLong now = new AtomicLong(1_000_000L);

    @BeforeEach
    void setUp() {
        killSwitches = new KillSwitchRegistry();
        blocks = killSwitches.logBlocks();
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(new Instrument(1, "AAPL", 100, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(2, "BOND", 100, 0, 0, 1, 0, TradingMode.RFQ,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        SessionRegistry sessions = new SessionRegistry();
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache states = new SessionTradingStateCache();
        states.setState(1, TradingState.CONTINUOUS);
        states.setState(2, TradingState.CONTINUOUS);
        sessions.register(new SessionRegistry.SessionInfo("SENDER", "TARGET", 1,
                SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessions.bindSessionId(1, sessions.get("SENDER", "TARGET"));
        validator = new PreTradeValidator(instruments, new LastTradePriceCache(16), new BestPriceCache(16), market,
                states, sessions, killSwitches, new InMemoryMembershipService(),
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                60_000L, 5_000L, 10_000);
        validator.breachLevels().setClock(now::get);
    }

    private static OrderContext order(final int firmId) {
        return new OrderContext((1L << 48) | 1L, "ORD-001", 1, 1,
                0, 0, 0, 10000L, 100L, 0L, 0L, 0, firmId, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
    }

    private @Nullable String request(final String msgType) {
        return validator.validate(order(FIRM), 1, null, msgType, FIRM, "SENDER", 0, System.currentTimeMillis());
    }

    private void level(final int shard, final BreachLimit limit, final BreachAction action, final long gap) {
        blocks.breach(shard, FIRM, limit, action == BreachAction.NONE ? 0L : 1L, action, gap, 0L, 0L, 10L);
    }

    @Test
    void noLevelAndAlertPassEverything() {
        assertThat(request("D")).isNull();
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.ALERT, 0L);
        assertThat(request("D")).isNull();
        assertThat(request("G")).isNull();
        assertThat(request("F")).isNull();
    }

    @Test
    void rejectNewRefusesNewOrdersAndReplacesButNotCancels() {
        level(1, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.REJECT_NEW, 0L);
        assertThat(request("D")).isEqualTo("Breach level: firm 7: new orders refused");
        assertThat(request("G")).isEqualTo("Breach level: firm 7: new orders refused");
        assertThat(request("F")).isNull();
        assertThat(validator.breachCancelStep(FIRM)).isNull();
        assertThat(blocks.refusedCount(BreachAction.REJECT_NEW)).isEqualTo(2L);
    }

    @Test
    void cancelAllRefusesAsRejectNew() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL, 0L);
        assertThat(request("D")).isEqualTo("Breach level: firm 7: new orders refused");
        assertThat(request("G")).isEqualTo("Breach level: firm 7: new orders refused");
        assertThat(request("F")).isNull();
        assertThat(ValidationCauses.infer(request("D"))).isEqualTo(com.soliscode.market.api.RejectCause.BREACH_LEVEL);
    }

    @Test
    void haltRefusesEveryRequestCancelsIncluded() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 0L);
        assertThat(request("D")).isEqualTo("Breach level: firm 7 halted");
        assertThat(request("G")).isEqualTo("Breach level: firm 7 halted");
        assertThat(request("F")).isEqualTo("Breach level: firm 7 halted");
        assertThat(validator.breachCancelStep(FIRM)).isEqualTo("Breach level: firm 7 halted");
        assertThat(blocks.refusedCount(BreachAction.HALT)).isEqualTo(4L);
    }

    @Test
    void aHaltedFirmsCancelIsRefusedWithCxlRejReason99() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 0L);
        MutableOrderContext ctx = new MutableOrderContext(order(FIRM), "AAPL", null);
        List<String> rejects = new ArrayList<>();
        RejectSink sink = new RejectSink() {
            @Override public void rejectOrder(final long orderId, final String reason) { }
            @Override public void rejectCancel(final String reason) { }
            @Override public void rejectCancel(final int code, final @Nullable MutableOrderContext o,
                    final String reason) {
                rejects.add(code + " " + reason);
            }
        };
        assertThat(validator.haltedCancelRefused(ctx, sink)).isTrue();
        assertThat(rejects).containsExactly(OeCodes.CXL_REJ_OTHER + " Breach level: firm 7 halted");

        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.REJECT_NEW, 0L);
        assertThat(validator.haltedCancelRefused(ctx, sink)).isFalse();
    }

    @Test
    void aKillSwitchIsCheckedBeforeTheLevel() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 0L);
        killSwitches.blockFirm(FIRM);
        assertThat(request("D")).startsWith("Kill switch");
    }

    @Test
    void throttleRefusesARequestWithinTheGapAfterTheLastAdmittedOne() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 300L);
        level(1, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.THROTTLE, 1_000L); // the largest gap
        assertThat(request("D")).isNull();
        now.addAndGet(999L);
        assertThat(request("D")).isEqualTo("Breach level: firm 7 throttled");
        assertThat(request("G")).isEqualTo("Breach level: firm 7 throttled");
        assertThat(request("F")).as("a cancel is not throttled").isNull();
        now.addAndGet(1L);
        assertThat(request("G")).as("a refused request does not move the last time").isNull();
        now.addAndGet(500L);
        assertThat(request("D")).isEqualTo("Breach level: firm 7 throttled");
        assertThat(blocks.refusedCount(BreachAction.THROTTLE)).isEqualTo(3L);
    }

    @Test
    void aThrottledRequestRefusedByALaterCheckIsNotAdmitted() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 1_000L);
        OrderContext badPrice = new OrderContext((1L << 48) | 2L, "ORD-002", 1, 1,
                0, 0, 0, -5L, 100L, 0L, 0L, 0, FIRM, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(validator.validate(badPrice, 1, null, "D", FIRM, "SENDER", 0, System.currentTimeMillis()))
                .isNotNull().doesNotStartWith(BreachLevelStep.TEXT_PREFIX);
        now.addAndGet(10L);
        assertThat(request("D")).isNull();
    }

    @Test
    void aThrottledRequestThatCannotBeDispatchedLeavesTheLastTimeAsItWas() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 1_000L);
        assertThat(request("D")).isNull();
        validator.notDispatched(); // the first admitted request's dispatch failed: no last time
        now.addAndGet(10L);
        assertThat(request("D")).as("its retry is not throttled").isNull();
        now.addAndGet(1_000L);
        assertThat(request("D")).isNull(); // admitted and dispatched: its time is the firm's last
        now.addAndGet(1_000L);
        assertThat(request("D")).isNull();
        validator.notDispatched(); // put back to the dispatched one's time
        validator.notDispatched(); // a second call does nothing
        now.addAndGet(10L);
        assertThat(request("D")).as("the retry is past the gap after the last dispatched one").isNull();
        now.addAndGet(10L);
        assertThat(request("D")).isEqualTo("Breach level: firm 7 throttled");
    }

    @Test
    void notDispatchedAfterTheNextCheckChangesNothing() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 1_000L);
        assertThat(request("D")).isNull();
        assertThat(validator.breachCancelStep(FIRM)).isNull(); // the next check
        validator.notDispatched();
        now.addAndGet(10L);
        assertThat(request("D")).isEqualTo("Breach level: firm 7 throttled");
    }

    @Test
    void anRfqPartyIsRefusedFromRejectNew() {
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 1_000L);
        assertThat(validator.validateRfqParty(1, FIRM, 0)).isNull();
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.REJECT_NEW, 0L);
        assertThat(validator.validateRfqParty(1, FIRM, 0)).isEqualTo("Breach level: firm 7: new orders refused");
        assertThat(validator.validateRfqQuoteRequest(2, 1, FIRM, 0))
                .isEqualTo("Breach level: firm 7: new orders refused");
        level(0, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 0L);
        assertThat(validator.validateRfqParty(1, FIRM, 0)).isEqualTo("Breach level: firm 7 halted");
        assertThat(validator.validateRfqParty(1, 8, 0)).as("another firm").isNull();
    }
}
