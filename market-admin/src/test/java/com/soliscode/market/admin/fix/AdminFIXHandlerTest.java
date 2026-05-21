package com.soliscode.market.admin.fix;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.AdminCorrelationIdGenerator;
import com.soliscode.market.admin.AdminInstrumentResolver;
import com.soliscode.market.admin.SimpleAdminResponse;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.InMemorySystemConfigService;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;

import quickfix.FieldNotFound;
import quickfix.SessionID;
import quickfix.fix44.SecurityStatusRequest;
import quickfix.fix44.TradingSessionStatusRequest;
import quickfix.fix44.UserRequest;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminFIXHandlerTest {

    private static final ConfigKey<Integer> LIVE_KEY = new ConfigKey<>(
            "test.live.key", Integer.class, 42,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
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
    private AdminFIXHandler handler;

    private final SessionID sessionId = new SessionID("FIX.4.4", "MARKET", "CLIENT");

    @BeforeEach
    void setUp() {
        router = Mockito.mock(AdminCommandRouter.class);
        instrumentResolver = Mockito.mock(AdminInstrumentResolver.class);
        translator = Mockito.mock(AdminFIXTranslator.class);
        correlationIdGenerator = Mockito.mock(AdminCorrelationIdGenerator.class);
        handler = new AdminFIXHandler(router, instrumentResolver, translator, correlationIdGenerator);

        Mockito.when(correlationIdGenerator.next()).thenReturn(1L);
        Mockito.when(router.route(Mockito.any(), Mockito.anyString()))
               .thenReturn(SimpleAdminResponse.ok(1L, 0L));
        Mockito.when(translator.isConfigCommand(Mockito.anyInt())).thenReturn(false);
    }

    // ------------------------------------------------------------------
    // onMessage(SecurityStatusRequest, ...) — instrument symbol known
    // ------------------------------------------------------------------

    @Test
    void onMessage_securityStatusRequest_knownSymbol_routesCommand() throws FieldNotFound {
        Mockito.when(translator.fromSecurityTradingStatus(Mockito.anyInt(), Mockito.anyInt()))
               .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());
        Mockito.when(instrumentResolver.isKnownSymbol("AAPL")).thenReturn(true);
        Mockito.when(instrumentResolver.resolveSymbol("AAPL")).thenReturn(1);

        SecurityStatusRequest msg = new SecurityStatusRequest();
        msg.setInt(quickfix.field.SecurityTradingStatus.FIELD, 2);
        msg.setString(quickfix.field.Symbol.FIELD, "AAPL");

        // sendToTarget will fail (no real session), caught internally
        handler.onMessage(msg, sessionId);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.HALT_INSTRUMENT.wireValue()
                        && cmd.instrumentId() == 1),
                Mockito.contains("MARKET@CLIENT"));
    }

    // ------------------------------------------------------------------
    // onMessage(SecurityStatusRequest, ...) — unknown symbol
    // ------------------------------------------------------------------

    @Test
    void onMessage_securityStatusRequest_unknownSymbol_instrumentIdIsNegOne() throws FieldNotFound {
        Mockito.when(translator.fromSecurityTradingStatus(Mockito.anyInt(), Mockito.anyInt()))
               .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());
        Mockito.when(instrumentResolver.isKnownSymbol("UNKNOWN")).thenReturn(false);

        SecurityStatusRequest msg = new SecurityStatusRequest();
        msg.setInt(quickfix.field.SecurityTradingStatus.FIELD, 2);
        msg.setString(quickfix.field.Symbol.FIELD, "UNKNOWN");

        handler.onMessage(msg, sessionId);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.instrumentId() == -1),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // onMessage(SecurityStatusRequest, ...) — no symbol field
    // ------------------------------------------------------------------

    @Test
    void onMessage_securityStatusRequest_noSymbol_routesWithNegativeId() throws FieldNotFound {
        Mockito.when(translator.fromSecurityTradingStatus(Mockito.anyInt(), Mockito.anyInt()))
               .thenReturn(AdminCommandType.HALT_INSTRUMENT.wireValue());

        SecurityStatusRequest msg = new SecurityStatusRequest();
        msg.setInt(quickfix.field.SecurityTradingStatus.FIELD, 2);
        // No Symbol field set

        handler.onMessage(msg, sessionId);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.instrumentId() == -1),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // onMessage(UserRequest, ...) — non-config command
    // ------------------------------------------------------------------

    @Test
    void onMessage_userRequest_nonConfig_routesViaRouter() throws FieldNotFound {
        Mockito.when(translator.fromUserRequestType(4))
               .thenReturn(AdminCommandType.KILL_SWITCH_SESSION.wireValue());

        UserRequest msg = new UserRequest();
        msg.setInt(quickfix.field.UserRequestType.FIELD, 4);

        handler.onMessage(msg, sessionId);

        Mockito.verify(router).route(
                Mockito.argThat(cmd -> cmd.commandType() == AdminCommandType.KILL_SWITCH_SESSION.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // onMessage(UserRequest, ...) — config SET command with systemConfigService
    // ------------------------------------------------------------------

    @Test
    void onMessage_userRequest_configSet_appliesValue() throws FieldNotFound {
        InMemorySystemConfigService configService = new InMemorySystemConfigService(
                null, catalogOf(LIVE_KEY));
        AdminFIXHandler handlerWithConfig = new AdminFIXHandler(
                router, instrumentResolver, translator, correlationIdGenerator, configService);

        Mockito.when(translator.fromUserRequestType(12))
               .thenReturn(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
        Mockito.when(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
               .thenReturn(true);

        UserRequest msg = new UserRequest();
        msg.setInt(quickfix.field.UserRequestType.FIELD, 12);
        msg.setString(quickfix.field.Username.FIELD, "test.live.key");
        msg.setString(quickfix.field.Password.FIELD, "99");
        msg.setString(quickfix.field.Text.FIELD, "test reason");

        handlerWithConfig.onMessage(msg, sessionId);

        assertThat(configService.get(LIVE_KEY)).isEqualTo(99);
    }

    // ------------------------------------------------------------------
    // onMessage(UserRequest, ...) — config SET with missing key
    // ------------------------------------------------------------------

    @Test
    void onMessage_userRequest_configSet_missingKey_doesNotRoute() throws FieldNotFound {
        InMemorySystemConfigService configService = new InMemorySystemConfigService(
                null, catalogOf(LIVE_KEY));
        AdminFIXHandler handlerWithConfig = new AdminFIXHandler(
                router, instrumentResolver, translator, correlationIdGenerator, configService);

        Mockito.when(translator.fromUserRequestType(12))
               .thenReturn(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
        Mockito.when(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
               .thenReturn(true);

        UserRequest msg = new UserRequest();
        msg.setInt(quickfix.field.UserRequestType.FIELD, 12);
        // No Username field — no key
        msg.setString(quickfix.field.Text.FIELD, "some reason");

        handlerWithConfig.onMessage(msg, sessionId);

        Mockito.verify(router, Mockito.never()).route(Mockito.any(), Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // onMessage(UserRequest, ...) — config SET with unknown key
    // ------------------------------------------------------------------

    @Test
    void onMessage_userRequest_configSet_unknownKey_doesNotRoute() throws FieldNotFound {
        InMemorySystemConfigService configService = new InMemorySystemConfigService(
                null, catalogOf(LIVE_KEY));
        AdminFIXHandler handlerWithConfig = new AdminFIXHandler(
                router, instrumentResolver, translator, correlationIdGenerator, configService);

        Mockito.when(translator.fromUserRequestType(12))
               .thenReturn(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
        Mockito.when(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
               .thenReturn(true);

        UserRequest msg = new UserRequest();
        msg.setInt(quickfix.field.UserRequestType.FIELD, 12);
        msg.setString(quickfix.field.Username.FIELD, "no.such.key");
        msg.setString(quickfix.field.Text.FIELD, "reason");

        handlerWithConfig.onMessage(msg, sessionId);

        Mockito.verify(router, Mockito.never()).route(Mockito.any(), Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // onMessage(UserRequest, ...) — config SET with missing reason
    // ------------------------------------------------------------------

    @Test
    void onMessage_userRequest_configSet_missingReason_doesNotApply() throws FieldNotFound {
        InMemorySystemConfigService configService = new InMemorySystemConfigService(
                null, catalogOf(LIVE_KEY));
        AdminFIXHandler handlerWithConfig = new AdminFIXHandler(
                router, instrumentResolver, translator, correlationIdGenerator, configService);

        Mockito.when(translator.fromUserRequestType(12))
               .thenReturn(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
        Mockito.when(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
               .thenReturn(true);

        UserRequest msg = new UserRequest();
        msg.setInt(quickfix.field.UserRequestType.FIELD, 12);
        msg.setString(quickfix.field.Username.FIELD, "test.live.key");
        // No Text field (reason)
        msg.setString(quickfix.field.Password.FIELD, "99");

        handlerWithConfig.onMessage(msg, sessionId);

        // Value should not have changed from default (42)
        assertThat(configService.get(LIVE_KEY)).isEqualTo(42);
    }

    // ------------------------------------------------------------------
    // onMessage(UserRequest, ...) — config RESET command
    // ------------------------------------------------------------------

    @Test
    void onMessage_userRequest_configReset_resetsValue() throws FieldNotFound {
        InMemorySystemConfigService configService = new InMemorySystemConfigService(
                null, catalogOf(LIVE_KEY));
        // Set to non-default first
        configService.set(LIVE_KEY, 99, new com.soliscode.market.api.Principal("sys", Set.of(), null), "setup");
        AdminFIXHandler handlerWithConfig = new AdminFIXHandler(
                router, instrumentResolver, translator, correlationIdGenerator, configService);

        Mockito.when(translator.fromUserRequestType(13))
               .thenReturn(AdminCommandType.RESET_CONFIG_TYPED.wireValue());
        Mockito.when(translator.isConfigCommand(AdminCommandType.RESET_CONFIG_TYPED.wireValue()))
               .thenReturn(true);

        UserRequest msg = new UserRequest();
        msg.setInt(quickfix.field.UserRequestType.FIELD, 13);
        msg.setString(quickfix.field.Username.FIELD, "test.live.key");
        msg.setString(quickfix.field.Text.FIELD, "resetting to default");

        handlerWithConfig.onMessage(msg, sessionId);

        assertThat(configService.get(LIVE_KEY)).isEqualTo(42); // back to default
    }

    // ------------------------------------------------------------------
    // onMessage(UserRequest, ...) — no systemConfigService, config command routes via router
    // ------------------------------------------------------------------

    @Test
    void onMessage_userRequest_configCommand_noService_routesViaRouter() throws FieldNotFound {
        // Handler without systemConfigService
        Mockito.when(translator.fromUserRequestType(12))
               .thenReturn(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue());
        Mockito.when(translator.isConfigCommand(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()))
               .thenReturn(false); // no config service, so isConfigCommand doesn't matter

        UserRequest msg = new UserRequest();
        msg.setInt(quickfix.field.UserRequestType.FIELD, 12);

        handler.onMessage(msg, sessionId);

        Mockito.verify(router).route(Mockito.any(), Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // onMessage(TradingSessionStatusRequest, ...)
    // ------------------------------------------------------------------

    @Test
    void onMessage_tradingSessionStatusRequest_routesHealthQuery() throws FieldNotFound {
        TradingSessionStatusRequest msg = new TradingSessionStatusRequest();

        handler.onMessage(msg, sessionId);

        Mockito.verify(router).route(
                Mockito.argThat(cmd ->
                        cmd.commandType() == AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue()),
                Mockito.anyString());
    }

    // ------------------------------------------------------------------
    // buildOperatorId format
    // ------------------------------------------------------------------

    @Test
    void onMessage_tradingSessionStatusRequest_operatorIdContainsCompIds() throws FieldNotFound {
        TradingSessionStatusRequest msg = new TradingSessionStatusRequest();
        SessionID customSid = new SessionID("FIX.4.4", "SND", "TGT");

        handler.onMessage(msg, customSid);

        Mockito.verify(router).route(Mockito.any(), Mockito.eq("SND@TGT"));
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static ConfigKeyCatalog catalogOf(final ConfigKey<?>... keys) {
        Map<String, ConfigKey<?>> map = new HashMap<>();
        for (ConfigKey<?> k : keys) {
            map.put(k.name(), k);
        }
        return new ConfigKeyCatalog() {
            @Override public Optional<ConfigKey<?>> find(final String name) {
                return Optional.ofNullable(map.get(name));
            }
            @Override public Collection<ConfigKey<?>> all() {
                return map.values();
            }
        };
    }
}
