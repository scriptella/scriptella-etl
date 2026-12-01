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

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static scriptella.tools.migration.PortableSchema.*;

public final class JdbcSchemaInspector {
    private static final Comparator<String> NAMES = Comparator.nullsFirst(Comparator.naturalOrder());
    private static final Comparator<Integer> ORDINALS = Comparator.nullsLast(Comparator.naturalOrder());

    private final DatabaseMetaData metadata;
    private final Dialect dialect;
    private final String productName;
    private final String escape;
    private final List<String> diagnostics = new ArrayList<>();

    private JdbcSchemaInspector(DatabaseMetaData metadata) throws SQLException {
        this.metadata = metadata;
        this.productName = metadata.getDatabaseProductName();
        this.dialect = JdbcTypes.dialect(productName);
        this.escape = metadata.getSearchStringEscape();
    }

    /**
     * Inspects application tables using the caller's open connection. Null catalog or schema
     * leaves that qualifier unrestricted. Empty qualifiers select names without that qualifier.
     * Table filters are case-sensitive literal names. Empty includes select all tables in scope.
     */
    public static PortableSchema inspect(Connection connection, String catalog, String schema,
                                         Set<String> includes, Set<String> excludes) throws SQLException {
        return inspectWithProduct(connection, catalog, schema, includes, excludes).schema();
    }

    /** The JDBC product name is available to generation without being part of the portable schema. */
    public record Inspection(PortableSchema schema, String productName) {
    }

    public static Inspection inspectWithProduct(Connection connection, String catalog, String schema,
                                                Set<String> includes, Set<String> excludes) throws SQLException {
        Set<String> included = tableFilter(includes);
        Set<String> excluded = tableFilter(excludes);
        var inspector = new JdbcSchemaInspector(connection.getMetaData());
        return new Inspection(inspector.inspect(catalog, schema, included, excluded), inspector.productName);
    }

    private static Set<String> tableFilter(Set<String> names) {
        Set<String> result = Set.copyOf(names);
        if (result.contains("")) {
            throw new IllegalArgumentException("Table filters must be nonempty literal names");
        }
        return result;
    }

    private PortableSchema inspect(String catalog, String schema, Set<String> includes, Set<String> excludes)
            throws SQLException {
        Set<TableName> selected = new TreeSet<>(TableName.ORDER);
        try (ResultSet rows = metadata.getTables(catalog, pattern(schema), null,
                new String[]{"TABLE", "BASE TABLE", "PARTITIONED TABLE"})) {
            while (rows.next()) {
                TableName table = tableName(rows);
                if (inScope(catalog, table.catalog()) && inScope(schema, table.schema()) && isApplicationTable(table)
                        && (includes.isEmpty() || includes.contains(table.name())) && !excludes.contains(table.name())) {
                    selected.add(table);
                }
            }
        }

        Set<String> unmatched = new TreeSet<>(includes);
        unmatched.removeAll(excludes);
        for (TableName table : selected) {
            unmatched.remove(table.name());
        }
        for (String name : unmatched) {
            diagnostics.add("Included table not found in the selected scope: " + name);
        }

        List<Table> tables = new ArrayList<>();
        for (TableName table : selected) {
            List<Column> columns = columns(table);
            PrimaryKey primaryKey = primaryKey(table);
            List<ForeignKey> foreignKeys = foreignKeys(table);
            for (ForeignKey key : foreignKeys) {
                if (!selected.contains(key.target())) {
                    diagnostics.add(table + " references a table outside the selection: " + key.target());
                }
            }
            tables.add(new Table(table, columns, primaryKey, foreignKeys));
        }
        return new PortableSchema(dialect, tables, diagnostics);
    }

    private boolean isApplicationTable(TableName table) {
        String schema = lowerCase(table.schema());
        String catalog = lowerCase(table.catalog());
        if ("information_schema".equals(schema) || "information_schema".equals(catalog)) {
            return false;
        }
        return switch (dialect) {
            case POSTGRESQL -> !schema.equals("pg_catalog") && !schema.startsWith("pg_toast")
                    && !schema.startsWith("pg_temp_");
            case MARIADB, MYSQL -> !isMySqlSystemNamespace(catalog) && !isMySqlSystemNamespace(schema);
            default -> true;
        };
    }

    private static boolean isMySqlSystemNamespace(String name) {
        return name.equals("mysql") || name.equals("performance_schema") || name.equals("sys");
    }

    private static String lowerCase(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }

    private static boolean inScope(String requested, String actual) {
        return requested == null || requested.equals(actual == null ? "" : actual);
    }

