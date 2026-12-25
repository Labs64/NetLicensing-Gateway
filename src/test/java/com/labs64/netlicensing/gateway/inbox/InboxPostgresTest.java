package com.labs64.netlicensing.gateway.inbox;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Testcontainers;

import com.labs64.netlicensing.gateway.Databases;

@Testcontainers(disabledWithoutDocker = true)
class InboxPostgresTest extends InboxTest {

    @Override
    DataSource database() {
        return Databases.postgresWithLockTimeout();
    }
}
