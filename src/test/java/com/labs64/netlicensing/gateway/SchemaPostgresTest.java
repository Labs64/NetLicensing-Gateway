package com.labs64.netlicensing.gateway;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
class SchemaPostgresTest extends SchemaTest {

    @Override
    DataSource database() {
        return Databases.postgres();
    }
}
