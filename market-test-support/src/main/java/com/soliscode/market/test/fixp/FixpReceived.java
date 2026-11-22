/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fixp;

import java.util.Map;

import org.jspecify.annotations.Nullable;

/// A message the venue sent to a [FixpTestClient], decoded with the client's own codecs (Feature 042
/// TST-1).
///
/// @param kind what it is
/// @param seqNo its number in the venue's Recoverable flow as the client counts it, implicitly
///        (from the EstablishmentAck, a Sequence or a Retransmission, one per application message);
///        `0` for a session message that takes no number
/// @param possRetrans whether the client counted it inside a retransmission (the venue's own
///        `possRetrans` flag agrees whenever [FixpTestClient#errors] is empty)
/// @param fields its fields by their schema names, each as text: a character as itself, a price as
///        a decimal, a number in decimal; a field the message leaves null or empty is absent
/// @param receivedNanos when the client read its frame, before decoding it, [System#nanoTime()]
public record FixpReceived(Kind kind, long seqNo, boolean possRetrans, Map<String, String> fields,
        long receivedNanos) {

    /// The messages the client tells apart.
    public enum Kind {
        /// NegotiationResponse (session schema, template 2).
        NEGOTIATION_RESPONSE,
        /// NegotiationReject (3).
        NEGOTIATION_REJECT,
        /// EstablishmentAck (6).
        ESTABLISHMENT_ACK,
        /// EstablishmentReject (7).
        ESTABLISHMENT_REJECT,
        /// Sequence (8).
        SEQUENCE,
        /// Retransmission (12).
        RETRANSMISSION,
        /// RetransmitReject (13).
        RETRANSMIT_REJECT,
        /// Terminate (14).
        TERMINATE,
        /// FinishedSending (15).
        FINISHED_SENDING,
        /// FinishedReceiving (16).
        FINISHED_RECEIVING,
        /// NotApplied (18), an application message of the session schema.
        NOT_APPLIED,
        /// ExecutionReport (application schema, template 10).
        EXECUTION_REPORT,
        /// OrderCancelReject (11).
        ORDER_CANCEL_REJECT,
        /// OrderMassCancelReport (12).
        ORDER_MASS_CANCEL_REPORT,
        /// BusinessMessageReject (13).
        BUSINESS_MESSAGE_REJECT,
        /// Anything else: its schema id and template id are its fields `schemaId` and `templateId`.
        OTHER;

        /// Whether a message of this kind takes a number in the venue's Recoverable flow.
        ///
        /// @return `true` for the application messages, NotApplied among them
        public boolean isApplication() {
            return this == NOT_APPLIED || this == EXECUTION_REPORT || this == ORDER_CANCEL_REJECT
                    || this == ORDER_MASS_CANCEL_REPORT || this == BUSINESS_MESSAGE_REJECT;
        }
    }

    /// Copies the fields.
    ///
    /// @param kind what it is
    /// @param seqNo its number, or `0`
    /// @param possRetrans whether it was retransmitted
    /// @param fields its fields
    /// @param receivedNanos when it was read
    public FixpReceived {
        fields = Map.copyOf(fields);
    }

    /// A field.
    ///
    /// @param name its schema name
    /// @return its text, or `null` when absent
    public @Nullable String get(final String name) {
        return fields.get(name);
    }

    /// A field that must be present.
    ///
    /// @param name its schema name
    /// @return its text
    /// @throws IllegalStateException when it is absent
    public String require(final String name) {
        String value = fields.get(name);
        if (value == null) {
            throw new IllegalStateException(kind + " has no " + name + ": " + fields);
        }
        return value;
    }

    /// A character field that must be present.
    ///
    /// @param name its schema name
    /// @return its character
    public char getChar(final String name) {
        return require(name).charAt(0);
    }

    /// A number field that must be present.
    ///
    /// @param name its schema name
    /// @return its value
    public long getLong(final String name) {
        return Long.parseLong(require(name));
    }

    /// Whether this is an application message of the venue's schema about the given ClOrdID.
    ///
    /// @param clOrdId the ClOrdID
    /// @return `true` if its `clOrdId` is `clOrdId`
    public boolean isFor(final String clOrdId) {
        return clOrdId.equals(fields.get("clOrdId"));
    }
}
