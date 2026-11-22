/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import uk.co.real_logic.artio.builder.Encoder;

/// [ArtioOutboundTestSupport#encode] for the tests of other packages (Feature 042): a FIX message as
/// the bytes Artio hands the session layer.
public final class ArtioOutboundTestFrames {

    private ArtioOutboundTestFrames() {
    }

    /// Encodes a FIX message.
    ///
    /// @param message the populated encoder
    /// @return the whole message, header and trailer included
    public static byte[] bytes(final Encoder message) {
        ArtioOutboundTestSupport.EncodedFrame f = ArtioOutboundTestSupport.encode(message);
        byte[] copy = new byte[f.length()];
        f.buffer().getBytes(f.offset(), copy);
        return copy;
    }
}
