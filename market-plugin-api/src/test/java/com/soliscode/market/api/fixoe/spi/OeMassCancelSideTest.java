/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.fixoe.spi.OeMassCancelSide.State;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem.Kind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/// T-0487 (Feature 040 §6.3): a mass cancel's side that cannot be read is never an absent one, and a
/// malformed field has no name, tag or value.
@Tag("unit")
class OeMassCancelSideTest {

    @ParameterizedTest
    @EnumSource(OeSide.class)
    @DisplayName("a field in the message is a side or invalid, never absent")
    void aFieldInTheMessageIsNeverAbsent(final OeSide side) {
        OeMassCancelSide parsed = OeMassCancelSide.of(side);
        assertThat(parsed.state()).isEqualTo(side == OeSide.UNKNOWN ? State.INVALID : State.VALID);
        assertThat(parsed.side()).isEqualTo(side);
    }

    @Test
    @DisplayName("a valid side must be known, and an absent or invalid one has none")
    void theStateAndTheSideAgree() {
        assertThatIllegalArgumentException().isThrownBy(() -> new OeMassCancelSide(State.VALID, OeSide.UNKNOWN));
        assertThatIllegalArgumentException().isThrownBy(() -> new OeMassCancelSide(State.ABSENT, OeSide.BUY));
        assertThatIllegalArgumentException().isThrownBy(() -> new OeMassCancelSide(State.INVALID, OeSide.SELL));
        assertThat(OeMassCancelSide.ABSENT.state()).isEqualTo(State.ABSENT);
        assertThat(OeMassCancelSide.INVALID.state()).isEqualTo(State.INVALID);
    }

    @Test
    @DisplayName("a malformed field has no name, tag or value")
    void aMalformedFieldHasNoNameTagOrValue() {
        assertThat(OeRequestProblem.malformedField())
                .isEqualTo(new OeRequestProblem(Kind.MALFORMED_FIELD, "", 0, null));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OeRequestProblem(Kind.MALFORMED_FIELD, "", 530, null));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OeRequestProblem(Kind.MALFORMED_FIELD, "Side", 0, null));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new OeRequestProblem(Kind.MALFORMED_FIELD, "", 0, "x"));
    }
}
