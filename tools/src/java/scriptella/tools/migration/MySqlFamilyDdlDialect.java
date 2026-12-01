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

import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static scriptella.tools.migration.DdlDialect.*;
import static scriptella.tools.migration.PortableSchema.*;

final class MySqlFamilyDdlDialect implements DdlDialect {
    private static final Pattern SIZED_KEY_TYPE = Pattern.compile("(?:VAR)?(CHAR|BINARY)\\(([0-9]+)\\)");

    private final boolean mysql;

    MySqlFamilyDdlDialect(Dialect target) {
        mysql = target == Dialect.MYSQL;
    }

    @Override
    public String displayName() {
        return mysql ? "MySQL" : "MariaDB";
    }

    @Override
    public String quote(String name) {
        return DdlDialect.quote(name, "`",
                name.length() > 64 || name.endsWith(" ") || name.codePoints().anyMatch(cp -> cp > 0xffff));
    }

    @Override
    public String collisionKey(String name) {
        // Table name case sensitivity depends on target server configuration.
        return name.toLowerCase(Locale.ROOT);
    }

    @Override
    public String tableSuffix() {
        return " ENGINE=InnoDB";
    }

    @Override
    public String identity(Dialect source, Table table, Column column, String label, Consumer<String> notes) {
        if ((mysql || source == Dialect.MARIADB) && column.type().family() == Family.INTEGER
                && table.primaryKey() != null && !table.primaryKey().columns().isEmpty()
                && column.name().equals(table.primaryKey().columns().get(0))) {
            notes.accept(label + " uses a fresh AUTO_INCREMENT counter. Review the next value after loading data.");
            return " AUTO_INCREMENT";
        }
        return null;
    }

    boolean supportsLiteralDefault(String type) {
        // MySQL requires an expression form for defaults on these large-value types.
        return !mysql || !(type.endsWith("TEXT") || type.endsWith("BLOB") || type.equals("JSON"));
    }

    @Override
    public boolean indexable(String type) {
        return DdlDialect.super.indexable(type) && !(type.endsWith("TEXT") || type.endsWith("BLOB"));
    }

    @Override
    public void reviewKeySize(String label, List<String> columns, Map<String, String> types, Consumer<String> notes) {
        long bytes = 0;
        for (String column : columns) {
            var match = SIZED_KEY_TYPE.matcher(types.get(column));
            if (match.matches()) {
                // Estimate sized columns using up to four bytes per utf8mb4 character.
                bytes += Long.parseLong(match.group(2)) * ("CHAR".equals(match.group(1)) ? 4 : 1);
            }
        }
        if (bytes > 3072) {
            notes.accept(label + " may exceed " + displayName() + " InnoDB index size limits. "
                    + "Review indexed column lengths, target character set and InnoDB settings.");
        }
    }

    @Override
    public String foreignKeyIssue(String update, String delete, boolean hasNonNullableColumn) {
        return hasNonNullableColumn && ("SET NULL".equals(update) || "SET NULL".equals(delete))
                ? " omitted (SET NULL requires nullable child columns in " + displayName() + "). "
                        + "Review child nullability or choose a different referential action before adding the constraint."
                : null;
    }

    @Override
    public String type(Dialect source, ColumnType type, String label, Consumer<String> notes) {
        int code = jdbcCode(type);
        String nativeName = nativeName(type);
        boolean unsigned = Boolean.TRUE.equals(type.unsigned());
        if (source == Dialect.MYSQL && nativeName.equals("year")) {
            return null;
        }
        return switch (type.family()) {
            case BOOLEAN -> source == Dialect.MARIADB || source == Dialect.MYSQL ? "TINYINT(1)" : "BOOLEAN";
            case INTEGER -> withUnsigned(nativeName.startsWith("mediumint") ? "MEDIUMINT" : integer(code, "TINYINT"),
                    unsigned);
            case DECIMAL -> withUnsigned(decimal(type, label, notes, mysql ? 30 : 38), unsigned);
            case FLOATING_POINT -> withUnsigned(isSinglePrecision(code, nativeName) ? "FLOAT" : "DOUBLE", unsigned);
            case CHARACTER -> character(source, type, label, code, nativeName, notes);
            case BINARY -> binary(source, type, label, code, nativeName, notes);
            case DATE -> "DATE";
            case TIME -> temporal(type, label, "TIME", "", notes);
            case TIME_WITH_TIME_ZONE, UNKNOWN -> null;
            case TIMESTAMP -> temporal(type, label,
                    (source == Dialect.MARIADB || source == Dialect.MYSQL) && nativeName.equals("timestamp") ? "TIMESTAMP" : "DATETIME", "", notes);
            case TIMESTAMP_WITH_TIME_ZONE ->
                    review(label, temporal(type, label, "DATETIME", "", notes), "time zone semantics", notes);
            case JSON -> review(label, "JSON", "JSON representation and operators", notes);
            case UUID -> mysql ? null : "UUID";
        };
    }

    private static String withUnsigned(String sql, boolean unsigned) {
        return unsigned ? sql + " UNSIGNED" : sql;
    }

    private static String decimal(ColumnType type, String label, Consumer<String> notes, int maxScale) {
        Integer precision = type.precision();
        Integer scale = type.scale();
        if (precision != null && precision > 0 && precision <= 65
                && scale != null && scale >= 0 && scale <= Math.min(maxScale, precision)) {
            return "DECIMAL(" + precision + "," + scale + ")";
        }
        return review(label, "DECIMAL(38,10)", "unbounded or unsupported numeric dimensions", notes);
    }

    private static String character(Dialect source, ColumnType type, String label, int code, String nativeName,
                                    Consumer<String> notes) {
        if (Set.of("enum", "set").contains(nativeName)) {
            return review(label, "LONGTEXT", "allowed values", notes);
        }
        if (Set.of("tinytext", "text", "mediumtext", "longtext").contains(nativeName)) {
            return (source == Dialect.MARIADB || source == Dialect.MYSQL) ? nativeName.toUpperCase(Locale.ROOT)
                    : review(label, "LONGTEXT", "text size limits", notes);
        }
        String sized = sizedCharacter(type, code, 255, 16383);
        return sized == null ? review(label, "LONGTEXT", "character length and padding", notes) : sized;
    }

    private static String binary(Dialect source, ColumnType type, String label, int code, String nativeName,
                                 Consumer<String> notes) {
        if ((source == Dialect.MARIADB || source == Dialect.MYSQL) && Set.of("tinyblob", "blob", "mediumblob", "longblob").contains(nativeName)) {
            return nativeName.toUpperCase(Locale.ROOT);
        }
        Integer length = type.length();
        if (length != null && length > 0 && code == Types.BINARY && length <= 255) {
            return "BINARY(" + length + ")";
        }
        if (length != null && length > 0 && code == Types.VARBINARY && length <= 65532) {
            return "VARBINARY(" + length + ")";
        }
        return review(label, "LONGBLOB", "binary length and padding", notes);
    }
}
