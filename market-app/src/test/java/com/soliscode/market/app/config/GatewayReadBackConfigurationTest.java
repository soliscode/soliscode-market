/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.aggregation.ReadBackProtocol;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionReports;
import com.soliscode.market.session.WaitingReports;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0513 (ADR 056, sections 4 and 5) — the settings of a gateway's read-back (the replicas'
/// endpoints, which it must be given; the one value of `market.session.after-gateway-loss`; the
/// host that a replica answers on), the sessions that keep their own reports being given their
/// tails before the gateway's first event, the holder of the engine's Logon authentication, and
/// what a read-back runs when it is closed.
@Tag("unit")
class GatewayReadBackConfigurationTest {

    private static final long INCARNATION = 0xA1L;
    private static final String REPLICAS = "market.session.read-back.replicas";
    private static final String AFTER_LOSS = "market.session.after-gateway-loss";

    @Test
    @DisplayName("the replicas' endpoints are a list, with blanks left out")
    void theReplicasAreAList() {
        assertThat(GatewayReadBackConfiguration.replicas(environment(REPLICAS, " hostA:9101 ,, hostB:9101,  ")))
                .containsExactly("hostA:9101", "hostB:9101");
        assertThat(GatewayReadBackConfiguration.replicas(environment(REPLICAS, "hostA:9101")))
                .containsExactly("hostA:9101");
    }

