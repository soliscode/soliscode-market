/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.EnumSet;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SecurityIdSource;
import com.soliscode.market.api.TradingDates;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.FeatureSetHolder;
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
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.session.ArtioFixDecoders.QuoteRequestAcceptor;
import com.soliscode.market.session.fixoe.OeExecInsts;
import com.soliscode.market.session.fixoe.OeNumericCodes;
import com.soliscode.market.session.fixoe.OeSessionSetup;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;


/// Decodes inbound FIX 4.4 bytes into domain [MatchingCommand] and [RfqCommand] values.
///
/// **Inbound shape.** Each `translate*` method takes the body bytes Artio's
/// `SessionHandler.onMessage` delivers, as `(DirectBuffer, offset, length)`, runs a per-method
/// `OtfMessageAcceptor` over an Artio `OtfParser` to snapshot the tags it needs, and builds the
/// domain command. A refusal goes to the [RejectionCallback], which sends the FIX reply.
///
/// Thread safety: session thread (T1) only — one instance per session.
public final class ArtioFixTranslator implements VenueClockAware {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioFixTranslator.class);

    // Canonical order-entry codes (OeCodes): the dialect plugin maps its wire values to these.
    // Time in force
    /// T-0271: the most RFQs whose QuoteReqIDs are remembered.
    private static final int RFQ_MAPPINGS = 100_000;
    /// T-0301: FIX values used on RFQ refusals.
    /// T-0302: QuoteRequestRejectReason (658) values.
    private static final int QRR_UNKNOWN_SYMBOL = 1;
    private static final int QRR_EXCHANGE_CLOSED = 2;
    private static final int QRR_EXCEEDS_LIMIT = 3;
    /// T-0303: QuoteRequestRejectReason 4, Too Late to Enter: an ExpireTime already past.
    private static final int QRR_TOO_LATE = 4;
    private static final int QRR_NOT_AUTHORIZED = 6;
    /// T-0311: No Market for Instrument, for a request naming more dealers than the venue may invite.
    private static final int QRR_NO_MARKET = 8;
    private static final int[] NO_NAMED_DEALERS = new int[0];
    private static final int QRR_OTHER = 99;
    // Side
    private static final int FIX_SIDE_BUY = 1;
    private static final int FIX_SIDE_SELL = 2;

    // Artio packed MsgType of the order messages the dialect plugin decodes.
    private static final long MSG_TYPE_NEW_ORDER_SINGLE = 'D';
    private static final long MSG_TYPE_ORDER_CANCEL_REQUEST = 'F';
    private static final long MSG_TYPE_ORDER_CANCEL_REPLACE = 'G';
    private static final long MSG_TYPE_ORDER_MASS_CANCEL = 'q';

    /// Feature 041: why the last [#resolveInstrument] found no instrument (reject text).
    private String instrumentRefusal = "";
    /// Feature 041: the reject cause for [#instrumentRefusal].
    private RejectCause instrumentRefusalCause = RejectCause.UNKNOWN_SYMBOL;
    /// Feature 041: the symbol of the instrument the last [#resolveInstrument] found.
    private String resolvedSymbol = "";
    /// T-0487: whether an unknown pair came with a known symbol, or a known pair is not the symbol.
    private boolean instrumentConflict;
    /// The ClOrdID of the cancel/replace the last [#replacementTermsAccepted] accepted, built once
    /// for its duplicate check and its [#replacementContext].
    private String replacementClOrdId = "";
    private final InstrumentService instrumentService;
    private final MembershipService membershipService;
    @SuppressWarnings("UnusedVariable") // wired for future per-session FIX validation
    private final SessionRegistry sessionRegistry;
    private final OrderContextStore orderContextStore;
    private final PreTradeValidator preTradeValidator;
    private final MatchingCommandFactory commandFactory;
    private final FeatureSetHolder featureSet;
    private final ExecInstCancelReplacePolicy execInstCancelReplacePolicy;
    private final RejectCodeMapper rejectCodeMapper;
    // F-040: the order-entry dialect that decodes 35=D/F/G/q into the views this class validates.
    private OeFixFormatPlugin oePlugin; // T-0181: the current message's session's ([#dialect])
    private final DecodedRequest decoded = new DecodedRequest();
    private byte[] inboundCopy = new byte[0];
    /// T-0301: the RFQ ids, the clients' own and the venue's (at most [#RFQ_MAPPINGS] RFQs
    /// remembered, the oldest forgotten first). Shared with the RFQ response poller.
    private RfqIds rfqIds = new RfqIds(RFQ_MAPPINGS);
    /// T-0311: see [#setMaxNamedDealers].
    private int maxNamedDealers = 64;
    /// T-0357: `market.rfq.allow-negotiation` (Rule NEG-0).
    private boolean allowNegotiation;
    /// T-0303: the dealer's pass and QuoteStatusRequest.
    private final ArtioRfqInboundTranslator rfqInbound = new ArtioRfqInboundTranslator(this);
    /// T-0357: QuoteResponse (35=AJ), the requester's and, on a counter, the dealer's.
    private final ArtioQuoteResponseTranslator quoteResponses = new ArtioQuoteResponseTranslator(this);
    /// T-0355: a QuoteRequest that is an RFQ list.
    private final ArtioRfqListTranslator rfqLists = new ArtioRfqListTranslator(this);
    /// T-0425: a dealer's Quote (35=S) and QuoteCancel (35=Z).
    private final ArtioQuoteTranslator quotes = new ArtioQuoteTranslator(this);

    // Reusable per-translate-method snapshots + parser. Each method
    // resets its snapshot, runs the parser once, then reads the tags.
    private final QuoteRequestAcceptor quoteRequestAcceptor = new QuoteRequestAcceptor();

    /// T-0355: read with the QuoteRequest's groups, so that a list's lines are kept apart.
    private final RelatedSymbolsParser quoteRequestParser =
            new RelatedSymbolsParser(quoteRequestAcceptor, "QuoteRequest");

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// T-0230: the venue's time zone, in which an `ExpireDate` ends; see [#setVenueZone].
    private volatile ZoneId venueZone = ZoneOffset.UTC;
    /// T-0291: the instruments' trading dates, for a GTD order given only its ExpireDate.
    private volatile @Nullable TradingDates tradingDates;
    private final NewOrderBlocks blocks = new NewOrderBlocks(); // T-0520: the new order's client block
    private final OrderPriceTypes priceTypes = new OrderPriceTypes(); // T-0482: PriceType (423)
    private final OrderQtyTypes qtyTypes = new OrderQtyTypes(); // T-0483: QtyType (854)
    private final OrderTradingSessions tradingSessions = new OrderTradingSessions(); // T-0485: 386, 336, 625

    /// Creates a translator wired to the given session-layer services.
    /// Full constructor mirroring the QFJ {@code FIXTranslator}'s; see that class for
    /// per-arg documentation.
    ///
    /// @param instrumentServiceArg the instrument service
    /// @param membershipServiceArg the membership service
    /// @param sessionRegistryArg the session registry
    /// @param orderContextStoreArg the order context store
    /// @param preTradeValidatorArg the pre-trade validator
    /// @param commandFactoryArg the command factory
    /// @param featureSetArg the venue feature catalog
    /// @param execInstCancelReplacePolicyArg how to react to ExecInst on 35=G
    /// @param rejectCodeMapperArg resolves `OrdRejReason` from `RejectCause`
    /// @param oePluginArg the order-entry dialect plugin that decodes inbound order messages
    public ArtioFixTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg,
            final FeatureSetHolder featureSetArg,
            final ExecInstCancelReplacePolicy execInstCancelReplacePolicyArg,
            final RejectCodeMapper rejectCodeMapperArg,
            final OeFixFormatPlugin oePluginArg) {
        this.oePlugin = oePluginArg;
        this.instrumentService = instrumentServiceArg;
        this.membershipService = membershipServiceArg;
        this.sessionRegistry = sessionRegistryArg;
        this.orderContextStore = orderContextStoreArg;
        this.preTradeValidator = preTradeValidatorArg;
        this.commandFactory = commandFactoryArg;
        this.featureSet = featureSetArg;
        this.execInstCancelReplacePolicy = execInstCancelReplacePolicyArg;
        this.rejectCodeMapper = rejectCodeMapperArg;
    }

    /// Convenience constructor accepting an immutable [MarketFeatureSet]
    /// (wrapped in a fixed [FeatureSetHolder]). Used by tests and any caller
    /// that does not need runtime feature reconfiguration.
    ArtioFixTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg,
            final MarketFeatureSet featureSetArg,
            final ExecInstCancelReplacePolicy execInstCancelReplacePolicyArg,
            final RejectCodeMapper rejectCodeMapperArg) {
        this(instrumentServiceArg, membershipServiceArg, sessionRegistryArg, orderContextStoreArg,
                preTradeValidatorArg, commandFactoryArg, new FeatureSetHolder(featureSetArg),
                execInstCancelReplacePolicyArg, rejectCodeMapperArg, new Fix44OeStandardPlugin());
    }

    /// Convenience constructor with default [FixSpecRejectCodeMapper].
    ArtioFixTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg,
            final MarketFeatureSet featureSetArg,
            final ExecInstCancelReplacePolicy execInstCancelReplacePolicyArg) {
        this(instrumentServiceArg, membershipServiceArg, sessionRegistryArg, orderContextStoreArg,
                preTradeValidatorArg, commandFactoryArg, featureSetArg,
                execInstCancelReplacePolicyArg, new FixSpecRejectCodeMapper());
    }

    /// Convenience constructor with default policy (REJECT_ON_CHANGE).
    ArtioFixTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg,
            final MarketFeatureSet featureSetArg) {
        this(instrumentServiceArg, membershipServiceArg, sessionRegistryArg, orderContextStoreArg,
                preTradeValidatorArg, commandFactoryArg, featureSetArg,
                ExecInstCancelReplacePolicy.REJECT_ON_CHANGE);
    }

    /// Convenience constructor with permissive feature set (every value
    /// implemented today enabled). Test-only.
    ArtioFixTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg) {
        this(instrumentServiceArg, membershipServiceArg, sessionRegistryArg, orderContextStoreArg,
                preTradeValidatorArg, commandFactoryArg, permissiveFeatureSet());
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// T-0230: sets the venue's time zone (UTC until set). A good-till-date order with only an
    /// `ExpireDate` expires at the end of that day in this zone.
    ///
    /// @param venueZoneArg the venue's time zone
    public void setVenueZone(final ZoneId venueZoneArg) {
        this.venueZone = venueZoneArg;
    }

    /// T-0291: sets the instruments' trading dates, so that a good-till-date order given only an
    /// `ExpireDate` expires at the end of that trading day's session.
    ///
    /// @param tradingDatesArg the trading dates, or `null` for the end of the calendar day
    public void setTradingDates(final @Nullable TradingDates tradingDatesArg) {
        this.tradingDates = tradingDatesArg;
    }

    private static MarketFeatureSet permissiveFeatureSet() {
        return new MarketFeatureSet(
                EnumSet.of(OrderTypeFeature.LIMIT, OrderTypeFeature.MARKET,
                        OrderTypeFeature.STOP, OrderTypeFeature.STOP_LIMIT,
                        OrderTypeFeature.ICEBERG, OrderTypeFeature.PEGGED,
                        OrderTypeFeature.MOO, OrderTypeFeature.LOO,
                        OrderTypeFeature.MOC, OrderTypeFeature.LOC),
                EnumSet.of(TifFeature.DAY, TifFeature.GTC, TifFeature.IOC,
                        TifFeature.FOK, TifFeature.GTD,
                        TifFeature.OPG, TifFeature.CLO),
                EnumSet.of(SideFeature.BUY, SideFeature.SELL),
                EnumSet.of(PegTypeFeature.PRIMARY, PegTypeFeature.MIDPOINT,
                        PegTypeFeature.MARKET, PegTypeFeature.LAST),
                EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.of(QuoteFeature.RFQ),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.of(MarketDataFeature.SNAPSHOT, MarketDataFeature.INCREMENTAL),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
    }

    // ==================================================================
    // 35=D NewOrderSingle
    // ==================================================================

    /// Translates a `NewOrderSingle` (35=D) body into a [MatchingCommand].
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length in bytes
    /// @param sessionId the integer session identifier
    /// @param orderId the server-assigned order identifier
    /// @param firmId the firm identifier for the session
    /// @param senderCompId the FIX SenderCompID of the session
    /// @param restingOrderCount count of resting orders for throttle checks
    /// @param rateLimitCtx per-session rate-limit context, or `null`
    /// @param rejectCallback callback for sending rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected
    public @Nullable MatchingCommand translateNewOrder(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId,
            final long orderId,
            final int firmId,
            final String senderCompId,
            final int restingOrderCount,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectSink rejectCallback) {
        final OeNewOrderView a;
        try {
            a = decode(MSG_TYPE_NEW_ORDER_SINGLE, buffer, offset, length).newOrder();
        } catch (final RuntimeException e) {
            LOG.error("Failed to translate NewOrderSingle orderId={}", orderId, e);
            rejectWithCause(rejectCallback, orderId, RejectCause.INTERNAL_ERROR, "Internal error");
            return null;
        }
        return newOrder(a, sessionId, orderId, firmId, senderCompId, restingOrderCount, rateLimitCtx, rejectCallback);
    }

    /// Feature 042: a `NewOrderSingle`'s view into a [MatchingCommand], whichever protocol decoded
    /// it (design §4.1): every check after the decoding, the order context stored, the command built.
    ///
    /// @param a the request
    /// @param sessionId the integer session identifier
    /// @param orderId the server-assigned order identifier
    /// @param firmId the firm identifier for the session
    /// @param senderCompId the participant's CompID
    /// @param restingOrderCount count of resting orders for throttle checks
    /// @param rateLimitCtx per-session rate-limit context, or `null`
    /// @param rejectCallback where the refusals go
    /// @return a validated `MatchingCommand`, or `null` if rejected
    @Nullable MatchingCommand newOrder(final OeNewOrderView a, final int sessionId, final long orderId,
            final int firmId, final String senderCompId, final int restingOrderCount,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectSink rejectCallback) {
        try {
            int instrumentId = newOrderInstrument(a, orderId, rejectCallback);
            if (instrumentId < 0) {
                return null;
            }
            String symbol = resolvedSymbol;
            if (!newOrderShapeAccepted(a, orderId, rejectCallback)) {
                return null;
            }
            int domainSide = OeOrderMappings.domainSide(a.side());
            int pegType = newOrderPegType(a, orderId, domainSide, rejectCallback);
            if (pegType < 0) {
                return null;
            }
            int execInstMask = newOrderExecInst(a, orderId, rejectCallback);
            if (execInstMask < 0) {
                return null;
            }

            String account = a.hasAccount() ? a.account().toString() : null;
            OrderContext immutable = newOrderContext(a, orderId, instrumentId, sessionId, firmId, account,
                    (byte) pegType, execInstMask, rateLimitCtx);
            MutableOrderContext ctx = new MutableOrderContext(
                    immutable, symbol, account, senderCompId);
            if (!newOrderIdAndBlock(a, immutable, account, senderCompId, rejectCallback)) {
                return null;
            }

            long transactTimeMs = venueClock.millis();
            String rejection = preTradeValidator.validate(
                    immutable, instrumentId, rateLimitCtx, "D",
                    firmId, senderCompId, restingOrderCount, transactTimeMs);
            if (rejection != null) {
                if (!RateLimitChecker.throttled(rateLimitCtx)) { // a throttled order's reply is the session layer's
                    rejectWithCause(rejectCallback, orderId, ValidationCauses.infer(rejection), rejection);
                }
                return null;
            }
            return acceptNewOrder(immutable, ctx, rateLimitCtx, rejectCallback);

        } catch (final Exception e) {
            LOG.error("Failed to translate NewOrderSingle orderId={}", orderId, e);
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.INTERNAL_ERROR, "Internal error");
            return null;
        }
    }

    /// A new order's `ClOrdID` is free (T-0301: one id space per session with its RFQ QuoteIDs and
    /// QuoteRespIDs), and its client block fits a log entry (T-0520: a block is never cut).
    private boolean newOrderIdAndBlock(final OeNewOrderView a, final OrderContext order,
            final @Nullable String account, final String senderCompId, final RejectSink rejectCallback) {
        String clOrdId = order.clOrdId();
        if (orderContextStore.isClOrdIdTaken(clOrdId, order.sessionId(), senderCompId)
                || usedInRfq(order.sessionId(), clOrdId)) {
            rejectWithCause(rejectCallback, order.orderId(), RejectCause.DUPLICATE_CLORDID,
                    "Duplicate ClOrdID: " + clOrdId);
            return false;
        }
        if (!blocks.make(order, account, senderCompId, a.hasExecInst() ? a.rawExecInst() : null)) {
            rejectWithCause(rejectCallback, order.orderId(), RejectCause.ORDER_TOO_LONG, NewOrderBlocks.TOO_LONG_TEXT);
            return false;
        }
        return true;
    }

    /// {@return the client blocks of new orders (T-0520) and of replaces (T-0543)}
    public NewOrderBlocks blocks() {
        return blocks;
    }

    /// A `NewOrderSingle`'s values held exactly (T-0288) and its instrument (Feature 041 RD-4).
    ///
    /// @return the instrument id, or -1 when the order was refused
    private int newOrderInstrument(final OeNewOrderView a, final long orderId, final RejectSink rejectCallback) {
        if (RequestProblems.refused(a, orderId, oePlugin, rejectCodeMapper, rejectCallback)) { // T-0182: first
            return -1;
        }
        // T-0288: a price or quantity the venue cannot hold exactly is refused, never truncated.
        String inexact = a.inexactValue();
        if (inexact != null) {
            rejectWithCause(rejectCallback, orderId,
                    a.inexactValueTooLarge() ? RejectCause.EXCEEDS_LIMIT : RejectCause.VALIDATION_FAILED,
                    inexact);
            return -1;
        }

        // Feature 041 RD-4: by Symbol, by SecurityID, or both.
        int instrumentId = resolveInstrument(a.hasSymbol(), a.symbol(), a.securityId(), a.securityIdSource());
        if (instrumentId < 0) {
            rejectWithCause(rejectCallback, orderId, instrumentRefusalCause, instrumentRefusal);
        } else if (priceTypes.convert(a, preTradeValidator.priceBasis(instrumentId), resolvedSymbol, false)) {
            rejectWithCause(rejectCallback, orderId, priceTypes.cause(), priceTypes.refusal()); // T-0482
            return -1;
        } else if (OrderQtyTypes.present(a)
                && qtyTypes.refused(a, preTradeValidator.contractMultiplier(instrumentId), resolvedSymbol)) {
            rejectWithCause(rejectCallback, orderId, RejectCause.UNSUPPORTED_QTY_TYPE, qtyTypes.refusal()); // T-0483
            return -1;
        } else if (tradingSessions.refused(a, OrderTradingSessions.statedNewOrderTif(a))) { // T-0485
            rejectWithCause(rejectCallback, orderId, RejectCause.UNSUPPORTED_TRADING_SESSION,
                    tradingSessions.refusal());
            return -1;
        }
        return instrumentId;
    }

    /// A `NewOrderSingle`'s HandlInst, OrdType, TimeInForce and Side, each supported and coherent.
    ///
    /// @return `false` when the order was refused
    private boolean newOrderShapeAccepted(final OeNewOrderView a, final long orderId,
            final RejectSink rejectCallback) {
        if (a.hasHandlInst() && a.handlInst() != 1) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.INVALID_HANDL_INST,
                    "HandlInst must be 1 (automated private)");
            return false;
        }
        return newOrderTypeAccepted(a, orderId, rejectCallback)
                && newOrderTifAndSideAccepted(a, orderId, rejectCallback);
    }

    /// The order type: coherent with the TIF for an auction order, enabled in the venue's catalog,
    /// and an auction order's price present or absent as its type requires.
    private boolean newOrderTypeAccepted(final OeNewOrderView a, final long orderId,
            final RejectSink rejectCallback) {
        OeOrdType fixOrdType = a.orderType();
        OeTimeInForce fixTif = OrderTradingSessions.newOrderTif(a);
        if (!OeOrderMappings.isCoherentAuctionOrdTypeAndTif(fixOrdType, fixTif)) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.INCOHERENT_TIF_ORDTYPE,
                    "Incoherent OrdType/TIF combination");
            return false;
        }

        int auctionInternalOrderType = OeOrderMappings.mapAuctionOrdTypeAndTifToInternal(fixOrdType, fixTif);
        OrderTypeFeature otFeature = auctionInternalOrderType >= 0
                ? OeOrderMappings.mapInternalOrderTypeToFeature(auctionInternalOrderType)
                : OeOrderMappings.mapOrdTypeToFeature(fixOrdType);
        if (otFeature == null || !featureSet.supports(otFeature)) {
            String text = otFeature != null
                    ? FeatureRejectText.forValue(otFeature)
                    : "Unsupported OrdType value";
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.UNSUPPORTED_ORDER_TYPE, text);
            return false;
        }
        return auctionInternalOrderType < 0
                || auctionPriceAccepted(auctionInternalOrderType, a.hasPrice(), orderId, rejectCallback);
    }

    /// An auction order's price: none on MOO or MOC, one on LOO or LOC.
    private boolean auctionPriceAccepted(final int auctionInternalOrderType, final boolean priceSet,
            final long orderId, final RejectSink rejectCallback) {
        if (auctionInternalOrderType == OrderType.MOO.wireValue() && priceSet) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.SPURIOUS_PRICE, "MOO requires no Price");
            return false;
        }
        if (auctionInternalOrderType == OrderType.MOC.wireValue() && priceSet) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.SPURIOUS_PRICE, "MOC requires no Price");
            return false;
        }
        if (auctionInternalOrderType == OrderType.LOO.wireValue() && !priceSet) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.MISSING_REQUIRED_PRICE, "LOO requires Price");
            return false;
        }
        if (auctionInternalOrderType == OrderType.LOC.wireValue() && !priceSet) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.MISSING_REQUIRED_PRICE, "LOC requires Price");
            return false;
        }
        return true;
    }

    /// The TIF and the Side enabled in the venue's catalog, and a stop order neither IOC nor FOK.
    private boolean newOrderTifAndSideAccepted(final OeNewOrderView a, final long orderId,
            final RejectSink rejectCallback) {
        OeTimeInForce fixTif = OrderTradingSessions.newOrderTif(a);
        TifFeature tifFeature = OeOrderMappings.mapTifToFeature(fixTif);
        if (tifFeature != null && !featureSet.supports(tifFeature)) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.UNSUPPORTED_TIME_IN_FORCE,
                    FeatureRejectText.forValue(tifFeature));
            return false;
        }
        SideFeature sideFeature = OeOrderMappings.mapSideToFeature(a.side());
        if (sideFeature == null || !featureSet.supports(sideFeature)) {
            String text = sideFeature != null
                    ? FeatureRejectText.forValue(sideFeature)
                    : "Unsupported Side value";
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.UNSUPPORTED_SIDE, text);
            return false;
        }

        OeOrdType fixOrdType = a.orderType();
        boolean isStop = fixOrdType == OeOrdType.STOP || fixOrdType == OeOrdType.STOP_LIMIT;
        if (isStop && (fixTif == OeTimeInForce.IOC || fixTif == OeTimeInForce.FOK)) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.INCOHERENT_STOP_TIF,
                    "Stop orders may not be IOC or FOK");
            return false;
        }
        return true;
    }

    /// A `NewOrderSingle`'s peg type, its `PegPriceType (1094)` enabled in the venue's catalog.
    ///
    /// @return the [PegType] wire value ([PegType#NONE] for an order that is not pegged), or -1 when
    ///         the order was refused
    private int newOrderPegType(final OeNewOrderView a, final long orderId, final int domainSide,
            final RejectSink rejectCallback) {
        if (!a.hasPegPriceType()) {
            return PegType.NONE.wireValue();
        }
        int rawPegType = a.pegPriceType();
        PegTypeFeature pegFeature = OeOrderMappings.mapPegPriceTypeToFeature(rawPegType);
        if (pegFeature != null && !featureSet.supports(pegFeature)) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.UNSUPPORTED_PEG_TYPE,
                    FeatureRejectText.forValue(pegFeature));
            return -1;
        }
        return OeOrderMappings.mapPegPriceType(rawPegType, domainSide);
    }

    /// A `NewOrderSingle`'s `ExecInst (18)`: each flag known and enabled in the venue's catalog.
    ///
    /// @return the [ExecInstFlags] mask ([ExecInstFlags#NONE] when absent), or -1 when the order
    ///         was refused
    private int newOrderExecInst(final OeNewOrderView a, final long orderId, final RejectSink rejectCallback) {
        if (!a.hasExecInst()) {
            return ExecInstFlags.NONE;
        }
        int execInstMask = OeExecInsts.flags(a);
        if (execInstMask == OeExecInsts.UNKNOWN) {
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.UNSUPPORTED_EXEC_INST,
                    "Unsupported ExecInst flag: " + a.rawExecInst());
            return -1;
        }
        for (final ExecInstFeature flag : ExecInstFeature.values()) {
            if (ExecInstFlags.has(execInstMask, flag) && !featureSet.supports(flag)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.UNSUPPORTED_EXEC_INST,
                        FeatureRejectText.forValue(flag));
                return -1;
            }
        }
        return execInstMask;
    }

    /// The order a `NewOrderSingle` that passed its form checks describes.
    private OrderContext newOrderContext(final OeNewOrderView a, final long orderId, final int instrumentId,
            final int sessionId, final int firmId, final @Nullable String account, final byte pegType,
            final int execInstMask, final @Nullable SessionRateLimitContext rateLimitCtx) {
        OeOrdType fixOrdType = a.orderType();
        OeTimeInForce fixTif = OrderTradingSessions.newOrderTif(a);
        long price = priceTypes.price(); // T-0482: as the venue holds it
        long stopPrice = priceTypes.stopPx();
        long displayQty = a.hasDisplayQty() ? a.displayQty() : 0L;
        long minQty = a.hasMinQty() ? a.minQty() : 0L;
        boolean gtd = fixTif == OeTimeInForce.GTD;
        int auctionInternalOrderType = OeOrderMappings.mapAuctionOrdTypeAndTifToInternal(fixOrdType, fixTif);
        int internalOrderType = auctionInternalOrderType >= 0
                ? auctionInternalOrderType
                : OeOrderMappings.deriveOrderType(fixOrdType, fixTif);
        return new OrderContext(
                orderId, a.clOrdId().toString(), instrumentId, sessionId,
                OeOrderMappings.domainSide(a.side()), internalOrderType,
                OeNumericCodes.venueTimeInForce(fixTif, a.rawTimeInForce()), price, a.orderQty(), displayQty, minQty,
                resolvedAccountId(account), firmId, gtd ? newOrderExpireAt(a, instrumentId) : 0L,
                receiptNanos(rateLimitCtx), gtd && a.hasExpireDate() ? a.expireDate().toString() : null,
                stopPrice,
                pegType, a.hasPegOffset() ? a.pegOffset() : 0, a.hasPegLimitPrice() ? a.pegLimitPrice() : 0L,
                execInstMask);
    }

    /// T-0230: a good-till-date order's expiry is what it says (it used to be a day from now whatever
    /// the date). An order that says nothing readable gets a past expiry and is rejected by the
    /// pre-trade check (F-004 Rule T-4).
    private long newOrderExpireAt(final OeNewOrderView a, final int instrumentId) {
        return GtdExpiryTime.epochMillis(a.hasExpireDate() ? a.expireDate() : "",
                a.hasExpireTime() ? a.expireTime() : "", venueZone, tradingDates, instrumentId);
    }

    /// The venue's id for an order's Account (1); 0 when absent.
    private int resolvedAccountId(final @Nullable String account) {
        return account != null ? membershipService.resolveAccountId(account) : 0;
    }

    /// Keeps a `NewOrderSingle` that passed every check: counts it for the order-to-trade ratio,
    /// stores its context and, unless it enters suspended (T-0028), builds its command.
    private @Nullable MatchingCommand acceptNewOrder(final OrderContext immutable, final MutableOrderContext ctx,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectSink rejectCallback) {
        if (rateLimitCtx != null && rateLimitCtx.otrMonitor() != null) {
            rateLimitCtx.otrMonitor().recordOrder();
        }

        orderContextStore.put(ctx);

        if ((immutable.execInst() & ExecInstFlags.SUSPEND) != 0) {
            ctx.markSuspended();
            if (blocks.sendSuspended(ctx, preTradeValidator, rejectCallback)) { // T-0520
                rejectCallback.onOrderSuspended(ctx);
            }
            return null;
        }
        blocks.accepted(immutable.orderId(), immutable.instrumentId(), preTradeValidator);

        return commandFactory.newOrder(
                immutable.sessionId(), immutable.instrumentId(), immutable.orderId(),
                immutable.side(), immutable.orderType(),
                immutable.accountId(), immutable.firmId(), immutable.price(), immutable.stopPx(),
                immutable.quantity(), immutable.displayQuantity(), immutable.minQuantity(),
                immutable.timeInForce(), immutable.receiptTimestampNs(), immutable.clOrdId(),
                immutable.pegType(), immutable.pegOffset(), immutable.pegLimitPrice(),
                immutable.execInst());
    }

    // ==================================================================
    // 35=F OrderCancelRequest
    // ==================================================================

    /// Translates an `OrderCancelRequest` (35=F) body into a [MatchingCommand].
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId the integer session identifier
    /// @param senderCompId the participant's CompID
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback callback for sending rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected or throttled
    public @Nullable MatchingCommand translateCancel(final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final String senderCompId, final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectSink rejectCallback) {
        final OeCancelView a;
        try {
            a = decode(MSG_TYPE_ORDER_CANCEL_REQUEST, buffer, offset, length).cancel();
        } catch (final RuntimeException e) {
            LOG.error("Failed to translate OrderCancelRequest", e);
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, null, "Internal error");
            return null;
        }
        return cancel(a, sessionId, senderCompId, rateLimitCtx, rejectCallback);
    }

    /// Feature 042: an `OrderCancelRequest`'s view into a [MatchingCommand], whichever protocol
    /// decoded it (design §4.1).
    ///
    /// @param a the request
    /// @param sessionId the integer session identifier
    /// @param senderCompId the participant's CompID
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback where the refusals go
    /// @return a validated `MatchingCommand`, or `null` if rejected or throttled
    @Nullable MatchingCommand cancel(final OeCancelView a, final int sessionId, final String senderCompId,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectSink rejectCallback) {
        try {
            MutableOrderContext ctx = cancellableOrder(a, sessionId, senderCompId, rejectCallback);
            if (ctx == null) {
                return null;
            }
            String symbol = cancelSymbol(a, ctx, rejectCallback);
            if (symbol == null) {
                return null;
            }
            String cancelClOrdId = a.clOrdId().toString();
            if (orderContextStore.isAnothers(cancelClOrdId, sessionId, senderCompId)) { // T-0182
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_DUPLICATE_CL_ORD_ID, ctx,
                        "Duplicate ClOrdID: " + cancelClOrdId);
                return null;
            }

            if (preTradeValidator.rateLimitStep("F", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            long orderId = ctx.orderId();
            if (ctx.isSuspended()) { // T-0543: its end is a log entry; nothing changes unless it is taken
                blocks.endCancelled(ctx, cancelClOrdId, orderContextStore, rejectCallback);
                return null;
            }

            int instrumentId = instrumentService.resolveInstrumentId(symbol);

            // T-0219: remember what this request changes, in case it is refused.
            ctx.beginRequest(false, cancelClOrdId);
            orderContextStore.requestBegun(ctx); // T-0378: for a restart or the spare
            orderContextStore.updateClOrdId(orderId, cancelClOrdId);
            // T-0214: the confirmation of this cancel answers a request, so it carries OrigClOrdID.
            ctx.setCancelRequested(true);
            // T-0543: the cancel's own ClOrdID goes with its command, so that the shard's log has it.
            return NewOrderBlocks.named(commandFactory.cancel(sessionId, instrumentId, orderId), cancelClOrdId);

        } catch (final Exception e) {
            LOG.error("Failed to translate OrderCancelRequest", e);
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, null, "Internal error");
            return null;
        }
    }

    /// The order a cancel names by its `OrigClOrdID (41)`, when it may be cancelled: known, live and
    /// with no request outstanding.
    ///
    /// @return the order's context, or `null` when the cancel was refused
    private @Nullable MutableOrderContext cancellableOrder(final OeCancelView a, final int sessionId,
            final String senderCompId, final RejectSink rejectCallback) {
        String origClOrdId = a.origClOrdId().toString();
        long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId, sessionId, senderCompId);
        if (orderId < 0) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_UNKNOWN_ORDER, null,
                    "Unknown OrigClOrdID: " + origClOrdId);
            return null;
        }

        MutableOrderContext ctx = orderContextStore.get(orderId);
        if (ctx == null || ctx.leavesQty() == 0) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_TOO_LATE, ctx, "Order already terminal");
            return null;
        }
        return requestRefusal(ctx, rejectCallback) || preTradeValidator.haltedCancelRefused(ctx, rejectCallback)
                || RequestProblems.refused(a.problem(), ctx, oePlugin, rejectCallback) ? null : ctx;
    }

    /// Feature 041 RD-4: the instrument a cancel names, by Symbol or by SecurityID, which must be
    /// the order's.
    ///
    /// @return the order's symbol, or `null` when the cancel was refused
    private @Nullable String cancelSymbol(final OeCancelView a, final MutableOrderContext ctx,
            final RejectSink rejectCallback) {
        String symbol = a.symbol().toString();
        if (a.securityId().length() > 0 || a.securityIdSource().length() > 0) {
            if (resolveInstrument(!symbol.isEmpty(), a.symbol(), a.securityId(), a.securityIdSource()) < 0) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, ctx, instrumentRefusal);
                return null;
            }
            symbol = resolvedSymbol;
        }
        if (!symbol.equals(ctx.symbol())) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, ctx, "Symbol mismatch");
            return null;
        }
        return symbol;
    }

    // ==================================================================
    // 35=G OrderCancelReplaceRequest
    // ==================================================================

    /// Translates an `OrderCancelReplaceRequest` (35=G) body into a [MatchingCommand].
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId the integer session identifier
    /// @param firmId the firm identifier for the session
    /// @param senderCompId the FIX SenderCompID
    /// @param restingOrderCount count of resting orders
    /// @param rateLimitCtx rate-limit context, or `null`
    /// @param rejectCallback callback for rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected
    public @Nullable MatchingCommand translateCancelReplace(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId,
            final int firmId,
            final String senderCompId,
            final int restingOrderCount,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectSink rejectCallback) {
        final OeCancelReplaceView a;
        try {
            a = decode(MSG_TYPE_ORDER_CANCEL_REPLACE, buffer, offset, length).cancelReplace();
        } catch (final RuntimeException e) {
            LOG.error("Failed to translate OrderCancelReplaceRequest", e);
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, null, "Internal error");
            return null;
        }
        return cancelReplace(a, sessionId, firmId, senderCompId, restingOrderCount, rateLimitCtx, rejectCallback);
    }

    /// Feature 042: an `OrderCancelReplaceRequest`'s view into a [MatchingCommand], whichever
    /// protocol decoded it (design §4.1).
    ///
    /// @param a the request
    /// @param sessionId the integer session identifier
    /// @param firmId the firm identifier for the session
    /// @param senderCompId the participant's CompID
    /// @param restingOrderCount count of resting orders
    /// @param rateLimitCtx rate-limit context, or `null`
    /// @param rejectCallback where the refusals go
    /// @return a validated `MatchingCommand`, or `null` if rejected
    @Nullable MatchingCommand cancelReplace(final OeCancelReplaceView a, final int sessionId, final int firmId,
            final String senderCompId, final int restingOrderCount,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectSink rejectCallback) {
        try {
            MutableOrderContext origCtx = replaceableOrder(a, sessionId, senderCompId, rejectCallback);
            if (origCtx == null) {
                return null;
            }
            int instrumentId = replacementInstrument(a, origCtx, rejectCallback);
            if (instrumentId < 0) {
                return null;
            }
            if (!replacementTermsAccepted(a, origCtx, sessionId, senderCompId, rejectCallback)) {
                return null;
            }
            int replacementExecInst = replacementExecInst(a, origCtx, rejectCallback);
            if (replacementExecInst < 0) {
                return null;
            }
            OrderContext replacementCtx = replacementContext(a, origCtx, instrumentId, sessionId, firmId,
                    replacementExecInst, rateLimitCtx);
            preTradeValidator.replacing(origCtx.quantity(), origCtx.price(), origCtx.stopPx()); // T-0584: stale rule
            String rejection = !blocks.makeReplace(replacementCtx, origCtx, a, senderCompId,
                    execInstCancelReplacePolicy == ExecInstCancelReplacePolicy.ALLOW_CHANGE)
                            ? NewOrderBlocks.TOO_LONG_TEXT // T-0543: its block does not fit: refused uncounted
                            : preTradeValidator.validate(replacementCtx, instrumentId, rateLimitCtx, "G", firmId,
                                    senderCompId, restingOrderCount, venueClock.millis());
            if (rejection != null) {
                if (!RateLimitChecker.throttled(rateLimitCtx)) { // a throttled request's reply is the session layer's
                    rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, rejection);
                }
                return null;
            }
            applyReplace(a, origCtx, replacementCtx);
            blocks.acceptedReplace(replacementCtx.orderId(), instrumentId, preTradeValidator);
            return commandFactory.cancelReplace(
                    sessionId, instrumentId, replacementCtx.orderId(),
                    replacementCtx.side(), replacementCtx.orderType(),
                    replacementCtx.accountId(), firmId, replacementCtx.price(), replacementCtx.stopPx(),
                    replacementCtx.quantity(), replacementCtx.displayQuantity(), replacementCtx.minQuantity(),
                    replacementCtx.timeInForce(), replacementCtx.receiptTimestampNs(), replacementCtx.clOrdId(),
                    replacementCtx.pegType(), replacementCtx.pegOffset(), replacementCtx.pegLimitPrice(),
                    replacementExecInst);

        } catch (final Exception e) {
            LOG.error("Failed to translate OrderCancelReplaceRequest", e);
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, null, "Internal error");
            return null;
        }
    }

    /// The order a cancel/replace names by its `OrigClOrdID (41)`, when it may be replaced: known,
    /// its values held exactly (T-0288), live, not suspended and with no request outstanding.
    ///
    /// @return the order's context, or `null` when the request was refused
    private @Nullable MutableOrderContext replaceableOrder(final OeCancelReplaceView a, final int sessionId,
            final String senderCompId, final RejectSink rejectCallback) {
        String origClOrdId = a.origClOrdId().toString();
        long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId, sessionId, senderCompId);
        if (orderId < 0) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_UNKNOWN_ORDER, null,
                    "Unknown OrigClOrdID: " + origClOrdId);
            return null;
        }

        MutableOrderContext origCtx = orderContextStore.get(orderId);
        // T-0288: a price or quantity the venue cannot hold exactly is refused, never truncated.
        String inexact = a.inexactValue();
        if (inexact != null) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, inexact);
            return null;
        }
        if (origCtx == null || origCtx.leavesQty() == 0) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_TOO_LATE, origCtx, "Order already terminal");
            return null;
        }
        if (origCtx.isSuspended()) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, "Cannot replace suspended order");
            return null;
        }
        return requestRefusal(origCtx, rejectCallback) ? null : origCtx;
    }

    /// Refuses a cancel or a cancel/replace for an order already closed or with a request
    /// outstanding (T-0219).
    ///
    /// @return `true` when the request was refused
    private static boolean requestRefusal(final MutableOrderContext ctx, final RejectSink rejectCallback) {
        if (ctx.closedStatus() != 0) {
            // T-0219: cancelled, expired or rejected; its context is still resolvable.
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_TOO_LATE, ctx, "Order already terminal");
            return true;
        }
        if (ctx.isPendingReplace()) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_ALREADY_PENDING, ctx, "Order is pending replace");
            return true;
        }
        if (ctx.pendingRequest() != null) {
            // T-0219: an earlier cancel for this order is still outstanding.
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_ALREADY_PENDING, ctx, "Order is pending cancel");
            return true;
        }
        return false;
    }

    /// Feature 041 RD-4: the order's instrument, by Symbol or by SecurityID. A Symbol alone is
    /// checked against the order first, as before.
    ///
    /// @return the instrument id, or -1 when the request was refused
    private int replacementInstrument(final OeCancelReplaceView a, final MutableOrderContext origCtx,
            final RejectSink rejectCallback) {
        if (RequestProblems.refused(a.problem(), origCtx, oePlugin, rejectCallback)) { // T-0182: first
            return -1;
        }
        boolean bySecurityId = a.securityId().length() > 0 || a.securityIdSource().length() > 0;
        if (!bySecurityId && !a.symbol().toString().equals(origCtx.symbol())) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, "Symbol mismatch");
            return -1;
        }
        int instrumentId = resolveInstrument(a.hasSymbol(), a.symbol(), a.securityId(), a.securityIdSource());
        if (instrumentId < 0) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, instrumentRefusal);
            return -1;
        }
        String refusal = !resolvedSymbol.equals(origCtx.symbol()) ? "Symbol mismatch" // T-0482: PriceType next
                : priceTypes.convert(a, preTradeValidator.priceBasis(instrumentId), resolvedSymbol,
                        origCtx.pegType() != PegType.NONE.wireValue()) ? priceTypes.refusal()
                : OrderQtyTypes.present(a)
                        && qtyTypes.refused(a, preTradeValidator.contractMultiplier(instrumentId), resolvedSymbol)
                        ? qtyTypes.refusal() // T-0483: the multiplier looked up only when asked
                : tradingSessions.refused(a, OeOrderMappings.statedReplacementFixTif(a, origCtx))
                        ? tradingSessions.refusal() : null; // T-0485
        if (refusal != null) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, refusal);
            return -1;
        }
        return instrumentId;
    }

    /// T-0219 (F-002 Rule 7): the replacement keeps the order's type class and side, leaves the
    /// quantity above what has filled, keeps to DNI and DNR, and has a new ClOrdID.
    ///
    /// @return `false` when the request was refused
    private boolean replacementTermsAccepted(final OeCancelReplaceView a, final MutableOrderContext origCtx,
            final int sessionId, final String senderCompId, final RejectSink rejectCallback) {
        int replacementOrderType = OeOrderMappings.deriveOrderType(OeOrderMappings.replacementFixOrdType(a, origCtx),
                OeOrderMappings.replacementFixTif(a, origCtx));
        long qty = a.orderQty();
        if (OrderType.reportedClass(replacementOrderType) != OrderType.reportedClass(origCtx.orderType())) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                    "OrdType cannot be changed via cancel/replace");
            return false;
        }
        if (qty <= origCtx.cumQty()) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                    "OrderQty must exceed the quantity already filled");
            return false;
        }
        if (OeOrderMappings.domainSide(a.side()) != origCtx.side()) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, "Side cannot be changed on cancel/replace");
            return false;
        }
        if (!replacementQtyAllowed(origCtx, qty, rejectCallback)) {
            return false;
        }
        String clOrdId = a.clOrdId().toString();
        replacementClOrdId = clOrdId;
        if (orderContextStore.isClOrdIdTaken(clOrdId, sessionId, senderCompId)
                || usedInRfq(sessionId, clOrdId)) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_DUPLICATE_CL_ORD_ID, origCtx,
                    "Duplicate ClOrdID: " + clOrdId);
            return false;
        }
        return true;
    }

    /// The order's DNI (do not increase) and DNR (do not reduce) flags against the new quantity.
    private static boolean replacementQtyAllowed(final MutableOrderContext origCtx, final long qty,
            final RejectSink rejectCallback) {
        int origExecInst = origCtx.execInst();
        if ((origExecInst & ExecInstFlags.DNI) != 0 && qty > origCtx.quantity()) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                    "DNI: quantity may not increase on cancel/replace");
            return false;
        }
        if ((origExecInst & ExecInstFlags.DNR) != 0 && qty < origCtx.quantity()) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                    "DNR: quantity may not reduce on cancel/replace");
            return false;
        }
        return true;
    }

    /// The replacement's `ExecInst (18)` under the venue's [ExecInstCancelReplacePolicy]: the order's
    /// own when absent or preserved.
    ///
    /// @return the [ExecInstFlags] mask, or -1 when the request was refused
    private int replacementExecInst(final OeCancelReplaceView a, final MutableOrderContext origCtx,
            final RejectSink rejectCallback) {
        int origExecInst = origCtx.execInst();
        if (!a.hasExecInst()) {
            return origExecInst;
        }
        int parsed = OeExecInsts.flags(a);
        if (parsed == OeExecInsts.UNKNOWN) {
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                    "Unsupported ExecInst flag: " + a.rawExecInst());
            return -1;
        }
        if (execInstCancelReplacePolicy == ExecInstCancelReplacePolicy.REJECT_ON_CHANGE) {
            if (parsed != origExecInst) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                        "ExecInst may not be changed on cancel/replace");
                return -1;
            }
            return origExecInst;
        }
        if (execInstCancelReplacePolicy == ExecInstCancelReplacePolicy.ALLOW_CHANGE) {
            for (final ExecInstFeature flag : ExecInstFeature.values()) {
                if (ExecInstFlags.has(parsed, flag) && !featureSet.supports(flag)) {
                    rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                            FeatureRejectText.forValue(flag));
                    return -1;
                }
            }
            return parsed;
        }
        // PRESERVE_ORIGINAL: silently drop inbound
        return origExecInst;
    }

    /// The order a cancel/replace that passed its form checks would make of the original.
    private OrderContext replacementContext(final OeCancelReplaceView a, final MutableOrderContext origCtx,
            final int instrumentId, final int sessionId, final int firmId, final int replacementExecInst,
            final @Nullable SessionRateLimitContext rateLimitCtx) {
        OeTimeInForce fixTif = OeOrderMappings.replacementFixTif(a, origCtx);
        int rawTif = a.hasTimeInForce() ? a.rawTimeInForce() : origCtx.timeInForce();
        int domainSide = OeOrderMappings.domainSide(a.side());
        String account = a.hasAccount() ? a.account().toString() : origCtx.account();
        String expireDate = a.hasExpireDate() ? a.expireDate().toString() : origCtx.expireDate();
        return new OrderContext(
                origCtx.orderId(), replacementClOrdId, instrumentId, sessionId,
                domainSide, OeOrderMappings.deriveOrderType(OeOrderMappings.replacementFixOrdType(a, origCtx), fixTif),
                OeNumericCodes.venueTimeInForce(fixTif, rawTif), priceTypes.price(), a.orderQty(),
                a.hasDisplayQty() ? a.displayQty() : 0L, a.hasMinQty() ? a.minQty() : 0L,
                resolvedAccountId(account), firmId, replacementExpireAt(a, origCtx, fixTif, instrumentId),
                receiptNanos(rateLimitCtx), expireDate, priceTypes.stopPx(),
                a.hasPegPriceType() ? OeOrderMappings.mapPegPriceType(a.pegPriceType(), domainSide)
                        : PegType.NONE.wireValue(),
                a.hasPegOffset() ? a.pegOffset() : 0, a.hasPegLimitPrice() ? a.pegLimitPrice() : 0L,
                replacementExecInst);
    }

    /// T-0230: a replacement that names a new expiry takes it; otherwise the order keeps the one it
    /// has. A replacement that is no longer good-till-date has none.
    private long replacementExpireAt(final OeCancelReplaceView a, final MutableOrderContext origCtx,
            final OeTimeInForce fixTif, final int instrumentId) {
        if (fixTif != OeTimeInForce.GTD) {
            return 0L;
        }
        if (!a.hasExpireDate() && !a.hasExpireTime()) {
            return origCtx.gtdExpireAt();
        }
        return GtdExpiryTime.epochMillis(a.hasExpireDate() ? a.expireDate() : "",
                a.hasExpireTime() ? a.expireTime() : "", venueZone, tradingDates, instrumentId);
    }

    /// T-0219: captures what an accepted cancel/replace is about to change (and the exposure its
    /// pre-trade check added), then applies it. A refusal puts all of it back.
    private void applyReplace(final OeCancelReplaceView a, final MutableOrderContext origCtx,
            final OrderContext replacementCtx) {
        String clOrdId = replacementCtx.clOrdId();
        origCtx.beginRequest(true, clOrdId,
                preTradeValidator.lastSessionExposureChanged(), preTradeValidator.lastPriorSessionNotional(),
                preTradeValidator.lastFirmExposureChanged(), preTradeValidator.lastPriorFirmNotional(),
                replacementCtx);
        // T-0219: applied to the context only once the request has passed every check.
        if (a.hasPegPriceType() || a.hasPegOffset() || a.hasPegLimitPrice()) {
            origCtx.updatePegParams(replacementCtx.pegType(), replacementCtx.pegOffset(),
                    replacementCtx.pegLimitPrice());
        }
        if (a.hasExecInst() && execInstCancelReplacePolicy == ExecInstCancelReplacePolicy.ALLOW_CHANGE) {
            origCtx.updateExecInst(replacementCtx.execInst());
            orderContextStore.execInstChanged(origCtx); // T-0346: the CINB index
        }
        orderContextStore.requestBegun(origCtx); // T-0378: as applied, for a restart or the spare
        origCtx.setPendingReplace(true);
        orderContextStore.updateClOrdId(replacementCtx.orderId(), clOrdId);
    }

    // ==================================================================
    // 35=q OrderMassCancelRequest
    // ==================================================================

    /// Builds an individual Cancel matching command for an existing open
    /// order. Mirrors the QFJ {@code FIXTranslator#buildCancel}.
    ///
    /// @param sessionId integer session identifier
    /// @param instrumentId resolved instrument identifier
    /// @param orderId server-assigned order identifier
    /// @return a Cancel matching command
    public MatchingCommand buildCancel(final int sessionId, final int instrumentId, final long orderId) {
        return commandFactory.cancel(sessionId, instrumentId, orderId);
    }

    /// Parses a FIX `OrderMassCancelRequest (35=q)`. One that cannot be read is given back as failed,
    /// so that the throttle counts it before it is answered.
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param scannedClOrdId the ClOrdID of the acceptor's scan, used until the dialect's view gives its
    ///                       own
    /// @return the request
    public MassCancelRequestDescriptor translateMassCancelRequest(final DirectBuffer buffer, final int offset,
            final int length, final @Nullable CharSequence scannedClOrdId) {
        String scanned = MassCancelRequestDescriptor.answerClOrdId(scannedClOrdId);
        decoded.scannedClOrdId = scanned;
        try {
            return decode(MSG_TYPE_ORDER_MASS_CANCEL, buffer, offset, length).massCancel();
        } catch (final RuntimeException e) {
            LOG.error("Failed to decode OrderMassCancelRequest", e);
            MassCancelRequestDescriptor read = decoded.massCancel; // its view was read: only for the answer
            return read != null ? read.asFailed()
                    : MassCancelRequestDescriptor.failed(scanned, OeMassCancelRequestType.MISSING);
        }
    }

    /// Feature 042: an `OrderMassCancelRequest`'s view, whichever protocol decoded it (design §4.1).
    ///
    /// @param a the request
    /// @return the request as the platform reads it
    MassCancelRequestDescriptor massCancel(final OeMassCancelView a) {
        return MassCancelReader.read(a, "", this);
    }

    /// The mass cancel that names an instrument, with what it names ([MassCancelReader]).
    ///
    /// @param symbol its Symbol, or `null` when absent
    /// @return the request
    MassCancelRequestDescriptor massCancelNaming(final String clOrdId, final OeMassCancelRequestType type,
            final OeMassCancelSide side, final @Nullable String symbol, final String securityId,
            final String securityIdSource) {
        int instrumentId = resolveInstrument(symbol != null, symbol != null ? symbol : "", securityId,
                securityIdSource);
        if (instrumentId >= 0) {
            return new MassCancelRequestDescriptor(clOrdId, type, side, MassCancelInstrument.KNOWN,
                    resolvedSymbol, instrumentId, "", null, false);
        }
        MassCancelInstrument instrument = instrumentRefusalCause != RejectCause.UNKNOWN_SYMBOL
                ? MassCancelInstrument.BADLY_NAMED
                : instrumentConflict ? MassCancelInstrument.CONFLICTING : MassCancelInstrument.UNKNOWN;
        return new MassCancelRequestDescriptor(clOrdId, type, side, instrument, symbol, null, instrumentRefusal,
                null, false);
    }

    // ==================================================================
    // Instrument resolution — Feature 041
    // ==================================================================

    /// Feature 041 RD-4: the instrument a message names by `Symbol (55)`, by `SecurityID (48)` and
    /// `SecurityIDSource (22)`, or by both, which must name the same instrument.
    ///
    /// @param hasSymbol whether Symbol was present
    /// @param symbol    Symbol, or empty
    /// @param securityId       SecurityID, or empty
    /// @param securityIdSource SecurityIDSource, or empty
    /// @return the instrument id, with its symbol in [#resolvedSymbol]; or -1, with the reason in
    ///         [#instrumentRefusal] and [#instrumentRefusalCause]
    int resolveInstrument(final boolean hasSymbol, final CharSequence symbol, final CharSequence securityId,
            final CharSequence securityIdSource) {
        instrumentConflict = false;
        boolean hasId = securityId.length() > 0;
        if (hasId != (securityIdSource.length() > 0)) {
            return refuse(RejectCause.VALIDATION_FAILED,
                    hasId ? "SecurityID requires SecurityIDSource" : "SecurityIDSource requires SecurityID");
        }
        String bySymbolName = hasSymbol ? symbol.toString() : "";
        return hasId ? resolveBySecurityId(hasSymbol, bySymbolName, securityId, securityIdSource)
                : resolveBySymbol(hasSymbol, bySymbolName);
    }

    /// [#resolveInstrument] for a message that names its instrument by Symbol alone.
    private int resolveBySymbol(final boolean hasSymbol, final String bySymbolName) {
        if (!hasSymbol) {
            return refuse(RejectCause.VALIDATION_FAILED, "Symbol required");
        }
        int bySymbol = instrumentService.resolveInstrumentId(bySymbolName);
        if (bySymbol < 0) {
            return refuse(RejectCause.UNKNOWN_SYMBOL, "Unknown symbol: " + bySymbolName);
        }
        resolvedSymbol = bySymbolName;
        return bySymbol;
    }

    /// [#resolveInstrument] for a message that names its instrument by SecurityID, and perhaps by
    /// Symbol too.
    private int resolveBySecurityId(final boolean hasSymbol, final String bySymbolName,
            final CharSequence securityId, final CharSequence securityIdSource) {
        int bySymbol = hasSymbol ? instrumentService.resolveInstrumentId(bySymbolName) : -1;
        String id = securityId.toString();
        SecurityIdSource source = SecurityIdSource.fromFix(securityIdSource);
        if (source == null) {
            return refuse(RejectCause.VALIDATION_FAILED, "Unsupported SecurityIDSource " + securityIdSource);
        }
        Instrument byId = instrumentService.findInstrumentBySecurityId(source, id).orElse(null);
        if (byId == null) {
            instrumentConflict = bySymbol >= 0;
            return refuse(RejectCause.UNKNOWN_SYMBOL,
                    "Unknown SecurityID " + id + " (SecurityIDSource " + securityIdSource + ")");
        }
        if (hasSymbol && bySymbol != byId.id()) {
            instrumentConflict = true;
            return refuse(RejectCause.UNKNOWN_SYMBOL, "SecurityID " + id + " (SecurityIDSource " + securityIdSource
                    + ") is not Symbol " + bySymbolName);
        }
        resolvedSymbol = byId.symbol();
        return byId.id();
    }

    private int refuse(final RejectCause cause, final String reason) {
        instrumentRefusalCause = cause;
        instrumentRefusal = reason;
        return -1;
    }

    // ==================================================================
    // RFQ — 35=R / 35=S / 35=Z / 35=AJ
    // ==================================================================

    /// T-0301: sets the RFQ id store shared with the RFQ response poller.
    ///
    /// @param rfqIdsArg the store
    public void setRfqIds(final RfqIds rfqIdsArg) {
        this.rfqIds = rfqIdsArg;
    }

    /// T-0311 (RQ-11): the most dealer firms a QuoteRequest may name, the venue's
    /// `market.rfq.max-dealers`; no instrument's maximum can exceed it. 64 unless set.
    ///
    /// @param maxDealers the most dealers one RFQ invites, 1 or more
    public void setMaxNamedDealers(final int maxDealers) {
        this.maxNamedDealers = Math.max(1, maxDealers);
    }

    /// T-0357 (Feature 011 Rule NEG-0): whether a requester may counter, `market.rfq.allow-negotiation`;
    /// off unless set. With it off a counter is refused by BusinessMessageReject.
    ///
    /// @param allow `true` to take counters
    public void setAllowNegotiation(final boolean allow) {
        this.allowNegotiation = allow;
    }

    /// T-0301: the RFQ id store.
    ///
    /// @return the store
    public RfqIds rfqIds() {
        return rfqIds;
    }

    /// T-0355 (RQ-21): the RFQ list settings (`market.rfq.list.*`).
    ///
    /// @param maxLines the most lines a list may have (`max-lines`), 1 or more; 50 unless set
    /// @param rejectWholeList whether a refused line refuses the whole list (`reject-mode: WHOLE_LIST`)
    /// @param wholeListInvitation whether dealers are invited with one QuoteRequest for the list
    ///     (`invitation: WHOLE_LIST`), recorded with each list
    public void setListSettings(final int maxLines, final boolean rejectWholeList,
                                final boolean wholeListInvitation) {
        rfqLists.settings(maxLines, rejectWholeList, wholeListInvitation);
    }

    /// T-0355: the RFQ list part of this translator.
    ArtioRfqListTranslator rfqLists() {
        return rfqLists;
    }

    /// T-0355: the symbol of the instrument the last [#resolveInstrument] found.
    String lastResolvedSymbol() {
        return resolvedSymbol;
    }

    /// T-0355: why a QuoteRequest on the instrument is refused before the engine, or `null`.
    @Nullable String rfqRequestRefusal(final int instrumentId, final int sessionId, final int firmId,
                                       final int accountId) {
        return preTradeValidator.validateRfqQuoteRequest(instrumentId, sessionId, firmId, accountId);
    }

    /// T-0355: whether the message is throttled (Feature 027); its reply is the session layer's.
    boolean throttled(final String msgType, final @Nullable SessionRateLimitContext rateLimitCtx) {
        return preTradeValidator.rateLimitStep(msgType, rateLimitCtx) != null;
    }

    /// T-0357: the pre-trade validator, for the RFQ translator parts.
    PreTradeValidator preTradeValidator() {
        return preTradeValidator;
    }

    /// T-0357: `market.rfq.allow-negotiation` (Rule NEG-0).
    boolean allowNegotiation() {
        return allowNegotiation;
    }

    /// T-0357: whether the session's id is used already as a ClOrdID.
    boolean isClOrdIdUsed(final String id) {
        return orderContextStore.isClOrdIdUsed(id);
    }

    /// T-0351: the session's own RFQ that a venue QuoteID (`Q` and digits) belongs to, for the RFQ parts.
    RfqIds.@Nullable Rfq requesterRfqOf(final int sessionId, final String venueQuoteId) {
        return requesterRfqOfQuote(sessionId, venueQuoteId);
    }

    /// T-0355: the venue clock's time, epoch ms.
    long venueMillis() {
        return venueClock.millis();
    }

    /// T-0355: the most dealer firms a QuoteRequest may name ([#setMaxNamedDealers]).
    int maxNamedDealers() {
        return maxNamedDealers;
    }

    /// T-0301 (ADR 047): whether `clOrdId` is one the session has already used in RFQ, as a
    /// QuoteRespID, or its participant as a QuoteID (one id space per session).
    /// Feature 027 Rule RL-16: a message released from the throttle's queue was received when it arrived.
    private static long receiptNanos(final @Nullable SessionRateLimitContext rateLimitCtx) {
        return rateLimitCtx != null && rateLimitCtx.releasing()
                ? rateLimitCtx.releaseArrivalNanos() : System.nanoTime();
    }

    private boolean usedInRfq(final int sessionId, final String clOrdId) {
        return rfqIds.isUsed(sessionId, participant(sessionId), clOrdId);
    }

    /// T-0353: the session's participant ([SessionRegistry#participantOf]), a dealer's QuoteIDs' key.
    String participant(final int sessionId) {
        return sessionRegistry.participantOf(sessionId);
    }

    /// T-0303: why the last [#resolveInstrument] found no instrument.
    ///
    /// @return the reject text
    String lastInstrumentRefusal() {
        return instrumentRefusal;
    }

    /// T-0301 (Feature 011 Rule RF-PR): the session's RFQ role; `BOTH` when it is not known.
    RfqRole rfqRole(final int sessionId) {
        SessionRegistry.SessionInfo info = sessionRegistry.getBySessionId(sessionId);
        return info != null && info.rfqRole() != null ? info.rfqRole() : RfqRole.BOTH;
    }

    /// Translates a `QuoteRequest` (35=R).
    ///
    /// T-0301: refused when the session's role may not request, and when the session has used the
    /// QuoteReqID already (Feature 011 Rule RF-D-1).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param firmId firm identifier
    /// @param senderCompId FIX SenderCompID
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected or throttled
    public @Nullable RfqCommand translateQuoteRequest(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int firmId, final String senderCompId,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectionCallback rejectCallback) {
        try {
            rfqLists.dropLineRefusals();
            quoteRequestAcceptor.reset();
            quoteRequestParser.onMessage(fixt(), buffer, offset, length);
            QuoteRequestAcceptor a = quoteRequestAcceptor;
            String quoteReqId = a.quoteReqId();
            // T-0355 (RQ-21): NoRelatedSym 2 or more is an RFQ list.
            if (a.isList()) {
                return rfqLists.translate(a, sessionId, firmId, senderCompId, rateLimitCtx, rejectCallback);
            }

            int instrumentId = quoteRequestInstrument(a, quoteReqId, sessionId, firmId, rejectCallback);
            if (instrumentId < 0) {
                return null;
            }
            long expireTimeMs = quoteRequestExpireTime(a, quoteReqId, rejectCallback);
            if (expireTimeMs < 0 || !quoteRequestFormAccepted(a, quoteReqId, rejectCallback)) {
                return null;
            }

            if (preTradeValidator.rateLimitStep("R", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            int domainSide = requestedSide(a);
            long rfqId = rfqIds.openRfq(sessionId, quoteReqId, instrumentId, domainSide, senderCompId);
            if (rfqId < 0) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER,
                        "Duplicate QuoteReqID: " + quoteReqId);
                return null;
            }
            return quoteRequestCommand(a, sessionId, firmId, rfqId, instrumentId, domainSide, expireTimeMs);
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteRequest", e);
            rejectCallback.rejectQuoteRequest(quoteRequestAcceptor.quoteReqId(), "", QRR_OTHER, "Internal error");
            return null;
        }
    }

    /// A QuoteRequest's side, as the domain has it: 0 buy, 1 sell, 2 two-way (Side absent or other).
    private static int requestedSide(final QuoteRequestAcceptor a) {
        int fixSide = a.sideSet ? a.side : 0;
        if (fixSide == FIX_SIDE_BUY) {
            return 0;
        }
        return fixSide == FIX_SIDE_SELL ? 1 : 2;
    }

    /// The command for a QuoteRequest that passed every check and opened its RFQ.
    private RfqCommand quoteRequestCommand(final QuoteRequestAcceptor a, final int sessionId, final int firmId,
            final long rfqId, final int instrumentId, final int domainSide, final long expireTimeMs) {
        int namedFirms = a.parties.distinctNamed();
        MutableRfqCommand cmd = new MutableRfqCommand();
        cmd.commandType(1)
                .sessionId(sessionId).participantId(rfqIds.participantId(participant(sessionId)))
                .rfqId(rfqId)
                .instrumentId(instrumentId)
                .side(domainSide)
                .quantity(a.orderQtySet ? a.orderQty : 0L)
                .expireTimeMs(expireTimeMs)
                .quoteType(a.requestQuoteType())
                .firmId(firmId)
                .accountId(accountIdOf(a.account()))
                .namedDealers(namedFirms > 0 ? a.parties.named() : NO_NAMED_DEALERS);
        return cmd;
    }

    /// A QuoteRequest's role, its quantity held exactly (T-0288), its instrument (Feature 041 RD-4)
    /// and the RFQ pre-trade checks.
    ///
    /// @return the instrument id, or -1 when the request was refused
    private int quoteRequestInstrument(final QuoteRequestAcceptor a, final String quoteReqId, final int sessionId,
            final int firmId, final RejectionCallback rejectCallback) {
        if (!rfqRole(sessionId).mayRequest()) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_NOT_AUTHORIZED,
                    "Session may not request quotes (its RFQ role is DEALER)");
            return -1;
        }

        // T-0288: a quantity the venue cannot hold exactly is refused, never truncated.
        String inexact = a.inexact;
        if (inexact != null) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_EXCEEDS_LIMIT, inexact);
            return -1;
        }

        // Feature 041 RD-4: by Symbol, by SecurityID, or both.
        String requestedSymbol = a.symbol();
        int instrumentId = resolveInstrument(!requestedSymbol.isEmpty(), requestedSymbol, a.securityId(),
                a.securityIdSource());
        if (instrumentId < 0) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_UNKNOWN_SYMBOL, instrumentRefusal);
            return -1;
        }

        String rfqRejection = preTradeValidator.validateRfqQuoteRequest(
                instrumentId, sessionId, firmId, accountIdOf(a.account()));
        if (rfqRejection != null) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), rfqRefusalReason(rfqRejection),
                    rfqRejection);
            return -1;
        }
        return instrumentId;
    }

    /// T-0303 (Feature 011 Rule W-1): the requester's ExpireTime, a UTC timestamp in the future.
    ///
    /// @return the expiry, epoch ms; 0 when absent; -1 when the request was refused
    private long quoteRequestExpireTime(final QuoteRequestAcceptor a, final String quoteReqId,
            final RejectionCallback rejectCallback) {
        String expireTime = a.expireTime();
        if (expireTime.isEmpty()) {
            return 0L;
        }
        long expireTimeMs = GtdExpiryTime.utcMillis(expireTime);
        if (expireTimeMs < 0) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER,
                    "ExpireTime (126) is not a UTCTimestamp: " + expireTime);
            return -1L;
        }
        if (expireTimeMs <= venueClock.millis()) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_TOO_LATE,
                    "ExpireTime (126) has passed");
            return -1L;
        }
        return expireTimeMs;
    }

    /// A QuoteRequest's QuoteType and the dealer firms it names.
    ///
    /// @return `false` when the request was refused
    private boolean quoteRequestFormAccepted(final QuoteRequestAcceptor a, final String quoteReqId,
            final RejectionCallback rejectCallback) {
        // T-0342 (Feature 011 Rule QT-1): 0 Indicative or 1 Tradeable; absent, the request default.
        if (a.requestQuoteType() < 0) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER,
                    "QuoteType (537) must be 0 (Indicative) or 1 (Tradeable): " + a.quoteType());
            return false;
        }

        // T-0311 (RQ-11): the dealer firms named (Parties, PartyRole 35), checked for form here; the
        // engine decides whether the requester may ask them.
        a.parties.end();
        String partiesProblem = a.parties.problem();
        if (partiesProblem != null) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER, partiesProblem);
            return false;
        }
        int namedFirms = a.parties.distinctNamed();
        if (namedFirms > maxNamedDealers) {
            rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_NO_MARKET,
                    "More dealers named (" + namedFirms + ") than the venue's maximum (" + maxNamedDealers + ")");
            return false;
        }
        return true;
    }

    /// T-0307 (ADR 049): the venue's id for an Account (1) on a QuoteRequest or a Quote, as an order's
    /// is resolved: absent or unknown, 0.
    int accountIdOf(final String account) {
        return account.isEmpty() ? 0 : membershipService.resolveAccountId(account);
    }

    /// Translates a `Quote` (35=S).
    ///
    /// T-0301: the dealer names the RFQ by the venue's QuoteReqID (`R` and digits) and its quote by
    /// its own QuoteID, which must be new to its session (one id space with its ClOrdIDs and
    /// QuoteRespIDs). The engine is told the dealer's id, so that it can check the dealer was
    /// invited.
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the dealer by (its dealer id, or `sessionId`)
    /// @param firmId the session's firm, 0 for none (T-0308: a firm suspended or killed may not quote)
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuote(final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final int firmId,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectionCallback rejectCallback) {
        return quotes.translateQuote(buffer, offset, length, sessionId, dealerId, firmId, rateLimitCtx,
                rejectCallback);
    }

    /// Translates a `QuoteCancel` (35=Z): a dealer withdraws its quote (QuoteCancelType 1, the quote
    /// named by its QuoteID) or all its quotes (4; on the RFQ named, or on every RFQ).
    ///
    /// T-0301 (ADR 047): the QuoteCancel belongs to the quote's originator. A requester's
    /// QuoteCancel naming its own RFQ is refused: it ends the RFQ with QuoteResponse Pass.
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the dealer by (its dealer id, or `sessionId`)
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteCancel(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectionCallback rejectCallback) {
        return quotes.translateQuoteCancel(buffer, offset, length, sessionId, dealerId, rateLimitCtx,
                rejectCallback);
    }

    /// Translates a `QuoteResponse` (35=AJ).
    ///
    /// T-0301: only the RFQ's requester may respond. The QuoteRespID must be new to the session (one
    /// id space with its ClOrdIDs and QuoteIDs). The quote is named by the venue's QuoteID.
    ///
    /// T-0351: FIX 4.4's QuoteResponse has no QuoteReqID (131). The RFQ is found from the venue's
    /// QuoteID, which must name a quote on one of the session's own RFQs. A QuoteReqID, where a
    /// client still sends one, is looked up among the session's RFQs and must agree with the QuoteID.
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param firmId the session's firm, 0 for none (T-0308: a firm suspended or killed may not accept)
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteResponse(final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int firmId, final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectionCallback rejectCallback) {
        return translateQuoteResponse(buffer, offset, length, sessionId, sessionId, firmId, rateLimitCtx,
                rejectCallback);
    }

    /// As [#translateQuoteResponse(DirectBuffer, int, int, int, int, SessionRateLimitContext, RejectionCallback)].
    ///
    /// T-0357 (Feature 011 design "Counters"): a QuoteResponse whose QuoteID is one of the session's own
    /// quotes as a dealer is the dealer's answer to a counter on it: 1 (Hit/Lift) accepts, 6 (Pass)
    /// declines. One whose QuoteID is a quote the session was shown on its own RFQ is a requester's, as
    /// before. When both readings resolve and no QuoteReqID (131) settles it, the answer is refused. A
    /// counter (2) is refused while negotiation is off (Rule NEG-0); its price is Price (44), or the
    /// side's own BidPx or OfferPx, and goes to the engine in `askPrice` for a buy and `bidPrice` for a
    /// sell; T-0312: on a two-way request the hit or counter names its side in Side (54), carried as
    /// [RfqCommand#responseSide].
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the session by as a dealer (its dealer id, or `sessionId`)
    /// @param firmId the session's firm, 0 for none
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteResponse(final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final int firmId,
            final @Nullable SessionRateLimitContext rateLimitCtx, final RejectionCallback rejectCallback) {
        return quoteResponses.translate(buffer, offset, length, sessionId, dealerId, firmId, rateLimitCtx,
                rejectCallback);
    }

    /// T-0351: the session's own RFQ that a venue QuoteID (`Q` and digits) belongs to.
    private RfqIds.@Nullable Rfq requesterRfqOfQuote(final int sessionId, final String venueQuoteId) {
        RfqIds.Quote quote = rfqIds.venueQuote(venueQuoteId);
        RfqIds.Rfq rfq = quote != null ? rfqIds.rfq(quote.rfqId()) : null;
        return rfq != null && rfq.requesterSessionId() == sessionId ? rfq : null;
    }

    /// T-0303: translates a dealer's `QuoteRequestReject (35=AG)`, a pass ([ArtioRfqInboundTranslator]).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the dealer by
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if refused
    public @Nullable RfqCommand translateQuoteRequestReject(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final RejectionCallback rejectCallback) {
        return rfqInbound.translateQuoteRequestReject(buffer, offset, length, sessionId, dealerId, rejectCallback);
    }

    /// T-0303: translates a `QuoteStatusRequest (35=a)` ([ArtioRfqInboundTranslator]).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param dealerId the id the RFQ engine knows the session by as a dealer
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if answered here
    public @Nullable RfqCommand translateQuoteStatusRequest(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int dealerId, final RejectionCallback rejectCallback) {
        return rfqInbound.translateQuoteStatusRequest(buffer, offset, length, sessionId, dealerId, rejectCallback);
    }

    /// T-0302: the QuoteRequestRejectReason (658) for a pre-trade refusal of a QuoteRequest.
    static int rfqRefusalReason(final String refusal) {
        RejectCause cause = ValidationCauses.infer(refusal); // T-0587: a breach level too
        return cause == RejectCause.KILL_SWITCH_ACTIVE || cause == RejectCause.BREACH_LEVEL ? QRR_NOT_AUTHORIZED
                : QRR_EXCHANGE_CLOSED;
    }

    /// T-0288: why an RFQ price is refused ([PreTradeValidator#validateRfqPrice]), or `null`.
    @Nullable String rfqPriceRefusal(final int instrumentId, final long bidPx, final long offerPx) {
        String bid = preTradeValidator.validateRfqPrice(instrumentId, true, bidPx);
        return bid != null ? bid : preTradeValidator.validateRfqPrice(instrumentId, false, offerPx);
    }

    // ==================================================================
    // Private helpers (mirror of FIXTranslator's static helpers)
    // ==================================================================

    void rejectWithCause(
            final RejectSink rejectCallback,
            final long orderId,
            final RejectCause cause,
            final String reason) {
        rejectCallback.rejectOrderWithReason(orderId,
                rejectCodeMapper.ordRejReason(cause), reason);
    }

    // ==================================================================
    // F-040 dialect decode
    // ==================================================================

    /// T-0181 (Rule NEG-3): the dialect of the session whose message is translated next (poll thread).
    ///
    /// @param plugin the session's dialect plugin
    public void dialect(final OeFixFormatPlugin plugin) {
        this.oePlugin = plugin;
    }

    OeFixFormatPlugin dialect() {
        return oePlugin;
    }

    /// Whether the current message's session is FIXT.1.1 (T-0182).
    boolean fixt() {
        return OeSessionSetup.FIXT_1_1.equals(oePlugin.manifest().beginString());
    }

    /// Runs the dialect plugin's decode over the inbound message and returns the view it
    /// produced. The view is the plugin's reusable instance: valid until the next decode.
    private DecodedRequest decode(final long msgType, final DirectBuffer buffer,
                                  final int offset, final int length) {
        decoded.clear();
        byte[] array = buffer.byteArray();
        int start = offset;
        if (array != null) {
            start += buffer.wrapAdjustment();
        } else {
            // Off-heap inbound buffer: the SPI takes a heap array, so copy into a reusable one.
            if (inboundCopy.length < length) {
                inboundCopy = new byte[Math.max(length, 2 * inboundCopy.length)];
            }
            buffer.getBytes(offset, inboundCopy, 0, length);
            array = inboundCopy;
            start = 0;
        }
        if (!oePlugin.decodeApplicationMessage(msgType, array, start, length, decoded)) {
            throw new IllegalStateException("Order-entry dialect " + oePlugin.manifest().formatId()
                    + " does not decode MsgType=" + (char) msgType);
        }
        return decoded;
    }

    /// The sink the dialect plugin hands its decoded view to; keeps it for the translate method. A mass
    /// cancel's view is read here, during the callback, as [OeRequestSink] says, and not kept: one
    /// that its plugin then clears could lose its side or its instrument, and cancel too much.
    private final class DecodedRequest implements OeRequestSink {
        private @Nullable OeNewOrderView newOrder;
        private @Nullable OeCancelView cancel;
        private @Nullable OeCancelReplaceView cancelReplace;
        private @Nullable MassCancelRequestDescriptor massCancel;
        private String scannedClOrdId = "";

        void clear() {
            newOrder = null;
            cancel = null;
            cancelReplace = null;
            massCancel = null;
        }

        @Override
        public void onNewOrder(final OeNewOrderView view) {
            newOrder = view;
        }

        @Override
        public void onCancel(final OeCancelView view) {
            cancel = view;
        }

        @Override
        public void onCancelReplace(final OeCancelReplaceView view) {
            cancelReplace = view;
        }

        @Override
        public void onMassCancel(final OeMassCancelView view) {
            massCancel = null; // an earlier callback's is never used if this one fails
            massCancel = MassCancelReader.read(view, scannedClOrdId, ArtioFixTranslator.this);
        }

        OeNewOrderView newOrder() {
            return require(newOrder);
        }

        OeCancelView cancel() {
            return require(cancel);
        }

        OeCancelReplaceView cancelReplace() {
            return require(cancelReplace);
        }

        MassCancelRequestDescriptor massCancel() {
            return require(massCancel);
        }

        private static <T> T require(final @Nullable T view) {
            if (view == null) {
                throw new IllegalStateException("Order-entry dialect plugin decoded no view");
            }
            return view;
        }
    }

    // ==================================================================
    // Inner interfaces
    // ==================================================================

    /// Factory for constructing `MatchingCommand` instances — identical
    /// shape to the QFJ {@code FIXTranslator.MatchingCommandFactory}. Defined separately
    /// so test fakes can implement one without the other.
    public interface MatchingCommandFactory {
        /// Builds a NewOrder matching command.
        /// @param sessionId the session id
        /// @param instrumentId the instrument id
        /// @param orderId the order id
        /// @param side the domain side
        /// @param orderType the domain order type
        /// @param accountId the account id
        /// @param firmId the firm id
        /// @param price limit price (fixed-point x 10,000)
        /// @param stopPrice stop price (fixed-point x 10,000)
        /// @param qty order quantity
        /// @param displayQty iceberg display qty
        /// @param minQty minimum fill qty
        /// @param timeInForce TIF wire value
        /// @param receiptTimestampNs receipt ns
        /// @param clOrdId client order id
        /// @param pegType peg type wire value
        /// @param pegOffset signed peg tick offset
        /// @param pegLimitPrice peg price cap
        /// @param execInstFlags parsed ExecInst bitmask
        /// @return the constructed matching command
        MatchingCommand newOrder(int sessionId, int instrumentId, long orderId,
                int side, int orderType, int accountId, int firmId,
                long price, long stopPrice, long qty, long displayQty,
                long minQty, int timeInForce,
                long receiptTimestampNs, String clOrdId,
                byte pegType, int pegOffset, long pegLimitPrice,
                int execInstFlags);

        /// Builds a Cancel matching command.
        /// @param sessionId session id
        /// @param instrumentId instrument id
        /// @param orderId order to cancel
        /// @return the constructed matching command
        MatchingCommand cancel(int sessionId, int instrumentId, long orderId);

        /// Builds a CancelReplace matching command.
        /// @param sessionId session id
        /// @param instrumentId instrument id
        /// @param orderId order to replace
        /// @param side domain side
        /// @param orderType domain order type
        /// @param accountId account id
        /// @param firmId firm id
        /// @param price new limit price
        /// @param stopPrice new stop price
        /// @param qty new quantity
        /// @param displayQty new iceberg display
        /// @param minQty new minimum fill
        /// @param timeInForce TIF
        /// @param receiptTimestampNs receipt ns
        /// @param clOrdId new client order id
        /// @param pegType peg type
        /// @param pegOffset peg tick offset
        /// @param pegLimitPrice peg price cap
        /// @param execInstFlags ExecInst bitmask
        /// @return the constructed matching command
        MatchingCommand cancelReplace(int sessionId, int instrumentId, long orderId,
                int side, int orderType, int accountId, int firmId,
                long price, long stopPrice, long qty, long displayQty,
                long minQty, int timeInForce,
                long receiptTimestampNs, String clOrdId,
                byte pegType, int pegOffset, long pegLimitPrice,
                int execInstFlags);
    }

    /// Callback for sending rejections — mirror of
    /// the QFJ {@code FIXTranslator.RejectionCallback} minus the `QuickFIX/J Message`
    /// parameter (the future `ArtioSessionHandler` holds the inbound
    /// buffer directly and does not need it handed back). Feature 042: its order-entry rejects are
    /// [RejectSink]'s, which another protocol implements on its own; these are the RFQ ones.
    public interface RejectionCallback extends RejectSink {

        /// T-0288 / T-0301 — Sends a rejection for a `Quote (35=S)` or `QuoteCancel (35=Z)`: a
        /// `QuoteStatusReport (35=AI)` with the given `QuoteStatus` (5 Rejected, 9 Quote Not Found)
        /// and the reason in `Text (58)`. The default calls [#rejectOrder].
        ///
        /// @param quoteReqId  the message's `QuoteReqID (131)`
        /// @param quoteId     the dealer's `QuoteID (117)`, or `null` (T-0351: the report then carries
        ///     [RfqIds#NO_RFQ_ID], as FIX 4.4 requires a QuoteID)
        /// @param quoteStatus the `QuoteStatus (297)` to report
        /// @param reason      rejection reason text
        default void rejectQuote(final String quoteReqId, final @Nullable String quoteId, final int quoteStatus,
                                 final String reason) {
            rejectOrder(0, reason);
        }

        /// T-0302 — Sends a `QuoteRequestReject (35=AG)` for a refused `QuoteRequest`, with the
        /// requester's `QuoteReqID`, the `QuoteRequestRejectReason (658)` and the reason in Text.
        /// The default calls [#rejectOrder].
        ///
        /// @param quoteReqId the requester's QuoteReqID
        /// @param symbol the symbol it named, or empty
        /// @param reason the QuoteRequestRejectReason
        /// @param text the reason in words
        default void rejectQuoteRequest(final String quoteReqId, final String symbol, final int reason,
                                        final String text) {
            rejectOrder(0, text);
        }

        /// T-0355 — Sends one `QuoteRequestReject (35=AG)` refusing an RFQ list as a whole, its
        /// NoRelatedSym naming every line. The default names the first line only, through
        /// [#rejectQuoteRequest].
        ///
        /// @param quoteReqId the requester's QuoteReqID
        /// @param symbols each line's symbol, in line order (`[N/A]` for a line naming none)
        /// @param reason the QuoteRequestRejectReason
        /// @param text the reason in words
        default void rejectQuoteList(final String quoteReqId, final java.util.List<String> symbols, final int reason,
                                     final String text) {
            rejectQuoteRequest(quoteReqId, symbols.isEmpty() ? "" : symbols.get(0), reason, text);
        }

        /// T-0303 — Answers a `QuoteStatusRequest (35=a)` the session layer can answer alone: a
        /// `QuoteStatusReport (35=AI)` echoing its QuoteStatusReqID, QuoteStatus 9 (Quote Not Found),
        /// with the reason in Text. The default calls [#rejectOrder].
        ///
        /// @param quoteStatusReqId the request's QuoteStatusReqID (649)
        /// @param quoteId the QuoteID the request named, echoed (T-0351); `null` when it named none, and
        ///     the report then carries [RfqIds#NO_RFQ_ID]
        /// @param reason the reason in words
        default void rejectQuoteStatusRequest(final String quoteStatusReqId, final @Nullable String quoteId,
                                              final String reason) {
            rejectQuoteStatusRequest(quoteStatusReqId, quoteId, RfqStatusRefusals.QUOTE_NOT_FOUND, reason);
        }

        /// T-0363 — As the three-argument form, with the QuoteStatus given (5 Rejected, 9 Quote Not Found).
        /// @param quoteStatusReqId the request's QuoteStatusReqID (649)
        /// @param quoteId the QuoteID the request named, or `null`
        /// @param quoteStatus the QuoteStatus (297)
        /// @param reason the reason in words
        default void rejectQuoteStatusRequest(final String quoteStatusReqId, final @Nullable String quoteId,
                                              final int quoteStatus, final String reason) {
            rejectOrder(0, reason);
        }
    }
}
