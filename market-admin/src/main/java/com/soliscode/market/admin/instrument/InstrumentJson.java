package com.soliscode.market.admin.instrument;

import java.util.LinkedHashMap;
import java.util.Map;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.PriceScale;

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
        return json;
    }
}
