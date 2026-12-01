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

import java.nio.charset.StandardCharsets;
import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static scriptella.tools.migration.PortableSchema.*;

public class SchemaDdlCompatibilityTest extends TestCase {
    private static final List<Dialect> DIALECTS = List.of(Dialect.POSTGRESQL, Dialect.MARIADB);

    public void testM8OutputAcrossAllFourLanes() throws Exception {
        for (Dialect source : DIALECTS) {
            for (Dialect target : DIALECTS) {
                String file = fixtureName(source, target);
                try (var input = getClass().getResourceAsStream(file)) {
                    assertNotNull(file, input);
                    String expected = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                    var ddl = SchemaDdlRenderer.render(fixture(source), target);
                    assertEquals(file, expected, ddl.sql());
                    String prefix = "-- Review: ";
                    assertEquals(file, expected.lines().filter(line -> line.startsWith(prefix))
                            .map(line -> line.substring(prefix.length())).toList(), ddl.diagnostics());
                }
            }
        }
    }

    static String fixtureName(Dialect source, Dialect target) {
        return "m8-" + source.name().toLowerCase(Locale.ROOT) + "-to-"
                + target.name().toLowerCase(Locale.ROOT) + ".sql";
    }

    static PortableSchema fixture(Dialect source) {
        boolean postgres = source == Dialect.POSTGRESQL;
        var parent = new TableName("origin", "app", "order\"s`");
        var child = new TableName("origin", "app", "child");
        var missing = new TableName("origin", "external", "missing");
        var columns = new ArrayList<Column>();
        columns.add(new Column("id", 1, JdbcTypes.normalize(source, "bigint", Types.BIGINT, 64, 0),
                false, null, true, false));
        add(columns, source, "name", "varchar", Types.VARCHAR, 800, null, postgres ? "'O''Brien'::text" : "'O''Brien'");
        add(columns, source, "signed", "smallint", Types.SMALLINT, 16, 0, "-42");
        add(columns, source, "flags", postgres ? "bool" : "boolean", Types.BOOLEAN, 1, 0, "TRUE");
        add(columns, source, "narrow", postgres ? "int2" : "tinyint unsigned",
                postgres ? Types.SMALLINT : Types.TINYINT, 8, 0, "0");
        add(columns, source, "amount", postgres ? "numeric" : "decimal unsigned", Types.DECIMAL,
                postgres ? null : 20, postgres ? null : 4, null);
        add(columns, source, "payload", postgres ? "bytea" : "varbinary",
                postgres ? Types.BINARY : Types.VARBINARY, postgres ? null : 40, null, null);
        add(columns, source, "memo", postgres ? "text" : "mediumtext", Types.LONGVARCHAR, null, null, null);
        add(columns, source, "clock", "time", Types.TIME, null, 6, null);
        add(columns, source, "created", postgres ? "timestamptz" : "timestamp",
                postgres ? Types.TIMESTAMP_WITH_TIMEZONE : Types.TIMESTAMP, null, 6, "CURRENT_TIMESTAMP");
        add(columns, source, "document", postgres ? "jsonb" : "json",
                postgres ? Types.OTHER : Types.LONGVARCHAR, null, null, null);
        add(columns, source, "unknown", "opaque", Types.OTHER, null, null, null);
        var parentTable = new Table(parent, columns, new PrimaryKey(null, List.of("id", "name")), List.of());
        var childTable = new Table(child, List.of(
                new Column("id", 1, columns.get(0).type(), false, null, false, false),
                new Column("name", 2, columns.get(1).type(), false, null, false, false)),
                new PrimaryKey(null, List.of("id", "name")),
                List.of(
                        key("ordinary", parent, DatabaseMetaData.importedKeyCascade, DatabaseMetaData.importedKeyNotDeferrable),
                        key("set-default", parent, DatabaseMetaData.importedKeySetDefault, DatabaseMetaData.importedKeyNotDeferrable),
                        key("set-null", parent, DatabaseMetaData.importedKeySetNull, DatabaseMetaData.importedKeyNotDeferrable),
                        key("deferred", parent, DatabaseMetaData.importedKeyNoAction, DatabaseMetaData.importedKeyInitiallyDeferred),
                        key("excluded", missing, DatabaseMetaData.importedKeyNoAction, DatabaseMetaData.importedKeyNotDeferrable)));
        return new PortableSchema(source, List.of(parentTable, childTable), List.of("Fixture source diagnostic"));
    }

    private static void add(List<Column> columns, Dialect source, String name, String nativeType, int code,
                            Integer size, Integer scale, String defaultExpression) {
        columns.add(new Column(name, columns.size() + 1, JdbcTypes.normalize(source, nativeType, code, size, scale),
                false, defaultExpression, false, false));
    }

    private static ForeignKey key(String name, TableName parent, int delete, int timing) {
        return new ForeignKey(name, parent,
                List.of(new ColumnPair(1, "id", "id"), new ColumnPair(2, "name", "name")),
                DatabaseMetaData.importedKeyNoAction, delete, timing, false);
    }
}
