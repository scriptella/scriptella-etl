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
import java.util.function.Consumer;

import static scriptella.tools.migration.DdlDialect.*;
import static scriptella.tools.migration.PortableSchema.*;

/** DDL for a Unicode database with MAX_STRING_SIZE=STANDARD. */
final class OracleDdlDialect implements DdlDialect {
    @Override
    public String displayName() {
        return "Oracle";
    }

    @Override
    public String quote(String name) {
        return DdlDialect.quote(name, "\"", name.contains("\"")
                || name.equals("ROWID") || name.getBytes(StandardCharsets.UTF_8).length > 128);
    }

    @Override
    public String type(Dialect source, ColumnType type, String label, Consumer<String> notes) {
        String nativeName = nativeName(type);
        int code = jdbcCode(type);
        return switch (type.family()) {
            case INTEGER -> integer(type, code, label, notes);
            case DECIMAL -> decimal(source, type, label, notes);
            case FLOATING_POINT -> isSinglePrecision(code, nativeName)
                    ? "BINARY_FLOAT" : "BINARY_DOUBLE";
            case CHARACTER -> character(type, label, notes);
            case BINARY -> {
                if (code == Types.BLOB || nativeName.equals("bytea")) {
                    yield nativeName.equals("bytea")
                            ? review(label, "BLOB", "LOB size limits and cross-driver binary binding", notes)
                            : review(label, "BLOB", "LOB size and batch behavior", notes);
                }
                Integer size = type.length();
                yield size != null && size > 0 && size <= 2000 ? "RAW(" + size + ")" : null;
            }
            case DATE -> "DATE";
            case TIMESTAMP -> {
                Integer precision = type.temporalPrecision();
                yield source == Dialect.ORACLE && nativeName.equals("date") ? "DATE"
                        : precision != null && precision >= 0 && precision <= 9
                        ? "TIMESTAMP(" + precision + ")" : null;
            }
            default -> null;
        };
    }

    private static String integer(ColumnType type, int code, String label, Consumer<String> notes) {
        boolean unsigned = Boolean.TRUE.equals(type.unsigned());
        int precision = switch (code) {
            case Types.BIGINT -> unsigned ? 20 : 19;
            case Types.SMALLINT -> 5;
            case Types.TINYINT -> 3;
            default -> 10;
        };
        String sql = "NUMBER(" + precision + ")";
        return unsigned ? review(label, sql, "the source unsigned range constraint", notes) : sql;
    }

    private static String decimal(Dialect source, ColumnType type, String label, Consumer<String> notes) {
        Integer p = type.precision();
        Integer s = type.scale();
        if (p == null && s == null) {
            return source == Dialect.ORACLE ? "NUMBER"
                    : review(label, "NUMBER", "Oracle's 38-digit precision and exponent range", notes);
        }
        return p != null && p >= 1 && p <= 38 && s != null && s >= -84 && s <= 127
                ? "NUMBER(" + p + "," + s + ")" : null;
    }

    private static String character(ColumnType type, String label, Consumer<String> notes) {
        int code = jdbcCode(type);
        if (code == Types.CLOB || code == Types.NCLOB) {
            return review(label, code == Types.CLOB ? "CLOB" : "NCLOB", "LOB size and batch behavior", notes);
        }
        Integer size = type.length();
        boolean fixed = code == Types.CHAR || code == Types.NCHAR;
        if (size == null || size < 1 || size > (fixed || code == Types.NVARCHAR ? 2000 : 4000)) {
            return null;
        }
        return switch (code) {
            case Types.NCHAR -> review(label, "NCHAR(" + size + ")", "national character set and byte limits", notes);
            case Types.NVARCHAR -> review(label, "NVARCHAR2(" + size + ")",
                    "national character set, byte limits and empty strings", notes);
            case Types.CHAR, Types.VARCHAR -> {
                String sql = (fixed ? "CHAR(" : "VARCHAR2(") + size + " CHAR)";
                yield review(label, sql, "BYTE versus CHAR semantics, target byte limits and empty strings", notes);
            }
            default -> null;
        };
    }

    @Override
    public String identity(Dialect source, Table table, Column column, String label, Consumer<String> notes) {
        if (table.columns().stream().filter(c -> Boolean.TRUE.equals(c.autoIncrement())).count() > 1) {
            notes.accept(label + " requires manual identity selection. Oracle allows one identity per table.");
            return null;
        }
        if (!Boolean.FALSE.equals(column.nullable()) || (column.type().family() != Family.INTEGER && (column.type().family() != Family.DECIMAL
                || !Integer.valueOf(0).equals(column.type().scale())))) {
            return null;
        }
        notes.accept(label + " uses BY DEFAULT identity for explicit IDs. Review and reseed after loading.");
        return " GENERATED BY DEFAULT AS IDENTITY";
    }

    @Override
    public boolean indexable(String type) {
        return !type.endsWith("LOB");
    }

    @Override
    public String foreignKeyActions(String update, String delete) {
        return delete.equals("CASCADE") || delete.equals("SET NULL") ? " ON DELETE " + delete : "";
    }

    @Override
    public boolean supportsDeferrable() {
        return true;
    }

    @Override
    public String foreignKeyIssue(String update, String delete, boolean hasNonNullableColumn) {
        if (!update.equals("NO ACTION") && !update.equals("RESTRICT")) {
            return " omitted (Oracle has no ON UPDATE " + update + "). Review the source action.";
        }
        if (delete.equals("SET NULL") && hasNonNullableColumn) {
            return " omitted (ON DELETE SET NULL requires nullable child columns). Review the source constraint.";
        }
        return null;
    }
}
