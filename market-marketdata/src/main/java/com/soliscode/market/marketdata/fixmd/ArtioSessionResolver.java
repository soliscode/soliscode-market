/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.session.Session;

/// T-0121 — bridges a [SubscriberSnapshot] (F-038 subscription model) to
/// the [Session] that delivers its outbound `35=W` / `35=X` / `35=f` /
/// `35=h` messages.
///
/// The resolver is owned by
/// [com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge]; the
/// bridge populates a `(F-038 Session) → Artio Session` mapping when
/// each subscribe lands, and the writer reads it on every send.
///
/// **Returning `null`** indicates the session was lost (e.g.,
/// disconnect raced with the write). The writer drops the frame and
/// decrements `pendingFrames` so the dispatcher's coalesce gate doesn't
/// stall.
@FunctionalInterface
public interface ArtioSessionResolver {

    /// Resolves the subscriber's outbound Artio session, or `null` if
    /// the session is no longer attached.
    ///
    /// @param subscriber the subscriber
    /// @return the Artio session, or `null` if not available
    @Nullable Session resolve(SubscriberSnapshot subscriber);
}
