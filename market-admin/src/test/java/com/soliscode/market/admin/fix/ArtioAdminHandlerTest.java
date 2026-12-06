/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.fix;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.AdminCorrelationIdGenerator;
import com.soliscode.market.admin.AdminInstrumentResolver;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.admin.SimpleAdminResponse;
import com.soliscode.market.admin.artiogen.builder.SecurityStatusEncoder;
import com.soliscode.market.admin.artiogen.builder.UserResponseEncoder;
import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;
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
import com.soliscode.market.refdata.InMemorySystemConfigService;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Mockito-driven coverage of [ArtioAdminHandler]'s SessionAcquireHandler +
/// SessionHandler dispatch, MsgType demux, feature-catalog gate, and
/// inbound tag parsing via [OtfParser]. Outbound encoding is deferred
/// to slice 4, so the assertions stop at "command routed through
/// `AdminCommandRouter`".
@Tag("unit")
class ArtioAdminHandlerTest {

    // Long-packed MsgTypes (little-endian char bytes — matches the
    // private constants inside ArtioAdminHandler).
    private static final long MSG_TYPE_SECURITY_STATUS_REQ        = 'e';
    private static final long MSG_TYPE_TRADING_SESSION_STATUS_REQ = 'g';
    private static final long MSG_TYPE_USER_REQUEST               = ('B' | ((long) 'E' << 8));
    private static final long MSG_TYPE_ORDER_MASS_ACTION_REQ      = ('C' | ((long) 'A' << 8));

    // UserRequestType (924) values the translator maps to the typed config commands.
    private static final int USER_REQUEST_UPDATE = 12;
    private static final int USER_REQUEST_RESET = 13;

    private static final ConfigKey<Long> LIVE_KEY = new ConfigKey<>(
            "test.live.key", Long.class, 42L,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    private static final ConfigKey<Long> IMMUTABLE_KEY = new ConfigKey<>(
            "test.immutable.key", Long.class, 7L,
            Mutability.IMMUTABLE, TakesEffect.IMMEDIATE,
            ConfigRole.VENUE_OPERATOR, Validator.alwaysValid());

    @SuppressWarnings("NullAway")
    private AdminCommandRouter router;
    @SuppressWarnings("NullAway")
    private AdminInstrumentResolver instrumentResolver;
    @SuppressWarnings("NullAway")
    private AdminFIXTranslator translator;
    @SuppressWarnings("NullAway")
    private AdminCorrelationIdGenerator correlationIdGenerator;
    @SuppressWarnings("NullAway")
    private ArtioAdminHandler handler;
    @SuppressWarnings("NullAway")
    private Session session;

    @BeforeEach
    void setUp() {
        router = mock(AdminCommandRouter.class);
        instrumentResolver = mock(AdminInstrumentResolver.class);
        translator = mock(AdminFIXTranslator.class);
        correlationIdGenerator = mock(AdminCorrelationIdGenerator.class);
        handler = new ArtioAdminHandler(router, instrumentResolver, translator, correlationIdGenerator);

        when(correlationIdGenerator.next()).thenReturn(1L);
        when(router.route(any(), anyString())).thenReturn(SimpleAdminResponse.ok(1L, 0L));
        when(translator.isConfigCommand(anyInt())).thenReturn(false);

        session = mockSession("MARKET", "ADMIN1");
    }

    // ------------------------------------------------------------------
    // Constructor surface
    // ------------------------------------------------------------------

    @Test
    @DisplayName("constructor four arg defaults feature catalog and config service")
    void constructorFourArgDefaultsFeatureCatalogAndConfigService() {
        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator, correlationIdGenerator);
        assertThat(h).isNotNull();
    }

