/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.SecurityIdSource;

import uk.co.real_logic.artio.util.AsciiBuffer;

/// Feature 041 RD-4 (T-0294): the instruments a `MarketDataRequest (35=V)` names, one per
/// `NoRelatedSym (146)` entry, by `Symbol (55)`, by `SecurityID (48)` and `SecurityIDSource (22)`,
/// or by both. Used by the FIX market-data acceptor and the SBE control plane, which read the
/// request with Artio's OTF parser and hand this every `55`, `48` and `22` they see.
///
/// The parser is run without a dictionary, so it reports no group boundaries. An entry starts
/// at the first of the three tags after the previous entry: at the group's delimiter (the first
/// of them in the request, which FIX requires in every entry), or at a tag the current entry
/// already has.
///
/// A request that names no `SecurityID` is served as before, from its symbols. One that does is
/// resolved by [#resolve]: each entry's pair is looked up in the [InstrumentService] and the
/// instrument's symbol takes the entry's place, so the rest of the request path is unchanged.
///
/// **Threading.** Owned by the single thread that parses the requests; reused across them.
public final class MdRequestInstruments {

    /// The most entries read from one request.
    public static final int MAX_ENTRIES = 256;

    private static final int TAG_SYMBOL = 55;
    private static final int TAG_SECURITY_ID = 48;
    private static final int TAG_SECURITY_ID_SOURCE = 22;
    private static final int FIELD_BUFFER_SIZE = 64;

    private final byte[] symbols = new byte[MAX_ENTRIES * FIELD_BUFFER_SIZE];
    private final byte[] securityIds = new byte[MAX_ENTRIES * FIELD_BUFFER_SIZE];
    private final byte[] sources = new byte[MAX_ENTRIES * FIELD_BUFFER_SIZE];
    /// Per entry, the value's length; `-1` when the entry does not have the tag.
    private final int[] symbolLengths = new int[MAX_ENTRIES];
    private final int[] securityIdLengths = new int[MAX_ENTRIES];
    private final int[] sourceLengths = new int[MAX_ENTRIES];
    private int count;
    private boolean overflow;
    private int delimiterTag;
    private boolean namesSecurityId;
    private String[] resolved = new String[0];
    private String refusal = "";
    private boolean refusalUnknownInstrument;

    /// Creates an empty collector.
    public MdRequestInstruments() {
        reset();
    }

    /// Clears the collected entries, before a request is parsed.
    public void reset() {
        count = 0;
        overflow = false;
        delimiterTag = 0;
        namesSecurityId = false;
        refusal = "";
        refusalUnknownInstrument = false;
    }

    /// Takes one field of the request; any tag other than `55`, `48` and `22` is ignored.
    ///
    /// @param tag    the field's tag
    /// @param buffer the buffer holding its value
    /// @param offset the value's offset
    /// @param length the value's length
    public void onField(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
        if (tag != TAG_SYMBOL && tag != TAG_SECURITY_ID && tag != TAG_SECURITY_ID_SOURCE) {
            return;
        }
        if (tag != TAG_SYMBOL) {
            namesSecurityId = true;
        }
        if (count == 0) {
            delimiterTag = tag;
            startEntry();
        } else if (tag == delimiterTag || lengths(tag)[count - 1] >= 0) {
            startEntry();
        }
        if (overflow) {
            return;
        }
        final int copy = Math.min(length, FIELD_BUFFER_SIZE);
        buffer.getBytes(offset, values(tag), (count - 1) * FIELD_BUFFER_SIZE, copy);
        lengths(tag)[count - 1] = copy;
    }

    private void startEntry() {
        if (count >= MAX_ENTRIES) {
            overflow = true;
            return;
        }
        symbolLengths[count] = -1;
        securityIdLengths[count] = -1;
        sourceLengths[count] = -1;
        count++;
    }

