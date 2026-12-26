package com.labs64.netlicensing.gateway.out;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.labs64.netlicensing.gateway.Databases;

@Testcontainers(disabledWithoutDocker = true)
class OutboxPostgresTest extends OutboxTest {

    @Override
    DataSource database() {
        return Databases.postgres();
    }

    /** Numbers are given out when a change is written, not when it is committed. */
    @Test
    void aChangeCommittedAfterALaterOneWasDispatchedIsDispatchedToo() throws SQLException {
        final DataSource database = Databases.postgres();
        final FakeTarget crm = new FakeTarget("crm");
        final Outbox outbox = FakeTarget.outbox(database, crm);
        try (Connection first = database.getConnection(); Connection second = database.getConnection()) {
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            insertChange(first, "c1");
            insertChange(second, "c2");
            second.commit();
            outbox.dispatch();
            assertThat(dispatched(database)).containsExactly("2 c2");

            first.commit();
            outbox.dispatch();
        }

        assertThat(dispatched(database)).containsExactly("1 c1", "2 c2");
    }

    private static void insertChange(final Connection connection, final String id) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO change_log (id, type, fields, created_at) VALUES ('" + id + "', 't', '{\"id\":\""
                    + id + "\",\"type\":\"t\",\"version\":1,\"at\":\"2026-12-25T10:00:00Z\"}', CURRENT_TIMESTAMP)");
        }
    }

    private static List<String> dispatched(final DataSource database) {
        return JdbcClient.create(database).sql("""
                SELECT c.seq || ' ' || c.id FROM change_log c JOIN delivery d ON d.change_seq = c.seq
                WHERE c.dispatched ORDER BY c.seq
                """).query(String.class).list();
    }
}
