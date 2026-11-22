/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// A component that reads the time of day from the venue clock and is given it after
/// construction (T-0218). The application wiring calls [#setVenueClock] on every such component
/// before it is used; until then the component reads the system clock.
public interface VenueClockAware {

    /// Sets the venue clock.
    ///
    /// @param venueClock the venue clock
    void setVenueClock(VenueClock venueClock);
}
