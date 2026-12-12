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
package scriptella.driver.csv;

import junit.framework.TestCase;
import scriptella.driver.csv.opencsv.CSVReader;
import scriptella.expression.PropertiesSubstitutor;
import scriptella.spi.AbstractConnection;
import scriptella.spi.MockConnectionParameters;
import scriptella.spi.MockParametersCallbacks;

import java.io.FilterReader;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.Writer;
import java.util.Collections;
import java.util.regex.PatternSyntaxException;

public class CsvReaderLifecycleTest extends TestCase {
    private static class TrackingReader extends FilterReader {
        int closes;

        TrackingReader(String data) {
            super(new StringReader(data));
        }

        @Override
        public void close() throws IOException {
            closes++;
            super.close();
            throw new IOException("close");
        }
    }

    private CsvQuery compile(TrackingReader reader) {
        return new CsvQuery(new CSVReader(reader), new PropertiesSubstitutor(MockParametersCallbacks.NULL),
                new CsvConnectionParameters());
    }

    public void testQueryReaders() throws IOException {
        TrackingReader invalid = new TrackingReader("[");
        try {
            compile(invalid);
            fail("Expected invalid pattern");
        } catch (CsvProviderException e) {
            assertTrue(e.getCause() instanceof PatternSyntaxException);
        }
        assertEquals(1, invalid.closes);

        TrackingReader pattern = new TrackingReader(".*");
        CsvQuery query = compile(pattern);
        assertEquals(1, pattern.closes);
        AbstractConnection.StatementCounter counter = new AbstractConnection.StatementCounter();
        TrackingReader input = new TrackingReader("name\nvalue");
        RuntimeException failure = new RuntimeException("callback");
        try {
            query.execute(new CSVReader(input), row -> {
                assertEquals("value", row.getParameter("name"));
                throw failure;
            }, counter);
            fail("Expected callback failure");
        } catch (RuntimeException e) {
            assertSame(failure, e);
        }
        assertEquals(1, input.closes);
        assertNull(query.getColumnsMap());
        assertEquals(0, counter.statements);

        TrackingReader retry = new TrackingReader("name\nvalue");
        query.execute(new CSVReader(retry), row -> assertEquals("value", row.getParameter("name")), counter);
        assertEquals(1, retry.closes);
        assertNull(query.getColumnsMap());
        assertEquals(1, counter.statements);
    }

    public void testScriptReaders() {
        StringWriter output = new StringWriter();
        CsvConnection connection = connection(output);
        for (int i = 0; i < 2; i++) {
            TrackingReader reader = new TrackingReader("value");
            connection.executeScript(() -> reader, MockParametersCallbacks.NULL);
            assertEquals(1, reader.closes);
        }
        assertEquals(2, connection.getProgressCounter().statements);
        assertTrue(output.toString().contains("value"));

        IOException failure = new IOException("read");
        TrackingReader broken = new TrackingReader("") {
            @Override
            public int read(char[] buffer, int offset, int length) throws IOException {
                throw failure;
            }
        };
        try {
            connection.executeScript(() -> broken, MockParametersCallbacks.NULL);
            fail("Expected read failure");
        } catch (CsvProviderException e) {
            assertSame(failure, e.getCause());
        }
        assertEquals(1, broken.closes);
        assertEquals(2, connection.getProgressCounter().statements);
        connection.close();
    }

    public void testWriteFailure() {
        IOException failure = new IOException("write");
        CsvConnection connection = connection(new Writer() {
            public void write(char[] data, int offset, int length) throws IOException {
                throw failure;
            }

            public void flush() {
            }

            public void close() {
            }
        });
        TrackingReader input = new TrackingReader("value");
        try {
            connection.executeScript(() -> input, MockParametersCallbacks.NULL);
            fail("Expected write failure");
        } catch (CsvProviderException e) {
            assertSame(failure, e.getCause());
        }
        assertEquals(1, input.closes);
        assertEquals(0, connection.getProgressCounter().statements);
        connection.close();
    }

    private CsvConnection connection(Writer output) {
        return new CsvConnection(new MockConnectionParameters(Collections.emptyMap(), "file:test.csv")) {
            @Override
            protected Writer newOutputWriter() {
                return output;
            }
        };
    }
}
