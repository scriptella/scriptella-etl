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
import java.util.function.Consumer;

import static scriptella.tools.migration.PortableSchema.*;

/** SQL and constraints specific to the database receiving generated DDL. */
interface DdlDialect {
    String displayName();

    String quote(String name);

    default String collisionKey(String name) {
        return name;
    }

    default String tableSuffix() {
        return "";
    }

    String type(Dialect source, ColumnType type, String label, Consumer<String> notes);

    default String identity(Dialect source, Table table, Column column, String label, Consumer<String> notes) {
        return null;
    }

    default boolean indexable(String type) {
        return !type.equals("JSON");
    }

    default void reviewKeySize(String label, List<String> columns, Map<String, String> types, Consumer<String> notes) {
    }

    default boolean supportsSetDefault() {
        return false;
    }

    default boolean supportsDeferrable() {
        return false;
    }

    default String foreignKeyIssue(String update, String delete, boolean hasNonNullableColumn) {
        return null;
    }

    default String foreignKeyActions(String update, String delete) {
        return " ON UPDATE " + update + " ON DELETE " + delete;
    }

    static String quote(String name, String delimiter, boolean invalidForTarget) {
        if (invalidForTarget || name.isEmpty() || name.codePoints().anyMatch(cp ->
                Character.isISOControl(cp) || (cp >= 0xd800 && cp <= 0xdfff))) {
            throw new IllegalArgumentException("Identifier requires manual target rendering: " + name);
        }
        return delimiter + name.replace(delimiter, delimiter + delimiter) + delimiter;
    }

    static int jdbcCode(ColumnType type) {
        return type.jdbcCode() == null ? Types.OTHER : type.jdbcCode();
    }

    static String nativeName(ColumnType type) {
        return type.nativeName() == null ? "" : type.nativeName().toLowerCase(Locale.ROOT);
    }

    static boolean isSinglePrecision(int code, String nativeName) {
        return code == Types.REAL || nativeName.equals("binary_float") || nativeName.startsWith("float4") || nativeName.startsWith("float ")
                || nativeName.equals("float");
    }

    static String integer(int code, String tinyInt) {
        return switch (code) {
            case Types.TINYINT -> tinyInt;
            case Types.SMALLINT -> "SMALLINT";
            case Types.BIGINT -> "BIGINT";
            default -> "INTEGER";
        };
    }

    static String sizedCharacter(ColumnType type, int code, int fixedLimit, int varyingLimit) {
        Integer length = type.length();
        boolean fixed = code == Types.CHAR || code == Types.NCHAR;
        return length != null && length > 0 && length <= (fixed ? fixedLimit : varyingLimit)
                ? (fixed ? "CHAR(" : "VARCHAR(") + length + ")" : null;
    }

    static String temporal(ColumnType type, String label, String sql, String suffix, Consumer<String> notes) {
        Integer precision = type.temporalPrecision();
        if (precision != null && precision >= 0 && precision <= 6) {
            return sql + "(" + precision + ")" + suffix;
        }
        return review(label, sql + suffix, "fractional seconds precision", notes);
    }

    static String review(String label, String sql, String property, Consumer<String> notes) {
        notes.accept(label + " mapped to " + sql + ". Review " + property + ".");
        return sql;
    }
}
