/*
 * Copyright 2006-2026 The Scriptella Project Team.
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
package scriptella.driver.sqlite;

import scriptella.jdbc.GenericDriver;
import scriptella.jdbc.JdbcConnection;
import scriptella.jdbc.JdbcTypesConverter;
import scriptella.spi.ConnectionParameters;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Properties;

/**
 * SQLite adapter using the externally supplied Xerial JDBC driver.
 * See <a href="package-summary.html">the package overview</a> for configuration
 * and numeric precision limitations.
 */
public class Driver extends GenericDriver {
    public static final String SQLITE_DRIVER_NAME = "org.sqlite.JDBC";

    public Driver() {
        loadDrivers(SQLITE_DRIVER_NAME);
    }

    @Override
    protected JdbcConnection connect(ConnectionParameters parameters, Properties props) throws SQLException {
        boolean rawValues = parameters.getBooleanProperty("raw.values", false);
        props.remove("raw.values");
        return new SQLiteConnection(getConnection(parameters.getUrl(), props), parameters, rawValues);
    }

    private static final class SQLiteConnection extends JdbcConnection {
        private final boolean rawValues;

        SQLiteConnection(Connection connection, ConnectionParameters parameters, boolean rawValues) {
            super(connection, parameters);
            this.rawValues = rawValues;
        }

        @Override
        protected JdbcTypesConverter newTypesConverter() {
            return new SQLiteTypesConverter(rawValues);
        }
    }

    private static final class SQLiteTypesConverter extends JdbcTypesConverter {
        private final boolean rawValues;

        SQLiteTypesConverter(boolean rawValues) {
            this.rawValues = rawValues;
        }

        @Override
        public Object getObject(ResultSet rs, int index, int jdbcType) throws SQLException {
            // Xerial does not implement getBlob. getObject also handles rows with a different storage class.
            if (rawValues || jdbcType == Types.BLOB) {
                return rs.getObject(index);
            }
            return super.getObject(rs, index, jdbcType);
        }
    }
}
