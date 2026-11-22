/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit test for the pure {@link DictionaryMerger}. Covers identity wrapping,
/// additive overlay merge, EXT-4 tag-conflict rejection, empty/malformed XML,
/// XXE/DOCTYPE rejection, and the missing-`<fields>` base path.
@Tag("unit")
final class DictionaryMergerTest {

    private static final String BASE =
            "<fix major=\"4\" minor=\"4\">"
            + "<fields>"
            + "<field number=\"55\" name=\"Symbol\" type=\"STRING\"/>"
            + "<field number=\"35\" name=\"MsgType\" type=\"STRING\"/>"
            + "</fields>"
            + "</fix>";

    private static final String OVERLAY =
            "<fix major=\"4\" minor=\"4\">"
            + "<fields>"
            + "<field number=\"9001\" name=\"VenueExt\" type=\"STRING\"/>"
            + "</fields>"
            + "<messages>"
            + "<message name=\"VenueSnapshot\" msgtype=\"UW\" msgcat=\"app\"/>"
            + "</messages>"
            + "</fix>";

    private final DictionaryMerger merger = new DictionaryMerger();

    private static InputStream xml(final String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("identity counts base fields and zero overlay")
    void identityCountsBaseFieldsAndZeroOverlay() {
        final MergedDictionaryXml result = merger.identity(xml(BASE), "venue.base");
        assertThat(result.formatId()).isEqualTo("venue.base");
        assertThat(result.baseTagCount()).isEqualTo(2);
        assertThat(result.overlayAddedTagCount()).isZero();
        assertThat(result.appliedMessageExtensions()).isEmpty();
        assertThat(new String(result.mergedXml(), StandardCharsets.UTF_8))
                .contains("Symbol");
    }

    @Test
    @DisplayName("merge appends overlay fields and records added count")
    void mergeAppendsOverlayFieldsAndRecordsAddedCount() {
        final MergedDictionaryXml result =
                merger.merge(xml(BASE), xml(OVERLAY), "venue.overlay", "venue.base");
        assertThat(result.formatId()).isEqualTo("venue.overlay");
        assertThat(result.baseTagCount()).isEqualTo(2);
        assertThat(result.overlayAddedTagCount()).isEqualTo(1);
        assertThat(result.appliedMessageExtensions()).containsExactly("VenueSnapshot");
        final String merged = new String(result.mergedXml(), StandardCharsets.UTF_8);
        assertThat(merged).contains("VenueExt").contains("Symbol");
    }

    @Test
    @DisplayName("merge overlay redefining base tag throws")
    void mergeOverlayRedefiningBaseTagThrows() {
        final String conflicting =
                "<fix major=\"4\" minor=\"4\"><fields>"
                + "<field number=\"55\" name=\"SymbolDup\" type=\"STRING\"/>"
                + "</fields></fix>";
        assertThatThrownBy(() ->
                merger.merge(xml(BASE), xml(conflicting), "venue.overlay", "venue.base"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("redefines tag 55")
                .hasMessageContaining("venue.overlay")
                .hasMessageContaining("venue.base");
    }

    @Test
    @DisplayName("identity empty stream throws")
    void identityEmptyStreamThrows() {
        assertThatThrownBy(() -> merger.identity(xml(""), "venue.base"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");
    }

    @Test
    @DisplayName("identity malformed xml throws")
    void identityMalformedXmlThrows() {
        assertThatThrownBy(() -> merger.identity(xml("<fix><fields><not-closed"), "venue.base"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed");
    }

    @Test
    @DisplayName("merge malformed overlay throws")
    void mergeMalformedOverlayThrows() {
        assertThatThrownBy(() ->
                merger.merge(xml(BASE), xml("<<<broken"), "venue.overlay", "venue.base"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed");
    }

    @Test
    @DisplayName("identity doctype rejected as malformed")
    void identityDoctypeRejectedAsMalformed() {
        // disallow-doctype-decl=true → any DOCTYPE makes the parse fail.
        final String withDoctype =
                "<?xml version=\"1.0\"?>"
                + "<!DOCTYPE fix [<!ENTITY x \"y\">]>"
                + "<fix><fields><field number=\"1\" name=\"A\" type=\"STRING\"/></fields></fix>";
        assertThatThrownBy(() -> merger.identity(xml(withDoctype), "venue.base"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Malformed");
    }

    @Test
    @DisplayName("identity external entity xxe rejected")
    void identityExternalEntityXxeRejected() {
        // An external general entity reference must not be expanded; the
        // hardened parser rejects the DOCTYPE that declares it.
        final String xxe =
                "<?xml version=\"1.0\"?>"
                + "<!DOCTYPE fix [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                + "<fix><fields><field number=\"1\" name=\"&xxe;\" type=\"STRING\"/></fields></fix>";
        assertThatThrownBy(() -> merger.identity(xml(xxe), "venue.base"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("merge base missing fields root throws")
    void mergeBaseMissingFieldsRootThrows() {
        // Base parses fine but has no <fields> element; applyOverlay must
        // reject it. The overlay carries one field so the loop is entered.
        final String baseNoFields = "<fix major=\"4\" minor=\"4\"><header/></fix>";
        assertThatThrownBy(() ->
                merger.merge(xml(baseNoFields), xml(OVERLAY), "venue.overlay", "venue.base"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("<fields>");
    }
}
