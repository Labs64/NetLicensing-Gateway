package com.labs64.netlicensing.gateway.support;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;
import org.springframework.transaction.support.TransactionTemplate;

/** The same access to the database for every module that has tables. */
public final class Jdbc {

    private Jdbc() {
    }

    public static JdbcClient client(final DataSource dataSource) {
        final JdbcTemplate template = new JdbcTemplate(dataSource);
        // the default one does not recognise a lock timeout of either database
        template.setExceptionTranslator(new SQLErrorCodeSQLExceptionTranslator(dataSource));
        return JdbcClient.create(template);
    }

    /** Joins a transaction that is open on the same data source. */
    public static TransactionTemplate transaction(final DataSource dataSource) {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * The drivers take no Instant. Cut to what both databases store: they would round it, and a time could then be later
     * than the one it was taken from.
     */
    public static OffsetDateTime utc(final Instant instant) {
        return instant.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }
}
