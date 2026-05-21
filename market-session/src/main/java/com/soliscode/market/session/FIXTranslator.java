package com.soliscode.market.session;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.HashMap;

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

import quickfix.FieldException;
import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.field.Account;
import quickfix.field.ClOrdID;
import quickfix.field.ExecInst;
import quickfix.field.ExpireDate;
import quickfix.field.HandlInst;
import quickfix.field.MassCancelRequestType;
import quickfix.field.MaxFloor;
import quickfix.field.MinQty;
import quickfix.field.OrdType;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.StopPx;
import quickfix.field.Symbol;
import quickfix.field.TimeInForce;

/// Translates FIX `Message` objects into domain `MatchingCommand`s.
///
/// Validates required fields, maps FIX enums to domain wire values, assigns orderId, invokes
/// `PreTradeValidator`, and stores the resulting `MutableOrderContext`.
///
/// Thread safety: session thread (T1) only — one instance per session.
public final class FIXTranslator {

    private static final Logger log = LoggerFactory.getLogger(FIXTranslator.class);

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
    /// Legacy FIX `OrdType='M'` (Market-On-Open). ASCII codepoint 77.
    /// Coupled with `TimeInForce=2 (OPG)` it decodes to internal `OrderType.MOO`.
    private static final int FIX_ORDTYPE_MOO_LEGACY = 'M';
    /// Legacy FIX `OrdType='C'` (Market-On-Close). ASCII codepoint 67.
    /// Coupled with `TimeInForce=5 (CLO)` it decodes to internal `OrderType.MOC`.
    private static final int FIX_ORDTYPE_MOC_LEGACY = 'C';

    // FIX Side wire values
    private static final int FIX_SIDE_BUY  = 1;
    private static final int FIX_SIDE_SELL = 2;

    // Price scaling: fixed-point x 10,000
    private static final long PRICE_SCALE = 10_000L;

    private final InstrumentService instrumentService;
    private final MembershipService membershipService;
    @SuppressWarnings("UnusedVariable") // wired for future per-session FIX validation
    private final SessionRegistry sessionRegistry;
    private final OrderContextStore orderContextStore;
    private final PreTradeValidator preTradeValidator;
    private final MatchingCommandFactory commandFactory;
    private final MarketFeatureSet featureSet;
    private final ExecInstCancelReplacePolicy execInstCancelReplacePolicy;
    /// Configurable per-venue mapping from semantic `RejectCause` to
    /// FIX-wire `OrdRejReason`. Per ADR 021. Defaults to
    /// `FixSpecRejectCodeMapper`.
    private final RejectCodeMapper rejectCodeMapper;
    /// Maps client QuoteReqID (tag 131) to server-assigned rfqId.
    private final HashMap<String, Long> quoteReqIdToRfqId = new HashMap<>();
    /// Reverse: maps server-assigned rfqId to client QuoteReqID.
    private final HashMap<Long, String> rfqIdToQuoteReqId = new HashMap<>();
    /// Server-assigned monotonic RFQ ID counter.
    private long rfqIdCounter;

    /// Creates a translator wired to the given session-layer services.
    ///
    /// @param instrumentServiceArg registry for resolving FIX symbols to instrument IDs
    /// @param membershipServiceArg  membership service for resolving FIX Account tags
    ///                           to internal accountIds (Phase 3b.2 fold-in;
    ///                           replaces the Phase-1 FIX-tag interner)
    /// @param sessionRegistryArg    registry for session lookups
    /// @param orderContextStoreArg  store for order context tracking
    /// @param preTradeValidatorArg  validator for pre-trade risk checks
    /// @param commandFactoryArg     factory for constructing `MatchingCommand` instances
    /// @param featureSetArg         venue feature catalog (Feature 034); applied
    ///                           field-by-field to incoming `NewOrderSingle`
    ///                           messages for `OrdType`, `TimeInForce`, `Side`,
    ///                           `PegPriceType`, and `ExecInst` flags. Tests
    ///                           that don't care about catalog gating can pass
    ///                           a permissive [MarketFeatureSet] (e.g. one
    ///                           with all expected values enabled) or
    ///                           [MarketFeatureSet#empty] together with
    ///                           [#FIXTranslator(InstrumentService,
    ///                           MembershipService,
    ///                           SessionRegistry, OrderContextStore,
    ///                           PreTradeValidator, MatchingCommandFactory)]
    ///                           which auto-builds a permissive set
    public FIXTranslator(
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

    /// Full constructor that takes the venue's `ExecInst` cancel/replace
    /// policy (T-0043). Production wiring uses this constructor with the
    /// policy resolved from `market.session.exec-inst.cancel-replace-policy`.
    ///
    /// @param instrumentServiceArg the instrument service
    /// @param membershipServiceArg the membership service
    /// @param sessionRegistryArg the session registry
    /// @param orderContextStoreArg the order context store
    /// @param preTradeValidatorArg the pre-trade validator
    /// @param commandFactoryArg the command factory
    /// @param featureSetArg the venue feature catalog
    /// @param execInstCancelReplacePolicyArg how to react to ExecInst on 35=G
    public FIXTranslator(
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

    /// Full constructor (T-0054 / ADR 021) that takes a per-venue
    /// `RejectCodeMapper` for `OrdRejReason` resolution. Production
    /// wiring uses this constructor with the mapper resolved from
    /// `market.session.reject-codes.preset` (Phase 3) or the default
    /// `FixSpecRejectCodeMapper`.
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
    public FIXTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg,
            final MarketFeatureSet featureSetArg,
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

    /// Convenience constructor that defaults the feature set to a
    /// **permissive** instance (every implemented value enabled). Test
    /// callers that don't care about catalog gating avoid having to
    /// build the set explicitly. Production wiring uses the explicit
    /// constructor above with the resolved [MarketFeatureSet] bean.
    ///
    /// @param instrumentServiceArg the instrument service
    /// @param membershipServiceArg the membership service
    /// @param sessionRegistryArg the session registry
    /// @param orderContextStoreArg the order context store
    /// @param preTradeValidatorArg the pre-trade validator
    /// @param commandFactoryArg the command factory
    public FIXTranslator(
            final InstrumentService instrumentServiceArg,
            final MembershipService membershipServiceArg,
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final PreTradeValidator preTradeValidatorArg,
            final MatchingCommandFactory commandFactoryArg) {
        this(instrumentServiceArg, membershipServiceArg, sessionRegistryArg, orderContextStoreArg,
                preTradeValidatorArg, commandFactoryArg, permissiveFeatureSet());
    }

    /// Builds a permissive feature set with every value implemented
    /// today turned on. Used by the convenience constructor for legacy
    /// tests; not for production.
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
                EnumSet.noneOf(
                        CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.of(
                        MarketDataFeature.SNAPSHOT,
                        MarketDataFeature.INCREMENTAL),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(
                        SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
    }

    /// Routes a rejection through the configured `RejectCodeMapper`
    /// (T-0054 / ADR 021). Replaces the prior pattern of hardcoding
    /// `OrdRejReason.X` constants at each call site; the venue's
    /// preset bundle resolves the wire code via `mapper.ordRejReason(cause)`.
    /// Allocation-free.
    private void rejectWithCause(
            final RejectionCallback rejectCallback,
            final Message originalMessage,
            final long orderId,
            final RejectCause cause,
            final String reason) {
        rejectCallback.rejectOrderWithReason(originalMessage, orderId,
                rejectCodeMapper.ordRejReason(cause), reason);
    }

    /// Infers a `RejectCause` from a `PreTradeValidator` rejection
    /// text (T-0054 Phase 2b). The validator currently returns
    /// `String` reasons; this helper maps the known prefixes to
    /// semantic causes so the no-code reject path can flow cause
    /// information through the `RejectCodeMapper`. Unrecognised
    /// texts fall through to `VALIDATION_FAILED` (mapped to `0` by
    /// the fix-spec preset, preserving pre-T-0054 wire behaviour).
    ///
    /// **Compromise design**: a structural refactor that returns a
    /// `(cause, text)` tuple from the validator would be more robust
    /// against text drift but touches 36 test sites. The text
    /// inference here is a low-risk Phase 2b stepping stone; a
    /// future cleanup pass can push cause into the validator's
    /// return type and remove this helper.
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

    /// Translates a `NewOrderSingle` (35=D) into a `MatchingCommand`.
    ///
    /// @param nos the FIX NewOrderSingle message
    /// @param sessionId the integer session identifier
    /// @param orderId the server-assigned order identifier
    /// @param firmId the firm identifier for the session
    /// @param senderCompId the FIX SenderCompID of the session
    /// @param restingOrderCount count of resting orders for throttle checks
    /// @param rateLimitCtx per-session rate-limit context, or `null`
    /// @param rejectCallback callback for sending rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected (rejection already
    ///         sent via `rejectCallback`)
    public @Nullable MatchingCommand translateNewOrder(
            final Message nos,
            final int sessionId,
            final long orderId,
            final int firmId,
            final String senderCompId,
            final int restingOrderCount,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectionCallback rejectCallback) {
        try {
            String symbol = nos.getString(Symbol.FIELD);
            int instrumentId = instrumentService.resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.UNKNOWN_SYMBOL, "Unknown symbol: " + symbol);
                return null;
            }

            // Validate HandlInst = 1 (automated private)
            if (nos.isSetField(HandlInst.FIELD) && nos.getInt(HandlInst.FIELD)
                    != 1) {
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.INVALID_HANDL_INST,
                        "HandlInst must be 1 (automated private)");
                return null;
            }

            int fixSide    = nos.getInt(Side.FIELD);
            // OrdType (tag 40) is a CHAR field per FIX 4.4. Numeric
            // values like `'1'` historically parse via `getInt` to
            // their digit (1, 2, 3, 4); the Feature 035 legacy values
            // `M` and `C` are letters and cannot be parsed numerically.
            // Read as char first; if it is a digit, convert to its
            // integer value for backward compatibility, otherwise pass
            // the char's int value (e.g. 'M' = 77) which the wire-form
            // coherence helper recognises directly.
            int fixOrdType = parseFixOrdType(nos);
            int fixTif     = nos.isSetField(TimeInForce.FIELD)
                                 ? nos.getInt(TimeInForce.FIELD) : FIX_TIF_DAY;

            // ---- Feature 035: auction-only OrdType/TIF coherence (WIRE-1, WIRE-2) ----
            // Catches the wire-form coherence violations before the catalog
            // gate so the FIX 4.4 OrdRejReason=11 message is precise.
            if (!isCoherentAuctionOrdTypeAndTif(fixOrdType, fixTif)) {
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.INCOHERENT_TIF_ORDTYPE,
                        "Incoherent OrdType/TIF combination");
                return null;
            }

            // ---- Feature 035: auction-only OrderType resolution (OT-1, OT-2) ----
            // Returns -1 for non-auction pairs; ≥ 0 returns the internal
            // OrderType wire value for MOO/LOO/MOC/LOC. When ≥ 0 the
            // catalog gate runs against the resolved feature directly,
            // skipping the regular OrdType decoding path.
            int auctionInternalOrderType = mapAuctionOrdTypeAndTifToInternal(fixOrdType, fixTif);

            // ---- Feature 034 catalog gates: OrdType / TimeInForce / Side ----
            OrderTypeFeature otFeature = auctionInternalOrderType >= 0
                    ? mapInternalOrderTypeToFeature(auctionInternalOrderType)
                    : mapOrdTypeToFeature(fixOrdType);
            if (otFeature == null || !featureSet.supports(otFeature)) {
                String text = otFeature != null
                        ? FeatureRejectText.forValue(otFeature)
                        : "Unsupported OrdType value";
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.UNSUPPORTED_ORDER_TYPE, text);
                return null;
            }

