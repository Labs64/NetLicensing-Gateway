package com.labs64.netlicensing.gateway.sync;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class AdoptionH2Test extends AdoptionTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
