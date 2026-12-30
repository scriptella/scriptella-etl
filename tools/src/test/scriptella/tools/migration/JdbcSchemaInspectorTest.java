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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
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
            assertEquals(Dialect.H2, all.dialect());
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

    public void testMySqlFamilyCatalogLookupFallsBackToJdbc() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:catalog-fallback");
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE EVENTS (ID INT PRIMARY KEY, STAMP TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP)");
            var jdbc = JdbcSchemaInspector.inspect(db, db.getCatalog(), "PUBLIC", Set.of("EVENTS"), Set.of());

            for (var failure : List.of(new SQLFeatureNotSupportedException(),
                    new SQLException("Access denied", "42000", 1142),
                    new SQLException("Unknown column", "42S22", 1054))) {
                var fallback = inspectMySqlFamily(db, "MariaDB", failure, null);
                assertEquals(jdbc.tables(), fallback.tables());
                assertTrue(fallback.diagnostics().stream().anyMatch(note ->
                        note.contains("unavailable or unsupported") && note.contains("temporal precision")));
            }
        }
    }

    public void testMySqlCatalogMissingRowsFallBackToJdbc() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:catalog-partial");
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE EVENTS (ID INT PRIMARY KEY, LABEL VARCHAR(20) DEFAULT 'pending')");
            var jdbc = JdbcSchemaInspector.inspect(db, db.getCatalog(), "PUBLIC", Set.of("EVENTS"), Set.of());
            String catalogQuery = """
                    SELECT CAST(? AS VARCHAR) AS TABLE_SCHEMA, CAST(? AS VARCHAR) AS TABLE_NAME, 'ID' AS COLUMN_NAME,
                           CAST(NULL AS INT) AS DATETIME_PRECISION, NULL AS COLUMN_DEFAULT,
                           '' AS EXTRA, '' AS GENERATION_EXPRESSION
                    """;
            var partial = inspectMySqlFamily(db, "MySQL", null, catalogQuery);
            assertEquals(jdbc.tables(), partial.tables());
            assertTrue(partial.diagnostics().stream().anyMatch(note ->
                    note.contains("column LABEL is missing") && note.contains("Using JDBC metadata")));

            var empty = inspectMySqlFamily(db, "MySQL", null, catalogQuery + " WHERE 1 = 0");
            assertEquals(jdbc.tables(), empty.tables());
            assertTrue(empty.diagnostics().stream().anyMatch(note -> note.contains("no matching column rows")));
        }
    }

    public void testMySqlUniqueKeysRequireCompleteWholeColumns() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:unique-keys");
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE EVENTS (ID INT PRIMARY KEY, \"select\" VARCHAR(20), \"a\"\"b\" INT, TENANT INT)");
            String indexes = """
                    SELECT CAST(? AS VARCHAR) AS TABLE_SCHEMA, CAST(? AS VARCHAR) AS TABLE_NAME, parts.*
                    FROM (VALUES
                        ('PRIMARY', 1, 'ID', NULL, 'BTREE', NULL),
                        ('by_name', 1, 'select', NULL, 'BTREE', NULL),
                        ('by_pair', 1, 'TENANT', NULL, 'BTREE', NULL),
                        ('by_pair', 2, 'a"b', NULL, 'BTREE', NULL),
                        ('expr', 1, 'TENANT', NULL, 'BTREE', NULL),
                        ('expr', 2, NULL, NULL, 'BTREE', 'lower(name)'),
                        ('prefix', 1, 'TENANT', NULL, 'BTREE', NULL),
                        ('prefix', 2, 'select', 3, 'BTREE', NULL),
                        ('gap', 1, 'TENANT', NULL, 'BTREE', NULL),
                        ('gap', 3, 'select', NULL, 'BTREE', NULL),
                        ('missing', 1, NULL, NULL, 'BTREE', NULL)
                    ) parts(INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME, SUB_PART, INDEX_TYPE, EXPRESSION)
                    """;
            var unavailable = new SQLFeatureNotSupportedException();
            var schema = inspectMySqlFamily(db, "MySQL", unavailable, null, indexes, null);
            assertEquals(List.of(new UniqueKey("by_name", List.of("select")),
                    new UniqueKey("by_pair", List.of("TENANT", "a\"b"))), schema.tables().get(0).uniqueKeys());
            var ddl = SchemaDdlRenderer.render(schema, Dialect.POSTGRESQL).sql();
            assertTrue(ddl, ddl.contains("UNIQUE (\"select\")"));
            assertTrue(ddl, ddl.contains("UNIQUE (\"TENANT\", \"a\"\"b\")"));
            assertEquals(2, ddl.split("UNIQUE \\(").length - 1);
            assertTrue(ddl.contains("expr omitted (expression index)"));
            assertTrue(ddl.contains("prefix omitted (prefix index)"));
            assertTrue(ddl.contains("gap omitted (ambiguous index metadata)"));
            assertTrue(ddl.contains("missing omitted (ambiguous index metadata)"));
            assertTrue(ddl.contains("collation") && ddl.contains("NULL semantics"));
            var fallback = inspectMySqlFamily(db, "MySQL", unavailable, null);
            assertTrue(fallback.tables().get(0).uniqueKeys().isEmpty());
            assertTrue(fallback.diagnostics().stream().anyMatch(note -> note.contains("STATISTICS unavailable")));
        }
    }

    public void testEmptyMySqlStatisticsDoesNotInferUniqueKeysFromJdbc() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:empty-statistics");
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE EVENTS (ID INT PRIMARY KEY, LABEL VARCHAR(20) UNIQUE)");
            String empty = "SELECT CAST(? AS VARCHAR) AS TABLE_SCHEMA, CAST(? AS VARCHAR) AS TABLE_NAME WHERE 1 = 0";
            var schema = inspectMySqlFamily(db, "MySQL", new SQLFeatureNotSupportedException(), null, empty, null);
            assertTrue(schema.tables().get(0).uniqueKeys().isEmpty());
            assertFalse(schema.diagnostics().stream().anyMatch(note -> note.contains("unique key")));
            assertFalse(SchemaDdlRenderer.render(schema, Dialect.POSTGRESQL).sql().contains("UNIQUE ("));
        }
    }

    public void testMySqlCatalogLookupsPropagateConnectionAndUnexpectedFailures() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:mem:catalog-connection");
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE EVENTS (ID INT PRIMARY KEY)");
            var wrapped = new SQLException("Access denied", "42000", 1142);
            wrapped.setNextException(new SQLNonTransientConnectionException("Connection closed"));
            for (var failure : List.of(new SQLException("Connection lost", "08S01"),
                    new SQLNonTransientConnectionException("Connection closed"), wrapped,
                    new SQLException("Unexpected query error", "HY000"))) {
                try {
                    inspectMySqlFamily(db, "MySQL", failure, null);
                    fail("Expected column lookup failure to propagate");
                } catch (SQLException e) {
                    assertSame(failure, e);
                }
                try {
                    inspectMySqlFamily(db, "MySQL", new SQLFeatureNotSupportedException(), null, null, failure);
                    fail("Expected unique key lookup failure to propagate");
                } catch (SQLException e) {
                    assertSame(failure, e);
                }
            }
        }
    }

    private static PortableSchema inspectMySqlFamily(Connection db, String product, SQLException failure,
                                                     String catalogQuery) throws SQLException {
        return inspectMySqlFamily(db, product, failure, catalogQuery, null, new SQLFeatureNotSupportedException());
    }

    private static PortableSchema inspectMySqlFamily(Connection db, String product, SQLException failure,
                                                     String catalogQuery, String indexQuery,
                                                     SQLException indexFailure) throws SQLException {
        DatabaseMetaData metadata = db.getMetaData();
        var mysqlMetadata = (DatabaseMetaData) Proxy.newProxyInstance(JdbcSchemaInspectorTest.class.getClassLoader(),
                new Class<?>[]{DatabaseMetaData.class}, (proxy, method, args) ->
                        method.getName().equals("getDatabaseProductName") ? product : invoke(metadata, method, args));
        var connection = (Connection) Proxy.newProxyInstance(JdbcSchemaInspectorTest.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getMetaData")) {
                        return mysqlMetadata;
                    }
                    if (method.getName().equals("prepareStatement")
                            && args[0].toString().contains("INFORMATION_SCHEMA.COLUMNS")) {
                        if (failure != null) {
                            throw failure;
                        }
                        return db.prepareStatement(catalogQuery);
                    }
                    if (method.getName().equals("prepareStatement")
                            && args[0].toString().contains("INFORMATION_SCHEMA.STATISTICS")) {
                        if (indexFailure != null) {
                            throw indexFailure;
                        }
                        return db.prepareStatement(indexQuery);
                    }
                    return invoke(db, method, args);
                });
        return JdbcSchemaInspector.inspect(connection, db.getCatalog(), "PUBLIC", Set.of("EVENTS"), Set.of());
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    public void testPostgreSqlNumericScaleSignExtensionPreservesRawMetadata() {
        var numeric = JdbcTypes.normalize(Dialect.POSTGRESQL, "numeric", Types.NUMERIC, 6, 2046);
        assertEquals(Integer.valueOf(-2), numeric.scale());
        assertEquals(Integer.valueOf(2046), numeric.decimalDigits());
        assertEquals(Integer.valueOf(-2),
                JdbcTypes.normalize(Dialect.POSTGRESQL, "numeric", Types.NUMERIC, 6, -2).scale());
        assertEquals(Integer.valueOf(1000),
                JdbcTypes.normalize(Dialect.POSTGRESQL, "numeric", Types.NUMERIC, 6, 1000).scale());
        assertEquals(Integer.valueOf(2046),
                JdbcTypes.normalize(Dialect.GENERIC, "numeric", Types.NUMERIC, 6, 2046).scale());
    }

    public void testOracleScalarNormalizationPreservesRawJdbcValues() {
        assertEquals(Dialect.ORACLE, JdbcTypes.dialect("Oracle"));
        var number = JdbcTypes.normalize(Dialect.ORACLE, "NUMBER", Types.NUMERIC, 0, -127);
        assertNull(number.precision());
        assertNull(number.scale());
        assertEquals(Integer.valueOf(-127), number.decimalDigits());
        assertEquals(Integer.valueOf(-2),
                JdbcTypes.normalize(Dialect.ORACLE, "NUMBER", Types.NUMERIC, 6, -2).scale());
        var date = JdbcTypes.normalize(Dialect.ORACLE, "DATE", Types.TIMESTAMP, 7, null);
        assertEquals(Family.TIMESTAMP, date.family());
        assertEquals(Integer.valueOf(0), date.temporalPrecision());
        var binaryFloat = JdbcTypes.normalize(Dialect.ORACLE, "BINARY_FLOAT", 100, null, null);
        assertEquals(Family.FLOATING_POINT, binaryFloat.family());
        assertEquals(Integer.valueOf(100), binaryFloat.jdbcCode());
        assertEquals(Family.FLOATING_POINT,
                JdbcTypes.normalize(Dialect.ORACLE, "BINARY_DOUBLE", 101, null, null).family());
    }

    public void testOracleNumberBasedFloatRequiresManualMapping() {
        var type = JdbcTypes.normalize(Dialect.ORACLE, "FLOAT", Types.FLOAT, 126, null);
        assertEquals(Family.UNKNOWN, type.family());
        assertEquals("FLOAT", type.nativeName());
        assertEquals(Integer.valueOf(126), type.columnSize());
        assertEquals(Family.FLOATING_POINT,
                JdbcTypes.normalize(Dialect.MARIADB, "FLOAT", Types.FLOAT, 12, null).family());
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
