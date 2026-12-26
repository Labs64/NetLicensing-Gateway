package com.labs64.netlicensing.gateway.sync;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class GrantSyncH2Test extends GrantSyncTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
