package com.labs64.netlicensing.gateway;

import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.labs64.netlicensing.gateway.config.StorageConfig;

/** Migrated, empty databases of both kinds. */
public final class Databases {

    private static PostgreSQLContainer postgres;

    private Databases() {
    }

    public static DataSource h2() {
        return migrated(DataSourceBuilder.create()
                .url("jdbc:h2:mem:" + name() + StorageConfig.H2_OPTIONS + ";DB_CLOSE_DELAY=-1").build());
    }

    public static DataSource postgres() {
        final PostgreSQLContainer server = postgresServer();
        final String name = name();
        JdbcClient.create(dataSource(server, server.getJdbcUrl())).sql("CREATE DATABASE " + name).update();
        return migrated(dataSource(server,
                server.getJdbcUrl().replace("/" + server.getDatabaseName(), "/" + name)));
    }

    /** As PostgreSQL waits for a lock without end by default. */
    public static DataSource postgresWithLockTimeout() {
        final DataSource database = postgres();
        final JdbcClient jdbc = JdbcClient.create(database);
        final String name = jdbc.sql("SELECT current_database()").query(String.class).single();
        jdbc.sql("ALTER DATABASE " + name + " SET lock_timeout = '1s'").update();
        return database;
    }

    /** One server for the whole test run; Testcontainers removes it when the JVM ends. */
    public static synchronized PostgreSQLContainer postgresServer() {
        if (postgres == null) {
            postgres = new PostgreSQLContainer("postgres:18-alpine");
            postgres.start();
        }
        return postgres;
    }

    private static DataSource dataSource(final PostgreSQLContainer server, final String url) {
        // no pool: a test run creates many databases, and idle pools would use up the server's connections
        return DataSourceBuilder.create().type(SimpleDriverDataSource.class)
                .url(url).username(server.getUsername()).password(server.getPassword()).build();
    }

    private static DataSource migrated(final DataSource dataSource) {
        Flyway.configure().dataSource(dataSource).load().migrate();
        return dataSource;
    }

    private static String name() {
        return "t" + UUID.randomUUID().toString().replace("-", "");
    }
}
