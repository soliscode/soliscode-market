/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Objects;

import com.soliscode.market.api.fixmd.spi.MergedFixDictionary;

/// Default [MergedFixDictionary] implementation backed by [MergedDictionaryXml].
///
/// T-0122: renamed from `QfjMergedFixDictionary` and stripped of the QFJ
/// `DataDictionary` field. The old QFJ-only accessor (`qfjDictionary()`) was
/// retired in T-0121 Wave 4b when `MarketDataFIXAcceptor` and its
/// `Session.setDataDictionary` call site were deleted; subsequent grep
/// confirmed zero external callers, so the wrapping QFJ instance is dead
/// weight. Plugins always saw only the SPI view ([MergedFixDictionary] —
/// `formatId`, `xmlBytes`, `tagCount`, `overlayAddedTagCount`); the rename
/// + field removal eliminates the last `QuickFIX/J *` import on the F-038
/// plugin SPI surface.
public final class MergedFixDictionaryImpl implements MergedFixDictionary {

    private final MergedDictionaryXml merged;

    /// Wraps a merged-dictionary carrier as a {@link MergedFixDictionary} view.
    ///
    /// @param mergedArg the merged-dictionary value carrier
    public MergedFixDictionaryImpl(final MergedDictionaryXml mergedArg) {
        this.merged = Objects.requireNonNull(mergedArg, "merged");
    }

    @Override
    public String formatId() {
        return merged.formatId();
    }

    @Override
    public InputStream xmlBytes() {
        return new ByteArrayInputStream(merged.mergedXml());
    }

    @Override
    public int tagCount() {
        return merged.baseTagCount() + merged.overlayAddedTagCount();
    }

    @Override
    public int overlayAddedTagCount() {
        return merged.overlayAddedTagCount();
    }
}