            // ---- Feature 035: price-presence coherence (OT-1, OT-2) ----
            if (auctionInternalOrderType >= 0) {
                boolean priceSet = nos.isSetField(Price.FIELD);
                if (auctionInternalOrderType == OrderType.MOO.wireValue() && priceSet) {
                    rejectWithCause(rejectCallback, nos, orderId,
                            RejectCause.SPURIOUS_PRICE,
                            "MOO requires no Price");
                    return null;
                }
                if (auctionInternalOrderType == OrderType.MOC.wireValue() && priceSet) {
                    rejectWithCause(rejectCallback, nos, orderId,
                            RejectCause.SPURIOUS_PRICE,
                            "MOC requires no Price");
                    return null;
                }
                if (auctionInternalOrderType == OrderType.LOO.wireValue() && !priceSet) {
                    rejectWithCause(rejectCallback, nos, orderId,
                            RejectCause.MISSING_REQUIRED_PRICE,
                            "LOO requires Price");
                    return null;
                }
                if (auctionInternalOrderType == OrderType.LOC.wireValue() && !priceSet) {
                    rejectWithCause(rejectCallback, nos, orderId,
                            RejectCause.MISSING_REQUIRED_PRICE,
                            "LOC requires Price");
                    return null;
                }
            }

            TifFeature tifFeature = mapTifToFeature(fixTif);
            if (tifFeature != null && !featureSet.supports(tifFeature)) {
                // T-0054 / ADR 021: corrects pre-existing drift —
                // previously emitted literal `OrdRejReason=8`; F-035
                // design says unsupported-anything is `=11`. Mapper
                // resolves to 11 under the fix-spec preset.
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.UNSUPPORTED_TIME_IN_FORCE,
                        FeatureRejectText.forValue(tifFeature));
                return null;
            }
            SideFeature sideFeature = mapSideToFeature(fixSide);
            if (sideFeature == null || !featureSet.supports(sideFeature)) {
                String text = sideFeature != null
                        ? FeatureRejectText.forValue(sideFeature)
                        : "Unsupported Side value";
                // T-0054 / ADR 021: corrects pre-existing drift —
                // previously emitted `OrdRejReason=99` (OTHER); F-035
                // design says unsupported-anything is `=11`.
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.UNSUPPORTED_SIDE, text);
                return null;
            }
            // ----------------------------------------------------------------

            // Reject Stop-IOC and Stop-FOK (Rule F-12)
            boolean isStop = fixOrdType == FIX_ORDTYPE_STOP || fixOrdType == FIX_ORDTYPE_STOPLIMIT;
            if (isStop && (fixTif == FIX_TIF_IOC || fixTif == FIX_TIF_FOK)) {
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.INCOHERENT_STOP_TIF,
                        "Stop orders may not be IOC or FOK");
                return null;
            }

            long price = toFixedPoint(nos.isSetField(Price.FIELD)
                                          ? nos.getDecimal(Price.FIELD) : BigDecimal.ZERO);
            long stopPrice = toFixedPoint(nos.isSetField(StopPx.FIELD)
                                              ? nos.getDecimal(StopPx.FIELD) : BigDecimal.ZERO);
            long qty = (long) nos.getDouble(OrderQty.FIELD);
            long displayQty = nos.isSetField(MaxFloor.FIELD)
                                  ? (long) nos.getDouble(MaxFloor.FIELD) : 0L;
            long minQty = nos.isSetField(MinQty.FIELD) ? (long) nos.getDouble(MinQty.FIELD) : 0L;

            String clOrdId = nos.getString(ClOrdID.FIELD);
            String account = nos.isSetField(Account.FIELD) ? nos.getString(Account.FIELD) : null;
            int accountId  = account != null ? membershipService.resolveAccountId(account) : 0;
            int domainSide = domainSide(fixSide);

            long gtdExpireAt = 0L;
            String expireDate = null;
            if (fixTif == FIX_TIF_GTD && nos.isSetField(ExpireDate.FIELD)) {
                // Simplified: parse ExpireDate; full impl handles ExpireTime
                gtdExpireAt = System.currentTimeMillis() + 86_400_000L;
                expireDate = nos.getString(ExpireDate.FIELD);
            }

            // Peg fields (Feature 025): FIX tags 1094, 211, 1096
            byte pegType = PegType.NONE.wireValue();
            int pegOffset = 0;
            long pegLimitPrice = 0L;
            if (nos.isSetField(1094)) {
                int rawPegType = Integer.parseInt(nos.getString(1094));
                // Feature 034 catalog gate: PegPriceType — only gated for
                // FIX values the catalog models. Unrecognised values
                // (FIX 1, 3, 6, 7, 8) fall through to the legacy mapPegPriceType
                // which returns NONE — preserving long-standing test behaviour.
                PegTypeFeature pegFeature = mapPegPriceTypeToFeature(rawPegType);
                if (pegFeature != null && !featureSet.supports(pegFeature)) {
                    rejectWithCause(rejectCallback, nos, orderId,
                            RejectCause.UNSUPPORTED_PEG_TYPE,
                            FeatureRejectText.forValue(pegFeature));
                    return null;
                }
                pegType = mapPegPriceType(rawPegType, domainSide);
            }
            if (nos.isSetField(211)) {
                pegOffset = (int) Math.round(nos.getDouble(211));
            }
            if (nos.isSetField(1096)) {
                pegLimitPrice = toFixedPoint(nos.getDecimal(1096));
            }

            // ---- ExecInst (T-0028): tag 18 — parse + catalog gate ----
            int execInstMask = ExecInstFlags.NONE;
            if (nos.isSetField(ExecInst.FIELD)) {
                String raw = nos.getString(ExecInst.FIELD);
                Integer parsed = ExecInstFlags.parse(raw);
                if (parsed == null) {
                    rejectWithCause(rejectCallback, nos, orderId,
                            RejectCause.UNSUPPORTED_EXEC_INST,
                            "Unsupported ExecInst flag: " + raw);
                    return null;
                }
                execInstMask = parsed;
                for (ExecInstFeature flag : ExecInstFeature.values()) {
                    if (ExecInstFlags.has(execInstMask, flag) && !featureSet.supports(flag)) {
                        rejectWithCause(rejectCallback, nos, orderId,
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

            // Duplicate ClOrdID check
            if (orderContextStore.isClOrdIdUsed(clOrdId)) {
                rejectWithCause(rejectCallback, nos, orderId,
                        RejectCause.DUPLICATE_CLORDID, "Duplicate ClOrdID: " + clOrdId);
                return null;
            }

            /// Pre-trade validation
            /// simplified; parse from NOS.TransactTime
            long transactTimeMs = System.currentTimeMillis();
            String rejection = preTradeValidator.validate(
                    immutable, instrumentId, rateLimitCtx, "D",
                    firmId, senderCompId, restingOrderCount, transactTimeMs);
            if (rejection != null) {
                // T-0054 Phase 2b: infer the semantic cause from the
                // validator's rejection text and route through the
                // configured RejectCodeMapper.
                rejectWithCause(rejectCallback, nos, orderId,
                        inferValidationCause(rejection), rejection);
                return null;
            }

            // Record OTR order
            if (rateLimitCtx != null && rateLimitCtx.otrMonitor()
                    != null) {
                rateLimitCtx.otrMonitor().recordOrder();
            }

            orderContextStore.put(ctx);

            // T-0045 — SUSPEND short-circuit. The order has passed
            // pre-trade validation and is stored in the context store
            // so subsequent Cancel / MassStatus requests see it; the
            // session handler emits ER `ExecType=9 (Suspended)` via the
            // callback hook and the matching layer is never told about
            // the order. The only v1 exit is a participant cancel.
            if ((execInstMask & ExecInstFlags.SUSPEND) != 0) {
                ctx.markSuspended();
                rejectCallback.onOrderSuspended(ctx);
                return null;
            }

            MatchingCommand cmd = commandFactory.newOrder(
                sessionId, instrumentId, orderId,
                domainSide, internalOrderType,
                accountId, firmId, price, stopPrice, qty, displayQty, minQty,
                fixTif, immutable.receiptTimestampNs(), clOrdId,
                pegType, pegOffset, pegLimitPrice,
                execInstMask
            );
            return cmd;

        } catch (Exception e) {
            log.error("Failed to translate NewOrderSingle orderId={}", orderId, e);
            rejectWithCause(rejectCallback, nos, orderId,
                    RejectCause.INTERNAL_ERROR, "Internal error");
            return null;
        }
    }

    /// Translates an `OrderCancelRequest` (35=F) into a `MatchingCommand`.
    ///
    /// @param ocr the FIX OrderCancelRequest message
    /// @param sessionId the integer session identifier
    /// @param rejectCallback callback for sending rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected
    public @Nullable MatchingCommand translateCancel(
            final Message ocr,
            final int sessionId,
            final RejectionCallback rejectCallback) {
        try {
            String origClOrdId = ocr.getString(OrigClOrdID.FIELD);
            long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId);
            if (orderId < 0) {
                rejectCallback.rejectCancel(ocr, "Unknown OrigClOrdID: " + origClOrdId);
                return null;
            }

            MutableOrderContext ctx = orderContextStore.get(orderId);
            if (ctx == null || ctx.leavesQty()
                    == 0) {
                rejectCallback.rejectCancel(ocr, "Order already terminal");
                return null;
            }
            if (ctx.isPendingReplace()) {
                rejectCallback.rejectCancel(ocr, "Order is pending replace");
                return null;
            }

            String symbol = ocr.getString(Symbol.FIELD);
            if (!symbol.equals(ctx.symbol())) {
                rejectCallback.rejectCancel(ocr, "Symbol mismatch");
                return null;
            }

            // T-0045 — Suspend short-circuit. A suspended order lives
            // only in the session-layer context store; the matching
            // layer never saw it, so there is no `MatchingCommand` to
            // dispatch. Update the ClOrdID first so the outbound
            // `ExecType=4` echoes the cancel request's tag 11, then
            // fire the callback which emits the ER and removes the ctx.
            if (ctx.isSuspended()) {
                String cancelClOrdId = ocr.getString(ClOrdID.FIELD);
                orderContextStore.updateClOrdId(orderId, cancelClOrdId);
                rejectCallback.onSuspendedCancel(ctx);
                return null;
            }

            int instrumentId = instrumentService.resolveInstrumentId(symbol);

            /// Update ClOrdID in context to the cancel request's ClOrdID
            /// so the response ER echoes the correct tag 11
            String cancelClOrdId = ocr.getString(ClOrdID.FIELD);
            orderContextStore.updateClOrdId(orderId, cancelClOrdId);

            return commandFactory.cancel(sessionId, instrumentId, orderId);

        } catch (Exception e) {
            log.error("Failed to translate OrderCancelRequest", e);
            rejectCallback.rejectCancel(ocr, "Internal error");
            return null;
        }
    }

    /// Translates an `OrderCancelReplaceRequest` (35=G) into a `MatchingCommand`.
    ///
    /// Looks up the original order by `OrigClOrdID`, validates that the order is not
    /// terminal and not already pending a replace, applies pre-trade validation on the replacement
    /// fields, sets `pendingReplace=true`, and constructs a `CancelReplace` command.
    ///
    /// @param ocrr the FIX OrderCancelReplaceRequest message
    /// @param sessionId the integer session identifier
    /// @param firmId the firm identifier for the session
    /// @param senderCompId the FIX SenderCompID of the session
    /// @param restingOrderCount count of resting orders for throttle checks
    /// @param rateLimitCtx per-session rate-limit context, or `null`
    /// @param rejectCallback callback for sending rejections
    /// @return a validated `MatchingCommand`, or `null` if rejected (rejection already
    ///         sent via `rejectCallback`)
    public @Nullable MatchingCommand translateCancelReplace(
            final Message ocrr,
            final int sessionId,
            final int firmId,
            final String senderCompId,
            final int restingOrderCount,
            final @Nullable SessionRateLimitContext rateLimitCtx,
            final RejectionCallback rejectCallback) {
        try {
            String origClOrdId = ocrr.getString(OrigClOrdID.FIELD);
            long orderId = orderContextStore.getOrderIdByClOrdId(origClOrdId);
            if (orderId < 0) {
                rejectCallback.rejectCancel(ocrr, "Unknown OrigClOrdID: " + origClOrdId);
                return null;
            }

            MutableOrderContext origCtx = orderContextStore.get(orderId);
            if (origCtx == null || origCtx.leavesQty() == 0) {
                rejectCallback.rejectCancel(ocrr, "Order already terminal");
                return null;
            }
            // T-0045 — Cancel/Replace on a suspended order is not
            // supported in v1. The order can only exit the suspended
            // state via participant cancel. Reject with `CxlRejReason=99
            // (Other)` (the `RejectCodeMapper` routes "suspended" text
            // to the configured `Other` code).
            if (origCtx.isSuspended()) {
                rejectCallback.rejectCancel(ocrr, "Cannot replace suspended order");
                return null;
            }
            if (origCtx.isPendingReplace()) {
                rejectCallback.rejectCancel(ocrr, "Order is pending replace");
                return null;
            }

            String symbol = ocrr.getString(Symbol.FIELD);
            if (!symbol.equals(origCtx.symbol())) {
                rejectCallback.rejectCancel(ocrr, "Symbol mismatch");
                return null;
            }

            int instrumentId = instrumentService.resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                rejectCallback.rejectCancel(ocrr, "Unknown symbol: " + symbol);
                return null;
            }

            // Read replacement fields (use original values as defaults when not present)
            int fixSide = ocrr.getInt(Side.FIELD);
            int fixOrdType = ocrr.isSetField(OrdType.FIELD)
                                 ? ocrr.getInt(OrdType.FIELD)
                                 : origCtx.orderType() == 1 ? FIX_ORDTYPE_MARKET : FIX_ORDTYPE_LIMIT;
            int fixTif = ocrr.isSetField(TimeInForce.FIELD)
                             ? ocrr.getInt(TimeInForce.FIELD) : origCtx.timeInForce();

            long price = toFixedPoint(ocrr.isSetField(Price.FIELD)
                                          ? ocrr.getDecimal(Price.FIELD) : BigDecimal.ZERO);
            long qty = (long) ocrr.getDouble(OrderQty.FIELD);
            long displayQty = ocrr.isSetField(MaxFloor.FIELD)
                                  ? (long) ocrr.getDouble(MaxFloor.FIELD) : 0L;
            long minQty = ocrr.isSetField(MinQty.FIELD)
                              ? (long) ocrr.getDouble(MinQty.FIELD) : 0L;
            long stopPrice = toFixedPoint(ocrr.isSetField(StopPx.FIELD)
                                              ? ocrr.getDecimal(StopPx.FIELD) : BigDecimal.ZERO);

            String clOrdId = ocrr.getString(ClOrdID.FIELD);
            String account = ocrr.isSetField(Account.FIELD)
                                 ? ocrr.getString(Account.FIELD) : origCtx.account();
            int accountId = account != null ? membershipService.resolveAccountId(account) : 0;
            int domainSide = domainSide(fixSide);

            // Side is immutable on cancel/replace — rejecting a side flip protects
            // the matching engine from being asked to swap an order's book side.
            if (domainSide != origCtx.side()) {
                rejectCallback.rejectCancel(ocrr, "Side cannot be changed on cancel/replace");
                return null;
            }

            // ---- ExecInst on the resting order (T-0028): DNI/DNR cancel/replace constraints ----
            int origExecInst = origCtx.execInst();
            if ((origExecInst & ExecInstFlags.DNI) != 0 && qty > origCtx.quantity()) {
                rejectCallback.rejectCancel(ocrr,
                        "DNI: quantity may not increase on cancel/replace");
                return null;
            }
            if ((origExecInst & ExecInstFlags.DNR) != 0 && qty < origCtx.quantity()) {
                rejectCallback.rejectCancel(ocrr,
                        "DNR: quantity may not reduce on cancel/replace");
                return null;
            }

            // Duplicate ClOrdID check for the new ClOrdID
            if (orderContextStore.isClOrdIdUsed(clOrdId)) {
                rejectCallback.rejectCancel(ocrr, "Duplicate ClOrdID: " + clOrdId);
                return null;
            }

            // Peg fields (Feature 025): FIX tags 1094, 211, 1096
            byte pegType = PegType.NONE.wireValue();
            int pegOffset = 0;
            long pegLimitPrice = 0L;
            if (ocrr.isSetField(1094)) {
                pegType = mapPegPriceType(Integer.parseInt(ocrr.getString(1094)), domainSide);
            }
            if (ocrr.isSetField(211)) {
                pegOffset = (int) Math.round(ocrr.getDouble(211));
            }
            if (ocrr.isSetField(1096)) {
                pegLimitPrice = toFixedPoint(ocrr.getDecimal(1096));
            }
            // Propagate new peg params to context so ER echo reflects the replaced values
            if (ocrr.isSetField(1094) || ocrr.isSetField(211) || ocrr.isSetField(1096)) {
                origCtx.updatePegParams(pegType, pegOffset, pegLimitPrice);
            }

            // ---- ExecInst on 35=G (T-0028 / T-0043): policy switch ----
            // T-0043 introduces the configurable policy. The replacement
            // context's execInst depends on the policy:
            //   REJECT_ON_CHANGE  — reject if inbound differs from resting
            //   ALLOW_CHANGE      — replace wholesale, re-validate catalog
            //   PRESERVE_ORIGINAL — silently drop inbound, keep resting
            int replacementExecInst = origExecInst;
            if (ocrr.isSetField(ExecInst.FIELD)) {
                String raw = ocrr.getString(ExecInst.FIELD);
                Integer parsed = ExecInstFlags.parse(raw);
                if (parsed == null) {
                    rejectCallback.rejectCancel(ocrr, "Unsupported ExecInst flag: " + raw);
                    return null;
                }
                switch (execInstCancelReplacePolicy) {
                    case REJECT_ON_CHANGE -> {
                        if (parsed.intValue() != origExecInst) {
                            rejectCallback.rejectCancel(ocrr,
                                    "ExecInst may not be changed on cancel/replace");
                            return null;
                        }
                    }
                    case ALLOW_CHANGE -> {
                        // Re-validate against catalog so a disabled flag rejects.
                        for (ExecInstFeature flag
                                : ExecInstFeature.values()) {
                            if (ExecInstFlags.has(parsed, flag) && !featureSet.supports(flag)) {
                                rejectCallback.rejectCancel(ocrr,
                                        FeatureRejectText.forValue(flag));
                                return null;
                            }
                        }
                        replacementExecInst = parsed;
                        // Update resting order's mutable view so future
                        // session-side gates / ER echoes see the new flags.
                        origCtx.updateExecInst(parsed);
                    }
                    case PRESERVE_ORIGINAL -> {
                        // silently drop inbound — keep origExecInst
                    }
                    default -> { }
                }
            }

            // Build an OrderContext for the replacement fields for pre-trade validation
            String expireDate = ocrr.isSetField(ExpireDate.FIELD)
                                    ? ocrr.getString(ExpireDate.FIELD) : origCtx.expireDate();
            OrderContext replacementCtx = new OrderContext(
                    orderId, clOrdId, instrumentId, sessionId,
                    domainSide, deriveOrderType(fixOrdType, fixTif),
                    fixTif, price, qty, displayQty, minQty,
                    accountId, firmId, origCtx.gtdExpireAt(),
                    System.nanoTime(), expireDate, stopPrice,
                    pegType, pegOffset, pegLimitPrice,
                    replacementExecInst);

            // Pre-trade validation (isCancelReplace: R-2 and N-4 are skipped by the validator)
            long transactTimeMs = System.currentTimeMillis();
            String rejection = preTradeValidator.validate(
                    replacementCtx, instrumentId, rateLimitCtx, "G",
                    firmId, senderCompId, restingOrderCount, transactTimeMs);
            if (rejection != null) {
                rejectCallback.rejectCancel(ocrr, rejection);
                return null;
            }

            // Set pending replace flag
            origCtx.setPendingReplace(true);

            // Update the clOrdId index for the replacement
            orderContextStore.updateClOrdId(orderId, clOrdId);

            MatchingCommand cmd = commandFactory.cancelReplace(
                sessionId, instrumentId, orderId,
                domainSide, deriveOrderType(fixOrdType, fixTif),
                accountId, firmId, price, stopPrice, qty, displayQty, minQty,
                fixTif, replacementCtx.receiptTimestampNs(), clOrdId,
                pegType, pegOffset, pegLimitPrice,
                replacementExecInst
            );
            return cmd;

        } catch (Exception e) {
            log.error("Failed to translate OrderCancelReplaceRequest", e);
            rejectCallback.rejectCancel(ocrr, "Internal error");
            return null;
        }
    }

    // --- private helpers ---

    private static int domainSide(final int fixSide) {
        return fixSide == FIX_SIDE_BUY ? 0 : 1;
    }

    /// Parses FIX 4.4 `OrdType` (tag 40) from a `NewOrderSingle`,
    /// supporting both the numeric values `'1'`-`'4'` (returned as the
    /// integers `1`-`4` for backward compatibility with the rest of
    /// `FIXTranslator`) and the Feature 035 legacy letter values
    /// `'M'` and `'C'` (returned as the char's int value, e.g.
    /// `'M' = 77`). The wire-form coherence helper
    /// `isCoherentAuctionOrdTypeAndTif` consumes the letter ints
    /// directly via the `FIX_ORDTYPE_MOO_LEGACY` / `FIX_ORDTYPE_MOC_LEGACY`
    /// constants.
    ///
    /// The implementation is dual-mode to remain compatible with the
    /// historic test fixtures that build `NewOrderSingle` via
    /// `msg.setInt(OrdType.FIELD, 'M')` (which encodes `M` as the
    /// string `"77"` on the wire) AND the live FIX wire form
    /// (`40=M`, single character). Tries `getInt` first (covers
    /// numeric and legacy-as-int representations), falls back to
    /// `getChar` for the single-character wire form.
    private static int parseFixOrdType(final Message nos) throws FieldNotFound {
        try {
            return nos.getInt(OrdType.FIELD);
        } catch (FieldException e) {
            char c = nos.getChar(OrdType.FIELD);
            if (c >= '0' && c <= '9') {
                return c - '0';
            }
            return c;
        }
    }

    private static int deriveOrderType(final int fixOrdType, final int fixTif) {
        // 0=Limit, 1=Market, 2=IOC, 3=FOK, 4=Stop, 5=StopLimit
        return switch (fixOrdType) {
            case FIX_ORDTYPE_MARKET    -> 1;
            case FIX_ORDTYPE_STOP      -> 4;
            case FIX_ORDTYPE_STOPLIMIT -> 5;
            default -> switch (fixTif) {
                case FIX_TIF_IOC -> 2;
                case FIX_TIF_FOK -> 3;
                // Limit
                default          -> 0;
            };
        };
    }

    private static long toFixedPoint(final BigDecimal value) {
        if (value == null || value.compareTo(BigDecimal.ZERO)
                == 0) {
            return 0L;
        }
        return value.multiply(BigDecimal.valueOf(PRICE_SCALE)).longValue();
    }

    // FIX PegPriceType=5 (MidPx): buy→BID_PEG, sell→ASK_PEG per tech design §5.4
    // T-0065: FIX PegPriceType=3 (Last) → LAST_PEG.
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

    // -------------------------------------------------------------------------
    // Mass-cancel translation (Feature T-0029)
    // -------------------------------------------------------------------------

    /// Parsed `OrderMassCancelRequest (35=q)` request, ready for the
    /// session-layer handler to dispatch.
    ///
    /// FIX 4.4 `MassCancelRequestType` (tag 530) values supported in v1:
    ///
    /// - `'1'` `CancelOrdersForASecurity` — `symbol` is required and
    ///   resolved to `instrumentId`. The session-layer handler enumerates
    ///   open orders for the session matching `symbol` via
    ///   `OrderContextStore.enumerateOpenOrders` and emits one `Cancel`
    ///   matching command per matched order.
    /// - `'7'` `CancelAllOrders` — both `symbol` and `instrumentId` are
    ///   `null`. The session-layer handler builds a single `CancelAll`
    ///   matching command and dispatches it via the existing broadcast
    ///   path (the same path used by cancel-on-disconnect).
    ///
    /// `clOrdId` is echoed back on the `OrderMassCancelReport (35=r)`
    /// per FIX 4.4 §6.5.
    ///
    /// @param clOrdId               echoed `ClOrdID (11)`
    /// @param massCancelRequestType `MassCancelRequestType (530)` wire char
    /// @param symbol                resolved symbol when scope is per-security; `null` for CancelAllOrders
    /// @param instrumentId          resolved instrument id when scope is per-security; `null` otherwise
    public record MassCancelRequestDescriptor(
            String clOrdId,
            char massCancelRequestType,
            @Nullable String symbol,
            @Nullable Integer instrumentId) { }

    /// Builds an individual `Cancel` matching command for an existing
    /// open order. Used by the session-layer mass-cancel handler when
    /// `MassCancelRequestType=1 (CancelOrdersForASecurity)` enumerates
    /// open orders matching the requested symbol and emits one Cancel
    /// per matched order.
    ///
    /// Pre-conditions:
    /// - the order identified by `orderId` is alive in
    ///   `OrderContextStore` (caller verified via
    ///   `enumerateOpenOrders`).
    /// - `instrumentId` matches the `OrderContext.instrumentId` —
    ///   caller resolved this from the request's `Symbol` field.
    ///
    /// Reuses the same internal [MatchingCommandFactory] used by
    /// [#translateCancel], so the produced command is identical in
    /// shape to one produced by a participant-side
    /// `OrderCancelRequest (35=F)`.
    ///
    /// @param sessionId    integer session identifier
    /// @param instrumentId resolved instrument identifier
    /// @param orderId      server-assigned order identifier
    /// @return a `Cancel` matching command ready to dispatch
    public MatchingCommand buildCancel(final int sessionId, final int instrumentId, final long orderId) {
        return commandFactory.cancel(sessionId, instrumentId, orderId);
    }

    /// Parses a FIX `OrderMassCancelRequest (35=q)` into a
    /// [MassCancelRequestDescriptor]. Returns `null` after invoking
    /// `rejectCallback.rejectCancel(...)` when the request is malformed
    /// or carries an unsupported `MassCancelRequestType`.
    ///
    /// Supported scopes (FIX 4.4 §6.5):
    ///
    /// - `'1'` CancelOrdersForASecurity — requires tag 55 (Symbol);
    ///   unknown symbol is rejected with `MassCancelRejectReason=1`
    ///   (handled in the session layer via the report builder).
    /// - `'7'` CancelAllOrders — no symbol filter.
    ///
    /// Other values (`2`, `3`, `4`, `5`, `6`, `8`, `9`, `A`, `B`, ...)
    /// are not supported in v1; rejection is left to the session-layer
    /// handler which emits a 35=r reject with
    /// `MassCancelRejectReason=0 (MassCancelNotSupported)`.
    ///
    /// @param msg            the inbound 35=q message
    /// @param rejectCallback callback used for parser-level rejections
    ///                       (missing required fields)
    /// @return a parsed descriptor, or `null` on parser-level rejection
    public @Nullable MassCancelRequestDescriptor translateMassCancelRequest(
            final Message msg, final RejectionCallback rejectCallback) {
        try {
            String clOrdId = msg.getString(ClOrdID.FIELD);
            char massCancelRequestType = msg.getChar(MassCancelRequestType.FIELD);

            if (massCancelRequestType == '1') {
                // Per-security scope: Symbol (tag 55) is required.
                if (!msg.isSetField(Symbol.FIELD)) {
                    rejectCallback.rejectCancel(msg,
                            "MassCancelRequestType=1 (CancelOrdersForASecurity) "
                                    + "requires Symbol (tag 55)");
                    return null;
                }
                String symbol = msg.getString(Symbol.FIELD);
                int instrumentId = instrumentService.resolveInstrumentId(symbol);
                // instrumentId may be -1 if the symbol is unknown; the
                // session-layer handler emits the 35=r reject with
                // MassCancelRejectReason=1 (InvalidOrUnknownSecurity).
                Integer instrumentIdBox = instrumentId < 0 ? null : Integer.valueOf(instrumentId);
                return new MassCancelRequestDescriptor(
                        clOrdId, massCancelRequestType, symbol, instrumentIdBox);
            }

            if (massCancelRequestType == '7') {
                return new MassCancelRequestDescriptor(
                        clOrdId, massCancelRequestType, null, null);
            }

            // Unsupported scope — let the session layer emit the 35=r
            // reject with MassCancelRejectReason=0.
            return new MassCancelRequestDescriptor(
                    clOrdId, massCancelRequestType, null, null);

        } catch (Exception e) {
            log.error("Failed to translate OrderMassCancelRequest", e);
            rejectCallback.rejectCancel(msg, "Internal error");
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // RFQ translation (Phase F of docs/implementation-gap-plan.md)
    // -------------------------------------------------------------------------

    /// Translates a `QuoteRequest` (35=R) into an [com.soliscode.market.api.RfqCommand].
    ///
    /// @param msg the FIX QuoteRequest message
    /// @param sessionId the integer session identifier
    /// @param firmId the firm identifier for the session
    /// @param senderCompId the FIX SenderCompID of the session
    /// @param rejectCallback callback for sending rejections
    /// @return a populated command, or null if rejected (rejection sent via callback)
    public @Nullable RfqCommand translateQuoteRequest(
            final Message msg, final int sessionId, final int firmId, final String senderCompId,
            final RejectionCallback rejectCallback) {
        try {
            // QuoteReqID
            String quoteReqId = msg.getString(131);
            String symbol = msg.getString(Symbol.FIELD);
            int instrumentId = instrumentService.resolveInstrumentId(symbol);
            if (instrumentId < 0) {
                rejectCallback.rejectOrder(msg, 0, "Unknown symbol: " + symbol);
                return null;
            }

            // RFQ pre-trade validation (RF-1 through RF-5)
            String rfqRejection = preTradeValidator.validateRfqQuoteRequest(
                    instrumentId, sessionId, firmId, senderCompId);
            if (rfqRejection != null) {
                rejectCallback.rejectOrder(msg, 0, rfqRejection);
                return null;
            }

            int fixSide = msg.isSetField(Side.FIELD) ? msg.getInt(Side.FIELD) : 0;
            int domainSide = fixSide == FIX_SIDE_BUY ? 0 : fixSide == FIX_SIDE_SELL ? 1 : 2;
            long qty = msg.isSetField(OrderQty.FIELD) ? (long) msg.getDouble(OrderQty.FIELD) : 0L;

            long rfqId = ++rfqIdCounter;
            quoteReqIdToRfqId.put(quoteReqId, rfqId);
            rfqIdToQuoteReqId.put(rfqId, quoteReqId);

            MutableRfqCommand cmd = new MutableRfqCommand();
            // QuoteRequest
            cmd.commandType(1)
                    .sessionId(sessionId)
                    .rfqId(rfqId)
                    .instrumentId(instrumentId)
                    .side(domainSide)
                    .quantity(qty);
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate QuoteRequest", e);
            rejectCallback.rejectOrder(msg, 0, "Internal error");
            return null;
        }
    }

    /// Translates a `Quote` (35=S) into an [com.soliscode.market.api.RfqCommand].
    ///
    /// @param msg the FIX Quote message
    /// @param sessionId the integer session identifier
    /// @param rejectCallback callback for sending rejections
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuote(
            final Message msg, final int sessionId, final RejectionCallback rejectCallback) {
        try {
            // QuoteReqID
            String quoteReqId = msg.getString(131);
            Long rfqId = resolveRfqId(quoteReqId);
            if (rfqId == null) {
                rejectCallback.rejectOrder(msg, 0, "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }

            long quoteId = msg.isSetField(117) ? Long.parseLong(msg.getString(117)) : 0L;
            long bidPx = msg.isSetField(132) ? toFixedPoint(msg.getDecimal(132)) : 0L;
            long askPx = msg.isSetField(133) ? toFixedPoint(msg.getDecimal(133)) : 0L;
            long bidSize = msg.isSetField(134) ? (long) msg.getDouble(134) : 0L;
            long askSize = msg.isSetField(135) ? (long) msg.getDouble(135) : 0L;
            long qty = msg.isSetField(OrderQty.FIELD) ? (long) msg.getDouble(OrderQty.FIELD) : 0L;
            int quoteType = msg.isSetField(537) ? msg.getInt(537) : 0xFF;

            MutableRfqCommand cmd = new MutableRfqCommand();
            // Quote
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
            rejectCallback.rejectOrder(msg, 0, "Internal error");
            return null;
        }
    }

    /// Translates a `QuoteCancel` (35=Z) into an [com.soliscode.market.api.RfqCommand].
    ///
    /// @param msg the FIX QuoteCancel message
    /// @param sessionId the integer session identifier
    /// @param rejectCallback callback for sending rejections
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteCancel(
            final Message msg, final int sessionId, final RejectionCallback rejectCallback) {
        try {
            String quoteReqId = msg.isSetField(131) ? msg.getString(131) : null;
            Long rfqId = quoteReqId != null ? resolveRfqId(quoteReqId) : null;
            if (rfqId == null) {
                rejectCallback.rejectCancel(msg, "Unknown QuoteReqID");
                return null;
            }

            MutableRfqCommand cmd = new MutableRfqCommand();
            // QuoteCancel
            cmd.commandType(3)
                    .sessionId(sessionId)
                    .rfqId(rfqId);
            return cmd;
        } catch (Exception e) {
            log.error("Failed to translate QuoteCancel", e);
            rejectCallback.rejectCancel(msg, "Internal error");
            return null;
        }
    }

    /// Translates a `QuoteResponse` (35=AJ) into an [com.soliscode.market.api.RfqCommand].
    /// The `QuoteRespType` (tag 694) determines the action:
    /// 1=HIT_LIFT, 2=COUNTER, 5=PASS, 6=DONE_AWAY.
    ///
    /// @param msg the FIX QuoteResponse message
    /// @param sessionId the integer session identifier
    /// @param rejectCallback callback for sending rejections
    /// @return a populated command, or `null` if rejected
    public @Nullable RfqCommand translateQuoteResponse(
            final Message msg, final int sessionId, final RejectionCallback rejectCallback) {
        try {
            // QuoteReqID
            String quoteReqId = msg.getString(131);
            Long rfqId = resolveRfqId(quoteReqId);
            if (rfqId == null) {
                rejectCallback.rejectOrder(msg, 0, "Unknown QuoteReqID: " + quoteReqId);
                return null;
            }

            long quoteId = msg.isSetField(117) ? Long.parseLong(msg.getString(117)) : 0L;
            int quoteRespType = msg.isSetField(694) ? msg.getInt(694) : 0;

            /// Map FIX QuoteRespType wire values to engine-internal values.
            /// FIX: 1=Hit/Lift, 2=Counter, 5=Pass, 6=Done Away
            /// Engine: 0=HIT_LIFT, 1=COUNTER, 5=PASS, 6=DONE_AWAY
            int engineSide = switch (quoteRespType) {
                // FIX Hit/Lift → engine HIT_LIFT
                case 1  -> 0;
                // FIX Counter → engine COUNTER
                case 2  -> 1;
                // 5=PASS, 6=DONE_AWAY pass through
                default -> quoteRespType;
            };

            // For COUNTER, carry the counter price/quantity
            long bidPx = msg.isSetField(132) ? toFixedPoint(msg.getDecimal(132)) : 0L;
            long askPx = msg.isSetField(133) ? toFixedPoint(msg.getDecimal(133)) : 0L;
            long qty = msg.isSetField(OrderQty.FIELD) ? (long) msg.getDouble(OrderQty.FIELD) : 0L;

            MutableRfqCommand cmd = new MutableRfqCommand();
            // QuoteResponse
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
            rejectCallback.rejectOrder(msg, 0, "Internal error");
            return null;
        }
    }

    /// Resolves a QuoteReqID string to the server-assigned rfqId.
    ///
    /// Tries the client-assigned QuoteReqID first (stored by the requester's
    /// `translateQuoteRequest` call). If not found, tries parsing it as a
    /// server-assigned rfqId string (the broadcast sends
    /// `Long.toString(rfqId)` as the QuoteReqID, which dealers echo back).
    private @Nullable Long resolveRfqId(final String quoteReqId) {
        Long rfqId = quoteReqIdToRfqId.get(quoteReqId);
        if (rfqId != null) {
            return rfqId;
        }
        // Try interpreting as a server-assigned rfqId (dealer echo-back)
        try {
            long parsed = Long.parseLong(quoteReqId);
            if (rfqIdToQuoteReqId.containsKey(parsed)) {
                return parsed;
            }
        } catch (NumberFormatException e) {
            // Not a numeric rfqId — genuinely unknown
        }
        return null;
    }

    /// Removes the QuoteReqID to rfqId mapping on RFQ terminal state.
    /// Called by the RFQ response poller when an RFQ reaches EXECUTED/EXPIRED/CANCELLED.
    ///
    /// @param quoteReqId the client-assigned QuoteReqID to clear
    public void clearRfqMapping(final String quoteReqId) {
        Long rfqId = quoteReqIdToRfqId.remove(quoteReqId);
        if (rfqId != null) {
            rfqIdToQuoteReqId.remove(rfqId);
        }
    }

    // --- inner interfaces ---

    /// Factory for constructing `MatchingCommand` instances without importing market-transport.
    public interface MatchingCommandFactory {
        /// Builds a NewOrder matching command.
        ///
        /// @param sessionId the session identifier
        /// @param instrumentId the instrument identifier
        /// @param orderId the server-assigned order identifier
        /// @param side the domain side (0=Buy, 1=Sell)
        /// @param orderType the domain order type
        /// @param accountId the account identifier
        /// @param firmId the firm identifier
        /// @param price the limit price (fixed-point x 10,000)
        /// @param stopPrice the stop price (fixed-point x 10,000)
        /// @param qty the order quantity
        /// @param displayQty the iceberg display quantity
        /// @param minQty the minimum fill quantity
        /// @param timeInForce the time-in-force wire value (0=DAY, 1=GTC, 6=GTD)
        /// @param receiptTimestampNs the receipt timestamp in nanoseconds
        /// @param clOrdId the client order identifier
        /// @param pegType the peg type wire value (Feature 025); 0=NONE
        /// @param pegOffset the signed tick offset for pegging; 0 if absent
        /// @param pegLimitPrice the peg price cap fixed-point x 10,000; 0 if absent
        /// @param execInstFlags the parsed ExecInst bitmask (T-0044); 0 = no flags
        /// @return the constructed matching command
        MatchingCommand newOrder(int sessionId, int instrumentId, long orderId,
                int side, int orderType, int accountId, int firmId,
                long price, long stopPrice, long qty, long displayQty,
                long minQty, int timeInForce,
                long receiptTimestampNs, String clOrdId,
                byte pegType, int pegOffset, long pegLimitPrice,
                int execInstFlags);

        /// Builds a Cancel matching command.
        ///
        /// @param sessionId the session identifier
        /// @param instrumentId the instrument identifier
        /// @param orderId the order to cancel
        /// @return the constructed matching command
        MatchingCommand cancel(int sessionId, int instrumentId, long orderId);

        /// Builds a CancelReplace matching command.
        ///
        /// @param sessionId the session identifier
        /// @param instrumentId the instrument identifier
        /// @param orderId the order to replace
        /// @param side the domain side (0=Buy, 1=Sell)
        /// @param orderType the domain order type
        /// @param accountId the account identifier
        /// @param firmId the firm identifier
        /// @param price the new limit price (fixed-point x 10,000)
        /// @param stopPrice the new stop price (fixed-point x 10,000)
        /// @param qty the new order quantity
        /// @param displayQty the new iceberg display quantity
        /// @param minQty the new minimum fill quantity
        /// @param timeInForce the time-in-force wire value (0=DAY, 1=GTC, 6=GTD)
        /// @param receiptTimestampNs the receipt timestamp in nanoseconds
        /// @param clOrdId the new client order identifier
        /// @param pegType the peg type wire value (Feature 025); 0=NONE
        /// @param pegOffset the signed tick offset for pegging; 0 if absent
        /// @param pegLimitPrice the peg price cap fixed-point x 10,000; 0 if absent
        /// @param execInstFlags the parsed ExecInst bitmask (T-0044); 0 = no flags
        /// @return the constructed matching command
        MatchingCommand cancelReplace(int sessionId, int instrumentId, long orderId,
                int side, int orderType, int accountId, int firmId,
                long price, long stopPrice, long qty, long displayQty,
                long minQty, int timeInForce,
                long receiptTimestampNs, String clOrdId,
                byte pegType, int pegOffset, long pegLimitPrice,
                int execInstFlags);
    }

    // ------------------------------------------------------------------
    // Feature 034 catalog mapping helpers (FIX wire value → enum)
    // ------------------------------------------------------------------

    /// Maps a FIX `OrdType` (tag 40) wire value to its catalog enum.
    /// Returns `null` for values the parser does not recognise — these
    /// fall through to the generic "Unsupported OrdType value" reject.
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

    /// Maps an internal `OrderType` wire value (e.g. resolved by
    /// [#mapAuctionOrdTypeAndTifToInternal]) to its catalog feature
    /// enum. Used so the catalog gate runs against the resolved
    /// auction-only OrderType (MOO/LOO/MOC/LOC) regardless of the
    /// FIX wire form (legacy `'M'`/`'C'` or modern `1`/`2` + TIF).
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

    /// Maps FIX OrdType + TIF to the internal OrderType enum value.
    /// Handles both legacy (`OrdType=M/C` + `TIF=OPG/CLO`) and modern
    /// (`OrdType=1/2` + `TIF=OPG/CLO`) forms.
    ///
    /// Returns -1 if the pair is not an auction-only order type
    /// (caller should fall through to the regular OrderType decoding).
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
        return -1; // not an auction-only pair
    }

    /// Wire-form coherence check for FIX `OrdType` and `TimeInForce`
    /// per Feature 035 rules WIRE-1 and WIRE-2:
    ///
    /// - `OrdType='M'` requires `TIF=OPG (2)`
    /// - `OrdType='C'` requires `TIF=CLO (5)`
    /// - `TIF=OPG (2)` requires `OrdType` ∈ {`'M'`, `'1'` (Market),
    ///   `'2'` (Limit)}
    /// - `TIF=CLO (5)` requires `OrdType` ∈ {`'C'`, `'1'` (Market),
    ///   `'2'` (Limit)}
    ///
    /// Returns `true` if the pair is coherent (or not an auction
    /// pair); `false` if it violates the rules above.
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

    /// Maps a FIX `TimeInForce` (tag 59) wire value to its catalog enum.
    /// Returns `null` for FIX values the catalog doesn't model — these
    /// fall through to existing handling.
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

    /// Maps a FIX `Side` (tag 54) wire value to its catalog enum.
    /// Returns `null` for unrecognised values; the caller emits
    /// "Unsupported Side value" with `OrdRejReason=99`.
    private static @Nullable SideFeature mapSideToFeature(final int fixSide) {
        return switch (fixSide) {
            case FIX_SIDE_BUY  -> SideFeature.BUY;
            case FIX_SIDE_SELL -> SideFeature.SELL;
            case 5             -> SideFeature.SELL_SHORT;
            case 6             -> SideFeature.SELL_SHORT_EXEMPT;
            default -> null;
        };
    }

    /// Maps a FIX `PegPriceType` (tag 1094) wire value to its catalog
    /// enum. The mapping aligns with the existing
    /// [#mapPegPriceType] implementation: FIX values that the legacy
    /// code recognises are gated through the catalog; values it maps to
    /// `NONE` (e.g. FIX 1, 3) return `null` here so the gate skips —
    /// existing behaviour is preserved.
    ///
    /// FIX 4.4 mapping:
    ///   - 2 = MidPricePeg     → [PegTypeFeature#MIDPOINT]
    ///   - 3 = LastPeg         → [PegTypeFeature#LAST]      (T-0065)
    ///   - 4 = MarketPeg       → [PegTypeFeature#MARKET]    (opposite-side)
    ///   - 5 = PrimaryPeg      → [PegTypeFeature#PRIMARY]   (same-side)
    ///   - everything else → `null` (let existing code handle)
    private static @Nullable PegTypeFeature mapPegPriceTypeToFeature(final int rawPegType) {
        return switch (rawPegType) {
            case 2 -> PegTypeFeature.MIDPOINT;
            case 3 -> PegTypeFeature.LAST;
            case 4 -> PegTypeFeature.MARKET;
            case 5 -> PegTypeFeature.PRIMARY;
            default -> null;
        };
    }

    /// Callback for sending rejections without importing QFJ session management classes.
    public interface RejectionCallback {
        /// Sends a rejection for an order message. Default `OrdRejReason`
        /// is `0 (BrokerCredit)` — the catch-all for rejections without
        /// a more specific code.
        ///
        /// @param originalMessage the original FIX message that was rejected
        /// @param orderId the server-assigned order identifier
        /// @param reason the rejection reason text
        void rejectOrder(Message originalMessage, long orderId, String reason);

        /// Sends a rejection with an explicit `OrdRejReason` code
        /// (FIX tag 103). Used by Feature 034 catalog gates which carry
        /// canonical FIX 4.4 reason codes:
        ///
        /// - `OrdRejReason=11` (UnsupportedOrderCharacteristic) — disabled
        ///   `OrdType`, `PegPriceType`, or `ExecInst` flag
        /// - `OrdRejReason=8` (UnknownOrInvalidTimeInForce) — disabled `TimeInForce`
        /// - `OrdRejReason=99` (Other) — disabled `Side`
        ///
        /// Default implementation discards the code and routes through
        /// [#rejectOrder] for backward compatibility with callers that
        /// don't yet emit specific reason codes.
        ///
        /// @param originalMessage the original FIX message that was rejected
        /// @param orderId the server-assigned order identifier
        /// @param ordRejReason the FIX 4.4 OrdRejReason code (tag 103)
        /// @param reason the rejection reason text
        default void rejectOrderWithReason(final Message originalMessage, final long orderId,
                                            final int ordRejReason, final String reason) {
            rejectOrder(originalMessage, orderId, reason);
        }

        /// Sends a rejection for a cancel or cancel/replace message.
        ///
        /// @param originalMessage the original FIX message that was rejected
        /// @param reason the rejection reason text
        void rejectCancel(Message originalMessage, String reason);

        /// T-0045 — Hook fired by [#translateNewOrder] when an inbound
        /// `35=D` carries `ExecInst='S' (Suspend)` and passes pre-trade
        /// validation. The context is already stored in
        /// `OrderContextStore` with `suspended=true`; the session
        /// handler should emit `ExecutionReport ExecType=9 (Suspended)`
        /// via `ExecutionReportBuilder.buildSuspended`. No
        /// `MatchingCommand` is forwarded to the matching layer for
        /// suspended orders.
        ///
        /// Default no-op so existing test stubs that pre-date T-0045
        /// continue to compile.
        ///
        /// @param ctx the freshly-stored, suspended order context
        default void onOrderSuspended(final MutableOrderContext ctx) { }

        /// T-0045 — Hook fired by [#translateCancel] when the cancel
        /// targets a suspended order. The session handler should emit
        /// `ExecutionReport ExecType=4 (Cancelled)` via
        /// `ExecutionReportBuilder.buildSuspendedCancel` and remove the
        /// context from `OrderContextStore`. No `MatchingCommand` is
        /// forwarded.
        ///
        /// @param ctx the suspended order context being cancelled
        default void onSuspendedCancel(final MutableOrderContext ctx) { }
    }
}
