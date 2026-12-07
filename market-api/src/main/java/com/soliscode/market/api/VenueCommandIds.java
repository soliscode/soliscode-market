/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0523 (ADR 061, section 1): the id of a venue command, a command for every shard
/// ([CommandType#CLOSE_DAY], the kill switches and their release, a venue-wide
/// [CommandType#STATE_TRANSITION]), carried in the command's `orderId`:
/// `[0:1][producer:12][count:51]`, so that every id is positive, whatever its producer (Codex's branch
/// review: with 52 count bits a producer of 2048 or more set the sign bit). Id 0 is "no venue id": such a
/// command is applied each time and never passed over.
public final class VenueCommandIds {

    /// The bits of the count.
    public static final int COUNT_BITS = 51;
    /// The largest count.
    public static final long MAX_COUNT = (1L << COUNT_BITS) - 1;
    /// The largest producer.
    public static final int MAX_PRODUCER = 4095;

    private VenueCommandIds() {
    }

    /// The id of a producer's venue command.
    ///
    /// @param producer the producer, 1 to [#MAX_PRODUCER]
    /// @param count the count, 1 to [#MAX_COUNT]
    /// @return the id
    public static long of(final int producer, final long count) {
        if (producer < 1 || producer > MAX_PRODUCER) {
            throw new IllegalArgumentException("producer " + producer + " is not 1 to " + MAX_PRODUCER);
        }
        if (count < 1 || count > MAX_COUNT) {
            throw new IllegalArgumentException("count " + count + " is not 1 to " + MAX_COUNT);
        }
        return ((long) producer << COUNT_BITS) | count;
    }

    /// Whether a command is a venue command: a [CommandType#CLOSE_DAY], a kill switch or its release, or a
    /// [CommandType#STATE_TRANSITION] of every instrument (instrument −1).
    ///
    /// @param commandType the command's type
    /// @param instrumentId the command's instrument
    /// @return `true` for a venue command
    public static boolean isVenueCommand(final int commandType, final int instrumentId) {
        return commandType == CommandType.CLOSE_DAY.wireValue()
                || commandType == CommandType.KILL_SWITCH_SESSION.wireValue()
                || commandType == CommandType.KILL_SWITCH_FIRM.wireValue()
                || commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()
                || commandType == CommandType.KILL_SWITCH_RELEASE.wireValue()
                || (commandType == CommandType.STATE_TRANSITION.wireValue() && instrumentId == -1);
    }

    /// The producer of an id.
    ///
    /// @param id the id
    /// @return the producer, 0 for id 0
    public static int producer(final long id) {
        return (int) (id >>> COUNT_BITS);
    }

    /// The count of an id.
    ///
    /// @param id the id
    /// @return the count
    public static long count(final long id) {
        return id & MAX_COUNT;
    }
}
