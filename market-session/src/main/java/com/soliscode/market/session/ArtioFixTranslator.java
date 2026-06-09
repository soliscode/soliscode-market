package com.soliscode.market.session;

import java.util.EnumSet;
import java.util.HashMap;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqCommand;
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
import com.soliscode.market.session.ArtioFixDecoders.CancelAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.CancelReplaceAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.MassCancelAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.NewOrderAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteCancelAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteRequestAcceptor;
import com.soliscode.market.session.ArtioFixDecoders.QuoteResponseAcceptor;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.OtfParser;

/// Artio sibling of the QFJ {@code FIXTranslator} — decodes inbound FIX 4.4 bytes into
/// domain [MatchingCommand] / [RfqCommand] values without depending on
/// QuickFIX/J. Package-private new-class sibling per
/// `docs/tech-design/artio-migration/session-coexistence-shim.md` §3.1;
/// no production bean wiring during T-0128 (the QFJ {@code FIXTranslator}
/// remains live until T-0129's acceptor flip).
///
/// **Inbound shape.** Each `translate*` method takes a
/// `(DirectBuffer, offset, length)` triplet — the body bytes Artio's
/// `SessionHandler.onMessage` callback will deliver in T-0129. Internally
/// each method runs a per-method `OtfMessageAcceptor` over an Artio `OtfParser`
/// to snapshot the tags it needs, then synthesises the domain command
/// identically to the QFJ {@code FIXTranslator}. Validation logic + factory invocation
/// + `OrderContextStore` interactions are byte-for-byte equivalent to
/// the QFJ-based sibling.
///
/// **Rejection callbacks.** The QFJ {@code FIXTranslator.RejectionCallback}
/// hands `QuickFIX/J Message originalMessage` to the callback so the
/// session layer can build a FIX `Reject` from the original bytes.
/// Artio's equivalent doesn't need the original Message — the future
/// `ArtioSessionHandler` will hold the inbound buffer directly. The
/// nested [RejectionCallback] interface below preserves the same
/// callback shape minus the QFJ-specific parameter.
///
/// Thread safety: session thread (T1) only — one instance per session.
public final class ArtioFixTranslator {

    private static final Logger log = LoggerFactory.getLogger(ArtioFixTranslator.class);

    // FIX TimeInForce wire values
    private static final int FIX_TIF_DAY = 0;
    private static final int FIX_TIF_GTC = 1;
    private static final int FIX_TIF_OPG = 2;
    private static final int FIX_TIF_IOC = 3;
    private static final int FIX_TIF_FOK = 4;
    private static final int FIX_TIF_CLO = 5;
    private static final int FIX_TIF_GTD = 6;

    // FIX OrdType wire values
    private static final int FIX_ORDTYPE_MARKET    = 1;
    private static final int FIX_ORDTYPE_LIMIT     = 2;
    private static final int FIX_ORDTYPE_STOP      = 3;
    private static final int FIX_ORDTYPE_STOPLIMIT = 4;
    private static final int FIX_ORDTYPE_MOO_LEGACY = 'M';
    private static final int FIX_ORDTYPE_MOC_LEGACY = 'C';

    // FIX Side wire values
    private static final int FIX_SIDE_BUY  = 1;
    private static final int FIX_SIDE_SELL = 2;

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
    private final HashMap<String, Long> quoteReqIdToRfqId = new HashMap<>();
    private final HashMap<Long, String> rfqIdToQuoteReqId = new HashMap<>();
    private long rfqIdCounter;

    // Reusable per-translate-method snapshots + parser. Each method
    // resets its snapshot, runs the parser once, then reads the tags.
    private final NewOrderAcceptor newOrderAcceptor = new NewOrderAcceptor();
    private final CancelAcceptor cancelAcceptor = new CancelAcceptor();
    private final CancelReplaceAcceptor cancelReplaceAcceptor = new CancelReplaceAcceptor();
    private final MassCancelAcceptor massCancelAcceptor = new MassCancelAcceptor();
    private final QuoteRequestAcceptor quoteRequestAcceptor = new QuoteRequestAcceptor();
    private final QuoteAcceptor quoteAcceptor = new QuoteAcceptor();
    private final QuoteCancelAcceptor quoteCancelAcceptor = new QuoteCancelAcceptor();
    private final QuoteResponseAcceptor quoteResponseAcceptor = new QuoteResponseAcceptor();

