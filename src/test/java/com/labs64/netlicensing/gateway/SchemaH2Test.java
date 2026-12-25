package com.labs64.netlicensing.gateway;

import javax.sql.DataSource;

class SchemaH2Test extends SchemaTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
