/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.fixoe.spi.OeCancelRejectView;
import com.soliscode.market.api.fixoe.spi.OeExecReportView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelReportView;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelReplaceRequestEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.market.session.artiogen.builder.OrderMassCancelRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;

/// The FIX acceptor's [OrderEntryCore] over a real translator and order-context store, for the tests
/// of another protocol's requests and their parity with FIX (Feature 042, T-0433): instruments `AAPL`
/// (id 1), `UST10Y` (id 2, CUSIP `91282CJL6`) and [#LONG_SYMBOL] (id 3), firm [#FIRM] with account `ACCT1`, session
/// [#SESSION_ID] for [#COMP_ID]; matching commands and mass cancel reports recorded as text.
///
/// [#fix] runs a FIX message as the acceptor does (`dispatchOrderRequest`, the mass cancel's
/// translation), so that a test compares a FIX request's outcome with another protocol's.
public final class OrderEntryCoreFixture {

    /// The session id the fixture's session is bound to.
    public static final int SESSION_ID = 1;

    /// The session's client CompID.
    public static final String COMP_ID = "CLIENT1";

    /// The session's firm.
    public static final int FIRM = 7;

    /// The symbol of instrument 3: as long as the longest value a FIX decoder keeps.
    public static final String LONG_SYMBOL = "L".repeat(64);

    private final List<String> commands = new ArrayList<>();
    private final List<String> reports = new ArrayList<>();
    private final OrderContextStore orderContextStore = new OrderContextStore();
    private final ArtioFixTranslator translator;
    private final ArtioOrderEntryCore core;
    private final OrderEntrySink sink = new RecordingSink();
    private final OrderEntryOrigin origin;
    /// T-0543: the shard that the commands go to with their client blocks and the number of the
    /// client's message, as the acceptor dispatches them.
    private final NewOrderBlocksTest.BlockTransport logShard = new NewOrderBlocksTest.BlockTransport();
    @SuppressWarnings("unchecked")
    private final SessionDispatcher dispatcher = new SessionDispatcher(new Transport[] {logShard},
            new int[] {0, 0, 0, 0});
    private final List<String> dispatchedClOrdIds = new ArrayList<>();
    private boolean failDispatch;
    private long massCancelReportResult = 1L;

    /// Creates the fixture.
    ///
    /// @param registry the session registry, which the fixture registers its session in when it does
    ///     not know it
    /// @param semantics the mass cancel's TotalAffectedOrders semantics
    public OrderEntryCoreFixture(final SessionRegistry registry, final MassCancelTotalAffectedSemantics semantics) {
        this(registry, semantics, new RateLimitChecker(MessageWeightTable.allOnes(),
                RateLimitSettings.withDefaults(true)), new ConcurrentHashMap<>(), null);
    }

    /// Creates the fixture over another protocol's sessions: their registry, rate-limit states,
    /// throttle and checker, so that the core runs the throttle's step 11 for them as the acceptor's
    /// does.
    ///
    /// @param limits the sessions
    public OrderEntryCoreFixture(final OrderEntrySessionsFixture limits) {
        this(limits.registry(), MassCancelTotalAffectedSemantics.DISPATCHED, limits.checker(), limits.contexts(),
                limits.throttle());
    }

