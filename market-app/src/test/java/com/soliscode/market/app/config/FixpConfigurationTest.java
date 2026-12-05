/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.LogonGates;
import com.soliscode.market.session.OrderEntryCore;
import com.soliscode.market.session.OrderEntrySessions;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.PendingCancelAllRegistry;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.SessionRegistry.SessionType;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.session.fixp.FixpFiles;
import com.soliscode.market.session.fixp.FixpOrderEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0439 (Feature 042): the binary order-entry wiring: the configured FIXP sessions over the
/// topology's stores, the per-session behaviour and the acceptor over the FIX acceptor's seams, the
/// port checked against the process's other ports and bound (SET-1, decision 16).
@Tag("unit")
class FixpConfigurationTest {

    private final FixpConfiguration configuration = new FixpConfiguration();
    private final FixpProperties enabled = new FixpProperties(true, 0, "127.0.0.1", null, null, null, null, null,
            null, null, null, null);
    private FixpAcceptor acceptor;

    @AfterEach
    void close() {
        if (acceptor != null) {
            acceptor.close();
        }
    }

    private static SessionInfo info(final String compId, final SessionProtocol protocol) {
        return new SessionInfo("MARKET", compId, 1, SessionType.ORDER_ENTRY, Set.of(), true, RfqRole.BOTH, true,
                protocol);
    }

    private static SessionRegistry registry() {
        SessionRegistry registry = new SessionRegistry();
        registry.register(info("FIX1", SessionProtocol.FIX));
        registry.register(info("BIN1", SessionProtocol.FIXP));
        registry.register(info("BIN2", SessionProtocol.FIXP));
        return registry;
    }

    private static TopologyProperties topology(final MarketTopology topology) {
        return new TopologyProperties(topology);
    }

    private static ArtioMarketAcceptor fixAcceptor() {
        ArtioMarketAcceptor fix = mock(ArtioMarketAcceptor.class);
        when(fix.sessionIds()).thenReturn(com.soliscode.market.session.SessionIds.SINGLE);
        when(fix.orderEntryCore()).thenReturn(mock(OrderEntryCore.class));
        when(fix.orderEntrySessions()).thenReturn(mock(OrderEntrySessions.class));
        when(fix.logonGates()).thenReturn(new LogonGates(true, new PendingCancelAllRegistry(),
                new ConcurrentHashMap<>()));
        return fix;
    }

    @Test
    @DisplayName("the sessions are the registry's FIXP sessions, whatever their source; FIX ones are left out")
    void fixpSessionsOnly() {
        FixpConfiguration.FixpSessions sessions = configuration.fixpSessions(registry(), enabled,
                topology(MarketTopology.SINGLE_PROCESS), "", VenueClock.SYSTEM, new StandardEnvironment());
        assertThat(sessions.list()).extracting(s -> s.compId()).containsExactlyInAnyOrder("BIN1", "BIN2");
        sessions.list().forEach(s -> s.close());
    }

    @Test
    @DisplayName("Topology A keeps the stores on the heap; B and C map them under the session path, "
            + "and refuse start-up without one")
    void storesByTopology(@TempDir final Path dir) {
        SessionRegistry registry = registry();
        FixpConfiguration.FixpSessions mapped = configuration.fixpSessions(registry, enabled,
                topology(MarketTopology.MULTI_PROCESS_LOCAL), dir.toString(), VenueClock.SYSTEM,
                new StandardEnvironment());
        assertThat(Files.isRegularFile(FixpFiles.state(dir.toAbsolutePath(), "BIN1"))).isTrue();
        mapped.list().forEach(s -> s.close());
        FixpConfiguration.FixpSessions heap = configuration.fixpSessions(registry, enabled, topology(null), "",
                VenueClock.SYSTEM, new StandardEnvironment());
        assertThat(heap.list()).hasSize(2);
        heap.list().forEach(s -> s.close());
        assertThatThrownBy(() -> FixpConfiguration.stores(enabled, MarketTopology.MULTI_MACHINE, " ", 1, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.persistence.session-path");

        // T-0513: on a matching cluster a session's store is new at every start, whatever the path says.
        Path unused = dir.resolve("on-a-cluster");
        StandardEnvironment cluster = new StandardEnvironment();
        cluster.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("market.transport.matching-channel.type", "cluster")));
        assertThat(FixpConfiguration.onCluster(cluster)).isTrue();
        assertThat(FixpConfiguration.onCluster(new StandardEnvironment())).isFalse();
        FixpConfiguration.FixpSessions fresh = configuration.fixpSessions(registry, enabled,
                topology(MarketTopology.MULTI_MACHINE), unused.toString(), VenueClock.SYSTEM, cluster);
        assertThat(fresh.list()).hasSize(2);
        assertThat(Files.exists(unused)).as("nothing is kept under the session path").isFalse();
        assertThat(fresh.list()).as("each has a store for the reports that the read-back gives it")
                .allMatch(s -> s.isTaken(0L, 0L));
        assertThat(heap.list()).as("off a cluster a session has no store before its Negotiate")
                .noneMatch(s -> s.isTaken(0L, 0L));
        fresh.list().forEach(s -> s.close());
    }

