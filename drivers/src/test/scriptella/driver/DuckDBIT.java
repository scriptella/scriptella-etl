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
package scriptella.driver;

import junit.framework.TestCase;
import scriptella.execution.EtlExecutor;
import scriptella.execution.EtlExecutorException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;

/** Run with the duckdb Maven profile. No vendor API is needed. */
public class DuckDBIT extends TestCase {
    private static final String TARGET = """
            <connection id="target" url="${url}">
                statement.batchSize=2
                threads=1
            </connection>
            """;

    private void execute(Path dir, String url, String body) throws Exception {
        Path xml = dir.resolve("etl.xml");
        Files.writeString(xml, "<!DOCTYPE etl SYSTEM \"http://scriptella.org/dtd/etl.dtd\">\n<etl>" + body + "</etl>");
        String sqlDir = dir.toString().replace('\\', '/').replace("'", "''");
        try {
            EtlExecutor.newExecutor(xml.toUri().toURL(), Map.of("url", url, "dir", sqlDir)).execute();
        } finally {
            Files.deleteIfExists(xml);
        }
    }

    public void testCsvToParquet() throws Exception {
        Path dir = Files.createTempDirectory("duckdb");
        try {
            Files.writeString(dir.resolve("sales.csv"), "region,cents\nWest,10\nEast,20\nWest,30\n");
            execute(dir, "jdbc:duckdb:", """
                    <connection id="db" url="${url}"/>
                    <script>
                        COPY (
                            SELECT region, sum(cents)::BIGINT AS revenue
                            FROM read_csv('${dir}/sales.csv', header=true)
                            GROUP BY region
                        ) TO '${dir}/summary.parquet' (FORMAT PARQUET);
                    </script>
                    """);
            try (var con = DriverManager.getConnection("jdbc:duckdb:");
                 var st = con.prepareStatement("SELECT region, revenue FROM read_parquet(?) ORDER BY region")) {
                st.setString(1, dir.resolve("summary.parquet").toString());
                try (var rows = st.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals("East", rows.getString(1));
                    assertEquals(20, rows.getLong(2));
                    assertTrue(rows.next());
                    assertEquals("West", rows.getString(1));
                    assertEquals(40, rows.getLong(2));
                    assertFalse(rows.next());
                }
            }
        } finally {
            Files.deleteIfExists(dir.resolve("sales.csv"));
            Files.deleteIfExists(dir.resolve("summary.parquet"));
            Files.deleteIfExists(dir);
        }
    }

    public void testH2CopyAndRollback() throws Exception {
        Path dir = Files.createTempDirectory("duckdb");
        Path db = dir.resolve("sales.db");
        String url = "jdbc:duckdb:" + db;
        try {
            execute(dir, url, """
                    <connection id="db" driver="org.duckdb.DuckDBDriver" url="${url}"/>
                    <script>CREATE TABLE sales(id INTEGER PRIMARY KEY, cents INTEGER)</script>
                    """);
            String copy = TARGET + """
                    <connection id="source" driver="h2" url="jdbc:h2:mem:"/>
                    <query connection-id="source">
                        SELECT X AS id, X * 10 AS cents FROM SYSTEM_RANGE(1,3) ORDER BY X
                        <script connection-id="target">INSERT INTO sales VALUES (?id, ?cents)</script>
                    </query>
                    """;
            execute(dir, url, copy);
            try {
                execute(dir, url, copy.replace("X AS id", "CASE WHEN X=3 THEN 1 ELSE X+3 END AS id"));
                fail("Expected a duplicate key in the final partial batch");
            } catch (EtlExecutorException expected) {
                assertTrue(expected.toString(), expected.toString().contains("Duplicate key"));
            }
            try (var con = DriverManager.getConnection(url);
                 var st = con.createStatement();
                 var rows = st.executeQuery("SELECT id, cents FROM sales ORDER BY id")) {
                for (int i = 1; i <= 3; i++) {
                    assertTrue(rows.next());
                    assertEquals(i, rows.getInt(1));
                    assertEquals(i * 10, rows.getInt(2));
                }
                assertFalse(rows.next());
            }
        } finally {
            Files.deleteIfExists(dir.resolve("sales.db.wal"));
            Files.deleteIfExists(db);
            Files.deleteIfExists(dir);
        }
    }
}
