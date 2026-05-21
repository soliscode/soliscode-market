package com.soliscode.market.admin.fix;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.AdminCorrelationIdGenerator;
import com.soliscode.market.admin.AdminInstrumentResolver;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.admin.config.JsonValueCoercer;
import com.soliscode.market.admin.features.AdminMsgTypeFeatureMap;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.MarketFeatureSet;

import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.MessageCracker;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.UnsupportedMessageType;
import quickfix.field.BusinessRejectReason;
import quickfix.field.ClOrdID;
import quickfix.field.MassActionScope;
import quickfix.field.MassActionType;
import quickfix.field.MsgSeqNum;
import quickfix.field.MsgType;
import quickfix.field.Password;
import quickfix.field.RefMsgType;
import quickfix.field.RefSeqNum;
import quickfix.field.SecurityTradingStatus;
import quickfix.field.SubscriptionRequestType;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TradSesStatus;
import quickfix.field.UserRequestType;
import quickfix.field.UserStatus;
import quickfix.field.Username;
import quickfix.fix44.BusinessMessageReject;
import quickfix.fix44.SecurityStatus;
import quickfix.fix44.SecurityStatusRequest;
import quickfix.fix44.TradingSessionStatus;
import quickfix.fix44.TradingSessionStatusRequest;
import quickfix.fix44.UserRequest;
import quickfix.fix44.UserResponse;

/// QuickFIX/J MessageCracker subclass; handles SecurityStatusRequest (35=e),
/// UserRequest (35=BE), and TradingSessionStatusRequest (35=g) messages from
/// admin FIX sessions; translates them to AdminCommand and routes via AdminCommandRouter.
///
/// Phase 6: vendor UserRequestType 12 (SET_CONFIG) and 13 (RESET_CONFIG) route
/// directly to `SystemConfigService` when one is injected. Key is carried in
/// FIX tag 553 (Username), value in tag 554 (Password) for SET, reason in tag 58
/// (Text). The optional `SystemConfigService` reference is null when the FIX
/// handler is instantiated without config-service wiring (backwards-compatible).
///
/// Thread safety: single-threaded per QFJ session thread; QFJ guarantees
/// message delivery on the session's own thread.
///
/// This class carries no Spring annotations.
public class AdminFIXHandler extends MessageCracker {

    private static final Logger log = LoggerFactory.getLogger(AdminFIXHandler.class);
    private static final long CONFIG_TIMEOUT_MS = 5_000L;

    private final AdminCommandRouter router;
    private final AdminInstrumentResolver instrumentResolver;
    private final AdminFIXTranslator translator;
    private final AdminCorrelationIdGenerator correlationIdGenerator;
    private final @Nullable SystemConfigService systemConfigService;
    private final MarketFeatureSet featureSet;
    private final OrderMassActionReportBuilder massActionReportBuilder
            = new OrderMassActionReportBuilder();

    /// Creates the FIX handler without config-service support
    /// (backward-compatible). Uses [MarketFeatureSet#empty]
    /// as the catalog — `35=CA` is treated as catalog-disabled and
    /// rejected with `BusinessRejectReason=3` per Feature 034.
    ///
    /// @param routerArg routes admin commands to target transports
    /// @param instrumentResolverArg resolves instrument symbols to IDs
    /// @param translatorArg translates FIX field values to admin command types
    /// @param correlationIdGeneratorArg generates correlation IDs
    public AdminFIXHandler(
            final AdminCommandRouter routerArg,
            final AdminInstrumentResolver instrumentResolverArg,
            final AdminFIXTranslator translatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg) {
        this(routerArg, instrumentResolverArg, translatorArg, correlationIdGeneratorArg, null,
                MarketFeatureSet.empty());
    }

    /// Creates the FIX handler with config-service support (Phase 6).
    /// Uses [MarketFeatureSet#empty]
    /// as the catalog — see [#AdminFIXHandler(AdminCommandRouter,
    /// AdminInstrumentResolver, AdminFIXTranslator,
    /// AdminCorrelationIdGenerator)] note. Use the
    /// [#AdminFIXHandler(AdminCommandRouter, AdminInstrumentResolver,
    /// AdminFIXTranslator, AdminCorrelationIdGenerator,
    /// SystemConfigService,
    /// MarketFeatureSet)]
    /// constructor in production wiring to pass the resolved catalog.
    ///
    /// @param routerArg routes admin commands to target transports
    /// @param instrumentResolverArg resolves instrument symbols to IDs
    /// @param translatorArg translates FIX field values to admin command types
    /// @param correlationIdGeneratorArg generates correlation IDs
    /// @param systemConfigServiceArg config service for SET/RESET commands, or null
    public AdminFIXHandler(
            final AdminCommandRouter routerArg,
            final AdminInstrumentResolver instrumentResolverArg,
            final AdminFIXTranslator translatorArg,
            final AdminCorrelationIdGenerator correlationIdGeneratorArg,
            final @Nullable SystemConfigService systemConfigServiceArg) {
        this(routerArg, instrumentResolverArg, translatorArg, correlationIdGeneratorArg, systemConfigServiceArg,
                MarketFeatureSet.empty());
    }

