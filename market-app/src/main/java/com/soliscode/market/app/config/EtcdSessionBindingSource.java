/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;
import com.soliscode.market.session.SessionBindingSource;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.op.Cmp;
import io.etcd.jetcd.op.CmpTarget;
import io.etcd.jetcd.op.Op;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.WatchEvent;

/// T-0092 (Feature 036 §7.2) — the region's active session binding, read from the orchestrator's
/// record in etcd: `<prefix><region>/active-binding`, a JSON `SessionBinding` written by the
/// coordinator (`EtcdSessionBindingStore`). Only its `activeHostId` is read, so the venue does not
/// depend on the orchestrator's types.
///
/// The current value is read first, then the key is watched from the revision after it, so no
/// change between the two is missed.
///
/// T-0522 (ADR 057, section 6): one binding for each gateway. Gateway 1's is the key above, so that a
/// takeover made before the upgrade still holds; gateway `g` of 2 or more has
/// `<prefix><region>/gateway-<g>/active-binding`. A read waits for etcd when it is out of reach, and
/// a process that may start a deployment creates its gateway's binding only if none exists.
public final class EtcdSessionBindingSource implements SessionBindingSource {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdSessionBindingSource.class);
    private static final Pattern ACTIVE_HOST = Pattern.compile("\"activeHostId\"\\s*:\\s*\"([^\"]*)\"");

    private static final long RETRY_MILLIS = 1_000L;

    private final Client client;
    private final ByteSequence key;
    private final String region;
    /// T-0522: the watch's events are handed to this thread, never handled on etcd's event loop: the
    /// takeover they start reads the binding from etcd again, which would wait for that event loop.
    private final ExecutorService events = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("session-binding").factory());
    private Watch.@Nullable Watcher watcher;

    /// Connects to etcd.
    ///
    /// @param endpoints etcd endpoints, comma-separated
    /// @param keyPrefix the binding records' prefix, e.g. `/market/orchestrator/session/`
    /// @param regionArg the venue's region
    public EtcdSessionBindingSource(final String endpoints, final String keyPrefix, final String regionArg) {
        this(endpoints, keyPrefix, regionArg, 1);
    }

    /// Connects to etcd, for one gateway's binding (T-0522).
    ///
    /// @param endpoints etcd endpoints, comma-separated
    /// @param keyPrefix the binding records' prefix, e.g. `/market/orchestrator/session/`
    /// @param regionArg the venue's region
    /// @param gateway the gateway, from 1
    public EtcdSessionBindingSource(final String endpoints, final String keyPrefix, final String regionArg,
            final int gateway) {
        this.client = Client.builder().endpoints(endpoints.split(",")).build();
        this.key = ByteSequence.from(key(keyPrefix, regionArg, gateway), StandardCharsets.UTF_8);
        this.region = regionArg;
    }

    /// The key of a gateway's binding (T-0522): gateway 1's is the region's key from before several
    /// gateways, the others' have the gateway in their path.
    ///
    /// @param keyPrefix the binding records' prefix
    /// @param region the venue's region
    /// @param gateway the gateway, from 1
    /// @return the key
    public static String key(final String keyPrefix, final String region, final int gateway) {
        return keyPrefix + region + (gateway <= 1 ? "" : "/gateway-" + gateway) + "/active-binding";
    }

    @Override
    public void watch(final Consumer<@Nullable String> listener) {
        GetResponse current = current();
        List<KeyValue> kvs = current.getKvs();
        listener.accept(kvs.isEmpty() ? null : activeHost(kvs.get(0).getValue()));
        long revision = current.getHeader().getRevision();
        watcher = client.getWatchClient().watch(key, WatchOption.builder().withRevision(revision + 1).build(),
                response -> {
                    for (final WatchEvent event : response.getEvents()) {
                        String host = event.getEventType() == WatchEvent.EventType.PUT
                                ? activeHost(event.getKeyValue().getValue()) : null;
                        events.execute(() -> listener.accept(host));
                    }
                },
                error -> LOG.error("Session binding watch on {} failed", key, error));
    }

    @Override
    public @Nullable String read() {
        List<KeyValue> kvs = current().getKvs();
        return kvs.isEmpty() ? null : activeHost(kvs.get(0).getValue());
    }

    @Override
    public void createIfAbsent(final String hostId) {
        // The orchestrator's SessionBinding record, as its coordinator writes it.
        String json = "{\"region\":\"" + region + "\",\"activeHostId\":\"" + hostId + "\",\"boundAtEpochMillis\":"
                + RealTime.millis() + ",\"boundByOperator\":\"first-start\"}";
        while (true) {
            try {
                boolean created = client.getKVClient().txn()
                        .If(new Cmp(key, Cmp.Op.EQUAL, CmpTarget.version(0)))
                        .Then(Op.put(key, ByteSequence.from(json, StandardCharsets.UTF_8), PutOption.DEFAULT))
                        .commit().get(10, TimeUnit.SECONDS).isSucceeded();
                LOG.info("Session binding {}: {}", key, created ? "created, naming " + hostId
                        : "already there; not changed");
                return;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted creating the session binding", e);
            } catch (final ExecutionException | TimeoutException e) {
                waitForEtcd("create", e);
            }
        }
    }

    /// The key's current value, from etcd itself: waited for while etcd is out of reach.
    private GetResponse current() {
        while (true) {
            try {
                return client.getKVClient().get(key).get(10, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted reading the session binding", e);
            } catch (final ExecutionException | TimeoutException e) {
                waitForEtcd("read", e);
            }
        }
    }

    private void waitForEtcd(final String what, final Exception cause) {
        LOG.warn("Session binding {}: could not {} it ({}); trying again in {} ms: no binding is assumed", key,
                what, cause.toString(), RETRY_MILLIS);
        try {
            Thread.sleep(RETRY_MILLIS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted waiting for etcd", e);
        }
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
        events.shutdownNow();
        client.close();
    }
}
