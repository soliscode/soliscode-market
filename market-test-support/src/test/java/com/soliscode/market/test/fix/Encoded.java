/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import org.agrona.concurrent.UnsafeBuffer;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Encodes an Artio encoder, with a session header, and reads it back as a [FixView]: what a
/// builder or a client puts on the wire.
public final class Encoded {

    private Encoded() {
    }

    /// The message `encoder` encodes.
    ///
    /// @param encoder the encoder
    /// @return the message
    public static FixView view(final Encoder encoder) {
        SessionHeaderEncoder header = encoder.header();
        header.senderCompID("CLIENT");
        header.targetCompID("VENUE");
        header.msgSeqNum(1);
        header.sendingTime("20260105-12:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        byte[] backing = new byte[16 * 1024];
        long result = encoder.encode(new MutableAsciiBuffer(new UnsafeBuffer(backing)), 0);
        return new ArtioFixView(backing, Encoder.offset(result), Encoder.length(result));
    }
}
