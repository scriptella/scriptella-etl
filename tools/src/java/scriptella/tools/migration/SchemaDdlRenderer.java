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

import java.sql.DatabaseMetaData;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static scriptella.tools.migration.PortableSchema.*;

/** Renders reviewable table DDL using only the facts available in a portable schema. */
public final class SchemaDdlRenderer {
    private final Dialect source;
    private final DdlDialect target;
    private final Set<String> notes = new TreeSet<>();
    private final Map<TableName, Map<String, String>> rendered = new HashMap<>();

    private SchemaDdlRenderer(Dialect source, DdlDialect target) {
        this.source = source;
        this.target = target;
    }

    public record Ddl(String sql, List<String> diagnostics) {
    }

    public static Ddl render(PortableSchema schema, Dialect target) {
        if (target == null) {
            throw new IllegalArgumentException("Choose --dialect postgresql, mariadb, mysql, h2, or oracle for this source.");
        }
        DdlDialect renderer = switch (target) {
            case POSTGRESQL -> new PostgreSqlDdlDialect();
            case MARIADB, MYSQL -> new MySqlFamilyDdlDialect(target);
            case H2 -> new H2DdlDialect();
            case ORACLE -> new OracleDdlDialect();
            default -> throw new IllegalArgumentException("Choose --dialect postgresql, mariadb, mysql, h2, or oracle for this source.");
        };
        if (schema.tables().isEmpty()) {
            throw new IllegalArgumentException("No tables selected.");
        }
        return new SchemaDdlRenderer(schema.dialect(), renderer).render(schema);
    }