    @Test
    @DisplayName("constructor five arg accepts config service")
    void constructorFiveArgAcceptsConfigService() {
        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, /* systemConfigService */ null);
        assertThat(h).isNotNull();
    }

    @Test
    @DisplayName("constructor six arg accepts feature catalog")
    void constructorSixArgAcceptsFeatureCatalog() {
        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, null, MarketFeatureSet.empty());
        assertThat(h).isNotNull();
    }

    // ------------------------------------------------------------------
    // SessionAcquireHandler / SessionHandler lifecycle
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on session acquired returns this as session handler")
    void onSessionAcquiredReturnsThisAsSessionHandler() {
        SessionHandler acquired = handler.onSessionAcquired(session, mock(SessionAcquiredInfo.class));
        assertThat(acquired).isSameAs(handler);
    }

    @Test
    @DisplayName("on session start logs operator does not throw")
    void onSessionStartLogsOperatorDoesNotThrow() {
        handler.onSessionStart(session);
        // Pure log path — nothing to assert beyond no exception.
    }

    @Test
    @DisplayName("on disconnect returns continue")
    void onDisconnectReturnsContinue() {
        Action result = handler.onDisconnect(/* libraryId */ 0, session, DisconnectReason.LOGOUT);
        assertThat(result).isEqualTo(Action.CONTINUE);
    }

    @Test
    @DisplayName("on timeout no op")
    void onTimeoutNoOp() {
        handler.onTimeout(0, session);
    }

    @Test
    @DisplayName("on slow status slow logs warn does not throw")
    void onSlowStatusSlowLogsWarnDoesNotThrow() {
        handler.onSlowStatus(0, session, /* slow */ true);
        handler.onSlowStatus(0, session, /* slow */ false);
    }

    // ------------------------------------------------------------------
    // MsgType demux — 35=g TradingSessionStatusRequest (no body parse)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on message trading session status request routes query system health")
    void onMessageTradingSessionStatusRequestRoutesQuerySystemHealth() {
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=12|35=g|10=000|");
        Action a = handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_TRADING_SESSION_STATUS_REQ, 0L, 0L, mock(OnMessageInfo.class));

        assertThat(a).isEqualTo(Action.CONTINUE);
        SimpleAdminCommand cmd = captureRoutedCommand();
        assertThat(cmd.commandType()).isEqualTo(AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue());
    }

    // ------------------------------------------------------------------
    // MsgType demux — 35=e SecurityStatusRequest
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on message security status request known symbol routes halt instrument")
    void onMessageSecurityStatusRequestKnownSymbolRoutesHaltInstrument() {
        when(translator.fromSecurityTradingStatus(anyInt(), anyInt()))
                .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());
        when(instrumentResolver.isKnownSymbol("AAPL")).thenReturn(true);
        when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(7);

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=e|55=AAPL|263=1|326=2|10=000|");
        Action a = handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_SECURITY_STATUS_REQ, 0L, 0L, mock(OnMessageInfo.class));

        assertThat(a).isEqualTo(Action.CONTINUE);
        SimpleAdminCommand cmd = captureRoutedCommand();
        assertThat(cmd.commandType()).isEqualTo(AdminCommandType.HALT_INSTRUMENT.wireValue());
        assertThat(cmd.instrumentId()).isEqualTo(7);
    }

    @Test
    @DisplayName("on message security status request unknown symbol instrument id minus one")
    void onMessageSecurityStatusRequestUnknownSymbolInstrumentIdMinusOne() {
        when(translator.fromSecurityTradingStatus(anyInt(), anyInt()))
                .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());
        when(instrumentResolver.isKnownSymbol(anyString())).thenReturn(false);

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=e|55=XXXX|263=1|326=2|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_SECURITY_STATUS_REQ, 0L, 0L, mock(OnMessageInfo.class));

        SimpleAdminCommand cmd = captureRoutedCommand();
        assertThat(cmd.instrumentId()).isEqualTo(-1);
    }

    // ------------------------------------------------------------------
    // MsgType demux — 35=BE UserRequest
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on message user request kill switch routes command")
    void onMessageUserRequestKillSwitchRoutesCommand() {
        when(translator.fromUserRequestType(4))
                .thenReturn(AdminCommandType.KILL_SWITCH_SESSION.wireValue());

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=20|35=BE|924=4|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_USER_REQUEST, 0L, 0L, mock(OnMessageInfo.class));

        SimpleAdminCommand cmd = captureRoutedCommand();
        assertThat(cmd.commandType()).isEqualTo(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
    }

    @Test
    @DisplayName("on message user request config command without system config service falls through to router")
    void onMessageUserRequestConfigCommandWithoutSystemConfigServiceFallsThroughToRouter() {
        // When no SystemConfigService is wired, the handler falls through
        // to AdminCommandRouter (matches the QFJ AdminFIXHandler semantics).
        when(translator.fromUserRequestType(12))
                .thenReturn(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
        when(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
                .thenReturn(true);

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=21|35=BE|924=12|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_USER_REQUEST, 0L, 0L, mock(OnMessageInfo.class));

        SimpleAdminCommand cmd = captureRoutedCommand();
        assertThat(cmd.commandType()).isEqualTo(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
    }

    @Test
    @DisplayName("T-0587: a breach release routes its firm and limit from Username, and one without is not routed")
    void onMessageUserRequestBreachReleaseRoutesItsFirmAndLimit() {
        when(translator.fromUserRequestType(14)).thenReturn(AdminCommandType.BREACH_RELEASE.wireValue());
        when(translator.breachRelease("7:2")).thenReturn(
                new AdminFIXTranslator.BreachTarget(7, BreachLimit.FIRM_RESTING_ORDERS));

        UnsafeBuffer bad = fixBytes("8=FIX.4.4|9=30|35=BE|923=REQ-2|924=14|553=junk|10=000|");
        handler.onMessage(bad, 0, bad.capacity(), 0, session, 0,
                MSG_TYPE_USER_REQUEST, 0L, 0L, mock(OnMessageInfo.class));
        verify(router, never()).route(any(), any());

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=BE|923=REQ-3|924=14|553=7:2|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_USER_REQUEST, 0L, 0L, mock(OnMessageInfo.class));

        SimpleAdminCommand cmd = captureRoutedCommand();
        assertThat(cmd.commandType()).isEqualTo(AdminCommandType.BREACH_RELEASE.wireValue());
        assertThat(cmd.firmId()).isEqualTo(7);
        assertThat(cmd.parameter()).isEqualTo(BreachLimit.FIRM_RESTING_ORDERS.wireValue());
    }

    @Test
    @DisplayName("T-0588: a release queued for the deciding replica is answered accepted (UserStatus 1); one not "
            + "queued, 7")
    void aQueuedBreachReleaseIsAccepted() {
        when(translator.fromUserRequestType(14)).thenReturn(AdminCommandType.BREACH_RELEASE.wireValue());
        when(translator.breachRelease("7:2")).thenReturn(
                new AdminFIXTranslator.BreachTarget(7, BreachLimit.FIRM_RESTING_ORDERS));
        ArgumentCaptor<uk.co.real_logic.artio.builder.Encoder> sent =
                ArgumentCaptor.forClass(uk.co.real_logic.artio.builder.Encoder.class);

        when(router.route(any(), anyString())).thenReturn(new SimpleAdminResponse(
                AdminResponseStatus.ACCEPTED.wireValue(), 1L, 0L,
                "{\"firmId\":7,\"limit\":\"FIRM_RESTING_ORDERS\",\"detail\":\"queued for shard 0; the deciding "
                        + "replica applies it\"}"));
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=BE|923=REQ-4|924=14|553=7:2|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0, MSG_TYPE_USER_REQUEST, 0L, 0L,
                mock(OnMessageInfo.class));
        when(router.route(any(), anyString())).thenReturn(new SimpleAdminResponse(
                AdminResponseStatus.UNAVAILABLE.wireValue(), 1L, 0L, "not queued"));
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0, MSG_TYPE_USER_REQUEST, 0L, 0L,
                mock(OnMessageInfo.class));

        verify(session, org.mockito.Mockito.times(2)).trySend(sent.capture());
        assertThat(sent.getAllValues()).extracting(e -> ((UserResponseEncoder) e).userStatus()).containsExactly(1, 7);
        assertThat(sent.getAllValues()).extracting(e -> ((UserResponseEncoder) e).userStatusTextAsString())
                .as("UserStatusText says queued or not").containsExactly(
                        "queued for shard 0; the deciding replica applies it", "not queued");
        assertThat(ArtioAdminHandler.detail("{\"detail\":\"a \\\"quoted\\\" one\"}")).isEqualTo("a \"quoted\" one");
    }

    // ------------------------------------------------------------------
    // MsgType demux — 35=CA OrderMassActionRequest
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on message mass action routes command")
    void onMessageMassActionRoutesCommand() {
        when(translator.fromMassActionType(3))
                .thenReturn(AdminCommandType.SUSPEND_PARTICIPANT.wireValue());

        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, null, featureSetWithMassAction());
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=CA|11=MA-001|1373=3|1374=1|10=000|");
        h.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_ORDER_MASS_ACTION_REQ, 0L, 0L, mock(OnMessageInfo.class));

        SimpleAdminCommand cmd = captureRoutedCommand();
        assertThat(cmd.commandType()).isEqualTo(AdminCommandType.SUSPEND_PARTICIPANT.wireValue());
    }

    @Test
    @DisplayName("on message mass action missing cl ord id does not route")
    void onMessageMassActionMissingClOrdIdDoesNotRoute() {
        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, null, featureSetWithMassAction());
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=20|35=CA|1373=3|1374=1|10=000|");
        h.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_ORDER_MASS_ACTION_REQ, 0L, 0L, mock(OnMessageInfo.class));

        verify(router, never()).route(any(), anyString());
    }

    @Test
    @DisplayName("on message mass action feature gate rejects does not route")
    void onMessageMassActionFeatureGateRejectsDoesNotRoute() {
        // Default handler uses MarketFeatureSet.empty() — MASS_ACTION
        // not supported, so 35=CA is rejected before dispatch.
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=CA|11=MA-001|1373=3|1374=1|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_ORDER_MASS_ACTION_REQ, 0L, 0L, mock(OnMessageInfo.class));

        verify(router, never()).route(any(), anyString());
    }

    // ------------------------------------------------------------------
    // Unsupported MsgType — silently logged
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on message unknown msg type does not route")
    void onMessageUnknownMsgTypeDoesNotRoute() {
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=10|35=Z|10=000|");
        Action a = handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                'Z', 0L, 0L, mock(OnMessageInfo.class));

        assertThat(a).isEqualTo(Action.CONTINUE);
        verify(router, never()).route(any(), anyString());
    }

    // ------------------------------------------------------------------
    // Static helpers
    // ------------------------------------------------------------------

    @Test
    @DisplayName("msg type to string single char msg type")
    void msgTypeToStringSingleCharMsgType() {
        assertThat(ArtioAdminHandler.msgTypeToString('e')).isEqualTo("e");
        assertThat(ArtioAdminHandler.msgTypeToString('g')).isEqualTo("g");
    }

    @Test
    @DisplayName("msg type to string two char msg type")
    void msgTypeToStringTwoCharMsgType() {
        long be = 'B' | ((long) 'E' << 8);
        long ca = 'C' | ((long) 'A' << 8);
        assertThat(ArtioAdminHandler.msgTypeToString(be)).isEqualTo("BE");
        assertThat(ArtioAdminHandler.msgTypeToString(ca)).isEqualTo("CA");
    }

    @Test
    @DisplayName("operator id builds from composite key")
    void operatorIdBuildsFromCompositeKey() {
        assertThat(ArtioAdminHandler.operatorId(session)).isEqualTo("MARKET/ADMIN1");
    }

    // ------------------------------------------------------------------
    // Outbound encoding — slice 4 (35=f / 35=BF / 35=h / 35=BZ / 35=j)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("on message security status request emits security status outbound")
    void onMessageSecurityStatusRequestEmitsSecurityStatusOutbound() {
        when(translator.fromSecurityTradingStatus(2, 1))
                .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());
        when(instrumentResolver.isKnownSymbol("AAPL")).thenReturn(true);
        when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(42);

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=e|55=AAPL|263=1|326=2|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_SECURITY_STATUS_REQ, 0L, 0L, mock(OnMessageInfo.class));

        verify(session).trySend(any(uk.co.real_logic.artio.builder.Encoder.class));
    }

    @Test
    @DisplayName("on message user request kill switch emits user response outbound")
    void onMessageUserRequestKillSwitchEmitsUserResponseOutbound() {
        when(translator.fromUserRequestType(4))
                .thenReturn(AdminCommandType.KILL_SWITCH_SESSION.wireValue());

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=BE|923=REQ-1|924=4|553=user|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_USER_REQUEST, 0L, 0L, mock(OnMessageInfo.class));

        verify(session).trySend(any(uk.co.real_logic.artio.builder.Encoder.class));
    }

    @Test
    @DisplayName("on message trading session status emits trading session status outbound")
    void onMessageTradingSessionStatusEmitsTradingSessionStatusOutbound() {
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=20|35=g|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_TRADING_SESSION_STATUS_REQ, 0L, 0L, mock(OnMessageInfo.class));

        verify(session).trySend(any(uk.co.real_logic.artio.builder.Encoder.class));
    }

    @Test
    @DisplayName("on message mass action emits mass action report outbound")
    void onMessageMassActionEmitsMassActionReportOutbound() {
        when(translator.fromMassActionType(3))
                .thenReturn(AdminCommandType.KILL_SWITCH_SESSION.wireValue());
        when(translator.fromMassActionScope(7))
                .thenReturn(AdminCommandType.KILL_SWITCH_SESSION.wireValue());

        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, null, featureSetWithMassAction());
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=40|35=CA|11=MA-001|1373=3|1374=7|10=000|");
        h.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_ORDER_MASS_ACTION_REQ, 0L, 0L, mock(OnMessageInfo.class));

        verify(session).trySend(any(uk.co.real_logic.artio.builder.Encoder.class));
    }

    @Test
    @DisplayName("on message mass action missing cl ord id emits reject outbound")
    void onMessageMassActionMissingClOrdIdEmitsRejectOutbound() {
        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, null, featureSetWithMassAction());
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=20|35=CA|1373=3|1374=7|10=000|");
        h.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_ORDER_MASS_ACTION_REQ, 0L, 0L, mock(OnMessageInfo.class));

        verify(session).trySend(any(uk.co.real_logic.artio.builder.Encoder.class));
    }

    @Test
    @DisplayName("on message catalog gated msg type emits business message reject outbound")
    void onMessageCatalogGatedMsgTypeEmitsBusinessMessageRejectOutbound() {
        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, null, MarketFeatureSet.empty());
        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=20|35=CA|11=X|1373=3|1374=7|10=000|");
        h.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_ORDER_MASS_ACTION_REQ, 0L, 0L, mock(OnMessageInfo.class));

        verify(session).trySend(any(uk.co.real_logic.artio.builder.Encoder.class));
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static MarketFeatureSet featureSetWithMassAction() {
        return new MarketFeatureSet(
                EnumSet.noneOf(OrderTypeFeature.class),
                EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.of(MassOpFeature.MASS_ACTION),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
    }

    // ------------------------------------------------------------------
    // 35=BE config commands with a SystemConfigService (Feature 031)
    // ------------------------------------------------------------------

    /// Sends a config 35=BE (924 = `userRequestType`) and returns the 35=BF status (926) it answers.
    private int configRequest(final InMemorySystemConfigService config, final String fields) {
        when(translator.fromUserRequestType(USER_REQUEST_UPDATE))
                .thenReturn(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
        when(translator.fromUserRequestType(USER_REQUEST_RESET))
                .thenReturn(AdminCommandType.RESET_CONFIG_TYPED.wireValue());
        when(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue())).thenReturn(true);
        when(translator.isConfigCommand(AdminCommandType.RESET_CONFIG_TYPED.wireValue())).thenReturn(true);
        ArtioAdminHandler h = new ArtioAdminHandler(router, instrumentResolver, translator,
                correlationIdGenerator, config);

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=40|35=BE|923=REQ-9|" + fields + "10=000|");
        h.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_USER_REQUEST, 0L, 0L, mock(OnMessageInfo.class));

        verify(router, never()).route(any(), anyString());
        ArgumentCaptor<uk.co.real_logic.artio.builder.Encoder> sent =
                ArgumentCaptor.forClass(uk.co.real_logic.artio.builder.Encoder.class);
        verify(session).trySend(sent.capture());
        UserResponseEncoder response = (UserResponseEncoder) sent.getValue();
        assertThat(response.userRequestIDAsString()).isEqualTo("REQ-9");
        return response.userStatus();
    }

    private static InMemorySystemConfigService configService() {
        Map<String, ConfigKey<?>> keys = Map.of(LIVE_KEY.name(), LIVE_KEY, IMMUTABLE_KEY.name(), IMMUTABLE_KEY);
        return new InMemorySystemConfigService(null, new ConfigKeyCatalog() {
            @Override public Optional<ConfigKey<?>> find(final String name) {
                return Optional.ofNullable(keys.get(name));
            }

            @Override public Collection<ConfigKey<?>> all() {
                return keys.values();
            }
        });
    }

    @Test
    @DisplayName("a config update sets the coerced value and answers logged-in")
    void aConfigUpdateSetsTheCoercedValue() {
        InMemorySystemConfigService config = configService();

        int status = configRequest(config, "924=12|553=test.live.key|554=99|58=tune|");

        assertThat(status).isEqualTo(1);
        assertThat(config.get(LIVE_KEY)).isEqualTo(99L);
    }

    @Test
    @DisplayName("a config reset restores the default and answers logged-in")
    void aConfigResetRestoresTheDefault() {
        InMemorySystemConfigService config = configService();
        config.set(LIVE_KEY, 5L, new Principal("op", Set.of("VENUE_OPERATOR"), "test"), "seed").join();

        int status = configRequest(config, "924=13|553=test.live.key|58=undo|");

        assertThat(status).isEqualTo(1);
        assertThat(config.get(LIVE_KEY)).isEqualTo(42L);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = ';', value = {
        "no key;924=12|554=99|58=tune|",
        "blank key;924=12|553= |554=99|58=tune|",
        "no reason;924=12|553=test.live.key|554=99|",
        "blank reason;924=12|553=test.live.key|554=99|58= |",
        "unknown key;924=12|553=no.such.key|554=99|58=tune|",
        "no value;924=12|553=test.live.key|58=tune|",
        "refused by the service;924=12|553=test.immutable.key|554=99|58=tune|"
    })
    @DisplayName("a config request that is incomplete or refused changes nothing and answers other")
    void aRefusedConfigRequestChangesNothing(final String why, final String fields) {
        InMemorySystemConfigService config = configService();

        int status = configRequest(config, fields);

        assertThat(status).as(why).isEqualTo(7);
        assertThat(config.get(LIVE_KEY)).isEqualTo(42L);
        assertThat(config.get(IMMUTABLE_KEY)).isEqualTo(7L);
    }

    @Test
    @DisplayName("a security status answer echoes the symbol and carries the route's text")
    void aSecurityStatusAnswerCarriesTheRoutesText() {
        when(translator.fromSecurityTradingStatus(anyInt(), anyInt()))
                .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());
        when(router.route(any(), anyString()))
                .thenReturn(new SimpleAdminResponse(0, 1L, 0L, "halted by operator"));

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=e|55=AAPL|263=1|326=2|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_SECURITY_STATUS_REQ, 0L, 0L, mock(OnMessageInfo.class));

        SecurityStatusEncoder status = sentSecurityStatus();
        assertThat(status.instrument().symbolAsString()).isEqualTo("AAPL");
        assertThat(status.securityTradingStatus()).isEqualTo(2);
        assertThat(status.textAsString()).isEqualTo("halted by operator");
    }

    @Test
    @DisplayName("a security status answer with no symbol says UNKNOWN and no blank text")
    void aSecurityStatusAnswerWithNoSymbolSaysUnknown() {
        when(translator.fromSecurityTradingStatus(anyInt(), anyInt()))
                .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());
        when(router.route(any(), anyString())).thenReturn(new SimpleAdminResponse(0, 1L, 0L, "  "));

        UnsafeBuffer buf = fixBytes("8=FIX.4.4|9=30|35=e|263=1|326=2|10=000|");
        handler.onMessage(buf, 0, buf.capacity(), 0, session, 0,
                MSG_TYPE_SECURITY_STATUS_REQ, 0L, 0L, mock(OnMessageInfo.class));

        SecurityStatusEncoder status = sentSecurityStatus();
        assertThat(status.instrument().symbolAsString()).isEqualTo("UNKNOWN");
        assertThat(status.hasText()).isFalse();
    }

    private SecurityStatusEncoder sentSecurityStatus() {
        ArgumentCaptor<uk.co.real_logic.artio.builder.Encoder> sent =
                ArgumentCaptor.forClass(uk.co.real_logic.artio.builder.Encoder.class);
        verify(session).trySend(sent.capture());
        return (SecurityStatusEncoder) sent.getValue();
    }

    private SimpleAdminCommand captureRoutedCommand() {
        ArgumentCaptor<AdminCommand> captor = ArgumentCaptor.forClass(AdminCommand.class);
        verify(router).route(captor.capture(), anyString());
        return (SimpleAdminCommand) captor.getValue();
    }

    private static UnsafeBuffer fixBytes(final String body) {
        byte[] bytes = body.replace('|', (char) 0x01).getBytes(StandardCharsets.US_ASCII);
        return new UnsafeBuffer(bytes);
    }

    private static Session mockSession(final String sender, final String target) {
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(sender);
        when(key.remoteCompId()).thenReturn(target);
        Session s = mock(Session.class);
        when(s.compositeKey()).thenReturn(key);
        return s;
    }
}
