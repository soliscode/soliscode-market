/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.Transport;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0219 — what the session does when the matching engine refuses a cancel or cancel/replace:
/// the participant's request is answered with an `OrderCancelReject` and everything accepting
/// it changed is put back; a cancel the venue generated is completed silently; the order is
/// never reported as rejected and never loses its exposure.
@Tag("unit")
class CancelRefusalRoutingTest {

    private static final int SESSION_ID = 3;
    private static final long ORDER_ID = ((long) SESSION_ID << 48) | 11L;
    private static final int FIRM_ID = 1;

    /// T-0378: the context log of the restart tests.
    @TempDir
    Path logDir;

    private final List<String> sent = new ArrayList<>();
    private OrderContextStore store;
    private OpenOrderTrackers openOrders;
    private FirmOpenOrderTracker firmOpenOrders;
    private PendingCancelAllRegistry cancelAllRegistry;
    private ArtioMarketAcceptor acceptor;
    private Map<Integer, Session> sessions;
    private ArtioOutboundEventPoller poller;
    private long seqNo = 1;
    private @Nullable OrderContextLogWriter restartedLog;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        store = new OrderContextStore();
        openOrders = new OpenOrderTrackers(0L);
        firmOpenOrders = new FirmOpenOrderTracker(Map.of(FIRM_ID, 5_000_000_000L));
        cancelAllRegistry = mock(PendingCancelAllRegistry.class);
        acceptor = mock(ArtioMarketAcceptor.class);
        sessions = new HashMap<>();
        sessions.put(SESSION_ID, session());
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(
                new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        ArtioExecutionReportBuilder builder = new ArtioExecutionReportBuilder(
                new ExecIdGenerator(0), new DuplicateEventFilter(2), instruments, new LastTradePriceCache(16));
        poller = new ArtioOutboundEventPoller(
                (Transport<MatchingCommand, MatchingEvent>) mock(Transport.class),
                store, builder, sessions, cancelAllRegistry, null,
                new ExposureReleaseHandler(openOrders, firmOpenOrders), null, null,
                acceptor, participant -> null,
                new OeOutboundSender(new Fix44OeStandardPlugin()));
    }

    // ---------------------------------------------------------------- a participant's request

    @Test
    @DisplayName("refused replace is answered with a cancel reject and the order is as before")
    void refusedReplaceIsAnsweredWithACancelRejectAndTheOrderIsAsBefore() {
        MutableOrderContext order = order("ORD-1");
        openOrders.tryAddOrder(SESSION_ID, ORDER_ID, 1_000_000L);
        firmOpenOrders.tryAddOrder(FIRM_ID, ORDER_ID, 1_000_000L);
        // What accepting the replace does: re-count the order at its new notional (T-0221),
        // record the request, apply its changes, rename.
        openOrders.tryReplaceOrder(SESSION_ID, ORDER_ID, 1_500_000L);
        firmOpenOrders.tryReplaceOrder(FIRM_ID, ORDER_ID, 1_500_000L);
        order.beginRequest(true, "RPL-1", true, 1_000_000L, true, 1_000_000L);
        order.updatePegParams((byte) 3, 2, 990_000L);
        order.updateExecInst(1);
        order.setPendingReplace(true);
        store.updateClOrdId(ORDER_ID, "RPL-1");

        poller.route(refusal(CommandType.CANCEL_REPLACE, RefusalReason.ORDER_TYPE_CHANGE));

        assertThat(sent).singleElement().satisfies(message -> assertThat(body(message)).isEqualTo(
                "35=9|37=" + ORDER_ID + "|11=RPL-1|41=ORD-1|39=0|434=2|102=99|"
                        + "58=OrdType cannot be changed via cancel/replace|"));
        assertThat(order.clOrdId()).isEqualTo("ORD-1");
        assertThat(order.prevClOrdId()).isNull();
        assertThat(store.getOrderIdByClOrdId("ORD-1")).isEqualTo(ORDER_ID);
        assertThat(store.getOrderIdByClOrdId("RPL-1")).as("T-0274: still the order's").isEqualTo(ORDER_ID);
        assertThat(order.isPendingReplace()).isFalse();
        assertThat(order.pendingRequest()).isNull();
        assertThat(order.pegType()).as("peg change undone").isEqualTo((byte) 0);
        assertThat(order.pegOffset()).isZero();
        assertThat(order.execInst()).as("ExecInst change undone").isZero();
        assertThat(openOrders.notionalOf(ORDER_ID)).as("order's exposure as before").isEqualTo(1_000_000L);
        assertThat(openOrders.exposureOf(SESSION_ID)).isEqualTo(1_000_000L);
        assertThat(firmOpenOrders.notionalOf(ORDER_ID)).isEqualTo(1_000_000L);
        assertThat(firmOpenOrders.exposureOf(FIRM_ID)).as("firm's exposure as before").isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("cancel refused because the order is no longer open is too late with the orders status")
    void cancelRefusedBecauseTheOrderIsNoLongerOpenIsTooLateWithTheOrdersStatus() {
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-1");
        order.addFill(100, 1_000_000L);

        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));

