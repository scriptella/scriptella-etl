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
import java.util.Locale;

import static scriptella.tools.migration.PortableSchema.*;

final class JdbcTypes {
    private JdbcTypes() {
    }

    static Dialect dialect(String product) {
        if (product == null) {
            return Dialect.GENERIC;
        }
        return switch (product.strip().toLowerCase(Locale.ROOT)) {
            case "postgresql" -> Dialect.POSTGRESQL;
            case "mariadb" -> Dialect.MARIADB;
            case "mysql" -> Dialect.MYSQL;
            case "h2" -> Dialect.H2;
            default -> Dialect.GENERIC;
        };
    }

    static ColumnType normalize(Dialect dialect, String nativeName, Integer code, Integer size, Integer digits) {
        String type = nativeName == null ? "" : nativeName.toLowerCase(Locale.ROOT);
        Family family = family(dialect, type, code);
        Integer length = switch (code == null ? Types.OTHER : code) {
            case Types.CHAR, Types.VARCHAR, Types.NCHAR, Types.NVARCHAR, Types.BINARY, Types.VARBINARY ->
                    size != null && size > 0 && size < Integer.MAX_VALUE ? size : null;
            default -> null;
        };
        Integer precision = family == Family.DECIMAL && size != null && size > 0 ? size : null;
        Integer scale = family == Family.DECIMAL ? digits : null;
        Integer temporalPrecision = switch (family) {
            case TIME, TIME_WITH_TIME_ZONE, TIMESTAMP, TIMESTAMP_WITH_TIME_ZONE -> digits;
            default -> null;
        };
        Boolean unsigned = null;
        if ((family == Family.INTEGER || family == Family.DECIMAL || family == Family.FLOATING_POINT)
                && !type.isEmpty()) {
            if (dialect == Dialect.MARIADB || dialect == Dialect.MYSQL) {
                unsigned = type.endsWith(" unsigned");
            } else if (dialect == Dialect.POSTGRESQL || dialect == Dialect.H2) {
                unsigned = false;
            }
        }
        return new ColumnType(family, nativeName, code, size, digits, length, precision, scale,
                temporalPrecision, unsigned);
    }

    private static Family family(Dialect dialect, String type, Integer code) {
        if (dialect == Dialect.POSTGRESQL) {
            switch (type) {
                case "bool":
                    return Family.BOOLEAN;
                case "timestamptz":
                    return Family.TIMESTAMP_WITH_TIME_ZONE;
                case "timetz":
                    return Family.TIME_WITH_TIME_ZONE;
                case "json", "jsonb":
                    return Family.JSON;
                case "uuid":
                    return Family.UUID;
                default:
                    break;
            }
        }
        if (dialect == Dialect.H2) {
            switch (type) {
                case "uuid":
                    return Family.UUID;
                case "json":
                    return Family.JSON;
                case "decfloat", "enum", "varchar_ignorecase":
                    return Family.UNKNOWN;
                default:
                    break;
            }
        }
        return switch (code == null ? Types.OTHER : code) {
            case Types.BOOLEAN -> Family.BOOLEAN;
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> Family.INTEGER;
            case Types.DECIMAL, Types.NUMERIC -> Family.DECIMAL;
            case Types.FLOAT, Types.REAL, Types.DOUBLE -> Family.FLOATING_POINT;
            case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR,
                    Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> Family.CHARACTER;
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> Family.BINARY;
            case Types.DATE -> Family.DATE;
            case Types.TIME -> Family.TIME;
            case Types.TIME_WITH_TIMEZONE -> Family.TIME_WITH_TIME_ZONE;
            case Types.TIMESTAMP -> Family.TIMESTAMP;
            case Types.TIMESTAMP_WITH_TIMEZONE -> Family.TIMESTAMP_WITH_TIME_ZONE;
            default -> Family.UNKNOWN;
        };
    }
}
