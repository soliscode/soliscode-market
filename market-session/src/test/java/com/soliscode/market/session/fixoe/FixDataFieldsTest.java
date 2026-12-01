/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0182: which message has which data field. `Sp2CompletenessTest` checks the whole list against the
/// dictionaries.
@Tag("unit")
class FixDataFieldsTest {

    @ParameterizedTest
    @CsvSource({
        "90,91,DFGqBER", "212,213,DFGqBER", "93,89,DFGqBER",     // the header's and the trailer's
        "95,96,BE", "1401,1402,BE", "1403,1404,BE",
        "354,355,DFGq", "348,349,DFGq", "42947,42948,DFGq",
        "1678,1697,DFGq", "43109,42684,DFGq", "43111,42982,DFGq", // not the next tag
        "1525,1527,DFG", "2351,2352,DFG", "2651,2652,DG",
        "355,-1,''", "11,-1,''"})
    @DisplayName("a length field has its data field on the messages that have the pair, and none on any other")
    void aPairIsOnItsOwnMessages(final int lengthTag, final int dataTag, final String messages) {
        for (final String type : new String[] {"D", "F", "G", "q", "BE", "R"}) {
            long packed = type.length() == 1 ? type.charAt(0) : type.charAt(0) | (long) type.charAt(1) << 8;
            assertThat(FixDataFields.dataTag(packed, lengthTag)).as("%d on %s", lengthTag, type)
                    .isEqualTo(messages.contains(type) ? dataTag : -1);
            assertThat(FixDataFields.isOrderMessage(packed)).as(type).isEqualTo("DFGq".contains(type));
        }
    }
}
