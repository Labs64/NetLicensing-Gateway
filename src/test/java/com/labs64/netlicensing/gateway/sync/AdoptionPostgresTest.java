package com.labs64.netlicensing.gateway.sync;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Testcontainers;

import com.labs64.netlicensing.gateway.Databases;

@Testcontainers(disabledWithoutDocker = true)
class AdoptionPostgresTest extends AdoptionTest {

    @Override
    DataSource database() {
        return Databases.postgres();
    }
}
