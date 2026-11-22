/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.util.List;
import java.util.Objects;

/// Internal value carrier produced by [DictionaryMerger].
///
/// Carries the merged FIX dictionary XML bytes plus diagnostic provenance for boot
/// logging. The bytes are validated for XML well-formedness at boot
/// (`DocumentBuilder` in [MdFixPluginRegistry] — T-0122 replaced the QFJ
/// `DataDictionary` parse), then wrapped in [MergedFixDictionaryImpl] to expose
/// the [com.soliscode.market.api.fixmd.spi.MergedFixDictionary] view to plugins.
///
/// Modelled as a final class rather than a `record` because the payload is a
/// `byte[]` and record-component arrays compare by reference identity — and we
/// don't want callers reasoning about `equals` / `hashCode` for a boot-time
/// data carrier. Identity is the constructed instance; equality is not defined.
public final class MergedDictionaryXml {

    private final String formatId;
    private final byte[] mergedXml;
    private final int baseTagCount;
    private final int overlayAddedTagCount;
    private final List<String> appliedMessageExtensions;

    /// Creates a merged-dictionary carrier with the given XML bytes and provenance.
    ///
    /// @param formatIdArg                 the plugin's format id
    /// @param mergedXmlArg                the merged FIX dictionary XML bytes
    /// @param baseTagCountArg             the number of tags in the base dictionary
    /// @param overlayAddedTagCountArg     the number of tags added by overlays
    /// @param appliedMessageExtensionsArg the message extensions applied during merge
    public MergedDictionaryXml(
            final String formatIdArg,
            final byte[] mergedXmlArg,
            final int baseTagCountArg,
            final int overlayAddedTagCountArg,
            final List<String> appliedMessageExtensionsArg) {
        Objects.requireNonNull(formatIdArg, "formatId");
        if (formatIdArg.isBlank()) {
            throw new IllegalArgumentException("formatId must not be blank");
        }
        Objects.requireNonNull(mergedXmlArg, "mergedXml");
        if (mergedXmlArg.length == 0) {
            throw new IllegalArgumentException("mergedXml must not be empty");
        }
        if (baseTagCountArg < 0 || overlayAddedTagCountArg < 0) {
            throw new IllegalArgumentException("tag counts must be non-negative");
        }
        Objects.requireNonNull(appliedMessageExtensionsArg, "appliedMessageExtensions");
        this.formatId = formatIdArg;
        this.mergedXml = mergedXmlArg;
        this.baseTagCount = baseTagCountArg;
        this.overlayAddedTagCount = overlayAddedTagCountArg;
        this.appliedMessageExtensions = List.copyOf(appliedMessageExtensionsArg);
    }

    /// Returns the plugin's format id.
    ///
    /// @return the format id this dictionary was merged for
    public String formatId() {
        return formatId;
    }

    /// Returns the merged dictionary XML bytes. The reference is shared with the
    /// caller for allocation-free access on the boot path; callers MUST NOT
    /// mutate the array.
    ///
    /// @return the merged XML bytes
    public byte[] mergedXml() {
        return mergedXml;
    }

    /// Returns the number of tags in the base dictionary.
    ///
    /// @return the base-dictionary tag count
    public int baseTagCount() {
        return baseTagCount;
    }

    /// Returns the number of tags added by overlays during the merge.
    ///
    /// @return the overlay-added tag count
    public int overlayAddedTagCount() {
        return overlayAddedTagCount;
    }

    /// Returns the message extensions applied during the merge.
    ///
    /// @return an unmodifiable list of applied message-extension identifiers
    public List<String> appliedMessageExtensions() {
        return appliedMessageExtensions;
    }
}
