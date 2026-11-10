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
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.session.ArtioFixDecoders.QuoteAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteCancelAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteRequestAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteResponseAcceptor;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;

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
    private static final int BUSINESS_REJECT_OTHER = 0;
    private static final int BUSINESS_REJECT_UNKNOWN_ID = 1;
    /// T-0351: BusinessRejectReason 5, Conditionally Required Field Missing.
    private static final int BUSINESS_REJECT_FIELD_MISSING = 5;
    private static final int QUOTE_RESP_HIT_LIFT = 1;
    private static final int QUOTE_RESP_COUNTER = 2;
    private static final int QUOTE_RESP_PASS = 6;
    private static final int BUSINESS_REJECT_NOT_AUTHORIZED = 6;
    private static final int QUOTE_STATUS_REJECTED = 5;
    private static final int QUOTE_STATUS_NOT_FOUND = 9;
    private static final int QUOTE_CANCEL_ALL = 4;
    private static final int FIX_TIF_DAY = OeCodes.TIF_DAY;
    private static final int FIX_TIF_IOC = OeCodes.TIF_IOC;
    private static final int FIX_TIF_FOK = OeCodes.TIF_FOK;
    private static final int FIX_TIF_GTD = OeCodes.TIF_GTD;

    // Order type
    private static final int FIX_ORDTYPE_MARKET = OeCodes.ORD_TYPE_MARKET;
    private static final int FIX_ORDTYPE_LIMIT = OeCodes.ORD_TYPE_LIMIT;
    private static final int FIX_ORDTYPE_STOP = OeCodes.ORD_TYPE_STOP;
    private static final int FIX_ORDTYPE_STOPLIMIT = OeCodes.ORD_TYPE_STOP_LIMIT;

    // Side
    private static final int FIX_SIDE_BUY = OeCodes.SIDE_BUY;
    private static final int FIX_SIDE_SELL = OeCodes.SIDE_SELL;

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
    private final OeFixFormatPlugin oePlugin;
    private final DecodedRequest decoded = new DecodedRequest();
    private byte[] inboundCopy = new byte[0];
    /// T-0301: the RFQ ids, the clients' own and the venue's (at most [#RFQ_MAPPINGS] RFQs
    /// remembered, the oldest forgotten first). Shared with the RFQ response poller.
    private RfqIds rfqIds = new RfqIds(RFQ_MAPPINGS);
    /// T-0311: see [#setMaxNamedDealers].
    private int maxNamedDealers = 64;
    /// T-0303: the dealer's pass and QuoteStatusRequest.
    private final ArtioRfqInboundTranslator rfqInbound = new ArtioRfqInboundTranslator(this);
    /// T-0355: a QuoteRequest that is an RFQ list.
    private final ArtioRfqListTranslator rfqLists = new ArtioRfqListTranslator(this);

    // Reusable per-translate-method snapshots + parser. Each method
    // resets its snapshot, runs the parser once, then reads the tags.
    private final QuoteRequestAcceptor quoteRequestAcceptor = new QuoteRequestAcceptor();
    private final QuoteAcceptor quoteAcceptor = new QuoteAcceptor();
    private final QuoteCancelAcceptor quoteCancelAcceptor = new QuoteCancelAcceptor();
    private final QuoteResponseAcceptor quoteResponseAcceptor = new QuoteResponseAcceptor();

    /// T-0355: read with the QuoteRequest's groups, so that a list's lines are kept apart.
    private final OtfParser quoteRequestParser =
            new OtfParser(quoteRequestAcceptor, FixGroupFields.of("QuoteRequest"));
    private final OtfParser quoteParser = new OtfParser(quoteAcceptor, new LongDictionary());
    private final OtfParser quoteCancelParser = new OtfParser(quoteCancelAcceptor, new LongDictionary());
    private final OtfParser quoteResponseParser =
            new OtfParser(quoteResponseAcceptor, new LongDictionary());

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// T-0230: the venue's time zone, in which an `ExpireDate` ends; see [#setVenueZone].
    private volatile ZoneId venueZone = ZoneOffset.UTC;
    /// T-0291: the instruments' trading dates, for a GTD order given only its ExpireDate.
    private volatile @Nullable TradingDates tradingDates;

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
            final RejectionCallback rejectCallback) {
        try {
            OeNewOrderView a = decode(MSG_TYPE_NEW_ORDER_SINGLE, buffer, offset, length).newOrder();

            // T-0288: a price or quantity the venue cannot hold exactly is refused, never truncated.
            String inexact = a.inexactValue();
            if (inexact != null) {
                rejectWithCause(rejectCallback, orderId,
                        a.inexactValueTooLarge() ? RejectCause.EXCEEDS_LIMIT : RejectCause.VALIDATION_FAILED,
                        inexact);
                return null;
            }

            // Feature 041 RD-4: by Symbol, by SecurityID, or both.
            int instrumentId = resolveInstrument(a.hasSymbol(), a.symbol(), a.securityId(), a.securityIdSource());
            if (instrumentId < 0) {
                rejectWithCause(rejectCallback, orderId, instrumentRefusalCause, instrumentRefusal);
                return null;
            }
            String symbol = resolvedSymbol;

            if (a.hasHandlInst() && a.handlInst() != 1) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.INVALID_HANDL_INST,
                        "HandlInst must be 1 (automated private)");
                return null;
            }

            int fixSide = a.side();
            int fixOrdType = a.orderType();
            int fixTif = a.hasTimeInForce() ? a.timeInForce() : FIX_TIF_DAY;

            if (!OeOrderMappings.isCoherentAuctionOrdTypeAndTif(fixOrdType, fixTif)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.INCOHERENT_TIF_ORDTYPE,
                        "Incoherent OrdType/TIF combination");
                return null;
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
                return null;
            }

            if (auctionInternalOrderType >= 0) {
                boolean priceSet = a.hasPrice();
                if (auctionInternalOrderType == OrderType.MOO.wireValue() && priceSet) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.SPURIOUS_PRICE, "MOO requires no Price");
                    return null;
                }
                if (auctionInternalOrderType == OrderType.MOC.wireValue() && priceSet) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.SPURIOUS_PRICE, "MOC requires no Price");
                    return null;
                }
                if (auctionInternalOrderType == OrderType.LOO.wireValue() && !priceSet) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.MISSING_REQUIRED_PRICE, "LOO requires Price");
                    return null;
                }
                if (auctionInternalOrderType == OrderType.LOC.wireValue() && !priceSet) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.MISSING_REQUIRED_PRICE, "LOC requires Price");
                    return null;
                }
            }

            TifFeature tifFeature = OeOrderMappings.mapTifToFeature(fixTif);
            if (tifFeature != null && !featureSet.supports(tifFeature)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.UNSUPPORTED_TIME_IN_FORCE,
                        FeatureRejectText.forValue(tifFeature));
                return null;
            }
            SideFeature sideFeature = OeOrderMappings.mapSideToFeature(fixSide);
            if (sideFeature == null || !featureSet.supports(sideFeature)) {
                String text = sideFeature != null
                        ? FeatureRejectText.forValue(sideFeature)
                        : "Unsupported Side value";
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.UNSUPPORTED_SIDE, text);
                return null;
            }

            boolean isStop = fixOrdType == FIX_ORDTYPE_STOP || fixOrdType == FIX_ORDTYPE_STOPLIMIT;
            if (isStop && (fixTif == FIX_TIF_IOC || fixTif == FIX_TIF_FOK)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.INCOHERENT_STOP_TIF,
                        "Stop orders may not be IOC or FOK");
                return null;
            }

            long price = a.hasPrice() ? a.price() : 0L;
            long stopPrice = a.hasStopPx() ? a.stopPx() : 0L;
            long qty = a.orderQty();
            long displayQty = a.hasDisplayQty() ? a.displayQty() : 0L;
            long minQty = a.hasMinQty() ? a.minQty() : 0L;

            String clOrdId = a.clOrdId().toString();
            String account = a.hasAccount() ? a.account().toString() : null;
            int accountId = account != null ? membershipService.resolveAccountId(account) : 0;
            int domainSide = OeOrderMappings.domainSide(fixSide);

            long gtdExpireAt = 0L;
            String expireDate = null;
            if (fixTif == FIX_TIF_GTD) {
                // T-0230: the expiry is what the order says (it used to be a day from now whatever
                // the date). An order that says nothing readable gets a past expiry and is
                // rejected by the pre-trade check (F-004 Rule T-4).
                gtdExpireAt = GtdExpiryTime.epochMillis(a.hasExpireDate() ? a.expireDate() : "",
                        a.hasExpireTime() ? a.expireTime() : "", venueZone, tradingDates, instrumentId);
                expireDate = a.hasExpireDate() ? a.expireDate().toString() : null;
            }

            byte pegType = PegType.NONE.wireValue();
            int pegOffset = 0;
            long pegLimitPrice = 0L;
            if (a.hasPegPriceType()) {
                int rawPegType = a.pegPriceType();
                PegTypeFeature pegFeature = OeOrderMappings.mapPegPriceTypeToFeature(rawPegType);
                if (pegFeature != null && !featureSet.supports(pegFeature)) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.UNSUPPORTED_PEG_TYPE,
                            FeatureRejectText.forValue(pegFeature));
                    return null;
                }
                pegType = OeOrderMappings.mapPegPriceType(rawPegType, domainSide);
            }
            if (a.hasPegOffset()) {
                pegOffset = a.pegOffset();
            }
            if (a.hasPegLimitPrice()) {
                pegLimitPrice = a.pegLimitPrice();
            }

            int execInstMask = ExecInstFlags.NONE;
            if (a.hasExecInst()) {
                String raw = a.execInst().toString();
                Integer parsed = ExecInstFlags.parse(raw);
                if (parsed == null) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.UNSUPPORTED_EXEC_INST,
                            "Unsupported ExecInst flag: " + raw);
                    return null;
                }
                execInstMask = parsed;
                for (final ExecInstFeature flag : ExecInstFeature.values()) {
                    if (ExecInstFlags.has(execInstMask, flag) && !featureSet.supports(flag)) {
                        rejectWithCause(rejectCallback, orderId,
                                RejectCause.UNSUPPORTED_EXEC_INST,
                                FeatureRejectText.forValue(flag));
                        return null;
                    }
                }
            }

            int internalOrderType = auctionInternalOrderType >= 0
                    ? auctionInternalOrderType
                    : OeOrderMappings.deriveOrderType(fixOrdType, fixTif);
            OrderContext immutable = new OrderContext(
                    orderId, clOrdId, instrumentId, sessionId,
                    domainSide, internalOrderType,
                    fixTif, price, qty, displayQty, minQty,
                    accountId, firmId, gtdExpireAt,
                    receiptNanos(rateLimitCtx), expireDate, stopPrice,
                    pegType, pegOffset, pegLimitPrice,
                    execInstMask);
            MutableOrderContext ctx = new MutableOrderContext(
                    immutable, symbol, account, senderCompId);

            // T-0301: one id space per session with its RFQ QuoteIDs and QuoteRespIDs.
            if (orderContextStore.isClOrdIdUsed(clOrdId) || usedInRfq(sessionId, clOrdId)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.DUPLICATE_CLORDID, "Duplicate ClOrdID: " + clOrdId);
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

            if (rateLimitCtx != null && rateLimitCtx.otrMonitor() != null) {
                rateLimitCtx.otrMonitor().recordOrder();
            }

            orderContextStore.put(ctx);

            if ((execInstMask & ExecInstFlags.SUSPEND) != 0) {
                ctx.markSuspended();
                rejectCallback.onOrderSuspended(ctx);
                return null;
            }

            return commandFactory.newOrder(
                    sessionId, instrumentId, orderId,
                    domainSide, internalOrderType,
                    accountId, firmId, price, stopPrice, qty, displayQty, minQty,
                    fixTif, immutable.receiptTimestampNs(), clOrdId,
                    pegType, pegOffset, pegLimitPrice,
                    execInstMask);

        } catch (final Exception e) {
            LOG.error("Failed to translate NewOrderSingle orderId={}", orderId, e);
            rejectWithCause(rejectCallback, orderId,
                    RejectCause.INTERNAL_ERROR, "Internal error");
            return null;
        }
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
    /// @param rejectCallback callback for sending rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected
    public @Nullable MatchingCommand translateCancel(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId,
            final RejectionCallback rejectCallback) {
        return translateCancel(buffer, offset, length, sessionId, null, rejectCallback);
    }

    /// As [#translateCancel(DirectBuffer, int, int, int, RejectionCallback)], through the session's throttle.
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId the integer session identifier
    /// @param rateLimitCtx the session's rate-limit state, or `null`
    /// @param rejectCallback callback for sending rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected or throttled
    public @Nullable MatchingCommand translateCancel(final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectionCallback rejectCallback) {
        try {
            OeCancelView a = decode(MSG_TYPE_ORDER_CANCEL_REQUEST, buffer, offset, length).cancel();

            String origClOrdId = a.origClOrdId().toString();
            long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId);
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
            if (ctx.closedStatus() != 0) {
                // T-0219: cancelled, expired or rejected; its context is still resolvable.
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_TOO_LATE, ctx, "Order already terminal");
                return null;
            }
            if (ctx.isPendingReplace()) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_ALREADY_PENDING, ctx, "Order is pending replace");
                return null;
            }
            if (ctx.pendingRequest() != null) {
                // T-0219: an earlier cancel for this order is still outstanding.
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_ALREADY_PENDING, ctx, "Order is pending cancel");
                return null;
            }

            // Feature 041 RD-4: the order's instrument, by Symbol or by SecurityID.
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

            if (preTradeValidator.rateLimitStep("F", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            if (ctx.isSuspended()) {
                String cancelClOrdId = a.clOrdId().toString();
                orderContextStore.updateClOrdId(orderId, cancelClOrdId);
                ctx.setCancelRequested(true);
                rejectCallback.onSuspendedCancel(ctx);
                return null;
            }

            int instrumentId = instrumentService.resolveInstrumentId(symbol);

            String cancelClOrdId = a.clOrdId().toString();
            // T-0219: remember what this request changes, in case it is refused.
            ctx.beginRequest(false, cancelClOrdId);
            orderContextStore.updateClOrdId(orderId, cancelClOrdId);
            // T-0214: the confirmation of this cancel answers a request, so it carries OrigClOrdID.
            ctx.setCancelRequested(true);

            return commandFactory.cancel(sessionId, instrumentId, orderId);

        } catch (final Exception e) {
            LOG.error("Failed to translate OrderCancelRequest", e);
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, null, "Internal error");
            return null;
        }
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
            final RejectionCallback rejectCallback) {
        try {
            OeCancelReplaceView a = decode(MSG_TYPE_ORDER_CANCEL_REPLACE, buffer, offset, length).cancelReplace();

            String origClOrdId = a.origClOrdId().toString();
            long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId);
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
            if (origCtx.closedStatus() != 0) {
                // T-0219: cancelled, expired or rejected; its context is still resolvable.
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_TOO_LATE, origCtx, "Order already terminal");
                return null;
            }
            if (origCtx.isPendingReplace()) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_ALREADY_PENDING, origCtx,
                        "Order is pending replace");
                return null;
            }
            if (origCtx.pendingRequest() != null) {
                // T-0219: a cancel for this order is still outstanding.
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_ALREADY_PENDING, origCtx,
                        "Order is pending cancel");
                return null;
            }

            // Feature 041 RD-4: the order's instrument, by Symbol or by SecurityID. A Symbol alone is
            // checked against the order first, as before.
            boolean bySecurityId = a.securityId().length() > 0 || a.securityIdSource().length() > 0;
            if (!bySecurityId && !a.symbol().toString().equals(origCtx.symbol())) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, "Symbol mismatch");
                return null;
            }
            int instrumentId = resolveInstrument(a.hasSymbol(), a.symbol(), a.securityId(), a.securityIdSource());
            if (instrumentId < 0) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, instrumentRefusal);
                return null;
            }
            String symbol = resolvedSymbol;
            if (!symbol.equals(origCtx.symbol())) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, "Symbol mismatch");
                return null;
            }

            int fixSide = a.side();
            int fixOrdType = a.hasOrderType()
                    ? a.orderType()
                    : origCtx.orderType() == 1 ? FIX_ORDTYPE_MARKET : FIX_ORDTYPE_LIMIT;
            int fixTif = a.hasTimeInForce() ? a.timeInForce() : origCtx.timeInForce();

            long price = a.hasPrice() ? a.price() : 0L;
            long qty = a.orderQty();
            long displayQty = a.hasDisplayQty() ? a.displayQty() : 0L;
            long minQty = a.hasMinQty() ? a.minQty() : 0L;
            long stopPrice = a.hasStopPx() ? a.stopPx() : 0L;

            String clOrdId = a.clOrdId().toString();
            String account = a.hasAccount() ? a.account().toString() : origCtx.account();
            int accountId = account != null ? membershipService.resolveAccountId(account) : 0;
            int domainSide = OeOrderMappings.domainSide(fixSide);

            // T-0219 (F-002 Rule 7): the replacement must keep the order's type class and leave
            // quantity above what has already filled.
            int replacementOrderType = OeOrderMappings.deriveOrderType(fixOrdType, fixTif);
            if (OrderType.reportedClass(replacementOrderType) != OrderType.reportedClass(origCtx.orderType())) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                        "OrdType cannot be changed via cancel/replace");
                return null;
            }
            if (qty <= origCtx.cumQty()) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                        "OrderQty must exceed the quantity already filled");
                return null;
            }

            if (domainSide != origCtx.side()) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, "Side cannot be changed on cancel/replace");
                return null;
            }

            int origExecInst = origCtx.execInst();
            if ((origExecInst & ExecInstFlags.DNI) != 0 && qty > origCtx.quantity()) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                        "DNI: quantity may not increase on cancel/replace");
                return null;
            }
            if ((origExecInst & ExecInstFlags.DNR) != 0 && qty < origCtx.quantity()) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                        "DNR: quantity may not reduce on cancel/replace");
                return null;
            }

            if (orderContextStore.isClOrdIdUsed(clOrdId) || usedInRfq(sessionId, clOrdId)) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_DUPLICATE_CL_ORD_ID, origCtx,
                        "Duplicate ClOrdID: " + clOrdId);
                return null;
            }

            byte pegType = PegType.NONE.wireValue();
            int pegOffset = 0;
            long pegLimitPrice = 0L;
            if (a.hasPegPriceType()) {
                pegType = OeOrderMappings.mapPegPriceType(a.pegPriceType(), domainSide);
            }
            if (a.hasPegOffset()) {
                pegOffset = a.pegOffset();
            }
            if (a.hasPegLimitPrice()) {
                pegLimitPrice = a.pegLimitPrice();
            }
            // T-0219: applied to the context only once the request has passed every check (below).
            final boolean pegChanged = a.hasPegPriceType() || a.hasPegOffset() || a.hasPegLimitPrice();

            int replacementExecInst = origExecInst;
            boolean execInstChanged = false;
            if (a.hasExecInst()) {
                String raw = a.execInst().toString();
                Integer parsed = ExecInstFlags.parse(raw);
                if (parsed == null) {
                    rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, "Unsupported ExecInst flag: " + raw);
                    return null;
                }
                switch (execInstCancelReplacePolicy) {
                    case REJECT_ON_CHANGE -> {
                        if (parsed.intValue() != origExecInst) {
                            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                                    "ExecInst may not be changed on cancel/replace");
                            return null;
                        }
                    }
                    case ALLOW_CHANGE -> {
                        for (final ExecInstFeature flag : ExecInstFeature.values()) {
                            if (ExecInstFlags.has(parsed, flag) && !featureSet.supports(flag)) {
                                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx,
                                        FeatureRejectText.forValue(flag));
                                return null;
                            }
                        }
                        replacementExecInst = parsed;
                        execInstChanged = true;
                    }
                    case PRESERVE_ORIGINAL -> {
                        // silently drop inbound
                    }
                    default -> { }
                }
            }

            String expireDate = a.hasExpireDate() ? a.expireDate().toString() : origCtx.expireDate();
            // T-0230: a replacement that names a new expiry takes it; otherwise the order keeps
            // the one it has. A replacement that is no longer good-till-date has none.
            long replacementExpireAt = fixTif != FIX_TIF_GTD ? 0L
                    : a.hasExpireDate() || a.hasExpireTime()
                            ? GtdExpiryTime.epochMillis(a.hasExpireDate() ? a.expireDate() : "",
                                    a.hasExpireTime() ? a.expireTime() : "", venueZone, tradingDates, instrumentId)
                            : origCtx.gtdExpireAt();
            OrderContext replacementCtx = new OrderContext(
                    orderId, clOrdId, instrumentId, sessionId,
                    domainSide, replacementOrderType,
                    fixTif, price, qty, displayQty, minQty,
                    accountId, firmId, replacementExpireAt,
                    receiptNanos(rateLimitCtx), expireDate, stopPrice,
                    pegType, pegOffset, pegLimitPrice,
                    replacementExecInst);

            long transactTimeMs = venueClock.millis();
            String rejection = preTradeValidator.validate(
                    replacementCtx, instrumentId, rateLimitCtx, "G",
                    firmId, senderCompId, restingOrderCount, transactTimeMs);
            if (rejection != null) {
                if (!RateLimitChecker.throttled(rateLimitCtx)) { // a throttled request's reply is the session layer's
                    rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, origCtx, rejection);
                }
                return null;
            }

            // T-0219: capture what the request is about to change (and the exposure its pre-trade
            // check added), then apply it. A refusal puts all of it back.
            origCtx.beginRequest(true, clOrdId,
                    preTradeValidator.lastSessionExposureChanged(), preTradeValidator.lastPriorSessionNotional(),
                    preTradeValidator.lastFirmExposureChanged(), preTradeValidator.lastPriorFirmNotional(),
                    replacementCtx);
            if (pegChanged) {
                origCtx.updatePegParams(pegType, pegOffset, pegLimitPrice);
            }
            if (execInstChanged) {
                origCtx.updateExecInst(replacementExecInst);
                orderContextStore.execInstChanged(origCtx); // T-0346: the CINB index
            }
            origCtx.setPendingReplace(true);
            orderContextStore.updateClOrdId(orderId, clOrdId);

            return commandFactory.cancelReplace(
                    sessionId, instrumentId, orderId,
                    domainSide, replacementOrderType,
                    accountId, firmId, price, stopPrice, qty, displayQty, minQty,
                    fixTif, replacementCtx.receiptTimestampNs(), clOrdId,
                    pegType, pegOffset, pegLimitPrice,
                    replacementExecInst);

        } catch (final Exception e) {
            LOG.error("Failed to translate OrderCancelReplaceRequest", e);
            rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, null, "Internal error");
            return null;
        }
    }

    // ==================================================================
    // 35=q OrderMassCancelRequest
    // ==================================================================

    /// Parsed descriptor mirroring the QFJ {@code FIXTranslator.MassCancelRequestDescriptor}.
    ///
    /// @param clOrdId               echoed ClOrdID
    /// @param massCancelRequestType wire char
    /// @param symbol                resolved symbol when scope is per-security
    /// @param instrumentId          resolved instrument id when scope is per-security
    public record MassCancelRequestDescriptor(
            String clOrdId,
            char massCancelRequestType,
            @Nullable String symbol,
            @Nullable Integer instrumentId) { }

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

    /// Parses a FIX `OrderMassCancelRequest (35=q)` into a
    /// [MassCancelRequestDescriptor].
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param rejectCallback callback for parser-level rejections
    /// @return a parsed descriptor, or `null` on parser-level rejection
    public @Nullable MassCancelRequestDescriptor translateMassCancelRequest(
            final DirectBuffer buffer, final int offset, final int length,
            final RejectionCallback rejectCallback) {
        try {
            OeMassCancelView a = decode(MSG_TYPE_ORDER_MASS_CANCEL, buffer, offset, length).massCancel();

            String clOrdId = a.clOrdId().toString();
            char massCancelRequestType = a.massCancelRequestType();

            if (massCancelRequestType == '1') {
                if (!a.hasSymbol() && a.securityId().length() == 0) {
                    rejectCallback.rejectCancel(
                            "MassCancelRequestType=1 (CancelOrdersForASecurity) "
                                    + "requires Symbol (tag 55) or SecurityID (tag 48)");
                    return null;
                }
                // Feature 041 RD-4: by Symbol or SecurityID; an unknown one cancels nothing.
                int instrumentId = resolveInstrument(a.hasSymbol(), a.symbol(), a.securityId(), a.securityIdSource());
                String symbol = instrumentId >= 0 ? resolvedSymbol : a.symbol().toString();
                Integer instrumentIdBox = instrumentId < 0 ? null : Integer.valueOf(instrumentId);
                return new MassCancelRequestDescriptor(
                        clOrdId, massCancelRequestType, symbol, instrumentIdBox);
            }

            if (massCancelRequestType == '7') {
                return new MassCancelRequestDescriptor(
                        clOrdId, massCancelRequestType, null, null);
            }

            return new MassCancelRequestDescriptor(
                    clOrdId, massCancelRequestType, null, null);

        } catch (final Exception e) {
            LOG.error("Failed to translate OrderMassCancelRequest", e);
            rejectCallback.rejectCancel("Internal error");
            return null;
        }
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
        boolean hasId = securityId.length() > 0;
        if (hasId != (securityIdSource.length() > 0)) {
            return refuse(RejectCause.VALIDATION_FAILED,
                    hasId ? "SecurityID requires SecurityIDSource" : "SecurityIDSource requires SecurityID");
        }
        String bySymbolName = hasSymbol ? symbol.toString() : "";
        int bySymbol = hasSymbol ? instrumentService.resolveInstrumentId(bySymbolName) : -1;
        if (!hasId) {
            if (!hasSymbol) {
                return refuse(RejectCause.VALIDATION_FAILED, "Symbol required");
            }
            if (bySymbol < 0) {
                return refuse(RejectCause.UNKNOWN_SYMBOL, "Unknown symbol: " + bySymbolName);
            }
            resolvedSymbol = bySymbolName;
            return bySymbol;
        }
        String id = securityId.toString();
        SecurityIdSource source = SecurityIdSource.fromFix(securityIdSource);
        if (source == null) {
            return refuse(RejectCause.VALIDATION_FAILED, "Unsupported SecurityIDSource " + securityIdSource);
        }
        Instrument byId = instrumentService.findInstrumentBySecurityId(source, id).orElse(null);
        if (byId == null) {
            return refuse(RejectCause.UNKNOWN_SYMBOL,
                    "Unknown SecurityID " + id + " (SecurityIDSource " + securityIdSource + ")");
        }
        if (hasSymbol && bySymbol != byId.id()) {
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
            quoteRequestParser.onMessage(buffer, offset, length);
            QuoteRequestAcceptor a = quoteRequestAcceptor;
            String quoteReqId = a.quoteReqId();
            // T-0355 (RQ-21): NoRelatedSym 2 or more is an RFQ list.
            if (a.isList()) {
                return rfqLists.translate(a, sessionId, firmId, senderCompId, rateLimitCtx, rejectCallback);
            }

            if (!rfqRole(sessionId).mayRequest()) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_NOT_AUTHORIZED,
                        "Session may not request quotes (its RFQ role is DEALER)");
                return null;
            }

            // T-0288: a quantity the venue cannot hold exactly is refused, never truncated.
            String inexact = a.inexact;
            if (inexact != null) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_EXCEEDS_LIMIT, inexact);
                return null;
            }

            // Feature 041 RD-4: by Symbol, by SecurityID, or both.
            String requestedSymbol = a.symbol();
            int instrumentId = resolveInstrument(!requestedSymbol.isEmpty(), requestedSymbol, a.securityId(),
                    a.securityIdSource());
            if (instrumentId < 0) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_UNKNOWN_SYMBOL, instrumentRefusal);
                return null;
            }

            String rfqRejection = preTradeValidator.validateRfqQuoteRequest(
                    instrumentId, sessionId, firmId, accountIdOf(a.account()));
            if (rfqRejection != null) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), rfqRefusalReason(rfqRejection),
                        rfqRejection);
                return null;
            }

            int fixSide = a.sideSet ? a.side : 0;
            int domainSide = fixSide == FIX_SIDE_BUY ? 0 : fixSide == FIX_SIDE_SELL ? 1 : 2;
            long qty = a.orderQtySet ? a.orderQty : 0L;

            // T-0303 (Feature 011 Rule W-1): the requester's ExpireTime, a UTC timestamp in the future.
            long expireTimeMs = 0L;
            String expireTime = a.expireTime();
            if (!expireTime.isEmpty()) {
                expireTimeMs = GtdExpiryTime.utcMillis(expireTime);
                if (expireTimeMs < 0) {
                    rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER,
                            "ExpireTime (126) is not a UTCTimestamp: " + expireTime);
                    return null;
                }
                if (expireTimeMs <= venueClock.millis()) {
                    rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_TOO_LATE,
                            "ExpireTime (126) has passed");
                    return null;
                }
            }

            // T-0342 (Feature 011 Rule QT-1): 0 Indicative or 1 Tradeable; absent, the request default.
            if (a.requestQuoteType() < 0) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER,
                        "QuoteType (537) must be 0 (Indicative) or 1 (Tradeable): " + a.quoteType());
                return null;
            }

            // T-0311 (RQ-11): the dealer firms named (Parties, PartyRole 35), checked for form here; the
            // engine decides whether the requester may ask them.
            a.parties.end();
            String partiesProblem = a.parties.problem();
            if (partiesProblem != null) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER, partiesProblem);
                return null;
            }
            int namedFirms = a.parties.distinctNamed();
            if (namedFirms > maxNamedDealers) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_NO_MARKET,
                        "More dealers named (" + namedFirms + ") than the venue's maximum (" + maxNamedDealers + ")");
                return null;
            }

            if (preTradeValidator.rateLimitStep("R", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            long rfqId = rfqIds.openRfq(sessionId, quoteReqId, instrumentId, domainSide, senderCompId);
            if (rfqId < 0) {
                rejectCallback.rejectQuoteRequest(quoteReqId, a.symbol(), QRR_OTHER,
                        "Duplicate QuoteReqID: " + quoteReqId);
                return null;
            }

            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(1)
                    .sessionId(sessionId).participantId(rfqIds.participantId(participant(sessionId)))
                    .rfqId(rfqId)
                    .instrumentId(instrumentId)
                    .side(domainSide)
                    .quantity(qty)
                    .expireTimeMs(expireTimeMs)
                    .quoteType(a.requestQuoteType())
                    .firmId(firmId)
                    .accountId(accountIdOf(a.account()))
                    .namedDealers(namedFirms > 0 ? a.parties.named() : NO_NAMED_DEALERS);
            return cmd;
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteRequest", e);
            rejectCallback.rejectQuoteRequest(quoteRequestAcceptor.quoteReqId(), "", QRR_OTHER, "Internal error");
            return null;
        }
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
        try {
            quoteAcceptor.reset();
            quoteParser.onMessage(buffer, offset, length);
            QuoteAcceptor a = quoteAcceptor;
            String quoteReqId = a.quoteReqId();
            String dealerQuoteId = a.quoteIdSet ? a.quoteId() : "";

            if (!rfqRole(sessionId).mayQuote()) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, dealerQuoteId,
                        "Session may not quote (its RFQ role is REQUESTER)");
                return null;
            }
            RfqIds.Rfq rfq = rfqIds.dealerRfq(quoteReqId);
            // T-0355: QuoteReqID a list's id, the Instrument naming the line.
            RfqIds.RfqList list = rfq == null ? rfqIds.dealerList(quoteReqId) : null;
            if (list != null) {
                rfq = rfqLists.lineOf(list, a.instrument);
                if (rfq == null) {
                    rejectCallback.rejectQuote(quoteReqId, dealerQuoteId.isEmpty() ? null : dealerQuoteId,
                            QUOTE_STATUS_REJECTED, ArtioRfqListTranslator.notOnList(list, a.instrument));
                    return null;
                }
            }
            if (rfq == null) {
                rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                        "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }
            if (dealerQuoteId.isEmpty()) {
                // T-0351: the report names no quote of the dealer's, so its QuoteID is the RFQ's id.
                rejectCallback.rejectQuote(quoteReqId, RfqIds.venueRfqId(rfq.rfqId()), QUOTE_STATUS_REJECTED,
                        "QuoteID is required");
                return null;
            }

            // T-0288: a price or size the venue cannot hold exactly, or a price the order book would
            // refuse, is refused with a rejecting QuoteStatusReport.
            String refusal = a.inexact != null ? a.inexact : rfqPriceRefusal(rfq.instrumentId(), a.bidPx, a.offerPx);
            refusal = refusal != null ? refusal : preTradeValidator.validateRfqParty(sessionId, firmId,
                    accountIdOf(a.account()));
            if (refusal != null) {
                rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED, refusal);
                return null;
            }
            if (orderContextStore.isClOrdIdUsed(dealerQuoteId)) {
                rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                        "QuoteID " + dealerQuoteId + " is already used as a ClOrdID");
                return null;
            }
            // T-0303 (Feature 011 Rule Q-S-6): the quote's own expiry; the engine checks it against
            // the clock and the RFQ's ExpireTime.
            long validUntil = 0L;
            String validUntilTime = a.validUntilTime();
            if (!validUntilTime.isEmpty()) {
                validUntil = GtdExpiryTime.utcMillis(validUntilTime);
                if (validUntil < 0) {
                    rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                            "ValidUntilTime (62) is not a UTCTimestamp: " + validUntilTime);
                    return null;
                }
            }
            if (preTradeValidator.rateLimitStep("S", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            long quoteId = rfqIds.newQuote(participant(sessionId), sessionId, dealerQuoteId, rfq.rfqId());
            if (quoteId < 0) {
                rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_REJECTED,
                        "QuoteID " + dealerQuoteId + " has already been used");
                return null;
            }
            long bidPx = a.bidPxSet ? a.bidPx : 0L;
            long askPx = a.offerPxSet ? a.offerPx : 0L;
            long bidSize = a.bidSizeSet ? a.bidSize : 0L;
            long askSize = a.offerSizeSet ? a.offerSize : 0L;
            long qty = a.orderQtySet ? a.orderQty : 0L;
            int quoteType = a.quoteTypeSet ? a.quoteType : 0xFF;

            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(2)
                    .sessionId(dealerId).participantId(rfqIds.participantId(participant(sessionId)))
                    .rfqId(rfq.rfqId())
                    .quoteId(quoteId)
                    .bidPrice(bidPx)
                    .askPrice(askPx)
                    .bidQuantity(bidSize)
                    .askQuantity(askSize)
                    .quantity(qty > 0 ? qty : Math.max(bidSize, askSize))
                    .quoteType(quoteType)
                    .expireTimeMs(validUntil)
                    .accountId(accountIdOf(a.account()));
            return cmd;
        } catch (final Exception e) {
            LOG.error("Failed to translate Quote", e);
            rejectCallback.rejectOrder(0, "Internal error");
            return null;
        }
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
        try {
            quoteCancelAcceptor.reset();
            quoteCancelParser.onMessage(buffer, offset, length);
            QuoteCancelAcceptor a = quoteCancelAcceptor;
            String quoteReqId = a.quoteReqIdSet ? a.quoteReqId() : "";
            String dealerQuoteId = a.quoteId();

            if (!quoteReqId.isEmpty() && (rfqIds.requesterRfq(sessionId, quoteReqId) != null
                    || rfqIds.requesterList(sessionId, quoteReqId) != null)) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, quoteReqId,
                        "A requester ends its RFQ with QuoteResponse QuoteRespType 6 (Pass)");
                return null;
            }
            if (!rfqRole(sessionId).mayQuote()) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, quoteReqId,
                        "Session may not withdraw quotes (its RFQ role is REQUESTER)");
                return null;
            }

            long rfqId;
            long quoteId;
            if (a.quoteCancelType == QUOTE_CANCEL_ALL) {
                RfqIds.Rfq rfq = quoteReqId.isEmpty() ? null : rfqIds.dealerRfq(quoteReqId);
                // T-0355: a list's id withdraws the dealer's quotes on every line of the list.
                RfqIds.RfqList list = quoteReqId.isEmpty() || rfq != null ? null : rfqIds.dealerList(quoteReqId);
                if (!quoteReqId.isEmpty() && rfq == null && list == null) {
                    rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_NOT_FOUND,
                            "Unknown QuoteReqID: " + quoteReqId);
                    return null;
                }
                rfqId = rfq != null ? rfq.rfqId() : list != null ? list.listId() : 0L;
                quoteId = 0L;
            } else {
                RfqIds.Quote quote = rfqIds.dealerQuote(participant(sessionId), dealerQuoteId);
                if (quote == null) {
                    rejectCallback.rejectQuote(quoteReqId, dealerQuoteId, QUOTE_STATUS_NOT_FOUND,
                            "No live quote " + dealerQuoteId + " of this dealer");
                    return null;
                }
                rfqId = quote.rfqId();
                quoteId = quote.quoteId();
            }

            if (preTradeValidator.rateLimitStep("Z", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(3)
                    .sessionId(dealerId).participantId(rfqIds.participantId(participant(sessionId)))
                    .rfqId(rfqId)
                    .quoteId(quoteId);
            return cmd;
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteCancel", e);
            rejectCallback.rejectCancel("Internal error");
            return null;
        }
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
        try {
            quoteResponseAcceptor.reset();
            quoteResponseParser.onMessage(buffer, offset, length);
            QuoteResponseAcceptor a = quoteResponseAcceptor;
            String quoteReqId = a.quoteReqId();
            String quoteRespId = a.quoteRespId();

            if (!rfqRole(sessionId).mayRequest()) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_NOT_AUTHORIZED, quoteRespId,
                        "Session may not respond to quotes (its RFQ role is DEALER)");
                return null;
            }
            String namedQuoteId = a.quoteIdSet ? a.quoteId() : "";
            RfqIds.Rfq rfq;
            boolean lineNamed = false; // T-0355: a line named by its own id, which only a pass may do
            RfqIds.RfqList list = quoteReqId.isEmpty() ? null : rfqIds.requesterList(sessionId, quoteReqId);
            if (list != null) {
                // T-0355: a list's QuoteReqID names several RFQs: the QuoteID names the line's.
                rfq = namedQuoteId.isEmpty() ? null : requesterRfqOfQuote(sessionId, namedQuoteId);
                if (rfq == null) {
                    rfq = rfqLists().lineNamed(list, namedQuoteId);
                    lineNamed = rfq != null;
                }
                if (namedQuoteId.isEmpty()) {
                    rejectCallback.rejectBusiness(BUSINESS_REJECT_FIELD_MISSING, quoteRespId,
                            "QuoteID (117) is required for a list");
                    return null;
                }
                if (rfq == null || rfq.listId() != list.listId()) {
                    rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                            "Unknown QuoteID: " + namedQuoteId);
                    return null;
                }
            } else if (!quoteReqId.isEmpty()) {
                rfq = rfqIds.requesterRfq(sessionId, quoteReqId);
                if (rfq == null) {
                    rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                            "Unknown QuoteReqID: " + quoteReqId);
                    return null;
                }
            } else if (!namedQuoteId.isEmpty()) {
                rfq = requesterRfqOfQuote(sessionId, namedQuoteId);
                if (rfq == null) {
                    // A quote on another session's RFQ is answered as unknown: it names nothing to this one.
                    rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                            "Unknown QuoteID: " + namedQuoteId);
                    return null;
                }
            } else {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_FIELD_MISSING, quoteRespId,
                        "QuoteID (117) is required: it names the quote responded to");
                return null;
            }
            // T-0288: as on a Quote; a QuoteResponse becomes an order, so it is refused as one.
            if (a.inexact != null) {
                rejectWithCause(rejectCallback, 0,
                        a.inexactTooLarge ? RejectCause.EXCEEDS_LIMIT : RejectCause.VALIDATION_FAILED, a.inexact);
                return null;
            }
            String priceRefusal = rfqPriceRefusal(rfq.instrumentId(), a.bidPx, a.offerPx);
            if (priceRefusal != null) {
                rejectWithCause(rejectCallback, 0, ValidationCauses.infer(priceRefusal), priceRefusal);
                return null;
            }

            // T-0302 (Feature 011 Rule TE-9): a requester hits/lifts (1), counters (2) or passes (6).
            // Any other QuoteRespType, or none, is refused: it is never taken as a hit.
            if (!a.quoteRespTypeSet) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId, "QuoteRespType (694) is required");
                return null;
            }
            int quoteRespType = a.quoteRespType;
            if (quoteRespType != QUOTE_RESP_HIT_LIFT && quoteRespType != QUOTE_RESP_COUNTER
                    && quoteRespType != QUOTE_RESP_PASS) {
                rejectCallback.rejectBusiness(BUSINESS_REJECT_OTHER, quoteRespId,
                        "QuoteRespType " + quoteRespType + " is not supported from a requester (1, 2 or 6)");
                return null;
            }
            if (lineNamed && quoteRespType != QUOTE_RESP_PASS) {
                // A line's id names no quote to hit or counter: only a pass ends a line by it.
                rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                        "Unknown QuoteID: " + namedQuoteId);
                return null;
            }
            // T-0308 (Rule RK-2): a requester killed or suspended may not accept (the engine checks its account).
            String blocked = quoteRespType == QUOTE_RESP_HIT_LIFT
                    ? preTradeValidator.validateRfqParty(sessionId, firmId, 0) : null;
            if (blocked != null) {
                rejectWithCause(rejectCallback, 0, ValidationCauses.infer(blocked), blocked);
                return null;
            }
            long quoteId = 0L;
            if (!namedQuoteId.isEmpty() && !lineNamed) {
                RfqIds.Quote quote = rfqIds.requesterQuote(rfq.rfqId(), namedQuoteId);
                if (quote == null) {
                    // api-contracts "RFQ over FIX 4.4", Refusals: an id the venue does not know is 380=1.
                    rejectCallback.rejectBusiness(BUSINESS_REJECT_UNKNOWN_ID, quoteRespId,
                            "Unknown QuoteID: " + namedQuoteId);
                    return null;
                }
                quoteId = quote.quoteId();
            }

            if (preTradeValidator.rateLimitStep("AJ", rateLimitCtx) != null) {
                return null; // throttled (Feature 027): its reply is the session layer's
            }
            // Claimed last, so that a refused response does not use up its id.
            if (!quoteRespId.isEmpty()) {
                if (orderContextStore.isClOrdIdUsed(quoteRespId)
                        || !rfqIds.claimQuoteRespId(sessionId, participant(sessionId), quoteRespId, rfq.rfqId())) {
                    rejectWithCause(rejectCallback, 0, RejectCause.DUPLICATE_CLORDID,
                            "QuoteRespID " + quoteRespId + " has already been used");
                    return null;
                }
            }

            // The engine's codes: 0 hit/lift, 1 counter, 6 pass.
            int engineSide = switch (quoteRespType) {
                case QUOTE_RESP_HIT_LIFT -> 0;
                case QUOTE_RESP_COUNTER -> 1;
                default -> QUOTE_RESP_PASS;
            };
            // T-0303: the fill or the refusal that answers a hit echoes its own QuoteRespID.
            long responseRef = quoteRespType == QUOTE_RESP_HIT_LIFT && !quoteRespId.isEmpty()
                    ? rfqIds.registerResponse(quoteRespId) : 0L;

            long bidPx = a.bidPxSet ? a.bidPx : 0L;
            long askPx = a.offerPxSet ? a.offerPx : 0L;
            long qty = a.orderQtySet ? a.orderQty : 0L;

            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(4)
                    .sessionId(sessionId).participantId(rfqIds.participantId(participant(sessionId)))
                    .rfqId(rfq.rfqId())
                    .instrumentId(rfq.instrumentId())
                    .quoteId(quoteId)
                    .side(engineSide)
                    .bidPrice(bidPx)
                    .askPrice(askPx)
                    .quantity(qty)
                    .requestRef(responseRef);
            return cmd;
        } catch (final Exception e) {
            LOG.error("Failed to translate QuoteResponse", e);
            rejectCallback.rejectOrder(0, "Internal error");
            return null;
        }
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
        if (refusal.startsWith("Firm suspended") || refusal.startsWith("Kill switch")) {
            return QRR_NOT_AUTHORIZED;
        }
        return QRR_EXCHANGE_CLOSED;
    }

    /// T-0288: why an RFQ price is refused ([PreTradeValidator#validateRfqPrice]), or `null`.
    private @Nullable String rfqPriceRefusal(final int instrumentId, final long bidPx, final long offerPx) {
        String bid = preTradeValidator.validateRfqPrice(instrumentId, true, bidPx);
        return bid != null ? bid : preTradeValidator.validateRfqPrice(instrumentId, false, offerPx);
    }

    // ==================================================================
    // Private helpers (mirror of FIXTranslator's static helpers)
    // ==================================================================

    private void rejectWithCause(
            final RejectionCallback rejectCallback,
            final long orderId,
            final RejectCause cause,
            final String reason) {
        rejectCallback.rejectOrderWithReason(orderId,
                rejectCodeMapper.ordRejReason(cause), reason);
    }

    // ==================================================================
    // F-040 dialect decode
    // ==================================================================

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

    /// The sink the dialect plugin hands its decoded view to; keeps it for the translate method.
    private static final class DecodedRequest implements OeRequestSink {
        private @Nullable OeNewOrderView newOrder;
        private @Nullable OeCancelView cancel;
        private @Nullable OeCancelReplaceView cancelReplace;
        private @Nullable OeMassCancelView massCancel;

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
            massCancel = view;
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

        OeMassCancelView massCancel() {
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
    /// buffer directly and does not need it handed back).
    public interface RejectionCallback {
        /// Sends a rejection for an order message.
        /// @param orderId server-assigned order id
        /// @param reason rejection reason text
        void rejectOrder(long orderId, String reason);

        /// Sends a rejection with an explicit `OrdRejReason` code.
        /// Default routes through [#rejectOrder].
        /// @param orderId server-assigned order id
        /// @param ordRejReason FIX 4.4 OrdRejReason (tag 103)
        /// @param reason rejection reason text
        default void rejectOrderWithReason(final long orderId,
                                            final int ordRejReason, final String reason) {
            rejectOrder(orderId, reason);
        }

        /// Sends a rejection for a cancel or cancel/replace message whose cause carries no
        /// specific reason code and whose order is not known (also used by the mass-cancel
        /// and RFQ paths).
        /// @param reason rejection reason text
        void rejectCancel(String reason);

        /// T-0214 — Sends a rejection for an `OrderCancelRequest` or
        /// `OrderCancelReplaceRequest`, with the reason code and, when it was resolved, the
        /// order the request targeted (so the reject can carry its id and status). The request
        /// type is known to the session handler from the message being processed.
        ///
        /// The default drops the code and the order and calls [#rejectCancel(String)].
        ///
        /// @param cxlRejReason canonical cancel reject reason ([OeCodes] `CXL_REJ_*`)
        /// @param order the targeted order's context, or `null` if it was not resolved
        /// @param reason rejection reason text
        default void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                                  final String reason) {
            rejectCancel(reason);
        }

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

        /// T-0301 — Sends a `BusinessMessageReject (35=j)` for the message being handled, with the
        /// given `BusinessRejectReason (380)` and `BusinessRejectRefID (379)`. The default calls
        /// [#rejectOrder].
        ///
        /// @param businessRejectReason the FIX reason (1 Unknown ID, 6 Not Authorized, ...)
        /// @param refId the id in the refused message (its QuoteReqID, QuoteID or QuoteRespID)
        /// @param reason rejection reason text
        default void rejectBusiness(final int businessRejectReason, final String refId, final String reason) {
            rejectOrder(0, reason);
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

        /// Fired when an inbound 35=D carries `ExecInst='S' (Suspend)`
        /// and passes pre-trade validation.
        /// @param ctx the freshly-stored, suspended order context
        default void onOrderSuspended(final MutableOrderContext ctx) { }

        /// Fired when a cancel targets a suspended order.
        /// @param ctx the suspended order context being cancelled
        default void onSuspendedCancel(final MutableOrderContext ctx) { }
    }
}