    @Test
    @DisplayName("the acceptor and its sinks are wired over the FIX acceptor's seams; bound, it takes "
            + "connections and records its port")
    void wiredAndBound() throws IOException {
        FixpConfiguration.FixpSessions sessions = configuration.fixpSessions(registry(), enabled,
                topology(MarketTopology.SINGLE_PROCESS), "", VenueClock.SYSTEM, new StandardEnvironment());
        FixpOrderEntry orderEntry = configuration.fixpOrderEntry(fixAcceptor(), sessions);
        assertThat(orderEntry.sink("BIN1")).isNotNull();
        assertThat(orderEntry.sink("FIX1")).isNull();
        acceptor = configuration.fixpAcceptor(enabled, sessions, new PasswordAuthenticator(),
                new AuthFailureThrottler(5, Duration.ofSeconds(60), Duration.ofSeconds(300)), fixAcceptor(),
                VenueClock.SYSTEM, orderEntry, new InMemoryMembershipService());
        assertThat(acceptor.session("BIN2")).isNotNull();
        assertThat(acceptor.session("FIX1")).isNull();

        BoundPorts ports = new BoundPorts();
        GatewayReadBack gatewayReadBack = mock(GatewayReadBack.class);
        FixpConfiguration.FixpBinder binder =
                configuration.fixpBinder(acceptor, enabled, ports, "ACTIVE", readBack(gatewayReadBack));
        verify(gatewayReadBack).run(); // T-0513: on a matching cluster the state is read back first,
        assertThat(binder.isBound()).as("before the acceptor is bound").isFalse();
        binder.onApplicationEvent(new ContextRefreshedEvent(new GenericApplicationContext()));
        assertThat(binder.isBound()).isTrue();
        int port = ports.port(BoundPorts.FIXP).orElseThrow();
        assertThat(port).isEqualTo(acceptor.localPort()).isPositive();
        binder.bind();
        try (SocketChannel client = SocketChannel.open(new InetSocketAddress("127.0.0.1", port))) {
            for (int i = 0; i < 100 && acceptor.connectionCount() == 0; i++) {
                acceptor.poll();
            }
            assertThat(acceptor.connectionCount()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("SET-1: the binary port equal to another acceptor's or server's port refuses start-up, "
            + "naming each; port 0 clashes with nothing")
    void portClash() throws IOException {
        assertThat(FixpConfiguration.FixpBinder.clashes(9880, Map.of(BoundPorts.HTTP, 9880,
                BoundPorts.ORDER_ENTRY, 9880, BoundPorts.MARKET_DATA, 9877, BoundPorts.FIXP, 9880)))
                .containsExactly(BoundPorts.ORDER_ENTRY, BoundPorts.HTTP);
        assertThat(FixpConfiguration.FixpBinder.clashes(0, Map.of(BoundPorts.HTTP, 0))).isEmpty();

        int taken;
        try (ServerSocket free = new ServerSocket(0)) {
            taken = free.getLocalPort();
        }
        BoundPorts ports = new BoundPorts();
        ports.planned(BoundPorts.DROP_COPY, taken);
        acceptor = configuration.fixpAcceptor(enabled, new FixpConfiguration.FixpSessions(List.of()),
                new PasswordAuthenticator(), new AuthFailureThrottler(5, Duration.ofSeconds(60),
                        Duration.ofSeconds(300)), fixAcceptor(), VenueClock.SYSTEM,
                configuration.fixpOrderEntry(fixAcceptor(), new FixpConfiguration.FixpSessions(List.of())),
                new InMemoryMembershipService());
        FixpConfiguration.FixpBinder binder = new FixpConfiguration.FixpBinder(acceptor, "127.0.0.1", taken, ports,
                false);
        assertThatThrownBy(() -> binder.onApplicationEvent(new ContextRefreshedEvent(new GenericApplicationContext())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(BoundPorts.FIXP + "=" + taken + " is also " + BoundPorts.DROP_COPY
                        + "; the binary order-entry port must differ from every other port the process binds");
        assertThat(binder.isBound()).isFalse();
    }

    @Test
    @DisplayName("decision 16: a cold spare checks the port at start and binds only when named active; "
            + "it refuses port 0, which it could not report")
    void coldSpare() {
        FixpConfiguration.FixpSessions none = new FixpConfiguration.FixpSessions(List.of());
        acceptor = configuration.fixpAcceptor(enabled, none, new PasswordAuthenticator(),
                new AuthFailureThrottler(5, Duration.ofSeconds(60), Duration.ofSeconds(300)), fixAcceptor(),
                VenueClock.SYSTEM, configuration.fixpOrderEntry(fixAcceptor(), none), new InMemoryMembershipService());
        GatewayReadBack gatewayReadBack = mock(GatewayReadBack.class);
        assertThatThrownBy(() -> configuration.fixpBinder(acceptor, enabled, new BoundPorts(), "COLD_SPARE",
                readBack(gatewayReadBack)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(BoundPorts.FIXP + "=0 is not supported here");
        verify(gatewayReadBack, never()).run(); // T-0513: a cold spare reads its state back when it takes over

        BoundPorts ports = new BoundPorts();
        FixpConfiguration.FixpBinder binder = new FixpConfiguration.FixpBinder(acceptor, "127.0.0.1", 0, ports,
                true);
        binder.onApplicationEvent(new ContextRefreshedEvent(new GenericApplicationContext()));
        assertThat(binder.isBound()).isFalse();
        assertThat(ports.port(BoundPorts.FIXP)).isEmpty();
        binder.bind();
        assertThat(binder.isBound()).isTrue();
        assertThat(ports.port(BoundPorts.FIXP)).hasValue(acceptor.localPort());
    }

    @Test
    @DisplayName("SET-1: two FIXP sessions whose CompIDs differ only in case are refused before either is opened")
    void compIdCase(@TempDir final Path dir) {
        SessionRegistry registry = new SessionRegistry();
        registry.register(info("Bin1", SessionProtocol.FIXP));
        registry.register(info("BIN1", SessionProtocol.FIXP));
        registry.register(info("bin1", SessionProtocol.FIX));
        assertThatThrownBy(() -> configuration.fixpSessions(registry, enabled,
                topology(MarketTopology.MULTI_PROCESS_LOCAL), dir.toString(), VenueClock.SYSTEM,
                new StandardEnvironment()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Bin1").hasMessageContaining("BIN1").hasMessageContaining("differ only in case");
        assertThat(dir.resolve("fixp")).as("nothing opened").doesNotExist();
    }

    @Test
    @DisplayName("SET-1: one FIXP CompID under two acceptor CompIDs is refused as configured twice")
    void configuredTwice() {
        SessionRegistry registry = new SessionRegistry();
        registry.register(info("BIN1", SessionProtocol.FIXP));
        registry.register(new SessionInfo("OTHER", "BIN1", 1, SessionType.ORDER_ENTRY, Set.of(), true, RfqRole.BOTH,
                true, SessionProtocol.FIXP));
        assertThatThrownBy(() -> FixpConfiguration.refuseCaseCollisions(registry.sessions()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BIN1 is configured twice, under acceptor CompIDs MARKET and OTHER");
    }

    @Test
    @DisplayName("Codex's review: a FIXP session an operator removes is removed from the acceptor; a FIX one is "
            + "left to FIX")
    void removedWithMembership() throws Exception {
        InMemoryMembershipService membership = new InMemoryMembershipService();
        FixpAcceptor fixp = mock(FixpAcceptor.class);
        FixpOrderEntry orderEntry = mock(FixpOrderEntry.class);
        when(orderEntry.sink("BIN1")).thenReturn(mock(com.soliscode.market.session.OrderEntrySink.class));
        FixpConfiguration.bindToMembership(membership, fixp, orderEntry);
        Session bin = new Session("BIN1", "MARKET", 1, com.soliscode.market.api.SessionType.ORDER_ENTRY, Set.of(),
                true, false, 0L, 0L, RfqRole.BOTH, true, SessionProtocol.FIXP);
        Session fix = new Session("FIX1", "MARKET", 1, com.soliscode.market.api.SessionType.ORDER_ENTRY, Set.of(),
                true, false, 0L, 0L, RfqRole.BOTH, true, SessionProtocol.FIX);
        membership.applySessionAdded(bin, Principal.SYSTEM);
        membership.applySessionAdded(fix, Principal.SYSTEM);
        membership.applySessionRemoved(bin, Principal.SYSTEM, "gone");
        membership.applySessionRemoved(fix, Principal.SYSTEM, "gone");
        verify(fixp).remove("BIN1");
        verify(fixp, never()).remove("FIX1");

        membership.createFirm(new com.soliscode.market.api.NewFirmRequest(1, "F", false), Principal.SYSTEM, "t")
                .get();
        assertThat(membership.validateAddSession(new com.soliscode.market.api.NewSessionRequest("BIN1", "OTHER", 1,
                com.soliscode.market.api.SessionType.ORDER_ENTRY, Set.of(), true), Principal.SYSTEM, "t"))
                .as("a FIXP CompID, removed, under another acceptor").isNotNull()
                .hasMessageContaining("is a FIXP session's");
        assertThat(membership.validateAddSession(new com.soliscode.market.api.NewSessionRequest("FIX2", "MARKET", 1,
                com.soliscode.market.api.SessionType.ORDER_ENTRY, Set.of(), true), Principal.SYSTEM, "t")).isNull();
    }

    @Test
    @DisplayName("decision 16: a bind asked for before the context is refreshed (a cold spare already named "
            + "active) waits for the refresh, and is checked against every port planned by then")
    void bindBeforeRefresh() throws IOException {
        FixpConfiguration.FixpSessions none = new FixpConfiguration.FixpSessions(List.of());
        acceptor = configuration.fixpAcceptor(enabled, none, new PasswordAuthenticator(),
                new AuthFailureThrottler(5, Duration.ofSeconds(60), Duration.ofSeconds(300)), fixAcceptor(),
                VenueClock.SYSTEM, configuration.fixpOrderEntry(fixAcceptor(), none), new InMemoryMembershipService());
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        BoundPorts ports = new BoundPorts();
        FixpConfiguration.FixpBinder binder = new FixpConfiguration.FixpBinder(acceptor, "127.0.0.1", port, ports,
                true);
        binder.bind();
        assertThat(binder.isBound()).isFalse();
        ports.planned(BoundPorts.DROP_COPY, port);
        assertThatThrownBy(() -> binder.onApplicationEvent(new ContextRefreshedEvent(new GenericApplicationContext())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(BoundPorts.DROP_COPY);
        assertThat(binder.isBound()).isFalse();

        FixpConfiguration.FixpBinder later = new FixpConfiguration.FixpBinder(acceptor, "127.0.0.1", 0,
                new BoundPorts(), true);
        later.bind();
        later.onApplicationEvent(new ContextRefreshedEvent(new GenericApplicationContext()));
        assertThat(later.isBound()).as("bound at the refresh").isTrue();
    }

    @Test
    @DisplayName("FixpProperties: a key left out takes the tech design's default")
    void defaults() {
        FixpProperties none = new FixpProperties();
        assertThat(none.enabled()).isFalse();
        assertThat(none.portOrDefault()).isEqualTo(9880);
        assertThat(none.bindHostOrDefault()).isEqualTo("0.0.0.0");
        assertThat(none.settings()).isEqualTo(com.soliscode.market.session.fixp.FixpSettings.defaults());
        FixpProperties.Retention retention = none.retentionOrDefault();
        assertThat(retention.maxMessagesOrDefault()).isEqualTo(1_000_000L);
        assertThat(retention.maxBytesOrDefault()).isEqualTo(256L * 1024 * 1024);
        assertThat(retention.memoryMaxBytesOrDefault()).isEqualTo(16L * 1024 * 1024);
    }

    /// A process on a matching cluster has a read-back.
    @SuppressWarnings("unchecked")
    private static org.springframework.beans.factory.ObjectProvider<GatewayReadBack> readBack(
            final GatewayReadBack gatewayReadBack) {
        org.springframework.beans.factory.ObjectProvider<GatewayReadBack> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.doAnswer(call -> {
            ((java.util.function.Consumer<GatewayReadBack>) call.getArgument(0)).accept(gatewayReadBack);
            return null;
        }).when(provider).ifAvailable(org.mockito.ArgumentMatchers.any());
        return provider;
    }

    /// A process that is not on a matching cluster has no read-back.
    @SuppressWarnings("unchecked")
    private static org.springframework.beans.factory.ObjectProvider<GatewayReadBack> noReadBack() {
        return org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
    }
}
