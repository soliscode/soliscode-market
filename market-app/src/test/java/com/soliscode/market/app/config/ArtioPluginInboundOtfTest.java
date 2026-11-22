/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.util.AsciiBuffer;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0121 — validates ADR 032 appendix claim that external F-038
/// plugins can parse custom tags via Artio's OTF (on-the-fly) decoder.
///
/// **The claim**: external plugin authors do not need a per-plugin
/// Artio codegen pipeline. Plugin-specific custom tags on standard
/// messages (e.g., `35=V MarketDataRequest` with proprietary tags
/// 10000+) are walked via Artio's `OtfParser` through the existing
/// `parseDialectMdReqExtensions` SPI hook — no compile-time decoder
/// generation needed.
///
/// **What this test exercises**: build a `35=V` byte buffer with both
/// standard FIX 4.4 fields AND a vendor-specific custom tag (10000);
/// wrap in an Agrona `UnsafeBuffer`; walk via `OtfParser`; capture
/// every field surfaced through `OtfMessageAcceptor.onField`. Assert
/// the custom tag is observed equivalently to standard tags.
///
/// This locks in the migration-ADR claim empirically before T-0123
/// starts. If Artio's OTF behaviour changes such that custom tags can't
/// be walked, this test fails and signals a regression in the external
/// plugin contract.
@Tag("unit")
final class ArtioPluginInboundOtfTest {

    private static final char SOH = '';

    @Test
    void otfParserSurfacesBothStandardAndCustomTagsOnMarketDataRequest() {
        // Build a synthetic 35=V (MarketDataRequest) body with:
        // - standard tags 35, 262 (MDReqID), 263 (SubscriptionRequestType),
        //   264 (MarketDepth), 146 (NoRelatedSym), 55 (Symbol) — what every
        //   FIX 4.4 MD client sends;
        // - vendor custom tag 10000 with a string value — the kind of
        //   plugin-specific dialect extension that ADR 032's appendix
        //   says must continue to work under Artio without per-plugin
        //   codegen.
        final String body = "35=V" + SOH
                + "49=CLIENT-1" + SOH
                + "56=MARKET-MD" + SOH
                + "34=42" + SOH
                + "262=MDR-001" + SOH
                + "263=1" + SOH
                + "264=10" + SOH
                + "146=1" + SOH
                + "55=AAPL" + SOH
                + "10000=vendor-extension-payload" + SOH;
        final byte[] bytes = body.getBytes(StandardCharsets.US_ASCII);

        // Wrap in an Agrona UnsafeBuffer — what Artio's session handler
        // hands the application via DirectBuffer + offset + length, the
        // exact shape parseDialectMdReqExtensions will see under Artio.
        final UnsafeBuffer buffer = new UnsafeBuffer(bytes);

        // Empty LongDictionary — OtfParser walks all tags it encounters
        // without dictionary-driven validation. External plugins
        // similarly walk tags without needing the venue's compile-time
        // dictionary to know about their custom tags.
        final CapturingAcceptor acceptor = new CapturingAcceptor();
        final OtfParser parser = new OtfParser(acceptor, new LongDictionary());
        parser.onMessage(buffer, 0, bytes.length);

        // Standard tags are surfaced exactly the same way custom tags
        // are — proves the OTF walk doesn't discriminate by tag number.
        assertThat(acceptor.fields).containsEntry(35, "V");
        assertThat(acceptor.fields).containsEntry(262, "MDR-001");
        assertThat(acceptor.fields).containsEntry(263, "1");
        assertThat(acceptor.fields).containsEntry(55, "AAPL");

        // The load-bearing assertion: the vendor custom tag (10000) is
        // surfaced by onField identically to the standard FIX 4.4
        // tags. External plugins can rely on this to extract their
        // proprietary fields from inbound 35=V without any compile-time
        // codegen — the ADR 032 claim holds.
        assertThat(acceptor.fields)
                .as("OTF parser must surface vendor custom tag (ADR 032 appendix claim)")
                .containsEntry(10000, "vendor-extension-payload");
    }

    /// `OtfMessageAcceptor` impl that records every `onField` call into
    /// a `Map<Integer, String>` for post-walk assertions.
    private static final class CapturingAcceptor implements OtfMessageAcceptor {

        final Map<Integer, String> fields = new HashMap<>();

        @Override public MessageControl onNext() { return MessageControl.CONTINUE; }
        @Override public MessageControl onComplete() { return MessageControl.CONTINUE; }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                       final int offset, final int length) {
            final byte[] valueBytes = new byte[length];
            buffer.getBytes(offset, valueBytes);
            fields.put(tag, new String(valueBytes, StandardCharsets.US_ASCII));
            return MessageControl.CONTINUE;
        }

        @Override public MessageControl onGroupHeader(final int tag, final int numInGroup) {
            return MessageControl.CONTINUE;
        }

        @Override public MessageControl onGroupBegin(final int tag, final int numInGroup,
                                                      final int index) {
            return MessageControl.CONTINUE;
        }

        @Override public MessageControl onGroupEnd(final int tag, final int numInGroup,
                                                    final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public boolean onError(final uk.co.real_logic.artio.ValidationError error,
                                final long messageType, final int tagNumber,
                                final uk.co.real_logic.artio.fields.AsciiFieldFlyweight value) {
            // OTF errors surface but don't abort the walk. Custom tags
            // outside the dictionary may be flagged here under stricter
            // validation; for ADR 032 the contract is that onField still
            // sees them.
            return false;
        }
    }
}
