/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.etcd;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// Unit tests for [EtcdDeployStateStore#listDeployIds] over a mocked etcd client: the deploy ids are
/// the first key segment under the prefix, each once, in key order.
@Tag("unit")
class EtcdDeployStateStoreListTest {

    private static final String PREFIX = "/market/orchestrator/deploys/";

    private final Client client = mock(Client.class);
    private final KV kv = mock(KV.class);
    private final EtcdDeployStateStore store;

    EtcdDeployStateStoreListTest() {
        when(client.getKVClient()).thenReturn(kv);
        store = new EtcdDeployStateStore(client, PREFIX);
    }

    @Test
    @DisplayName("the key prefix must end with a slash")
    void prefixMustEndWithASlash() {
        assertThatThrownBy(() -> new EtcdDeployStateStore(client, "/deploys"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("keyPrefix must end with '/' — got /deploys");
    }

    @Test
    @DisplayName("each deploy is listed once, and keys outside it or without a step are skipped")
    void deployIdsAreListedOnce() {
        GetResponse response = mock(GetResponse.class);
        List<KeyValue> kvs = List.of(key(PREFIX + "d-1/h1:audit"), key(PREFIX + "d-1/h2:audit"),
            key("/elsewhere/d-9/h1:audit"), key(PREFIX + "loose"), key(PREFIX + "/h1:audit"),
            key(PREFIX + "d-2/h1:audit"));
        when(response.getKvs()).thenReturn(kvs);
        when(kv.get(any(ByteSequence.class), any(GetOption.class)))
            .thenReturn(CompletableFuture.completedFuture(response));
        assertThat(store.listDeployIds()).containsExactly("d-1", "d-2");
    }

    @Test
    @DisplayName("an etcd failure is a store failure naming what failed")
    void anEtcdFailureIsAStoreFailure() {
        when(kv.get(any(ByteSequence.class), any(GetOption.class)))
            .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("etcd down")));
        assertThatThrownBy(store::listDeployIds)
            .isInstanceOf(EtcdStoreException.class)
            .hasMessage("failed listing deploy ids")
            .hasCauseInstanceOf(ExecutionException.class);
    }

    private static KeyValue key(final String key) {
        KeyValue value = mock(KeyValue.class);
        when(value.getKey()).thenReturn(ByteSequence.from(key, StandardCharsets.UTF_8));
        return value;
    }
}
