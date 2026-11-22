/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.Transport;


import static org.assertj.core.api.Assertions.assertThat;

/// AC-COD-01, AC-COD-03, AC-COD-04, AC-COD-07, AC-COD-08, AC-COD-09:
/// CancelOnDisconnectHandler unit tests.
@Tag("unit")
class CancelOnDisconnectHandlerTest {

    private SessionRegistry sessionRegistry;
    private OrderContextStore orderContextStore;
    private PendingCancelAllRegistry pendingCancelAllRegistry;
    private List<MatchingCommand> dispatchedCommands;
    private CancelOnDisconnectHandler handler;

    @BeforeEach
    void setUp() {
        sessionRegistry = new SessionRegistry();
        orderContextStore = new OrderContextStore();
        pendingCancelAllRegistry = new PendingCancelAllRegistry();

        SessionDispatcherTest.FakeTransport shard0 = new SessionDispatcherTest.FakeTransport();
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{shard0};
        SessionDispatcher sessionDispatcher = new SessionDispatcher(shards, new int[]{0, 0});

        CancelOnDisconnectHandler.CancelAllCommandFactory factory =
                sessionId -> new SessionDispatcherTest.StubMatchingCommand(
                        CommandType.CANCEL_ALL.wireValue(), 0, sessionId, 0);

        handler = new CancelOnDisconnectHandler(
                sessionRegistry, orderContextStore, sessionDispatcher,
                pendingCancelAllRegistry, factory);

        dispatchedCommands = shard0.sent();
    }

