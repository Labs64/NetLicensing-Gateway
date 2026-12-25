package com.labs64.netlicensing.gateway.out;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Testcontainers;

import com.labs64.netlicensing.gateway.Databases;

@Testcontainers(disabledWithoutDocker = true)
class OutboxPostgresTest extends OutboxTest {

    @Override
    DataSource database() {
        return Databases.postgres();
    }
}
