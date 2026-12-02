/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0511 — the texts of an `ExecID` and of a trade id.
@Tag("unit")
class VenueIdsTest {

    private static final long INCARNATION = 0xA5A5_1234_5678_9ABCL;

    @Test
    @DisplayName("an ExecID is 20 characters of the URL-safe alphabet, and the same record gives the same one")
    void anExecIdIsTwentyCharactersOfTheUrlSafeAlphabet() {
        String execId = VenueIds.execId(INCARNATION, 3, 123_456_789L);

        assertThat(execId).hasSize(VenueIds.EXEC_ID_LENGTH).matches("[A-Za-z0-9_-]{20}");
        assertThat(VenueIds.execId(INCARNATION, 3, 123_456_789L)).isEqualTo(execId);
        assertThat(execId).as("never a decimal number of at most 19 digits, as a counter's id is")
                .hasSizeGreaterThan(Long.toString(Long.MAX_VALUE).length());
    }

    @Test
    @DisplayName("an ExecID differs when the incarnation, the shard or the record number does")
    void anExecIdDiffersWhenAnyPartDoes() {
        Set<String> ids = new HashSet<>();
        for (final long incarnation : new long[] {1L, 2L, INCARNATION, INCARNATION ^ (1L << 59)}) {
            for (int shard = 0; shard < VenueIds.TRADE_SHARDS; shard++) {
                for (final long record : new long[] {1L, 2L, 63L, 64L, (1L << 56) - 1}) {
                    ids.add(VenueIds.execId(incarnation, shard, record));
                }
            }
        }
        assertThat(ids).as("4 incarnations, 16 shards, 5 record numbers").hasSize(4 * 16 * 5);
    }

    @Test
    @DisplayName("an ExecID holds the low 60 bits of the incarnation, and the record number's 56")
    void anExecIdHoldsTheLowSixtyBitsOfTheIncarnation() {
        assertThat(VenueIds.execId(INCARNATION, 0, 1L))
                .as("the top four bits of the incarnation are not in it")
                .isEqualTo(VenueIds.execId(INCARNATION ^ (1L << 63), 0, 1L));
        assertThat(VenueIds.execId(INCARNATION, 0, 1L))
                .isNotEqualTo(VenueIds.execId(INCARNATION ^ (1L << 59), 0, 1L));
        assertThat(VenueIds.execId(0L, 0, 0L)).isEqualTo("AAAAAAAAAAAAAAAAAAAA");
        assertThat(VenueIds.execId(0L, 0, 1L)).as("most significant first").isEqualTo("AAAAAAAAAAAAAAAAAAAB");
        assertThat(VenueIds.execId(0L, 1, 0L)).as("the shard is above the record number")
                .isEqualTo("AAAAAAAAAA" + "EAAAAAAAAA");
    }

    @Test
    @DisplayName("a trade id is 22 characters, the incarnation then the number, each whole and unsigned")
    void aTradeIdIsTwentyTwoCharacters() {
        String tradeId = VenueIds.tradeId(INCARNATION, 77L);

        assertThat(tradeId).hasSize(VenueIds.TRADE_ID_LENGTH).matches("[A-Za-z0-9_-]{22}");
        assertThat(tradeId.substring(0, 11)).isEqualTo(VenueIds.tradeId(INCARNATION, 0L).substring(0, 11));
        assertThat(tradeId.substring(11)).isEqualTo(VenueIds.tradeId(0L, 77L).substring(11));
        assertThat(VenueIds.tradeId(INCARNATION, 77L)).isNotEqualTo(VenueIds.tradeId(INCARNATION + 1, 77L))
                .isNotEqualTo(VenueIds.tradeId(INCARNATION, 78L));
        assertThat(VenueIds.tradeId(INCARNATION ^ (1L << 63), 77L)).as("every bit of the incarnation counts")
                .isNotEqualTo(tradeId);
        assertThat(VenueIds.tradeId(1L, -1L)).as("a number with its top bit set, written unsigned")
                .isEqualTo("AAAAAAAAAAB" + "P__________");
    }

    @Test
    @DisplayName("the byte writers write the same text as the string makers")
    void theByteWritersWriteTheSameText() {
        byte[] target = new byte[64];

        int written = VenueIds.putExecId(target, 5, INCARNATION, 2, 9_999L);
        assertThat(written).isEqualTo(VenueIds.EXEC_ID_LENGTH);
        assertThat(new String(target, 5, written, StandardCharsets.US_ASCII))
                .isEqualTo(VenueIds.execId(INCARNATION, 2, 9_999L));

        written = VenueIds.putTradeId(target, 30, INCARNATION, 9_999L);
        assertThat(written).isEqualTo(VenueIds.TRADE_ID_LENGTH);
        assertThat(new String(target, 30, written, StandardCharsets.US_ASCII))
                .isEqualTo(VenueIds.tradeId(INCARNATION, 9_999L));
    }

    @Test
    @DisplayName("a trade's number names its shard, and 15 is RFQ's")
    void aTradesNumberNamesItsShard() {
        assertThat(VenueIds.shardOfTrade(123L)).isZero();
        assertThat(VenueIds.shardOfTrade((3L << 59) | (42L << 20) | 1L)).isEqualTo(3);
        assertThat(VenueIds.shardOfTrade((15L << 59) | 7L)).isEqualTo(15);
        assertThat(VenueIds.shardOfTrade(Long.MIN_VALUE | (3L << 59))).as("the sign bit is not the shard's")
                .isEqualTo(3);
    }
}
