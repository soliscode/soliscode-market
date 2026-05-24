package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;

import quickfix.Message;

/// Test helper for [ArtioFixTranslator] mirror tests. Serializes a QFJ
/// [Message] (built via the existing test fixture helpers, identical to
/// those used by the QFJ-side `FIXTranslator*Test` siblings) to wire
/// bytes, wraps them in an Agrona `UnsafeBuffer`, and hands back a
/// (buffer, length) pair suitable for `translator.translateXxx(buf, 0,
/// len, ...)`.
///
/// Goes through `Message.toString()` so the bytes include FIX 4.4 header
/// fields (8=, 9=, 35=, 10=) — Artio's `OtfParser` walks all tags and
/// the translator's `OtfMessageAcceptor` ignores tags outside the
/// per-message switch, so the framing fields are harmless.
final class ArtioFixTranslatorTestSupport {

    private ArtioFixTranslatorTestSupport() { }

    static Frame toBuffer(final Message message) {
        byte[] bytes = message.toString().getBytes(StandardCharsets.US_ASCII);
        return new Frame(new UnsafeBuffer(bytes), bytes.length);
    }

    /// Buffer + length pair returned by [#toBuffer]. Offset is implicitly 0.
    ///
    /// @param buffer the wrapped buffer
    /// @param length the byte length
    record Frame(UnsafeBuffer buffer, int length) {
        int offset() { return 0; }
    }
}
