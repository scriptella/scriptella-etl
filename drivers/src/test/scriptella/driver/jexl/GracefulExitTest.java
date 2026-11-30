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
package scriptella.driver.jexl;

import scriptella.AbstractTestCase;
import scriptella.execution.EtlExecutorException;
import scriptella.execution.ExecutionStatistics;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

public class GracefulExitTest extends AbstractTestCase {
    private static final String URL = "jdbc:h2:mem:graceful_exit";

    public void testNestedExitCommitsBatchAndSkipsRemainingElements() throws Exception {
        try (Connection db = DriverManager.getConnection(URL, "sa", "");
             Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE EFFECTS (ID INT PRIMARY KEY)");
            ExecutionStatistics statistics = newEtlExecutor().execute();

            assertRows(statement, 1, 2, 3, 11, 12, 99);
            assertEquals(5L, statistics.getUpdateCount());
            assertEquals(6L, statistics.getQueryRowsCount());
            assertTrue(statistics.getTotalTime() >= 0);
            for (ExecutionStatistics.ElementInfo element : statistics.getElements()) {
                assertEquals(0, element.getFailedExecutionCount());
            }

            newEtlExecutor("GracefulExitNoMessageTest.xml").execute();
            assertRows(statement, 1, 2, 3, 11, 12, 99, 100, 101);

            newEtlExecutor("GracefulExitIndependentExecutionTest.xml").execute();
            assertRows(statement, 1, 2, 3, 11, 12, 99, 100, 101, 102, 103);
        }
    }

    public void testTruthyConditionRequestsExitBeforeElementBody() throws Exception {
        try (Connection db = DriverManager.getConnection(URL, "sa", "");
             Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE EFFECTS (ID INT PRIMARY KEY)");
            newEtlExecutor("GracefulExitConditionTest.xml").execute();

            assertRows(statement, 1);
        }
    }

    public void testBatchFailureAfterExitStillFailsAndRollsBack() throws Exception {
        try (Connection db = DriverManager.getConnection(URL, "sa", "");
             Statement statement = db.createStatement()) {
            statement.execute("CREATE TABLE EFFECTS (ID INT PRIMARY KEY)");
            statement.execute("INSERT INTO EFFECTS VALUES (3)");
            try {
                newEtlExecutor().execute();
                fail("Expected duplicate key failure while flushing the batch");
            } catch (EtlExecutorException expected) {
                assertNotNull(expected.getLastProvider());
                assertTrue(expected.getLastProvider().getMessage().contains("cannot flush cache"));
                assertRows(statement, 3);
            }
        }
    }

    private static void assertRows(Statement statement, int... expected) throws Exception {
        try (ResultSet rows = statement.executeQuery("SELECT ID FROM EFFECTS ORDER BY ID")) {
            for (int id : expected) {
                assertTrue("Missing row " + id, rows.next());
                assertEquals(id, rows.getInt(1));
            }
            assertFalse("Unexpected extra row", rows.next());
        }
    }
}
