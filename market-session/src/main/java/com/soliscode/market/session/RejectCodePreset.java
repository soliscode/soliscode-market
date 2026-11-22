/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.EnumMap;

import com.soliscode.market.api.RejectCause;

/// Enumerates the named per-venue reject-code presets shipped with
/// the platform. Each preset overlays a small set of changes on top
/// of the FIX-spec-correct baseline. Per-cause overrides applied
/// via `market.session.reject-codes.overrides` further refine the
/// resolved table.
///
/// See ADR 021 (`docs/system-design/system/decisions/021-configurable-reject-codes.md`)
/// for the rationale and the per-venue selection guide at
/// `docs/tech-design/reference/reject-code-mapping.md`.
public enum RejectCodePreset {

    /// FIX 4.4-spec-correct mapping (the default). Codifies the
    /// choices made in Feature 035: `OrdRejReason=11` for coherence
    /// and price-presence violations; `=4` for phase-acceptance and
    /// freeze-window violations; `=2` for kill-switch; `=1` for
    /// unknown symbol; `=6` for duplicate ClOrdID; `=3` for a limit
    /// exceeded; `=0` for the catch-all causes.
    FIX_SPEC,

    /// NYSE-style mapping: emits `OrdRejReason=8` ("not allowed in
    /// current trading phase" by NYSE convention; FIX 4.4 spec
    /// reserves `=8` for "Stale order") for phase, freeze, and
    /// coherence/price-presence rejections — matching the NYSE
    /// arca-pillar drop-in convention.
    NYSE_STYLE,

    /// Nasdaq-style mapping: emits `OrdRejReason=8` for phase /
    /// freeze rejections (similar to NYSE), and additionally for
    /// unsupported `OrdType` (Nasdaq does not distinguish
    /// "unsupported characteristic" from "unsupported order type").
    NASDAQ_STYLE,

    /// CME-style mapping: emits `OrdRejReason=99` (Other) for
    /// unsupported `ExecInst` flags (CME treats unknown ExecInst as
    /// generic rather than a per-feature characteristic). Other
    /// causes fall through to the FIX-spec defaults.
    CME_STYLE;

    /// Applies this preset's overrides to the given table (which
    /// must already be initialised to the FIX-spec defaults). The
    /// table is mutated in place and returned for fluent use.
    ///
    /// @param table FIX-spec default table keyed by `RejectCause`
    /// @return the same map, with this preset's overrides applied
    EnumMap<RejectCause, Integer> applyTo(final EnumMap<RejectCause, Integer> table) {
        switch (this) {
            case FIX_SPEC -> { /* no overrides */ }
            case NYSE_STYLE -> {
                table.put(RejectCause.WRONG_TRADING_PHASE, 8);
                table.put(RejectCause.AUCTION_FREEZE, 8);
                table.put(RejectCause.INCOHERENT_TIF_ORDTYPE, 8);
                table.put(RejectCause.MISSING_REQUIRED_PRICE, 8);
                // T-0264: a limit refusal keeps FIX 4.4's 3 (Order exceeds limit); `8` here means
                // the trading phase.
                table.put(RejectCause.EXCEEDS_LIMIT, 3);
            }
            case NASDAQ_STYLE -> {
                table.put(RejectCause.WRONG_TRADING_PHASE, 8);
                table.put(RejectCause.AUCTION_FREEZE, 8);
                table.put(RejectCause.UNSUPPORTED_ORDER_TYPE, 8);
                // T-0264: as NYSE_STYLE, a limit refusal keeps 3 (Order exceeds limit).
                table.put(RejectCause.EXCEEDS_LIMIT, 3);
            }
            case CME_STYLE -> {
                table.put(RejectCause.UNSUPPORTED_EXEC_INST, 99);
            }
        }
        return table;
    }
}
