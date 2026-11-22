/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.engine.EngineConfiguration;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0270 — Artio's channel supplier, given port 0, reports the free port it bound; and again
/// after the acceptor is unbound and bound once more. It also fails here, rather than in a
/// running venue, if an Artio upgrade renames the field it reads.
class PortReportingChannelSupplierTest {

    @Test
    @DisplayName("an acceptor given port zero reports the port it bound at each bind")
    void anAcceptorGivenPortZeroReportsThePortItBoundAtEachBind() throws IOException {
        List<Integer> reported = new ArrayList<>();
        EngineConfiguration configuration = new EngineConfiguration().bindTo("127.0.0.1", 0).bindAtStartup(false);
        PortReportingChannelSupplier supplier = new PortReportingChannelSupplier(configuration, reported::add);
        try {
            assertThat(reported).as("not bound at start").isEmpty();

            supplier.bind();
            assertThat(reported).hasSize(1);
            int first = reported.get(0);
            assertThat(first).isPositive();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", first), 2_000);
                assertThat(socket.isConnected()).as("the reported port is the acceptor's").isTrue();
            }

            supplier.unbind();
            supplier.bind();
            assertThat(reported).hasSize(2);
            assertThat(reported.get(1)).isPositive();
        } finally {
            supplier.close();
        }
    }

    @Test
    @DisplayName("an acceptor bound at start reports its port from the constructor")
    void anAcceptorBoundAtStartReportsItsPortFromTheConstructor() {
        List<Integer> reported = new ArrayList<>();
        EngineConfiguration configuration = new EngineConfiguration().bindTo("127.0.0.1", 0);
        PortReportingChannelSupplier supplier = new PortReportingChannelSupplier(configuration, reported::add);
        try {
            assertThat(reported).hasSize(1);
            assertThat(reported.get(0)).isPositive();
        } finally {
            supplier.close();
        }
    }
}