    private void registerSession(final boolean codEnabled) {
        sessionRegistry.register(new SessionRegistry.SessionInfo(
                "SENDER", "TARGET", 1, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), codEnabled));
        sessionRegistry.bindSessionId(42, Objects.requireNonNull(sessionRegistry.get("SENDER", "TARGET")));
    }

    private void addOpenOrder(final long orderId, final int sessionId) {
        OrderContext immutable = new OrderContext(
                orderId, "ORD-" + orderId, 1, sessionId,
                0, 0, 0, 10000L, 100L, 0L, 0L, 0, 0, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        orderContextStore.put(new MutableOrderContext(immutable, "AAPL", null));
    }

    // AC-COD-01: CoD=true with open orders dispatches CancelAll
    @Test
    @DisplayName("should dispatch cancel all when cod enabled and open orders")
    void shouldDispatchCancelAllWhenCodEnabledAndOpenOrders() {
        registerSession(true);
        addOpenOrder(1L, 42);
        addOpenOrder(2L, 42);
        addOpenOrder(3L, 42);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(dispatchedCommands).hasSize(1);
        assertThat(dispatchedCommands.get(0).commandType()).isEqualTo(CommandType.CANCEL_ALL.wireValue());
        assertThat(dispatchedCommands.get(0).sessionId()).isEqualTo(42);
    }

    // AC-COD-01: register in PendingCancelAll
    @Test
    @DisplayName("should register in pending cancel all when cancel dispatched")
    void shouldRegisterInPendingCancelAllWhenCancelDispatched() {
        registerSession(true);
        addOpenOrder(1L, 42);
        addOpenOrder(2L, 42);
        addOpenOrder(3L, 42);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(pendingCancelAllRegistry.contains("SENDER", "TARGET")).isTrue();
        assertThat(pendingCancelAllRegistry.containsSessionId(42)).isTrue();
    }

    // AC-COD-03: CoD=false no dispatch
    @Test
    @DisplayName("should not dispatch when cod disabled for session")
    void shouldNotDispatchWhenCodDisabledForSession() {
        registerSession(false);
        addOpenOrder(1L, 42);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(dispatchedCommands).isEmpty();
    }

    @Test
    @DisplayName("should not register pending cancel all when cod disabled")
    void shouldNotRegisterPendingCancelAllWhenCodDisabled() {
        registerSession(false);
        addOpenOrder(1L, 42);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(pendingCancelAllRegistry.contains("SENDER", "TARGET")).isFalse();
    }

    // No open orders
    @Test
    @DisplayName("should not dispatch when no open orders")
    void shouldNotDispatchWhenNoOpenOrders() {
        registerSession(true);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(dispatchedCommands).isEmpty();
        assertThat(pendingCancelAllRegistry.contains("SENDER", "TARGET")).isFalse();
    }

    // Mixed terminal and non-terminal orders
    @Test
    @DisplayName("should count non terminal orders accurately")
    void shouldCountNonTerminalOrdersAccurately() {
        registerSession(true);
        addOpenOrder(1L, 42);
        addOpenOrder(2L, 42);
        MutableOrderContext ctx = Objects.requireNonNull(orderContextStore.get(1L));
        ctx.addFill(100L, 10000L);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(dispatchedCommands).hasSize(1);
        assertThat(pendingCancelAllRegistry.contains("SENDER", "TARGET")).isTrue();
    }

    // Session with no orders
    @Test
    @DisplayName("should handle cancel on disconnect for session without any orders")
    void shouldHandleCancelOnDisconnectForSessionWithoutAnyOrders() {
        registerSession(true);
        handler.onDisconnect(42, "SENDER", "TARGET");
        assertThat(dispatchedCommands).isEmpty();
    }

    // Unknown session (no participant info)
    @Test
    @DisplayName("should no op when session info not found")
    void shouldNoOpWhenSessionInfoNotFound() {
        handler.onDisconnect(42, "SENDER", "TARGET");
        assertThat(dispatchedCommands).isEmpty();
    }

    // senderCompId / targetCompId form (the sole onDisconnect overload).
    @Test
    @DisplayName("artio overload dispatches cancel all when cod enabled and open orders")
    void artioOverloadDispatchesCancelAllWhenCodEnabledAndOpenOrders() {
        registerSession(true);
        addOpenOrder(1L, 42);
        addOpenOrder(2L, 42);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(dispatchedCommands).hasSize(1);
        assertThat(dispatchedCommands.get(0).commandType()).isEqualTo(CommandType.CANCEL_ALL.wireValue());
        assertThat(dispatchedCommands.get(0).sessionId()).isEqualTo(42);
        assertThat(pendingCancelAllRegistry.contains("SENDER", "TARGET")).isTrue();
    }

    @Test
    @DisplayName("artio overload no op when cod disabled")
    void artioOverloadNoOpWhenCodDisabled() {
        registerSession(false);
        addOpenOrder(1L, 42);

        handler.onDisconnect(42, "SENDER", "TARGET");

        assertThat(dispatchedCommands).isEmpty();
    }

    /// T-0150 — a CancelAll whose dispatch fails (queue full) must NOT
    /// register the pending gate: no CANCELLED confirmations will ever
    /// arrive, so registration would block the participant's reconnection.
    @Test
    @DisplayName("should skip pending registration when dispatch fails")
    void shouldSkipPendingRegistrationWhenDispatchFails() {
        SessionDispatcherTest.FakeTransport fullShard = new SessionDispatcherTest.FakeTransport();
        fullShard.setShouldReturnFull(true);
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[]{fullShard};
        SessionDispatcher fullDispatcher = new SessionDispatcher(shards, new int[]{0, 0});
        CancelOnDisconnectHandler.CancelAllCommandFactory factory =
                sessionId -> new SessionDispatcherTest.StubMatchingCommand(
                        CommandType.CANCEL_ALL.wireValue(), 0, sessionId, 0);
        CancelOnDisconnectHandler fullHandler = new CancelOnDisconnectHandler(
                sessionRegistry, orderContextStore, fullDispatcher,
                pendingCancelAllRegistry, factory);

        registerSession(true);
        addOpenOrder(1L, 1);

        fullHandler.onDisconnect(1, "CLIENT1", "MARKET");

        assertThat(pendingCancelAllRegistry.contains("CLIENT1", "MARKET"))
                .as("pending gate must not be registered for an undispatched CancelAll")
                .isFalse();
    }
}
