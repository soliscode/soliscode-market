/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;

import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.dictionary.LongDictionary;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.util.AsciiBuffer;

/// Reads an RFQ message whose `NoRelatedSym (146)` entries are kept apart: `QuoteRequest (35=R)` and
/// `QuoteRequestReject (35=AG)`.
/// - **FIX 4.4:** with the message's groups in the FIX 4.4 dictionary, as before.
/// - **FIXT.1.1** (T-0182, Feature 040 §6.2): by tag. With those groups, a field only FIX 5.0 SP2 has
///   would end its entry, and the fields after it would be lost or go to another line. An entry
///   begins with each repeat of the first field after 146. It is safe not to know where the last one
///   ends: in SP2, the fields the venue reads from an entry are nowhere else in these messages. A list
///   that has another number of entries than its 146 says is refused, as it is in FIX 4.4.
///
/// Thread safety: not thread-safe; owned by its translator.
final class RelatedSymbolsParser {

    private static final int TAG_NO_RELATED_SYM = 146;

    private final OtfParser byGroups;
    private final Walk walk;
    private final OtfParser byTag;

    /// Creates the parser.
    ///
    /// @param acceptor takes the message's fields, and its entries' starts
    /// @param messageName the message's name in the FIX 4.4 dictionary
    RelatedSymbolsParser(final OtfMessageAcceptor acceptor, final String messageName) {
        this.byGroups = new OtfParser(acceptor, FixGroupFields.of(messageName));
        this.walk = new Walk(acceptor);
        this.byTag = new OtfParser(walk, new LongDictionary());
    }

    /// Reads a message.
    ///
    /// @param fixt whether it came on a FIXT.1.1 session
    /// @param buffer the message
    /// @param offset its offset
    /// @param length its length
    void onMessage(final boolean fixt, final DirectBuffer buffer, final int offset, final int length) {
        if (fixt) {
            walk.reset();
            byTag.onMessage(buffer, offset, length);
        } else {
            byGroups.onMessage(buffer, offset, length);
        }
    }

    /// Gives its acceptor each field, and each entry's start.
    private static final class Walk implements OtfMessageAcceptor {
        private final OtfMessageAcceptor acceptor;
        private boolean inGroup;
        private int declared;
        private int entries;
        private int firstTag;

        Walk(final OtfMessageAcceptor acceptorArg) {
            this.acceptor = acceptorArg;
        }

        void reset() {
            inGroup = false;
            declared = 0;
            entries = 0;
            firstTag = 0;
        }

        @Override
        public MessageControl onField(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
            if (tag == TAG_NO_RELATED_SYM && !inGroup) {
                inGroup = true;
                declared = buffer.getInt(offset, offset + length);
                return acceptor.onGroupHeader(tag, declared);
            }
            if (inGroup && firstTag == 0) {
                firstTag = tag;
            }
            if (inGroup && tag == firstTag) {
                acceptor.onGroupBegin(TAG_NO_RELATED_SYM, declared, entries++);
            }
            return acceptor.onField(tag, buffer, offset, length);
        }

        @Override
        public MessageControl onNext() {
            return acceptor.onNext();
        }

        @Override
        public MessageControl onComplete() {
            return acceptor.onComplete();
        }

        @Override
        public MessageControl onGroupHeader(final int tag, final int numInGroup) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
            return MessageControl.CONTINUE;
        }

        @Override
        public boolean onError(final ValidationError error, final long messageType, final int tagNumber,
                final AsciiFieldFlyweight value) {
            return acceptor.onError(error, messageType, tagNumber, value);
        }
    }
}
