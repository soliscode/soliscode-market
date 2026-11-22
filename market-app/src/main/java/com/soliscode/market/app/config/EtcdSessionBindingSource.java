/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.SessionBindingSource;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.WatchEvent;

/// T-0092 (Feature 036 §7.2) — the region's active session binding, read from the orchestrator's
/// record in etcd: `<prefix><region>/active-binding`, a JSON `SessionBinding` written by the
/// coordinator (`EtcdSessionBindingStore`). Only its `activeHostId` is read, so the venue does not
/// depend on the orchestrator's types.
///
/// The current value is read first, then the key is watched from the revision after it, so no
/// change between the two is missed.
public final class EtcdSessionBindingSource implements SessionBindingSource {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdSessionBindingSource.class);
    private static final Pattern ACTIVE_HOST = Pattern.compile("\"activeHostId\"\\s*:\\s*\"([^\"]*)\"");

    private final Client client;
    private final ByteSequence key;
    private Watch.@Nullable Watcher watcher;

    /// Connects to etcd.
    ///
    /// @param endpoints etcd endpoints, comma-separated
    /// @param keyPrefix the binding records' prefix, e.g. `/market/orchestrator/session/`
    /// @param region the venue's region
    public EtcdSessionBindingSource(final String endpoints, final String keyPrefix, final String region) {
        this.client = Client.builder().endpoints(endpoints.split(",")).build();
        this.key = ByteSequence.from(keyPrefix + region + "/active-binding", StandardCharsets.UTF_8);
    }

    @Override
    public void watch(final Consumer<@Nullable String> listener) {
        long revision;
        try {
            GetResponse current = client.getKVClient().get(key).get(10, TimeUnit.SECONDS);
            List<KeyValue> kvs = current.getKvs();
            listener.accept(kvs.isEmpty() ? null : activeHost(kvs.get(0).getValue()));
            revision = current.getHeader().getRevision();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading the session binding", e);
        } catch (final ExecutionException | TimeoutException e) {
            throw new IllegalStateException("could not read the session binding " + key, e);
        }
        watcher = client.getWatchClient().watch(key, WatchOption.builder().withRevision(revision + 1).build(),
                response -> {
                    for (final WatchEvent event : response.getEvents()) {
                        listener.accept(event.getEventType() == WatchEvent.EventType.PUT
                                ? activeHost(event.getKeyValue().getValue()) : null);
                    }
                },
                error -> LOG.error("Session binding watch on {} failed", key, error));
    }

    /// The `activeHostId` of a binding record.
    static @Nullable String activeHost(final ByteSequence value) {
        Matcher matcher = ACTIVE_HOST.matcher(value.toString(StandardCharsets.UTF_8));
        return matcher.find() ? matcher.group(1) : null;
    }

    @Override
    public void close() {
        Watch.@Nullable Watcher w = watcher;
        if (w != null) {
            w.close();
        }
        client.close();
    }
}
