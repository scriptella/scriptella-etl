/*
 * Copyright 2006-2012 The Scriptella Project Team.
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
package scriptella.driver.auto;

import scriptella.AbstractTestCase;
import scriptella.configuration.ConfigurationException;
import scriptella.jdbc.GenericDriver;
import scriptella.spi.Connection;
import scriptella.spi.ConnectionParameters;
import scriptella.spi.MockConnectionParameters;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Tests for {@link scriptella.driver.auto.Driver}.
 *
 * @author Fyodor Kupolov
 * @version 1.0
 */
public class AutoDriverTest extends AbstractTestCase {
    private String expectedDriver;

    public void testMappingStreamClosed() throws IOException {
        int[] closes = {0};
        InputStream input = new ByteArrayInputStream("prefix=driver".getBytes(StandardCharsets.ISO_8859_1)) {
            @Override
            public void close() {
                closes[0]++;
            }
        };
        assertEquals("driver", Driver.loadMappings(input).getProperty("prefix"));
        assertEquals(1, closes[0]);
    }

    public void testMappingReadFailureSurvivesCloseFailure() {
        IOException failure = new IOException("read");
        int[] closes = {0};
        InputStream input = new InputStream() {
            @Override
            public int read() throws IOException {
                throw failure;
            }

            @Override
            public void close() throws IOException {
                closes[0]++;
                throw new IOException("close");
            }
        };
        try {
            Driver.loadMappings(input);
            fail("Expected read failure");
        } catch (IOException e) {
            assertSame(failure, e);
        }
        assertEquals(1, closes[0]);
    }

    public void test() {
        Driver d = new Driver() {
            @Override
            protected Connection getConnection(String driver, ConnectionParameters connectionParameters) {
                assertEquals(expectedDriver, driver);
                expectedDriver = null;
                return null;
            }
        };

        //Check several drivers which should be automatically discovered
        expectedDriver = "h2";
        d.connect(new MockConnectionParameters(null, "jdbc:h2:....."));
        assertNull(expectedDriver);
        expectedDriver = "jndi";
        d.connect(new MockConnectionParameters(null, "jndi:DataSource"));
        assertNull(expectedDriver);
        //Now check JDBC 4.0 auto-loading for unsupported JDBC driver
        expectedDriver = GenericDriver.class.getName(); //
        d.connect(new MockConnectionParameters(null, "jdbc:nosuchdb:object"));
        //Now check unsupported drivers
        try {
            d.connect(new MockConnectionParameters(null, "nosuchdriver:object"));
            fail("An error expected for unknown driver");
        } catch (ConfigurationException e) {
            //OK
        }

        //Now test for empty urls
        try {
            d.connect(new MockConnectionParameters(null, null));
            fail("Empty urls must be rejected");
        } catch (ConfigurationException e) {
            //OK
        }

        //Test case insensitive matching (URLs are lower-cased before pattern match)
        expectedDriver = "h2";
        d.connect(new MockConnectionParameters(null, "jdbc:H2:....."));
        assertNull(expectedDriver);

        assertAutodetected(d, "sqlite", "jdbc:sqlite:/tmp/source.db");
        assertAutodetected(d, "mysql", "jdbc:mysql://localhost/test");
        assertAutodetected(d, "mariadb", "jdbc:mariadb://localhost/test");
        assertAutodetected(d, "postgresql", "jdbc:postgresql://localhost/test");
        assertAutodetected(d, "oracle", "jdbc:oracle:thin:@localhost:1521/test");
        assertAutodetected(d, "mssql", "jdbc:sqlserver://localhost;databaseName=test");

    }

    private void assertAutodetected(Driver driver, String expected, String url) {
        expectedDriver = expected;
        driver.connect(new MockConnectionParameters(null, url));
        assertNull(expectedDriver);
    }
}
