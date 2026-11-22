/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Splits a FIX byte stream into messages, for the test clients that speak FIX over a plain
/// socket. A message ends with the SOH after its `10=` (CheckSum) field.
public final class FixFraming {

    private static final Logger LOG = LoggerFactory.getLogger(FixFraming.class);
    private static final byte SOH = 0x01;

    private FixFraming() {
    }

    /// Receives one complete message.
    @FunctionalInterface
    public interface Handler {

        /// One message, in a buffer reused once this returns.
        ///
        /// @param buffer the buffer holding it
        /// @param offset where it starts
        /// @param length its length
        void onMessage(byte[] buffer, int offset, int length);
    }

    /// The end (exclusive) of the first complete message in `buffer[from..to)`.
    ///
    /// @param buffer the bytes
    /// @param from where to start
    /// @param to the end of the bytes read so far
    /// @return the index after the SOH that ends the `10=` field, or -1 if no message is complete
    public static int messageEnd(final byte[] buffer, final int from, final int to) {
        for (int i = from; i + 4 < to; i++) {
            if (isCheckSumStart(buffer, i)) {
                return fieldEnd(buffer, i + 4, to);
            }
        }
        return -1;
    }

    /// Reads `in` until it ends or `keepReading` turns false, giving each complete message to
    /// `handler`. A buffer filled without the end of a message is dropped, with a warning.
    ///
    /// @param in the stream
    /// @param bufferSize the largest message expected
    /// @param keepReading checked before each read
    /// @param handler what receives the messages
    /// @throws IOException if a read fails
    public static void read(final InputStream in, final int bufferSize, final BooleanSupplier keepReading,
            final Handler handler) throws IOException {
        byte[] buffer = new byte[bufferSize];
        int filled = 0;
        while (keepReading.getAsBoolean()) {
            int read = in.read(buffer, filled, buffer.length - filled);
            if (read < 0) {
                return;
            }
            filled = deliver(buffer, filled + read, handler);
        }
    }

    /// Gives each complete message in `buffer[0..filled)` to `handler` and moves the rest to the
    /// buffer's start.
    ///
    /// @return how many bytes the buffer holds now
    static int deliver(final byte[] buffer, final int filled, final Handler handler) {
        int consumed = 0;
        int end = messageEnd(buffer, 0, filled);
        while (end >= 0) {
            handler.onMessage(buffer, consumed, end - consumed);
            consumed = end;
            end = messageEnd(buffer, consumed, filled);
        }
        int left = filled - consumed;
        if (left == buffer.length) {
            LOG.warn("Inbound buffer full without message terminator; resetting");
            return 0;
        }
        System.arraycopy(buffer, consumed, buffer, 0, left);
        return left;
    }

    private static boolean isCheckSumStart(final byte[] buffer, final int i) {
        return buffer[i] == SOH && buffer[i + 1] == '1' && buffer[i + 2] == '0' && buffer[i + 3] == '=';
    }

    private static int fieldEnd(final byte[] buffer, final int from, final int to) {
        for (int j = from; j < to; j++) {
            if (buffer[j] == SOH) {
                return j + 1;
            }
        }
        return -1;
    }
}
