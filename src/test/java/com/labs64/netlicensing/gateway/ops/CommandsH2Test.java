package com.labs64.netlicensing.gateway.ops;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class CommandsH2Test extends CommandsTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
