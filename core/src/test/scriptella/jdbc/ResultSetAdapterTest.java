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
package scriptella.jdbc;

import scriptella.DBTestCase;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

public class ResultSetAdapterTest extends DBTestCase {
    public void testColumnLookupAndParentFallback() throws SQLException {
        try (Statement statement = getConnection("adapter").createStatement()) {
            statement.execute("create table t(id int, name varchar)");
            statement.execute("insert into t values(1, 'last')");
            try (ResultSetAdapter row = new ResultSetAdapter(statement.executeQuery("select id as alias_id, name from t"),
                    name -> "parent-" + name, new JdbcTypesConverter())) {
                assertTrue(row.next());
                assertEquals(1, row.getParameter("id"));
                assertEquals(1, row.getParameter("alias_id"));
                assertEquals(1, row.getParameter("1"));
                assertEquals("last", row.getParameter("2"));
                for (String key : new String[] {"0", "3", "missing"}) {
                    assertEquals("parent-" + key, row.getParameter(key));
                }
            }
        }
    }

    public void testMetadataFailure() throws SQLException {
        try (Statement statement = getConnection("closedAdapter").createStatement()) {
            ResultSet result = statement.executeQuery("select 1");
            result.close();
            try (ResultSetAdapter row = new ResultSetAdapter(result, name -> null, new JdbcTypesConverter())) {
                for (int i = 0; i < 2; i++) {
                    try {
                        row.getParameter("1");
                        fail("Expected metadata failure");
                    } catch (JdbcException e) {
                        assertTrue(e.getCause() instanceof SQLException);
                    }
                }
            }
        }
    }
}
