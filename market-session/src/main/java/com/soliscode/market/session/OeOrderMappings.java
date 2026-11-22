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
import com.soliscode.market.api.fixoe.spi.OeCodes;

/// The mappings of FIX order-entry values to the venue's (side, order type, peg type, auction
/// order types) and to the feature catalog, used by [ArtioFixTranslator]. Moved out of the
/// translator unchanged (T-0375).
final class OeOrderMappings {

    private static final int FIX_TIF_DAY = OeCodes.TIF_DAY;
    private static final int FIX_TIF_GTC = OeCodes.TIF_GTC;
    private static final int FIX_TIF_OPG = OeCodes.TIF_OPG;
    private static final int FIX_TIF_IOC = OeCodes.TIF_IOC;
    private static final int FIX_TIF_FOK = OeCodes.TIF_FOK;
    private static final int FIX_TIF_CLO = OeCodes.TIF_CLO;
    private static final int FIX_TIF_GTD = OeCodes.TIF_GTD;
    private static final int FIX_ORDTYPE_MARKET = OeCodes.ORD_TYPE_MARKET;
    private static final int FIX_ORDTYPE_LIMIT = OeCodes.ORD_TYPE_LIMIT;
    private static final int FIX_ORDTYPE_STOP = OeCodes.ORD_TYPE_STOP;
    private static final int FIX_ORDTYPE_STOPLIMIT = OeCodes.ORD_TYPE_STOP_LIMIT;
    private static final int FIX_ORDTYPE_MOO_LEGACY = OeCodes.ORD_TYPE_MARKET_ON_OPEN;
    private static final int FIX_ORDTYPE_MOC_LEGACY = OeCodes.ORD_TYPE_MARKET_ON_CLOSE;
    private static final int FIX_SIDE_BUY = OeCodes.SIDE_BUY;
    private static final int FIX_SIDE_SELL = OeCodes.SIDE_SELL;

    private OeOrderMappings() {
    }

    static int domainSide(final int fixSide) {
        return fixSide == FIX_SIDE_BUY ? 0 : 1;
    }

    static int deriveOrderType(final int fixOrdType, final int fixTif) {
        return switch (fixOrdType) {
            case FIX_ORDTYPE_MARKET    -> 1;
            case FIX_ORDTYPE_STOP      -> 4;
            case FIX_ORDTYPE_STOPLIMIT -> 5;
            default -> switch (fixTif) {
                case FIX_TIF_IOC -> 2;
                case FIX_TIF_FOK -> 3;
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

    static int mapAuctionOrdTypeAndTifToInternal(final int fixOrdType, final int fixTif) {
        boolean isOpg = fixTif == FIX_TIF_OPG;
        boolean isClo = fixTif == FIX_TIF_CLO;
        boolean isLegacyM = fixOrdType == FIX_ORDTYPE_MOO_LEGACY;
        boolean isLegacyC = fixOrdType == FIX_ORDTYPE_MOC_LEGACY;
        if (isOpg) {
            if (isLegacyM || fixOrdType == FIX_ORDTYPE_MARKET) {
                return OrderType.MOO.wireValue();
            }
            if (fixOrdType == FIX_ORDTYPE_LIMIT) {
                return OrderType.LOO.wireValue();
            }
        }
        if (isClo) {
            if (isLegacyC || fixOrdType == FIX_ORDTYPE_MARKET) {
                return OrderType.MOC.wireValue();
            }
            if (fixOrdType == FIX_ORDTYPE_LIMIT) {
                return OrderType.LOC.wireValue();
            }
        }
        return -1;
    }

    static boolean isCoherentAuctionOrdTypeAndTif(final int fixOrdType, final int fixTif) {
        if (fixOrdType == FIX_ORDTYPE_MOO_LEGACY && fixTif != FIX_TIF_OPG) {
            return false;
        }
        if (fixOrdType == FIX_ORDTYPE_MOC_LEGACY && fixTif != FIX_TIF_CLO) {
            return false;
        }
        if (fixTif == FIX_TIF_OPG
                && fixOrdType != FIX_ORDTYPE_MOO_LEGACY
                && fixOrdType != FIX_ORDTYPE_MARKET
                && fixOrdType != FIX_ORDTYPE_LIMIT) {
            return false;
        }
        if (fixTif == FIX_TIF_CLO
                && fixOrdType != FIX_ORDTYPE_MOC_LEGACY
                && fixOrdType != FIX_ORDTYPE_MARKET
                && fixOrdType != FIX_ORDTYPE_LIMIT) {
            return false;
        }
        return true;
    }

    static @Nullable OrderTypeFeature mapOrdTypeToFeature(final int fixOrdType) {
        return switch (fixOrdType) {
            case FIX_ORDTYPE_MARKET    -> OrderTypeFeature.MARKET;
            case FIX_ORDTYPE_LIMIT     -> OrderTypeFeature.LIMIT;
            case FIX_ORDTYPE_STOP      -> OrderTypeFeature.STOP;
            case FIX_ORDTYPE_STOPLIMIT -> OrderTypeFeature.STOP_LIMIT;
            case OeCodes.ORD_TYPE_PEGGED -> OrderTypeFeature.PEGGED;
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

    static @Nullable TifFeature mapTifToFeature(final int fixTif) {
        return switch (fixTif) {
            case FIX_TIF_DAY -> TifFeature.DAY;
            case FIX_TIF_GTC -> TifFeature.GTC;
            case FIX_TIF_OPG -> TifFeature.OPG;
            case FIX_TIF_IOC -> TifFeature.IOC;
            case FIX_TIF_FOK -> TifFeature.FOK;
            case FIX_TIF_CLO -> TifFeature.CLO;
            case FIX_TIF_GTD -> TifFeature.GTD;
            default -> null;
        };
    }

    static @Nullable SideFeature mapSideToFeature(final int fixSide) {
        return switch (fixSide) {
            case FIX_SIDE_BUY  -> SideFeature.BUY;
            case FIX_SIDE_SELL -> SideFeature.SELL;
            case OeCodes.SIDE_SELL_SHORT -> SideFeature.SELL_SHORT;
            case OeCodes.SIDE_SELL_SHORT_EXEMPT -> SideFeature.SELL_SHORT_EXEMPT;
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
}
