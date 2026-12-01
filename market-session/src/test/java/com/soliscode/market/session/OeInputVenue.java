/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InMemoryMembershipService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/// T-0182: one translator with its own order store, for one case of an input parity test. It records
/// what the venue made of a request: the command's arguments, the order's context and every reject
/// with its code and text, none of them a type of the plugin API.
public final class OeInputVenue {
    private final OrderContextStore store = new OrderContextStore();
    private final List<String> outcome = new ArrayList<>();
    private final String catalog;
    private final ArtioFixTranslator translator;
    private String participant = "CLIENT1";

    /// Creates the venue.
    ///
    /// @param everyFeature every order feature enabled, or the main ones alone
    /// @param policy what a replace may do to `ExecInst`
    public OeInputVenue(final boolean everyFeature, final ExecInstCancelReplacePolicy policy) {
        catalog = everyFeature ? "every-feature " : "main-features ";
        InMemoryInstrumentService instruments = new InMemoryInstrumentService();
        instruments.applyInstrumentCreated(
                new Instrument(1, "AAPL", PriceScale.parse("0.01"), PriceScale.parse("1"),
                        PriceScale.parse("1000"), 1, 0, TradingMode.BOTH,
                        0, 0, false, null, 0, 0, false, false, "DEFAULT", 0, 0),
                Principal.SYSTEM);
        InMemoryMembershipService membership = new InMemoryMembershipService();
        membership.applyFirmCreated(new Firm(1, "firm1", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyAccountCreated(
                new Account(1, 1, "ACCT1", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L), Principal.SYSTEM);
        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo(
                "MARKET", "CLIENT1", 0, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(), true));
        registry.bindSessionId(1, Objects.requireNonNull(registry.get("MARKET", "CLIENT1")));
        MarketStateManager market = new MarketStateManager();
        market.open();
        SessionTradingStateCache states = new SessionTradingStateCache();
        states.setState(1, TradingState.CONTINUOUS);
        PreTradeValidator validator = new PreTradeValidator(
                instruments, new LastTradePriceCache(16), new BestPriceCache(16),
                market, states, registry, new KillSwitchRegistry(), membership,
                new RateLimitChecker(MessageWeightTable.allOnes(), RateLimitSettings.withDefaults(true)),
                Long.MAX_VALUE, Long.MAX_VALUE, Integer.MAX_VALUE);
        translator = new ArtioFixTranslator(instruments, membership, registry, store, validator,
                new RecordingFactory(outcome), features(everyFeature), policy);
        translator.setVenueZone(ZoneOffset.UTC);
    }

    /// A raw FIX 4.4 message, with its outcome.
    String order(final String body) {
        UnsafeBuffer message = fix("D", body);
        run(() -> translator.translateNewOrder(message, 0, message.capacity(), 1, 1L, 0, "CLIENT1", 0, null,
                new Rejects(outcome)));
        return catalog + "D " + body + " => " + outcome + " " + context();
    }

    /// A raw FIX 4.4 message, with its outcome.
    String replace(final String side, final String original, final String body) {
        UnsafeBuffer first = fix("D", "11=O-1|55=AAPL|54=" + side + "|38=100|" + original);
        run(() -> translator.translateNewOrder(first, 0, first.capacity(), 1, 1L, 0, "CLIENT1", 0, null,
                new Rejects(outcome)));
        String before = outcome + " " + context();
        outcome.clear();
        UnsafeBuffer message = fix("G", body);
        run(() -> translator.translateCancelReplace(message, 0, message.capacity(), 1, 0, "CLIENT1", 0, null,
                new Rejects(outcome)));
        return catalog + "G " + body + " of " + side + " " + original + " " + before + " => " + outcome + " "
                + context();
    }

    /// A raw FIX 4.4 message, with its outcome.
    String massCancel(final String body) {
        UnsafeBuffer message = fix("q", body);
        run(() -> outcome.add(described(translator.translateMassCancelRequest(
                message, 0, message.capacity(), new Rejects(outcome))).replace('\0', '0')));
        return catalog + "q " + body + " => " + outcome;
    }

    /// A new order from any protocol's view, with its outcome.
    ///
    /// @param label what was sent
    /// @param view the request
    /// @return the label and the outcome
    public String order(final String label, final OeNewOrderView view) {
        run(() -> translator.newOrder(view, 1, 1L, 0, "CLIENT1", 0, null, new Rejects(outcome)));
        return catalog + "D " + label + " => " + outcome + " " + context();
    }

    /// A replace of the order already sent, from any protocol's view, with its outcome.
    ///
    /// @param label what was sent
    /// @param view the request
    /// @return the label, what the order was before and the outcome
    public String replace(final String label, final OeCancelReplaceView view) {
        String before = outcome + " " + context();
        outcome.clear();
        run(() -> translator.cancelReplace(view, 1, 0, participant, 0, null, new Rejects(outcome)));
        return catalog + "G " + label + " of " + before + " => " + outcome + " " + context();
    }

    /// A cancel of the order already sent, from any protocol's view, with its outcome.
    ///
    /// @param label what was sent
    /// @param view the request
    /// @return the label, what the order was before and the outcome
    public String cancel(final String label, final OeCancelView view) {
        String before = outcome + " " + context();
        outcome.clear();
        run(() -> translator.cancel(view, 1, participant, null, new Rejects(outcome)));
        return catalog + "F " + label + " of " + before + " => " + outcome + " " + context();
    }

    /// Sets whose the cancels and replaces that follow are, from their views: at first `CLIENT1`, whose
    /// the orders are.
    ///
    /// @param compId the participant's CompID
    void participant(final String compId) {
        participant = compId;
    }

    /// Sets the dialect the requests that follow are read in, as the acceptor does for each session.
    ///
    /// @param dialect the dialect
    public void dialect(final OeFixFormatPlugin dialect) {
        translator.dialect(dialect);
    }

    /// Writes this run's outcomes to `target/` and compares them with the recording.
    ///
    /// @param name the recording's name
    /// @param actual this run's outcomes
    /// @throws IOException if a file cannot be read or written
    public static void compareWithRecording(final String name, final List<String> actual) throws IOException {
        Path written = Path.of("target", name + ".actual.txt");
        Files.createDirectories(Objects.requireNonNull(written.getParent()));
        Files.write(written, actual, StandardCharsets.UTF_8);
        assertThat(actual).as("recorded by the code from before the change; this run's is in %s", written)
                .containsExactlyElementsOf(recording("/" + name + ".txt.gz"));
    }

    private static List<String> recording(final String resource) throws IOException {
        try (InputStream in = OeInputVenue.class.getResourceAsStream(resource)) {
            assertThat(in).as("the recording %s", resource).isNotNull();
            try (InputStream text = new GZIPInputStream(Objects.requireNonNull(in))) {
                return new String(text.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
            }
        }
    }

    private void run(final Runnable step) {
        try {
            step.run();
        } catch (final RuntimeException e) {
            outcome.add("threw " + e.getClass().getSimpleName());
        }
    }

    /// A mass cancel as it was recorded, when its descriptor had these four components. The one it
    /// has gained must be empty: FIX 4.4 finds no problem.
    private static String described(final ArtioFixTranslator.@Nullable MassCancelRequestDescriptor d) {
        if (d == null) {
            return "null";
        }
        assertThat(d.problem()).as("FIX 4.4 finds no problem").isNull();
        return "MassCancelRequestDescriptor[clOrdId=" + d.clOrdId() + ", massCancelRequestType="
                + d.massCancelRequestType() + ", symbol=" + d.symbol() + ", instrumentId=" + d.instrumentId() + "]";
    }

    /// The stored order, with any replacement pending on it; the receipt time is left out.
    private String context() {
        MutableOrderContext c = store.get(1L);
        if (c == null) {
            return "no order";
        }
        MutableOrderContext.PendingRequest pending = c.pendingRequest();
        return "order " + c.clOrdId() + " side=" + c.side() + " type=" + c.orderType() + " tif="
                + c.timeInForce() + " px=" + c.price() + " stop=" + c.stopPx() + " qty=" + c.quantity()
                + " display=" + c.displayQuantity() + " min=" + c.minQuantity() + " leaves=" + c.leavesQty()
                + " account=" + c.account() + " execInst=" + c.execInst() + " peg=" + c.pegType() + "/"
                + c.pegOffset() + "/" + c.pegLimitPrice() + " expires=" + c.gtdExpireAt() + "/"
                + c.expireDate() + " pendingReplace=" + c.isPendingReplace()
                + (pending == null ? "" : " replacement=" + replacement(pending));
    }

    private static String replacement(final MutableOrderContext.PendingRequest pending) {
        var r = pending.replacement();
        return r == null ? "none" : r.clOrdId() + " side=" + r.side() + " type=" + r.orderType() + " tif="
                + r.timeInForce() + " px=" + r.price() + " stop=" + r.stopPx() + " qty=" + r.quantity()
                + " execInst=" + r.execInst() + " peg=" + r.pegType() + " expires=" + r.gtdExpireAt();
    }

    private static UnsafeBuffer fix(final String msgType, final String pipeDelimitedBody) {
        String body = "35=" + msgType + '\u0001' + pipeDelimitedBody.replace('|', '\u0001');
        String message = "8=FIX.4.4\u00019=" + body.length() + '\u0001' + body + "10=000\u0001";
        return new UnsafeBuffer(message.getBytes(StandardCharsets.US_ASCII));
    }

    /// The main order features alone (no short sales, pegs or execution instructions), or every one.
    private static MarketFeatureSet features(final boolean every) {
        return new MarketFeatureSet(
                EnumSet.allOf(OrderTypeFeature.class),
                EnumSet.allOf(TifFeature.class),
                every ? EnumSet.allOf(SideFeature.class) : EnumSet.of(SideFeature.BUY, SideFeature.SELL),
                every ? EnumSet.allOf(PegTypeFeature.class) : EnumSet.noneOf(PegTypeFeature.class),
                every ? EnumSet.allOf(ExecInstFeature.class) : EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
    }

    /// Records each reject with its code and text.
    private record Rejects(List<String> outcome) implements RejectSink {
        @Override
        public void rejectOrder(final long orderId, final String reason) {
            outcome.add("rejectOrder " + reason);
        }

        @Override
        public void rejectOrderWithReason(final long orderId, final int ordRejReason, final String reason) {
            outcome.add("rejectOrder 103=" + ordRejReason + " " + reason);
        }

        @Override
        public void rejectCancel(final String reason) {
            outcome.add("rejectCancel " + reason);
        }

        @Override
        public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                final String reason) {
            outcome.add("rejectCancel 102=" + cxlRejReason + " order=" + (order != null) + " " + reason);
        }

        @Override
        public void onOrderSuspended(final MutableOrderContext ctx) {
            outcome.add("suspended");
        }
    }

    /// Records each command's arguments; the receipt time is left out.
    private record RecordingFactory(List<String> outcome) implements ArtioFixTranslator.MatchingCommandFactory {
        @Override
        public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            outcome.add("new " + List.of(sessionId, instrumentId, orderId, side, orderType, accountId, firmId,
                    price, stopPrice, qty, displayQty, minQty, timeInForce, clOrdId, pegType, pegOffset,
                    pegLimitPrice, execInstFlags));
            return mock(MatchingCommand.class);
        }

        @Override
        public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
            outcome.add("cancel " + List.of(sessionId, instrumentId, orderId));
            return mock(MatchingCommand.class);
        }

        @Override
        public MatchingCommand cancelReplace(final int sessionId, final int instrumentId, final long orderId,
                final int side, final int orderType, final int accountId, final int firmId,
                final long price, final long stopPrice, final long qty, final long displayQty,
                final long minQty, final int timeInForce, final long receiptTimestampNs, final String clOrdId,
                final byte pegType, final int pegOffset, final long pegLimitPrice, final int execInstFlags) {
            outcome.add("replace " + List.of(sessionId, instrumentId, orderId, side, orderType, accountId, firmId,
                    price, stopPrice, qty, displayQty, minQty, timeInForce, clOrdId, pegType, pegOffset,
                    pegLimitPrice, execInstFlags));
            return mock(MatchingCommand.class);
        }
    }
}
