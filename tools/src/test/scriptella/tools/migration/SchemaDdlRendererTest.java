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

import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.List;

import static scriptella.tools.migration.PortableSchema.*;

public class SchemaDdlRendererTest extends TestCase {
    public void testRejectsFlattenedNameCollisionsWithQualifiedIdentities() {
        var first = new TableName("db", "one", "duplicate");
        var second = new TableName("db", "two", "duplicate");
        try {
            SchemaDdlRenderer.render(schema(table(first), table(second)), Dialect.POSTGRESQL);
            fail("Expected a target name collision");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains(first.toString()));
            assertTrue(e.getMessage().contains(second.toString()));
        }
    }

    public void testOmittedColumnsAndAmbiguousKeysCannotAppearInForeignKeys() {
        var parent = new TableName("db", "old", "parent");
        var child = new TableName("db", "old", "child");
        var unsupported = new Column("arr", 2,
                JdbcTypes.normalize(Dialect.POSTGRESQL, "_int4", Types.ARRAY, null, null),
                true, null, false, false);
        var foreignKeys = List.of(
                fk("unsupported", parent, "arr", false),
                fk("ambiguous", parent, "id", true),
                fk("valid", parent, "id", false));
        var childTable = new Table(child, List.of(id(), unsupported), null, foreignKeys);
        var ddl = SchemaDdlRenderer.render(schema(childTable, table(parent)), Dialect.POSTGRESQL);
        assertEquals(ddl, SchemaDdlRenderer.render(schema(table(parent), childTable), Dialect.POSTGRESQL));
        assertTrue(ddl.sql().contains("ALTER TABLE \"child\" ADD FOREIGN KEY (\"id\") REFERENCES \"parent\""));
        assertEquals(1, ddl.sql().lines().filter(line -> line.startsWith("ALTER TABLE")).count());
        assertTrue(ddl.diagnostics().stream().anyMatch(note -> note.contains("missing or unsupported column")));
        assertTrue(ddl.diagnostics().stream().anyMatch(note -> note.contains("ambiguous metadata")));
    }

    public void testUniqueKeysCannotDuplicatePrimaryKeyOrLoseColumns() {
        var generated = new Column("computed", 2, id().type(), true, null, false, true);
        var table = new Table(new TableName("app", null, "items"), List.of(id(), generated),
                new PrimaryKey("PRIMARY", List.of("id")), List.of(), List.of(
                new UniqueKey("backing", List.of("id")),
                new UniqueKey("derived", List.of("id", "computed")),
                new UniqueKey("incomplete", List.of("id", "missing"))));
        var schema = new PortableSchema(Dialect.MYSQL, List.of(table), List.of());
        String sql = SchemaDdlRenderer.render(schema, Dialect.POSTGRESQL).sql();
        assertFalse(sql.contains("UNIQUE ("));
        assertTrue(sql.contains("backing omitted (duplicates primary key)"));
        assertTrue(sql.contains("derived omitted"));
        assertTrue(sql.contains("incomplete omitted"));
    }

    public void testReorderedPrimaryKeyIsRedundantButOtherUniqueKeysKeepTheirOrder() {
        var tenant = new Column("tenant", 2, id().type(), false, null, false, false);
        var code = new Column("code", 3, id().type(), true, null, false, false);
        var table = new Table(new TableName("app", null, "items"), List.of(id(), tenant, code),
                new PrimaryKey("PRIMARY", List.of("id", "tenant")), List.of(), List.of(
                new UniqueKey("reverse", List.of("tenant", "id")),
                new UniqueKey("by_code", List.of("code", "tenant"))));
        var schema = new PortableSchema(Dialect.MYSQL, List.of(table), List.of());
        String sql = SchemaDdlRenderer.render(schema, Dialect.POSTGRESQL).sql();
        assertTrue(sql.contains("PRIMARY KEY (\"id\", \"tenant\")"));
        assertTrue(sql.contains("reverse omitted (duplicates primary key)"));
        assertFalse(sql.contains("UNIQUE (\"tenant\", \"id\")"));
        assertTrue(sql.contains("UNIQUE (\"code\", \"tenant\")"));
    }

    public void testOracleRendersNativeDeleteActionsAndDiagnosesUnsupportedUpdates() {
        var parent = new TableName(null, "APP", "parent");
        var child = new TableName(null, "APP", "child");
        var columns = List.of(new ColumnPair(1, "id", "id"));
        var noAction = fk("default_actions", parent, "id", false);
        var cascade = new ForeignKey("cascade_delete", parent, columns, DatabaseMetaData.importedKeyNoAction,
                DatabaseMetaData.importedKeyCascade, DatabaseMetaData.importedKeyNotDeferrable, false);
        var unsupported = new ForeignKey("cascade_update", parent, columns, DatabaseMetaData.importedKeyCascade,
                DatabaseMetaData.importedKeyNoAction, DatabaseMetaData.importedKeyNotDeferrable, false);
        var childTable = new Table(child, List.of(id()), null, List.of(noAction, cascade, unsupported));
        var ddl = SchemaDdlRenderer.render(schema(childTable, table(parent)), Dialect.ORACLE);
        var fkSql = ddl.sql().lines().filter(line -> line.startsWith("ALTER TABLE")).toList();
        String reference = "ALTER TABLE \"child\" ADD FOREIGN KEY (\"id\") REFERENCES \"parent\" (\"id\")";
        assertEquals(List.of(reference + " ON DELETE CASCADE;", reference + ";"), fkSql);
        assertTrue(ddl.diagnostics().stream().anyMatch(note -> note.contains("cascade_update")
                && note.contains("no ON UPDATE CASCADE")));
    }

    public void testOracleTargetPreservesUnsignedBigintWidth() {
        var unsigned = new Column("unsigned_id", 2,
                JdbcTypes.normalize(Dialect.MARIADB, "BIGINT UNSIGNED", Types.BIGINT, 20, 0),
                false, null, false, false);
        var signed = new Column("signed_id", 3,
                JdbcTypes.normalize(Dialect.MARIADB, "BIGINT", Types.BIGINT, 19, 0),
                false, null, false, false);
        var table = new Table(new TableName("app", null, "items"), List.of(id(), unsigned, signed),
                null, List.of());
        var ddl = SchemaDdlRenderer.render(new PortableSchema(Dialect.MARIADB, List.of(table), List.of()),
                Dialect.ORACLE);
        assertTrue(ddl.sql().contains("\"unsigned_id\" NUMBER(20) NOT NULL"));
        assertTrue(ddl.sql().contains("\"signed_id\" NUMBER(19) NOT NULL"));
        assertTrue(ddl.diagnostics().stream().anyMatch(note -> note.contains("column unsigned_id")
                && note.contains("source unsigned range constraint")));
    }

    private static ForeignKey fk(String name, TableName parent, String column, boolean ambiguous) {
        return new ForeignKey(name, parent, List.of(new ColumnPair(1, column, "id")),
                DatabaseMetaData.importedKeyNoAction, DatabaseMetaData.importedKeyNoAction,
                DatabaseMetaData.importedKeyNotDeferrable, ambiguous);
    }

    private static Table table(TableName name) {
        return new Table(name, List.of(id()), new PrimaryKey(null, List.of("id")), List.of());
    }

    private static Column id() {
        return new Column("id", 1, JdbcTypes.normalize(Dialect.POSTGRESQL, "int4", Types.INTEGER, 10, 0),
                false, null, false, false);
    }

    private static PortableSchema schema(Table... tables) {
        return new PortableSchema(Dialect.POSTGRESQL, List.of(tables), List.of());
    }
}
