/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;

/// Reads a mass cancel's view, whichever protocol decoded it (Feature 040 §6.3). On FIX it is called
/// during the view's callback, the only time it is valid.
///
/// The view is read in the order of the checks, and no further than the first of them that refuses
/// the request, so that the failure of a later field cannot change the answer. Each value is read
/// once, and a text is copied before the next is read, because a plugin may reuse one for all.
///
/// Thread safety: as the translator, which resolves the instrument.
final class MassCancelReader {

    private static final Logger LOG = LoggerFactory.getLogger(MassCancelReader.class);

    private static final char ONE_SECURITY = '1';
    private static final char ALL_ORDERS = '7';

    private MassCancelReader() {
    }

    /// Reads a view. One that fails, with an `Error` too (as the plugins' proxy treats one), is given
    /// back as failed, with the ClOrdID and the type it had given.
    ///
    /// @param view the view
    /// @param knownClOrdId the ClOrdID that is known until the view gives its own, or empty
    /// @param translator resolves the instrument
    /// @return the request as the platform reads it
    static MassCancelRequestDescriptor read(final OeMassCancelView view, final String knownClOrdId,
            final ArtioFixTranslator translator) {
        String clOrdId = knownClOrdId;
        OeMassCancelRequestType type = OeMassCancelRequestType.MISSING;
        try {
            clOrdId = MassCancelRequestDescriptor.answerClOrdId(Objects.requireNonNull(view.clOrdId(), "clOrdId"));
            type = Objects.requireNonNull(view.massCancelRequestType(), "massCancelRequestType");
            OeRequestProblem problem = view.problem();
            if (problem != null || (type.value() != ONE_SECURITY && type.value() != ALL_ORDERS)) {
                // refused: its side is not read, and is never taken as both
                return MassCancelRequestDescriptor.unnamed(clOrdId, type, OeMassCancelSide.INVALID, problem);
            }
            OeMassCancelSide side = Objects.requireNonNull(view.side(), "side");
            return MassCancelFlow.supported(side) ? instrument(view, clOrdId, type, side, translator)
                    : MassCancelRequestDescriptor.unnamed(clOrdId, type, side, null); // refused for its side
        } catch (final Throwable e) {
            LOG.error("Failed to read OrderMassCancelRequest", e);
            return MassCancelRequestDescriptor.failed(clOrdId, type);
        }
    }

    private static MassCancelRequestDescriptor instrument(final OeMassCancelView view, final String clOrdId,
            final OeMassCancelRequestType type, final OeMassCancelSide side, final ArtioFixTranslator translator) {
        boolean hasSymbol = view.hasSymbol();
        String symbol = hasSymbol ? view.symbol().toString() : "";
        String securityId = view.securityId().toString();
        String securityIdSource = view.securityIdSource().toString();
        return hasSymbol || !securityId.isEmpty() || !securityIdSource.isEmpty()
                ? translator.massCancelNaming(clOrdId, type, side, hasSymbol ? symbol : null, securityId,
                        securityIdSource)
                : MassCancelRequestDescriptor.unnamed(clOrdId, type, side, null);
    }
}