    /// Creates the FIX handler with config-service and feature-catalog
    /// support. Production wiring uses this constructor with the
    /// resolved [MarketFeatureSet]
    /// bean so the admin-port MsgType gate (Feature 034) emits the
    /// canonical `BusinessRejectReason=3` with the catalog-vocabulary
    /// `Text (58)` for any catalog-disabled admin MsgType.
    ///
    /// @param routerArg routes admin commands to target transports
    /// @param instrumentResolverArg resolves instrument symbols to IDs
    /// @param translatorArg translates FIX field values to admin command types
    /// @param correlationIdGeneratorArg generates correlation IDs
    /// @param systemConfigServiceArg config service for SET/RESET commands, or null
    /// @param featureSetArg venue feature catalog used to gate the admin
    ///                   MsgTypes that map to catalog values via
    ///                   [com.soliscode.market.admin.features.AdminMsgTypeFeatureMap]
    public AdminFIXHandler(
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

    /// Handles SecurityStatusRequest (35=e).
    /// Translates SecurityTradingStatus field to AdminCommandType.
    /// Dispatches to router and sends SecurityStatus (35=f) response.
    ///
    /// @param message the inbound SecurityStatusRequest
    /// @param sessionId the QFJ session that sent the message
    /// @throws FieldNotFound if a required FIX field is missing
    public void onMessage(final SecurityStatusRequest message, final SessionID sessionId)
            throws FieldNotFound {
        int securityTradingStatus = message.getInt(SecurityTradingStatus.FIELD);
        int subscriptionRequestType = message.isSetField(SubscriptionRequestType.FIELD)
            ? message.getChar(SubscriptionRequestType.FIELD) : 0;

        String symbol = message.isSetField(Symbol.FIELD)
            ? message.getString(Symbol.FIELD) : null;
        int instrumentId = -1;
        if (symbol != null && instrumentResolver.isKnownSymbol(symbol)) {
            instrumentId = instrumentResolver.resolveSymbol(symbol);
        }

        long correlationId = correlationIdGenerator.next();
        int commandType = translator.fromSecurityTradingStatus(securityTradingStatus, subscriptionRequestType);
        String operatorId = buildOperatorId(sessionId);

        SimpleAdminCommand command = new SimpleAdminCommand(commandType, instrumentId, correlationId);
        AdminResponse response = router.route(command, operatorId);
        sendSecurityStatusResponse(sessionId, message, response, securityTradingStatus);
    }

    /// Handles UserRequest (35=BE).
    /// Translates UserRequestType field to AdminCommandType.
    /// Vendor types 12 (SET_CONFIG) and 13 (RESET_CONFIG) dispatch to
    /// `SystemConfigService` when injected; all others route via `AdminCommandRouter`.
    ///
    /// @param message the inbound UserRequest
    /// @param sessionId the QFJ session that sent the message
    /// @throws FieldNotFound if a required FIX field is missing
    public void onMessage(final UserRequest message, final SessionID sessionId)
            throws FieldNotFound {
        int userRequestType = message.getInt(UserRequestType.FIELD);
        int commandType = translator.fromUserRequestType(userRequestType);
        String operatorId = buildOperatorId(sessionId);

        if (translator.isConfigCommand(commandType) && systemConfigService != null) {
            handleConfigCommand(commandType, message, sessionId, operatorId);
            return;
        }

        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, -1, correlationId);
        AdminResponse response = router.route(command, operatorId);
        sendUserResponse(sessionId, message, response);
    }