    private OrderEntryCoreFixture(final SessionRegistry registry, final MassCancelTotalAffectedSemantics semantics,
            final RateLimitChecker checker, final Map<Integer, SessionRateLimitContext> rateLimits,
            final @Nullable ArtioThrottle throttle) {
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(new Instrument(1, "AAPL", 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(2, "UST10Y", 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0, InstrumentConfigOverrides.NONE,
                new InstrumentReference("TNOTE", "91282CJL6", SecurityIdSource.CUSIP, null, null, null, "USD")),
                Principal.SYSTEM);
        instruments.applyInstrumentCreated(new Instrument(3, LONG_SYMBOL, 1, 0, 0, 1, 0, TradingMode.ORDER,
                0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0), Principal.SYSTEM);
        InMemoryMembershipService membership = new InMemoryMembershipService();
        membership.applyFirmCreated(new Firm(FIRM, "firm7", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyAccountCreated(new Account(1, FIRM, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L),
                Principal.SYSTEM);
        if (registry.get("VENUE", COMP_ID) == null) {
            registry.register(new SessionRegistry.SessionInfo("VENUE", COMP_ID, FIRM,
                    SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        }
        if (registry.getBySessionId(SESSION_ID) == null) {
            SessionRegistry.SessionInfo info = registry.get("VENUE", COMP_ID);
            if (info != null) {
                registry.bindSessionId(SESSION_ID, info);
            }
        }
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache states = new SessionTradingStateCache();
        states.setState(1, TradingState.CONTINUOUS);
        states.setState(2, TradingState.CONTINUOUS);
        PreTradeValidator validator = new PreTradeValidator(instruments, new LastTradePriceCache(16),
                new BestPriceCache(16), market, states, registry, new KillSwitchRegistry(), membership,
                checker, Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        translator = new ArtioFixTranslator(instruments, membership, registry, orderContextStore, validator,
                new RecordingCommands(commands));
        core = new ArtioOrderEntryCore(translator, orderContextStore, new OrderIdSource(null), rateLimits, throttle,
                this::dispatch, () -> 1_800_000_000_000L, (id, asked) -> asked, semantics, 5, null);
        origin = new OrderEntryOrigin(SESSION_ID, FIRM, COMP_ID, sink);
    }

    /// Creates the fixture with its own registry and the `DISPATCHED` semantics.
    public OrderEntryCoreFixture() {
        this(new SessionRegistry(), MassCancelTotalAffectedSemantics.DISPATCHED);
    }

    private boolean dispatch(final @Nullable MatchingCommand cmd, final @Nullable RejectSink rejects) {
        if (cmd == null) {
            return true;
        }
        if (failDispatch) {
            new MatchingDispatchFailureHandler(orderContextStore).onDispatchFailure(cmd, rejects);
            return false;
        }
        commands.add("dispatched " + cmd.commandType() + " " + cmd.orderId());
        dispatchedClOrdIds.add(cmd.clOrdId());
        return translator.blocks().dispatch(dispatcher, cmd); // T-0543: as the acceptor's dispatchMatching
    }

    /// T-0543: returns the dispatcher to the fixture's shard, for a session's logon and logoff
    /// entries.
    ///
    /// @return the dispatcher
    public SessionDispatcher dispatcher() {
        return dispatcher;
    }

    /// T-0543: returns the number of the client's message that each dispatched command carried, in
    /// order.
    ///
    /// @return the client sequence numbers
    public List<Long> clientSequences() {
        return logShard.commandSequences;
    }

    /// T-0543: returns the `ClOrdID` that each dispatched command carried, in order: empty for a
    /// command that has none.
    ///
    /// @return the commands' `ClOrdID`s
    public List<String> commandClOrdIds() {
        return dispatchedClOrdIds;
    }

    /// T-0543: returns the client block of each command dispatched with one, in order.
    ///
    /// @return the blocks, decoded
    public List<ClientBlock.Order> blocks() {
        List<ClientBlock.Order> decoded = new ArrayList<>();
        for (final byte[] bytes : logShard.sent) {
            decoded.add(ClientBlock.decode(bytes, 0, bytes.length));
        }
        return decoded;
    }

    /// T-0543: returns the sessions' logon and logoff entries and the commands, in the order that
    /// the shard was given them: `logon <session> <CompID> <sequence>`, `logoff ...`, or
    /// `command <type>`.
    ///
    /// @return what the shard was given, as text
    public List<String> entries() {
        List<String> entries = new ArrayList<>();
        int session = 0;
        for (final String kind : logShard.order) {
            if ("logon".equals(kind) || "logoff".equals(kind)) {
                NewOrderBlocksTest.SessionEntry entry = logShard.sessions.get(session++);
                entries.add(kind + " " + entry.sessionNumber() + " " + entry.senderCompId() + " "
                        + entry.clientSequence());
            } else {
                entries.add(kind.replace("block:", "command ").replace("command:", "command "));
            }
        }
        return entries;
    }

    /// Sets the answer to a mass cancel that names no instrument the venue knows.
    ///
    /// @param answer the answer
    public void unknownInstrument(final MassCancelUnknownInstrument answer) {
        core.massCancelUnknownInstrument(answer);
    }

    /// Sets the dialect the requests that follow are read in, as the acceptor does for each session.
    ///
    /// @param dialect the dialect
    public void dialect(final OeFixFormatPlugin dialect) {
        translator.dialect(dialect);
    }

    /// Returns the core.
    ///
    /// @return the core
    public OrderEntryCore core() {
        return core;
    }

    /// Returns the session's origin, its sink the fixture's.
    ///
    /// @return the origin
    public OrderEntryOrigin origin() {
        return origin;
    }

    /// Returns every command built and dispatched, as text, in order.
    ///
    /// @return the commands
    public List<String> commands() {
        return commands;
    }

    /// Returns every report given to the fixture's sink, as text, in order.
    ///
    /// @return the reports
    public List<String> reports() {
        return reports;
    }

    /// Makes every later dispatch fail as a full queue does.
    ///
    /// @param fail whether it fails
    public void failDispatch(final boolean fail) {
        this.failDispatch = fail;
    }

    /// Makes the fixture's sink refuse every later report as a store that failed does.
    ///
    /// @param refuse whether it refuses
    public void refuseReports(final boolean refuse) {
        massCancelReportResult(refuse ? OrderEntrySink.NOT_STORED : 1L);
    }

    /// Sets what the sink returns for a mass cancel's report.
    ///
    /// @param result the result
    public void massCancelReportResult(final long result) {
        this.massCancelReportResult = result;
    }

    /// Records the confirmation of one of a `CONFIRMED` mass cancel's cancels.
    ///
    /// @param orderId the cancelled order
    public void confirmCancel(final long orderId) {
        core.recordMassCancelConfirmation(orderId);
    }

    /// Returns whether an order with the ClOrdID is known.
    ///
    /// @param clOrdId the ClOrdID
    /// @return whether it is
    public boolean knows(final String clOrdId) {
        return orderContextStore.isClOrdIdUsed(clOrdId);
    }

    /// Stores a live order of the session.
    ///
    /// @param orderId its id
    /// @param clOrdId its ClOrdID
    /// @param symbol its symbol (AAPL is instrument 1, UST10Y 2 and [#LONG_SYMBOL] 3)
    /// @param qty its quantity
    public void seedOrder(final long orderId, final String clOrdId, final String symbol, final long qty) {
        OrderContext immutable = new OrderContext(orderId, clOrdId,
                LONG_SYMBOL.equals(symbol) ? 3 : "UST10Y".equals(symbol) ? 2 : 1, SESSION_ID, 0, 2, 0,
                10_000L, qty, 0L, 0L, 0, FIRM, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        orderContextStore.put(new MutableOrderContext(immutable, symbol, null, COMP_ID));
    }

    /// Returns the order contexts.
    ///
    /// @return the store
    public OrderContextStore store() {
        return orderContextStore;
    }

    /// Returns a stored order's context.
    ///
    /// @param orderId its id
    /// @return its context
    public MutableOrderContext order(final long orderId) {
        MutableOrderContext ctx = orderContextStore.get(orderId);
        if (ctx == null) {
            throw new IllegalStateException("no order " + orderId);
        }
        return ctx;
    }

    /// Runs a FIX order-entry message as the acceptor does.
    ///
    /// @param message a NewOrderSingle, OrderCancelRequest, OrderCancelReplaceRequest or
    ///     OrderMassCancelRequest
    /// @param rejects where its refusals go
    public void fix(final Encoder message, final RejectSink rejects) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(message);
        MatchingCommand cmd;
        if (message instanceof NewOrderSingleEncoder) {
            cmd = translator.translateNewOrder(f.buffer(), f.offset(), f.length(), SESSION_ID,
                    core.nextOrderId(SESSION_ID), FIRM, COMP_ID, 0, null, rejects);
        } else if (message instanceof OrderCancelRequestEncoder) {
            cmd = translator.translateCancel(f.buffer(), f.offset(), f.length(), SESSION_ID, COMP_ID, null,
                    rejects);
        } else if (message instanceof OrderCancelReplaceRequestEncoder) {
            cmd = translator.translateCancelReplace(f.buffer(), f.offset(), f.length(), SESSION_ID, FIRM, COMP_ID, 0,
                    null, rejects);
        } else if (message instanceof OrderMassCancelRequestEncoder) {
            core.massCancel(translator.translateMassCancelRequest(f.buffer(), f.offset(), f.length(), null), origin,
                    rejects);
            return;
        } else {
            throw new IllegalArgumentException("not an order-entry message: " + message);
        }
        dispatch(cmd, rejects);
    }

    /// Runs a FIX mass cancel, given as text, as the acceptor does, in the dialect set by [#dialect].
    ///
    /// @param message the whole message, with `|` for each SOH
    /// @param rejects where its refusals go
    public void rawMassCancel(final String message, final RejectSink rejects) {
        byte[] bytes = message.replace('|', '\u0001').getBytes(StandardCharsets.ISO_8859_1);
        core.massCancel(translator.translateMassCancelRequest(new UnsafeBuffer(bytes), 0, bytes.length, null), origin,
                rejects);
    }

    /// A [RejectSink] keeping each reject as text: `order <OrdRejReason> <text>` and
    /// `cancel <CxlRejReason> <order id or none> <text>`.
    public static final class RecordingRejects implements RejectSink {
        private final List<String> rejects = new ArrayList<>();

        /// Returns the rejects.
        ///
        /// @return them, in order
        public List<String> rejects() {
            return rejects;
        }

        @Override
        public void rejectOrder(final long orderId, final String reason) {
            rejectOrderWithReason(orderId, 0, reason);
        }

        @Override
        public void rejectOrderWithReason(final long orderId, final int ordRejReason, final String reason) {
            rejects.add("order " + ordRejReason + " " + reason);
        }

        @Override
        public void rejectCancel(final String reason) {
            rejectCancel(0, null, reason);
        }

        @Override
        public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                final String reason) {
            rejects.add("cancel " + cxlRejReason + " " + (order != null ? order.orderId() : "none") + " " + reason);
        }

        @Override
        public void rejectBusiness(final int businessRejectReason, final String refId, final String reason) {
            rejects.add("business " + businessRejectReason + " " + refId + " " + reason);
        }
    }

    /// The session's sink: each report kept as text.
    private final class RecordingSink implements OrderEntrySink {
        @Override
        public long report(final OeExecReportView view, final boolean possResend, final int shard,
                final long journalPosition) {
            reports.add("report " + view.execType() + " " + view.orderId());
            return 1L;
        }

        @Override
        public long cancelReject(final OeCancelRejectView view, final int shard, final long journalPosition) {
            reports.add("cancel reject " + view.orderId() + " " + view.text());
            return 1L;
        }

        @Override
        public long massCancelReport(final OeMassCancelReportView view, final int shard, final long journalPosition) {
            reports.add("mass cancel " + view.clOrdId() + " " + view.massCancelRequestType() + " "
                    + view.massCancelResponse() + " " + (view.hasTotalAffectedOrders() ? view.totalAffectedOrders()
                    : "-") + " " + (view.hasMassCancelRejectReason() ? view.massCancelRejectReason() : "-") + " "
                    + view.text());
            return massCancelReportResult;
        }

        @Override
        public boolean isLive() {
            return true;
        }

        @Override
        public String participantCompId() {
            return COMP_ID;
        }

        @Override
        public boolean sameSessionAs(final OrderEntrySink other) {
            return other == this;
        }
    }

    /// Builds each command as text: every field, but the time of receipt.
    private record RecordingCommands(List<String> built) implements ArtioFixTranslator.MatchingCommandFactory {

        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId, final long price,
                final long stopPrice, final long qty, final long displayQty, final long minQty, final int timeInForce,
                final long receiptTimestampNs, final String clOrdId, final byte pegType, final int pegOffset,
                final long pegLimitPrice, final int execInstFlags) {
            built.add("new " + describe(sessionId, instrumentId, orderId, side, orderType, accountId, firmId, price,
                    stopPrice, qty, displayQty, minQty, timeInForce, clOrdId, pegType, pegOffset, pegLimitPrice,
                    execInstFlags));
            return command(1, sessionId, instrumentId, orderId);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            built.add("cancel " + sessionId + " " + instrumentId + " " + orderId);
            // T-0543: a command that takes the cancel's ClOrdID, as the venue's mutable command does
            return new NewOrderBlocksTest.NamedCommand(2, instrumentId, sessionId, orderId);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId, final long price,
                final long stopPrice, final long qty, final long displayQty, final long minQty, final int timeInForce,
                final long receiptTimestampNs, final String clOrdId, final byte pegType, final int pegOffset,
                final long pegLimitPrice, final int execInstFlags) {
            built.add("replace " + describe(sessionId, instrumentId, orderId, side, orderType, accountId, firmId,
                    price, stopPrice, qty, displayQty, minQty, timeInForce, clOrdId, pegType, pegOffset,
                    pegLimitPrice, execInstFlags));
            return command(3, sessionId, instrumentId, orderId);
        }

        private static String describe(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId, final long price,
                final long stopPrice, final long qty, final long displayQty, final long minQty, final int timeInForce,
                final String clOrdId, final byte pegType, final int pegOffset, final long pegLimitPrice,
                final int execInstFlags) {
            return List.of(sessionId, instrumentId, orderId, side, orderType, accountId, firmId, price, stopPrice, qty,
                    displayQty, minQty, timeInForce, clOrdId, pegType, pegOffset, pegLimitPrice, execInstFlags)
                    .toString();
        }

        private static MatchingCommand command(final int type, final int sessionId, final int instrumentId,
                final long orderId) {
            return new MatchingCommand() {
                @Override public int commandType() { return type; }

                @Override public int sessionId() { return sessionId; }

                @Override public int instrumentId() { return instrumentId; }

                @Override public long orderId() { return orderId; }

                @Override public int side() { return 0; }

                @Override public int orderType() { return 0; }

                @Override public int accountId() { return 0; }

                @Override public int firmId() { return 0; }

                @Override public long price() { return 0; }

                @Override public long stopPrice() { return 0; }

                @Override public long quantity() { return 0; }

                @Override public long displayQuantity() { return 0; }

                @Override public long minQuantity() { return 0; }

                @Override public long receiptTimestampNs() { return 0; }

                @Override public String clOrdId() { return ""; }
            };
        }
    }
}
