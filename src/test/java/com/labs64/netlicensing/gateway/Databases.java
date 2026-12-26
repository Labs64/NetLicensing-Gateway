package com.labs64.netlicensing.gateway;

import java.util.UUID;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.labs64.netlicensing.gateway.config.StorageConfig;
import com.zaxxer.hikari.HikariDataSource;

/** Migrated, empty databases of both kinds. */
public final class Databases {

    private static PostgreSQLContainer postgres;
    private static HikariDataSource latest;

    private Databases() {
    }

    public static DataSource h2() {
        return migrated(DataSourceBuilder.create()
                .url("jdbc:h2:mem:" + name() + StorageConfig.H2_OPTIONS + ";DB_CLOSE_DELAY=-1").build());
    }

    /** With the settings of production. Closes the one before, whose idle connections would use up the server's. */
    public static synchronized DataSource postgres() {
        final PostgreSQLContainer server = postgresServer();
        final String name = name();
        JdbcClient.create(new DriverManagerDataSource(server.getJdbcUrl(), server.getUsername(),
                server.getPassword())).sql("CREATE DATABASE " + name).update();
        if (latest != null) {
            latest.close();
        }
        latest = StorageConfig.postgres(server.getJdbcUrl().replace("/" + server.getDatabaseName(), "/" + name),
                server.getUsername(), server.getPassword());
        return migrated(latest);
    }

    /** One server for the whole test run; Testcontainers removes it when the JVM ends. */
    public static synchronized PostgreSQLContainer postgresServer() {
        if (postgres == null) {
            postgres = new PostgreSQLContainer("postgres:18-alpine");
            postgres.start();
        }
        return postgres;
    }

    private static DataSource migrated(final DataSource dataSource) {
        Flyway.configure().dataSource(dataSource).load().migrate();
        return dataSource;
    }

    private static String name() {
        return "t" + UUID.randomUUID().toString().replace("-", "");
    }
}
