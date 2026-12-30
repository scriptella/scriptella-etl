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

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** Database facts captured for migration. Null metadata values mean JDBC did not supply the fact. */
public record PortableSchema(Dialect dialect, List<Table> tables, List<String> diagnostics) {
    public PortableSchema {
        Objects.requireNonNull(dialect);
        tables = List.copyOf(tables);
        diagnostics = List.copyOf(diagnostics);
    }

    public enum Dialect {
        POSTGRESQL, MARIADB, MYSQL, H2, ORACLE, GENERIC
    }

    public record TableName(String catalog, String schema, String name) {
        static final Comparator<TableName> ORDER = Comparator
                .comparing(TableName::catalog, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(TableName::schema, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(TableName::name);

        public TableName {
            Objects.requireNonNull(name);
        }
    }

    public record Table(TableName name, List<Column> columns, PrimaryKey primaryKey,
                        List<ForeignKey> foreignKeys, List<UniqueKey> uniqueKeys) {
        public Table(TableName name, List<Column> columns, PrimaryKey primaryKey, List<ForeignKey> foreignKeys) {
            this(name, columns, primaryKey, foreignKeys, List.of());
        }

        public Table {
            Objects.requireNonNull(name);
            columns = List.copyOf(columns);
            foreignKeys = List.copyOf(foreignKeys);
            uniqueKeys = List.copyOf(uniqueKeys);
        }
    }

    /** The default expression, when present, is SQL in the source dialect. */
    public record Column(String name, Integer ordinal, ColumnType type, Boolean nullable,
                         String defaultExpression, Boolean autoIncrement, Boolean generated) {
        public Column {
            Objects.requireNonNull(name);
            Objects.requireNonNull(type);
        }
    }

    public enum Family {
        BOOLEAN, INTEGER, DECIMAL, FLOATING_POINT, CHARACTER, BINARY, DATE, TIME, TIME_WITH_TIME_ZONE,
        TIMESTAMP, TIMESTAMP_WITH_TIME_ZONE, JSON, UUID, UNKNOWN
    }

    public record ColumnType(Family family, String nativeName, Integer jdbcCode, Integer columnSize,
                             Integer decimalDigits, Integer length, Integer precision, Integer scale,
                             Integer temporalPrecision, Boolean unsigned) {
        public ColumnType {
            Objects.requireNonNull(family);
        }
    }

    /** Ordinary, unconditional uniqueness over whole columns in source key order. */
    public record UniqueKey(String name, List<String> columns) {
        public UniqueKey {
            Objects.requireNonNull(name);
            columns = List.copyOf(columns);
        }
    }

    public record PrimaryKey(String name, List<String> columns) {
        public PrimaryKey {
            columns = List.copyOf(columns);
        }
    }

    /**
     * An ambiguous key retains the JDBC rows, including their sequence numbers,
     * but callers cannot assume those rows describe a single constraint.
     */
    public record ForeignKey(String name, TableName target, List<ColumnPair> columns,
                             Integer updateRule, Integer deleteRule, Integer deferrability, boolean ambiguous) {
        public ForeignKey {
            Objects.requireNonNull(target);
            columns = List.copyOf(columns);
        }
    }

    public record ColumnPair(Integer sequence, String sourceColumn, String targetColumn) {
        public ColumnPair {
            Objects.requireNonNull(sourceColumn);
            Objects.requireNonNull(targetColumn);
        }
    }
}
