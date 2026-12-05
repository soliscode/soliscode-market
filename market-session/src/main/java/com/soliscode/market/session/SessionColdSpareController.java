/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0092 (Feature 036 §7, Topology D) — the cold-spare session process: fully started, its FIX
/// order-entry acceptor not bound, until the orchestrator names its host as the region's active
/// session. Then it binds the acceptor, once.
///
/// `market.session.mode=COLD_SPARE` puts a session process in this mode; `ACTIVE` (the default)
/// binds at start as before. The orchestrator writes the active binding when the active
/// session's host is lost (`POST /coordinator/v1/session/bind`). Clients reconnect to the new
/// host; FIX sequence numbers are not carried over (ADR-024; clients log on with
/// `ResetSeqNumFlag`).
///
/// Thread safety: [#onBinding] may be called from the binding source's thread; it is
/// serialised.
public final class SessionColdSpareController implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SessionColdSpareController.class);

    private final String hostId;
    private final SessionBindingSource source;
    private final BooleanSupplier bindAcceptor;
    private final boolean createsBinding;
    private volatile boolean bound;
    private volatile @Nullable String activeHost;

    /// Creates the controller.
    ///
    /// @param hostIdArg this process's host, as the orchestrator's manifest names it
    /// @param sourceArg the region's active binding
    /// @param bindAcceptorArg binds the FIX order-entry acceptor
    public SessionColdSpareController(final String hostIdArg, final SessionBindingSource sourceArg,
            final Runnable bindAcceptorArg) {
        this(hostIdArg, sourceArg, () -> {
            bindAcceptorArg.run();
            return true;
        }, false);
    }

    /// T-0522 (ADR 057, section 6): creates the controller of a session process that binds only if
    /// its gateway's binding names it.
    ///
    /// @param hostIdArg this process's host, as the orchestrator's manifest names it
    /// @param sourceArg the gateway's binding
    /// @param bindAcceptorArg takes the gateway over and binds the acceptors; returns `false` when it
    ///        did not (the binding stopped naming this host before the epochs were opened), and the
    ///        process goes on waiting
    /// @param createsBindingArg whether this process may start a deployment: it creates the binding,
    ///        naming itself, only if none exists (the manifest's `session-active`)
    public SessionColdSpareController(final String hostIdArg, final SessionBindingSource sourceArg,
            final BooleanSupplier bindAcceptorArg, final boolean createsBindingArg) {
        this.hostId = hostIdArg;
        this.source = sourceArg;
        this.bindAcceptor = bindAcceptorArg;
        this.createsBinding = createsBindingArg;
    }

    /// Starts watching the active binding: first, where this process may start a deployment, creates
    /// it if none exists (T-0522).
    public void start() {
        if (createsBinding) {
            source.createIfAbsent(hostId);
        }
        LOG.info("Session process on host {}: acceptor unbound, watching the active binding", hostId);
        source.watch(this::onBinding);
    }

    /// The active binding has changed (or been read for the first time).
    ///
    /// @param activeHostId the host named active, or `null` if none is
    synchronized void onBinding(final @Nullable String activeHostId) {
        activeHost = activeHostId;
        if (bound || !hostId.equals(activeHostId)) {
            LOG.info("Session cold spare on host {}: active binding names {}; {}", hostId, activeHostId,
                    bound ? "already bound" : "staying unbound");
            return;
        }
        LOG.info("Session cold spare on host {}: named active; binding the FIX acceptor", hostId);
        if (!bindAcceptor.getAsBoolean()) {
            LOG.info("Session process on host {}: the binding no longer names it; waiting as a spare", hostId);
            return;
        }
        bound = true;
        LOG.info("Session cold spare on host {}: FIX acceptor bound", hostId);
    }

    /// Whether the acceptor has been bound.
    ///
    /// @return `true` once this host was named active and the acceptor bound
    public boolean isBound() {
        return bound;
    }

    /// The host the active binding last named.
    ///
    /// @return the host, or `null` if none has been named
    public @Nullable String activeHost() {
        return activeHost;
    }

    @Override
    public void close() {
        source.close();
    }
}
