/*
 * Copyright 2026 The Scriptella Project Team.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package scriptella.tools.migration;

import junit.framework.TestCase;

import java.sql.DriverManager;
import java.sql.Types;
import java.util.List;
import java.util.Set;

import static scriptella.tools.migration.PortableSchema.*;

public class JdbcSchemaInspectorTest extends TestCase {
    public void testGenericInspectionPreservesOrderAndQualifiedReferences() throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:migration-inspection");
             var sql = connection.createStatement()) {
            sql.execute("CREATE SCHEMA \"Sales_%\"");
            sql.execute("CREATE SCHEMA \"Sales_X\"");
            sql.execute("""
                    CREATE TABLE "Sales_%".parent (
                        tenant INTEGER, id INTEGER, PRIMARY KEY (id, tenant)
                    )
                    """);
            sql.execute("""
                    CREATE TABLE "Sales_%"."order_%\\line" (
                        tenant INTEGER NOT NULL, parent_id INTEGER,
                        id INTEGER GENERATED ALWAYS AS IDENTITY,
                        amount DECIMAL(12,2) DEFAULT 0.00,
                        doubled INTEGER GENERATED ALWAYS AS (parent_id * 2),
                        FOREIGN KEY (parent_id, tenant) REFERENCES "Sales_%".parent(id, tenant)
                    )
                    """);
            sql.execute("CREATE TABLE \"Sales_%\".\"order_AX\\line\" (decoy INTEGER)");
            sql.execute("CREATE TABLE \"Sales_X\".\"order_%\\line\" (decoy INTEGER)");
            sql.execute("CREATE VIEW \"Sales_%\".report AS SELECT * FROM \"Sales_%\".parent");

            String order = "order_%\\line";
            var all = JdbcSchemaInspector.inspect(connection, connection.getCatalog(), null, Set.of(order), Set.of());
            assertEquals(Dialect.GENERIC, all.dialect());
            assertEquals(List.of("Sales_%", "Sales_X"), all.tables().stream().map(t -> t.name().schema()).toList());

            var scoped = JdbcSchemaInspector.inspect(connection, connection.getCatalog(), "Sales_%", Set.of(), Set.of());
            assertEquals(3, scoped.tables().size());
            var parent = scoped.tables().stream().filter(t -> t.name().name().equals("PARENT")).findFirst().orElseThrow();
            assertEquals(List.of("TENANT", "ID"), parent.columns().stream().map(Column::name).toList());
            assertEquals(List.of("ID", "TENANT"), parent.primaryKey().columns());

            var selected = JdbcSchemaInspector.inspect(connection, connection.getCatalog(), "Sales_%",
                    Set.of(order, "PARENT", "MISSING", "SKIPPED"), Set.of("PARENT", "SKIPPED"));
            assertEquals(1, selected.tables().size());
            var table = selected.tables().get(0);
            assertEquals(order, table.name().name());
            assertEquals(List.of("TENANT", "PARENT_ID", "ID", "AMOUNT", "DOUBLED"),
                    table.columns().stream().map(Column::name).toList());
            assertEquals(Boolean.FALSE, table.columns().get(0).nullable());
            assertEquals(Boolean.TRUE, table.columns().get(1).nullable());
            assertEquals(Boolean.TRUE, table.columns().get(2).autoIncrement());
            assertNotNull(table.columns().get(3).defaultExpression());
            assertEquals(Integer.valueOf(12), table.columns().get(3).type().precision());
            assertEquals(Integer.valueOf(2), table.columns().get(3).type().scale());
            assertEquals(Boolean.TRUE, table.columns().get(4).generated());
            var key = table.foreignKeys().get(0);
            assertEquals(parent.name(), key.target());
            assertEquals(List.of(new ColumnPair(1, "PARENT_ID", "ID"), new ColumnPair(2, "TENANT", "TENANT")),
                    key.columns());
            assertTrue(selected.diagnostics().stream().anyMatch(message -> message.contains("outside the selection")));
            assertEquals(List.of("Included table not found in the selected scope: MISSING"),
                    selected.diagnostics().stream().filter(message -> message.startsWith("Included table")).toList());
        }
    }

    public void testNormalizationPreservesUnknownsAndNativeEvidence() {
        var bool = JdbcTypes.normalize(Dialect.POSTGRESQL, "bool", Types.BIT, 1, null);
        assertEquals(Family.BOOLEAN, bool.family());
        assertEquals(Integer.valueOf(Types.BIT), bool.jdbcCode());
        assertEquals(Family.UNKNOWN, JdbcTypes.normalize(Dialect.POSTGRESQL, "bit", Types.BIT, 1, null).family());

        var timestamp = JdbcTypes.normalize(Dialect.POSTGRESQL, "timestamptz", Types.TIMESTAMP, 29, 3);
        assertEquals(Family.TIMESTAMP_WITH_TIME_ZONE, timestamp.family());
        assertEquals(Integer.valueOf(Types.TIMESTAMP), timestamp.jdbcCode());
        assertEquals(Integer.valueOf(3), timestamp.temporalPrecision());

        var numeric = JdbcTypes.normalize(Dialect.POSTGRESQL, "numeric", Types.NUMERIC, 0, null);
        assertNull(numeric.precision());
        assertNull(numeric.scale());
        assertEquals(Integer.valueOf(0), numeric.columnSize());

        var integer = JdbcTypes.normalize(Dialect.MARIADB, "INT UNSIGNED", Types.INTEGER, 10, 0);
        assertEquals(Boolean.TRUE, integer.unsigned());
        var array = JdbcTypes.normalize(Dialect.POSTGRESQL, "_text", Types.ARRAY, null, null);
        assertEquals(Family.UNKNOWN, array.family());
        assertEquals("_text", array.nativeName());
        assertNull(array.unsigned());
    }
}
