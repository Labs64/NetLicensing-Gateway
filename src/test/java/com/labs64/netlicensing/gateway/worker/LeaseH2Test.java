package com.labs64.netlicensing.gateway.worker;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class LeaseH2Test extends LeaseTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
