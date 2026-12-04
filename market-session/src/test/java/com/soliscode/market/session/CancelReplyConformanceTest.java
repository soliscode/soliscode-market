/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0214 — FIX 4.4 conformance of the venue's replies to cancel and cancel/replace requests:
/// the reason code and order each reject cause carries, the content of the
/// `OrderCancelReject`, and `OrigClOrdID` on the confirmation of a requested cancel but not on
/// an unsolicited one.
@Tag("unit")
class CancelReplyConformanceTest {

    private static final long ORDER_ID = (1L << 48) | 9L;

    private OrderContextStore orderContextStore;
    private ArtioFixTranslator translator;
    private ArtioExecutionReportBuilder builder;
    private MarketStateManager marketState;
    private final List<CancelReject> cancelRejects = new ArrayList<>();
    private long seqNo = 1;
    /// Length of the message last built by [#message].
    private int lastLength;

    private record CancelReject(int cxlRejReason, @Nullable MutableOrderContext order, String reason) { }

    @BeforeEach
    void setUp() {
        InMemoryInstrumentService instrumentService = new InMemoryInstrumentService();
        instrumentService.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        InMemoryMembershipService membershipService = new InMemoryMembershipService();
        membershipService.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membershipService.applyAccountCreated(
                new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L), Principal.SYSTEM);
        SessionRegistry sessionRegistry = new SessionRegistry();
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        sessionRegistry.bindSessionId(1, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));
        orderContextStore = new OrderContextStore();
        marketState = new MarketStateManager();
        marketState.open();
        SessionTradingStateCache tc = new SessionTradingStateCache();
        tc.setState(1, TradingState.CONTINUOUS);
        PreTradeValidator preTradeValidator = new PreTradeValidator(
                instrumentService, new LastTradePriceCache(16), new BestPriceCache(16),
                marketState, tc, sessionRegistry, new KillSwitchRegistry(), membershipService,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        translator = new ArtioFixTranslator(instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, new ArtioStubMatchingCommandFactory());
        builder = new ArtioExecutionReportBuilder(new ExecIdGenerator(0), new DuplicateEventFilter(2),
                instrumentService, new LastTradePriceCache(16));
    }

    // ---------------------------------------------------------------- cancel request causes

    @Test
    @DisplayName("cancel of an unknown order is rejected as unknown order with no order")
    void cancelOfAnUnknownOrderIsRejectedAsUnknownOrderWithNoOrder() {
        translator.translateCancel(cancel("CXL-1", "NOPE", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_UNKNOWN_ORDER);
            assertThat(r.order()).isNull();
            assertThat(r.reason()).isEqualTo("Unknown OrigClOrdID: NOPE");
        });
    }

    @Test
    @DisplayName("cancel of a filled order is rejected as too late with the order")
    void cancelOfAFilledOrderIsRejectedAsTooLateWithTheOrder() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.addFill(100, 10_000L);

        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_TOO_LATE);
            assertThat(r.order()).isSameAs(order);
        });
        assertThat(order.isCancelRequested()).isFalse();
    }

    @Test
    @DisplayName("cancel of an order pending replace is rejected as already pending")
    void cancelOfAnOrderPendingReplaceIsRejectedAsAlreadyPending() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.setPendingReplace(true);

        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_ALREADY_PENDING);
            assertThat(r.order()).isSameAs(order);
        });
    }

    @Test
    @DisplayName("cancel with the wrong symbol is rejected as other with the order")
    void cancelWithTheWrongSymbolIsRejectedAsOtherWithTheOrder() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        translator.translateCancel(cancel("CXL-1", "ORD-1", "MSFT"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
            assertThat(r.reason()).isEqualTo("Symbol mismatch");
        });
    }

    @Test
    @DisplayName("accepted cancel renames the order and marks the cancel as requested")
    void acceptedCancelRenamesTheOrderAndMarksTheCancelAsRequested() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(cancelRejects).isEmpty();
        assertThat(order.clOrdId()).isEqualTo("CXL-1");
        assertThat(order.prevClOrdId()).isEqualTo("ORD-1");
        assertThat(order.isCancelRequested()).isTrue();
    }

    // ---------------------------------------------------------------- cancel/replace request causes

    @Test
    @DisplayName("replace of an unknown order is rejected as unknown order")
    void replaceOfAnUnknownOrderIsRejectedAsUnknownOrder() {
        translator.translateCancelReplace(replace("ORD-2", "NOPE", "AAPL", '1', 100, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_UNKNOWN_ORDER);
            assertThat(r.order()).isNull();
        });
    }

    @Test
    @DisplayName("replace of a filled order is rejected as too late")
    void replaceOfAFilledOrderIsRejectedAsTooLate() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.addFill(100, 10_000L);

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 100, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_TOO_LATE);
            assertThat(r.order()).isSameAs(order);
        });
    }

    @Test
    @DisplayName("replace of an order pending replace is rejected as already pending")
    void replaceOfAnOrderPendingReplaceIsRejectedAsAlreadyPending() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.setPendingReplace(true);

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 100, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement()
                .extracting(CancelReject::cxlRejReason).isEqualTo(OeCodes.CXL_REJ_ALREADY_PENDING);
    }

    @Test
    @DisplayName("replace reusing a cl ord id is rejected as duplicate cl ord id")
    void replaceReusingAClOrdIdIsRejectedAsDuplicateClOrdId() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        translator.translateCancelReplace(replace("ORD-1", "ORD-1", "AAPL", '1', 100, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_DUPLICATE_CL_ORD_ID);
            assertThat(r.order()).isSameAs(order);
        });
    }

    @Test
    @DisplayName("replace changing the side is rejected as other with the order")
    void replaceChangingTheSideIsRejectedAsOtherWithTheOrder() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '2', 100, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
        });
    }

    @Test
    @DisplayName("replace of a suspended order is rejected as other with the order")
    void replaceOfASuspendedOrderIsRejectedAsOtherWithTheOrder() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.markSuspended();

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 100, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
            assertThat(r.reason()).isEqualTo("Cannot replace suspended order");
        });
    }

    @Test
    @DisplayName("replace increasing a do not increase order is rejected as other")
    void replaceIncreasingADoNotIncreaseOrderIsRejectedAsOther() {
        MutableOrderContext order = seedOrder("ORD-1", 100, ExecInstFlags.DNI);

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 150, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
            assertThat(r.reason()).startsWith("DNI");
        });
    }

    @Test
    @DisplayName("replace reducing a do not reduce order is rejected as other")
    void replaceReducingADoNotReduceOrderIsRejectedAsOther() {
        MutableOrderContext order = seedOrder("ORD-1", 100, ExecInstFlags.DNR);

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 50, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
            assertThat(r.reason()).startsWith("DNR");
        });
    }

    @Test
    @DisplayName("replace failing a pre trade check is rejected as other with the order")
    void replaceFailingAPreTradeCheckIsRejectedAsOtherWithTheOrder() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        // With the market closed, the replacement fails the pre-trade market-state check.
        marketState.close();
        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 100, "101"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
        });
        assertThat(order.isPendingReplace()).isFalse();
    }

    // ---------------------------------------------------------------- T-0219 session-side checks

    @Test
    @DisplayName("replace changing the order type is rejected and the order is unchanged")
    void replaceChangingTheOrderTypeIsRejectedAndTheOrderIsUnchanged() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        // 40=1: the limit order would become a market order.
        translator.translateCancelReplace(
                message("35=G|11=ORD-2|41=ORD-1|55=AAPL|54=1|40=1|38=100|"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
            assertThat(r.reason()).isEqualTo("OrdType cannot be changed via cancel/replace");
        });
        assertThat(order.clOrdId()).isEqualTo("ORD-1");
        assertThat(order.isPendingReplace()).isFalse();
        assertThat(order.pendingRequest()).isNull();
    }

    @Test
    @DisplayName("replace with quantity at or below the filled quantity is rejected")
    void replaceWithQuantityAtOrBelowTheFilledQuantityIsRejected() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.addFill(40, 1_000_000L);

        for (final long qty : new long[] {0, 39, 40}) {
            cancelRejects.clear();
            translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', qty, "100"),
                    0, lastLength, 1, 1, "SENDER", 0, null, callback());

            assertThat(cancelRejects).as("qty %d", qty).singleElement().satisfies(r -> {
                assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
                assertThat(r.order()).isSameAs(order);
                assertThat(r.reason()).isEqualTo("OrderQty must exceed the quantity already filled");
            });
        }
        assertThat(order.clOrdId()).isEqualTo("ORD-1");

        // One above the filled quantity is a valid reduction.
        cancelRejects.clear();
        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 41, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());
        assertThat(cancelRejects).isEmpty();
        assertThat(order.isPendingReplace()).isTrue();
    }

    @Test
    @DisplayName("cancel or replace of a cancelled or expired order is too late")
    void cancelOrReplaceOfACancelledOrExpiredOrderIsTooLate() {
        for (final ExecType ending : new ExecType[] {ExecType.CANCELLED, ExecType.EXPIRED, ExecType.REJECTED}) {
            orderContextStore.reset();
            cancelRejects.clear();
            MutableOrderContext order = seedOrder("ORD-1", 100);
            builder.fill(event(ending), order, 0, new MutableOeExecReportView());

            translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());
            translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 100, "100"),
                    0, lastLength, 1, 1, "SENDER", 0, null, callback());

            assertThat(cancelRejects).as(ending.name()).hasSize(2).allSatisfy(r -> {
                assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_TOO_LATE);
                assertThat(r.order()).isSameAs(order);
            });
            assertThat(order.clOrdId()).as("not renamed").isEqualTo("ORD-1");
        }
    }

    @Test
    @DisplayName("second request while a cancel is outstanding is rejected as already pending")
    void secondRequestWhileACancelIsOutstandingIsRejectedAsAlreadyPending() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());
        assertThat(order.pendingRequest()).isNotNull();

        // Both name the order by its current id (the pending cancel's).
        translator.translateCancel(cancel("CXL-2", "CXL-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());
        translator.translateCancelReplace(replace("ORD-2", "CXL-1", "AAPL", '1', 100, "100"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).hasSize(2).allSatisfy(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_ALREADY_PENDING);
            assertThat(r.order()).isSameAs(order);
        });
        assertThat(order.clOrdId()).as("still the first cancel's id").isEqualTo("CXL-1");
    }

    @Test
    @DisplayName("rejected replace leaves no peg or exec inst change behind")
    void rejectedReplaceLeavesNoPegOrExecInstChangeBehind() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        // Peg tags are present, then the replacement fails the pre-trade market-state check.
        marketState.close();
        translator.translateCancelReplace(
                message("35=G|11=ORD-2|41=ORD-1|55=AAPL|54=1|40=2|38=100|44=101|1094=2|211=3|"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).hasSize(1);
        assertThat(order.pegType()).as("peg type untouched").isEqualTo((byte) 0);
        assertThat(order.pegOffset()).isZero();
    }

    @Test
    @DisplayName("accepted replace records what it changed so a refusal can undo it")
    void acceptedReplaceRecordsWhatItChangedSoARefusalCanUndoIt() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 80, "101"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).isEmpty();
        MutableOrderContext.PendingRequest request = order.pendingRequest();
        assertThat(request).isNotNull();
        assertThat(request.cancelReplace()).isTrue();
        assertThat(request.requestClOrdId()).isEqualTo("ORD-2");
        assertThat(request.priorClOrdId()).isEqualTo("ORD-1");
        assertThat(request.priorPrevClOrdId()).isNull();
        assertThat(order.clOrdId()).isEqualTo("ORD-2");

        orderContextStore.restoreAfterRefusal(ORDER_ID, request);
        assertThat(order.clOrdId()).isEqualTo("ORD-1");
        assertThat(order.prevClOrdId()).isNull();
        assertThat(order.isPendingReplace()).isFalse();
        assertThat(order.pendingRequest()).isNull();
        assertThat(orderContextStore.getOrderIdByClOrdId("ORD-1")).isEqualTo(ORDER_ID);
        assertThat(orderContextStore.getOrderIdByClOrdId("ORD-2")).as("T-0274: still the order's")
                .isEqualTo(ORDER_ID);
    }

    /// T-0274: the simulator's case. A maker replaces its order while the order fills: matching
    /// has filled it, so it refuses the replace (`ORDER_NOT_OPEN`). The maker, not yet having seen
    /// the fill or the refusal, cancels by its replace's `ClOrdID`. The cancel is answered too
    /// late, with the order, not unknown order.
    @Test
    @DisplayName("cancel of a replace refused because the order filled is too late not unknown order")
    void cancelOfAReplaceRefusedBecauseTheOrderFilledIsTooLateNotUnknownOrder() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 80, "101"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());
        order.addFill(100, 10_000L);
        orderContextStore.closed(order, 0L);
        orderContextStore.restoreAfterRefusal(ORDER_ID, Objects.requireNonNull(order.pendingRequest()));

        translator.translateCancel(cancel("CXL-1", "ORD-2", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_TOO_LATE);
            assertThat(r.order()).isSameAs(order);
        });
    }

    /// T-0274: a replace refused while the order is still working; a cancel by the replace's
    /// `ClOrdID`, sent before the refusal reached the participant, cancels the order.
    @Test
    @DisplayName("cancel of a replace refused while the order works cancels the order")
    void cancelOfAReplaceRefusedWhileTheOrderWorksCancelsTheOrder() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 80, "101"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());
        orderContextStore.restoreAfterRefusal(ORDER_ID, Objects.requireNonNull(order.pendingRequest()));

        translator.translateCancel(cancel("CXL-1", "ORD-2", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(cancelRejects).isEmpty();
        assertThat(order.clOrdId()).isEqualTo("CXL-1");
        assertThat(order.prevClOrdId()).isEqualTo("ORD-1");
        assertThat(order.isCancelRequested()).isTrue();
    }

    /// T-0274: a refused replace's `ClOrdID` has been used: a later replace naming it is a
    /// duplicate.
    @Test
    @DisplayName("replace reusing a refused replaces cl ord id is rejected as duplicate cl ord id")
    void replaceReusingARefusedReplacesClOrdIdIsRejectedAsDuplicateClOrdId() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 80, "101"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());
        orderContextStore.restoreAfterRefusal(ORDER_ID, Objects.requireNonNull(order.pendingRequest()));

        translator.translateCancelReplace(replace("ORD-2", "ORD-1", "AAPL", '1', 70, "101"),
                0, lastLength, 1, 1, "SENDER", 0, null, callback());

        assertThat(cancelRejects).singleElement().satisfies(r ->
                assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_DUPLICATE_CL_ORD_ID));
    }

    // ---------------------------------------------------------------- dispatch failure

    @Test
    @DisplayName("cancel that cannot be forwarded withdraws the request and rejects as other")
    void cancelThatCannotBeForwardedWithdrawsTheRequestAndRejectsAsOther() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());
        assertThat(order.isCancelRequested()).isTrue();
        MatchingCommand cancelCommand = mock(MatchingCommand.class);
        when(cancelCommand.commandType()).thenReturn(CommandType.CANCEL.wireValue());
        when(cancelCommand.orderId()).thenReturn(ORDER_ID);

        new MatchingDispatchFailureHandler(orderContextStore).onDispatchFailure(cancelCommand, callback());

        assertThat(order.isCancelRequested()).isFalse();
        assertThat(order.clOrdId()).isEqualTo("ORD-1");
        assertThat(cancelRejects).singleElement().satisfies(r -> {
            assertThat(r.cxlRejReason()).isEqualTo(OeCodes.CXL_REJ_OTHER);
            assertThat(r.order()).isSameAs(order);
        });
    }

    // ---------------------------------------------------------------- reject content

    @Test
    @DisplayName("reject for a known order carries its id status reason and request type")
    void rejectForAKnownOrderCarriesItsIdStatusReasonAndRequestType() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.addFill(40, 10_000L);
        MutableOeCancelRejectView view = new MutableOeCancelRejectView();

        CancelRejects.fill(view, true, OeCodes.CXL_REJ_DUPLICATE_CL_ORD_ID, order, "ORD-1", "ORD-1",
                "Duplicate ClOrdID: ORD-1");

        assertThat(encode(view)).isEqualTo("35=9|37=" + ORDER_ID + "|11=ORD-1|41=ORD-1|39=1|434=2|102=6|"
                + "58=Duplicate ClOrdID: ORD-1|");
    }

    @Test
    @DisplayName("reject for an unknown order carries none and rejected")
    void rejectForAnUnknownOrderCarriesNoneAndRejected() {
        MutableOeCancelRejectView view = new MutableOeCancelRejectView();

        CancelRejects.fill(view, false, OeCodes.CXL_REJ_UNKNOWN_ORDER, null, "CXL-1", "NOPE",
                "Unknown OrigClOrdID: NOPE");

        assertThat(encode(view)).isEqualTo("35=9|37=NONE|11=CXL-1|41=NOPE|39=8|434=1|102=1|"
                + "58=Unknown OrigClOrdID: NOPE|");
    }

    @Test
    @DisplayName("reported status follows the orders state")
    void reportedStatusFollowsTheOrdersState() {
        assertThat(CancelRejects.statusOf(null)).isEqualTo(OeOrdStatus.REJECTED);

        MutableOrderContext open = seedOrder("ORD-1", 100);
        assertThat(CancelRejects.statusOf(open)).isEqualTo(OeOrdStatus.NEW);
        open.addFill(40, 10_000L);
        assertThat(CancelRejects.statusOf(open)).isEqualTo(OeOrdStatus.PARTIALLY_FILLED);
        open.addFill(60, 10_000L);
        assertThat(CancelRejects.statusOf(open)).isEqualTo(OeOrdStatus.FILLED);

        // A cancelled or expired order stays resolvable; its report recorded how it ended.
        MutableOrderContext cancelled = newOrder("ORD-C", 100);
        cancelled.addFill(10, 10_000L);
        builder.fill(event(ExecType.CANCELLED), cancelled, 0, new MutableOeExecReportView());
        assertThat(CancelRejects.statusOf(cancelled)).isEqualTo(OeOrdStatus.CANCELLED);

        MutableOrderContext expired = newOrder("ORD-E", 100);
        builder.fill(event(ExecType.EXPIRED), expired, 0, new MutableOeExecReportView());
        assertThat(CancelRejects.statusOf(expired)).isEqualTo(OeOrdStatus.EXPIRED);

        MutableOrderContext suspended = newOrder("ORD-S", 100);
        suspended.markSuspended();
        assertThat(CancelRejects.statusOf(suspended)).isEqualTo(OeOrdStatus.SUSPENDED);
    }

    @Test
    @DisplayName("request without both ids cannot be answered with a cancel reject")
    void requestWithoutBothIdsCannotBeAnsweredWithACancelReject() {
        assertThat(CancelRejects.missingId("CXL-1", "ORD-1")).isNull();
        assertThat(CancelRejects.missingId(null, "ORD-1")).isEqualTo("ClOrdID (11)");
        assertThat(CancelRejects.missingId("", "ORD-1")).isEqualTo("ClOrdID (11)");
        assertThat(CancelRejects.missingId("CXL-1", null)).isEqualTo("OrigClOrdID (41)");
        assertThat(CancelRejects.missingId("CXL-1", "")).isEqualTo("OrigClOrdID (41)");
    }

    // ---------------------------------------------------------------- OrigClOrdID on cancel reports

    @Test
    @DisplayName("confirmation of a requested cancel carries the orders previous cl ord id")
    void confirmationOfARequestedCancelCarriesTheOrdersPreviousClOrdId() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        MutableOeExecReportView view = new MutableOeExecReportView();
        assertThat(builder.fill(event(ExecType.CANCELLED), order, 0, view)).isTrue();

        assertThat(view.clOrdId().toString()).isEqualTo("CXL-1");
        assertThat(view.hasOrigClOrdId()).isTrue();
        assertThat(view.origClOrdId().toString()).isEqualTo("ORD-1");
    }

    /// T-0543: a cancel's command now carries the cancel's own `ClOrdID`, and on a matching cluster
    /// the events of that command's order carry it too. The report's ids are the order context's,
    /// whatever the event carries.
    @Test
    @DisplayName("T-0543: the confirmation of a requested cancel reports the same ids whatever ClOrdID its event has")
    void theConfirmationOfARequestedCancelReportsTheSameIdsWhateverItsEventCarries() {
        for (final String carried : new String[] {"", "CXL-1", "ORD-1", "SOMETHING-ELSE"}) {
            orderContextStore.remove(ORDER_ID);
            MutableOrderContext order = seedOrder("ORD-1", 100);
            translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null,
                    callback());

            MutableOeExecReportView view = new MutableOeExecReportView();
            assertThat(builder.fill(event(ExecType.CANCELLED, carried), order, 0, view)).isTrue();

            assertThat(view.clOrdId().toString()).as("ClOrdID, event carrying '%s'", carried).isEqualTo("CXL-1");
            assertThat(view.hasOrigClOrdId()).isTrue();
            assertThat(view.origClOrdId().toString()).isEqualTo("ORD-1");
            assertThat(order.reportedClOrdId(event(ExecType.CANCELLED, carried))).isEqualTo("CXL-1");
        }
        assertThat(cancelRejects).isEmpty();
    }

    @Test
    @DisplayName("T-0543: a fill reported while a cancel is pending has the order's id whatever ClOrdID its event has")
    void aFillWhileACancelIsPendingReportsTheOrdersIdWhateverItsEventCarries() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        assertThat(order.reportedClOrdId(event(ExecType.FILL, "CXL-1"))).isEqualTo("ORD-1");
        assertThat(order.reportedClOrdId(event(ExecType.FILL, ""))).isEqualTo("ORD-1");
        assertThat(order.lastAcceptedClOrdId()).isEqualTo("ORD-1");
    }

    @Test
    @DisplayName("unsolicited cancel carries no orig cl ord id")
    void unsolicitedCancelCarriesNoOrigClOrdId() {
        MutableOrderContext order = seedOrder("ORD-1", 100);

        MutableOeExecReportView view = new MutableOeExecReportView();
        assertThat(builder.fill(event(ExecType.CANCELLED), order, 0, view)).isTrue();

        assertThat(view.clOrdId().toString()).isEqualTo("ORD-1");
        assertThat(view.hasOrigClOrdId()).isFalse();
    }

    @Test
    @DisplayName("unsolicited cancel of a replaced order carries no orig cl ord id")
    void unsolicitedCancelOfAReplacedOrderCarriesNoOrigClOrdId() {
        // The order was renamed by an earlier replace, so it has a previous ClOrdID, but this
        // cancel answers no request.
        MutableOrderContext order = seedOrder("ORD-1", 100);
        orderContextStore.updateClOrdId(ORDER_ID, "ORD-2");

        MutableOeExecReportView view = new MutableOeExecReportView();
        builder.fill(event(ExecType.CANCELLED), order, 0, view);

        assertThat(view.clOrdId().toString()).isEqualTo("ORD-2");
        assertThat(view.hasOrigClOrdId()).isFalse();
    }

    @Test
    @DisplayName("expiry of an order with a requested cancel outstanding carries no orig cl ord id")
    void expiryOfAnOrderWithARequestedCancelOutstandingCarriesNoOrigClOrdId() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        MutableOeExecReportView view = new MutableOeExecReportView();
        builder.fill(event(ExecType.EXPIRED), order, 0, view);

        assertThat(view.hasOrigClOrdId()).isFalse();
    }

    @Test
    @DisplayName("replace confirmation still carries orig cl ord id")
    void replaceConfirmationStillCarriesOrigClOrdId() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        orderContextStore.updateClOrdId(ORDER_ID, "ORD-2");

        MutableOeExecReportView view = new MutableOeExecReportView();
        builder.fill(event(ExecType.REPLACE), order, 0, view);

        assertThat(view.origClOrdId().toString()).isEqualTo("ORD-1");
    }

    @Test
    @DisplayName("cancel of a suspended order carries the previous cl ord id")
    void cancelOfASuspendedOrderCarriesThePreviousClOrdId() {
        MutableOrderContext order = seedOrder("ORD-1", 100);
        order.markSuspended();
        translator.translateCancel(cancel("CXL-1", "ORD-1", "AAPL"), 0, lastLength, 1, "SENDER", null, callback());

        MutableOeExecReportView view = new MutableOeExecReportView();
        builder.fillSuspendedCancel(order, view);

        assertThat(view.clOrdId().toString()).isEqualTo("CXL-1");
        assertThat(view.origClOrdId().toString()).isEqualTo("ORD-1");
    }

    // ---------------------------------------------------------------- fixtures

    private ArtioFixTranslator.RejectionCallback callback() {
        return new ArtioFixTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final long orderId, final String reason) {
                throw new AssertionError("unexpected order reject: " + reason);
            }

            @Override
            public void rejectCancel(final String reason) {
                throw new AssertionError("cancel reject without a reason code: " + reason);
            }

            @Override
            public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                                     final String reason) {
                cancelRejects.add(new CancelReject(cxlRejReason, order, reason));
            }
        };
    }

    private MutableOrderContext seedOrder(final String clOrdId, final long qty) {
        return seedOrder(clOrdId, qty, ExecInstFlags.NONE);
    }

    private MutableOrderContext seedOrder(final String clOrdId, final long qty, final int execInst) {
        MutableOrderContext ctx = newOrder(clOrdId, qty, execInst);
        orderContextStore.put(ctx);
        return ctx;
    }

    private static MutableOrderContext newOrder(final String clOrdId, final long qty) {
        return newOrder(clOrdId, qty, ExecInstFlags.NONE);
    }

    private static MutableOrderContext newOrder(final String clOrdId, final long qty, final int execInst) {
        OrderContext immutable = new OrderContext(
                ORDER_ID, clOrdId, 1, 1,
                0, 0, 0, 1_000_000L, qty, 0L, 0L, 1, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, execInst);
        return new MutableOrderContext(immutable, "AAPL", "ACCT1");
    }

    private UnsafeBuffer cancel(final String clOrdId, final String origClOrdId, final String symbol) {
        return message("35=F|11=" + clOrdId + "|41=" + origClOrdId + "|55=" + symbol + "|54=1|");
    }

    private UnsafeBuffer replace(final String clOrdId, final String origClOrdId, final String symbol,
                                 final char side, final long qty, final String price) {
        return message("35=G|11=" + clOrdId + "|41=" + origClOrdId + "|55=" + symbol + "|54=" + side
                + "|40=2|38=" + qty + "|44=" + price + "|");
    }

    private UnsafeBuffer message(final String pipeDelimitedBody) {
        String body = pipeDelimitedBody.replace('|', '\u0001');
        byte[] bytes = ("8=FIX.4.4\u00019=" + body.length() + "\u0001" + body + "10=000\u0001")
                .getBytes(StandardCharsets.US_ASCII);
        lastLength = bytes.length;
        return new UnsafeBuffer(bytes);
    }

    /// An event as [#event(ExecType)] makes it, carrying a `ClOrdID` as the matching side copied it.
    private MatchingEvent event(final ExecType execType, final String clOrdId) {
        MatchingEvent carrying = mock(MatchingEvent.class, delegatesTo(event(execType)));
        doReturn(clOrdId).when(carrying).clOrdId();
        return carrying;
    }

    private MatchingEvent event(final ExecType execType) {
        final long seq = seqNo++;
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return ORDER_ID; }
            @Override public int execType() { return execType.wireValue(); }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return 0L; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seq; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return "ORD-1"; }
        };
    }

    private static String encode(final MutableOeCancelRejectView view) {
        byte[] out = new byte[2048];
        int n = new Fix44OeStandardPlugin().encodeOrderCancelRejectBody(view, out, 0);
        return new String(out, 0, n, StandardCharsets.US_ASCII).replace('\u0001', '|');
    }
}
