/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
/// Command sequencing and durable logging layer for the Electronic Market.
///
/// This module assigns monotonic sequence numbers to inbound commands, writes the durable
/// command log via Chronicle Queue, and provides that log as the sole authoritative input to
/// the matching layer. The sequencer never inspects command payloads — it copies bytes verbatim.
/// Changes to the `MatchingCommand` schema require no change to the sequencer.
///
/// One `SequencerProcessor` thread runs per matching shard in Topology B/C.
/// In Topology A (single process), `EmbeddedSequencer` acts as a trivial in-process
/// counter with no dedicated thread and no durable log.
///
/// ## Key classes
///
///   - `SequencerProcessor` - Single-threaded event loop per shard. Drains the inbound
///       `MpscArrayQueue`, inspects the 1-byte frame-type prefix, assigns sequence numbers,
///       delegates to `SequencerLogWriter`, and routes admin-command frames to
///       `SequencerAdminCommandHandler`. Runs in Topology B/C only.
///   - `SequencerLogWriter` - Wraps a Chronicle Queue `ExcerptAppender`. Writes
///       `SequencedCommand` frames: 8-byte sequence number header followed by the original
///       payload bytes verbatim.
///   - `SequencerAdminCommandHandler` - Processes admin-command frames arriving at the
///       sequencer. Validates the fencing token and delegates to the appropriate admin action.
///       Runs on the sequencer thread.
///   - `SequenceNumberStore` - Reads and writes the last-assigned sequence number to a
///       metadata file. Read on restart to resume numbering from the correct position.
///   - `EmbeddedSequencer` - Topology A: in-process counter that assigns sequence numbers
///       without a separate thread or durable log.
///   - `SequencerMetrics` - Static constants for Agrona counter slot names; helper methods
///       to claim slots from a `CountersManager`.
///
///
/// ## Design constraints
///
///   - Annotation-free: no Spring, no framework annotations. All wiring is in `market-app`.
///   - Schema-agnostic: the sequencer never reads or interprets command payload bytes.
///   - Single-threaded per shard: no locking needed on sequencer state.
///   - Depends on both `market-api` and `market-transport` (sole exception to the
///       rule that modules depend only on `market-api`; see ADR 010).
@NullMarked
package com.soliscode.market.sequencer;

import org.jspecify.annotations.NullMarked;