    private void handleConfigCommand(final int commandType, final UserRequest message,
                                     final SessionID sessionId, final String operatorId) {
        if (systemConfigService == null) {
            return;
        }
        String key = null;
        try {
            key = message.isSetField(Username.FIELD)
                    ? message.getString(Username.FIELD) : null;
        } catch (FieldNotFound ignored) { /* checked via isSetField */ }

        if (key == null || key.isBlank()) {
            log.warn("admin.fix.config.missing-key sessionId={}", sessionId);
            sendUserResponseStatus(sessionId, message, 7); // 7 = UserStatus.OTHER
            return;
        }
        String reason = null;
        try {
            reason = message.isSetField(Text.FIELD)
                    ? message.getString(Text.FIELD) : null;
        } catch (FieldNotFound ignored) { /* checked via isSetField */ }

        if (reason == null || reason.isBlank()) {
            log.warn("admin.fix.config.missing-reason key={} sessionId={}", key, sessionId);
            sendUserResponseStatus(sessionId, message, 7);
            return;
        }

        Optional<ConfigKey<?>> maybeKey = systemConfigService.catalog().find(key);
        if (maybeKey.isEmpty()) {
            log.warn("admin.fix.config.unknown-key key={} sessionId={}", key, sessionId);
            sendUserResponseStatus(sessionId, message, 7);
            return;
        }
        ConfigKey<?> cfgKey = maybeKey.get();
        Principal principal = new Principal(operatorId, Set.of("VENUE_OPERATOR"), "fix:" + sessionId);
        try {
            if (commandType == AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()) {
                String valueStr = null;
                try {
                    valueStr = message.isSetField(Password.FIELD)
                            ? message.getString(Password.FIELD) : null;
                } catch (FieldNotFound ignored) { /* checked via isSetField */ }
                if (valueStr == null) {
                    log.warn("admin.fix.config.missing-value key={}", key);
                    sendUserResponseStatus(sessionId, message, 7);
                    return;
                }
                dispatchSet(cfgKey, valueStr, principal, reason)
                        .get(CONFIG_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } else {
                systemConfigService.reset(cfgKey, principal, reason)
                        .get(CONFIG_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            }
            log.info("admin.fix.config.applied key={} by={}", key, operatorId);
            sendUserResponseStatus(sessionId, message, 1); // 1 = Logged In (success)
        } catch (ExecutionException | TimeoutException | InterruptedException ex) {
            log.error("admin.fix.config.failed key={} by={}: {}", key, operatorId,
                    ex.getMessage());
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            sendUserResponseStatus(sessionId, message, 7);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> CompletableFuture<Void> dispatchSet(
            final ConfigKey<?> key, final String valueStr, final Principal principal, final String reason) {
        if (systemConfigService == null) {
            return CompletableFuture.completedFuture(null);
        }
        ConfigKey<T> typedKey = (ConfigKey<T>) key;
        T value = (T) JsonValueCoercer.coerceFromString(
                typedKey.type(), valueStr);
        return systemConfigService.set(typedKey, value, principal, reason);
    }

    /// Handles TradingSessionStatusRequest (35=g) for system-health queries.
    /// Returns TradingSessionStatus (35=h) response.
    ///
    /// @param message the inbound TradingSessionStatusRequest
    /// @param sessionId the QFJ session that sent the message
    /// @throws FieldNotFound if a required FIX field is missing
    public void onMessage(final TradingSessionStatusRequest message, final SessionID sessionId)
            throws FieldNotFound {
        long correlationId = correlationIdGenerator.next();
        SimpleAdminCommand command = new SimpleAdminCommand(
            AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue(), -1, correlationId);
        String operatorId = buildOperatorId(sessionId);
        AdminResponse response = router.route(command, operatorId);
        sendTradingSessionStatusResponse(sessionId, message, response);
    }

    /// Catch-all overload invoked by QFJ's [MessageCracker] when no
    /// type-specific `onMessage(...)` overload matches the inbound
    /// message. Used to handle FIX 4.4 SP1+ messages that lack a QFJ
    /// 4.4 message class — currently `OrderMassActionRequest (35=CA)`,
    /// per T-0029.
    ///
    /// Other unknown MsgTypes propagate up as `UnsupportedMessageType`,
    /// preserving QFJ's default behaviour of replying with
    /// `BusinessMessageReject (35=j) BusinessRejectReason=3`.
    ///
    /// @param message the inbound message
    /// @param sessionId the QFJ session that sent the message
    /// @throws UnsupportedMessageType when the MsgType is not one we handle
    /// @throws FieldNotFound when expected fields are missing on a
    ///         recognised MsgType
    @Override
    public void onMessage(final Message message, final SessionID sessionId)
            throws UnsupportedMessageType, FieldNotFound {
        String msgType;
        try {
            msgType = message.getHeader().getString(MsgType.FIELD);
        } catch (FieldNotFound e) {
            throw new UnsupportedMessageType();
        }

        // Feature 034 catalog gate: if the inbound MsgType maps to a
        // catalog value that is disabled in the resolved feature set,
        // emit a BusinessMessageReject (35=j) with the canonical
        // `BusinessRejectReason=3` and the FeatureRejectText vocabulary
        // — operators can grep their `market.features` config for the
        // disabled feature directly. Catalog-allowed messages fall
        // through to the dispatcher below.
        CatalogValue gated =
                AdminMsgTypeFeatureMap.lookup(msgType);
        if (gated != null && !featureSet.supports(gated)) {
            sendCatalogBusinessReject(sessionId, message, msgType, gated);
            return;
        }

        if ("CA".equals(msgType)) {
            handleMassAction(message, sessionId);
            return;
        }
        // Genuinely unknown MsgType — let QFJ emit the default reject.
        throw new UnsupportedMessageType();
    }

    /// Sends a `BusinessMessageReject (35=j)` with `BusinessRejectReason=3
    /// (UnsupportedMessageType)` carrying the Feature 034
    /// catalog-vocabulary `Text (58)`. Echoes `RefMsgType (372)` and
    /// `RefSeqNum (45)` per FIX 4.4 §4 best-effort.
    private void sendCatalogBusinessReject(final SessionID sessionId, final Message original,
                                            final String msgType,
                                            final CatalogValue gated) {
        String text = FeatureRejectText.forValue(gated);
        log.info("admin.fix.catalog.reject sessionId={} msgType={} feature={}.{} text=\"{}\"",
                sessionId, msgType, gated.category(), gated.name(), text);
        BusinessMessageReject reject = new BusinessMessageReject();
        reject.set(new RefMsgType(msgType));
        reject.set(new BusinessRejectReason(
                BusinessRejectReason.UNSUPPORTED_MESSAGE_TYPE));
        reject.set(new Text(text));
        try {
            int seqNum = original.getHeader().getInt(MsgSeqNum.FIELD);
            reject.set(new RefSeqNum(seqNum));
        } catch (FieldNotFound ignored) {
            // not fatal
        }
        try {
            Session.sendToTarget(reject, sessionId);
        } catch (Exception e) {
            log.error("Failed to send admin BusinessMessageReject", e);
        }
    }

    /// Handles `OrderMassActionRequest (35=CA)` per FIX 4.4 SP1+ §6.5c.
    ///
    /// Maps `MassActionType (1373)` → existing
    /// [com.soliscode.market.api.AdminCommandType] kill-switch /
    /// suspend / unsuspend command via [AdminFIXTranslator]. Routes
    /// the resulting command through the same [AdminCommandRouter]
    /// path used by 35=BE UserRequest, then emits an
    /// `OrderMassActionReport (35=BZ)` ack or reject to the
    /// originating admin session.
    ///
    /// Validation:
    /// - Missing `ClOrdID (11)` → reject `MassActionRejectReason=99`.
    /// - Unsupported `MassActionType` value → reject
    ///   `MassActionRejectReason=0 (MassActionNotSupported)`.
    /// - Unsupported `MassActionScope (1374)` value (only `7
    ///   (AllOrders)` supported in v1) → reject
    ///   `MassActionRejectReason=0`.
    private void handleMassAction(final Message message, final SessionID sessionId) {
        String clOrdId;
        char massActionType;
        int massActionScope;
        try {
            clOrdId = message.getString(ClOrdID.FIELD);
            massActionType = message.getChar(MassActionType.FIELD);
            massActionScope = message.getInt(MassActionScope.FIELD);
        } catch (FieldNotFound e) {
            log.warn("OrderMassActionRequest missing required field: {}", e.getMessage());
            // Without ClOrdID we can't echo it; skip the reject build —
            // QFJ will not fall through to UnsupportedMessageType here
            // because we caught it above. Instead emit a partially
            // populated reject with a placeholder ClOrdID="UNKNOWN".
            sendMassActionReject(sessionId, "UNKNOWN", '0', 0,
                    OrderMassActionReportBuilder.REJECT_OTHER,
                    "Missing required field: " + e.getMessage(), null);
            return;
        }

        @Nullable String symbol = null;
        try {
            if (message.isSetField(Symbol.FIELD)) {
                symbol = message.getString(Symbol.FIELD);
            }
        } catch (FieldNotFound ignored) {
            // checked via isSetField; not reachable
        }

        // Map MassActionType → AdminCommandType. Unmapped values are
        // rejected with MassActionRejectReason=0 per FIX 4.4 SP1+.
        int commandType;
        try {
            commandType = translator.fromMassActionType(massActionType);
        } catch (UnknownAdminCommandException e) {
            sendMassActionReject(sessionId, clOrdId, massActionType, massActionScope,
                    OrderMassActionReportBuilder.REJECT_NOT_SUPPORTED,
                    "MassActionType=" + massActionType + " not supported", symbol);
            return;
        }

        // Validate scope. v1 supports scope=7 (AllOrders) only.
        try {
            translator.fromMassActionScope(massActionScope);
        } catch (UnknownAdminCommandException e) {
            sendMassActionReject(sessionId, clOrdId, massActionType, massActionScope,
                    OrderMassActionReportBuilder.REJECT_NOT_SUPPORTED,
                    "MassActionScope=" + massActionScope + " not supported in v1; "
                            + "use scope=7 (AllOrders)", symbol);
            return;
        }

        long correlationId = correlationIdGenerator.next();
        String operatorId = buildOperatorId(sessionId);
        SimpleAdminCommand command = new SimpleAdminCommand(commandType, -1, correlationId);
        AdminResponse response = router.route(command, operatorId);

        char massActionResponse = response.status() == 0
                ? OrderMassActionReportBuilder.RESPONSE_COMPLETED
                : OrderMassActionReportBuilder.RESPONSE_REJECTED;
        if (massActionResponse == OrderMassActionReportBuilder.RESPONSE_REJECTED) {
            sendMassActionReject(sessionId, clOrdId, massActionType, massActionScope,
                    OrderMassActionReportBuilder.REJECT_OTHER,
                    "Admin route returned status=" + response.status(), symbol);
            return;
        }

        Message ack = massActionReportBuilder.buildAck(
                clOrdId, massActionType, massActionScope, massActionResponse, symbol);
        try {
            Session.sendToTarget(ack, sessionId);
        } catch (Exception e) {
            log.error("Failed to send OrderMassActionReport ack", e);
        }
    }

    // MassActionResponse / MassActionRejectReason reserved when reject reason expands.
    @SuppressWarnings("UnusedVariable")
    private void sendMassActionReject(final SessionID sessionId, final String clOrdId,
                                       final char massActionType, final int massActionScope,
                                       final int rejectReason, final String text,
                                       final @Nullable String symbol) {
        Message reject = massActionReportBuilder.buildReject(
                clOrdId, massActionType, massActionScope, rejectReason, text, symbol);
        try {
            Session.sendToTarget(reject, sessionId);
        } catch (Exception e) {
            log.error("Failed to send OrderMassActionReport reject", e);
        }
    }

    private String buildOperatorId(final SessionID sessionId) {
        return sessionId.getSenderCompID() + "@" + sessionId.getTargetCompID();
    }

    @SuppressWarnings("UnusedVariable") // response reserved for future status-propagation
    private void sendSecurityStatusResponse(final SessionID sessionId, final SecurityStatusRequest request,
                                             final AdminResponse response, final int securityTradingStatus) {
        try {
            SecurityStatus reply = new SecurityStatus();
            if (request.isSetField(Symbol.FIELD)) {
                reply.set(new Symbol(request.getString(Symbol.FIELD)));
            }
            reply.set(new SecurityTradingStatus(securityTradingStatus));
            Session.sendToTarget(reply, sessionId);
        } catch (Exception e) {
            log.error("Failed to send SecurityStatus response: {}", e.getMessage());
        }
    }

    private void sendUserResponse(final SessionID sessionId, final UserRequest request, final AdminResponse response) {
        sendUserResponseStatus(sessionId, request, response.status() == 0 ? 1 : 7);
    }

    private void sendUserResponseStatus(final SessionID sessionId, final UserRequest request, final int userStatus) {
        try {
            UserResponse reply = new UserResponse();
            if (request.isSetField(Username.FIELD)) {
                reply.set(new Username(request.getString(Username.FIELD)));
            }
            reply.set(new UserStatus(userStatus));
            Session.sendToTarget(reply, sessionId);
        } catch (Exception e) {
            log.error("Failed to send UserResponse: {}", e.getMessage());
        }
    }

    @SuppressWarnings("UnusedVariable") // request/response reserved for future per-session status detail
    private void sendTradingSessionStatusResponse(final SessionID sessionId,
                                                   final TradingSessionStatusRequest request,
                                                   final AdminResponse response) {
        try {
            TradingSessionStatus reply = new TradingSessionStatus();
            reply.set(new TradSesStatus(1)); // open
            Session.sendToTarget(reply, sessionId);
        } catch (Exception e) {
            log.error("Failed to send TradingSessionStatus response: {}", e.getMessage());
        }
    }
}
