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
        assertThat(exits).containsExactly(AeronClientTerminationGuard.FENCED_EXIT_CODE);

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
        assertThat(read.startSeconds()).isCloseTo(MatchingChannelCluster.secondsNow(),
                org.assertj.core.data.Offset.offset(5));

        settings.put("market.transport.matching-channel.cluster.epoch", "12345");
        assertThatThrownBy(() -> MatchingChannelCluster.Settings.of(environment))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.transport.matching-channel.cluster.epoch")
                .hasMessageContaining("removed");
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