    private final OtfParser newOrderParser = new OtfParser(newOrderAcceptor, new LongDictionary());
    private final OtfParser cancelParser = new OtfParser(cancelAcceptor, new LongDictionary());
    private final OtfParser cancelReplaceParser =
            new OtfParser(cancelReplaceAcceptor, new LongDictionary());
    private final OtfParser massCancelParser = new OtfParser(massCancelAcceptor, new LongDictionary());
    private final OtfParser quoteRequestParser =
            new OtfParser(quoteRequestAcceptor, new LongDictionary());
    private final OtfParser quoteParser = new OtfParser(quoteAcceptor, new LongDictionary());
    private final OtfParser quoteCancelParser = new OtfParser(quoteCancelAcceptor, new LongDictionary());
    private final OtfParser quoteResponseParser =
            new OtfParser(quoteResponseAcceptor, new LongDictionary());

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
    public ArtioFixTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg,
            final FeatureSetHolder featureSetArg,
            final ExecInstCancelReplacePolicy execInstCancelReplacePolicyArg,
            final RejectCodeMapper rejectCodeMapperArg) {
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
                execInstCancelReplacePolicyArg, rejectCodeMapperArg);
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
            newOrderAcceptor.reset();
            newOrderParser.onMessage(buffer, offset, length);
            NewOrderAcceptor a = newOrderAcceptor;

            if (!a.symbolSet) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.VALIDATION_FAILED, "Symbol required");
                return null;
            }
            String symbol = a.symbol();
            int instrumentId = instrumentService.resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.UNKNOWN_SYMBOL, "Unknown symbol: " + symbol);
                return null;
            }

            if (a.handlInstSet && a.handlInst != 1) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.INVALID_HANDL_INST,
                        "HandlInst must be 1 (automated private)");
                return null;
            }

            int fixSide = a.side;
            int fixOrdType = a.ordType;
            int fixTif = a.tifSet ? a.tif : FIX_TIF_DAY;

            if (!isCoherentAuctionOrdTypeAndTif(fixOrdType, fixTif)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.INCOHERENT_TIF_ORDTYPE,
                        "Incoherent OrdType/TIF combination");
                return null;
            }

            int auctionInternalOrderType = mapAuctionOrdTypeAndTifToInternal(fixOrdType, fixTif);

            OrderTypeFeature otFeature = auctionInternalOrderType >= 0
                    ? mapInternalOrderTypeToFeature(auctionInternalOrderType)
                    : mapOrdTypeToFeature(fixOrdType);
            if (otFeature == null || !featureSet.supports(otFeature)) {
                String text = otFeature != null
                        ? FeatureRejectText.forValue(otFeature)
                        : "Unsupported OrdType value";
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.UNSUPPORTED_ORDER_TYPE, text);
                return null;
            }

            if (auctionInternalOrderType >= 0) {
                boolean priceSet = a.priceSet;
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

            TifFeature tifFeature = mapTifToFeature(fixTif);
            if (tifFeature != null && !featureSet.supports(tifFeature)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.UNSUPPORTED_TIME_IN_FORCE,
                        FeatureRejectText.forValue(tifFeature));
                return null;
            }
            SideFeature sideFeature = mapSideToFeature(fixSide);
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

            long price = a.priceSet ? a.price : 0L;
            long stopPrice = a.stopPxSet ? a.stopPx : 0L;
            long qty = a.orderQty;
            long displayQty = a.maxFloorSet ? a.maxFloor : 0L;
            long minQty = a.minQtySet ? a.minQty : 0L;

            String clOrdId = a.clOrdId();
            String account = a.accountSet ? a.account() : null;
            int accountId = account != null ? membershipService.resolveAccountId(account) : 0;
            int domainSide = domainSide(fixSide);

            long gtdExpireAt = 0L;
            String expireDate = null;
            if (fixTif == FIX_TIF_GTD && a.expireDateSet) {
                gtdExpireAt = System.currentTimeMillis() + 86_400_000L;
                expireDate = a.expireDate();
            }

            byte pegType = PegType.NONE.wireValue();
            int pegOffset = 0;
            long pegLimitPrice = 0L;
            if (a.pegPriceTypeSet) {
                int rawPegType = a.pegPriceType;
                PegTypeFeature pegFeature = mapPegPriceTypeToFeature(rawPegType);
                if (pegFeature != null && !featureSet.supports(pegFeature)) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.UNSUPPORTED_PEG_TYPE,
                            FeatureRejectText.forValue(pegFeature));
                    return null;
                }
                pegType = mapPegPriceType(rawPegType, domainSide);
            }
            if (a.pegOffsetSet) {
                pegOffset = a.pegOffset;
            }
            if (a.pegPriceLimitSet) {
                pegLimitPrice = a.pegPriceLimit;
            }

            int execInstMask = ExecInstFlags.NONE;
            if (a.execInstSet) {
                String raw = a.execInst();
                Integer parsed = ExecInstFlags.parse(raw);
                if (parsed == null) {
                    rejectWithCause(rejectCallback, orderId,
                            RejectCause.UNSUPPORTED_EXEC_INST,
                            "Unsupported ExecInst flag: " + raw);
                    return null;
                }
                execInstMask = parsed;
                for (ExecInstFeature flag : ExecInstFeature.values()) {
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
                    : deriveOrderType(fixOrdType, fixTif);
            OrderContext immutable = new OrderContext(
                    orderId, clOrdId, instrumentId, sessionId,
                    domainSide, internalOrderType,
                    fixTif, price, qty, displayQty, minQty,
                    accountId, firmId, gtdExpireAt,
                    System.nanoTime(), expireDate, stopPrice,
                    pegType, pegOffset, pegLimitPrice,
                    execInstMask);
            MutableOrderContext ctx = new MutableOrderContext(
                    immutable, symbol, account, senderCompId);

            if (orderContextStore.isClOrdIdUsed(clOrdId)) {
                rejectWithCause(rejectCallback, orderId,
                        RejectCause.DUPLICATE_CLORDID, "Duplicate ClOrdID: " + clOrdId);
                return null;
            }

            long transactTimeMs = System.currentTimeMillis();
            String rejection = preTradeValidator.validate(
                    immutable, instrumentId, rateLimitCtx, "D",
                    firmId, senderCompId, restingOrderCount, transactTimeMs);
            if (rejection != null) {
                rejectWithCause(rejectCallback, orderId,
                        inferValidationCause(rejection), rejection);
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

        } catch (Exception e) {
            log.error("Failed to translate NewOrderSingle orderId={}", orderId, e);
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
        try {
            cancelAcceptor.reset();
            cancelParser.onMessage(buffer, offset, length);
            CancelAcceptor a = cancelAcceptor;

            String origClOrdId = a.origClOrdId();
            long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId);
            if (orderId < 0) {
                rejectCallback.rejectCancel("Unknown OrigClOrdID: " + origClOrdId);
                return null;
            }

            MutableOrderContext ctx = orderContextStore.get(orderId);
            if (ctx == null || ctx.leavesQty() == 0) {
                rejectCallback.rejectCancel("Order already terminal");
                return null;
            }
            if (ctx.isPendingReplace()) {
                rejectCallback.rejectCancel("Order is pending replace");
                return null;
            }

            String symbol = a.symbol();
            if (!symbol.equals(ctx.symbol())) {
                rejectCallback.rejectCancel("Symbol mismatch");
                return null;
            }

            if (ctx.isSuspended()) {
                String cancelClOrdId = a.clOrdId();
                orderContextStore.updateClOrdId(orderId, cancelClOrdId);
                rejectCallback.onSuspendedCancel(ctx);
                return null;
            }

            int instrumentId = instrumentService.resolveInstrumentId(symbol);

            String cancelClOrdId = a.clOrdId();
            orderContextStore.updateClOrdId(orderId, cancelClOrdId);

            return commandFactory.cancel(sessionId, instrumentId, orderId);

        } catch (Exception e) {
            log.error("Failed to translate OrderCancelRequest", e);
            rejectCallback.rejectCancel("Internal error");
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
            cancelReplaceAcceptor.reset();
            cancelReplaceParser.onMessage(buffer, offset, length);
            CancelReplaceAcceptor a = cancelReplaceAcceptor;

            String origClOrdId = a.origClOrdId();
            long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId);
            if (orderId < 0) {
                rejectCallback.rejectCancel("Unknown OrigClOrdID: " + origClOrdId);
                return null;
            }

            MutableOrderContext origCtx = orderContextStore.get(orderId);
            if (origCtx == null || origCtx.leavesQty() == 0) {
                rejectCallback.rejectCancel("Order already terminal");
                return null;
            }
            if (origCtx.isSuspended()) {
                rejectCallback.rejectCancel("Cannot replace suspended order");
                return null;
            }
            if (origCtx.isPendingReplace()) {
                rejectCallback.rejectCancel("Order is pending replace");
                return null;
            }

            String symbol = a.symbol();
            if (!symbol.equals(origCtx.symbol())) {
                rejectCallback.rejectCancel("Symbol mismatch");
                return null;
            }

            int instrumentId = instrumentService.resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                rejectCallback.rejectCancel("Unknown symbol: " + symbol);
                return null;
            }

            int fixSide = a.side;
            int fixOrdType = a.ordTypeSet
                    ? a.ordType
                    : origCtx.orderType() == 1 ? FIX_ORDTYPE_MARKET : FIX_ORDTYPE_LIMIT;
            int fixTif = a.tifSet ? a.tif : origCtx.timeInForce();

            long price = a.priceSet ? a.price : 0L;
            long qty = a.orderQty;
            long displayQty = a.maxFloorSet ? a.maxFloor : 0L;
            long minQty = a.minQtySet ? a.minQty : 0L;
            long stopPrice = a.stopPxSet ? a.stopPx : 0L;

            String clOrdId = a.clOrdId();
            String account = a.accountSet ? a.account() : origCtx.account();
            int accountId = account != null ? membershipService.resolveAccountId(account) : 0;
            int domainSide = domainSide(fixSide);

            if (domainSide != origCtx.side()) {
                rejectCallback.rejectCancel("Side cannot be changed on cancel/replace");
                return null;
            }

            int origExecInst = origCtx.execInst();
            if ((origExecInst & ExecInstFlags.DNI) != 0 && qty > origCtx.quantity()) {
                rejectCallback.rejectCancel("DNI: quantity may not increase on cancel/replace");
                return null;
            }
            if ((origExecInst & ExecInstFlags.DNR) != 0 && qty < origCtx.quantity()) {
                rejectCallback.rejectCancel("DNR: quantity may not reduce on cancel/replace");
                return null;
            }

            if (orderContextStore.isClOrdIdUsed(clOrdId)) {
                rejectCallback.rejectCancel("Duplicate ClOrdID: " + clOrdId);
                return null;
            }

            byte pegType = PegType.NONE.wireValue();
            int pegOffset = 0;
            long pegLimitPrice = 0L;
            if (a.pegPriceTypeSet) {
                pegType = mapPegPriceType(a.pegPriceType, domainSide);
            }
            if (a.pegOffsetSet) {
                pegOffset = a.pegOffset;
            }
            if (a.pegPriceLimitSet) {
                pegLimitPrice = a.pegPriceLimit;
            }
            if (a.pegPriceTypeSet || a.pegOffsetSet || a.pegPriceLimitSet) {
                origCtx.updatePegParams(pegType, pegOffset, pegLimitPrice);
            }

            int replacementExecInst = origExecInst;
            if (a.execInstSet) {
                String raw = a.execInst();
                Integer parsed = ExecInstFlags.parse(raw);
                if (parsed == null) {
                    rejectCallback.rejectCancel("Unsupported ExecInst flag: " + raw);
                    return null;
                }
                switch (execInstCancelReplacePolicy) {
                    case REJECT_ON_CHANGE -> {
                        if (parsed.intValue() != origExecInst) {
                            rejectCallback.rejectCancel(
                                    "ExecInst may not be changed on cancel/replace");
                            return null;
                        }
                    }
                    case ALLOW_CHANGE -> {
                        for (ExecInstFeature flag : ExecInstFeature.values()) {
                            if (ExecInstFlags.has(parsed, flag) && !featureSet.supports(flag)) {
                                rejectCallback.rejectCancel(FeatureRejectText.forValue(flag));
                                return null;
                            }
                        }
                        replacementExecInst = parsed;
                        origCtx.updateExecInst(parsed);
                    }
                    case PRESERVE_ORIGINAL -> {
                        // silently drop inbound
                    }
                    default -> { }
                }
            }

            String expireDate = a.expireDateSet ? a.expireDate() : origCtx.expireDate();
            OrderContext replacementCtx = new OrderContext(
                    orderId, clOrdId, instrumentId, sessionId,
                    domainSide, deriveOrderType(fixOrdType, fixTif),
                    fixTif, price, qty, displayQty, minQty,
                    accountId, firmId, origCtx.gtdExpireAt(),
                    System.nanoTime(), expireDate, stopPrice,
                    pegType, pegOffset, pegLimitPrice,
                    replacementExecInst);

            long transactTimeMs = System.currentTimeMillis();
            String rejection = preTradeValidator.validate(
                    replacementCtx, instrumentId, rateLimitCtx, "G",
                    firmId, senderCompId, restingOrderCount, transactTimeMs);
            if (rejection != null) {
                rejectCallback.rejectCancel(rejection);
                return null;
            }

            origCtx.setPendingReplace(true);
            orderContextStore.updateClOrdId(orderId, clOrdId);

            return commandFactory.cancelReplace(
                    sessionId, instrumentId, orderId,
                    domainSide, deriveOrderType(fixOrdType, fixTif),
                    accountId, firmId, price, stopPrice, qty, displayQty, minQty,
                    fixTif, replacementCtx.receiptTimestampNs(), clOrdId,
                    pegType, pegOffset, pegLimitPrice,
                    replacementExecInst);

        } catch (Exception e) {
            log.error("Failed to translate OrderCancelReplaceRequest", e);
            rejectCallback.rejectCancel("Internal error");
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
            massCancelAcceptor.reset();
            massCancelParser.onMessage(buffer, offset, length);
            MassCancelAcceptor a = massCancelAcceptor;

            String clOrdId = a.clOrdId();
            char massCancelRequestType = a.massCancelRequestType;

            if (massCancelRequestType == '1') {
                if (!a.symbolSet) {
                    rejectCallback.rejectCancel(
                            "MassCancelRequestType=1 (CancelOrdersForASecurity) "
                                    + "requires Symbol (tag 55)");
                    return null;
                }
                String symbol = a.symbol();
                int instrumentId = instrumentService.resolveInstrumentId(symbol);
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

        } catch (Exception e) {
            log.error("Failed to translate OrderMassCancelRequest", e);
            rejectCallback.rejectCancel("Internal error");
            return null;
        }
    }

    // ==================================================================
    // RFQ — 35=R / 35=S / 35=Z / 35=AJ
    // ==================================================================

    /// Translates a `QuoteRequest` (35=R).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param firmId firm identifier
    /// @param senderCompId FIX SenderCompID
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteRequest(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final int firmId, final String senderCompId,
            final RejectionCallback rejectCallback) {
        try {
            quoteRequestAcceptor.reset();
            quoteRequestParser.onMessage(buffer, offset, length);
            QuoteRequestAcceptor a = quoteRequestAcceptor;

            String quoteReqId = a.quoteReqId();
            String symbol = a.symbol();
            int instrumentId = instrumentService.resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                rejectCallback.rejectOrder(0, "Unknown symbol: " + symbol);
                return null;
            }

            String rfqRejection = preTradeValidator.validateRfqQuoteRequest(
                    instrumentId, sessionId, firmId, senderCompId);
            if (rfqRejection != null) {
                rejectCallback.rejectOrder(0, rfqRejection);
                return null;
            }

            int fixSide = a.sideSet ? a.side : 0;
            int domainSide = fixSide == FIX_SIDE_BUY ? 0 : fixSide == FIX_SIDE_SELL ? 1 : 2;
            long qty = a.orderQtySet ? a.orderQty : 0L;

            long rfqId = ++rfqIdCounter;
            quoteReqIdToRfqId.put(quoteReqId, rfqId);
            rfqIdToQuoteReqId.put(rfqId, quoteReqId);

            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(1)
                    .sessionId(sessionId)
                    .rfqId(rfqId)
                    .instrumentId(instrumentId)
                    .side(domainSide)
                    .quantity(qty);
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate QuoteRequest", e);
            rejectCallback.rejectOrder(0, "Internal error");
            return null;
        }
    }

    /// Translates a `Quote` (35=S).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuote(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final RejectionCallback rejectCallback) {
        try {
            quoteAcceptor.reset();
            quoteParser.onMessage(buffer, offset, length);
            QuoteAcceptor a = quoteAcceptor;

            String quoteReqId = a.quoteReqId();
            Long rfqId = resolveRfqId(quoteReqId);
            if (rfqId == null) {
                rejectCallback.rejectOrder(0, "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }

            long quoteId = a.quoteIdSet ? a.quoteId : 0L;
            long bidPx = a.bidPxSet ? a.bidPx : 0L;
            long askPx = a.offerPxSet ? a.offerPx : 0L;
            long bidSize = a.bidSizeSet ? a.bidSize : 0L;
            long askSize = a.offerSizeSet ? a.offerSize : 0L;
            long qty = a.orderQtySet ? a.orderQty : 0L;
            int quoteType = a.quoteTypeSet ? a.quoteType : 0xFF;

            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(2)
                    .sessionId(sessionId)
                    .rfqId(rfqId)
                    .quoteId(quoteId)
                    .bidPrice(bidPx)
                    .askPrice(askPx)
                    .bidQuantity(bidSize)
                    .askQuantity(askSize)
                    .quantity(qty > 0 ? qty : Math.max(bidSize, askSize))
                    .quoteType(quoteType);
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate Quote", e);
            rejectCallback.rejectOrder(0, "Internal error");
            return null;
        }
    }

    /// Translates a `QuoteCancel` (35=Z).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteCancel(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final RejectionCallback rejectCallback) {
        try {
            quoteCancelAcceptor.reset();
            quoteCancelParser.onMessage(buffer, offset, length);
            QuoteCancelAcceptor a = quoteCancelAcceptor;

            String quoteReqId = a.quoteReqIdSet ? a.quoteReqId() : null;
            Long rfqId = quoteReqId != null ? resolveRfqId(quoteReqId) : null;
            if (rfqId == null) {
                rejectCallback.rejectCancel("Unknown QuoteReqID");
                return null;
            }

            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(3)
                    .sessionId(sessionId)
                    .rfqId(rfqId);
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate QuoteCancel", e);
            rejectCallback.rejectCancel("Internal error");
            return null;
        }
    }

    /// Translates a `QuoteResponse` (35=AJ).
    ///
    /// @param buffer body buffer
    /// @param offset start offset
    /// @param length body length
    /// @param sessionId session identifier
    /// @param rejectCallback rejection callback
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteResponse(
            final DirectBuffer buffer, final int offset, final int length,
            final int sessionId, final RejectionCallback rejectCallback) {
        try {
            quoteResponseAcceptor.reset();
            quoteResponseParser.onMessage(buffer, offset, length);
            QuoteResponseAcceptor a = quoteResponseAcceptor;

            String quoteReqId = a.quoteReqId();
            Long rfqId = resolveRfqId(quoteReqId);
            if (rfqId == null) {
                rejectCallback.rejectOrder(0, "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }

            long quoteId = a.quoteIdSet ? a.quoteId : 0L;
            int quoteRespType = a.quoteRespTypeSet ? a.quoteRespType : 0;

            int engineSide = switch (quoteRespType) {
                case 1  -> 0;
                case 2  -> 1;
                default -> quoteRespType;
            };

            long bidPx = a.bidPxSet ? a.bidPx : 0L;
            long askPx = a.offerPxSet ? a.offerPx : 0L;
            long qty = a.orderQtySet ? a.orderQty : 0L;

            MutableRfqCommand cmd = new MutableRfqCommand();
            cmd.commandType(4)
                    .sessionId(sessionId)
                    .rfqId(rfqId)
                    .quoteId(quoteId)
                    .side(engineSide)
                    .bidPrice(bidPx)
                    .askPrice(askPx)
                    .quantity(qty);
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate QuoteResponse", e);
            rejectCallback.rejectOrder(0, "Internal error");
            return null;
        }
    }

    /// Removes the QuoteReqID to rfqId mapping on RFQ terminal state.
    ///
    /// @param quoteReqId the client-assigned QuoteReqID to clear
    public void clearRfqMapping(final String quoteReqId) {
        Long rfqId = quoteReqIdToRfqId.remove(quoteReqId);
        if (rfqId != null) {
            rfqIdToQuoteReqId.remove(rfqId);
        }
    }

    private @Nullable Long resolveRfqId(final String quoteReqId) {
        Long rfqId = quoteReqIdToRfqId.get(quoteReqId);
        if (rfqId != null) {
            return rfqId;
        }
        try {
            long parsed = Long.parseLong(quoteReqId);
            if (rfqIdToQuoteReqId.containsKey(parsed)) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // Not a numeric rfqId
        }
        return null;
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

    private static RejectCause inferValidationCause(final String text) {
        if (text.startsWith("Kill switch") || "Firm suspended".equals(text)) {
            return RejectCause.KILL_SWITCH_ACTIVE;
        }
        if (text.startsWith("Instrument does not allow")
                || text.startsWith("Instrument not available")
                || "Instrument halted".equals(text)
                || "Instrument suspended".equals(text)
                || "Market not open for trading".equals(text)
                || text.startsWith("Order type not permitted in current market phase")
                || text.startsWith("Auction TIF not valid in current trading phase")
                || "Peg orders not permitted in current market phase".equals(text)) {
            return RejectCause.WRONG_TRADING_PHASE;
        }
        if ("Auction freeze in effect".equals(text)) {
            return RejectCause.AUCTION_FREEZE;
        }
        if ("Unsupported TimeInForce".equals(text)) {
            return RejectCause.UNSUPPORTED_TIME_IN_FORCE;
        }
        if ("Unknown instrument".equals(text)) {
            return RejectCause.UNKNOWN_SYMBOL;
        }
        if (text.startsWith("Peg orders not enabled")
                || text.startsWith("Peg type not supported")) {
            return RejectCause.UNSUPPORTED_PEG_TYPE;
        }
        if (text.startsWith("Peg orders do not support")
                || text.startsWith("Peg not supported for this order type")
                || text.startsWith("MOO requires")
                || text.startsWith("MOC requires")
                || text.startsWith("LOO requires")
                || text.startsWith("LOC requires")
                || text.startsWith("MinQty not permitted")
                || text.startsWith("MaxFloor not permitted")) {
            return RejectCause.INCOHERENT_TIF_ORDTYPE;
        }
        if ("Price required for this order type".equals(text)) {
            return RejectCause.MISSING_REQUIRED_PRICE;
        }
        if (text.startsWith("PDI ")) {
            return RejectCause.UNSUPPORTED_EXEC_INST;
        }
        return RejectCause.VALIDATION_FAILED;
    }

    private static int domainSide(final int fixSide) {
        return fixSide == FIX_SIDE_BUY ? 0 : 1;
    }

    private static int deriveOrderType(final int fixOrdType, final int fixTif) {
        return switch (fixOrdType) {
            case FIX_ORDTYPE_MARKET    -> 1;
            case FIX_ORDTYPE_STOP      -> 4;
            case FIX_ORDTYPE_STOPLIMIT -> 5;
            default -> switch (fixTif) {
                case FIX_TIF_IOC -> 2;
                case FIX_TIF_FOK -> 3;
                default          -> 0;
            };
        };
    }

    private static byte mapPegPriceType(final int fixValue, final int domainSide) {
        return switch (fixValue) {
            case 5 -> domainSide == 0
                    ? PegType.BID_PEG.wireValue() : PegType.ASK_PEG.wireValue();
            case 2 -> PegType.MID_PEG.wireValue();
            case 4 -> PegType.MARKET_PEG.wireValue();
            case 3 -> PegType.LAST_PEG.wireValue();
            default -> PegType.NONE.wireValue();
        };
    }

    private static int mapAuctionOrdTypeAndTifToInternal(final int fixOrdType, final int fixTif) {
        boolean isOpg = fixTif == FIX_TIF_OPG;
        boolean isClo = fixTif == FIX_TIF_CLO;
        boolean isLegacyM = fixOrdType == FIX_ORDTYPE_MOO_LEGACY;
        boolean isLegacyC = fixOrdType == FIX_ORDTYPE_MOC_LEGACY;
        if (isOpg) {
            if (isLegacyM || fixOrdType == FIX_ORDTYPE_MARKET) {
                return OrderType.MOO.wireValue();
            }
            if (fixOrdType == FIX_ORDTYPE_LIMIT) {
                return OrderType.LOO.wireValue();
            }
        }
        if (isClo) {
            if (isLegacyC || fixOrdType == FIX_ORDTYPE_MARKET) {
                return OrderType.MOC.wireValue();
            }
            if (fixOrdType == FIX_ORDTYPE_LIMIT) {
                return OrderType.LOC.wireValue();
            }
        }
        return -1;
    }

    private static boolean isCoherentAuctionOrdTypeAndTif(final int fixOrdType, final int fixTif) {
        if (fixOrdType == FIX_ORDTYPE_MOO_LEGACY && fixTif != FIX_TIF_OPG) {
            return false;
        }
        if (fixOrdType == FIX_ORDTYPE_MOC_LEGACY && fixTif != FIX_TIF_CLO) {
            return false;
        }
        if (fixTif == FIX_TIF_OPG
                && fixOrdType != FIX_ORDTYPE_MOO_LEGACY
                && fixOrdType != FIX_ORDTYPE_MARKET
                && fixOrdType != FIX_ORDTYPE_LIMIT) {
            return false;
        }
        if (fixTif == FIX_TIF_CLO
                && fixOrdType != FIX_ORDTYPE_MOC_LEGACY
                && fixOrdType != FIX_ORDTYPE_MARKET
                && fixOrdType != FIX_ORDTYPE_LIMIT) {
            return false;
        }
        return true;
    }

    private static @Nullable OrderTypeFeature mapOrdTypeToFeature(final int fixOrdType) {
        return switch (fixOrdType) {
            case FIX_ORDTYPE_MARKET    -> OrderTypeFeature.MARKET;
            case FIX_ORDTYPE_LIMIT     -> OrderTypeFeature.LIMIT;
            case FIX_ORDTYPE_STOP      -> OrderTypeFeature.STOP;
            case FIX_ORDTYPE_STOPLIMIT -> OrderTypeFeature.STOP_LIMIT;
            case 'P'                    -> OrderTypeFeature.PEGGED;
            default -> null;
        };
    }

    private static @Nullable OrderTypeFeature mapInternalOrderTypeToFeature(final int internalOrderType) {
        if (internalOrderType == OrderType.MOO.wireValue()) {
            return OrderTypeFeature.MOO;
        }
        if (internalOrderType == OrderType.LOO.wireValue()) {
            return OrderTypeFeature.LOO;
        }
        if (internalOrderType == OrderType.MOC.wireValue()) {
            return OrderTypeFeature.MOC;
        }
        if (internalOrderType == OrderType.LOC.wireValue()) {
            return OrderTypeFeature.LOC;
        }
        return null;
    }

    private static @Nullable TifFeature mapTifToFeature(final int fixTif) {
        return switch (fixTif) {
            case FIX_TIF_DAY -> TifFeature.DAY;
            case FIX_TIF_GTC -> TifFeature.GTC;
            case FIX_TIF_OPG -> TifFeature.OPG;
            case FIX_TIF_IOC -> TifFeature.IOC;
            case FIX_TIF_FOK -> TifFeature.FOK;
            case FIX_TIF_CLO -> TifFeature.CLO;
            case FIX_TIF_GTD -> TifFeature.GTD;
            default -> null;
        };
    }

    private static @Nullable SideFeature mapSideToFeature(final int fixSide) {
        return switch (fixSide) {
            case FIX_SIDE_BUY  -> SideFeature.BUY;
            case FIX_SIDE_SELL -> SideFeature.SELL;
            case 5             -> SideFeature.SELL_SHORT;
            case 6             -> SideFeature.SELL_SHORT_EXEMPT;
            default -> null;
        };
    }

    private static @Nullable PegTypeFeature mapPegPriceTypeToFeature(final int rawPegType) {
        return switch (rawPegType) {
            case 2 -> PegTypeFeature.MIDPOINT;
            case 3 -> PegTypeFeature.LAST;
            case 4 -> PegTypeFeature.MARKET;
            case 5 -> PegTypeFeature.PRIMARY;
            default -> null;
        };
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

        /// Sends a rejection for a cancel or cancel/replace message.
        /// @param reason rejection reason text
        void rejectCancel(String reason);

        /// Fired when an inbound 35=D carries `ExecInst='S' (Suspend)`
        /// and passes pre-trade validation.
        /// @param ctx the freshly-stored, suspended order context
        default void onOrderSuspended(final MutableOrderContext ctx) { }

        /// Fired when a cancel targets a suspended order.
        /// @param ctx the suspended order context being cancelled
        default void onSuspendedCancel(final MutableOrderContext ctx) { }
    }
}
