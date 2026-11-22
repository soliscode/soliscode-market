/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import org.agrona.DirectBuffer;

/// A sequenced command read from the durable command log.
///
/// Contains the sequence number assigned by the sequencer and the raw
/// command payload bytes. The payload is not interpreted by the sequencer
/// module -- it is passed verbatim to the matching layer for decoding.
///
/// Instances are transient: the backing `DirectBuffer` is valid only until
/// the tailer advances to the next entry. Callers that need to retain the
/// data must copy it before advancing.
///
/// @param seqNo the monotonic sequence number assigned by the sequencer
/// @param payload the raw command bytes as an Agrona [DirectBuffer]
/// @param payloadLength the number of valid bytes in the payload buffer
public record SequencedCommand(
        long seqNo,
        DirectBuffer payload,
        int payloadLength) {}
