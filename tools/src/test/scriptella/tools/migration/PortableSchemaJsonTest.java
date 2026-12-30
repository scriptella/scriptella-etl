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

import junit.framework.TestCase;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.DatabaseMetaData;
import java.sql.Types;
import java.util.List;

import static scriptella.tools.migration.PortableSchema.*;

public class PortableSchemaJsonTest extends TestCase {
    public void testRoundTripWithQualifiedNamesAndUnknownMetadata() throws Exception {
        // S01 PostgreSQL evidence includes bool/Types.BIT, timestamptz and cross-schema references.
        var orders = new TableName("s01", "Sales", "orders");
        var otherOrders = new TableName("s01", "public", "orders");
        var excludedParent = new TableName("s01", "Sales", "customers");
        var integer = JdbcTypes.normalize(Dialect.POSTGRESQL, "int4", Types.INTEGER, 10, 0);
        var bool = JdbcTypes.normalize(Dialect.POSTGRESQL, "bool", Types.BIT, 1, 0);
        var timestamp = JdbcTypes.normalize(Dialect.POSTGRESQL, "timestamptz", Types.TIMESTAMP, 32, 3);
        var array = JdbcTypes.normalize(Dialect.POSTGRESQL, "_text", Types.ARRAY, null, null);
        var id = new Column("id", 2, integer, false, null, true, false);
        var tenant = new Column("tenant_id", 1, integer, false, null, false, false);
        var key = new ForeignKey(null, excludedParent,
                List.of(new ColumnPair(1, "id", "id"), new ColumnPair(2, "tenant_id", "tenant_id")),
                DatabaseMetaData.importedKeyCascade, null, null, false);
        var schema = new PortableSchema(Dialect.POSTGRESQL, List.of(
                new Table(orders, List.of(tenant, id,
                        new Column("active", 3, bool, false, "true", false, false),
                        new Column("created_at", 4, timestamp, null, "CURRENT_TIMESTAMP", false, null),
                        new Column("Étiquettes", 5, array, null, null, null, null)),
                        new PrimaryKey("orders_pkey", List.of("id", "tenant_id")), List.of(key)),
                new Table(otherOrders, List.of(id), null, List.of())), List.of("Parent outside selection"));
        var output = new ByteArrayOutputStream();
        PortableSchemaJson.write(schema, output);
        String json = output.toString(StandardCharsets.UTF_8);
        assertTrue(json.contains("\"Étiquettes\""));
        assertTrue(json.contains("\"autoIncrement\" : null"));
        assertEquals(schema, read(json));
    }

    public void testFieldOrderAndAdditiveFields() throws Exception {
        assertEquals(new PortableSchema(Dialect.MARIADB, List.of(), List.of()), read("""
                {
                  "diagnostics": [],
                  "tables": [],
                  "source": {"dialect": "mariadb", "additional": {"nested": [1, null]}},
                  "formatVersion": 1
                }
                """));
    }

    public void testReadsLegacyGenericSnapshot() throws Exception {
        assertEquals(Dialect.GENERIC, read("""
                {"formatVersion":1,"source":{"dialect":"generic"},"tables":[],"diagnostics":[]}
                """).dialect());
    }

    public void testRejectsMalformedDocumentsAndUnsupportedVersions() throws Exception {
        rejects("{", "Invalid portable schema JSON");
        rejects("{\"formatVersion\":2}", "$.formatVersion: unsupported format version 2");
        rejects("{\"formatVersion\":1.0}", "$.formatVersion: expected an integer");
        rejects("{\"formatVersion\":1,\"formatVersion\":1}", "Duplicate field");
        rejects("{\"formatVersion\":1} {}", "unexpected content after the schema");
        rejects("{\"formatVersion\":1,\"source\":{\"dialect\":\"generic\"},\"tables\":{}}",
                "$.tables: expected an array");
    }