    private Ddl render(PortableSchema schema) {
        notes.addAll(schema.diagnostics());
        if ((source == Dialect.H2 && !(target instanceof H2DdlDialect))
                || (target instanceof H2DdlDialect && source != Dialect.H2 && source != Dialect.GENERIC)) {
            notes.add(H2DdlDialect.CROSS_ENGINE_REVIEW);
        }
        var tables = schema.tables().stream().sorted(Comparator.comparing(Table::name, TableName.ORDER)).toList();
        Map<String, TableName> names = new HashMap<>();
        Map<TableName, Table> selected = new HashMap<>();
        for (Table table : tables) {
            String name = table.name().name();
            TableName previous = names.putIfAbsent(target.collisionKey(name), table.name());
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
                .append(target.displayName())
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
            String type = target.type(source, column.type(), label, notes::add);
            if (type == null) {
                notes.add(label + " omitted (unsupported type " + column.type().nativeName() + "). Define it manually.");
                continue;
            }
            String name = column.name();
            if (!names.add(target.collisionKey(name))) {
                throw new IllegalArgumentException("Colliding target column names in " + label);
            }
            types.put(name, type);
            StringBuilder ddl = new StringBuilder(target.quote(name)).append(' ').append(type);
            if (Boolean.TRUE.equals(column.generated()) && !Boolean.TRUE.equals(column.autoIncrement())) {
                notes.add(label + " emitted as an ordinary column. Review the missing generation expression.");
            } else if (Boolean.TRUE.equals(column.autoIncrement())) {
                String identity = target.identity(source, table, column, label, notes::add);
                if (identity != null) {
                    ddl.append(identity);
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
        Set<String> primaryColumns = Set.of();
        if (table.primaryKey() != null) {
            var key = table.primaryKey().columns();
            primaryColumns = new HashSet<>(key);
            if (key.isEmpty() || primaryColumns.size() != key.size() || !types.keySet().containsAll(key)
                    || key.stream().anyMatch(column -> !target.indexable(types.get(column)))) {
                throw new IllegalArgumentException(table.name()
                        + " has a primary key with missing, unsupported or ambiguous columns. Review the source key or exclude the table.");
            }
            target.reviewKeySize(table.name() + " primary key", key, types, notes::add);
            definitions.add("PRIMARY KEY (" + identifiers(key) + ")");
        }
        for (UniqueKey unique : table.uniqueKeys()) {
            String label = table.name() + " unique key " + unique.name();
            List<String> key = unique.columns();
            Set<String> uniqueColumns = new HashSet<>(key);
            if (source != Dialect.MYSQL || !(target instanceof PostgreSqlDdlDialect)) {
                notes.add(label + " omitted (unsupported dialect pair).");
            } else if (key.isEmpty() || uniqueColumns.size() != key.size() || !types.keySet().containsAll(key)
                    || key.stream().anyMatch(column -> !target.indexable(types.get(column)))
                    || columns.stream().anyMatch(column -> Boolean.TRUE.equals(column.generated())
                            && uniqueColumns.contains(column.name()))) {
                notes.add(label + " omitted (missing, generated, unsupported or ambiguous columns).");
            } else if (primaryColumns.equals(uniqueColumns)) {
                notes.add(label + " omitted (duplicates primary key).");
            } else {
                definitions.add("UNIQUE (" + identifiers(key) + ")");
                notes.add(label + " on " + key + ": review collation, case sensitivity and NULL semantics."
                        + " PostgreSQL allows multiple NULLs by default.");
            }
        }
        body.append("CREATE TABLE ").append(target.quote(table.name().name())).append(" (\n    ")
                .append(String.join(",\n    ", definitions)).append("\n)")
                .append(target.tableSuffix()).append(";\n\n");
    }

    private String portableDefault(Column column, String type) {
        String expression = column.defaultExpression().strip();
        if (source == Dialect.POSTGRESQL && column.type().family() == Family.CHARACTER) {
            expression = expression.replaceFirst("::(?:character varying|character|text)$", "");
        }
        if (source == Dialect.POSTGRESQL && target instanceof OracleDdlDialect
                && column.type().family() == Family.DECIMAL) {
            expression = expression.replaceFirst("^'([+-]?[0-9]+(?:\\.[0-9]+)?)'::numeric$", "$1");
        }
        return switch (column.type().family()) {
            case BOOLEAN -> {
                if (expression.matches("(?i:true|false)")) {
                    yield type.equals("SMALLINT") ? (Boolean.parseBoolean(expression) ? "1" : "0") : expression;
                }
                yield expression.matches("[01]") && !type.equals("BOOLEAN") ? expression : null;
            }
            case INTEGER, DECIMAL, FLOATING_POINT -> expression.matches("[+-]?[0-9]+(?:\\.[0-9]+)?") ? expression : null;
            case CHARACTER -> target instanceof MySqlFamilyDdlDialect family && !family.supportsLiteralDefault(type)
                    ? null : expression.matches("'(?:[^'\\\\\\p{Cntrl}]|'')*'") ? expression : null;
            case TIMESTAMP -> target instanceof MySqlFamilyDdlDialect && source == Dialect.MYSQL
                    ? currentTimestampDefault(expression, column.type().temporalPrecision()) : null;
            default -> null;
        };
    }

    private static String currentTimestampDefault(String expression, Integer precision) {
        if (precision == null || precision < 0 || precision > 6) {
            return null;
        }
        String withPrecision = "CURRENT_TIMESTAMP(" + precision + ")";
        if (expression.equalsIgnoreCase(withPrecision)) {
            return withPrecision;
        }
        return precision == 0 && (expression.equalsIgnoreCase("CURRENT_TIMESTAMP")
                || expression.equalsIgnoreCase("CURRENT_TIMESTAMP()")) ? "CURRENT_TIMESTAMP" : null;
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
        String issue = target.foreignKeyIssue(update, delete, hasNonNullableKeyColumn(table, childColumns));
        if (issue != null) {
            notes.add(label + issue);
            return;
        }
        String deferred = "";
        Integer mode = key.deferrability();
        if (Integer.valueOf(DatabaseMetaData.importedKeyInitiallyDeferred).equals(mode)
                || Integer.valueOf(DatabaseMetaData.importedKeyInitiallyImmediate).equals(mode)) {
            if (!target.supportsDeferrable()) {
                notes.add(label + " omitted (deferrable constraint). Review whether an immediate constraint is suitable.");
                return;
            }
            deferred = mode == DatabaseMetaData.importedKeyInitiallyDeferred
                    ? " DEFERRABLE INITIALLY DEFERRED" : " DEFERRABLE INITIALLY IMMEDIATE";
        } else if (!Integer.valueOf(DatabaseMetaData.importedKeyNotDeferrable).equals(mode)) {
            notes.add(label + " emitted with default timing. Verify its deferrability.");
        }
        target.reviewKeySize(label, from, childTypes, notes::add);
        // Let the target assign constraint names, which have different uniqueness scopes.
        body.append("ALTER TABLE ").append(target.quote(table.name().name())).append(" ADD FOREIGN KEY (")
                .append(identifiers(from)).append(") REFERENCES ").append(target.quote(parent.name().name()))
                .append(" (").append(identifiers(to)).append(')').append(target.foreignKeyActions(update, delete))
                .append(deferred).append(";\n");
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
            case DatabaseMetaData.importedKeySetDefault -> target.supportsSetDefault() ? "SET DEFAULT" : null;
            default -> null;
        };
    }

    private String identifiers(List<String> columns) {
        return String.join(", ", columns.stream().map(target::quote).toList());
    }
}
