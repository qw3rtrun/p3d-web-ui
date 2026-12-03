package org.qw3rtrun.p3d.management.db;

import liquibase.change.custom.CustomTaskChange;
import liquibase.database.Database;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.CustomChangeException;
import liquibase.exception.ValidationErrors;
import liquibase.resource.ResourceAccessor;
import org.qw3rtrun.p3d.management.model.ApiKeys;

import java.util.ArrayList;
import java.util.List;

/**
 * Gives every printer that was registered before issue #181 an upload key, inside the changeset
 * that adds the column.
 *
 * <p><strong>Why a {@code customChange} and not SQL.</strong> There is no portable SQL for "32
 * random bytes, URL-safe Base64": H2 has {@code RANDOM_UUID()}, PostgreSQL has
 * {@code gen_random_uuid()}, and both would produce exactly the structured, identifier-shaped value
 * {@link ApiKeys} exists to avoid. Calling {@link ApiKeys#generate()} from the migration means a
 * backfilled row carries the same kind of secret a newly registered one does, with one generator and
 * no second definition of what a key is. This is the first {@code customChange} in this repository -
 * there was no precedent to follow - and it is still Liquibase that owns the schema and records the
 * run, which is the rule that mattered.
 *
 * <p>One statement per keyless row, batched, and the column is nullable so this can run at all. It
 * is idempotent by construction as well as by Liquibase's ledger: it selects only rows whose key is
 * null, so a re-run against a backfilled database touches nothing.
 *
 * <p>{@code getObject}/{@code setObject} rather than {@code getString}/{@code setString} for the id:
 * {@code printer_entity.id} is a {@code uuid} column, and PostgreSQL refuses {@code uuid = varchar}
 * outright where H2 silently coerces - the kind of difference that would make the migration pass in
 * development and fail on the one database it exists for.
 */
public class BackfillApiKeys implements CustomTaskChange {

    @Override
    public void execute(Database database) throws CustomChangeException {
        var connection = (JdbcConnection) database.getConnection();
        try {
            List<Object> keyless = new ArrayList<>();
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery(
                         "SELECT id FROM printer_entity WHERE api_key IS NULL")) {
                while (rows.next()) {
                    keyless.add(rows.getObject(1));
                }
            }
            if (keyless.isEmpty()) {
                return;
            }
            try (var update = connection.prepareStatement(
                    "UPDATE printer_entity SET api_key = ? WHERE id = ?")) {
                for (var id : keyless) {
                    update.setString(1, ApiKeys.generate());
                    update.setObject(2, id);
                    update.addBatch();
                }
                update.executeBatch();
            }
        } catch (Exception e) {
            throw new CustomChangeException(
                    "could not give every existing printer an upload key", e);
        }
    }

    @Override
    public String getConfirmationMessage() {
        return "every printer without an upload key was given one";
    }

    @Override
    public void setUp() {
    }

    @Override
    public void setFileOpener(ResourceAccessor resourceAccessor) {
    }

    @Override
    public ValidationErrors validate(Database database) {
        return new ValidationErrors();
    }
}
