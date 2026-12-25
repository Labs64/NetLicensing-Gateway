package com.labs64.netlicensing.gateway.worker;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Testcontainers;

import com.labs64.netlicensing.gateway.Databases;

@Testcontainers(disabledWithoutDocker = true)
class HousekeepingPostgresTest extends HousekeepingTest {

    @Override
    DataSource database() {
        return Databases.postgres();
    }
}
