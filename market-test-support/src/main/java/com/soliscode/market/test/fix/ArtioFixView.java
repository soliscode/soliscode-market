/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.util.AsciiBuffer;

/// [FixView] impl that wraps a captured FIX 4.4 message byte snapshot
/// and resolves tag lookups via Artio's [OtfParser]. Snapshot is
/// owned by this instance — callers (FixTestClient) **must** copy the
/// inbound bytes from Artio's reusable buffer before constructing an
/// `ArtioFixView`, since Artio reuses its underlying `DirectBuffer`
/// for subsequent traffic on the same session.
///
/// **Thread safety.** Immutable after construction. Safe to publish
/// across threads. Lookups parse from the byte[] each time; no shared
/// mutable state.
///
/// **Performance.** Each lookup runs the `OtfParser` over the message
/// body (≤ ~50 fields in normal FIX 4.4 traffic). At test scale this
/// is negligible. The hot-path optimisation route — a one-shot parse
/// into a `Map<Integer, byte[]>` — is intentionally not taken; the
/// straight re-parse keeps the class footprint small and makes the
/// captured byte[] the natural snapshot type per the design note.
public final class ArtioFixView implements FixView {

    private static final LongDictionary EMPTY_DICTIONARY = new LongDictionary();

    private final byte[] bytes;
    private final UnsafeBuffer buffer;
    private final String msgType;

    /// Captures the bytes (defensive copy) and pre-resolves the
    /// `MsgType` (tag 35) so callers can route by message type
    /// without paying the lookup cost twice.
    ///
    /// @param srcBytes  raw FIX bytes containing one complete message
    ///                  (body bytes; framing tags 8/9/10 optional but
    ///                  harmless — they're treated as ordinary tags)
    /// @param srcOffset start offset within `srcBytes`
    /// @param srcLength byte length of the message
    public ArtioFixView(final byte[] srcBytes, final int srcOffset, final int srcLength) {
        this.bytes = Arrays.copyOfRange(srcBytes, srcOffset, srcOffset + srcLength);
        this.buffer = new UnsafeBuffer(this.bytes);
        // A message without a MsgType has the empty one.
        this.msgType = Objects.requireNonNullElse(lookupString(FixTags.MSG_TYPE), "");
    }

    /// Convenience ctor for the full-byte-array case (no offset slice).
    ///
    /// @param srcBytes raw FIX bytes containing one complete message
    public ArtioFixView(final byte[] srcBytes) {
        this(srcBytes, 0, srcBytes.length);
    }

    @Override
    public String msgType() {
        return msgType;
    }

    @Override
    public String getString(final int tag) {
        String value = lookupString(tag);
        if (value == null) {
            throw new IllegalStateException(
                    "FIX tag " + tag + " not present in captured message (MsgType=" + msgType + ")");
        }
        return value;
    }

    @Override
    public int getInt(final int tag) {
        return Integer.parseInt(getString(tag));
    }

    @Override
    public long getLong(final int tag) {
        return Long.parseLong(getString(tag));
    }

    @Override
    public char getChar(final int tag) {
        String value = getString(tag);
        if (value.isEmpty()) {
            throw new IllegalStateException("FIX tag " + tag + " is empty (MsgType=" + msgType + ")");
        }
        return value.charAt(0);
    }

    @Override
    public double getDouble(final int tag) {
        return Double.parseDouble(getString(tag));
    }

    @Override
    public boolean isSetField(final int tag) {
        return lookupString(tag) != null;
    }

    /// Returns the underlying captured bytes (no defensive copy — for
    /// debugging and assertion helpers only). The returned array is
    /// owned by this `ArtioFixView` instance; callers must not mutate it.
    ///
    /// @return the captured FIX message bytes (not copied)
    @Override
    public java.util.List<String> getAll(final int tag) {
        java.util.List<String> values = new java.util.ArrayList<>();
        OtfParser parser = new OtfParser(new OtfMessageAcceptor() {
            @Override
            public MessageControl onNext() {
                return MessageControl.CONTINUE;
            }

            @Override
            public MessageControl onComplete() {
                return MessageControl.CONTINUE;
            }

            @Override
            public MessageControl onField(final int fieldTag, final AsciiBuffer buf, final int offset,
                                          final int length) {
                if (fieldTag == tag) {
                    byte[] copy = new byte[length];
                    buf.getBytes(copy, offset, length);
                    values.add(new String(copy, StandardCharsets.US_ASCII));
                }
                return MessageControl.CONTINUE;
            }

            @Override
            public MessageControl onGroupHeader(final int groupTag, final int numInGroup) {
                return MessageControl.CONTINUE;
            }

            @Override
            public MessageControl onGroupBegin(final int groupTag, final int numInGroup, final int index) {
                return MessageControl.CONTINUE;
            }

            @Override
            public MessageControl onGroupEnd(final int groupTag, final int numInGroup, final int index) {
                return MessageControl.CONTINUE;
            }

            @Override
            public boolean onError(final uk.co.real_logic.artio.ValidationError error, final long messageType,
                                   final int tagNumber, final uk.co.real_logic.artio.fields.AsciiFieldFlyweight value) {
                return false;
            }
        }, EMPTY_DICTIONARY);
        parser.onMessage(buffer, 0, bytes.length);
        return values;
    }

    public byte[] bytes() {
        return bytes;
    }

    /// Looks up `tag` via a single `OtfParser` pass; returns `null` if
    /// the tag is not present.
    private @Nullable String lookupString(final int tag) {
        SingleTagCollector collector = new SingleTagCollector(tag);
        OtfParser parser = new OtfParser(collector, EMPTY_DICTIONARY);
        parser.onMessage(buffer, 0, bytes.length);
        return collector.value;
    }

    /// One-shot `OtfMessageAcceptor` that captures the **last**
    /// occurrence of `targetTag` (matches QFJ `Message.getString`
    /// behaviour for tags that repeat inside groups).
    private static final class SingleTagCollector implements OtfMessageAcceptor {
        private final int targetTag;
        private @Nullable String value;

        SingleTagCollector(final int targetTagArg) {
            this.targetTag = targetTagArg;
        }

        @Override
        public MessageControl onNext() {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onComplete() {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buf,
                                       final int offset, final int length) {
            if (tag == targetTag) {
                byte[] copy = new byte[length];
                buf.getBytes(copy, offset, length);
                value = new String(copy, StandardCharsets.US_ASCII);
            }
            return MessageControl.CONTINUE;
        }

        @Override
        public boolean onError(
                final uk.co.real_logic.artio.ValidationError error,
                final long messageType,
                final int tagNumber,
                final uk.co.real_logic.artio.fields.AsciiFieldFlyweight field) {
            return false;
        }

        @Override
        public MessageControl onGroupHeader(final int tag, final int numInGroup) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }
    }
}