    private String pattern(String literal) {
        if (literal == null || literal.isEmpty()) {
            return literal;
        }
        if (escape == null || escape.isEmpty()) {
            // Fetch a broader result and apply exact matching when the driver cannot escape patterns.
            return null;
        }
        return literal.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    private List<Column> columns(TableName table) throws SQLException {
        List<Column> columns = new ArrayList<>();
        try (ResultSet rows = metadata.getColumns(table.catalog(), pattern(table.schema()), pattern(table.name()), null)) {
            while (rows.next()) {
                if (!table.equals(tableName(rows))) {
                    continue;
                }
                String name = rows.getString("COLUMN_NAME");
                ColumnType type = JdbcTypes.normalize(dialect, rows.getString("TYPE_NAME"),
                        integer(rows, "DATA_TYPE"), integer(rows, "COLUMN_SIZE"), integer(rows, "DECIMAL_DIGITS"));
                int nullableCode = rows.getInt("NULLABLE");
                Boolean nullable = rows.wasNull() ? null : switch (nullableCode) {
                    case DatabaseMetaData.columnNullable -> true;
                    case DatabaseMetaData.columnNoNulls -> false;
                    default -> null;
                };
                String defaultExpression = rows.getString("COLUMN_DEF");
                columns.add(new Column(name, integer(rows, "ORDINAL_POSITION"), type, nullable, defaultExpression,
                        flag(rows, "IS_AUTOINCREMENT"), flag(rows, "IS_GENERATEDCOLUMN")));
            }
        }
        columns.sort(Comparator.comparing(Column::ordinal, ORDINALS).thenComparing(Column::name));
        for (Column column : columns) {
            String label = table + " column " + column.name();
            if (column.type().family() == Family.UNKNOWN) {
                diagnostics.add(label + " has an unmapped JDBC type: " + column.type().nativeName());
            }
            if (column.defaultExpression() != null) {
                diagnostics.add(label + " has a source SQL default requiring review for other dialects");
            }
            if ((dialect == Dialect.MARIADB || dialect == Dialect.MYSQL)
                    && (column.type().family() == Family.BOOLEAN || Integer.valueOf(java.sql.Types.BIT)
                    .equals(column.type().jdbcCode()))) {
                diagnostics.add(label + " may represent BOOLEAN or TINYINT(1) in JDBC metadata");
            }
        }
        return columns;
    }

    private PrimaryKey primaryKey(TableName table) throws SQLException {
        List<ColumnPair> columns = new ArrayList<>();
        String name = null;
        try (ResultSet rows = metadata.getPrimaryKeys(table.catalog(), table.schema(), table.name())) {
            while (rows.next()) {
                if (table.equals(tableName(rows))) {
                    name = rows.getString("PK_NAME");
                    String column = rows.getString("COLUMN_NAME");
                    columns.add(new ColumnPair(integer(rows, "KEY_SEQ"), column, column));
                }
            }
        }
        if (columns.isEmpty()) {
            return null;
        }
        if (name == null || name.isEmpty()) {
            diagnostics.add(table + " has an unnamed primary key");
        }
        columns.sort(Comparator.comparing(ColumnPair::sequence, ORDINALS).thenComparing(ColumnPair::sourceColumn));
        return new PrimaryKey(name, columns.stream().map(ColumnPair::sourceColumn).toList());
    }

    private record ForeignKeyIdentity(String name, TableName target) {
    }

    private record ForeignKeyRow(ColumnPair pair, Integer updateRule, Integer deleteRule, Integer deferrability) {
    }

    private List<ForeignKey> foreignKeys(TableName table) throws SQLException {
        Map<ForeignKeyIdentity, List<ForeignKeyRow>> groups = new LinkedHashMap<>();
        try (ResultSet rows = metadata.getImportedKeys(table.catalog(), table.schema(), table.name())) {
            while (rows.next()) {
                TableName source = new TableName(rows.getString("FKTABLE_CAT"),
                        rows.getString("FKTABLE_SCHEM"), rows.getString("FKTABLE_NAME"));
                if (!table.equals(source)) {
                    continue;
                }
                TableName target = new TableName(rows.getString("PKTABLE_CAT"),
                        rows.getString("PKTABLE_SCHEM"), rows.getString("PKTABLE_NAME"));
                String name = rows.getString("FK_NAME");
                ForeignKeyIdentity key = new ForeignKeyIdentity(name == null || name.isEmpty() ? null : name, target);
                ColumnPair pair = new ColumnPair(integer(rows, "KEY_SEQ"),
                        rows.getString("FKCOLUMN_NAME"), rows.getString("PKCOLUMN_NAME"));
                Integer updateRule = integer(rows, "UPDATE_RULE");
                if (updateRule == null && dialect == Dialect.ORACLE) {
                    updateRule = DatabaseMetaData.importedKeyNoAction;
                }
                groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new ForeignKeyRow(pair,
                        updateRule, integer(rows, "DELETE_RULE"), integer(rows, "DEFERRABILITY")));
            }
        }

        List<ForeignKey> keys = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            ForeignKeyIdentity key = entry.getKey();
            List<ForeignKeyRow> rows = entry.getValue();
            List<ColumnPair> pairs = rows.stream().map(ForeignKeyRow::pair)
                    .sorted(Comparator.comparing(ColumnPair::sequence, ORDINALS)
                            .thenComparing(ColumnPair::sourceColumn).thenComparing(ColumnPair::targetColumn))
                    .toList();
            Set<Integer> sequences = new HashSet<>();
            boolean ambiguous = pairs.stream().anyMatch(pair -> pair.sequence() == null || pair.sequence() < 1
                    || pair.sequence() > pairs.size() || !sequences.add(pair.sequence()));
            if (key.name() == null) {
                diagnostics.add(table + " has unnamed foreign key metadata for " + key.target());
            }
            if (ambiguous) {
                diagnostics.add(table + " has ambiguous foreign key column sequences for " + key.target());
            }
            keys.add(new ForeignKey(key.name(), key.target(), pairs,
                    ambiguous ? null : rows.get(0).updateRule(), ambiguous ? null : rows.get(0).deleteRule(),
                    ambiguous ? null : rows.get(0).deferrability(), ambiguous));
        }
        keys.sort(Comparator.comparing(ForeignKey::target, TableName.ORDER).thenComparing(ForeignKey::name, NAMES));
        return keys;
    }

    private static TableName tableName(ResultSet rows) throws SQLException {
        return new TableName(rows.getString("TABLE_CAT"), rows.getString("TABLE_SCHEM"), rows.getString("TABLE_NAME"));
    }

    private static Integer integer(ResultSet rows, String column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    private static Boolean flag(ResultSet rows, String column) throws SQLException {
        String value = rows.getString(column);
        if ("YES".equals(value)) {
            return true;
        }
        return "NO".equals(value) ? Boolean.FALSE : null;
    }
}
