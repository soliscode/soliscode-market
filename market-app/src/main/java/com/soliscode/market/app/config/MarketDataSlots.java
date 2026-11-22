/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.watch.WatchEvent;

/// T-0266 — which slot of the market-data layer this process holds, read from the coordinator's
/// slot bindings in etcd: one record per slot, `<prefix>slots/<slot>`, a JSON
/// `MarketDataSlotBinding` whose `process` names the market-data process (by its number) that holds
/// it. Only that field is read, so the venue does not depend on the orchestrator's types.
///
/// A process holds at most one slot; one that holds none is a spare. The current records are read
/// first, then the prefix is watched from the revision after them, so no change between the two is
/// missed. The listener hears this process's slot (-1 for none) each time it changes.
public final class MarketDataSlots implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataSlots.class);
    private static final Pattern PROCESS = Pattern.compile("\"process\"\\s*:\\s*(\\d+)");

    private final Client client;
    private final String slotsPrefix;
    private final int process;
    private final Map<Integer, Integer> holders = new ConcurrentHashMap<>();
    private volatile int slot = -1;
    private Watch.@Nullable Watcher watcher;
    private IntConsumer listener = held -> { };

    /// Connects to etcd.
    ///
    /// @param clientArg the etcd client
    /// @param keyPrefix the market-data records' prefix, e.g. `/market/orchestrator/market-data/<region>/`
    /// @param processArg this process's number
    public MarketDataSlots(final Client clientArg, final String keyPrefix, final int processArg) {
        this.client = clientArg;
        this.slotsPrefix = keyPrefix + "slots/";
        this.process = processArg;
    }

    /// Reads the bindings and watches them.
    ///
    /// @param listenerArg hears this process's slot, -1 for none, whenever it changes
    public void start(final IntConsumer listenerArg) {
        this.listener = listenerArg;
        ByteSequence prefix = ByteSequence.from(slotsPrefix, StandardCharsets.UTF_8);
        long revision;
        try {
            GetResponse current = client.getKVClient().get(prefix, GetOption.builder().isPrefix(true).build())
                    .get(10, TimeUnit.SECONDS);
            for (final KeyValue kv : current.getKvs()) {
                put(kv.getKey(), kv.getValue());
            }
            revision = current.getHeader().getRevision();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading the market-data slots", e);
        } catch (final ExecutionException | TimeoutException e) {
            throw new IllegalStateException("could not read the market-data slots under " + slotsPrefix, e);
        }
        recompute();
        watcher = client.getWatchClient().watch(prefix,
                WatchOption.builder().isPrefix(true).withRevision(revision + 1).build(),
                response -> {
                    for (final WatchEvent event : response.getEvents()) {
                        if (event.getEventType() == WatchEvent.EventType.PUT) {
                            put(event.getKeyValue().getKey(), event.getKeyValue().getValue());
                        } else {
                            Integer s = slotOf(event.getKeyValue().getKey());
                            if (s != null) {
                                holders.remove(s);
                            }
                        }
                    }
                    recompute();
                },
                error -> LOG.error("Market-data slot watch on {} failed", slotsPrefix, error));
    }

    /// This process's slot.
    ///
    /// @return the slot, or -1 for none
    public int slot() {
        return slot;
    }

    /// This process's number.
    ///
    /// @return the number
    public int process() {
        return process;
    }

    private void put(final ByteSequence key, final ByteSequence value) {
        Integer s = slotOf(key);
        if (s == null) {
            return;
        }
        Matcher matcher = PROCESS.matcher(value.toString(StandardCharsets.UTF_8));
        if (matcher.find()) {
            holders.put(s, Integer.parseInt(matcher.group(1)));
        } else {
            holders.remove(s);
        }
    }

    private @Nullable Integer slotOf(final ByteSequence key) {
        String text = key.toString(StandardCharsets.UTF_8);
        if (!text.startsWith(slotsPrefix)) {
            return null;
        }
        try {
            return Integer.parseInt(text.substring(slotsPrefix.length()));
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    private synchronized void recompute() {
        int held = -1;
        for (final Map.Entry<Integer, Integer> entry : holders.entrySet()) {
            if (entry.getValue() == process && (held < 0 || entry.getKey() < held)) {
                held = entry.getKey();
            }
        }
        if (held != slot) {
            LOG.info("Market-data process {}: slot {} -> {}", process, slot, held);
            slot = held;
            listener.accept(held);
        }
    }

    @Override
    public void close() {
        Watch.@Nullable Watcher w = watcher;
        if (w != null) {
            w.close();
        }
    }
}
