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
import scriptella.driver.csv.opencsv.CSVWriter;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.Arrays;

public class CsvCodecTest extends TestCase {
    public void testEmptyFieldsAndFreshRows() throws IOException {
        try (CSVReader reader = new CSVReader(new StringReader(";b;;c;\n;b;;c;\n\n\"a\nb\";c\n"), ';')) {
            String[] first = reader.readNext();
            String[] second = reader.readNext();
            assertNotSame(first, second);
            assertEquals(Arrays.asList("", "b", "", "c", ""), Arrays.asList(first));
            assertEquals(Arrays.asList(first), Arrays.asList(second));
            assertEquals(Arrays.asList(""), Arrays.asList(reader.readNext()));
            assertEquals(Arrays.asList("a\nb", "c"), Arrays.asList(reader.readNext()));
            assertNull(reader.readNext());
        }
    }

    public void testEscapeAtBoundariesAndAdjacentEscapes() throws IOException {
        StringWriter output = new StringWriter();
        String[] row = {"plain", "'a''b'", "é!"};
        new CSVWriter(output, ',', '\'', '\'', "\r\n").writeNext(row, false);
        assertEquals("plain,'''a''''b''',é!\r\n", output.toString());
        output.getBuffer().setLength(0);
        new CSVWriter(output, ',', '\'', '!', "||").writeNext(row, true);
        assertEquals("'plain','!'a!'!'b!'','é!!'||", output.toString());
        output.getBuffer().setLength(0);
        new CSVWriter(output, ',', '\'', CSVWriter.NO_ESCAPE_CHARACTER, "\n").writeNext(row, false);
        assertEquals("plain,''a''b'',é!\n", output.toString());
    }
}
