/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import com.soliscode.market.api.Session;

/// T-0121 — minimal surface on which [MdFixEventDispatcher] depends to
/// route an outbound frame to the writer that owns the destination
/// session.
///
/// Both `MdFixWriterPool` (QFJ) and [MdArtioFixWriterPool] (Artio)
/// implement this. The dispatcher injects a `FrameSlotWriterPool` and
/// never sees the underlying transport.
public interface FrameSlotWriterPool {

    /// Returns the writer that will receive every slot for the given
    /// session. Implementations route by `targetCompId().hashCode()`
    /// modulo pool size, taking the absolute value to handle
    /// `Integer.MIN_VALUE`.
    ///
    /// @param session the F-038 session to route
    /// @return the bound writer
    FrameSlotWriter writerFor(Session session);
}
