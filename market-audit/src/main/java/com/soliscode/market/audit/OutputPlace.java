/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.audit;

/// T-0524 (ADR 063, section 1): where a reader of a matching cluster's output has got to in a shard: the identity
/// of an output record, `(incarnation, shard, command number, count)`, with its number, the log position of its
/// entry and the first incarnation of its log. Audit keeps one for each shard and each log, with its records.
///
/// @param firstIncarnation the log's first incarnation
/// @param incarnation the record's incarnation
/// @param shard the shard
/// @param commandNumber the command number of the record's entry
/// @param count the record's count within its entry, from 1
/// @param recordNumber the record's number in the shard's output
/// @param logPosition where the record's entry ends in the log
public record OutputPlace(long firstIncarnation, long incarnation, int shard, long commandNumber, int count,
        long recordNumber, long logPosition) {
}
