package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.audit.AuditEventConsumer;
import com.soliscode.market.audit.AuditEventLogWatermark;
import com.soliscode.market.audit.AuditMetrics;
import com.soliscode.market.audit.FileAuditEventLogWatermark;
import com.soliscode.market.audit.FileTradeRecordWriter;
import com.soliscode.market.audit.JdbcTradeRecordWriter;
import com.soliscode.market.audit.TradeRecordFormatter;

/// Wires the audit event consumer and trade record writer.
///
/// Topology A / persistence disabled: `FileTradeRecordWriter` (append-only log).
/// Topology B/C / persistence enabled: `JdbcTradeRecordWriter` (idempotent JDBC).
///
/// [com.soliscode.market.audit.TradeRecordWriterImpl] is package-private inside
/// `market-audit`; we reference the concrete public subclasses here so the compiler
/// can resolve the relationship without naming the interface.
@Configuration
@Profile("audit")
public class AuditConfiguration {

    /// Creates audit configuration.
    public AuditConfiguration() {}

    /// Topology A / persistence disabled: file-based trade record writer.
    ///
    /// @param eod end-of-day properties (audit output dir)
    /// @return file-based trade record writer
    @Bean
    @ConditionalOnProperty(
            name = "market.persistence.enabled",
            havingValue = "false",
            matchIfMissing = true)
    public FileTradeRecordWriter fileTradeRecordWriter(final EodProperties eod) {
        Path outputDir = resolveAuditDir(eod);
        return new FileTradeRecordWriter(outputDir, TradeRecordFormatter.Format.CSV, new AuditMetrics());
    }

    /// Topology B/C / persistence enabled: JDBC-backed trade record writer.
    ///
    /// @param dsProvider application data source provider
    /// @return JDBC trade record writer
    @Bean
    @ConditionalOnProperty(name = "market.persistence.enabled",
            havingValue = "true")
    public JdbcTradeRecordWriter jdbcTradeRecordWriter(
            final ObjectProvider<DataSource> dsProvider) {
        // A DataSource may be absent (e.g. Topology C system profiles); the
        // writer's transactional path uses the caller's connection.
        return new JdbcTradeRecordWriter(dsProvider.getIfAvailable());
    }

    /// Topology A audit event consumer using file-based writer.
    ///
    /// @param tradeRecordWriter file trade record writer
    /// @param persistence persistence properties
    /// @param eod end-of-day properties
    /// @return audit event consumer
    @Bean
    @ConditionalOnProperty(
            name = "market.persistence.enabled",
            havingValue = "false",
            matchIfMissing = true)
    public AuditEventConsumer auditEventConsumerTopologyA(
            final FileTradeRecordWriter tradeRecordWriter,
            final PersistenceProperties persistence, final EodProperties eod) {
        return buildConsumer(tradeRecordWriter, persistence, eod);
    }

    /// Topology B/C audit event consumer using JDBC writer.
    ///
    /// @param tradeRecordWriter JDBC trade record writer
    /// @param persistence persistence properties
    /// @param eod end-of-day properties
    /// @return audit event consumer
    @Bean
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public AuditEventConsumer auditEventConsumerTopologyBC(
            final JdbcTradeRecordWriter tradeRecordWriter,
            final PersistenceProperties persistence, final EodProperties eod) {
        return buildConsumer(tradeRecordWriter, persistence, eod);
    }

    private AuditEventConsumer buildConsumer(final FileTradeRecordWriter writer,
            final PersistenceProperties persistence, final EodProperties eod) {
        Supplier<MatchingEvent> eventSource = () -> null;
        AuditEventLogWatermark watermark = buildWatermark(persistence, eod);
        AuditMetrics metrics = new AuditMetrics();
        int batchSize = 64;
        return new AuditEventConsumer(eventSource, writer, watermark, metrics, batchSize);
    }

    private AuditEventConsumer buildConsumer(final JdbcTradeRecordWriter writer,
            final PersistenceProperties persistence, final EodProperties eod) {
        Supplier<MatchingEvent> eventSource = () -> null;
        AuditEventLogWatermark watermark = buildWatermark(persistence, eod);
        AuditMetrics metrics = new AuditMetrics();
        int batchSize = 64;
        return new AuditEventConsumer(eventSource, writer, watermark, metrics, batchSize);
    }

    private AuditEventLogWatermark buildWatermark(
            final PersistenceProperties persistence, final EodProperties eod) {
        if (persistence.enabled() && persistence.eventLogPath() != null) {
            return new FileAuditEventLogWatermark(
                    Path.of(persistence.eventLogPath()), 0);
        }
        // Persistence disabled — use a file-backed watermark in the output dir,
        // or a no-op if no output dir configured.
        if (eod.outputDir() != null) {
            return new FileAuditEventLogWatermark(
                    Path.of(eod.outputDir(), "audit-watermark"), 0);
        }
        return new FileAuditEventLogWatermark(
                Path.of(System.getProperty("java.io.tmpdir"), "market-audit-watermark"), 0);
    }

    private Path resolveAuditDir(final EodProperties eod) {
        if (eod.outputDir() != null) {
            return Path.of(eod.outputDir(), "audit");
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "market-audit");
    }
}
