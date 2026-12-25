package com.labs64.netlicensing.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The migration gives both databases the same tables and the same unique keys. */
abstract class SchemaTest {

    private DataSource database;
    private JdbcClient jdbc;

    abstract DataSource database();

    @BeforeEach
    void migrate() {
        database = database();
        jdbc = JdbcClient.create(database);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            event         | source, event_id, type, state, received_at | 's', 'e', 't', 'NEW', CURRENT_TIMESTAMP
            event_retry   | event_row, attempts                        | 1, 1
            customer      | source, number                             | 's', 'c'
            customer_link | source, customer_number, system, external_id | 's', 'c', 'crm', '1'
            license_grant | source, number, product, bought, suffixed  | 's', 'g', 'p', 1, TRUE
            grant_lock    | source, grant_number                       | 's', 'g'
            revocation    | source, grant_number, product, report      | 's', 'g', 'p', 'ALWAYS'
            license_unit  | grant_id, n, state                         | 1, 1, 'ACTIVE'
            event_grant   | event_row, source, grant_number            | 1, 's', 'g'
            claim         | source, claim_key, claimed_by              | 's', 'k', 'o1'
            problem       | problem_key, kind, since                   | 'k', 'x', CURRENT_TIMESTAMP
            change_log    | id, type, fields, created_at               | 'i', 't', '{}', CURRENT_TIMESTAMP
            delivery      | change_seq, target, state                  | 1, 't', 'WAITING'
            lease         | name, owner, expires_at                    | 'worker', 'a', CURRENT_TIMESTAMP
            """)
    void theSameRowIsStoredOnce(final String table, final String columns, final String values) {
        final String insert = "INSERT INTO " + table + " (" + columns + ") VALUES (" + values
                + ") ON CONFLICT DO NOTHING";

        assertThat(jdbc.sql(insert).update()).isEqualTo(1);
        assertThat(jdbc.sql(insert).update()).isZero();
    }

    /** The sync looks for the grants of every customer that waits, and a changed property for those of one. */
    @Test
    void grantsCanBeFoundByTheirCustomerWithoutAScan() throws SQLException {
        final List<String> columns = new ArrayList<>();
        try (Connection connection = database.getConnection();
                ResultSet index = connection.getMetaData().getIndexInfo(null, null, "license_grant", false, true)) {
            while (index.next()) {
                if ("license_grant_by_customer".equals(index.getString("INDEX_NAME"))) {
                    columns.add(index.getString("COLUMN_NAME"));
                }
            }
        }
        assertThat(columns).containsExactly("source", "customer_number");
    }

    /** Commands look events up by their id, whatever the source. */
    @Test
    void eventsCanBeFoundByTheirIdWithoutAScan() throws SQLException {
        final List<String> first = new ArrayList<>();
        try (Connection connection = database.getConnection();
                ResultSet index = connection.getMetaData().getIndexInfo(null, null, "event", false, true)) {
            while (index.next()) {
                if (index.getInt("ORDINAL_POSITION") == 1) {
                    first.add(index.getString("COLUMN_NAME"));
                }
            }
        }
        assertThat(first).contains("event_id");
    }
}
