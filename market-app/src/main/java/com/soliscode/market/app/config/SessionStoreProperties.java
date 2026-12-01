/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.RejectCause;
import com.soliscode.market.session.ExecInstCancelReplacePolicy;
import com.soliscode.market.session.MassCancelTotalAffectedSemantics;
import com.soliscode.market.session.MassCancelUnknownInstrument;
import com.soliscode.market.session.RejectCodePreset;

/// `market.session.*` session-store settings (T-0145 — formerly the
/// `MarketProperties.SessionStore` nested record).
///
/// @param storeType store implementation type
/// @param storePath file store directory path
/// @param logPath FIX message log directory path
/// @param referencePrice reference price store settings
/// @param execInst ExecInst (tag 18) policy block (T-0043)
/// @param massCancel OrderMassCancelRequest response policy block (T-0041)
/// @param rejectCodes per-venue OrdRejReason mapping (T-0054 / ADR 021)
@ConfigurationProperties(prefix = "market.session")
public record SessionStoreProperties(
        StoreType storeType,
        @Nullable String storePath,
        @Nullable String logPath,
        @Nullable ReferencePrice referencePrice,
        @Nullable ExecInst execInst,
        @Nullable MassCancel massCancel,
        @Nullable RejectCodes rejectCodes
) {
    /// Canonical constructor — Spring Boot's `@ConstructorBinding`
    /// is required because this record exposes convenience
    /// constructors below; without it the binder silently produces
    /// `null` under mixed CLI+YAML sources.
    @ConstructorBinding
    public SessionStoreProperties { }

    /// Convenience constructor without the T-0043 `execInst` and
    /// T-0041 `massCancel` blocks — preserves call sites that
    /// predate those fields. Defaults both to `null`, which
    /// `FIXTranslator` and `SessionHandler` interpret as
    /// `REJECT_ON_CHANGE` and `DISPATCHED` respectively.
    ///
    /// @param storeTypeArg      session store implementation type
    /// @param storePathArg      store file path (FILE type)
    /// @param logPathArg        session log path
    /// @param referencePriceArg reference-price store config
    public SessionStoreProperties(
            final StoreType storeTypeArg,
            final @Nullable String storePathArg,
            final @Nullable String logPathArg,
            final @Nullable ReferencePrice referencePriceArg) {
        this(storeTypeArg, storePathArg, logPathArg, referencePriceArg, null, null, null);
    }

    /// Convenience constructor without the T-0041 `massCancel`
    /// block — preserves call sites that predate the field but
    /// already supplied the T-0043 `execInst` block.
    ///
    /// @param storeTypeArg      session store implementation type
    /// @param storePathArg      store file path (FILE type)
    /// @param logPathArg        session log path
    /// @param referencePriceArg reference-price store config
    /// @param execInstArg       ExecInst policy block
    public SessionStoreProperties(
            final StoreType storeTypeArg,
            final @Nullable String storePathArg,
            final @Nullable String logPathArg,
            final @Nullable ReferencePrice referencePriceArg,
            final @Nullable ExecInst execInstArg) {
        this(storeTypeArg, storePathArg, logPathArg, referencePriceArg, execInstArg, null, null);
    }

    /// Convenience constructor without the T-0054 `rejectCodes`
    /// block. Preserves call sites that predate the field. When
    /// null, the platform defaults to the FIX-spec preset.
    ///
    /// @param storeTypeArg      session store implementation type
    /// @param storePathArg      store file path (FILE type)
    /// @param logPathArg        session log path
    /// @param referencePriceArg reference-price store config
    /// @param execInstArg       ExecInst policy block
    /// @param massCancelArg     mass-cancel response policy block
    public SessionStoreProperties(
            final StoreType storeTypeArg,
            final @Nullable String storePathArg,
            final @Nullable String logPathArg,
            final @Nullable ReferencePrice referencePriceArg,
            final @Nullable ExecInst execInstArg,
            final @Nullable MassCancel massCancelArg) {
        this(storeTypeArg, storePathArg, logPathArg, referencePriceArg, execInstArg, massCancelArg, null);
    }

    /// Session store implementation type.
    public enum StoreType {
        /// File-based store.
        FILE,
        /// In-memory store.
        MEMORY
    }

    /// `ExecInst` (FIX tag 18) policy block under
    /// `market.session.exec-inst`. T-0043 introduces
    /// `cancel-replace-policy`; further keys may follow as more
    /// ExecInst-related behaviour becomes configurable.
    ///
    /// @param cancelReplacePolicy policy for ExecInst on 35=G
    public record ExecInst(
            @Nullable
            ExecInstCancelReplacePolicy cancelReplacePolicy
    ) {
        /// Canonical constructor — selected by `@ConstructorBinding`.
        @ConstructorBinding
        public ExecInst { }
    }

    /// `OrderMassCancelRequest (35=q)` response policy block under
    /// `market.session.mass-cancel`. T-0041 introduces
    /// `total-affected-semantics` (controls the semantics of tag
    /// 533 on the 35=r summary) and `confirmation-timeout-seconds`
    /// (only consulted when semantics = `CONFIRMED`).
    ///
    /// @param totalAffectedSemantics  one of `DISPATCHED` (default,
    ///                                matches T-0029 behaviour),
    ///                                `REQUESTED`, or `CONFIRMED`
    /// @param confirmationTimeoutSeconds  upper bound on how long
    ///                                the deferred 35=r summary
    ///                                will wait for per-order ER=4
    ///                                confirmations under
    ///                                `CONFIRMED` semantics; on
    ///                                expiry, the partial count is
    ///                                emitted with `Text(58)`
    ///                                noting incompleteness.
    ///                                Defaults to 5 when null.
    /// @param unknownInstrument  the answer to a mass cancel that names no
    ///                           instrument the venue knows, on every
    ///                           protocol: `REJECT` (default), a report
    ///                           with 531=0 and 532=1, or `ACCEPT`, one
    ///                           with 533=0. Nothing is cancelled with
    ///                           either (T-0487)
    public record MassCancel(
            @Nullable MassCancelTotalAffectedSemantics totalAffectedSemantics,
            @Nullable Integer confirmationTimeoutSeconds,
            @Nullable MassCancelUnknownInstrument unknownInstrument
    ) {
        /// Canonical constructor — selected by `@ConstructorBinding`.
        @ConstructorBinding
        public MassCancel { }

        /// Convenience constructor without the confirmation
        /// timeout — the caller relies on the default (5s).
        ///
        /// @param totalAffectedSemanticsArg tag-533 total-affected semantics
        public MassCancel(final @Nullable MassCancelTotalAffectedSemantics totalAffectedSemanticsArg) {
            this(totalAffectedSemanticsArg, null, null);
        }
    }

    /// Reference price store configuration.
    ///
    /// @param storeType store implementation type; NONE when left out, whether or not `file-path`
    ///                  is given (T-0280)
    /// @param filePath file path for FILE store type
    public record ReferencePrice(
            ReferencePriceStoreType storeType,
            @Nullable String filePath
    ) {
        /// Applies the default.
        public ReferencePrice {
            storeType = storeType != null ? storeType : ReferencePriceStoreType.NONE;
        }

        /// Reference price store implementation type.
        public enum ReferencePriceStoreType {
            /// No reference price store.
            NONE,
            /// File-based store.
            FILE,
            /// JDBC-backed store.
            JDBC
        }
    }

    /// Per-venue `OrdRejReason` mapping under
    /// `market.session.reject-codes` (T-0054 / ADR 021). The
    /// `preset` selects a named bundle (`fix-spec` default,
    /// `nyse-style`, `nasdaq-style`, `cme-style`); `overrides`
    /// applies per-cause integer overrides on top of the preset.
    ///
    /// @param preset    named preset bundle; defaults to
    ///                  `fix-spec` when null
    /// @param overrides per-cause overrides keyed by `RejectCause`
    ///                  enum name; null permitted (= no overrides)
    public record RejectCodes(
            @Nullable RejectCodePreset preset,
            @Nullable Map<RejectCause, Integer> overrides
    ) {
        /// Canonical constructor — selected by `@ConstructorBinding`.
        @ConstructorBinding
        public RejectCodes { }
    }
}
