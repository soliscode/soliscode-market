/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0423: the checks made before matching's cluster channel and etcd lease are connected.
@Tag("unit")
class MatchingChannelSettingsTest {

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
