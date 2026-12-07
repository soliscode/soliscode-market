/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0599 (ADR 062, "Settings") — a shard's members from its ingress endpoints, by the cluster's port layout.
@Tag("unit")
class ShardSourceTest {

    @Test
    @DisplayName("the members' hosts and the base port come back from the ingress endpoints")
    void theMembersHostsAndTheBasePortComeBackFromTheIngressEndpoints() {
        ShardSource written = new ShardSource(List.of("a", "b", "c"), 41500);

        ShardSource read = ShardSource.ofIngressEndpoints(written.ingressEndpoints());

        assertThat(read).isEqualTo(written);
        assertThat(ShardSource.ofIngressEndpoints(" 1=b:41511, 0=a:41501 "))
                .as("in any order, with spaces").isEqualTo(new ShardSource(List.of("a", "b"), 41500));
        assertThat(ShardSource.ofIngressEndpoints("0=::1:9001").hosts()).as("the port after the last colon")
                .containsExactly("::1");
    }

    @Test
    @DisplayName("endpoints not of one shard in the port layout are refused")
    void endpointsNotOfOneShardInThePortLayoutAreRefused() {
        assertThatThrownBy(() -> ShardSource.ofIngressEndpoints("a:41501")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("id=host:port");
        assertThatThrownBy(() -> ShardSource.ofIngressEndpoints("0=a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShardSource.ofIngressEndpoints("0=a:41501,1=b:41512"))
                .as("two base ports").isInstanceOf(IllegalArgumentException.class).hasMessageContaining("port layout");
        assertThatThrownBy(() -> ShardSource.ofIngressEndpoints("0=a:41501,0=b:41511"))
                .as("a member twice").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShardSource.ofIngressEndpoints("2=a:41521"))
                .as("an id beyond the members").isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ShardSource.ofIngressEndpoints("-1=a:41491"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
