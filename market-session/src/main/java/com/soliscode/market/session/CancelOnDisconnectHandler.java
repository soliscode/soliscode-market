/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.ParticipantIdWriter;

/// Encapsulates cancel-on-disconnect (CoD) logic invoked by
/// [ArtioMarketAcceptor#onDisconnect].
///
/// Thread safety: called from the Artio library poll thread only. No shared mutable state beyond
/// the injected dependencies (which are thread-safe by their own contracts).
public final class CancelOnDisconnectHandler {

    private static final Logger LOG =
            LoggerFactory.getLogger(CancelOnDisconnectHandler.class);

    private final SessionRegistry sessionRegistry;
    private final OrderContextStore orderContextStore;
    private final SessionDispatcher sessionDispatcher;
    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    private final CancelAllCommandFactory cancelAllCommandFactory;

    /// ADR 023 / T-0062: optional venue-wide allocator used to resolve
    /// the disconnecting participant's stable `participantId` for the
    /// outbound `CancelAll` command. Null in Topology A or any
    /// deployment without persistence; the handler then dispatches
    /// `participantId=0` and the matching layer's per-participant
    /// indexing is bypassed.
    private @Nullable ParticipantIdAllocator participantIdAllocator;

    /// Creates a handler wired to the session's registries and dispatcher.
    ///
    /// @param sessionRegistryArg participant registry for CoD configuration lookup
    /// @param orderContextStoreArg store for counting non-terminal orders
    /// @param sessionDispatcherArg dispatcher for sending CancelAll commands
    /// @param pendingCancelAllRegistryArg registry for tracking pending CancelAll operations
    /// @param cancelAllCommandFactoryArg factory for building CancelAll matching commands
    public CancelOnDisconnectHandler(
            final SessionRegistry sessionRegistryArg,
            final OrderContextStore orderContextStoreArg,
            final SessionDispatcher sessionDispatcherArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final CancelAllCommandFactory cancelAllCommandFactoryArg) {
        this.sessionRegistry = sessionRegistryArg;
        this.orderContextStore = orderContextStoreArg;
        this.sessionDispatcher = sessionDispatcherArg;
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.cancelAllCommandFactory = cancelAllCommandFactoryArg;
    }

    /// ADR 023 / T-0062: install the venue-wide participantId allocator.
    /// Wired from `SessionConfiguration` when persistence is enabled; the
    /// handler uses it at `onDisconnect` to resolve the participant's
    /// stable id for stamping onto the outbound `CancelAll` command.
    ///
    /// @param allocator the venue-wide allocator (may be `null` to clear)
    public void setParticipantIdAllocator(final @Nullable ParticipantIdAllocator allocator) {
        this.participantIdAllocator = allocator;
    }

    /// Returns the underlying [CancelAllCommandFactory] so other
    /// components (e.g. [ArtioMarketAcceptor] for `35=q
    /// MassCancelRequestType=7`) can build CancelAll commands with the
    /// same shape as the CoD-driven path. Reusing the factory keeps
    /// the on-the-wire format consistent across cancel-all triggers.
    ///
    /// @return the factory wired into this handler at construction
    public CancelAllCommandFactory cancelAllCommandFactory() {
        return cancelAllCommandFactory;
    }

    /// Invoked by [ArtioMarketAcceptor#onDisconnect] for every disconnecting
    /// session. No-op if cancel-on-disconnect is disabled for the session.
    ///
    /// @param sessionId the integer sessionId of the disconnecting session
    /// @param senderCompId the venue (acceptor) CompID
    /// @param targetCompId the participant CompID
    public void onDisconnect(final int sessionId, final String senderCompId, final String targetCompId) {
        SessionRegistry.SessionInfo info = sessionRegistry.get(senderCompId, targetCompId);
        if (info == null || !info.cancelOnDisconnect()) {
            // CoD not configured for this session
            return;
        }

        // T-0148 / ADR-020: count by live sessionId OR the participant's
        // restart-stable CompID — recovered contexts carry the pre-restart
        // sessionId and would otherwise be missed (CoD would early-return
        // and leave recovered orders live).
        int pendingCount = orderContextStore.countNonTerminal(sessionId, targetCompId);
        if (pendingCount == 0) {
            // No open orders — nothing to cancel
            return;
        }

        // Construct and dispatch CancelAll to all shards. ADR 023 /
        // T-0062: stamp the disconnecting participant's stable id onto
        // the outbound command so the matching layer's
        // `participantOrders` index resolves correctly even when this
        // process's `sessionId` happens to coincide with a prior
        // process's `sessionId`.
        MatchingCommand cancelAll = cancelAllCommandFactory.buildCancelAll(sessionId);
        ParticipantIdAllocator allocator = participantIdAllocator;
        if (allocator != null && cancelAll instanceof ParticipantIdWriter w) {
            w.setParticipantId(allocator.allocateOrGet(targetCompId));
        }
        if (!sessionDispatcher.dispatch(cancelAll)) {
            // T-0150: never register the pending gate for a CancelAll that
            // was never dispatched — the matching engine will produce no
            // CANCELLED confirmations, so registration would block this
            // participant's reconnection until the timeout fallback. The
            // orders remain live; this is an operator-visible incident.
            LOG.error("Cancel-on-disconnect dispatch FAILED (queue full): sessionId={} "
                    + "openOrders={} — orders remain live, reconnection NOT gated",
                    sessionId, pendingCount);
            return;
        }

        // Register pending CancelAll to block reconnection until cancelled.
        // Note: the SessionResponsePoller will call decrementAndClearIfZero when
        // the matching engine reports all orders cancelled. In Topology A this
        // happens almost instantly on the matching thread.
        pendingCancelAllRegistry.register(sessionId, senderCompId, targetCompId, pendingCount);
    }

    /// Factory interface for building CancelAll commands without importing market-transport.
    /// Implemented in market-app via lambda or anonymous class.
    @FunctionalInterface
    public interface CancelAllCommandFactory {
        /// Builds a CancelAll `MatchingCommand` for the given session.
        ///
        /// @param sessionId the integer sessionId whose orders should be cancelled
        /// @return the CancelAll matching command
        MatchingCommand buildCancelAll(int sessionId);
    }
}
