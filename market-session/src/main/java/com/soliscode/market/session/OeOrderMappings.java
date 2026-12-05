/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.session.fixoe.OeNumericCodes;

/// The mappings of FIX order-entry values to the venue's (side, order type, peg type, auction
/// order types) and to the feature catalog, used by [ArtioFixTranslator]. Moved out of the
/// translator unchanged (T-0375).
final class OeOrderMappings {

    private OeOrderMappings() {
    }

    static int domainSide(final OeSide side) {
        return side == OeSide.BUY ? 0 : 1;
    }

    static int deriveOrderType(final OeOrdType ordType, final OeTimeInForce tif) {
        return switch (ordType) {
            case MARKET    -> 1;
            case STOP      -> 4;
            case STOP_LIMIT -> 5;
            default -> switch (tif) {
                case IOC -> 2;
                case FOK -> 3;
                default          -> 0;
            };
        };
    }

    static byte mapPegPriceType(final int fixValue, final int domainSide) {
        return switch (fixValue) {
            case OeCodes.PEG_PRIMARY -> domainSide == 0
                    ? PegType.BID_PEG.wireValue() : PegType.ASK_PEG.wireValue();
            case OeCodes.PEG_MIDPOINT -> PegType.MID_PEG.wireValue();
            case OeCodes.PEG_MARKET -> PegType.MARKET_PEG.wireValue();
            case OeCodes.PEG_LAST -> PegType.LAST_PEG.wireValue();
            default -> PegType.NONE.wireValue();
        };
    }

    static int mapAuctionOrdTypeAndTifToInternal(final OeOrdType ordType, final OeTimeInForce tif) {
        boolean isOpg = tif == OeTimeInForce.AT_THE_OPENING;
        boolean isClo = tif == OeTimeInForce.AT_THE_CLOSE;
        boolean isLegacyM = ordType == OeOrdType.MARKET_ON_OPEN;
        boolean isLegacyC = ordType == OeOrdType.MARKET_ON_CLOSE;
        if (isOpg) {
            if (isLegacyM || ordType == OeOrdType.MARKET) {
                return OrderType.MOO.wireValue();
            }
            if (ordType == OeOrdType.LIMIT) {
                return OrderType.LOO.wireValue();
            }
        }
        if (isClo) {
            if (isLegacyC || ordType == OeOrdType.MARKET) {
                return OrderType.MOC.wireValue();
            }
            if (ordType == OeOrdType.LIMIT) {
                return OrderType.LOC.wireValue();
            }
        }
        return -1;
    }

    static boolean isCoherentAuctionOrdTypeAndTif(final OeOrdType ordType, final OeTimeInForce tif) {
        if (ordType == OeOrdType.MARKET_ON_OPEN && tif != OeTimeInForce.AT_THE_OPENING) {
            return false;
        }
        if (ordType == OeOrdType.MARKET_ON_CLOSE && tif != OeTimeInForce.AT_THE_CLOSE) {
            return false;
        }
        if (tif == OeTimeInForce.AT_THE_OPENING
                && ordType != OeOrdType.MARKET_ON_OPEN
                && ordType != OeOrdType.MARKET
                && ordType != OeOrdType.LIMIT) {
            return false;
        }
        if (tif == OeTimeInForce.AT_THE_CLOSE
                && ordType != OeOrdType.MARKET_ON_CLOSE
                && ordType != OeOrdType.MARKET
                && ordType != OeOrdType.LIMIT) {
            return false;
        }
        return true;
    }

    static @Nullable OrderTypeFeature mapOrdTypeToFeature(final OeOrdType ordType) {
        return switch (ordType) {
            case MARKET    -> OrderTypeFeature.MARKET;
            case LIMIT     -> OrderTypeFeature.LIMIT;
            case STOP      -> OrderTypeFeature.STOP;
            case STOP_LIMIT -> OrderTypeFeature.STOP_LIMIT;
            case PEGGED -> OrderTypeFeature.PEGGED;
            default -> null;
        };
    }

    static @Nullable OrderTypeFeature mapInternalOrderTypeToFeature(final int internalOrderType) {
        if (internalOrderType == OrderType.MOO.wireValue()) {
            return OrderTypeFeature.MOO;
        }
        if (internalOrderType == OrderType.LOO.wireValue()) {
            return OrderTypeFeature.LOO;
        }
        if (internalOrderType == OrderType.MOC.wireValue()) {
            return OrderTypeFeature.MOC;
        }
        if (internalOrderType == OrderType.LOC.wireValue()) {
            return OrderTypeFeature.LOC;
        }
        return null;
    }

    static @Nullable TifFeature mapTifToFeature(final OeTimeInForce tif) {
        return switch (tif) {
            case DAY -> TifFeature.DAY;
            case GTC -> TifFeature.GTC;
            case AT_THE_OPENING -> TifFeature.OPG;
            case IOC -> TifFeature.IOC;
            case FOK -> TifFeature.FOK;
            case AT_THE_CLOSE -> TifFeature.CLO;
            case GTD -> TifFeature.GTD;
            default -> null;
        };
    }

    static @Nullable SideFeature mapSideToFeature(final OeSide side) {
        return switch (side) {
            case BUY  -> SideFeature.BUY;
            case SELL -> SideFeature.SELL;
            case SELL_SHORT -> SideFeature.SELL_SHORT;
            case SELL_SHORT_EXEMPT -> SideFeature.SELL_SHORT_EXEMPT;
            default -> null;
        };
    }

    static @Nullable PegTypeFeature mapPegPriceTypeToFeature(final int rawPegType) {
        return switch (rawPegType) {
            case OeCodes.PEG_MIDPOINT -> PegTypeFeature.MIDPOINT;
            case OeCodes.PEG_LAST -> PegTypeFeature.LAST;
            case OeCodes.PEG_MARKET -> PegTypeFeature.MARKET;
            case OeCodes.PEG_PRIMARY -> PegTypeFeature.PRIMARY;
            default -> null;
        };
    }

    /// A cancel/replace's `OrdType (40)`; absent, the order's own (market or limit).
    ///
    /// @param a the request
    /// @param origCtx the order it replaces
    /// @return the order type the replace means
    static OeOrdType replacementFixOrdType(final OeCancelReplaceView a, final MutableOrderContext origCtx) {
        if (a.hasOrderType()) {
            return a.orderType();
        }
        return origCtx.orderType() == 1 ? OeOrdType.MARKET : OeOrdType.LIMIT;
    }

    /// A cancel/replace's `TimeInForce (59)`; absent, the order's own; the auction's when its
    /// `TradingSessionSubID (625)` names one (T-0485).
    ///
    /// @param a the request
    /// @param origCtx the order it replaces
    /// @return the time in force the replace means
    static OeTimeInForce replacementFixTif(final OeCancelReplaceView a, final MutableOrderContext origCtx) {
        return OrderTradingSessions.effective(a, statedReplacementFixTif(a, origCtx));
    }

    /// The `TimeInForce (59)` a cancel/replace states, the order's when it states none (T-0485: before its
    /// `TradingSessionSubID (625)`).
    ///
    /// @param a the request
    /// @param origCtx the order
    /// @return the time in force it states
    static OeTimeInForce statedReplacementFixTif(final OeCancelReplaceView a, final MutableOrderContext origCtx) {
        return a.hasTimeInForce() ? a.timeInForce() : OeNumericCodes.timeInForce(origCtx.timeInForce());
    }
}