    public void testRejectsInvalidTableAndKeyStructure() throws Exception {
        String column = "{\"name\":\"id\",\"type\":{\"family\":\"integer\"}}";
        String table = """
                {
                  "name": {"catalog":"s01","schema":"Sales","name":"orders"},
                  "columns": [%s],
                  "primaryKey": {"columns":["id"]},
                  "foreignKeys": []
                }
                """.formatted(column);
        String document = """
                {"formatVersion":1,"source":{"dialect":"postgresql"},"tables":[%s],"diagnostics":[]}
                """;
        rejects(document.formatted(table + "," + table), "$.tables[1].name: duplicate qualified table name");
        rejects(document.formatted(table.replace(column, column + "," + column)), "duplicate column name");
        rejects(document.formatted(table.replace("[\"id\"]", "[\"missing\"]")), "unknown key column missing");
        rejects(document.formatted(table.replace("[\"id\"]", "[\"id\",\"id\"]")),
                "$.tables[0].primaryKey.columns[1]: duplicate primary key column id");
        rejects(document.formatted(table.replace("\"family\":\"integer\"", "\"family\":\"unrecognized\"")),
                "$.tables[0].columns[0].type.family");
    }

    public void testOptionalVersionOneUniqueKeys() throws Exception {
        String document = """
                {"formatVersion":1, "source":{"dialect":"mysql"}, "diagnostics":[],
                 "tables":[{"name":{"name":"items"}, "primaryKey":null, "foreignKeys":[],
                 "columns":[{"name":"id","type":{"family":"integer"}},
                            {"name":"tenant","type":{"family":"integer"}}]%s}]}
                """;
        assertTrue(read(document.formatted("")).tables().get(0).uniqueKeys().isEmpty());
        String keys = ",\"uniqueKeys\":[{\"name\":\"pair\",\"columns\":[\"tenant\",\"id\"]}]";
        var schema = read(document.formatted(keys));
        assertEquals(List.of(new UniqueKey("pair", List.of("tenant", "id"))), schema.tables().get(0).uniqueKeys());
        var output = new ByteArrayOutputStream();
        PortableSchemaJson.write(schema, output);
        assertEquals(schema, read(output.toString(StandardCharsets.UTF_8)));
        rejects(document.formatted(keys.replace("tenant", "missing")), "unknown key column missing");
        rejects(document.formatted(keys.replace("tenant", "id")), "duplicate unique key column");
    }

    public void testValidatesForeignKeySequenceUnlessMarkedAmbiguous() throws Exception {
        String document = """
                {
                  "formatVersion": 1,
                  "source": {"dialect": "generic"},
                  "diagnostics": [],
                  "tables": [{
                    "name": {"name": "child"},
                    "columns": [
                      {"name": "id", "type": {"family": "integer"}},
                      {"name": "tenant", "type": {"family": "integer"}}
                    ],
                    "primaryKey": null,
                    "foreignKeys": [{
                      "target": {"name": "excluded_parent"},
                      "ambiguous": false,
                      "columns": [
                        {"sequence": 1, "sourceColumn": "id", "targetColumn": "id"},
                        {"sequence": 2, "sourceColumn": "tenant", "targetColumn": "tenant"}
                      ]
                    }]
                  }]
                }
                """;
        String secondSequence = "$.tables[0].foreignKeys[0].columns[1].sequence: expected sequence 2";
        rejects(document.replace("\"sequence\": 2", "\"sequence\": 1"), secondSequence);
        rejects(document.replace("\"sequence\": 2, ", ""), secondSequence);
        rejects(document.replace("\"sequence\": 2", "\"sequence\": null"), secondSequence);
        rejects(document.replace("\"sequence\": 2", "\"sequence\": 3"), secondSequence);
        String reversed = document.replace("\"sequence\": 1", "\"sequence\": 2")
                .replace("\"sequence\": 2, \"sourceColumn\": \"tenant\"", "\"sequence\": 1, \"sourceColumn\": \"tenant\"");
        rejects(reversed, "$.tables[0].foreignKeys[0].columns[0].sequence: expected sequence 1");
        var ambiguous = read(reversed.replace("\"ambiguous\": false", "\"ambiguous\": true"))
                .tables().get(0).foreignKeys().get(0);
        assertTrue(ambiguous.ambiguous());
        assertEquals(List.of(new ColumnPair(2, "id", "id"), new ColumnPair(1, "tenant", "tenant")),
                ambiguous.columns());
    }

    private static PortableSchema read(String json) throws IOException {
        return PortableSchemaJson.read(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static void rejects(String json, String message) {
        try {
            read(json);
            fail("Expected an invalid schema");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(message));
        }
    }
}
