package com.labs64.netlicensing.gateway.ledger;

import javax.sql.DataSource;

import com.labs64.netlicensing.gateway.Databases;

class LedgerH2Test extends LedgerTest {

    @Override
    DataSource database() {
        return Databases.h2();
    }
}
