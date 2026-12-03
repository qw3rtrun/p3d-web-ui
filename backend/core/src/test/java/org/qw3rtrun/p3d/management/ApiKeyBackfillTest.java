package org.qw3rtrun.p3d.management;

import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.management.db.BackfillApiKeys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Changeset 5's backfill, run against a row that predates it - issue #181.
 *
 * <p><strong>Why this test exists at all.</strong> A migration runs exactly once per database, so
 * the <em>only</em> rows it can be observed on are rows that were already there - and this
 * repository's development database happened to have none, so starting the application proved the
 * changeset applies forward (`Columns api_key(varchar(64)) added`, `Rows affected: 0`) and proved
 * nothing about the backfill. The failure it guards against is specific and silent: an existing farm
 * comes up with every printer keyless, every slicer gets a 401, and no log line says why.
 *
 * <p>It inserts a keyless row through plain JDBC rather than through the entity - the entity cannot
 * produce one, which is the point of {@code PrinterEntity}'s registration constructor - and drives
 * {@link BackfillApiKeys} the way Liquibase does, on the same connection, inside a transaction it
 * rolls back. Not {@code @Transactional}: the change task takes its own {@code Connection} from the
 * {@code DataSource}, so the test's transaction would not be the one it wrote in.
 */
@SpringBootTest
class ApiKeyBackfillTest {

    @Autowired
    private DataSource dataSource;

    private static final String INSERT_WITHOUT_A_KEY =
            "INSERT INTO printer_entity (id, name, host, port, connection_state) VALUES (?, ?, ?, ?, ?)";

    @Test
    void aRowThatPredatesTheColumnIsGivenAKey() throws Exception {
        var legacy = UUID.randomUUID();

        inARolledBackTransaction(connection -> {
            insertKeyless(connection, legacy);
            assertNull(keyOf(connection, legacy),
                    "the row has to start keyless or this test proves nothing");

            runTheBackfill(connection);

            var key = keyOf(connection, legacy);
            assertEquals(43, key.length(),
                    "a backfilled row must carry the same kind of key a registration writes: " + key);
            assertTrue(key.matches("[A-Za-z0-9_-]+"), key);
        });
    }

    /** One key per row, not one key for the whole table - the unique constraint right after it depends on this. */
    @Test
    void everyKeylessRowGetsADifferentKey() throws Exception {
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();

        inARolledBackTransaction(connection -> {
            insertKeyless(connection, first);
            insertKeyless(connection, second);

            runTheBackfill(connection);

            assertNotEquals(keyOf(connection, first), keyOf(connection, second));
        });
    }

    /** And a row that already has one is left alone, so a re-run is a no-op rather than a rotation. */
    @Test
    void aRowThatAlreadyHasAKeyKeepsIt() throws Exception {
        var machine = UUID.randomUUID();

        inARolledBackTransaction(connection -> {
            insertKeyless(connection, machine);
            runTheBackfill(connection);
            var first = keyOf(connection, machine);

            runTheBackfill(connection);

            assertEquals(first, keyOf(connection, machine));
        });
    }

    // ---------------------------------------------------------------- plumbing

    private interface Work {
        void run(Connection connection) throws Exception;
    }

    // Rolled back rather than cleaned up: this module's tests share one in-memory database, so a
    // leftover printer row would turn up in somebody else's fetchAll().
    private void inARolledBackTransaction(Work work) throws Exception {
        try (var connection = dataSource.getConnection()) {
            var autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                work.run(connection);
            } finally {
                connection.rollback();
                connection.setAutoCommit(autoCommit);
            }
        }
    }

    private static void insertKeyless(Connection connection, UUID id) throws Exception {
        try (var insert = connection.prepareStatement(INSERT_WITHOUT_A_KEY)) {
            insert.setObject(1, id);
            insert.setString(2, "registered before #181");
            insert.setString(3, "localhost");
            insert.setInt(4, 8099);
            insert.setString(5, "OFFLINE");
            insert.executeUpdate();
        }
    }

    private static String keyOf(Connection connection, UUID id) throws Exception {
        try (var select = connection.prepareStatement(
                "SELECT api_key FROM printer_entity WHERE id = ?")) {
            select.setObject(1, id);
            try (var rows = select.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private static void runTheBackfill(Connection connection) throws Exception {
        var database = DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection));
        new BackfillApiKeys().execute(database);
    }
}
