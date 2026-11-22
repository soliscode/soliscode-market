/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Response;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.kv.PutResponse;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.WatchEvent;
import io.etcd.jetcd.watch.WatchResponse;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0423 — a mocked etcd [Client] for the market-data records' unit tests: a prefix read returns
/// the records set with [#record], a put is recorded in [#puts], and the watch's listener is
/// captured so that a test can deliver events with [#deliver].
final class MockEtcd {

    private final Client client = mock(Client.class);
    private final KV kv = mock(KV.class);
    private final Watch watch = mock(Watch.class);
    private final Watch.Watcher watcher = mock(Watch.Watcher.class);
    private final Map<String, String> records = new LinkedHashMap<>();
    private final Map<String, String> puts = new LinkedHashMap<>();
    private final List<String> putOrder = new ArrayList<>();

    MockEtcd() {
        when(client.getKVClient()).thenReturn(kv);
        when(client.getWatchClient()).thenReturn(watch);
        when(kv.get(any(ByteSequence.class), any(GetOption.class))).thenAnswer(invocation -> {
            List<KeyValue> kvs = new ArrayList<>();
            for (final Map.Entry<String, String> entry : records.entrySet()) {
                kvs.add(keyValue(entry.getKey(), entry.getValue()));
            }
            GetResponse response = mock(GetResponse.class);
            when(response.getKvs()).thenReturn(kvs);
            Response.Header header = mock(Response.Header.class);
            when(header.getRevision()).thenReturn(41L);
            when(response.getHeader()).thenReturn(header);
            return CompletableFuture.completedFuture(response);
        });
        when(kv.put(any(ByteSequence.class), any(ByteSequence.class))).thenAnswer(invocation -> {
            String key = invocation.getArgument(0, ByteSequence.class).toString(StandardCharsets.UTF_8);
            puts.put(key, invocation.getArgument(1, ByteSequence.class).toString(StandardCharsets.UTF_8));
            putOrder.add(key);
            return CompletableFuture.completedFuture(mock(PutResponse.class));
        });
        when(watch.watch(any(ByteSequence.class), any(WatchOption.class),
                ArgumentMatchers.<Consumer<WatchResponse>>any(),
                ArgumentMatchers.<Consumer<Throwable>>any())).thenReturn(watcher);
    }

    Client client() {
        return client;
    }

    Watch.Watcher watcher() {
        return watcher;
    }

    /// Sets a record the prefix read returns.
    void record(final String key, final String value) {
        records.put(key, value);
    }

    /// The last value put under each key.
    Map<String, String> puts() {
        return puts;
    }

    /// The keys put, in order, once per put.
    List<String> putOrder() {
        return putOrder;
    }

    /// Delivers a watch response of the given events to the captured listener.
    @SuppressWarnings("unchecked")
    void deliver(final WatchEvent... events) {
        ArgumentCaptor<Consumer<WatchResponse>> listener = ArgumentCaptor.forClass(Consumer.class);
        verify(watch).watch(any(ByteSequence.class), any(WatchOption.class), listener.capture(),
                ArgumentMatchers.<Consumer<Throwable>>any());
        WatchResponse response = mock(WatchResponse.class);
        when(response.getEvents()).thenReturn(List.of(events));
        listener.getValue().accept(response);
    }

    static WatchEvent put(final String key, final String value) {
        return event(WatchEvent.EventType.PUT, key, value);
    }

    static WatchEvent delete(final String key) {
        return event(WatchEvent.EventType.DELETE, key, "");
    }

    private static WatchEvent event(final WatchEvent.EventType type, final String key, final @Nullable String value) {
        WatchEvent event = mock(WatchEvent.class);
        when(event.getEventType()).thenReturn(type);
        KeyValue keyValue = keyValue(key, value == null ? "" : value);
        when(event.getKeyValue()).thenReturn(keyValue);
        return event;
    }

    private static KeyValue keyValue(final String key, final String value) {
        KeyValue keyValue = mock(KeyValue.class);
        when(keyValue.getKey()).thenReturn(ByteSequence.from(key, StandardCharsets.UTF_8));
        when(keyValue.getValue()).thenReturn(ByteSequence.from(value, StandardCharsets.UTF_8));
        return keyValue;
    }
}
