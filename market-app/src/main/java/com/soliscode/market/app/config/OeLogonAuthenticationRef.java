/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;

/// T-0513 — holds the order-entry engine's Logon authentication once the engine is made, so that
/// what is made after the engine (a gateway's Logon handling on a matching cluster,
/// [GatewayLogons]) can be given to it. The engine's bean cannot depend on that handling: the
/// handling depends on the acceptor, which depends on the engine's library.
///
/// Thread safety: set once while the context starts, read after.
public final class OeLogonAuthenticationRef {

    private volatile @Nullable OrderEntryLogonAuthenticationStrategy strategy;

    /// Creates an empty holder.
    public OeLogonAuthenticationRef() {
    }

    /// Sets the engine's Logon authentication.
    ///
    /// @param strategyArg the strategy
    void set(final OrderEntryLogonAuthenticationStrategy strategyArg) {
        this.strategy = strategyArg;
    }

    /// The engine's Logon authentication.
    ///
    /// @return the strategy, or `null` before the engine is made
    @Nullable OrderEntryLogonAuthenticationStrategy get() {
        return strategy;
    }
}
