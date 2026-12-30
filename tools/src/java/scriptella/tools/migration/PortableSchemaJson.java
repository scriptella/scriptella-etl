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

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.StreamWriteFeature;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static scriptella.tools.migration.PortableSchema.*;

/** Offline JSON codec for the portable schema model. The caller owns the input and output streams. */
public final class PortableSchemaJson {
    private static final int FORMAT_VERSION = 1;
    private static final JsonFactory JSON = JsonFactory.builder()
            .disable(StreamReadFeature.AUTO_CLOSE_SOURCE, StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32).build())
            .build();

    private PortableSchemaJson() {
    }

    /** Writes editable UTF-8 JSON with explicit nulls for unavailable metadata. */
    public static void write(PortableSchema schema, OutputStream output) throws IOException {
        try (JsonGenerator json = JSON.createGenerator(output)) {
            json.useDefaultPrettyPrinter();
            json.writeStartObject();
            json.writeNumberField("formatVersion", FORMAT_VERSION);
            json.writeObjectFieldStart("source");
            json.writeStringField("dialect", label(schema.dialect()));
            json.writeEndObject();
            writeList(json, "tables", schema.tables(), PortableSchemaJson::writeTable);
            writeList(json, "diagnostics", schema.diagnostics(), JsonGenerator::writeString);
            json.writeEndObject();
            json.writeRaw('\n');
        }
    }

    /** Reads a version 1 schema. Unknown fields are ignored and required structural facts are validated. */
    public static PortableSchema read(InputStream input) throws IOException {
        try (JsonParser json = JSON.createParser(input)) {
            json.nextToken();
            Fields root = Fields.object(readValue(json), "$");
            if (json.nextToken() != null) {
                throw invalid("$", "unexpected content after the schema");
            }
            Object version = root.required("formatVersion");
            if (!(version instanceof Integer || version instanceof Long || version instanceof BigInteger)) {
                throw invalid("$.formatVersion", "expected an integer");
            }
            if (!Integer.valueOf(FORMAT_VERSION).equals(version)) {
                throw invalid("$.formatVersion", "unsupported format version " + version
                        + "; expected " + FORMAT_VERSION);
            }
            PortableSchema schema = new PortableSchema(root.object("source").enumeration("dialect", Dialect.class),
                    root.list("tables", PortableSchemaJson::readTable),
                    root.list("diagnostics", Fields::string));
            validate(schema);
            return schema;
        } catch (JsonProcessingException e) {
            throw new IOException("Invalid portable schema JSON: " + e.getMessage(), e);
        }
    }

    private static void writeTable(JsonGenerator json, Table table) throws IOException {
        json.writeStartObject();
        json.writeFieldName("name");
        writeName(json, table.name());
        writeList(json, "columns", table.columns(), PortableSchemaJson::writeColumn);
        json.writeFieldName("primaryKey");
        if (table.primaryKey() == null) {
            json.writeNull();
        } else {
            json.writeStartObject();
            json.writeStringField("name", table.primaryKey().name());
            writeList(json, "columns", table.primaryKey().columns(), JsonGenerator::writeString);
            json.writeEndObject();
        }
        if (!table.uniqueKeys().isEmpty()) {
            writeList(json, "uniqueKeys", table.uniqueKeys(), (out, key) -> {
                out.writeStartObject();
                out.writeStringField("name", key.name());
                writeList(out, "columns", key.columns(), JsonGenerator::writeString);
                out.writeEndObject();
            });
        }
        writeList(json, "foreignKeys", table.foreignKeys(), PortableSchemaJson::writeForeignKey);
        json.writeEndObject();
    }

    private static void writeName(JsonGenerator json, TableName name) throws IOException {
        json.writeStartObject();
        json.writeStringField("catalog", name.catalog());
        json.writeStringField("schema", name.schema());
        json.writeStringField("name", name.name());
        json.writeEndObject();
    }

    private static void writeColumn(JsonGenerator json, Column column) throws IOException {
        json.writeStartObject();
        json.writeStringField("name", column.name());
        writeScalar(json, "ordinal", column.ordinal());
        json.writeObjectFieldStart("type");
        ColumnType type = column.type();
        json.writeStringField("family", label(type.family()));
        json.writeStringField("nativeName", type.nativeName());
        writeScalar(json, "jdbcCode", type.jdbcCode());
        writeScalar(json, "columnSize", type.columnSize());
        writeScalar(json, "decimalDigits", type.decimalDigits());
        writeScalar(json, "length", type.length());
        writeScalar(json, "precision", type.precision());
        writeScalar(json, "scale", type.scale());
        writeScalar(json, "temporalPrecision", type.temporalPrecision());
        writeScalar(json, "unsigned", type.unsigned());
        json.writeEndObject();
        writeScalar(json, "nullable", column.nullable());
        json.writeStringField("defaultExpression", column.defaultExpression());
        writeScalar(json, "autoIncrement", column.autoIncrement());
        writeScalar(json, "generated", column.generated());
        json.writeEndObject();
    }

    private static void writeForeignKey(JsonGenerator json, ForeignKey key) throws IOException {
        json.writeStartObject();
        json.writeStringField("name", key.name());
        json.writeFieldName("target");
        writeName(json, key.target());
        writeList(json, "columns", key.columns(), (out, pair) -> {
            out.writeStartObject();
            writeScalar(out, "sequence", pair.sequence());
            out.writeStringField("sourceColumn", pair.sourceColumn());
            out.writeStringField("targetColumn", pair.targetColumn());
            out.writeEndObject();
        });
        writeScalar(json, "updateRule", key.updateRule());
        writeScalar(json, "deleteRule", key.deleteRule());
        writeScalar(json, "deferrability", key.deferrability());
        json.writeBooleanField("ambiguous", key.ambiguous());
        json.writeEndObject();
    }

    private static void writeScalar(JsonGenerator json, String name, Object value) throws IOException {
        json.writeFieldName(name);
        json.writeObject(value);
    }

    private static <T> void writeList(JsonGenerator json, String name, List<T> items, ItemWriter<T> writer)
            throws IOException {
        json.writeArrayFieldStart(name);
        for (T item : items) {
            writer.write(json, item);
        }
        json.writeEndArray();
    }

    @FunctionalInterface
    private interface ItemWriter<T> {
        void write(JsonGenerator json, T item) throws IOException;
    }

    private static Table readTable(Object value, String path) throws IOException {
        Fields table = Fields.object(value, path);
        return new Table(readName(table.object("name")), table.list("columns", PortableSchemaJson::readColumn),
                readPrimaryKey(table), table.list("foreignKeys", PortableSchemaJson::readForeignKey),
                table.values.containsKey("uniqueKeys") ? table.list("uniqueKeys", (item, keyPath) -> {
                    Fields key = Fields.object(item, keyPath);
                    return new UniqueKey(key.identifier("name"), key.list("columns", Fields::identifier));
                }) : List.of());
    }

    private static TableName readName(Fields name) throws IOException {
        return new TableName(name.optional("catalog", String.class), name.optional("schema", String.class),
                name.identifier("name"));
    }

    private static Column readColumn(Object value, String path) throws IOException {
        Fields column = Fields.object(value, path);
        Fields type = column.object("type");
        return new Column(column.identifier("name"), column.optional("ordinal", Integer.class),
                new ColumnType(type.enumeration("family", Family.class), type.optional("nativeName", String.class),
                        type.optional("jdbcCode", Integer.class), type.optional("columnSize", Integer.class),
                        type.optional("decimalDigits", Integer.class), type.optional("length", Integer.class),
                        type.optional("precision", Integer.class), type.optional("scale", Integer.class),
                        type.optional("temporalPrecision", Integer.class), type.optional("unsigned", Boolean.class)),
                column.optional("nullable", Boolean.class), column.optional("defaultExpression", String.class),
                column.optional("autoIncrement", Boolean.class), column.optional("generated", Boolean.class));
    }

    private static PrimaryKey readPrimaryKey(Fields table) throws IOException {
        Object value = table.required("primaryKey");
        if (value == null) {
            return null;
        }
        Fields key = Fields.object(value, table.path + ".primaryKey");
        return new PrimaryKey(key.optional("name", String.class), key.list("columns", Fields::identifier));
    }

    private static ForeignKey readForeignKey(Object value, String path) throws IOException {
        Fields key = Fields.object(value, path);
        return new ForeignKey(key.optional("name", String.class), readName(key.object("target")),
                key.list("columns", (item, itemPath) -> {
                    Fields pair = Fields.object(item, itemPath);
                    return new ColumnPair(pair.optional("sequence", Integer.class), pair.identifier("sourceColumn"),
                            pair.identifier("targetColumn"));
                }),
                key.optional("updateRule", Integer.class), key.optional("deleteRule", Integer.class),
                key.optional("deferrability", Integer.class), key.typed("ambiguous", Boolean.class));
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    // Decode neutral JSON values so fields can appear in any order, including the version.
    private static Object readValue(JsonParser json) throws IOException {
        JsonToken token = json.currentToken();
        if (token == null) {
            throw invalid("$", "expected a JSON object");
        }
        return switch (token) {
            case START_OBJECT -> {
                Map<String, Object> fields = new HashMap<>();
                while (json.nextToken() == JsonToken.FIELD_NAME) {
                    String name = json.currentName();
                    json.nextToken();
                    fields.put(name, readValue(json));
                }
                yield fields;
            }
            case START_ARRAY -> {
                List<Object> values = new ArrayList<>();
                while (json.nextToken() != JsonToken.END_ARRAY) {
                    values.add(readValue(json));
                }
                yield values;
            }
            case VALUE_STRING -> json.getText();
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> json.getNumberValue();
            case VALUE_TRUE -> true;
            case VALUE_FALSE -> false;
            case VALUE_NULL -> null;
            default -> throw invalid("$", "unexpected JSON token " + token);
        };
    }

    private static IOException invalid(String path, String message) {
        return new IOException("Invalid portable schema at " + path + ": " + message);
    }

    @FunctionalInterface
    private interface ItemReader<T> {
        T read(Object value, String path) throws IOException;
    }

    private record Fields(Map<?, ?> values, String path) {
        static Fields object(Object value, String path) throws IOException {
            if (value instanceof Map<?, ?> map) {
                return new Fields(map, path);
            }
            throw invalid(path, "expected an object");
        }

        Fields object(String name) throws IOException {
            return object(required(name), path + "." + name);
        }

        Object required(String name) throws IOException {
            if (!values.containsKey(name)) {
                throw invalid(path + "." + name, "missing required field");
            }
            return values.get(name);
        }

        <T> T optional(String name, Class<T> type) throws IOException {
            return values.get(name) == null ? null : typed(name, type);
        }

        <T> T typed(String name, Class<T> type) throws IOException {
            Object value = required(name);
            if (!type.isInstance(value)) {
                String expected = type == Integer.class ? "32-bit integer" : type.getSimpleName().toLowerCase(Locale.ROOT);
                throw invalid(path + "." + name, "expected a " + expected);
            }
            return type.cast(value);
        }

        <T extends Enum<T>> T enumeration(String name, Class<T> type) throws IOException {
            String value = typed(name, String.class);
            for (T candidate : type.getEnumConstants()) {
                if (label(candidate).equals(value)) {
                    return candidate;
                }
            }
            throw invalid(path + "." + name, "unsupported " + name + " value");
        }

        <T> List<T> list(String name, ItemReader<T> reader) throws IOException {
            if (!(required(name) instanceof List<?> values)) {
                throw invalid(path + "." + name, "expected an array");
            }
            List<T> result = new ArrayList<>(values.size());
            for (int i = 0; i < values.size(); i++) {
                result.add(reader.read(values.get(i), path + "." + name + "[" + i + "]"));
            }
            return result;
        }

        String identifier(String name) throws IOException {
            return identifier(required(name), path + "." + name);
        }

        static String identifier(Object value, String path) throws IOException {
            String name = string(value, path);
            if (name.isEmpty()) {
                throw invalid(path, "expected a nonempty identifier");
            }
            return name;
        }

        static String string(Object value, String path) throws IOException {
            if (value instanceof String text) {
                return text;
            }
            throw invalid(path, "expected a string");
        }
    }

    private static void validate(PortableSchema schema) throws IOException {
        Map<TableName, Set<String>> columnsByTable = new HashMap<>();
        for (int i = 0; i < schema.tables().size(); i++) {
            Table table = schema.tables().get(i);
            String path = "$.tables[" + i + "]";
            Set<String> columns = new HashSet<>();
            if (columnsByTable.putIfAbsent(table.name(), columns) != null) {
                throw invalid(path + ".name", "duplicate qualified table name");
            }
            for (int j = 0; j < table.columns().size(); j++) {
                if (!columns.add(table.columns().get(j).name())) {
                    throw invalid(path + ".columns[" + j + "].name", "duplicate column name");
                }
            }
            Set<String> uniqueNames = new HashSet<>();
            for (int j = 0; j < table.uniqueKeys().size(); j++) {
                UniqueKey key = table.uniqueKeys().get(j);
                String keyPath = path + ".uniqueKeys[" + j + "]";
                if (!uniqueNames.add(key.name())) {
                    throw invalid(keyPath + ".name", "duplicate unique key name");
                }
                validateKeyColumns(key.columns(), columns, keyPath + ".columns");
                if (new HashSet<>(key.columns()).size() != key.columns().size()) {
                    throw invalid(keyPath + ".columns", "duplicate unique key column");
                }
            }
            if (table.primaryKey() != null) {
                List<String> key = table.primaryKey().columns();
                String keyPath = path + ".primaryKey.columns";
                validateKeyColumns(key, columns, keyPath);
                Set<String> seen = new HashSet<>();
                for (int j = 0; j < key.size(); j++) {
                    if (!seen.add(key.get(j))) {
                        throw invalid(keyPath + "[" + j + "]", "duplicate primary key column " + key.get(j));
                    }
                }
            }
        }

        for (int i = 0; i < schema.tables().size(); i++) {
            Table table = schema.tables().get(i);
            for (int j = 0; j < table.foreignKeys().size(); j++) {
                ForeignKey key = table.foreignKeys().get(j);
                String path = "$.tables[" + i + "].foreignKeys[" + j + "].columns";
                validateKeyColumns(key.columns().stream().map(ColumnPair::sourceColumn).toList(),
                        columnsByTable.get(table.name()), path);
                if (!key.ambiguous()) {
                    for (int k = 0; k < key.columns().size(); k++) {
                        int expected = k + 1;
                        if (!Integer.valueOf(expected).equals(key.columns().get(k).sequence())) {
                            throw invalid(path + "[" + k + "].sequence", "expected sequence " + expected);
                        }
                    }
                }
                Set<String> target = columnsByTable.get(key.target());
                if (target != null) {
                    validateKeyColumns(key.columns().stream().map(ColumnPair::targetColumn).toList(), target,
                            path);
                }
            }
        }
    }

    private static void validateKeyColumns(List<String> key, Set<String> columns, String path) throws IOException {
        if (key.isEmpty()) {
            throw invalid(path, "expected at least one key column");
        }
        for (int i = 0; i < key.size(); i++) {
            if (!columns.contains(key.get(i))) {
                throw invalid(path + "[" + i + "]", "unknown key column " + key.get(i));
            }
        }
    }
}
