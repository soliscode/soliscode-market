/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.List;
import java.util.Objects;

/// The message limit in force on a session, for a dialect with the throttle extension to write
/// (F-040 Rule CAP-3, F-027 Rule TX-4). What it cannot say goes in the message's own text field.
///
/// @param messages        how many messages the limit allows in each interval
/// @param intervalSeconds the interval, in seconds
/// @param action          what happens to a message over the limit
/// @param countedMsgTypes the `MsgType (35)` of each message the limit counts
public record ThrottleDescription(int messages, int intervalSeconds, Action action, List<String> countedMsgTypes) {

    /// What happens to a message over the limit.
    public enum Action {
        /// It is queued.
        QUEUE_INBOUND,

        /// It is rejected.
        REJECT,

        /// Only a warning is sent.
        WARNING
    }

    /// Copies the message types.
    public ThrottleDescription {
        Objects.requireNonNull(action, "action");
        countedMsgTypes = List.copyOf(countedMsgTypes);
    }
}
