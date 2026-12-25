package com.labs64.netlicensing.gateway.sync;

import javax.sql.DataSource;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.labs64.netlicensing.gateway.Databases;

@Testcontainers(disabledWithoutDocker = true)
class GrantSyncPostgresTest extends GrantSyncTest {

    @Override
    DataSource database() {
        final DataSource database = Databases.postgres();
        // waits for a lock without end by default
        final JdbcClient jdbc = JdbcClient.create(database);
        final String name = jdbc.sql("SELECT current_database()").query(String.class).single();
        jdbc.sql("ALTER DATABASE " + name + " SET lock_timeout = '1s'").update();
        return database;
    }
}
