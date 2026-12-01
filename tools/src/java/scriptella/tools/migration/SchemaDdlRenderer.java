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

import java.nio.charset.StandardCharsets;
import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static scriptella.tools.migration.PortableSchema.*;

/** Renders reviewable table DDL using only the facts available in a portable schema. */
public final class SchemaDdlRenderer {
    private static final Pattern SIZED_KEY_TYPE = Pattern.compile("(?:VAR)?(CHAR|BINARY)\\(([0-9]+)\\)");

    private final Dialect source;
    private final Dialect target;
    private final boolean postgres;
    private final Set<String> notes = new TreeSet<>();
    private final Map<TableName, Map<String, String>> rendered = new HashMap<>();

    private SchemaDdlRenderer(Dialect source, Dialect target) {
        this.source = source;
        this.target = target;
        postgres = target == Dialect.POSTGRESQL;
    }

    public record Ddl(String sql, List<String> diagnostics) {
    }

    public static Ddl render(PortableSchema schema, Dialect target) {
        if (target != Dialect.POSTGRESQL && target != Dialect.MARIADB) {
            throw new IllegalArgumentException("Use --dialect postgresql or --dialect mariadb for this source.");
        }
        if (schema.tables().isEmpty()) {
            throw new IllegalArgumentException("No tables selected.");
        }
        return new SchemaDdlRenderer(schema.dialect(), target).render(schema);
    }

