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
package scriptella.driver.text;

import scriptella.AbstractTestCase;
import scriptella.configuration.MockConnectionEl;
import scriptella.configuration.StringResource;
import scriptella.spi.ConnectionParameters;
import scriptella.spi.MockDriverContext;
import scriptella.spi.MockParametersCallbacks;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;

/**
 * Tests for {@link scriptella.driver.text.TextConnection}.
 */
public class TextConnectionTest extends AbstractTestCase {
    public void testInputClosedOnQueryFailure() {
        final int[] closed = {0};
        TextConnection connection = new TextConnection() {
            @Override
            protected Reader newInputReader() {
                return new StringReader("row") {
                    @Override
                    public void close() {
                        closed[0]++;
                        super.close();
                    }
                };
            }
        };
        IOException failure = new IOException("query unavailable");
        try {
            connection.executeQuery(() -> {
                throw failure;
            }, MockParametersCallbacks.NULL, row -> fail());
            fail("Expected query open failure");
        } catch (TextProviderException expected) {
            assertSame(failure, expected.getCause());
        }
        assertEquals(1, closed[0]);

        RuntimeException error = new IllegalStateException();
        try {
            connection.executeQuery(() -> {
                throw error;
            }, MockParametersCallbacks.NULL, row -> fail());
            fail("Expected unchecked open failure");
        } catch (IllegalStateException expected) {
            assertSame(error, expected);
        }
        assertEquals(2, closed[0]);
        try {
            connection.executeQuery(new StringResource(".*"), MockParametersCallbacks.NULL, row -> {
                throw error;
            });
            fail("Expected callback failure");
        } catch (IllegalStateException expected) {
            assertSame(error, expected);
        }
        assertEquals(3, closed[0]);
    }

    /**
     * Test console output
     */
    public void testNoUrl() {
        ConnectionParameters p = new ConnectionParameters(new MockConnectionEl(), MockDriverContext.INSTANCE);
        TextConnection c = new TextConnection(p);
        c.executeScript(new StringResource("Console Output"), MockParametersCallbacks.NULL);
        c.close();
    }
}
