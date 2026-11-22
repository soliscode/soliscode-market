/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.ConfigKeyCatalog;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// Daemon that tails an `AdminBroadcastChannel` and applies each
/// admin-broadcast record to a local `InMemorySystemConfigService`
/// overlay. Feature 031 Phase 2.
///
/// Deployed on every non-primary process in Topology B/C (relay,
/// standby) so operator-driven config changes on the primary surface
/// on every peer within the Chronicle Queue propagation window.
///
/// Thread safety: this daemon owns its own thread; callers must not
/// drain the channel concurrently from elsewhere. `start()` and
/// `stop()` are idempotent and thread-safe.
public final class ConfigBroadcastTailer {

    private static final Logger LOG = LoggerFactory.getLogger(
            ConfigBroadcastTailer.class);

    private final AdminBroadcastChannel channel;
    private final InMemorySystemConfigService overlay;
    private final ConfigKeyCatalog catalog;
    private final String threadName;
    private final long parkNanosOnIdle;
    /// Additional dispatch handlers invoked AFTER the config dispatch for
    /// every record. Allows other admin-broadcast consumers (membership,
    /// future instrument service) to share the single daemon thread + the
    /// single `AdminBroadcastChannel` poll, avoiding Chronicle Queue
    /// `StoreTailer` contention that would occur with separate tailers.
    /// Feature 031 Phase 3b.2.
    private final List<Consumer<AdminBroadcastFrame.Decoded>> extraHandlers;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private @Nullable Thread thread;

    /// Creates a tailer wired to the given channel + overlay + catalog.
    ///
    /// @param channelArg         the broadcast channel to tail
    /// @param overlayArg         the local overlay to apply records to
    /// @param catalogArg         the typed-key catalog for resolving
    ///                        broadcast key-names back to `ConfigKey<?>`
    /// @param threadNameArg      the daemon thread name (for diagnostics)
    /// @param parkNanosOnIdleArg nanoseconds to park between empty polls
    public ConfigBroadcastTailer(final AdminBroadcastChannel channelArg,
                                 final InMemorySystemConfigService overlayArg,
                                 final ConfigKeyCatalog catalogArg,
                                 final String threadNameArg,
                                 final long parkNanosOnIdleArg) {
        this(channelArg, overlayArg, catalogArg, threadNameArg, parkNanosOnIdleArg, List.of());
    }

    /// Creates a tailer with one or more additional dispatch handlers.
    /// Each handler is invoked once per record, after the config dispatch.
    /// Exceptions thrown by handlers are logged but do not stop the loop.
    ///
    /// @param channelArg         the broadcast channel to tail
    /// @param overlayArg         the local overlay to apply records to
    /// @param catalogArg         the typed-key catalog
    /// @param threadNameArg      the daemon thread name
    /// @param parkNanosOnIdleArg nanoseconds to park between empty polls
    /// @param extraHandlersArg   additional per-record handlers
    public ConfigBroadcastTailer(final AdminBroadcastChannel channelArg,
                                 final InMemorySystemConfigService overlayArg,
                                 final ConfigKeyCatalog catalogArg,
                                 final String threadNameArg,
                                 final long parkNanosOnIdleArg,
                                 final List<Consumer<AdminBroadcastFrame.Decoded>> extraHandlersArg) {
        this.channel = required(channelArg, "channel");
        this.overlay = required(overlayArg, "overlay");
        this.catalog = required(catalogArg, "catalog");
        this.threadName = threadNameArg != null ? threadNameArg : "config-broadcast-tailer";
        this.parkNanosOnIdle = Math.max(parkNanosOnIdleArg, 1_000L);
        this.extraHandlers = extraHandlersArg != null ? List.copyOf(extraHandlersArg) : List.of();
    }

    /// Starts the daemon tailer thread. Idempotent.
    public synchronized void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        thread = new Thread(this::loop, threadName);
        thread.setDaemon(true);
        thread.start();
        LOG.info("admin.broadcast.tailer.start thread={}", threadName);
    }

    /// Stops the daemon tailer thread and waits up to 2 seconds for
    /// graceful termination. Idempotent.
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(2_000);
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        LOG.info("admin.broadcast.tailer.stop thread={}", threadName);
    }

    /// Drains any records currently on the channel, applying each to the
    /// overlay. Intended for tests that want deterministic propagation
    /// without a running daemon thread.
    ///
    /// @return number of records drained
    public int drainNow() {
        int drained = 0;
        while (channel.poll(this::dispatch)) {
            drained++;
        }
        return drained;
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    /// A constructor argument that must be given.
    ///
    /// @param value the argument
    /// @param name its name, for the message
    /// @param <T> its type
    /// @return the argument
    /// @throws IllegalArgumentException if it is `null`
    private static <T> T required(final @Nullable T value, final String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private void loop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            boolean advanced = false;
            try {
                advanced = channel.poll(this::dispatch);
            } catch (final Throwable t) {
                LOG.error("admin.broadcast.tailer.error thread={}", threadName, t);
            }
            if (!advanced) {
                LockSupport.parkNanos(parkNanosOnIdle);
            }
        }
    }

    private void dispatch(final AdminBroadcastFrame.Decoded record) {
        byte commandType = record.commandType();
        if (commandType == (byte) AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()
                || commandType == (byte) AdminCommandType.RESET_CONFIG_TYPED.wireValue()) {
            applyConfigRecord(record);
        }
        // Additional admin-broadcast consumers (membership, future instrument
        // service) share this tailer's single daemon thread + channel poll
        // so they don't contend on Chronicle Queue `StoreTailer` state.
        for (final Consumer<AdminBroadcastFrame.Decoded> handler : extraHandlers) {
            try {
                handler.accept(record);
            } catch (final Throwable t) {
                LOG.error("admin.broadcast.tailer.extra-handler-failed commandType={}",
                        commandType, t);
            }
        }
    }

    private void applyConfigRecord(final AdminBroadcastFrame.Decoded record) {
        for (final AdminBroadcastFrame.Entry entry : record.entries()) {
            Optional<CommandLogSystemConfigService.TypedEntry<?>> typed =
                    CommandLogSystemConfigService.decodeEntry(catalog, entry);
            if (typed.isEmpty()) {
                LOG.warn("admin.broadcast.tailer.unknown-key key={}", entry.keyName());
                continue;
            }
            try {
                typed.get().applyTo(overlay);
            } catch (final Exception ex) {
                LOG.error("admin.broadcast.tailer.apply-failed key={}",
                        entry.keyName(), ex);
            }
        }
    }
}
