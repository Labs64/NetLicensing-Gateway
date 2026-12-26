package com.labs64.netlicensing.gateway.worker;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class HousekeepingH2Test extends HousekeepingTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
