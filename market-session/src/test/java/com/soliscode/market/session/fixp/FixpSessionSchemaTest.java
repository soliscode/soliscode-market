/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.fixp.sbe.session.generated.EstablishDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentAckEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishmentRejectEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedReceivingEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FinishedSendingDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiateDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationRejectEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiationResponseEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NotAppliedEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RestransmitRejectEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmissionEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmitRejectCode;
import com.soliscode.market.session.fixp.sbe.session.generated.RetransmitRequestDecoder;
import com.soliscode.market.session.fixp.sbe.session.generated.SequenceEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminateEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.TerminationCode;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 042 design §2, tech design decision 4: the session schema is the FIX Trading Community's
/// published FIXP 1.1 file, unchanged, and the codec generated from it has the standard's schema id,
/// template ids and codes.
@Tag("unit")
class FixpSessionSchemaTest {

    /// The SHA-256 of `v1-1/resources/SBEschemaForFIXP.xml` in FIXTradingCommunity/fixp-specification
    /// at commit d0b241b4 (`fixp-session.NOTICE.md`).
    private static final String PUBLISHED_SHA_256 = "e14417224cbd625ca21fab118ef8ac1776a0ad7c70799950e1d3e807f4dcdac1";

    @Test
    @DisplayName("the schema file is byte-identical to the published FIXP 1.1 schema")
    void byteIdentical() throws IOException, NoSuchAlgorithmException {
        try (InputStream in = getClass().getResourceAsStream("/sbe/fixp-session.xml")) {
            assertThat(in).isNotNull();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
            assertThat(HexFormat.of().formatHex(digest)).isEqualTo(PUBLISHED_SHA_256);
        }
    }

    @Test
    @DisplayName("the codec has the standard's schema id, version and template ids")
    void schemaAndTemplateIds() {
        assertThat(NegotiateDecoder.SCHEMA_ID).isEqualTo(2748);
        assertThat(NegotiateDecoder.SCHEMA_VERSION).isZero();
        assertThat(NegotiateDecoder.TEMPLATE_ID).isEqualTo(1);
        assertThat(NegotiationResponseEncoder.TEMPLATE_ID).isEqualTo(2);
        assertThat(NegotiationRejectEncoder.TEMPLATE_ID).isEqualTo(3);
        assertThat(EstablishDecoder.TEMPLATE_ID).isEqualTo(5);
        assertThat(EstablishmentAckEncoder.TEMPLATE_ID).isEqualTo(6);
        assertThat(EstablishmentRejectEncoder.TEMPLATE_ID).isEqualTo(7);
        assertThat(SequenceEncoder.TEMPLATE_ID).isEqualTo(8);
        assertThat(RetransmitRequestDecoder.TEMPLATE_ID).isEqualTo(11);
        assertThat(RetransmissionEncoder.TEMPLATE_ID).isEqualTo(12);
        assertThat(RestransmitRejectEncoder.TEMPLATE_ID).isEqualTo(13);
        assertThat(TerminateEncoder.TEMPLATE_ID).isEqualTo(14);
        assertThat(FinishedSendingDecoder.TEMPLATE_ID).isEqualTo(15);
        assertThat(FinishedReceivingEncoder.TEMPLATE_ID).isEqualTo(16);
        assertThat(NotAppliedEncoder.TEMPLATE_ID).isEqualTo(18);
    }

    @Test
    @DisplayName("the codes are the standard's: flows, negotiation, establishment, retransmission, termination")
    void codes() {
        assertThat(FlowType.Recoverable.value()).isZero();
        assertThat(FlowType.Idempotent.value()).isEqualTo((short) 1);
        assertThat(NegotiationRejectCode.Credentials.value()).isZero();
        assertThat(NegotiationRejectCode.FlowTypeNotSupported.value()).isEqualTo((short) 1);
        assertThat(NegotiationRejectCode.DuplicateId.value()).isEqualTo((short) 2);
        assertThat(NegotiationRejectCode.Unspecified.value()).isEqualTo((short) 3);
        assertThat(EstablishmentRejectCode.Unnegotiated.value()).isZero();
        assertThat(EstablishmentRejectCode.AlreadyEstablished.value()).isEqualTo((short) 1);
        assertThat(EstablishmentRejectCode.SessionBlocked.value()).isEqualTo((short) 2);
        assertThat(EstablishmentRejectCode.KeepaliveInterval.value()).isEqualTo((short) 3);
        assertThat(EstablishmentRejectCode.Credentials.value()).isEqualTo((short) 4);
        assertThat(EstablishmentRejectCode.Unspecified.value()).isEqualTo((short) 5);
        assertThat(RetransmitRejectCode.OutOfRange.value()).isZero();
        assertThat(RetransmitRejectCode.RequestLimitExceeded.value()).isEqualTo((short) 2);
        assertThat(TerminationCode.Finished.value()).isZero();
        assertThat(TerminationCode.UnspecifiedError.value()).isEqualTo((short) 1);
        assertThat(TerminationCode.ReRequestOutOfBounds.value()).isEqualTo((short) 2);
        assertThat(TerminationCode.ReRequestInProgress.value()).isEqualTo((short) 3);
    }
}
