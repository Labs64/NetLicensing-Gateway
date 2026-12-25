package com.labs64.netlicensing.gateway.ops;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Testcontainers;

import com.labs64.netlicensing.gateway.Databases;

@Testcontainers(disabledWithoutDocker = true)
class CommandsPostgresTest extends CommandsTest {

    @Override
    DataSource database() {
        return Databases.postgres();
    }
}