        assertThat(sent).singleElement().satisfies(message -> assertThat(body(message)).isEqualTo(
                "35=9|37=" + ORDER_ID + "|11=CXL-1|41=ORD-1|39=2|434=1|102=0|58=Order already terminal|"));
        assertThat(order.clOrdId()).isEqualTo("ORD-1");
        assertThat(order.isCancelRequested()).isFalse();
    }

    @Test
    @DisplayName("cancel refused in an auction freeze says so and the order can be cancelled later")
    void cancelRefusedInAnAuctionFreezeSaysSoAndTheOrderCanBeCancelledLater() {
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-1");

        poller.route(refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE));

        assertThat(body(sent.get(0))).isEqualTo(
                "35=9|37=" + ORDER_ID + "|11=CXL-1|41=ORD-1|39=0|434=1|102=99|58=Auction freeze in effect|");
        // The order answers to its own ClOrdID again and takes a new cancel request.
        assertThat(store.getOrderIdByClOrdId("ORD-1")).isEqualTo(ORDER_ID);
        assertThat(order.pendingRequest()).isNull();
        acceptCancel(order, "CXL-2");
        poller.route(refusal(CommandType.CANCEL, RefusalReason.UNCROSSING));
        assertThat(body(sent.get(1))).isEqualTo(
                "35=9|37=" + ORDER_ID + "|11=CXL-2|41=ORD-1|39=0|434=1|102=99|58=Book frozen during uncrossing|");
    }

    @Test
    @DisplayName("every refusal reason has a reason code and a text")
    void everyRefusalReasonHasAReasonCodeAndAText() {
        for (final RefusalReason reason : RefusalReason.values()) {
            assertThat(CancelRejects.textFor(reason)).as(reason.name()).isNotBlank();
            assertThat(CancelRejects.cxlRejReasonFor(reason)).as(reason.name())
                    .isEqualTo(reason == RefusalReason.ORDER_NOT_OPEN ? 0 : 99);
        }
    }

    @Test
    @DisplayName("refusal never reports the order as rejected nor releases its exposure")
    void refusalNeverReportsTheOrderAsRejectedNorReleasesItsExposure() {
        MutableOrderContext order = order("ORD-1");
        openOrders.tryAddOrder(SESSION_ID, ORDER_ID, 1_000_000L);
        acceptCancel(order, "CXL-1");

        poller.route(refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE));

        assertThat(sent).noneMatch(message -> message.contains("\u000135=8\u0001"));
        assertThat(openOrders.notionalOf(ORDER_ID)).isEqualTo(1_000_000L);
        assertThat(order.closedStatus()).as("the order did not end").isEqualTo((char) 0);
    }

    @Test
    @DisplayName("duplicate refusal event is ignored")
    void duplicateRefusalEventIsIgnored() {
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-1");
        MatchingEvent refusal = refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE);

        poller.route(refusal);
        poller.route(refusal);

        assertThat(sent).hasSize(1);
    }

    // ---------------------------------------------------------------- a cancel the venue generated

    @Test
    @DisplayName("refused venue generated cancel sends nothing and completes the mass cancel count")
    void refusedVenueGeneratedCancelSendsNothingAndCompletesTheMassCancelCount() {
        MutableOrderContext order = order("ORD-1");

        poller.route(refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE));

        assertThat(sent).isEmpty();
        verify(acceptor).recordMassCancelConfirmation(ORDER_ID);
        assertThat(order.clOrdId()).isEqualTo("ORD-1");
    }

    @Test
    @DisplayName("refused venue generated cancel for an offline participant releases the cancel all gate")
    void refusedVenueGeneratedCancelForAnOfflineParticipantReleasesTheCancelAllGate() {
        MutableOrderContext order = order("ORD-1");
        sessions.clear();

        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));

        assertThat(sent).isEmpty();
        verify(cancelAllRegistry).decrementByParticipant("CLIENT");
        verify(acceptor, never()).recordMassCancelConfirmation(anyLong());
        assertThat(order.pendingRequest()).isNull();
    }

    @Test
    @DisplayName("refusal for an order with no context releases the cancel all gate by session")
    void refusalForAnOrderWithNoContextReleasesTheCancelAllGateBySession() {
        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));

        assertThat(sent).isEmpty();
        verify(cancelAllRegistry).decrementBySessionId(SESSION_ID);
    }

    @Test
    @DisplayName("pending cancel is not answered by a refused replace")
    void pendingCancelIsNotAnsweredByARefusedReplace() {
        // The pending request is a cancel; a refusal of a replace is not its answer.
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-1");

        poller.route(refusal(CommandType.CANCEL_REPLACE, RefusalReason.ORDER_NOT_OPEN));

        assertThat(sent).isEmpty();
        assertThat(order.pendingRequest()).isNotNull();
        assertThat(order.clOrdId()).isEqualTo("CXL-1");
    }

    // ---------------------------------------------------------------- a rejected new order

    @Test
    @DisplayName("new order rejected while a cancel is pending is reported under its own cl ord id then the cancel is "
            + "too late")
    void newOrderRejectedWhileACancelIsPendingIsReportedUnderItsOwnClOrdIdThenTheCancelIsTooLate() {
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-1");

        poller.route(event(ExecType.REJECTED, 0, 0));
        poller.route(refusal(CommandType.CANCEL, RefusalReason.ORDER_NOT_OPEN));

        assertThat(sent).hasSize(2);
        assertThat(body(sent.get(0))).startsWith("35=8|37=" + ORDER_ID + "|11=ORD-1|").contains("|150=8|39=8|");
        assertThat(body(sent.get(1))).isEqualTo(
                "35=9|37=" + ORDER_ID + "|11=CXL-1|41=ORD-1|39=8|434=1|102=0|58=Order already terminal|");
        assertThat(order.closedStatus()).isEqualTo(MutableOrderContext.CLOSED_REJECTED);
    }

    @Test
    @DisplayName("replace confirmation resolves the pending replace")
    void replaceConfirmationResolvesThePendingReplace() {
        MutableOrderContext order = order("ORD-1");
        order.beginRequest(true, "RPL-1");
        order.setPendingReplace(true);
        store.updateClOrdId(ORDER_ID, "RPL-1");

        poller.route(event(ExecType.REPLACE, 100, 0));

        assertThat(order.pendingRequest()).isNull();
        assertThat(order.clOrdId()).isEqualTo("RPL-1");
        assertThat(body(sent.get(0))).contains("|11=RPL-1|41=ORD-1|").contains("|150=5|");
    }

    /// Records each request end with the number of messages sent before it.
    private List<String> recordEnds() {
        List<String> ends = new ArrayList<>();
        store.setJournal(new SessionJournal() {
            @Override public boolean covers(final Session session) { return false; }
            @Override public void onSent(final Session session, final DirectBuffer b, final int offset,
                    final int length, final int seqNum, final long messageType) { }
            @Override public void onPut(final MutableOrderContext ctx) { }
            @Override public void onRemove(final long orderId) { }
            @Override public void onClOrdId(final long orderId, final String clOrdId) { }
            @Override public void onReplaced(final MutableOrderContext ctx) { }
            @Override public void onRouted(final long streamEventId) { }
            @Override public void onRequest(final long orderId, final MutableOrderContext.PendingRequest r) { }
            @Override public void onRequestEnded(final long orderId, final String requestClOrdId,
                    final boolean refused) {
                ends.add(requestClOrdId + (refused ? " refused" : " answered") + " after " + sent.size() + " sent");
            }
        });
        return ends;
    }

    @Test
    @DisplayName("a confirmed request's end is recorded once its report is sent")
    void aConfirmedRequestsEndIsRecordedOnceItsReportIsSent() {
        List<String> ends = recordEnds();
        MutableOrderContext order = order("ORD-1");
        order.beginRequest(true, "RPL-1");
        order.setPendingReplace(true);
        store.updateClOrdId(ORDER_ID, "RPL-1");

        poller.route(event(ExecType.REPLACE, 100, 0));

        assertThat(ends).containsExactly("RPL-1 answered after 1 sent");
    }

    @Test
    @DisplayName("a refused request's end is recorded once its cancel reject is sent")
    void aRefusedRequestsEndIsRecordedOnceItsCancelRejectIsSent() {
        List<String> ends = recordEnds();
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-1");

        poller.route(refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE));

        assertThat(ends).containsExactly("CXL-1 refused after 1 sent");
    }

    @Test
    @DisplayName("a refused request's end is recorded also if its cancel reject cannot be sent")
    void aRefusedRequestsEndIsRecordedAlsoIfItsCancelRejectThrows() {
        List<String> ends = recordEnds();
        Session broken = session();
        when(broken.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenThrow(new IllegalStateException("send failed"));
        sessions.put(SESSION_ID, broken);
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-1");

        assertThatThrownBy(() -> poller.route(refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(ends).containsExactly("CXL-1 refused after 0 sent");
    }

    @Test
    @DisplayName("a confirmed request's end is recorded also if its report cannot be sent")
    void aConfirmedRequestsEndIsRecordedAlsoIfItsReportThrows() {
        List<String> ends = recordEnds();
        Session broken = session();
        when(broken.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenThrow(new IllegalStateException("send failed"));
        sessions.put(SESSION_ID, broken);
        MutableOrderContext order = order("ORD-1");
        order.beginRequest(true, "RPL-1");
        order.setPendingReplace(true);
        store.updateClOrdId(ORDER_ID, "RPL-1");

        assertThatThrownBy(() -> poller.route(event(ExecType.REPLACE, 100, 0)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(ends).containsExactly("RPL-1 answered after 0 sent");
    }

    /// A spare follows its active: the refusal's request was undone by the active's record of its
    /// end before the refusal was admitted, and the request pending now is a later one.
    @Test
    @DisplayName("a following spare leaves a later request pending when it routes an earlier one's refusal")
    void aFollowingSpareLeavesALaterRequestPending() {
        List<String> ends = recordEnds();
        poller.setRouting(new ReplicaRouting() {
            @Override public boolean admit(final MatchingEvent event) { return true; }
            @Override public boolean following() { return true; }
            @Override public boolean uncertain(final MatchingEvent event) { return false; }
        });
        MutableOrderContext order = order("ORD-1");
        acceptCancel(order, "CXL-2");

        poller.route(refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE));

        assertThat(sent).isEmpty();
        assertThat(ends).isEmpty();
        assertThat(Objects.requireNonNull(order.pendingRequest()).requestClOrdId()).isEqualTo("CXL-2");
        assertThat(order.clOrdId()).isEqualTo("CXL-2");
        assertThat(order.isCancelRequested()).isTrue();
    }

    @Test
    @DisplayName("unsolicited cancel while a replace is pending leaves the replace to be refused")
    void unsolicitedCancelWhileAReplaceIsPendingLeavesTheReplaceToBeRefused() {
        MutableOrderContext order = order("ORD-1");
        order.beginRequest(true, "RPL-1");
        order.setPendingReplace(true);
        store.updateClOrdId(ORDER_ID, "RPL-1");

        poller.route(event(ExecType.CANCELLED, 0, 0));
        assertThat(order.pendingRequest()).as("the replace is still unanswered").isNotNull();

        poller.route(refusal(CommandType.CANCEL_REPLACE, RefusalReason.ORDER_NOT_OPEN));
        assertThat(body(sent.get(1))).isEqualTo(
                "35=9|37=" + ORDER_ID + "|11=RPL-1|41=ORD-1|39=4|434=2|102=0|58=Order already terminal|");
    }

    // ---------------------------------------------------------------- fixtures

    // ---------------------------------------------------------------- T-0378: after a restart

    @AfterEach
    void closeLog() {
        OrderContextLogWriter log = restartedLog;
        if (log != null) {
            log.close();
        }
    }

    /// The previous run: the order stored, a request for it accepted (recorded, then the rename),
    /// and the run stopped before the request's answer was routed. Replays its context log into the
    /// poller's store, as a restart does.
    private MutableOrderContext restartedWithRequest(final boolean cancelReplace, final String requestClOrdId,
                                                     final @Nullable OrderContext replacement) {
        OrderContextLogWriter previous = new OrderContextLogWriter(logDir.resolve("ocl").toString());
        OrderContextStore previousStore = new OrderContextStore();
        previousStore.setLogWriter(previous);
        OrderContext immutable = new OrderContext(
                ORDER_ID, "ORD-1", 1, SESSION_ID,
                0, 0, 0, 1_000_000L, 100L, 0L, 0L, 1, FIRM_ID, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", "ACCT1", "CLIENT");
        previousStore.put(ctx);
        ctx.beginRequest(cancelReplace, requestClOrdId, false, -1L, false, -1L, replacement);
        previousStore.requestBegun(ctx);
        previousStore.updateClOrdId(ORDER_ID, requestClOrdId);
        previous.close();

        OrderContextLogWriter restarted = new OrderContextLogWriter(logDir.resolve("ocl").toString());
        restarted.replayInto(store);
        store.setLogWriter(restarted);
        restartedLog = restarted;
        return Objects.requireNonNull(store.get(ORDER_ID));
    }

    private OrderContextStore replayedAgain() {
        OrderContextStore again = new OrderContextStore();
        try (OrderContextLogWriter log = new OrderContextLogWriter(logDir.resolve("ocl").toString())) {
            log.replayInto(again);
        }
        return again;
    }

    @Test
    @DisplayName("a cancel accepted before a restart and refused after it is answered with a cancel reject")
    void aCancelAcceptedBeforeARestartAndRefusedAfterItIsAnsweredWithACancelReject() {
        MutableOrderContext order = restartedWithRequest(false, "CXL-1", null);
        assertThat(order.clOrdId()).isEqualTo("CXL-1");
        assertThat(order.isCancelRequested()).as("recovered with its request").isTrue();

        poller.route(refusal(CommandType.CANCEL, RefusalReason.AUCTION_FREEZE));

        assertThat(sent).singleElement().satisfies(message ->
                assertThat(body(message)).startsWith("35=9|37=" + ORDER_ID + "|11=CXL-1|41=ORD-1|"));
        assertThat(order.clOrdId()).as("the order's ClOrdID back").isEqualTo("ORD-1");
        assertThat(order.pendingRequest()).isNull();
        assertThat(order.isCancelRequested()).isFalse();
        MutableOrderContext replayed = Objects.requireNonNull(replayedAgain().get(ORDER_ID));
        assertThat(replayed.pendingRequest()).as("the refusal's end recorded").isNull();
        assertThat(replayed.clOrdId()).isEqualTo("ORD-1");
    }

    @Test
    @DisplayName("a replace accepted before a restart and confirmed after it takes its terms, recorded")
    void aReplaceAcceptedBeforeARestartAndConfirmedAfterItTakesItsTerms() {
        OrderContext replacement = new OrderContext(
                ORDER_ID, "RPL-1", 1, SESSION_ID,
                0, 0, 0, 2_000_000L, 50L, 0L, 0L, 1, FIRM_ID, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext order = restartedWithRequest(true, "RPL-1", replacement);
        assertThat(order.isPendingReplace()).isTrue();

        poller.route(event(ExecType.REPLACE, 50L, 0));

        assertThat(sent).singleElement().satisfies(message -> assertThat(body(message))
                .contains("|11=RPL-1|").contains("|41=ORD-1|").contains("|150=5|"));
        assertThat(order.price()).as("the replacement's terms").isEqualTo(2_000_000L);
        assertThat(order.quantity()).isEqualTo(50L);
        assertThat(order.pendingRequest()).isNull();
        MutableOrderContext replayed = Objects.requireNonNull(replayedAgain().get(ORDER_ID));
        assertThat(replayed.pendingRequest()).as("the request's end recorded").isNull();
        assertThat(replayed.isPendingReplace()).isFalse();
        assertThat(replayed.price()).as("the terms recorded").isEqualTo(2_000_000L);
    }

    private MutableOrderContext order(final String clOrdId) {
        OrderContext immutable = new OrderContext(
                ORDER_ID, clOrdId, 1, SESSION_ID,
                0, 0, 0, 1_000_000L, 100L, 0L, 0L, 1, FIRM_ID, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        MutableOrderContext ctx = new MutableOrderContext(immutable, "AAPL", "ACCT1", "CLIENT");
        store.put(ctx);
        return ctx;
    }

    /// What the translator does when it accepts a cancel request.
    private void acceptCancel(final MutableOrderContext order, final String cancelClOrdId) {
        order.beginRequest(false, cancelClOrdId);
        store.updateClOrdId(ORDER_ID, cancelClOrdId);
        order.setCancelRequested(true);
    }

    private MatchingEvent refusal(final CommandType refused, final RefusalReason reason) {
        return event(ExecType.REJECTED, 0, refused.wireValue(), reason.wireValue());
    }

    private MatchingEvent event(final ExecType execType, final long leaves, final int refused) {
        return event(execType, leaves, refused, 0);
    }

    private MatchingEvent event(final ExecType execType, final long leaves, final int refused, final int reason) {
        final long seq = seqNo++;
        return new MatchingEvent() {
            @Override public int eventType() { return 1; }
            @Override public long orderId() { return ORDER_ID; }
            @Override public int execType() { return execType.wireValue(); }
            @Override public long fillPrice() { return 0L; }
            @Override public long fillQuantity() { return 0L; }
            @Override public long leavesQuantity() { return leaves; }
            @Override public long cumulativeQuantity() { return 0L; }
            @Override public long eventSeqNo() { return seq; }
            @Override public long receiptTimestampNs() { return 0L; }
            @Override public long executionTimestampNs() { return 0L; }
            @Override public String clOrdId() { return ""; }
            @Override public int refusedCommandType() { return refused; }
            @Override public int refusalReason() { return reason; }
        };
    }

    /// A live session that records every framed message sent on it.
    private Session session() {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("CLIENT");
        when(session.compositeKey()).thenReturn(key);
        when(session.trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong()))
                .thenAnswer(invocation -> {
                    DirectBuffer buffer = invocation.getArgument(0);
                    int offset = invocation.getArgument(1);
                    int length = invocation.getArgument(2);
                    byte[] copy = new byte[length];
                    buffer.getBytes(offset, copy);
                    sent.add(new String(copy, StandardCharsets.US_ASCII));
                    return 1L;
                });
        return session;
    }

    /// The application body of a framed message (from `35=` up to the checksum), with `|` for
    /// the field separator and the session header fields removed.
    private static String body(final String frame) {
        String text = frame.replace('\u0001', '|');
        int start = text.indexOf("|35=") + 1;
        int end = text.lastIndexOf("10=");
        String withHeader = text.substring(start, end);
        // header after 35: 49, 56, 34, 52
        int afterHeader = withHeader.indexOf("|52=");
        afterHeader = withHeader.indexOf('|', afterHeader + 1) + 1;
        return withHeader.substring(0, withHeader.indexOf('|') + 1) + withHeader.substring(afterHeader);
    }
}
