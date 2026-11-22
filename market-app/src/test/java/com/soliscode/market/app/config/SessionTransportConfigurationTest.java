/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.app.MarketPropertiesStubs;
import com.soliscode.market.transport.chronicle.ChronicleQueueTransport;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.InProcessTransport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The session-side matching transport of a role-driven session process
/// ([SessionTransportConfiguration#matchingTransport]), by `market.transport.matching-channel.type`.
@Tag("unit")
class SessionTransportConfigurationTest {

    @TempDir
    Path dir;

    @Test
    @DisplayName("IN_PROCESS gives in-JVM queues")
    void inProcessGivesInJvmQueues() {
        try (Transport<MatchingCommand, MatchingEvent> transport = transport("IN_PROCESS", "", noCluster())) {
            assertThat(transport).isInstanceOf(InProcessTransport.class);
        }
    }

    @Test
    @DisplayName("CHRONICLE gives the queue pair under the chronicle path, and needs the path")
    void chronicleGivesTheQueuePairUnderThePath() {
        try (Transport<MatchingCommand, MatchingEvent> transport = transport("chronicle", dir.toString(),
                noCluster())) {
            assertThat(transport).isInstanceOf(ChronicleQueueTransport.class);
        }
        assertThatThrownBy(() -> transport("CHRONICLE", " ", noCluster()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("chronicle-path");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("CLUSTER gives the matching cluster channel's transport")
    void clusterGivesTheClusterChannelsTransport() {
        Transport<MatchingCommand, MatchingEvent> clusterTransport = mock(Transport.class);
        MatchingChannelCluster cluster = mock(MatchingChannelCluster.class);
        when(cluster.transport()).thenReturn(clusterTransport);
        ObjectProvider<MatchingChannelCluster> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(cluster);

        assertThat(transport("CLUSTER", "", provider)).isSameAs(clusterTransport);
    }

    @SuppressWarnings("unchecked")
    private static Transport<MatchingCommand, MatchingEvent> transport(final String type, final String path,
            final ObjectProvider<MatchingChannelCluster> cluster) {
        return new SessionTransportConfiguration(type, path, "SBE").matchingTransport(
                MarketPropertiesStubs.inProcessTransport(), new SbeCodec(), mock(ObjectProvider.class), cluster);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<MatchingChannelCluster> noCluster() {
        return mock(ObjectProvider.class);
    }
}
