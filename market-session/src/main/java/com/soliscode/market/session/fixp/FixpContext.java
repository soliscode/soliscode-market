/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

/// What every connection of one acceptor shares.
///
/// @param settings the acceptor's settings
/// @param establishment Negotiate and Establish
/// @param handler takes each application message accepted
/// @param listener told of each connection established and ended
record FixpContext(FixpSettings settings, FixpEstablishment establishment, FixpApplicationHandler handler,
        FixpSessionListener listener) {
}
