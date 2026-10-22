package com.soliscode.market.app.config;

import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// T-0270: the record of the ports this process bound ([BoundPorts]). Imported by the
/// configurations that bind ports and by the one that reports them, so that every context that
/// has either has it once.
@Configuration
public class BoundPortsConfiguration {

    /// Creates the configuration.
    public BoundPortsConfiguration() {}

    /// The ports bound.
    ///
    /// @return the record
    @Bean
    public BoundPorts boundPorts() {
        return new BoundPorts();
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
