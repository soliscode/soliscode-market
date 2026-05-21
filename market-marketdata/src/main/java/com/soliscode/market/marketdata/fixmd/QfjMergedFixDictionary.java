package com.soliscode.market.marketdata.fixmd;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Objects;

import com.soliscode.market.api.fixmd.spi.MergedFixDictionary;

import quickfix.DataDictionary;

/// Adapter exposing a [MergedDictionaryXml] through the
/// [com.soliscode.market.api.fixmd.spi.MergedFixDictionary] SPI view, while also
/// holding the pre-parsed `quickfix.DataDictionary` instance the platform uses for
/// QFJ session binding at onLogon. Plugins never see the QFJ instance.
public final class QfjMergedFixDictionary implements MergedFixDictionary {

    private final MergedDictionaryXml merged;
    private final DataDictionary qfjDict;

    public QfjMergedFixDictionary(final MergedDictionaryXml mergedArg, final DataDictionary qfjDictArg) {
        this.merged = Objects.requireNonNull(mergedArg, "merged");
        this.qfjDict = Objects.requireNonNull(qfjDictArg, "qfjDict");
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

    /// Returns the pre-parsed QFJ `DataDictionary` for `MarketDataAcceptor.onLogon`'s
    /// `Session.setDataDictionary` call. Package-private — never exposed to plugins.
    ///
    /// @return the QFJ dictionary
    DataDictionary qfjDictionary() {
        return qfjDict;
    }
}
