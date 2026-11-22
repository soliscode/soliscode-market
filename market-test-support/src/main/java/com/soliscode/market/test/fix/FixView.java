/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

/// Read-only tag-based view of a captured FIX 4.4 message, used by
/// system tests as a `QuickFIX/J Message`-free replacement.
///
/// **Origin.** T-0129 / T-0127 design — see
/// `docs/tech-design/artio-migration/test-support-coexistence.md` §4
/// (Option B `FixView` tag-based adapter). The goal is to retire
/// `QuickFIX/J Message` from `market-test-support` and the ~111
/// system-test files in `market-system-tests` while preserving the
/// existing test assertion shape (`m.getString(tag)`,
/// `m.getInt(tag)`, …). Concrete impl is [ArtioFixView] wrapping a
/// captured byte[] + `OtfParser`-backed tag lookups.
///
/// **Semantics.** A `FixView` is a snapshot — the underlying bytes are
/// copied at capture time so the view is safe to hold across
/// subsequent FIX traffic on the same session. Accessors are O(n) over
/// the message body (~50 fields max); negligible at test scale.
///
/// **Field presence.** [#isSetField] returns `true` only for tags
/// physically present in the captured bytes. Repeating-group fields
/// are accessible via the top-level accessors when uniquely-tagged;
/// duplicated tag values inside groups return the **last** occurrence
/// (matches QFJ `Message.getString(tag)` semantics for the same case).
public interface FixView {

    /// The FIX MsgType (tag 35) of this captured message as a `String`
    /// (single-char types as their character — `"D"`, `"8"`, `"9"` —
    /// multi-char types as their concatenation — `"AB"`, `"AJ"`).
    ///
    /// @return the MsgType value of the captured message
    String msgType();

    /// Returns the value of `tag` as a `String`, or throws if the tag
    /// is not present. Use [#isSetField] to guard optional tags.
    ///
    /// @param tag the FIX tag number to read
    /// @return the tag value as a string
    String getString(int tag);

    /// Returns the value of `tag` parsed as `int`.
    ///
    /// @param tag the FIX tag number to read
    /// @return the tag value parsed as an int
    int getInt(int tag);

    /// Returns the value of `tag` parsed as `long`.
    ///
    /// @param tag the FIX tag number to read
    /// @return the tag value parsed as a long
    long getLong(int tag);

    /// Returns the value of `tag` parsed as a single `char` (the first
    /// byte of the value).
    ///
    /// @param tag the FIX tag number to read
    /// @return the tag value as its first character
    char getChar(int tag);

    /// Returns the value of `tag` parsed as `double` (FIX decimal form).
    ///
    /// @param tag the FIX tag number to read
    /// @return the tag value parsed as a double
    double getDouble(int tag);

    /// `true` when `tag` is present in the captured bytes.
    ///
    /// @param tag the FIX tag number to test
    /// @return `true` if the tag is present in the captured message
    boolean isSetField(int tag);

    /// T-0355: every value of `tag`, in the order sent: a field repeated in a repeating group (the
    /// Symbol of each line of an RFQ list); empty when absent.
    ///
    /// @param tag the FIX tag number to read
    /// @return the values
    java.util.List<String> getAll(int tag);
}
