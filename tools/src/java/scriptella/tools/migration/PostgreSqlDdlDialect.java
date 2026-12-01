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
import java.sql.Types;
import java.util.Set;
import java.util.function.Consumer;

import static scriptella.tools.migration.DdlDialect.*;
import static scriptella.tools.migration.PortableSchema.*;

final class PostgreSqlDdlDialect implements DdlDialect {
    @Override
    public String displayName() {
        return "PostgreSQL";
    }

    @Override
    public String quote(String name) {
        return DdlDialect.quote(name, "\"", name.getBytes(StandardCharsets.UTF_8).length > 63);
    }

    @Override
    public boolean supportsSetDefault() {
        return true;
    }

    @Override
    public boolean supportsDeferrable() {
        return true;
    }

    @Override
    public String type(Dialect source, ColumnType type, String label, Consumer<String> notes) {
        int code = jdbcCode(type);
        String nativeName = nativeName(type);
        boolean unsigned = Boolean.TRUE.equals(type.unsigned());
        if (source == Dialect.MYSQL && nativeName.equals("year")) {
            return null;
        }
        String mysqlFamily = source == Dialect.MYSQL ? "MySQL" : "MariaDB";
        return switch (type.family()) {
            case BOOLEAN -> source == Dialect.MARIADB || source == Dialect.MYSQL
                    ? review(label, "SMALLINT", "BOOLEAN or TINYINT(1) ambiguity", notes) : "BOOLEAN";
            case INTEGER -> unsigned
                    ? review(label, unsignedInteger(code), "unsigned range constraints", notes)
                    : integer(code, "SMALLINT");
            case DECIMAL -> reviewUnsigned(decimal(source, type, label, notes), unsigned, label, notes);
            case FLOATING_POINT -> reviewUnsigned(isSinglePrecision(code, nativeName) ? "REAL" : "DOUBLE PRECISION",
                    unsigned, label, notes);
            case CHARACTER -> character(source, type, label, code, nativeName, notes);
            case BINARY -> source == Dialect.POSTGRESQL && nativeName.equals("bytea") ? "BYTEA"
                    : review(label, "BYTEA", "binary length and padding", notes);
            case DATE -> "DATE";
            case TIME -> {
                String sql = temporal(type, label, "TIME", "", notes);
                yield source == Dialect.MARIADB || source == Dialect.MYSQL
                        ? review(label, sql, mysqlFamily + " TIME durations outside PostgreSQL's time-of-day range", notes) : sql;
            }
            case TIME_WITH_TIME_ZONE -> temporal(type, label, "TIME", " WITH TIME ZONE", notes);
            case TIMESTAMP -> {
                String sql = temporal(type, label, "TIMESTAMP", "", notes);
                yield (source == Dialect.MARIADB || source == Dialect.MYSQL) && nativeName.equals("timestamp")
                        ? review(label, sql, "session time-zone conversion lost when mapping " + mysqlFamily + " TIMESTAMP "
                                + "to PostgreSQL TIMESTAMP WITHOUT TIME ZONE", notes) : sql;
            }
            case TIMESTAMP_WITH_TIME_ZONE -> temporal(type, label, "TIMESTAMP", " WITH TIME ZONE", notes);
            case JSON -> source == Dialect.MYSQL ? review(label, "JSON", "JSON representation and operators", notes)
                    : nativeName.equals("jsonb") ? "JSONB" : "JSON";
            case UUID -> "UUID";
            case UNKNOWN -> null;
        };
    }

    private static String unsignedInteger(int code) {
        return switch (code) {
            case Types.TINYINT -> "SMALLINT";
            case Types.SMALLINT -> "INTEGER";
            case Types.BIGINT -> "NUMERIC(20,0)";
            default -> "BIGINT";
        };
    }

    private static String reviewUnsigned(String sql, boolean unsigned, String label, Consumer<String> notes) {
        return unsigned ? review(label, sql, "unsigned range", notes) : sql;
    }

    private static String decimal(Dialect source, ColumnType type, String label, Consumer<String> notes) {
        Integer precision = type.precision();
        Integer scale = type.scale();
        if (precision != null && precision > 0 && precision <= 1000
                && scale != null && scale >= -1000 && scale <= 1000) {
            return "NUMERIC(" + precision + "," + scale + ")";
        }
        return source == Dialect.POSTGRESQL && precision == null ? "NUMERIC"
                : review(label, "NUMERIC", "unbounded or unsupported numeric dimensions", notes);
    }

    private static String character(Dialect source, ColumnType type, String label, int code, String nativeName,
                                    Consumer<String> notes) {
        if (Set.of("enum", "set").contains(nativeName)) {
            return review(label, "TEXT", "allowed values", notes);
        }
        if (Set.of("tinytext", "text", "mediumtext", "longtext").contains(nativeName)) {
            return nativeName.equals("text") && source == Dialect.POSTGRESQL ? "TEXT"
                    : review(label, "TEXT", "text size limits", notes);
        }
        String sized = sizedCharacter(type, code, 10485760, 10485760);
        if (sized != null) {
            return sized;
        }
        return source == Dialect.POSTGRESQL && code == Types.VARCHAR && type.length() == null ? "VARCHAR"
                : review(label, "TEXT", "character length and padding", notes);
    }
}
