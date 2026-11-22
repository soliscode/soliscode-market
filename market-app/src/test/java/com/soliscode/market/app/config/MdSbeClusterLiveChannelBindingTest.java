/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.marketdata.ClusterFeedSequence;
import com.soliscode.market.marketdata.sbe.ClusterLineChannelBinding;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0266 / T-0423 — the live channel of a scaled-out market-data process: each shard's line A
/// and line B on their own stream ids, opened on the process's Aeron client when its slot gives
/// it a line.
@Tag("unit")
final class MdSbeClusterLiveChannelBindingTest {

    private static final String LIVE_A = "aeron:udp?endpoint=239.1.1.1:4000";
    private static final String LIVE_B = "aeron:udp?endpoint=239.1.1.2:4000";

    private final Aeron aeron = mock(Aeron.class);

    @Test
    @DisplayName("each shard has a line A and a line B endpoint, opened on the process's client")
    void eachShardHasALineAAndALineBEndpointOpenedOnTheProcesssClient() {
        when(aeron.addExclusivePublication(anyString(), anyInt())).thenAnswer(i -> mock(ExclusivePublication.class));

        ClusterLineChannelBinding binding = binding(LIVE_B, 2);

        assertThat(binding.endpoints()).containsExactly(LIVE_A + ";stream=10", LIVE_B + ";stream=20",
                LIVE_A + ";stream=110", LIVE_B + ";stream=120");
        binding.line(ClusterLineChannelBinding.Line.A);
        verify(aeron).addExclusivePublication(LIVE_A, 10);
        verify(aeron).addExclusivePublication(LIVE_A, 110);
        binding.line(ClusterLineChannelBinding.Line.B);
        verify(aeron).addExclusivePublication(LIVE_B, 20);
        verify(aeron).addExclusivePublication(LIVE_B, 120);
        binding.close();
        verify(aeron, org.mockito.Mockito.never()).close();
    }

    @Test
    @DisplayName("slots need a line B channel")
    void slotsNeedALineBChannel() {
        assertThatThrownBy(() -> binding("", 1)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("live-b");
        assertThatThrownBy(() -> binding("  ", 1)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("live-b");
    }

    @SuppressWarnings("unchecked")
    private ClusterLineChannelBinding binding(final String liveB, final int shards) {
        ObjectProvider<Aeron> clients = mock(ObjectProvider.class);
        when(clients.getIfAvailable()).thenReturn(aeron);
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test",
                Map.of("market.transport.matching-channel.cluster.shards", String.valueOf(shards))));
        MdSbeProperties properties = new MdSbeProperties(true,
                new MdSbeProperties.DefaultPlugin(true,
                        new MdSbeProperties.DefaultPlugin.Channels(LIVE_A, 10, liveB, 20, "", 3),
                        MdSbeProperties.DefaultPlugin.Encode.defaults(),
                        MdSbeProperties.DefaultPlugin.Retransmission.defaults(),
                        MdSbeProperties.DefaultPlugin.Snapshot.defaults()),
                MdSbeProperties.ControlPlane.defaults());
        return new MdSbeConfiguration().mdSbeClusterLiveChannelBinding(clients, mock(ArtioProperties.class),
                mock(AeronClientTerminationGuard.class), properties, new ClusterFeedSequence(), environment);
    }
}