    @Test
    @DisplayName("a gateway that is given no replica does not start, and is told the setting")
    void noReplicaIsRefused() {
        assertThatThrownBy(() -> GatewayReadBackConfiguration.replicas(environment()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(REPLICAS);
        assertThatThrownBy(() -> GatewayReadBackConfiguration.replicas(environment(REPLICAS, " , ")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(REPLICAS);
    }

    @Test
    @DisplayName("market.session.after-gateway-loss has one value, reset, in any case, and is reset when unset")
    void afterGatewayLossIsReset() {
        assertThatCode(() -> GatewayReadBackConfiguration.requireReset(environment())).doesNotThrowAnyException();
        assertThatCode(() -> GatewayReadBackConfiguration.requireReset(environment(AFTER_LOSS, "reset")))
                .doesNotThrowAnyException();
        assertThatCode(() -> GatewayReadBackConfiguration.requireReset(environment(AFTER_LOSS, " RESET ")))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> GatewayReadBackConfiguration.requireReset(environment(AFTER_LOSS, "continue")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(AFTER_LOSS)
                .hasMessageContaining("continue");
        assertThat(GatewayReadBackConfiguration.AFTER_LOSS).isEqualTo(AFTER_LOSS);
        assertThat(GatewayReadBackConfiguration.PREFIX + "replicas").isEqualTo(REPLICAS);
    }

    @Test
    @DisplayName("a replica answers on the host of the cluster clients' answer channel")
    void theAnswerHost() {
        assertThat(GatewayReadBackConfiguration.answerHost("aeron:udp?endpoint=10.0.0.5:0")).isEqualTo("10.0.0.5");
        assertThat(GatewayReadBackConfiguration.answerHost("aeron:udp?endpoint=gw1.venue:9200|mtu=1408"))
                .isEqualTo("gw1.venue");
        assertThat(GatewayReadBackConfiguration.answerHost("aeron:udp?term-length=64k|endpoint=gw2:0"))
                .isEqualTo("gw2");
        assertThat(GatewayReadBackConfiguration.answerHost("aeron:udp?endpoint=gw3|mtu=1408")).as("no port")
                .isEqualTo("gw3");
        assertThat(GatewayReadBackConfiguration.answerHost("aeron:udp?endpoint=[::1]:0")).isEqualTo("[::1]");
        assertThat(GatewayReadBackConfiguration.answerHost("aeron:ipc")).as("no endpoint").isEqualTo("localhost");
    }

    @Test
    @DisplayName("a FIXP session is always on and is given its tail on the poller's thread, as of the state's "
            + "places; a FIX session is left for its Logon")
    void aFixpSessionIsGivenItsTail() {
        SessionRegistry registry = new SessionRegistry();
        registry.register(session("FIX1", SessionProtocol.FIX));
        registry.register(session("BIN1", SessionProtocol.FIXP));
        WaitingReports waiting = new WaitingReports(2);
        ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
        AtomicInteger given = new AtomicInteger();
        AtomicBoolean taken = new AtomicBoolean(true);
        doAnswer(call -> {
            given.incrementAndGet();
            call.<Consumer<Boolean>>getArgument(2).accept(taken.get());
            return null;
        }).when(poller).giveTailBetweenEvents(any(), any(), any());
        doAnswer(call -> {
            ((Runnable) call.getArgument(0)).run(); // the poller's thread, played at once
            return null;
        }).when(poller).betweenEvents(any());
        List<String> asked = new ArrayList<>();
        List<Long> deadlines = new ArrayList<>();
        GatewayLogons logons = logons(waiting, poller, asked, deadlines, List.of());

        long before = System.nanoTime();
        GatewayReadBackConfiguration.giveOwnReports(registry, waiting, logons, poller,
                List.of(new RecordId(INCARNATION, 120L), RecordId.NONE));
        long after = System.nanoTime();

        assertThat(asked).containsExactly("BIN1 [" + new RecordId(INCARNATION, 120L) + ", " + RecordId.NONE + "]");
        assertThat(deadlines).as("the replicas are asked for half a minute from now").hasSize(1);
        assertThat(deadlines.get(0) - before).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(30));
        assertThat(deadlines.get(0) - after).isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(30));
        verify(poller).giveTailBetweenEvents(eq("BIN1"), eq(List.of()), any());
        assertThat(given).hasValue(1);
        assertThat(waiting.now("BIN1")).as("its reports are always given to it").isEqualTo(WaitingReports.Now.SEND);
        waiting.off("BIN1");
        assertThat(waiting.now("BIN1")).as("also when it has no connection").isEqualTo(WaitingReports.Now.SEND);
        assertThat(waiting.now("FIX1")).as("owed until its Logon").isEqualTo(WaitingReports.Now.NOT_SENT);

        // A session that does not take all of its tail into its store stops the start.
        taken.set(false);
        assertThatThrownBy(() -> GatewayReadBackConfiguration.giveOwnReports(registry, waiting, logons, poller,
                List.of(new RecordId(INCARNATION, 120L), RecordId.NONE)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("did not take all");
    }

    @Test
    @DisplayName("a FIXP session whose tail no replica gives stops the start, after three tries: its store is "
            + "empty, and no Logon of it would fetch the reports")
    void aFixpSessionWithNoReplicaStopsTheStart() {
        SessionRegistry registry = new SessionRegistry();
        registry.register(session("BIN1", SessionProtocol.FIXP));
        WaitingReports waiting = new WaitingReports(1);
        ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
        List<String> asked = new ArrayList<>();
        GatewayLogons logons = logons(waiting, poller, asked, new ArrayList<>(), null);

        assertThatThrownBy(() -> GatewayReadBackConfiguration.giveOwnReports(registry, waiting, logons, poller,
                List.of(new RecordId(INCARNATION, 120L))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("BIN1");

        assertThat(asked).as("asked three times").hasSize(3);
        verify(poller, never()).giveTailBetweenEvents(any(), any(), any());
        verify(poller, never()).betweenEvents(any());
    }

    @Test
    @DisplayName("the holder of the engine's Logon authentication is empty until the engine is made")
    void theAuthenticationHolder() {
        OeLogonAuthenticationRef ref = new OeLogonAuthenticationRef();
        assertThat(ref.get()).isNull();

        OrderEntryLogonAuthenticationStrategy strategy = mock(OrderEntryLogonAuthenticationStrategy.class);
        ref.set(strategy);

        assertThat(ref.get()).isSameAs(strategy);
    }

    @Test
    @DisplayName("what is added to a read-back's close is run at the close, once, in the order it was added")
    void closeActionsRunOnce() {
        GatewayReadBack readBack = new GatewayReadBack(List.of(), List.of("r1"), endpoint -> {
            throw new IllegalStateException("no replica is asked");
        }, mock(GatewayReadBack.Installer.class), 7, false, Duration.ofMillis(1), Duration.ofSeconds(1), () -> false);
        List<String> ran = new ArrayList<>();
        readBack.onClose(() -> ran.add("first"));
        readBack.onClose(() -> ran.add("second"));
        assertThat(ran).isEmpty();

        readBack.close();
        readBack.close();

        assertThat(ran).containsExactly("first", "second");
    }

    @Test
    @DisplayName("the read-back's bean gives the poller the waiting reports and the logout of a session that "
            + "does not take a report, the acceptor the handling of the sessions' reports and the engine's Logon "
            + "authentication the gateway's rule")
    @SuppressWarnings("unchecked")
    void theBeanWiresTheSessionsReports() {
        MatchingChannelCluster cluster = mock(MatchingChannelCluster.class);
        MatchingChannelCluster.Settings settings = mock(MatchingChannelCluster.Settings.class);
        when(cluster.settings()).thenReturn(settings);
        when(settings.egressChannel()).thenReturn("aeron:udp?endpoint=gw1:0");
        when(settings.producerId()).thenReturn(7);
        when(cluster.shardTransports()).thenReturn(
                List.of(mock(ClusterSessionTransport.class), mock(ClusterSessionTransport.class)));
        ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
        doAnswer(call -> {
            ((Runnable) call.getArgument(0)).run(); // the poller's thread, played at once
            return null;
        }).when(poller).betweenEvents(any());
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
        OeLogonAuthenticationRef ref = new OeLogonAuthenticationRef();
        OrderEntryLogonAuthenticationStrategy strategy = mock(OrderEntryLogonAuthenticationStrategy.class);
        ref.set(strategy);
        GatewayReadBackConfiguration configuration = new GatewayReadBackConfiguration();

        GatewayReadBack readBack = configuration.gatewayReadBack(environment(REPLICAS, "hostA:9101"), cluster,
                poller, new OrderContextStore(), mock(ObjectProvider.class), mock(ObjectProvider.class),
                mock(InstrumentService.class), acceptor, new ExecIdGenerator(0L), mock(ObjectProvider.class),
                mock(ObjectProvider.class), mock(VenueClock.class), mock(ObjectProvider.class), ref,
                new SessionRegistry(),
                none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none());
        try {
            ArgumentCaptor<WaitingReports> waiting = ArgumentCaptor.forClass(WaitingReports.class);
            verify(poller).setWaitingReports(waiting.capture());
            assertThat(waiting.getValue().shards()).isEqualTo(2);
            assertThat(waiting.getValue().started()).as("not before the state is read back").isFalse();
            ArgumentCaptor<SessionReports> reports = ArgumentCaptor.forClass(SessionReports.class);
            verify(acceptor).setSessionReports(reports.capture());
            assertThat(reports.getValue()).isInstanceOf(GatewayLogons.class);
            verify(strategy).setGatewayLogons((GatewayLogons) reports.getValue());
            // A session that does not take a report is logged out: the poller's listener looks its session up.
            ArgumentCaptor<Consumer<String>> notTaken = ArgumentCaptor.forClass(Consumer.class);
            verify(poller).setSendFailureListener(notTaken.capture());
            notTaken.getValue().accept("FIRM1");
            verify(acceptor, never()).sessionForParticipant("FIRM1"); // no session of it is registered
            reports.getValue().loggedOn("FIRM1", 5L, () -> { });
            notTaken.getValue().accept("FIRM1");
            verify(acceptor).sessionForParticipant("FIRM1");
        } finally {
            readBack.close();
        }

        // Without the engine's authentication (no order-entry engine in this process) the bean is still made.
        configuration.gatewayReadBack(environment(REPLICAS, "hostA:9101"), cluster, poller, new OrderContextStore(),
                mock(ObjectProvider.class), mock(ObjectProvider.class), mock(InstrumentService.class), acceptor,
                new ExecIdGenerator(0L), mock(ObjectProvider.class), mock(ObjectProvider.class),
                mock(VenueClock.class), mock(ObjectProvider.class), new OeLogonAuthenticationRef(),
                new SessionRegistry(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none(),
                none()).close();
        assertThatThrownBy(() -> configuration.gatewayReadBack(environment(AFTER_LOSS, "continue"), cluster, poller,
                new OrderContextStore(), mock(ObjectProvider.class), mock(ObjectProvider.class),
                mock(InstrumentService.class), acceptor, new ExecIdGenerator(0L), mock(ObjectProvider.class),
                mock(ObjectProvider.class), mock(VenueClock.class), mock(ObjectProvider.class),
                new OeLogonAuthenticationRef(), new SessionRegistry(),
                none(), none(), none(), none(), none(), none(), none(),
                none(), none(), none(), none()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("the bean's read-back asks the replica that is named, on the cluster's Aeron client and with "
            + "the answer channel's host, fences no shard while no replica answers, and gives up once the "
            + "gateway is fenced")
    @SuppressWarnings("unchecked")
    void theBeansReadBackAsksTheReplicaUntilTheGatewayIsFenced() {
        ClusterSessionTransport shard = mock(ClusterSessionTransport.class);
        MatchingChannelCluster cluster = cluster(shard);
        Aeron aeron = mock(Aeron.class);
        Subscription answers = mock(Subscription.class);
        ExclusivePublication toReplica = mock(ExclusivePublication.class);
        when(cluster.aeron()).thenReturn(aeron);
        when(aeron.addSubscription(anyString(), anyInt())).thenReturn(answers);
        when(answers.tryResolveChannelEndpointPort()).thenReturn("aeron:udp?endpoint=gw1:40123");
        when(aeron.addExclusivePublication(anyString(), anyInt())).thenReturn(toReplica);
        // Not fenced when the replica is first asked; fenced by the time it is asked again.
        when(cluster.fenced()).thenReturn(false, true);

        GatewayReadBack readBack = readBack(cluster, mock(ObjectProvider.class));
        try {
            // The replica gives no heading in the time a heading may take (two seconds).
            assertThatThrownBy(readBack::run).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stopping");

            ArgumentCaptor<String> channel = ArgumentCaptor.forClass(String.class);
            verify(aeron).addSubscription(channel.capture(), anyInt());
            assertThat(channel.getValue()).as("the answers arrive on the answer channel's host").contains("gw1:0");
            verify(aeron).addExclusivePublication(channel.capture(), eq(ReadBackProtocol.STREAM_ID));
            assertThat(channel.getValue()).as("the request goes to the replica that is named")
                    .contains("hostA:9101");
            verify(toReplica).offer(any(DirectBuffer.class), eq(0), anyInt());
            verify(answers).close();
            verify(shard, never()).openEpoch(anyLong());
            assertThat(readBack.result()).isNull();
        } finally {
            readBack.close();
        }
    }

    @Test
    @DisplayName("the bean asks a replica for a session's tail for no longer than is left until the Logon's "
            + "deadline, not for the time that a state may take")
    @SuppressWarnings("unchecked")
    void theBeanAsksForATailOnlyUntilTheDeadline() {
        MatchingChannelCluster cluster = cluster(mock(ClusterSessionTransport.class));
        Aeron aeron = mock(Aeron.class);
        Subscription answers = mock(Subscription.class);
        ExclusivePublication toReplica = mock(ExclusivePublication.class);
        when(cluster.aeron()).thenReturn(aeron);
        when(aeron.addSubscription(anyString(), anyInt())).thenReturn(answers);
        when(answers.tryResolveChannelEndpointPort()).thenReturn("aeron:udp?endpoint=gw1:40123");
        when(aeron.addExclusivePublication(anyString(), anyInt())).thenReturn(toReplica);
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
        GatewayReadBack readBack = new GatewayReadBackConfiguration().gatewayReadBack(
                environment(REPLICAS, "hostA:9101"), cluster, mock(ArtioOutboundEventPoller.class),
                new OrderContextStore(), mock(ObjectProvider.class), mock(ObjectProvider.class),
                mock(InstrumentService.class), acceptor, new ExecIdGenerator(0L), mock(ObjectProvider.class),
                mock(ObjectProvider.class), mock(VenueClock.class), mock(ObjectProvider.class),
                new OeLogonAuthenticationRef(), new SessionRegistry(),
                none(), none(), none(), none(), none(), none(), none(),
                none(), none(), none(), none());
        try {
            ArgumentCaptor<SessionReports> reports = ArgumentCaptor.forClass(SessionReports.class);
            verify(acceptor).setSessionReports(reports.capture());
            GatewayLogons logons = (GatewayLogons) reports.getValue();
            long started = System.nanoTime();

            // The replica never answers: one request may take a minute for a state, five seconds for a Logon.
            List<WaitingReports.Report> tail = logons.fetch("FIRM1", List.of(new WaitingReports.Place(0L, 0L)),
                    started + TimeUnit.MILLISECONDS.toNanos(300));

            long took = System.nanoTime() - started;
            assertThat(tail).isNull();
            assertThat(took).as("until the deadline").isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(300));
            assertThat(took).as("and not for the whole time of a request").isLessThan(TimeUnit.SECONDS.toNanos(3));
            verify(toReplica).offer(any(DirectBuffer.class), eq(0), anyInt());
        } finally {
            readBack.close();
        }
    }

    @Test
    @DisplayName("the bean's read-back asks no replica when the process is stopping")
    @SuppressWarnings("unchecked")
    void theBeansReadBackGivesUpWhenTheProcessIsStopping() {
        ClusterSessionTransport shard = mock(ClusterSessionTransport.class);
        MatchingChannelCluster cluster = cluster(shard);
        Aeron aeron = mock(Aeron.class);
        when(cluster.aeron()).thenReturn(aeron);
        AeronClientTerminationGuard guard = mock(AeronClientTerminationGuard.class);
        when(guard.isTerminating()).thenReturn(true);
        ObjectProvider<AeronClientTerminationGuard> guards = mock(ObjectProvider.class);
        when(guards.getIfAvailable()).thenReturn(guard);

        GatewayReadBack readBack = readBack(cluster, guards);
        try {
            assertThatThrownBy(readBack::run).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stopping");
            verify(guard).isTerminating();
            verify(aeron, never()).addSubscription(anyString(), anyInt());
            verify(shard, never()).openEpoch(anyLong());
        } finally {
            readBack.close();
        }
    }

    @Test
    @DisplayName("the bean fetches the Logons' tails on eight daemon threads of its own: eight Logons are fetched "
            + "at once, and a ninth waits its turn")
    @SuppressWarnings("unchecked")
    void theBeanFetchesTheTailsOnEightThreads() throws InterruptedException {
        MatchingChannelCluster cluster = cluster(mock(ClusterSessionTransport.class));
        // A stopping process: every tail is "no replica" at once, with no replica asked.
        AeronClientTerminationGuard guard = mock(AeronClientTerminationGuard.class);
        when(guard.isTerminating()).thenReturn(true);
        ObjectProvider<AeronClientTerminationGuard> guards = mock(ObjectProvider.class);
        when(guards.getIfAvailable()).thenReturn(guard);
        ArtioMarketAcceptor acceptor = mock(ArtioMarketAcceptor.class);
        // The poller's thread is played by this test's thread: work given by it is done at once, and
        // work that a fetch thread gives waits in a queue, after the thread has been held a while.
        ArtioOutboundEventPoller poller = mock(ArtioOutboundEventPoller.class);
        Thread test = Thread.currentThread();
        Queue<Runnable> work = new ConcurrentLinkedQueue<>();
        CountDownLatch eight = new CountDownLatch(8);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger fetched = new AtomicInteger();
        Set<String> threads = ConcurrentHashMap.newKeySet();
        doAnswer(call -> {
            Runnable task = call.getArgument(0);
            if (Thread.currentThread() == test) {
                task.run();
                return null;
            }
            if (Thread.currentThread().getName().startsWith("gateway-waiting-reports")) {
                threads.add(Thread.currentThread().getName() + (Thread.currentThread().isDaemon() ? " daemon" : ""));
                fetched.incrementAndGet();
                eight.countDown();
                release.await(30, TimeUnit.SECONDS);
            }
            work.add(task); // a fetch's result, or a Logon's time-out
            return null;
        }).when(poller).betweenEvents(any());
        GatewayReadBack readBack = new GatewayReadBackConfiguration().gatewayReadBack(
                environment(REPLICAS, "hostA:9101"), cluster, poller,
                new OrderContextStore(), mock(ObjectProvider.class), mock(ObjectProvider.class),
                mock(InstrumentService.class), acceptor, new ExecIdGenerator(0L), mock(ObjectProvider.class),
                mock(ObjectProvider.class), mock(VenueClock.class), guards, new OeLogonAuthenticationRef(),
                new SessionRegistry(),
                none(), none(), none(), none(), none(), none(), none(), none(), none(), none(), none());
        ArgumentCaptor<SessionReports> reports = ArgumentCaptor.forClass(SessionReports.class);
        verify(acceptor).setSessionReports(reports.capture());
        GatewayLogons logons = (GatewayLogons) reports.getValue();
        List<String> said = new CopyOnWriteArrayList<>();
        GatewayLogons.Answer answer = new GatewayLogons.Answer() {
            @Override
            public void accept() {
                said.add("accept");
            }

            @Override
            public void refuse(final String text) {
                said.add(text);
            }
        };
        try {
            for (int i = 1; i <= 9; i++) {
                logons.onLogon("FIRM" + i, 1, i, answer);
            }

            assertThat(eight.await(10, TimeUnit.SECONDS)).as("eight fetches at once").isTrue();
            long settle = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (System.nanoTime() < settle) {
                Thread.onSpinWait();
            }
            assertThat(fetched).as("the ninth waits for a thread").hasValue(8);
            assertThat(threads).as("eight threads of the bean's own").hasSize(8)
                    .allMatch(name -> name.matches("gateway-waiting-reports-[1-8] daemon"));
            assertThat(said).as("a Logon is answered on the poller's thread only").isEmpty();

            release.countDown();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (said.size() < 9 && System.nanoTime() < until) {
                Runnable next = work.poll();
                if (next != null) {
                    next.run();
                }
            }
            assertThat(said).hasSize(9).containsOnly(GatewayLogons.NO_REPLICA_TEXT);
            assertThat(threads).as("no ninth thread").hasSize(8);
        } finally {
            release.countDown();
            readBack.close();
        }
    }

    private static MatchingChannelCluster cluster(final ClusterSessionTransport shard) {
        MatchingChannelCluster cluster = mock(MatchingChannelCluster.class);
        MatchingChannelCluster.Settings settings = mock(MatchingChannelCluster.Settings.class);
        when(cluster.settings()).thenReturn(settings);
        when(settings.egressChannel()).thenReturn("aeron:udp?endpoint=gw1:0");
        when(settings.producerId()).thenReturn(7);
        when(cluster.shardTransports()).thenReturn(List.of(shard));
        return cluster;
    }

    @SuppressWarnings("unchecked")
    private static GatewayReadBack readBack(final MatchingChannelCluster cluster,
            final ObjectProvider<AeronClientTerminationGuard> guard) {
        return new GatewayReadBackConfiguration().gatewayReadBack(environment(REPLICAS, "hostA:9101"), cluster,
                mock(ArtioOutboundEventPoller.class), new OrderContextStore(), mock(ObjectProvider.class),
                mock(ObjectProvider.class), mock(InstrumentService.class), mock(ArtioMarketAcceptor.class),
                new ExecIdGenerator(0L), mock(ObjectProvider.class), mock(ObjectProvider.class),
                mock(VenueClock.class), guard, new OeLogonAuthenticationRef(), new SessionRegistry(),
                none(), none(), none(),
                none(), none(), none(), none(), none(), none(), none(), none());
    }

    private static GatewayLogons logons(final WaitingReports waiting, final ArtioOutboundEventPoller poller,
            final List<String> asked, final List<Long> deadlines, final @Nullable List<TailReport> tail) {
        return new GatewayLogons(waiting, (compId, places, deadlineNanos) -> {
            asked.add(compId + " " + places);
            deadlines.add(deadlineNanos);
            return tail;
        }, poller, Runnable::run, Runnable::run, (delay, task) -> { }, id -> "AAPL",
                (compId, connectionId, text) -> { }, Duration.ofSeconds(5));
    }

    private static SessionRegistry.SessionInfo session(final String compId, final SessionProtocol protocol) {
        return new SessionRegistry.SessionInfo("VENUE", compId, 7, SessionRegistry.SessionType.ORDER_ENTRY, Set.of(),
                false, RfqRole.REQUESTER, false, protocol);
    }

    private static Environment environment(final String... keyAndValue) {
        StandardEnvironment environment = new StandardEnvironment();
        if (keyAndValue.length == 2) {
            environment.getPropertySources().addFirst(new MapPropertySource("test",
                    Map.of(keyAndValue[0], keyAndValue[1])));
        }
        return environment;
    }

    /// T-0584: an absent risk bean (the firm tracker, the positions, the daily volumes, the checks).
    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> none() {
        return mock(ObjectProvider.class);
    }

}
