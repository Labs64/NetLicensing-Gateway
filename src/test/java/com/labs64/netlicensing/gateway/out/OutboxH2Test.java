package com.labs64.netlicensing.gateway.out;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class OutboxH2Test extends OutboxTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
