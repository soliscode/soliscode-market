/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.convert.support.ConfigurableConversionService;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.ClusterSessionTransport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0423: the checks made before matching's cluster channel and etcd lease are connected.
@Tag("unit")
class MatchingChannelSettingsTest {

    @Test
    @DisplayName("T-0543: a gateway's shard transports stop at a restore and send alive entries; any producer's "
            + "fence stops the process through the guard, with the shard and the reason")
    void aGatewaysTransportsAreWatched() throws InterruptedException {
        List<Integer> exits = new CopyOnWriteArrayList<>();
        AeronClientTerminationGuard guard = new AeronClientTerminationGuard(60_000L, 60_000L, exits::add, code -> { });
        ClusterSessionTransport shard = mock(ClusterSessionTransport.class);
        StandardEnvironment gateway = new StandardEnvironment();
        gateway.setActiveProfiles("session-active");
        gateway.setConversionService(
                (ConfigurableConversionService) ApplicationConversionService.getSharedInstance());
        gateway.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("market.session.alive-interval", "3s")));

        MatchingChannelCluster.watch(new ClusterSessionTransport[] {shard}, gateway, guard, "session");

        verify(shard).stopAtRestore();
        verify(shard).aliveEvery(3_000_000_000L);
        ArgumentCaptor<ClusterCommandClient.FenceListener> listener =
                ArgumentCaptor.forClass(ClusterCommandClient.FenceListener.class);
        verify(shard).onFenced(listener.capture());
        listener.getValue().onFenced(ClusterCommandClient.Fenced.LOG_RESTORED);
        listener.getValue().onFenced(ClusterCommandClient.Fenced.NEWER_EPOCH);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (exits.isEmpty() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5);
        }
        assertThat(exits).as("T-0522: a restored log is a stop to read back, and the first stop wins")
                .containsExactly(AeronClientTerminationGuard.READ_BACK_EXIT_CODE);

        // T-0522 (ADR 057, section 7): a newer epoch, and only that, stops with the fenced status.
        List<Integer> fencedExits = new CopyOnWriteArrayList<>();
        AeronClientTerminationGuard fencedGuard =
                new AeronClientTerminationGuard(60_000L, 60_000L, fencedExits::add, code -> { });
        ClusterSessionTransport fencedShard = mock(ClusterSessionTransport.class);
        MatchingChannelCluster.watch(new ClusterSessionTransport[] {fencedShard}, gateway, fencedGuard, "session");
        verify(fencedShard).onFenced(listener.capture());
        listener.getValue().onFenced(ClusterCommandClient.Fenced.NEWER_EPOCH);
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (fencedExits.isEmpty() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5);
        }
        assertThat(fencedExits).containsExactly(AeronClientTerminationGuard.FENCED_EXIT_CODE);

        // Any other producer (the admin process): fenced the same way, but no alive entry, and it
        // opens its epoch again after a restore. With no guard a fence is only logged.
        ClusterSessionTransport admin = mock(ClusterSessionTransport.class);
        MatchingChannelCluster.watch(new ClusterSessionTransport[] {admin}, new StandardEnvironment(), null,
                "admin");
        verify(admin, never()).stopAtRestore();
        verify(admin, never()).aliveEvery(anyLong());
        verify(admin).onFenced(listener.capture());
        assertThatCode(() -> listener.getValue().onFenced(ClusterCommandClient.Fenced.NEWER_EPOCH))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("T-0513: a gateway holds each shard's output, up to the kept-records setting, and stops through "
            + "the guard when the leader can no longer fill a hole in it; another producer holds nothing")
    void aGatewayHoldsItsOutputAndStopsWhenItIsLost() throws InterruptedException {
        List<Integer> exits = new CopyOnWriteArrayList<>();
        AeronClientTerminationGuard guard = new AeronClientTerminationGuard(60_000L, 60_000L, exits::add, code -> { });
        ClusterSessionTransport first = mock(ClusterSessionTransport.class);
        ClusterSessionTransport second = mock(ClusterSessionTransport.class);
        StandardEnvironment gateway = new StandardEnvironment();
        gateway.setActiveProfiles("session-active");
        gateway.setConversionService(
                (ConfigurableConversionService) ApplicationConversionService.getSharedInstance());

        MatchingChannelCluster.watch(new ClusterSessionTransport[] {first}, gateway, guard, "session");
        verify(first).holdOutput(1_000_000L);

        gateway.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("market.session.read-back.kept-records", "5000")));
        MatchingChannelCluster.watch(new ClusterSessionTransport[] {first, second}, gateway, guard, "session");
        verify(first).holdOutput(5_000L);
        verify(second).holdOutput(5_000L);
        ArgumentCaptor<Runnable> lost = ArgumentCaptor.forClass(Runnable.class);
        verify(second).onOutputLost(lost.capture());
        assertThat(exits).as("nothing stops while the output is whole").isEmpty();

        lost.getValue().run();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (exits.isEmpty() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(5);
        }
        assertThat(exits).as("it stops to read back at its next start (T-0522: status 72, counted)")
                .containsExactly(AeronClientTerminationGuard.READ_BACK_EXIT_CODE);

        // With no guard the loss is only logged.
        ClusterSessionTransport unguarded = mock(ClusterSessionTransport.class);
        MatchingChannelCluster.watch(new ClusterSessionTransport[] {unguarded}, gateway, null, "session");
        verify(unguarded).onOutputLost(lost.capture());
        assertThatCode(() -> lost.getValue().run()).doesNotThrowAnyException();

        // Any other producer (the admin process) builds no state from the output: it holds nothing.
        ClusterSessionTransport admin = mock(ClusterSessionTransport.class);
        MatchingChannelCluster.watch(new ClusterSessionTransport[] {admin}, new StandardEnvironment(), guard,
                "admin");
        verify(admin, never()).holdOutput(anyLong());
        verify(admin, never()).onOutputLost(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("T-0543: a process that is given the epoch setting does not start, and the message names it; "
            + "without it the settings are read, with the process's start time for its ids")
    void theEpochSettingStopsTheStart() {
        Map<String, Object> settings = new java.util.HashMap<>();
        settings.put("market.transport.matching-channel.cluster.ingress-endpoints", "0=localhost:9002");
        settings.put("market.transport.matching-channel.cluster.output-channel", "aeron:udp?endpoint=localhost:9100");
        settings.put("market.transport.matching-channel.cluster.producer-id", "1");
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));

        MatchingChannelCluster.Settings read = MatchingChannelCluster.Settings.of(environment);
        assertThat(read.producerId()).isEqualTo(1);

        settings.put("market.transport.matching-channel.cluster.epoch", "12345");
        assertThatThrownBy(() -> MatchingChannelCluster.Settings.of(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.transport.matching-channel.cluster.epoch")
                .hasMessageContaining("removed");
    }

    @Test
    @DisplayName("T-0522: a producer id is 0 to 4095, and a session process's is a gateway's, 1 to 4093 (T-0588)")
    void theProducerIdIsChecked() {
        Map<String, Object> settings = new java.util.HashMap<>();
        settings.put("market.transport.matching-channel.cluster.ingress-endpoints", "0=localhost:9002");
        settings.put("market.transport.matching-channel.cluster.output-channel", "aeron:udp?endpoint=localhost:9100");
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));

        for (final String ok : List.of("0", "1", "4095")) {
            settings.put("market.transport.matching-channel.cluster.producer-id", ok);
            assertThat(MatchingChannelCluster.Settings.of(environment).producerId()).isEqualTo(Integer.parseInt(ok));
        }
        for (final String bad : List.of("-1", "4096", "x")) {
            settings.put("market.transport.matching-channel.cluster.producer-id", bad);
            assertThatThrownBy(() -> MatchingChannelCluster.Settings.of(environment))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("market.transport.matching-channel.cluster.producer-id");
        }

        environment.setActiveProfiles("session-active");
        settings.put("market.transport.matching-channel.cluster.producer-id", "4093");
        assertThat(MatchingChannelCluster.Settings.of(environment).producerId()).isEqualTo(4093);
        for (final String bad : List.of("0", "4094", "4095")) {
            settings.put("market.transport.matching-channel.cluster.producer-id", bad);
            assertThatThrownBy(() -> MatchingChannelCluster.Settings.of(environment))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("from 1 to 4093 in a session process")
                    .hasMessageContaining("4094 is the deciding replica's");
        }
    }

    @Test
    @DisplayName("every instrument must be on one of the venue's shards")
    void routeWithinTheShards() {
        assertThatCode(() -> MatchingChannelCluster.checkRoute(new int[] {0, 1, 1, 0}, 2))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> MatchingChannelCluster.checkRoute(new int[] {0, 2}, 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("instrument 1 is on shard 2; market.transport.matching-channel.cluster.shards is 2");
    }

    @Test
    @DisplayName("an etcd lease needs its endpoints")
    void etcdLeaseNeedsEndpoints() {
        LeaseProperties.EtcdConfig etcd = new LeaseProperties.EtcdConfig(List.of("http://etcd:2379"));
        assertThat(MatchingTransportConfiguration.etcdEndpoints(
                new LeaseProperties(LeaseProperties.LeaseType.ETCD, 5, 1, etcd))).containsExactly("http://etcd:2379");

        for (final LeaseProperties lease : List.of(
                new LeaseProperties(LeaseProperties.LeaseType.ETCD, 5, 1, null),
                new LeaseProperties(LeaseProperties.LeaseType.ETCD, 5, 1, new LeaseProperties.EtcdConfig(null)),
                new LeaseProperties(LeaseProperties.LeaseType.ETCD, 5, 1, new LeaseProperties.EtcdConfig(List.of())))) {
            assertThatThrownBy(() -> MatchingTransportConfiguration.etcdEndpoints(lease))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("market.lease.type=ETCD requires market.lease.etcd.endpoints");
        }
    }
}
