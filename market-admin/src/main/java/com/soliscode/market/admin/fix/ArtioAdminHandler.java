/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.fix;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.AdminCorrelationIdGenerator;
import com.soliscode.market.admin.AdminInstrumentResolver;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.admin.artiogen.builder.BusinessMessageRejectEncoder;
import com.soliscode.market.admin.artiogen.builder.OrderMassActionReportEncoder;
import com.soliscode.market.admin.artiogen.builder.SecurityStatusEncoder;
import com.soliscode.market.admin.artiogen.builder.TradingSessionStatusEncoder;
import com.soliscode.market.admin.artiogen.builder.UserResponseEncoder;
import com.soliscode.market.admin.config.JsonValueCoercer;
import com.soliscode.market.admin.features.AdminMsgTypeFeatureMap;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;
import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.session.SessionOutboundWriter;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.builder.Encoder;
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

/// Artio sibling of `AdminFIXHandler` — T-0129 slice 4 closure.
///
/// Decodes inbound admin FIX messages (`35=e` SecurityStatusRequest, `35=BE`
/// UserRequest, `35=g` TradingSessionStatusRequest, `35=CA`
/// OrderMassActionRequest) via Artio's `OtfParser` and emits the outbound
/// responses (`35=f`, `35=BF`, `35=h`, `35=BZ`, `35=j`) via the artiogen
/// FIX 4.4 typed encoders generated under
/// `com.soliscode.market.admin.artiogen.builder.*`.
///
/// Outbound is sent on the inbound message's `Session` using
/// `Session.trySend(Encoder)`; the encoder writes the body and Artio wraps
/// the header (`BeginString`/`SenderCompID`/`TargetCompID`/`MsgSeqNum`/
/// `SendingTime`) + the checksum trailer.
public final class ArtioAdminHandler implements VenueClockAware, SessionAcquireHandler, SessionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioAdminHandler.class);
    private static final long CONFIG_TIMEOUT_MS = 5_000L;

    // FIX MsgType long-packed (little-endian char bytes).
    private static final long MSG_TYPE_SECURITY_STATUS_REQ          = 'e';
    private static final long MSG_TYPE_TRADING_SESSION_STATUS_REQ   = 'g';
    private static final long MSG_TYPE_USER_REQUEST                 = ('B' | ((long) 'E' << 8));
    private static final long MSG_TYPE_ORDER_MASS_ACTION_REQ        = ('C' | ((long) 'A' << 8));

    // BusinessRejectReason 3 = UnsupportedMessageType.
    private static final int BUSINESS_REJECT_REASON_UNSUPPORTED = 3;

    // UserStatus 1 = LoggedIn (success), 7 = Other (failure).
    private static final int USER_STATUS_LOGGED_IN = 1;
    private static final int USER_STATUS_OTHER = 7;
    /// T-0588: the `detail` of a breach release's JSON answer.
    private static final Pattern DETAIL = Pattern.compile("\"detail\":\"((?:[^\"\\\\]|\\\\.)*)\"");

    // TradSesStatus 1 = Halted, 2 = Open, 3 = Closed, ... — the QFJ side hard-coded 1 ("open")
    // which is incorrect FIX-wise but established. Preserve the wire value for parity.
    private static final int TRAD_SES_STATUS_OPEN = 1;

    // MassActionRejectReason 99 = Other (used for missing-ClOrdID).
    private static final int MASS_ACTION_REJECT_REASON_OTHER = 99;
    // MassActionResponse '0' = REJECTED, '2' = COMPLETED.
    private static final char MASS_ACTION_RESPONSE_REJECTED = '0';
    private static final char MASS_ACTION_RESPONSE_COMPLETED = '2';

    private static final DateTimeFormatter UTC_TS =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private final AdminCommandRouter router;
    private final AdminInstrumentResolver instrumentResolver;
    private final AdminFIXTranslator translator;
    private final AdminCorrelationIdGenerator correlationIdGenerator;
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

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates the handler without config-service or feature-catalog
    /// support. Defaults the catalog to [MarketFeatureSet#empty].
    ///
    /// @param routerArg routes parsed admin commands to the matching engine
    /// @param instrumentResolverArg resolves FIX symbols to instrument ids
    /// @param translatorArg maps FIX admin fields to internal command types
    /// @param correlationIdGeneratorArg supplies monotonic command correlation ids
    public ArtioAdminHandler(
            final AdminCommandRouter routerArg,
            final AdminInstrumentResolver instrumentResolverArg,
            final AdminFIXTranslator translatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg) {
        this(routerArg, instrumentResolverArg, translatorArg, correlationIdGeneratorArg, null,
                MarketFeatureSet.empty());
    }

    /// Creates the handler with config-service support.
    ///
    /// @param routerArg routes parsed admin commands to the matching engine
    /// @param instrumentResolverArg resolves FIX symbols to instrument ids
    /// @param translatorArg maps FIX admin fields to internal command types
    /// @param correlationIdGeneratorArg supplies monotonic command correlation ids
    /// @param systemConfigServiceArg backs runtime config commands, or `null` to disable them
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
    /// (production wiring shape).
    ///
    /// @param routerArg routes parsed admin commands to the matching engine
    /// @param instrumentResolverArg resolves FIX symbols to instrument ids
    /// @param translatorArg maps FIX admin fields to internal command types
    /// @param correlationIdGeneratorArg supplies monotonic command correlation ids
    /// @param systemConfigServiceArg backs runtime config commands, or `null` to disable them
    /// @param featureSetArg catalog of enabled admin features used to gate inbound MsgTypes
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

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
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
        String msgTypeStr = msgTypeToString(messageType);
        CatalogValue gated = AdminMsgTypeFeatureMap.lookup(msgTypeStr);
        if (gated != null && !featureSet.supports(gated)) {
            sendCatalogBusinessReject(session, msgTypeStr, gated);
            return Action.CONTINUE;
        }

        String operatorId = operatorId(session);
        try {
            if (messageType == MSG_TYPE_SECURITY_STATUS_REQ) {
                handleSecurityStatusRequest(buffer, offset, length, session, operatorId);
            } else if (messageType == MSG_TYPE_USER_REQUEST) {
                handleUserRequest(buffer, offset, length, session, operatorId);
            } else if (messageType == MSG_TYPE_TRADING_SESSION_STATUS_REQ) {
                handleTradingSessionStatusRequest(session, operatorId);
            } else if (messageType == MSG_TYPE_ORDER_MASS_ACTION_REQ) {
                handleMassAction(buffer, offset, length, session, operatorId);
            } else {
                LOG.warn("Unsupported admin MsgType={} on session {}", msgTypeStr, operatorId);
            }
        } catch (final RuntimeException e) {
            LOG.error("admin.fix.handler.failure session={} msgType={}", operatorId, msgTypeStr, e);
        }
        return Action.CONTINUE;
    }

    // --- per-MsgType handlers ---

    private void handleSecurityStatusRequest(final DirectBuffer buffer, final int offset,
                                              final int length, final Session session,
                                              final String operatorId) {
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
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, instrumentId, correlationId)
                .withPrincipal(fixPrincipal(operatorId));
        AdminResponse response = router.route(command, operatorId);
        sendSecurityStatusResponse(session, a.symbol, a.securityTradingStatus, response);
    }

    private void handleUserRequest(final DirectBuffer buffer, final int offset, final int length,
                                    final Session session, final String operatorId) {
        userRequestAcceptor.reset();
        userRequestParser.onMessage(buffer, offset, length);
        UserRequestAcceptor a = userRequestAcceptor;

        int commandType = translator.fromUserRequestType(a.userRequestType);

        if (translator.isConfigCommand(commandType) && systemConfigService != null) {
            handleConfigCommand(commandType, a, session, operatorId);
            return;
        }

        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, -1, correlationId)
                .withPrincipal(fixPrincipal(operatorId))
                .withReason(a.text); // Text(58)
        if (commandType == AdminCommandType.BREACH_RELEASE.wireValue()) {
            // T-0587: the firm and limit in Username(553), as firmId:limit
            AdminFIXTranslator.BreachTarget target = translator.breachRelease(a.username);
            if (target == null) {
                LOG.warn("admin.fix.breach-release.bad-target username={} operator={}", a.username, operatorId);
                sendUserResponse(session, a.userRequestId, a.username, USER_STATUS_OTHER);
                return;
            }
            command.withFirmId(target.firmId()).withParameter(target.limit().wireValue());
        }
        AdminResponse response = router.route(command, operatorId);
        // T-0588: a release queued for the deciding replica (ACCEPTED) is accepted too
        boolean accepted = response.status() == AdminResponseStatus.OK.wireValue()
                || response.status() == AdminResponseStatus.ACCEPTED.wireValue();
        // T-0588: a release queued for the deciding replica, or not queued, says which in UserStatusText (927)
        boolean queuing = response.status() == AdminResponseStatus.ACCEPTED.wireValue()
                || response.status() == AdminResponseStatus.UNAVAILABLE.wireValue();
        sendUserResponse(session, a.userRequestId, a.username,
                accepted ? USER_STATUS_LOGGED_IN : USER_STATUS_OTHER, queuing ? detail(response.payload()) : null);
    }

    private void handleConfigCommand(final int commandType, final UserRequestAcceptor a,
                                      final Session session, final String operatorId) {
        if (systemConfigService == null) {
            return;
        }
        String key = a.username;
        if (key == null || key.isBlank()) {
            LOG.warn("admin.fix.config.missing-key operator={}", operatorId);
            sendUserResponse(session, a.userRequestId, a.username, USER_STATUS_OTHER);
            return;
        }
        String reason = a.text;
        if (reason == null || reason.isBlank()) {
            LOG.warn("admin.fix.config.missing-reason key={} operator={}", key, operatorId);
            sendUserResponse(session, a.userRequestId, a.username, USER_STATUS_OTHER);
            return;
        }
        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(key);
        if (maybeKey.isEmpty()) {
            LOG.warn("admin.fix.config.unknown-key key={} operator={}", key, operatorId);
            sendUserResponse(session, a.userRequestId, a.username, USER_STATUS_OTHER);
            return;
        }
        ConfigKey<?> cfgKey = maybeKey.get();
        Principal principal = fixPrincipal(operatorId);
        try {
            if (commandType == AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()) {
                String valueStr = a.password;
                if (valueStr == null) {
                    LOG.warn("admin.fix.config.missing-value key={}", key);
                    sendUserResponse(session, a.userRequestId, a.username, USER_STATUS_OTHER);
                    return;
                }
                dispatchSet(cfgKey, valueStr, principal, reason)
                        .get(CONFIG_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } else {
                systemConfigService.reset(cfgKey, principal, reason)
                        .get(CONFIG_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
            LOG.info("admin.fix.config.applied key={} by={}", key, operatorId);
            sendUserResponse(session, a.userRequestId, a.username, USER_STATUS_LOGGED_IN);
        } catch (final ExecutionException | TimeoutException | InterruptedException ex) {
            LOG.error("admin.fix.config.failed key={} by={}: {}", key, operatorId, ex.getMessage());
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            sendUserResponse(session, a.userRequestId, a.username, USER_STATUS_OTHER);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<Void> dispatchSet(
            final ConfigKey<?> key, final String valueStr, final Principal principal, final String reason) {
        if (systemConfigService == null) {
            return CompletableFuture.completedFuture(null);
        }
        ConfigKey<T> typedKey = (ConfigKey<T>) key;
        T value = (T) JsonValueCoercer.coerceFromString(typedKey.type(), valueStr);
        return systemConfigService.set(typedKey, value, principal, reason);
    }

    private void handleTradingSessionStatusRequest(final Session session, final String operatorId) {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(
                AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue(), -1, correlationId);
        AdminResponse response = router.route(command, operatorId);
        sendTradingSessionStatusResponse(session, response);
    }

    private void handleMassAction(final DirectBuffer buffer, final int offset, final int length,
                                   final Session session, final String operatorId) {
        massActionAcceptor.reset();
        massActionParser.onMessage(buffer, offset, length);
        MassActionAcceptor a = massActionAcceptor;

        if (a.clOrdId == null) {
            LOG.warn("admin.fix.35=CA missing ClOrdID — rejecting");
            sendMassActionReport(session, "UNKNOWN", '0', 0, MASS_ACTION_RESPONSE_REJECTED,
                    MASS_ACTION_REJECT_REASON_OTHER,
                    "Missing required ClOrdID", null);
            return;
        }
        int commandType;
        try {
            commandType = translator.fromMassActionType(a.massActionType);
        } catch (final UnknownAdminCommandException e) {
            sendMassActionReport(session, a.clOrdId, (char) a.massActionType, a.massActionScope,
                    MASS_ACTION_RESPONSE_REJECTED, 0,
                    "MassActionType=" + a.massActionType + " not supported", null);
            return;
        }
        try {
            translator.fromMassActionScope(a.massActionScope);
        } catch (final UnknownAdminCommandException e) {
            sendMassActionReport(session, a.clOrdId, (char) a.massActionType, a.massActionScope,
                    MASS_ACTION_RESPONSE_REJECTED, 0,
                    "MassActionScope=" + a.massActionScope + " not supported in v1; use scope=7 (AllOrders)",
                    null);
            return;
        }
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, -1, correlationId)
                .withPrincipal(fixPrincipal(operatorId));
        AdminResponse response = router.route(command, operatorId);
        if (response.status() != 0) {
            sendMassActionReport(session, a.clOrdId, (char) a.massActionType, a.massActionScope,
                    MASS_ACTION_RESPONSE_REJECTED, MASS_ACTION_REJECT_REASON_OTHER,
                    "Admin route returned status=" + response.status(), null);
            return;
        }
        sendMassActionReport(session, a.clOrdId, (char) a.massActionType, a.massActionScope,
                MASS_ACTION_RESPONSE_COMPLETED, -1, null, null);
    }

    // --- outbound encoders ---

    private void sendSecurityStatusResponse(final Session session, final @Nullable String symbol,
                                             final int securityTradingStatus, final AdminResponse response) {
        SecurityStatusEncoder enc = new SecurityStatusEncoder();
        // Symbol lives on the Instrument component (FIX 4.4 standard).
        enc.instrument().symbol(symbol == null ? "UNKNOWN" : symbol);
        enc.securityTradingStatus(securityTradingStatus);
        String text = response == null ? null : response.payload();
        if (text != null && !text.isBlank()) {
            enc.text(text);
        }
        trySend(session, enc, "35=f SecurityStatus");
    }

    /// T-0588: the text of a breach release's answer: its `detail` when the payload is the JSON body of a queued
    /// release, else the payload itself (a refusal's text).
    static String detail(final String payload) {
        Matcher matcher = DETAIL.matcher(payload);
        return matcher.find() ? matcher.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : payload;
    }

    private void sendUserResponse(final Session session, final @Nullable String userRequestId,
                                   final @Nullable String username, final int userStatus) {
        sendUserResponse(session, userRequestId, username, userStatus, null);
    }

    private void sendUserResponse(final Session session, final @Nullable String userRequestId,
                                   final @Nullable String username, final int userStatus,
                                   final @Nullable String statusText) {
        UserResponseEncoder enc = new UserResponseEncoder();
        if (statusText != null && !statusText.isBlank()) {
            enc.userStatusText(statusText);
        }
        // UserRequestID (923) is required by FIX 4.4 dict; echo the inbound value or
        // synthesise one when absent.
        enc.userRequestID(userRequestId == null || userRequestId.isBlank()
                ? "ADMIN-" + System.nanoTime() : userRequestId);
        enc.username(username == null ? "" : username);
        enc.userStatus(userStatus);
        trySend(session, enc, "35=BF UserResponse");
    }

    private void sendTradingSessionStatusResponse(final Session session, final AdminResponse response) {
        TradingSessionStatusEncoder enc = new TradingSessionStatusEncoder();
        // TradingSessionID (336) is required by FIX 4.4 dict — use the venue's default session id.
        enc.tradingSessionID("DEFAULT");
        enc.tradSesStatus(TRAD_SES_STATUS_OPEN);
        String text = response == null ? null : response.payload();
        if (text != null && !text.isBlank()) {
            enc.text(text);
        }
        trySend(session, enc, "35=h TradingSessionStatus");
    }

    private void sendMassActionReport(final Session session, final String clOrdId,
                                       final char massActionType, final int massActionScope,
                                       final char massActionResponse, final int rejectReason,
                                       final @Nullable String text, final @Nullable String symbol) {
        OrderMassActionReportEncoder enc = new OrderMassActionReportEncoder();
        enc.clOrdID(clOrdId);
        enc.massActionType(massActionType);
        enc.massActionScope(massActionScope);
        enc.massActionResponse(massActionResponse);
        if (rejectReason >= 0) {
            enc.massActionRejectReason(rejectReason);
        }
        if (symbol != null) {
            enc.symbol(symbol);
        }
        enc.transactTime(utcTimestampBytes());
        if (text != null && !text.isBlank()) {
            enc.text(text);
        }
        trySend(session, enc, "35=BZ OrderMassActionReport");
    }

    private void sendCatalogBusinessReject(final Session session, final String msgType,
                                            final CatalogValue gated) {
        String text = FeatureRejectText.forValue(gated);
        LOG.info("admin.fix.catalog.reject session={} msgType={} feature={}.{} text=\"{}\"",
                operatorId(session), msgType, gated.category(), gated.name(), text);
        BusinessMessageRejectEncoder enc = new BusinessMessageRejectEncoder();
        enc.refMsgType(msgType);
        enc.businessRejectReason(BUSINESS_REJECT_REASON_UNSUPPORTED);
        enc.text(text);
        trySend(session, enc, "35=j BusinessMessageReject");
    }

    private static void trySend(final Session session, final Encoder enc, final String label) {
        try {
            long pos = SessionOutboundWriter.send(session, enc);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on {} rc={} session={}",
                        label, pos, session.compositeKey());
            }
        } catch (final RuntimeException e) {
            LOG.error("Failed to send {} session={}", label, session.compositeKey(), e);
        }
    }

    private byte[] utcTimestampBytes() {
        return LocalDateTime.ofInstant(venueClock.instant(), ZoneOffset.UTC).format(UTC_TS)
                .getBytes(StandardCharsets.US_ASCII);
    }

    // --- helpers ---

    /// Builds an operator identifier from the session's CompID pair.
    static String operatorId(final Session session) {
        CompositeKey ck = session.compositeKey();
        return ck.localCompId() + "/" + ck.remoteCompId();
    }

    /// Converts Artio's long-packed MsgType back into a `String`.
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
        static final int TAG_USER_REQUEST_ID = 923;
        static final int TAG_USER_REQUEST_TYPE = 924;
        static final int TAG_USERNAME = 553;
        static final int TAG_PASSWORD = 554;
        static final int TAG_TEXT = 58;

        @Nullable String userRequestId;
        int userRequestType;
        @Nullable String username;
        @Nullable String password;
        @Nullable String text;

        void reset() {
            userRequestId = null;
            userRequestType = 0;
            username = null;
            password = null;
            text = null;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            switch (tag) {
                case TAG_USER_REQUEST_ID -> userRequestId = readString(buffer, offset, length);
                case TAG_USER_REQUEST_TYPE -> userRequestType = readInt(buffer, offset, length);
                case TAG_USERNAME -> username = readString(buffer, offset, length);
                case TAG_PASSWORD -> password = readString(buffer, offset, length);
                case TAG_TEXT -> text = readString(buffer, offset, length);
                default -> { /* ignored */ }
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

    /// Common boilerplate for [OtfMessageAcceptor] implementations.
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

    /// T-0192: the actor of a FIX admin command — the admin session's CompIDs — for the audit record.
    private static Principal fixPrincipal(final String operatorId) {
        return new Principal(operatorId, Set.of("VENUE_OPERATOR"), "fix:" + operatorId);
    }
}
