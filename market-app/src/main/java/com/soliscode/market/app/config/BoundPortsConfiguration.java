/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/// T-0270: the record of the ports this process bound ([BoundPorts]). Imported by the
/// configurations that bind ports and by the one that reports them, so that every context that
/// has either has it once.
@Configuration
public class BoundPortsConfiguration {

    /// Spring Boot's HTTP port when `server.port` is not given.
    static final int DEFAULT_HTTP_PORT = 8080;
    /// The management (actuator) server's own port, when it has one.
    static final String MANAGEMENT_PORT = "management.server.port";

    /// Creates the configuration.
    public BoundPortsConfiguration() {}

    /// The ports bound. T-0439: in a web application, the HTTP server's configured port (and the
    /// management server's, when it has its own) is recorded as planned from the start, since the
    /// server binds only once the context is refreshed.
    ///
    /// @param context the application context, a web server's or not
    /// @param environment the venue's configuration (`server.port`, default 8080)
    /// @return the record
    @Bean
    public BoundPorts boundPorts(final ApplicationContext context, final Environment environment) {
        BoundPorts ports = new BoundPorts();
        if (context instanceof WebServerApplicationContext) {
            ports.planned(BoundPorts.HTTP, environment.getProperty(BoundPorts.HTTP, Integer.class, DEFAULT_HTTP_PORT));
            // A management server on its own port listens too.
            Integer management = environment.getProperty(MANAGEMENT_PORT, Integer.class);
            if (management != null && management > 0) {
                ports.planned(MANAGEMENT_PORT, management);
            }
        }
        return ports;
    }

    /// Records the HTTP server's port (`server.port`; `0` binds a free one). A management server
    /// on its own port is not recorded.
    ///
    /// @param boundPorts the record
    /// @return the listener
    @Bean
    public ApplicationListener<WebServerInitializedEvent> httpPortListener(final BoundPorts boundPorts) {
        return event -> {
            if (event.getApplicationContext().getServerNamespace() == null) {
                boundPorts.bound(BoundPorts.HTTP, event.getWebServer().getPort());
            }
        };
    }
}
