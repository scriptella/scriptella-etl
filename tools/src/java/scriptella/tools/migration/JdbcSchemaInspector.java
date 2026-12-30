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
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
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

    private static final String DEFAULT_REVIEW = " has a source SQL default requiring review for other dialects";

    private final Connection connection;
    private final DatabaseMetaData metadata;
    private final Dialect dialect;
    private final String productName;
    private final String escape;
    private final List<String> diagnostics = new ArrayList<>();
    private final Map<TableName, List<String>> tableDiagnostics = new LinkedHashMap<>();

    private JdbcSchemaInspector(Connection connection) throws SQLException {
        this.connection = connection;
        this.metadata = connection.getMetaData();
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
    public record Inspection(PortableSchema schema, String productName, List<String> unmatchedIncludes,
                             Map<TableName, List<String>> tableDiagnostics) {
        /** Metadata reviews relevant to an ETL load. SQL default translation is a DDL concern. */
        public List<String> migrationDiagnostics(Set<TableName> relevantTables) {
            return tableDiagnostics.entrySet().stream().filter(entry -> relevantTables.contains(entry.getKey()))
                    .flatMap(entry -> entry.getValue().stream())
                    .filter(note -> !note.endsWith(DEFAULT_REVIEW))
                    .toList();
        }

    }

    public static Inspection inspectWithProduct(Connection connection, String catalog, String schema,
                                                Set<String> includes, Set<String> excludes) throws SQLException {
        Set<String> included = tableFilter(includes);
        Set<String> excluded = tableFilter(excludes);
        var inspector = new JdbcSchemaInspector(connection);
        return inspector.inspect(catalog, schema, included, excluded);
    }

    private static Set<String> tableFilter(Set<String> names) {
        Set<String> result = Set.copyOf(names);
        if (result.contains("")) {
            throw new IllegalArgumentException("Table filters must be nonempty literal names");
        }
        return result;
    }

    private Inspection inspect(String catalog, String schema, Set<String> includes, Set<String> excludes)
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
        List<String> unmatchedNotes = unmatched.stream()
                .map(name -> "Included table not found in the selected scope: " + name).toList();
        diagnostics.addAll(unmatchedNotes);

        List<Table> tables = new ArrayList<>();
        for (TableName table : selected) {
            int firstNote = diagnostics.size();
            List<Column> columns = columns(table);
            PrimaryKey primaryKey = primaryKey(table);
            List<ForeignKey> foreignKeys = foreignKeys(table);
            for (ForeignKey key : foreignKeys) {
                if (!selected.contains(key.target())) {
                    diagnostics.add(table + " references a table outside the selection: " + key.target());
                }
            }
            if (firstNote < diagnostics.size()) {
                tableDiagnostics.put(table, List.copyOf(diagnostics.subList(firstNote, diagnostics.size())));
            }
            // Unique key omissions concern DDL only. Keep them out of ETL load diagnostics.
            List<UniqueKey> uniqueKeys = dialect == Dialect.MYSQL ? mysqlUniqueKeys(table, columns) : List.of();
            tables.add(new Table(table, columns, primaryKey, foreignKeys, uniqueKeys));
        }
        return new Inspection(new PortableSchema(dialect, tables, diagnostics), productName, unmatchedNotes,
                java.util.Collections.unmodifiableMap(tableDiagnostics));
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
        Map<String, MySqlColumn> serverColumns = dialect == Dialect.MYSQL || dialect == Dialect.MARIADB
                ? mysqlColumns(table) : Map.of();
        try (ResultSet rows = metadata.getColumns(table.catalog(), pattern(table.schema()), pattern(table.name()), null)) {
            while (rows.next()) {
                if (!table.equals(tableName(rows))) {
                    continue;
                }
                String name = rows.getString("COLUMN_NAME");
                MySqlColumn server = serverColumns.get(name);
                Integer digits = integer(rows, "DECIMAL_DIGITS");
                ColumnType type = JdbcTypes.normalize(dialect, rows.getString("TYPE_NAME"),
                        integer(rows, "DATA_TYPE"), integer(rows, "COLUMN_SIZE"), digits);
                if (server != null && type.temporalPrecision() == null && server.temporalPrecision() != null
                        && (type.family() == Family.TIME || type.family() == Family.TIMESTAMP)) {
                    type = new ColumnType(type.family(), type.nativeName(), type.jdbcCode(), type.columnSize(),
                            type.decimalDigits(), type.length(), type.precision(), type.scale(),
                            server.temporalPrecision(), type.unsigned());
                }
                int nullableCode = rows.getInt("NULLABLE");
                Boolean nullable = rows.wasNull() ? null : switch (nullableCode) {
                    case DatabaseMetaData.columnNullable -> true;
                    case DatabaseMetaData.columnNoNulls -> false;
                    default -> null;
                };
                String defaultExpression = rows.getString("COLUMN_DEF");
                Boolean generated = flag(rows, "IS_GENERATEDCOLUMN");
                if (dialect == Dialect.MYSQL && server != null) {
                    generated = server.generated();
                    defaultExpression = server.defaultExpression(type.family());
                }
                columns.add(new Column(name, integer(rows, "ORDINAL_POSITION"), type, nullable, defaultExpression,
                        flag(rows, "IS_AUTOINCREMENT"), generated));
            }
        }
        columns.sort(Comparator.comparing(Column::ordinal, ORDINALS).thenComparing(Column::name));
        for (Column column : columns) {
            String label = table + " column " + column.name();
            if (!serverColumns.isEmpty() && !serverColumns.containsKey(column.name())) {
                diagnostics.add(label + " is missing from INFORMATION_SCHEMA.COLUMNS. "
                        + "Using JDBC metadata. Review column metadata before migration.");
            }
            if (column.type().family() == Family.UNKNOWN) {
                diagnostics.add(label + " has an unmapped JDBC type: " + column.type().nativeName());
            }
            if (column.defaultExpression() != null) {
                diagnostics.add(label + DEFAULT_REVIEW);
            }
            if ((dialect == Dialect.MARIADB || dialect == Dialect.MYSQL)
                    && (column.type().family() == Family.BOOLEAN || Integer.valueOf(java.sql.Types.BIT)
                    .equals(column.type().jdbcCode()))) {
                diagnostics.add(label + " may represent BOOLEAN or TINYINT(1) in JDBC metadata");
            }
        }
        return columns;
    }

    private record MySqlColumn(Integer temporalPrecision, String defaultValue, boolean expressionDefault,
                               boolean generated) {
        String defaultExpression(Family family) {
            if (defaultValue == null) {
                return null;
            }
            if (expressionDefault && family == Family.CHARACTER) {
                // Keep expressions out of the portable string-literal whitelist.
                return "(" + defaultValue + ")";
            }
            if (!expressionDefault && family == Family.CHARACTER) {
                return "'" + defaultValue.replace("'", "''") + "'";
            }
            return defaultValue;
        }
    }

    private static String mysqlDatabase(TableName table) {
        return table.catalog() == null || table.catalog().isEmpty() ? table.schema() : table.catalog();
    }

    private record IndexPart(int position, String column, String problem) {
    }

    // JDBC getIndexInfo cannot rule out prefix keys. MySQL has no filtered indexes.
    private List<UniqueKey> mysqlUniqueKeys(TableName table, List<Column> columns) throws SQLException {
        String database = mysqlDatabase(table);
        if (database == null || database.isEmpty()) {
            diagnostics.add(table + " unique keys omitted (unknown MySQL database).");
            return List.of();
        }
        Map<String, List<IndexPart>> indexes = new LinkedHashMap<>();
        try (var query = connection.prepareStatement("""
                SELECT TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME, SUB_PART, INDEX_TYPE, EXPRESSION
                FROM INFORMATION_SCHEMA.STATISTICS
                WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND NON_UNIQUE = 0
                ORDER BY INDEX_NAME, SEQ_IN_INDEX
                """)) {
            query.setString(1, database);
            query.setString(2, table.name());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String name = rows.getString("INDEX_NAME");
                    if (!database.equals(rows.getString("TABLE_SCHEMA"))
                            || !table.name().equals(rows.getString("TABLE_NAME")) || "PRIMARY".equals(name)) {
                        continue;
                    }
                    String problem = null;
                    if (rows.getString("EXPRESSION") != null) {
                        problem = "expression index";
                    } else if (integer(rows, "SUB_PART") != null) {
                        problem = "prefix index";
                    } else if (!"BTREE".equalsIgnoreCase(rows.getString("INDEX_TYPE"))) {
                        problem = "unsupported index type";
                    }
                    indexes.computeIfAbsent(name, ignored -> new ArrayList<>()).add(
                            new IndexPart(rows.getInt("SEQ_IN_INDEX"), rows.getString("COLUMN_NAME"), problem));
                }
            }
        } catch (SQLException e) {
            if (!catalogMetadataUnavailable(e)) {
                throw e;
            }
            diagnostics.add(table + " unique keys omitted (INFORMATION_SCHEMA.STATISTICS unavailable or unsupported).");
            return List.of();
        }
        List<UniqueKey> result = new ArrayList<>();
        for (var index : indexes.entrySet()) {
            String name = index.getKey();
            List<String> key = new ArrayList<>();
            String problem = null;
            for (IndexPart part : index.getValue()) {
                if (part.problem() != null) {
                    problem = part.problem();
                    break;
                }
                if (name == null || name.isEmpty() || part.position() != key.size() + 1 || key.contains(part.column())
                        || columns.stream().noneMatch(column -> column.name().equals(part.column()))) {
                    problem = "ambiguous index metadata";
                    break;
                }
                key.add(part.column());
            }
            if (problem == null) {
                result.add(new UniqueKey(name, key));
            } else {
                diagnostics.add(table + " unique key " + name + " omitted (" + problem + ").");
            }
        }
        return result;
    }

    private Map<String, MySqlColumn> mysqlColumns(TableName table) throws SQLException {
        String database = mysqlDatabase(table);
        if (database == null || database.isEmpty()) {
            reviewJdbcColumnMetadata(table, "JDBC reported no database name for the catalog lookup.");
            return Map.of();
        }
        Map<String, MySqlColumn> columns = new LinkedHashMap<>();
        try (var query = connection.prepareStatement("""
                SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, DATETIME_PRECISION, COLUMN_DEFAULT, EXTRA,
                       GENERATION_EXPRESSION
                FROM INFORMATION_SCHEMA.COLUMNS
                WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?
                """)) {
            query.setString(1, database);
            query.setString(2, table.name());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (!database.equals(rows.getString("TABLE_SCHEMA"))
                            || !table.name().equals(rows.getString("TABLE_NAME"))) {
                        continue;
                    }
                    String expression = rows.getString("GENERATION_EXPRESSION");
                    columns.put(rows.getString("COLUMN_NAME"), new MySqlColumn(
                            integer(rows, "DATETIME_PRECISION"), rows.getString("COLUMN_DEFAULT"),
                            lowerCase(rows.getString("EXTRA")).contains("default_generated"),
                            expression != null && !expression.isEmpty()));
                }
            }
        } catch (SQLException e) {
            if (!catalogMetadataUnavailable(e)) {
                throw e;
            }
            reviewJdbcColumnMetadata(table, "The INFORMATION_SCHEMA.COLUMNS lookup is unavailable or unsupported.");
            return Map.of();
        }
        if (columns.isEmpty()) {
            reviewJdbcColumnMetadata(table, "INFORMATION_SCHEMA.COLUMNS returned no matching column rows.");
        }
        return columns;
    }

    private void reviewJdbcColumnMetadata(TableName table, String reason) {
        String fields = dialect == Dialect.MYSQL ? "temporal precision, defaults and generated columns"
                : "temporal precision";
        diagnostics.add(table + ". " + reason + " Using JDBC column metadata. Review " + fields
                + " before migration.");
    }

    private static boolean catalogMetadataUnavailable(SQLException failure) {
        for (Throwable cause : failure) {
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (sql instanceof SQLNonTransientConnectionException || sql instanceof SQLTransientConnectionException
                        || sql instanceof SQLRecoverableException || (state != null && state.startsWith("08"))
                        || sql.getSuppressed().length != 0) {
                    return false;
                }
            }
        }
        String state = failure.getSQLState();
        if (failure instanceof SQLFeatureNotSupportedException || (state != null && state.startsWith("0A"))) {
            return true;
        }
        if ("42S02".equals(state) || "42S22".equals(state) || "42501".equals(state)) {
            return true;
        }
        // MySQL and MariaDB can report access denials with a generic SQL state.
        return switch (failure.getErrorCode()) {
            case 1044, 1142, 1143, 1227 -> true;
            default -> false;
        };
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
