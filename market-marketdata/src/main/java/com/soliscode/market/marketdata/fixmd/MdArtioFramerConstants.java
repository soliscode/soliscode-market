/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// T-0121 — constants shared by [MdArtioFixWriter] and related Artio
/// outbound code.
final class MdArtioFramerConstants {

    /// Sentinel `byte[0]` used as the `mdReqId` argument to
    /// [MdArtioFixFramer#frame] when the message carries no `MDReqID`
    /// field (`35=f`, `35=h`) and `spliceOffset == -1`.
    static final byte[] EMPTY = new byte[0];

    private MdArtioFramerConstants() { }
}