    private byte[] values(final int tag) {
        return tag == TAG_SYMBOL ? symbols : tag == TAG_SECURITY_ID ? securityIds : sources;
    }

    private int[] lengths(final int tag) {
        return tag == TAG_SYMBOL ? symbolLengths : tag == TAG_SECURITY_ID ? securityIdLengths : sourceLengths;
    }

    /// Whether the request named an instrument by `SecurityID (48)` or `SecurityIDSource (22)`.
    /// When it did not, it is served from its symbols as before.
    ///
    /// @return `true` if any entry has `48` or `22`
    public boolean namesSecurityId() {
        return namesSecurityId;
    }

    /// Whether the request had more than [#MAX_ENTRIES] entries.
    ///
    /// @return `true` if entries were dropped
    public boolean overflow() {
        return overflow;
    }

    /// The number of entries collected.
    ///
    /// @return the entry count
    public int count() {
        return count;
    }

    /// Resolves every entry to its instrument's symbol (RD-4): a `Symbol` alone stands as it is;
    /// a `SecurityID` with its `SecurityIDSource` names the instrument holding that pair, which
    /// must be the one the entry's `Symbol` names, if it has one.
    ///
    /// @param instrumentService where the pairs are looked up, or `null` (none is known)
    /// @return `true` with the symbols in [#resolvedSymbols]; or `false`, with the reason in
    ///         [#refusal] and [#refusalUnknownInstrument]
    public boolean resolve(final @Nullable InstrumentService instrumentService) {
        final String[] out = new String[count];
        for (int i = 0; i < count; i++) {
            final String symbol = text(symbols, symbolLengths, i);
            final String securityId = text(securityIds, securityIdLengths, i);
            final String source = text(sources, sourceLengths, i);
            final boolean hasId = !securityId.isEmpty();
            if (hasId != !source.isEmpty()) {
                return refuse(false, hasId ? "SecurityID requires SecurityIDSource"
                        : "SecurityIDSource requires SecurityID");
            }
            if (!hasId) {
                out[i] = symbol;
                continue;
            }
            final SecurityIdSource idSource = SecurityIdSource.fromFix(source);
            if (idSource == null) {
                return refuse(false, "Unsupported SecurityIDSource " + source);
            }
            final Instrument instrument = instrumentService == null ? null
                    : instrumentService.findInstrumentBySecurityId(idSource, securityId).orElse(null);
            if (instrument == null) {
                return refuse(true, "Unknown SecurityID " + securityId + " (SecurityIDSource " + source + ")");
            }
            if (!symbol.isEmpty() && !symbol.equals(instrument.symbol())) {
                return refuse(true, "SecurityID " + securityId + " (SecurityIDSource " + source
                        + ") is not Symbol " + symbol);
            }
            out[i] = instrument.symbol();
        }
        resolved = out;
        return true;
    }

    private boolean refuse(final boolean unknownInstrument, final String reason) {
        refusalUnknownInstrument = unknownInstrument;
        refusal = reason;
        return false;
    }

    private static String text(final byte[] values, final int[] lengths, final int entry) {
        final int length = lengths[entry];
        return length <= 0 ? "" : new String(values, entry * FIELD_BUFFER_SIZE, length, StandardCharsets.US_ASCII);
    }

    /// The symbols of the entries, in request order, after a successful [#resolve].
    ///
    /// @return the symbols
    public String[] resolvedSymbols() {
        return resolved.clone();
    }

    /// Why [#resolve] refused the request, for `Text (58)`.
    ///
    /// @return the reason; empty if it did not
    public String refusal() {
        return refusal;
    }

    /// Whether the refusal is an unknown instrument (an unknown pair, or a pair and a symbol that
    /// name different instruments), answered with the unknown-symbol `MDReqRejReason`, rather
    /// than a malformed request.
    ///
    /// @return `true` for an unknown instrument
    public boolean refusalUnknownInstrument() {
        return refusalUnknownInstrument;
    }
}
