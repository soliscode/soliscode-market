package com.soliscode.market.admin.fix;

import java.nio.charset.StandardCharsets;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.AdminCorrelationIdGenerator;
import com.soliscode.market.admin.AdminInstrumentResolver;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.admin.features.AdminMsgTypeFeatureMap;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.MarketFeatureSet;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.AsciiBuffer;

/// Artio sibling of [AdminFIXHandler]. T-0129 Slice 3 — implements
/// Artio's [SessionAcquireHandler] + [SessionHandler] to dispatch
/// inbound admin FIX messages (`35=e` SecurityStatusRequest, `35=BE`
/// UserRequest, `35=g` TradingSessionStatusRequest, `35=CA`
/// OrderMassActionRequest) through the same [AdminCommandRouter]
/// path as the QFJ-side handler.
///
/// **Inbound decode strategy.** Uses Artio's on-the-fly `OtfParser`
/// to walk inbound bytes by tag — matches the F-037 SBE control plane
/// pattern ([com.soliscode.market.marketdata.sbe.MdSbeArtioFixControlPlaneAcceptor])
/// so `market-admin` doesn't need its own Artio codec-generation
/// step. Per-message snapshot classes accumulate only the tags each
/// handler needs and reset between messages.
///
/// **Outbound responses** (35=f / 35=BF / 35=h / 35=BZ /
/// `BusinessMessageReject (35=j)`) are intentionally deferred to
/// slice 4 alongside the Spring bean flip — they need Artio outbound
/// encoders (or hand-built body bytes via `session.trySend`) and the
/// `SystemConfigService` integration that AdminFIXHandler's QFJ-side
/// implementation carries. Slice 3 logs the routed `AdminResponse` so
/// the migration audit has a paper trail.
///
/// **Constructor surface** preserved from [AdminFIXHandler]
/// (4 ctor overloads).
///
/// Thread safety: Artio's library poll thread invokes the SessionHandler
/// callbacks. Per-message decoder state is held in the snapshot acceptors;
/// each is reset before parsing each inbound message.
public final class ArtioAdminHandler implements SessionAcquireHandler, SessionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioAdminHandler.class);

    // FIX MsgType long-packed (little-endian char bytes).
    private static final long MSG_TYPE_SECURITY_STATUS_REQ          = 'e';
    private static final long MSG_TYPE_TRADING_SESSION_STATUS_REQ   = 'g';
    private static final long MSG_TYPE_USER_REQUEST                 = ('B' | ((long) 'E' << 8));
    private static final long MSG_TYPE_ORDER_MASS_ACTION_REQ        = ('C' | ((long) 'A' << 8));

    private final AdminCommandRouter router;
    private final AdminInstrumentResolver instrumentResolver;
    private final AdminFIXTranslator translator;
    private final AdminCorrelationIdGenerator correlationIdGenerator;
    @SuppressWarnings("UnusedVariable")
    private final @Nullable SystemConfigService systemConfigService;
    private final MarketFeatureSet featureSet;

    // Per-message snapshot acceptors. Each is reset before parse.
    private final SecurityStatusReqAcceptor securityStatusReqAcceptor = new SecurityStatusReqAcceptor();
    private final UserRequestAcceptor userRequestAcceptor = new UserRequestAcceptor();
    private final MassActionAcceptor massActionAcceptor = new MassActionAcceptor();

    private final OtfParser securityStatusReqParser =
            new OtfParser(securityStatusReqAcceptor, new LongDictionary());
    private final OtfParser userRequestParser =
            new OtfParser(userRequestAcceptor, new LongDictionary());
    private final OtfParser massActionParser =
            new OtfParser(massActionAcceptor, new LongDictionary());

    /// Creates the handler without config-service or feature-catalog
    /// support. Defaults the catalog to [MarketFeatureSet#empty].
    public ArtioAdminHandler(
            final AdminCommandRouter routerArg,
            final AdminInstrumentResolver instrumentResolverArg,
            final AdminFIXTranslator translatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg) {
        this(routerArg, instrumentResolverArg, translatorArg, correlationIdGeneratorArg, null,
                MarketFeatureSet.empty());
    }

    /// Creates the handler with config-service support.
    public ArtioAdminHandler(
            final AdminCommandRouter routerArg,
            final AdminInstrumentResolver instrumentResolverArg,
            final AdminFIXTranslator translatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg,
            final @Nullable SystemConfigService systemConfigServiceArg) {
        this(routerArg, instrumentResolverArg, translatorArg, correlationIdGeneratorArg,
                systemConfigServiceArg, MarketFeatureSet.empty());
    }

    /// Creates the handler with config-service + feature-catalog support
    /// (the production wiring shape).
    public ArtioAdminHandler(
            final AdminCommandRouter routerArg,
            final AdminInstrumentResolver instrumentResolverArg,
            final AdminFIXTranslator translatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg,
            final @Nullable SystemConfigService systemConfigServiceArg,
            final MarketFeatureSet featureSetArg) {
        this.router = routerArg;
        this.instrumentResolver = instrumentResolverArg;
        this.translator = translatorArg;
        this.correlationIdGenerator = correlationIdGeneratorArg;
        this.systemConfigService = systemConfigServiceArg;
        this.featureSet = featureSetArg;
    }

    // --- SessionAcquireHandler ---

    @Override
    public SessionHandler onSessionAcquired(final Session session, final SessionAcquiredInfo info) {
        return this;
    }

    // --- SessionHandler ---

    @Override
    public void onSessionStart(final Session session) {
        LOG.info("Admin session acquired: {}", operatorId(session));
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session session, final DisconnectReason reason) {
        LOG.info("Admin session disconnected: {} reason={}", operatorId(session), reason);
        return Action.CONTINUE;
    }

    @Override
    public void onTimeout(final int libraryId, final Session session) {
        // No-op.
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session, final boolean slow) {
        if (slow) {
            LOG.warn("Slow admin consumer: {}", operatorId(session));
        }
    }

    @Override
    public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                             final int libraryId, final Session session, final int sequenceIndex,
                             final long messageType, final long timestampInNs, final long position,
                             final OnMessageInfo messageInfo) {
        // Feature-034 catalog gate: catalog-disabled MsgTypes get a
        // BusinessMessageReject (35=j) BusinessRejectReason=3 emit.
        // Slice 4 wires the outbound encoder; for now log the intent.
        String msgTypeStr = msgTypeToString(messageType);
        CatalogValue gated = AdminMsgTypeFeatureMap.lookup(msgTypeStr);
        if (gated != null && !featureSet.supports(gated)) {
            LOG.info("admin.fix.catalog.reject (slice 4 wires outbound) msgType={} feature={}.{}",
                    msgTypeStr, gated.category(), gated.name());
            return Action.CONTINUE;
        }

        String operatorId = operatorId(session);
        try {
            if (messageType == MSG_TYPE_SECURITY_STATUS_REQ) {
                handleSecurityStatusRequest(buffer, offset, length, operatorId);
            } else if (messageType == MSG_TYPE_USER_REQUEST) {
                handleUserRequest(buffer, offset, length, operatorId);
            } else if (messageType == MSG_TYPE_TRADING_SESSION_STATUS_REQ) {
                handleTradingSessionStatusRequest(operatorId);
            } else if (messageType == MSG_TYPE_ORDER_MASS_ACTION_REQ) {
                handleMassAction(buffer, offset, length, operatorId);
            } else {
                LOG.warn("Unsupported admin MsgType={} on session {}", msgTypeStr, operatorId);
            }
        } catch (RuntimeException e) {
            LOG.error("admin.fix.handler.failure session={} msgType={}", operatorId, msgTypeStr, e);
        }
        return Action.CONTINUE;
    }

    // --- per-MsgType handlers ---

    private void handleSecurityStatusRequest(final DirectBuffer buffer, final int offset,
                                              final int length, final String operatorId) {
        securityStatusReqAcceptor.reset();
        securityStatusReqParser.onMessage(buffer, offset, length);
        SecurityStatusReqAcceptor a = securityStatusReqAcceptor;

        int instrumentId = -1;
        if (a.symbol != null && instrumentResolver.isKnownSymbol(a.symbol)) {
            instrumentId = instrumentResolver.resolveSymbol(a.symbol);
        }

        int commandType = translator.fromSecurityTradingStatus(
                a.securityTradingStatus, a.subscriptionRequestType);
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, instrumentId, correlationId);
        AdminResponse response = router.route(command, operatorId);
        LOG.info("admin.fix.35=e routed: instrumentId={} response={} (slice 4 wires 35=f outbound)",
                instrumentId, response);
    }

    private void handleUserRequest(final DirectBuffer buffer, final int offset, final int length,
                                    final String operatorId) {
        userRequestAcceptor.reset();
        userRequestParser.onMessage(buffer, offset, length);
        UserRequestAcceptor a = userRequestAcceptor;

        int commandType = translator.fromUserRequestType(a.userRequestType);

        // Config-service path (UserRequestType=12 SET_CONFIG / =13 RESET_CONFIG)
        // intentionally deferred to slice 4: it requires SystemConfigService
        // integration plus typed-value coercion + outbound UserResponse
        // assembly, all of which need the Artio outbound encoder. Slice 3
        // routes the simpler command-router cases.
        if (translator.isConfigCommand(commandType)) {
            LOG.info("admin.fix.35=BE config-command deferred to slice 4 type={}", commandType);
            return;
        }

        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, -1, correlationId);
        AdminResponse response = router.route(command, operatorId);
        LOG.info("admin.fix.35=BE routed: type={} response={} (slice 4 wires 35=BF outbound)",
                commandType, response);
    }

    private void handleTradingSessionStatusRequest(final String operatorId) {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(
                AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue(), -1, correlationId);
        AdminResponse response = router.route(command, operatorId);
        LOG.info("admin.fix.35=g routed: response={} (slice 4 wires 35=h outbound)", response);
    }

    private void handleMassAction(final DirectBuffer buffer, final int offset, final int length,
                                   final String operatorId) {
        massActionAcceptor.reset();
        massActionParser.onMessage(buffer, offset, length);
        MassActionAcceptor a = massActionAcceptor;

        if (a.clOrdId == null) {
            LOG.warn("admin.fix.35=CA missing ClOrdID — slice 4 emits 35=BZ MassActionRejectReason=99");
            return;
        }
        int commandType = translator.fromMassActionType(a.massActionType);
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, -1, correlationId);
        AdminResponse response = router.route(command, operatorId);
        LOG.info("admin.fix.35=CA routed: clOrdID={} type={} response={} (slice 4 wires 35=BZ outbound)",
                a.clOrdId, a.massActionType, response);
    }

    // --- helpers ---

    /// Builds an operator identifier from the session's CompID pair —
    /// matches AdminFIXHandler's `buildOperatorId(SessionID)` shape so
    /// downstream `Principal` construction works unchanged.
    static String operatorId(final Session session) {
        CompositeKey ck = session.compositeKey();
        return ck.localCompId() + "/" + ck.remoteCompId();
    }

    /// Converts Artio's long-packed MsgType back into a `String`.
    /// Same little-endian char encoding [ArtioFixTestClient#packMessageType]
    /// uses on the test-support side.
    static String msgTypeToString(final long messageType) {
        StringBuilder sb = new StringBuilder(3);
        for (int i = 0; i < 4; i++) {
            int c = (int) ((messageType >> (i * 8)) & 0xFFL);
            if (c == 0) {
                break;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }

    // --- snapshot acceptors ---

    private static final class SecurityStatusReqAcceptor extends AbstractAcceptor {
        // FIX 4.4 tag numbers
        static final int TAG_SYMBOL = 55;
        static final int TAG_SUBSCRIPTION_REQUEST_TYPE = 263;
        static final int TAG_SECURITY_TRADING_STATUS = 326;

        @Nullable String symbol;
        int subscriptionRequestType;
        int securityTradingStatus;

        void reset() {
            symbol = null;
            subscriptionRequestType = 0;
            securityTradingStatus = 0;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_SYMBOL -> symbol = readString(buffer, offset, length);
                case TAG_SUBSCRIPTION_REQUEST_TYPE -> subscriptionRequestType = readByteAsInt(buffer, offset, length);
                case TAG_SECURITY_TRADING_STATUS -> securityTradingStatus = readInt(buffer, offset, length);
                default -> { /* ignored */ }
            }
            return MessageControl.CONTINUE;
        }
    }

    private static final class UserRequestAcceptor extends AbstractAcceptor {
        static final int TAG_USER_REQUEST_TYPE = 924;

        int userRequestType;

        void reset() {
            userRequestType = 0;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            if (tag == TAG_USER_REQUEST_TYPE) {
                userRequestType = readInt(buffer, offset, length);
            }
            return MessageControl.CONTINUE;
        }
    }

    private static final class MassActionAcceptor extends AbstractAcceptor {
        static final int TAG_CL_ORD_ID = 11;
        static final int TAG_MASS_ACTION_TYPE = 1373;
        static final int TAG_MASS_ACTION_SCOPE = 1374;

        @Nullable String clOrdId;
        int massActionType;
        @SuppressWarnings("UnusedVariable")
        int massActionScope;

        void reset() {
            clOrdId = null;
            massActionType = 0;
            massActionScope = 0;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_CL_ORD_ID -> clOrdId = readString(buffer, offset, length);
                case TAG_MASS_ACTION_TYPE -> massActionType = readInt(buffer, offset, length);
                case TAG_MASS_ACTION_SCOPE -> massActionScope = readInt(buffer, offset, length);
                default -> { /* ignored */ }
            }
            return MessageControl.CONTINUE;
        }
    }

    /// Common boilerplate for [OtfMessageAcceptor] implementations:
    /// no-op default callbacks + tag-value parsing helpers.
    private abstract static class AbstractAcceptor implements OtfMessageAcceptor {

        @Override
        public final MessageControl onNext() {
            return MessageControl.CONTINUE;
        }

        @Override
        public final MessageControl onComplete() {
            return MessageControl.CONTINUE;
        }

        @Override
        public final boolean onError(final ValidationError error, final long messageType,
                                      final int tagNumber, final AsciiFieldFlyweight field) {
            return false;
        }

        @Override
        public final MessageControl onGroupHeader(final int tag, final int numInGroup) {
            return MessageControl.CONTINUE;
        }

        @Override
        public final MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public final MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        static String readString(final AsciiBuffer buf, final int offset, final int length) {
            byte[] copy = new byte[length];
            buf.getBytes(copy, offset, length);
            return new String(copy, StandardCharsets.US_ASCII);
        }

        static int readInt(final AsciiBuffer buf, final int offset, final int length) {
            return Integer.parseInt(readString(buf, offset, length));
        }

        static int readByteAsInt(final AsciiBuffer buf, final int offset, final int length) {
            if (length <= 0) {
                return 0;
            }
            return buf.getByte(offset);
        }
    }
}
