/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Arrays;

import org.jspecify.annotations.Nullable;

/// T-0355 (RQ-21): a list's invitations under `market.rfq.list.invitation: WHOLE_LIST`, one group a dealer;
/// its scratch reused for every list.
///
/// Thread safety: the RFQ consumer thread only.
final class RfqListInvitations {

    private int[] listDealers = new int[64];

    /// T-0355: under `invitation: WHOLE_LIST`, each dealer's invitations to the lines that opened, one group
    /// a dealer, the dealers in the order first met, each group in line order.
    ///
    /// @param listProcessors the lines' processors, `null` for a line that did not open
    /// @param lines how many lines
    /// @param eventPublisher outbound event publisher
    void inviteByDealer(final @Nullable RfqProcessor[] listProcessors, final int lines,
                        final RfqEventPublisher eventPublisher) {
        int dealers = 0;
        for (int i = 0; i < lines; i++) {
            RfqProcessor processor = listProcessors[i];
            if (processor == null) {
                continue;
            }
            for (int d = 0; d < processor.invitedCount(); d++) {
                int dealer = processor.invitedDealer(d);
                if (indexOf(listDealers, dealers, dealer) < 0) {
                    if (dealers == listDealers.length) {
                        listDealers = Arrays.copyOf(listDealers, dealers * 2);
                    }
                    listDealers[dealers++] = dealer;
                }
            }
        }
        for (int k = 0; k < dealers; k++) {
            int dealer = listDealers[k];
            int size = 0;
            for (int i = 0; i < lines; i++) {
                if (indexOfInvited(listProcessors[i], dealer) >= 0) {
                    size++;
                }
            }
            int index = 0;
            for (int i = 0; i < lines; i++) {
                RfqProcessor processor = listProcessors[i];
                int slot = indexOfInvited(processor, dealer);
                if (processor != null && slot >= 0) {
                    processor.publishInvitation(slot, index++, size, eventPublisher);
                }
            }
        }
    }

    private static int indexOf(final int[] values, final int count, final int value) {
        for (int k = 0; k < count; k++) {
            if (values[k] == value) {
                return k;
            }
        }
        return -1;
    }

    private static int indexOfInvited(final @Nullable RfqProcessor processor, final int dealer) {
        if (processor == null) {
            return -1;
        }
        for (int d = 0; d < processor.invitedCount(); d++) {
            if (processor.invitedDealer(d) == dealer) {
                return d;
            }
        }
        return -1;
    }
}