    private Ddl render(PortableSchema schema) {
        notes.addAll(schema.diagnostics());
        var tables = schema.tables().stream().sorted(Comparator.comparing(Table::name, TableName.ORDER)).toList();
        Map<String, TableName> names = new HashMap<>();
        Map<TableName, Table> selected = new HashMap<>();
        for (Table table : tables) {
            String name = table.name().name();
            // MariaDB table name case sensitivity depends on target server configuration.
            TableName previous = names.putIfAbsent(postgres ? name : name.toLowerCase(Locale.ROOT), table.name());
            if (previous != null) {
                throw new IllegalArgumentException("Colliding target table names for " + previous + " and " + table.name());
            }
            selected.put(table.name(), table);
        }
        StringBuilder body = new StringBuilder();
        for (Table table : tables) {
            appendTable(body, table);
        }
        for (Table table : tables) {
            table.foreignKeys().stream().sorted(Comparator.comparing(ForeignKey::target, TableName.ORDER)
                    .thenComparing(ForeignKey::name, Comparator.nullsFirst(Comparator.naturalOrder()))
                    .thenComparing(key -> key.columns().toString()))
                    .forEach(key -> appendForeignKey(body, table, key, selected.get(key.target())));
        }

        StringBuilder sql = new StringBuilder("-- Scriptella schema DDL for ")
                .append(postgres ? "PostgreSQL" : "MariaDB")
                .append("\n-- Review before applying in the intended target database and schema.\n")
                .append("-- Review indexes, unique and check constraints, collation and other database objects separately.\n");
        for (String note : notes) {
            sql.append("-- Review: ").append(note.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", " ")).append('\n');
        }
        return new Ddl(sql.append('\n').append(body).toString(), List.copyOf(notes));
    }

    private void appendTable(StringBuilder body, Table table) {
        Map<String, String> types = new HashMap<>();
        Set<String> names = new HashSet<>();
        rendered.put(table.name(), types);
        List<String> definitions = new ArrayList<>();
        var columns = table.columns().stream().sorted(Comparator.comparing(Column::ordinal,
                Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(Column::name)).toList();
        for (Column column : columns) {
            String label = table.name() + " column " + column.name();
            String type = type(column.type(), label);
            if (type == null) {
                notes.add(label + " omitted (unsupported type " + column.type().nativeName() + "). Define it manually.");
                continue;
            }
            String name = column.name();
            if (!names.add(postgres ? name : name.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Colliding target column names in " + label);
            }
            types.put(name, type);
            StringBuilder ddl = new StringBuilder(quote(name)).append(' ').append(type);
            if (Boolean.TRUE.equals(column.generated()) && !Boolean.TRUE.equals(column.autoIncrement())) {
                notes.add(label + " emitted as an ordinary column. Review the missing generation expression.");
            } else if (Boolean.TRUE.equals(column.autoIncrement())) {
                if (target == Dialect.MARIADB && source == target && column.type().family() == Family.INTEGER
                        && table.primaryKey() != null && !table.primaryKey().columns().isEmpty()
                        && name.equals(table.primaryKey().columns().get(0))) {
                    ddl.append(" AUTO_INCREMENT");
                    notes.add(label + " uses a fresh AUTO_INCREMENT counter. Review the next value after loading data.");
                } else {
                    notes.add(label + " omitted automatic value generation. Define the intended identity or sequence manually.");
                }
            } else if (column.defaultExpression() != null) {
                String expression = portableDefault(column, type);
                if (expression == null) {
                    notes.add(label + " omitted its source default. Define an equivalent target default manually.");
                } else {
                    ddl.append(" DEFAULT ").append(expression);
                }
            }
            if (Boolean.FALSE.equals(column.nullable())) {
                ddl.append(" NOT NULL");
            } else if (column.nullable() == null) {
                notes.add(label + " emitted as nullable because nullability is unknown. Verify the source constraint.");
            }
            definitions.add(ddl.toString());
        }
        if (types.isEmpty()) {
            throw new IllegalArgumentException(table.name() + " has no renderable columns. Review the source types or exclude the table.");
        }
        if (table.primaryKey() != null) {
            var key = table.primaryKey().columns();
            if (key.isEmpty() || new HashSet<>(key).size() != key.size() || !types.keySet().containsAll(key)
                    || key.stream().anyMatch(column -> !indexable(types.get(column)))) {
                throw new IllegalArgumentException(table.name()
                        + " has a primary key with missing, unsupported or ambiguous columns. Review the source key or exclude the table.");
            }
            reviewKeySize(table.name() + " primary key", key, types);
            definitions.add("PRIMARY KEY (" + identifiers(key) + ")");
        }
        body.append("CREATE TABLE ").append(quote(table.name().name())).append(" (\n    ")
                .append(String.join(",\n    ", definitions)).append("\n)")
                .append(postgres ? ";\n\n" : " ENGINE=InnoDB;\n\n");
    }

    private String portableDefault(Column column, String type) {
        String expression = column.defaultExpression().strip();
        if (source == Dialect.POSTGRESQL && column.type().family() == Family.CHARACTER) {
            expression = expression.replaceFirst("::(?:character varying|character|text)$", "");
        }
        return switch (column.type().family()) {
            case BOOLEAN -> {
                if (expression.matches("(?i:true|false)")) {
                    yield type.equals("SMALLINT") ? (Boolean.parseBoolean(expression) ? "1" : "0") : expression;
                }
                yield expression.matches("[01]") && !type.equals("BOOLEAN") ? expression : null;
            }
            case INTEGER, DECIMAL, FLOATING_POINT -> expression.matches("[+-]?[0-9]+(?:\\.[0-9]+)?") ? expression : null;
            case CHARACTER -> expression.matches("'(?:[^'\\\\\\p{Cntrl}]|'')*'") ? expression : null;
            default -> null;
        };
    }

    private void appendForeignKey(StringBuilder body, Table table, ForeignKey key, Table parent) {
        String label = table.name() + " foreign key " + (key.name() == null ? "(unnamed)" : key.name())
                + " referencing " + key.target();
        if (parent == null) {
            notes.add(label + " omitted (parent outside the selection or missing). Select or create the parent and review the constraint.");
            return;
        }
        var pairs = key.columns().stream().sorted(Comparator.comparing(ColumnPair::sequence,
                Comparator.nullsLast(Comparator.naturalOrder()))).toList();
        Set<String> childColumns = new HashSet<>();
        for (int i = 0; i < pairs.size(); i++) {
            ColumnPair pair = pairs.get(i);
            if (!Integer.valueOf(i + 1).equals(pair.sequence()) || !childColumns.add(pair.sourceColumn())) {
                notes.add(label + " omitted (invalid column sequence). Review the source constraint.");
                return;
            }
        }
        var from = pairs.stream().map(ColumnPair::sourceColumn).toList();
        var to = pairs.stream().map(ColumnPair::targetColumn).toList();
        if (key.ambiguous() || pairs.isEmpty()) {
            notes.add(label + " omitted (ambiguous metadata). Review the source constraint.");
            return;
        }
        Map<String, String> childTypes = rendered.get(table.name());
        Map<String, String> parentTypes = rendered.get(parent.name());
        if (!childTypes.keySet().containsAll(from) || !parentTypes.keySet().containsAll(to)) {
            notes.add(label + " omitted (missing or unsupported column). Review column mappings.");
            return;
        }
        if (parent.primaryKey() == null || !parent.primaryKey().columns().equals(to)) {
            notes.add(label + " omitted (reference does not match the rendered primary key in order). Review parent indexes and key order.");
            return;
        }
        if (pairs.stream().anyMatch(pair -> !childTypes.get(pair.sourceColumn()).equals(parentTypes.get(pair.targetColumn())))) {
            notes.add(label + " omitted (target column types differ). Verify compatibility and add the constraint manually.");
            return;
        }
        String update = action(key.updateRule());
        String delete = action(key.deleteRule());
        if (update == null || delete == null) {
            notes.add(label + " omitted (unsupported or unknown referential action). Review the source constraint.");
            return;
        }
        if (!postgres && ("SET NULL".equals(update) || "SET NULL".equals(delete))
                && hasNonNullableKeyColumn(table, childColumns)) {
            notes.add(label + " omitted (SET NULL requires nullable child columns in MariaDB). "
                    + "Review child nullability or choose a different referential action before adding the constraint.");
            return;
        }
        String deferred = "";
        Integer mode = key.deferrability();
        if (Integer.valueOf(DatabaseMetaData.importedKeyInitiallyDeferred).equals(mode)
                || Integer.valueOf(DatabaseMetaData.importedKeyInitiallyImmediate).equals(mode)) {
            if (!postgres) {
                notes.add(label + " omitted (deferrable constraint). Review whether an immediate constraint is suitable.");
                return;
            }
            deferred = mode == DatabaseMetaData.importedKeyInitiallyDeferred
                    ? " DEFERRABLE INITIALLY DEFERRED" : " DEFERRABLE INITIALLY IMMEDIATE";
        } else if (!Integer.valueOf(DatabaseMetaData.importedKeyNotDeferrable).equals(mode)) {
            notes.add(label + " emitted with default timing. Verify its deferrability.");
        }
        reviewKeySize(label, from, childTypes);
        // Let the target assign constraint names, which have different uniqueness scopes.
        body.append("ALTER TABLE ").append(quote(table.name().name())).append(" ADD FOREIGN KEY (")
                .append(identifiers(from)).append(") REFERENCES ").append(quote(parent.name().name()))
                .append(" (").append(identifiers(to)).append(") ON UPDATE ").append(update)
                .append(" ON DELETE ").append(delete).append(deferred).append(";\n");
    }

    private static boolean hasNonNullableKeyColumn(Table table, Set<String> columns) {
        return (table.primaryKey() != null && table.primaryKey().columns().stream().anyMatch(columns::contains))
                || table.columns().stream().anyMatch(column -> columns.contains(column.name())
                        && Boolean.FALSE.equals(column.nullable()));
    }

    private String action(Integer rule) {
        return switch (rule == null ? -1 : rule) {
            case DatabaseMetaData.importedKeyCascade -> "CASCADE";
            case DatabaseMetaData.importedKeyRestrict -> "RESTRICT";
            case DatabaseMetaData.importedKeySetNull -> "SET NULL";
            case DatabaseMetaData.importedKeyNoAction -> "NO ACTION";
            case DatabaseMetaData.importedKeySetDefault -> postgres ? "SET DEFAULT" : null;
            default -> null;
        };
    }

    private String quote(String name) {
        if (name.isEmpty() || name.codePoints().anyMatch(cp -> Character.isISOControl(cp)
                || (!postgres && cp > 0xffff) || (cp >= 0xd800 && cp <= 0xdfff))
                || (postgres ? name.getBytes(StandardCharsets.UTF_8).length > 63 : name.length() > 64)
                || (!postgres && name.endsWith(" "))) {
            throw new IllegalArgumentException("Identifier requires manual target rendering: " + name);
        }
        String delimiter = postgres ? "\"" : "`";
        return delimiter + name.replace(delimiter, delimiter + delimiter) + delimiter;
    }

    private String identifiers(List<String> columns) {
        return String.join(", ", columns.stream().map(this::quote).toList());
    }

    private void reviewKeySize(String label, List<String> columns, Map<String, String> types) {
        if (postgres) {
            return;
        }
        long bytes = 0;
        for (String column : columns) {
            var match = SIZED_KEY_TYPE.matcher(types.get(column));
            if (match.matches()) {
                // Estimate sized columns using up to four bytes per utf8mb4 character.
                bytes += Long.parseLong(match.group(2)) * ("CHAR".equals(match.group(1)) ? 4 : 1);
            }
        }
        if (bytes > 3072) {
            notes.add(label + " may exceed MariaDB InnoDB index size limits. "
                    + "Review indexed column lengths, target character set and InnoDB settings.");
        }
    }

    private boolean indexable(String type) {
        return !type.equals("JSON") && (postgres || !(type.endsWith("TEXT") || type.endsWith("BLOB")));
    }

    private String type(ColumnType type, String label) {
        int code = type.jdbcCode() == null ? Types.OTHER : type.jdbcCode();
        String nativeName = type.nativeName() == null ? "" : type.nativeName().toLowerCase(Locale.ROOT);
        boolean unsigned = Boolean.TRUE.equals(type.unsigned());
        return switch (type.family()) {
            case BOOLEAN -> source == Dialect.MARIADB || source == Dialect.MYSQL
                    ? (postgres ? review(label, "SMALLINT", "BOOLEAN or TINYINT(1) ambiguity") : "TINYINT(1)")
                    : "BOOLEAN";
            case INTEGER -> {
                String sql = integer(code, nativeName, unsigned);
                yield postgres && unsigned ? review(label, sql, "unsigned range constraints") : sql;
            }
            case DECIMAL -> decimal(type, label, unsigned);
            case FLOATING_POINT -> {
                String sql = code == Types.REAL || nativeName.startsWith("float4") || nativeName.startsWith("float ")
                        || nativeName.equals("float") ? (postgres ? "REAL" : "FLOAT")
                        : (postgres ? "DOUBLE PRECISION" : "DOUBLE");
                yield unsigned ? unsigned(sql, label) : sql;
            }
            case CHARACTER -> character(type, label, code, nativeName);
            case BINARY -> binary(type, label, code, nativeName);
            case DATE -> "DATE";
            case TIME -> {
                String sql = temporal(type, label, "TIME", "");
                yield postgres && source == Dialect.MARIADB
                        ? review(label, sql, "MariaDB TIME durations outside PostgreSQL's time-of-day range") : sql;
            }
            case TIME_WITH_TIME_ZONE -> postgres ? temporal(type, label, "TIME", " WITH TIME ZONE") : null;
            case TIMESTAMP -> {
                String sql = temporal(type, label,
                        postgres || (source == target && nativeName.equals("timestamp")) ? "TIMESTAMP" : "DATETIME", "");
                yield postgres && source == Dialect.MARIADB && nativeName.equals("timestamp")
                        ? review(label, sql, "session time-zone conversion lost when mapping MariaDB TIMESTAMP "
                                + "to PostgreSQL TIMESTAMP WITHOUT TIME ZONE") : sql;
            }
            case TIMESTAMP_WITH_TIME_ZONE -> postgres ? temporal(type, label, "TIMESTAMP", " WITH TIME ZONE")
                    : review(label, temporal(type, label, "DATETIME", ""), "time zone semantics");
            case JSON -> postgres ? ("jsonb".equals(nativeName) ? "JSONB" : "JSON")
                    : review(label, "JSON", "JSON representation and operators");
            case UUID -> "UUID";
            case UNKNOWN -> null;
        };
    }

    private String integer(int code, String nativeName, boolean unsigned) {
        if (!postgres && nativeName.startsWith("mediumint")) {
            return unsigned ? "MEDIUMINT UNSIGNED" : "MEDIUMINT";
        }
        if (postgres && unsigned) {
            return switch (code) {
                case Types.TINYINT -> "SMALLINT";
                case Types.SMALLINT -> "INTEGER";
                case Types.BIGINT -> "NUMERIC(20,0)";
                default -> "BIGINT";
            };
        }
        String sql = switch (code) {
            case Types.TINYINT -> postgres ? "SMALLINT" : "TINYINT";
            case Types.SMALLINT -> "SMALLINT";
            case Types.BIGINT -> "BIGINT";
            default -> "INTEGER";
        };
        return unsigned ? sql + " UNSIGNED" : sql;
    }

    private String unsigned(String sql, String label) {
        return postgres ? review(label, sql, "unsigned range") : sql + " UNSIGNED";
    }

    private String decimal(ColumnType type, String label, boolean unsigned) {
        Integer precision = type.precision();
        Integer scale = type.scale();
        String sql;
        if (postgres && precision != null && precision > 0 && precision <= 1000
                && scale != null && scale >= -1000 && scale <= 1000) {
            sql = "NUMERIC(" + precision + "," + scale + ")";
        } else if (!postgres && precision != null && precision > 0 && precision <= 65
                && scale != null && scale >= 0 && scale <= Math.min(38, precision)) {
            sql = "DECIMAL(" + precision + "," + scale + ")";
        } else if (postgres && source == target && precision == null) {
            sql = "NUMERIC";
        } else {
            sql = review(label, postgres ? "NUMERIC" : "DECIMAL(38,10)", "unbounded or unsupported numeric dimensions");
        }
        return unsigned ? unsigned(sql, label) : sql;
    }

    private String character(ColumnType type, String label, int code, String nativeName) {
        if (Set.of("enum", "set").contains(nativeName)) {
            return review(label, postgres ? "TEXT" : "LONGTEXT", "allowed values");
        }
        if (Set.of("tinytext", "text", "mediumtext", "longtext").contains(nativeName)) {
            if (!postgres && source == target) {
                return nativeName.toUpperCase(Locale.ROOT);
            }
            return nativeName.equals("text") && postgres && source == target ? "TEXT"
                    : review(label, postgres ? "TEXT" : "LONGTEXT", "text size limits");
        }
        Integer length = type.length();
        boolean fixed = code == Types.CHAR || code == Types.NCHAR;
        if (length != null && length > 0 && length <= (postgres ? 10485760 : fixed ? 255 : 16383)) {
            return (fixed ? "CHAR(" : "VARCHAR(") + length + ")";
        }
        if (postgres && source == target && code == Types.VARCHAR && length == null) {
            return "VARCHAR";
        }
        return review(label, postgres ? "TEXT" : "LONGTEXT", "character length and padding");
    }

    private String binary(ColumnType type, String label, int code, String nativeName) {
        if (postgres) {
            return source == target && nativeName.equals("bytea") ? "BYTEA"
                    : review(label, "BYTEA", "binary length and padding");
        }
        if (source == target && Set.of("tinyblob", "blob", "mediumblob", "longblob").contains(nativeName)) {
            return nativeName.toUpperCase(Locale.ROOT);
        }
        Integer length = type.length();
        if (length != null && length > 0 && code == Types.BINARY && length <= 255) {
            return "BINARY(" + length + ")";
        }
        if (length != null && length > 0 && code == Types.VARBINARY && length <= 65532) {
            return "VARBINARY(" + length + ")";
        }
        return review(label, "LONGBLOB", "binary length and padding");
    }

    private String temporal(ColumnType type, String label, String sql, String suffix) {
        Integer precision = type.temporalPrecision();
        if (precision != null && precision >= 0 && precision <= 6) {
            return sql + "(" + precision + ")" + suffix;
        }
        return review(label, sql + suffix, "fractional seconds precision");
    }

    private String review(String label, String sql, String property) {
        notes.add(label + " mapped to " + sql + ". Review " + property + ".");
        return sql;
    }
}
