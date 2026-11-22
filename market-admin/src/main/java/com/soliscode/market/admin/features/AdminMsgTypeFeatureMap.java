/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.features;

import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.MassOpFeature;

/// Static immutable lookup from FIX `MsgType` to its venue feature
/// catalog entry, scoped to **admin-port** message types.
///
/// Used by `AdminFIXHandler.onMessage` to translate disabled admin
/// MsgTypes into catalog-vocabulary rejection messages (Feature 034
/// R-04).
///
/// Today the admin-port carries only one catalog-gated MsgType:
/// `OrderMassActionRequest (35=CA)` (T-0029). The map is intentionally
/// separate from `SessionMsgTypeFeatureMap` to keep each module's gate
/// self-contained.
public final class AdminMsgTypeFeatureMap {

    private static final Map<String, CatalogValue> MAP = Map.ofEntries(
            Map.entry("CA", MassOpFeature.MASS_ACTION));

    private AdminMsgTypeFeatureMap() {
        // utility class
    }

    /// Returns the catalog value associated with `msgType`, or `null`
    /// if the admin MsgType is not catalog-gated.
    ///
    /// @param msgType FIX `MsgType` string (e.g. `"CA"`)
    /// @return associated catalog value or `null`
    public static @Nullable CatalogValue lookup(final String msgType) {
        return MAP.get(msgType);
    }
}
