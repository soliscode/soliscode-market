/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin.instrument;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.SecurityIdSource;

import tools.jackson.databind.JsonNode;

/// An instrument as admin REST shows it (T-0290, ADR 046): its prices (`tick`, `lowestPrice`,
/// `highestPrice`) as decimal strings, which neither depend on the venue's price scale nor lose
/// precision in JSON past 2⁵³. A price limit of 0 (none) is omitted. The other fields are as on
/// [Instrument].
final class InstrumentJson {

    private InstrumentJson() {
    }

    /// The instrument as admin REST shows it.
    ///
    /// @param instrument the instrument
    /// @return its fields, in a stable order
    static Map<String, Object> of(final Instrument instrument) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", instrument.id());
        json.put("symbol", instrument.symbol());
        json.put("tick", PriceScale.format(instrument.tickSize()));
        if (instrument.minPrice() > 0) {
            json.put("lowestPrice", PriceScale.format(instrument.minPrice()));
        }
        if (instrument.maxPrice() > 0) {
            json.put("highestPrice", PriceScale.format(instrument.maxPrice()));
        }
        json.put("lotSize", instrument.lotSize());
        json.put("maxOrderSize", instrument.maxOrderSize());
        json.put("tradingMode", instrument.tradingMode());
        json.put("minQty", instrument.minQty());
        json.put("maxQty", instrument.maxQty());
        json.put("priceBandEnabled", instrument.priceBandEnabled());
        if (instrument.priceBandReference() != null) {
            json.put("priceBandReference", instrument.priceBandReference());
        }
        json.put("priceBandWidthBps", instrument.priceBandWidthBps());
        json.put("minDisplayQty", instrument.minDisplayQty());
        json.put("halted", instrument.halted());
        json.put("suspended", instrument.suspended());
        json.put("groupId", instrument.groupId());
        json.put("createdAtNanos", instrument.createdAtNanos());
        json.put("updatedAtNanos", instrument.updatedAtNanos());
        json.put("configOverrides", instrument.configOverrides());
        if (!instrument.reference().isEmpty()) {
            json.put("reference", reference(instrument.reference()));
        }
        return json;
    }

    /// Feature 041: the reference data as admin REST shows it; absent fields are omitted, the coupon
    /// is a decimal string and the dates are `YYYY-MM-DD`.
    ///
    /// @param reference the reference data
    /// @return its fields
    static Map<String, Object> reference(final InstrumentReference reference) {
        Map<String, Object> json = new LinkedHashMap<>();
        putIfSet(json, "securityType", reference.securityType());
        putIfSet(json, "securityId", reference.securityId());
        putIfSet(json, "securityIdSource", reference.securityIdSource());
        putIfSet(json, "couponRate", reference.couponRate() == null ? null
                : reference.couponRate().stripTrailingZeros().toPlainString());
        putIfSet(json, "maturityDate", reference.maturityDate() == null ? null : reference.maturityDate().toString());
        putIfSet(json, "issueDate", reference.issueDate() == null ? null : reference.issueDate().toString());
        putIfSet(json, "currency", reference.currency());
        return json;
    }

    /// Feature 041: reference data from a request body's `reference` object.
    ///
    /// @param node the `reference` object
    /// @return the reference data (not yet validated: the service validates it)
    /// @throws IllegalArgumentException naming the field, if a value cannot be read
    static InstrumentReference parseReference(final JsonNode node) {
        if (!node.isObject()) {
            throw new IllegalArgumentException("reference must be an object");
        }
        String source = text(node, "securityIdSource");
        SecurityIdSource idSource = null;
        if (source != null) {
            try {
                idSource = SecurityIdSource.valueOf(source);
            } catch (final IllegalArgumentException e) {
                throw new IllegalArgumentException("reference.securityIdSource " + source
                        + " is not one of CUSIP, SEDOL, ISIN, RIC, EXCHANGE_SYMBOL", e);
            }
        }
        String coupon = text(node, "couponRate");
        BigDecimal couponRate = null;
        if (coupon != null) {
            try {
                couponRate = new BigDecimal(coupon);
            } catch (final NumberFormatException e) {
                throw new IllegalArgumentException("reference.couponRate " + coupon + " is not a decimal", e);
            }
        }
        return new InstrumentReference(text(node, "securityType"), text(node, "securityId"), idSource, couponRate,
                date(node, "maturityDate"), date(node, "issueDate"), text(node, "currency"));
    }

    private static void putIfSet(final Map<String, Object> json, final String key, final @Nullable Object value) {
        if (value != null) {
            json.put(key, value.toString());
        }
    }

    private static @Nullable String text(final JsonNode node, final String field) {
        return node.hasNonNull(field) ? node.get(field).asString() : null;
    }

    private static @Nullable LocalDate date(final JsonNode node, final String field) {
        String value = text(node, field);
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (final DateTimeParseException e) {
            throw new IllegalArgumentException("reference." + field + " " + value + " is not a date (YYYY-MM-DD)", e);
        }
    }
}
