/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.SessionIdStrategy;

/// T-0182 (Feature 040 §6.2): an order-entry session's key is the venue's CompID, the participant's
/// CompID and the FIX version (`BeginString`). So a participant has a session of its own, with its
/// own numbers and archive, for each version it has used, and no message of one can reach another.
///
/// The version is the key's local location id, which Artio carries to the library and back. It is
/// never sent, and a client sets it by its Logon's `BeginString` alone: no location or sub id is read.
/// An order-entry engine and its library both have this strategy, unless the process has session
/// replication, which keeps Artio's own (until #491).
///
/// The saved form has a format byte and each part's length. It is not Artio's: a store of the other
/// form is refused before the engine is started, because Artio would open it as empty.
///
/// Thread safety: stateless.
public final class VersionedSessionIdStrategy implements SessionIdStrategy {

    private static final byte FORMAT = 2;
    private static final int PARTS = 3;
    private static final int LENGTH_BYTES = Short.BYTES;
    private static final int MAX_PART = Short.MAX_VALUE;
    private static final int SENDER_COMP_ID = 49;
    private static final int TARGET_COMP_ID = 56;

    /// Creates the strategy.
    public VersionedSessionIdStrategy() {
    }

    /// A session's key. Its version is its local location id.
    private record Key(String localCompId, String remoteCompId, String localLocationId) implements CompositeKey {

        @Override
        public String localSubId() {
            return "";
        }

        @Override
        public String remoteSubId() {
            return "";
        }

        @Override
        public String remoteLocationId() {
            return "";
        }

        @Override
        public String toString() {
            return localLocationId + ":" + localCompId + "->" + remoteCompId;
        }
    }

    @Override
    public CompositeKey onAcceptLogon(final SessionHeaderDecoder header) {
        Objects.requireNonNull(header, "header");
        if (header.targetCompIDLength() == 0 || header.senderCompIDLength() == 0) {
            throw new IllegalArgumentException("Missing comp id");
        }
        if (header.beginStringLength() == 0) {
            throw new IllegalArgumentException("Missing begin string");
        }
        return new Key(new String(header.targetCompID(), 0, header.targetCompIDLength()),
                new String(header.senderCompID(), 0, header.senderCompIDLength()),
                new String(header.beginString(), 0, header.beginStringLength()));
    }

    /// Makes a lookup's key, its version in `localLocationId`. It never throws, because a lookup
    /// whose strategy throws never ends: with no version, it makes a key no session has.
    @Override
    public CompositeKey onInitiateLogon(final String localCompId, final @Nullable String localSubId,
            final @Nullable String localLocationId, final String remoteCompId, final @Nullable String remoteSubId,
            final @Nullable String remoteLocationId) {
        return new Key(localCompId, remoteCompId, localLocationId != null ? localLocationId : "");
    }

    @Override
    public void setupSession(final CompositeKey compositeKey, final SessionHeaderEncoder headerEncoder) {
        headerEncoder.senderCompID(compositeKey.localCompId());
        headerEncoder.targetCompID(compositeKey.remoteCompId());
    }

    @Override
    public int save(final CompositeKey compositeKey, final MutableDirectBuffer buffer, final int offset) {
        byte[][] parts = {ascii(compositeKey.localCompId()), ascii(compositeKey.remoteCompId()),
            ascii(compositeKey.localLocationId())};
        int length = 1;
        for (final byte[] part : parts) {
            if (part.length > MAX_PART) {
                return INSUFFICIENT_SPACE;
            }
            length += LENGTH_BYTES + part.length;
        }
        if (buffer.capacity() < offset + length) {
            return INSUFFICIENT_SPACE;
        }
        buffer.putByte(offset, FORMAT);
        int at = offset + 1;
        for (final byte[] part : parts) {
            buffer.putShort(at, (short) part.length);
            buffer.putBytes(at + LENGTH_BYTES, part);
            at += LENGTH_BYTES + part.length;
        }
        return length;
    }

    /// Reads a saved key. One of another format, cut short or with anything after it is not read.
    @Override
    public @Nullable CompositeKey load(final DirectBuffer buffer, final int offset, final int length) {
        if (length < 1 || buffer.getByte(offset) != FORMAT) {
            return null;
        }
        final int end = offset + length;
        String[] parts = new String[PARTS];
        int at = offset + 1;
        for (int i = 0; i < PARTS; i++) {
            if (end - at < LENGTH_BYTES) {
                return null;
            }
            int size = buffer.getShort(at);
            at += LENGTH_BYTES;
            if (size < 0 || end - at < size) {
                return null;
            }
            byte[] part = new byte[size];
            buffer.getBytes(at, part);
            parts[i] = new String(part, StandardCharsets.US_ASCII);
            at += size;
        }
        boolean whole = at == end && !parts[0].isEmpty() && !parts[1].isEmpty() && !parts[2].isEmpty();
        return whole ? new Key(parts[0], parts[1], parts[2]) : null;
    }

    /// Checks both CompIDs of each message. It allocates nothing.
    @Override
    public int validateCompIds(final CompositeKey compositeKey, final SessionHeaderDecoder header) {
        if (!same(compositeKey.remoteCompId(), header.senderCompID(), header.senderCompIDLength())) {
            return SENDER_COMP_ID;
        }
        return same(compositeKey.localCompId(), header.targetCompID(), header.targetCompIDLength()) ? 0
                : TARGET_COMP_ID;
    }

    private static boolean same(final String expected, final char[] sent, final int length) {
        if (expected.length() != length) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (expected.charAt(i) != sent[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] ascii(final String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
