package com.labs64.netlicensing.gateway.inbox;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class InboxH2Test extends InboxTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
