/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;

import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.DailySequenceReset;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.session.fixp.FixpOrderEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0439 (Feature 042): the binary order-entry acceptor's wiring into the FIX order-entry beans: the
/// library poller's duty cycle (decision 3), the FIX ports' refusal (SET-1), the outbound poller's
/// sinks and end-of-day cut, the cold spare's takeover (decision 16).
@Tag("unit")
class FixpWiringTest {

    @Test
    @DisplayName("decision 3: the order-entry library poller runs the throttle's duty cycle, then the FIXP poll")
    void afterPoll() {
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
        when(acceptor.throttleDutyCycle()).thenReturn(2);
        FixpAcceptor fixp = mock(FixpAcceptor.class);
        when(fixp.poll()).thenReturn(3);

        assertThat(SessionArtioLibraryConfiguration.oeAfterPoll(acceptor, fixp).getAsInt()).isEqualTo(5);
        InOrder order = inOrder(acceptor, fixp);
        order.verify(acceptor).throttleDutyCycle();
        order.verify(fixp).poll();
        assertThat(SessionArtioLibraryConfiguration.oeAfterPoll(acceptor, null).getAsInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("SET-1: the FIX ports refuse a CompID the registry holds as FIXP, and only such a one")
    void fixPortsRefuseFixpSessions() {
        SessionRegistry registry = new SessionRegistry();
        registry.register(new SessionRegistry.SessionInfo("MARKET", "BIN1", 1, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true, RfqRole.BOTH, true, SessionProtocol.FIXP));
        registry.register(new SessionRegistry.SessionInfo("MARKET", "FIX1", 1, SessionRegistry.SessionType.ORDER_ENTRY,
                Set.of(), true, RfqRole.BOTH, true, SessionProtocol.FIX));

        assertThat(SessionConfiguration.fixpCompIds(registry))
                .accepts("BIN1").rejects("FIX1", "UNKNOWN");
    }

    @Test
    @DisplayName("the outbound poller takes the FIXP sinks, and its day end asks for the FIXP cut after FIX's")
    @SuppressWarnings("unchecked")
    void outboundPoller() {
        ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
        DailySequenceReset reset = mock(DailySequenceReset.class);
        FixpOrderEntry orderEntry = mock(FixpOrderEntry.class);
        OrderEntrySink sink = mock(OrderEntrySink.class);
        when(orderEntry.sink(7)).thenReturn(sink);
        when(orderEntry.sink("BIN1")).thenReturn(sink);
        FixpAcceptor fixp = mock(FixpAcceptor.class);

        SessionConfiguration.wireFixp(poller, reset, orderEntry, fixp);

        ArgumentCaptor<IntFunction<OrderEntrySink>> byId = ArgumentCaptor.forClass(IntFunction.class);
        ArgumentCaptor<Function<String, OrderEntrySink>> byParticipant = ArgumentCaptor.forClass(Function.class);
        verify(poller).addOrderEntrySinks(byId.capture(), byParticipant.capture());
        assertThat(byId.getValue().apply(7)).isSameAs(sink);
        assertThat(byParticipant.getValue().apply("BIN1")).isSameAs(sink);
        ArgumentCaptor<Consumer<LocalDate>> dayEnd = ArgumentCaptor.forClass(Consumer.class);
        verify(poller).setDayEndListener(dayEnd.capture());
        LocalDate day = LocalDate.of(2026, 11, 18);
        dayEnd.getValue().accept(day);
        InOrder order = inOrder(reset, fixp);
        order.verify(reset).onDayEnd(day);
        order.verify(fixp).requestEndOfDay();
    }

    @Test
    @DisplayName("without binary order entry the outbound poller keeps FIX's sinks and day end")
    @SuppressWarnings("unchecked")
    void outboundPollerWithoutFixp() {
        ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
        DailySequenceReset reset = mock(DailySequenceReset.class);

        SessionConfiguration.wireFixp(poller, reset, null, null);

        verify(poller, never()).addOrderEntrySinks(any(), any());
        ArgumentCaptor<Consumer<LocalDate>> dayEnd = ArgumentCaptor.forClass(Consumer.class);
        verify(poller).setDayEndListener(dayEnd.capture());
        dayEnd.getValue().accept(LocalDate.of(2026, 11, 18));
        verify(reset).onDayEnd(LocalDate.of(2026, 11, 18));
    }

    @Test
    @DisplayName("decision 16: a cold spare named active reads its state back (T-0513), then binds the FIX "
            + "order-entry acceptor, then FIXP")
    @SuppressWarnings("unchecked")
    void coldSpareTakeOver() {
        SessionArtioLibraryConfiguration.EngineBinder oe = mock(SessionArtioLibraryConfiguration.EngineBinder.class);
        ObjectProvider<FixpConfiguration.FixpBinder> fixpProvider = mock(ObjectProvider.class);
        FixpConfiguration.FixpBinder fixp = mock(FixpConfiguration.FixpBinder.class);
        when(fixpProvider.getIfAvailable()).thenReturn(fixp);

        Runnable readBack = mock(Runnable.class);

        List<String> stopped = new ArrayList<>();
        assertThat(SessionColdSpareConfiguration.takeOver(readBack, oe, fixpProvider, stopped::add).getAsBoolean())
                .isTrue();
        assertThat(stopped).isEmpty();

        InOrder order = inOrder(readBack, oe, fixp);
        order.verify(readBack).run();
        order.verify(oe).bindWhenLibraryConnected();
        order.verify(fixp).bind();

        ObjectProvider<FixpConfiguration.FixpBinder> noFixp = mock(ObjectProvider.class);
        SessionArtioLibraryConfiguration.EngineBinder oeOnly =
                mock(SessionArtioLibraryConfiguration.EngineBinder.class);
        SessionColdSpareConfiguration.takeOver(() -> { }, oeOnly, noFixp, stopped::add).getAsBoolean();
        verify(oeOnly).bindWhenLibraryConnected();

        // T-0513: a read-back that fails stops the process, and nothing is bound.
        SessionArtioLibraryConfiguration.EngineBinder unbound =
                mock(SessionArtioLibraryConfiguration.EngineBinder.class);
        SessionColdSpareConfiguration.takeOver(() -> {
            throw new IllegalStateException("no tail");
        }, unbound, fixpProvider, stopped::add).getAsBoolean();
        assertThat(stopped).containsExactly("the read-back of a takeover failed: no tail");
        verify(unbound, never()).bindWhenLibraryConnected();
        verify(fixp).bind(); // once, from the first takeover

        // T-0522: a read-back that finds the binding moved before its epochs binds nothing and stops
        // nothing: the process waits as a spare.
        SessionArtioLibraryConfiguration.EngineBinder notNamed =
                mock(SessionArtioLibraryConfiguration.EngineBinder.class);
        assertThat(SessionColdSpareConfiguration.takeOver(() -> {
            throw new GatewayReadBack.NotNamed("moved");
        }, notNamed, fixpProvider, stopped::add).getAsBoolean()).isFalse();
        assertThat(stopped).hasSize(1);
        verify(notNamed, never()).bindWhenLibraryConnected();
    }
}
