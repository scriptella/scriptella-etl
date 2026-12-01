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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

import static scriptella.tools.migration.PortableSchema.*;
import static scriptella.tools.migration.SimpleTemplateRenderer.ColumnMapping;

/** Resolves the projection and load order for an inspected pair of table scopes. */
public final class MigrationSelection {
    private MigrationSelection() {
    }

    public record Selection(DependencyPlanner.Plan plan, Map<TableName, List<ColumnMapping>> mappings,
                            List<String> diagnostics, int omittedTables) {
        public Selection {
            mappings = Map.copyOf(mappings);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    public static Selection select(PortableSchema source, PortableSchema target) {
        requireSingleScope(source, "source");
        requireSingleScope(target, "target");
        List<String> notes = new ArrayList<>();
        source.diagnostics().forEach(note -> notes.add("Source metadata: " + note));
        if (target != source) {
            target.diagnostics().forEach(note -> notes.add("Target metadata: " + note));
        }

        var sourceNames = index(source.tables(), table -> table.name().name());
        var targetNames = index(target.tables(), table -> table.name().name());
        Map<TableName, TableName> matches = new LinkedHashMap<>();
        Map<TableName, List<ColumnMapping>> mappings = new HashMap<>();
        List<Table> ordered = source.tables().stream().sorted(Comparator.comparing(Table::name, TableName.ORDER)).toList();
        for (Table origin : ordered) {
            String name = origin.name().name();
            Table destination = match(name, sourceNames, targetNames);
            if (destination == null) {
                notes.add("Omitted table " + origin.name() + ": " + (targetNames.folded(name).isEmpty()
                        ? "no matching target table." : "ambiguous case-insensitive target match."));
                continue;
            }

            List<String> tableNotes = new ArrayList<>();
            if (!name.equals(destination.name().name())) {
                tableNotes.add("Case-insensitive table match: " + origin.name() + " to " + destination.name() + ".");
            }
            try {
                SimpleTemplateRenderer.tableSql(source.dialect(), origin.name());
                SimpleTemplateRenderer.tableSql(target.dialect(), destination.name());
                List<ColumnMapping> columns = columns(source.dialect(), target.dialect(), origin, destination, tableNotes);
                mappings.put(origin.name(), columns);
                matches.put(origin.name(), destination.name());
                notes.addAll(tableNotes);
            } catch (IllegalArgumentException e) {
                notes.add("Omitted table " + origin.name() + ": " + e.getMessage());
            }
        }
        return new Selection(DependencyPlanner.targetAware(target, matches), mappings, notes,
                source.tables().size() - matches.size());
    }

    private static List<ColumnMapping> columns(Dialect source, Dialect target, Table origin, Table destination,
                                               List<String> notes) {
        var sourceNames = index(origin.columns(), Column::name);
        var targetNames = index(destination.columns(), Column::name);
        Map<String, ColumnMapping> bySource = new HashMap<>();
        Set<String> targetKeys = destination.primaryKey() == null
                ? Set.of() : new HashSet<>(destination.primaryKey().columns());
        for (Column column : destination.columns()) {
            String name = column.name();
            String label = destination.name() + " column " + name;
            if (Boolean.TRUE.equals(column.generated()) && !Boolean.TRUE.equals(column.autoIncrement())) {
                if (targetKeys.contains(name)) {
                    throw new IllegalArgumentException(label + " is a computed primary key.");
                }
                notes.add(label + " is computed and omitted from INSERT.");
                continue;
            }
            Column input = match(name, targetNames, sourceNames);
            if (input == null) {
                if (targetKeys.contains(name) || Boolean.TRUE.equals(column.autoIncrement())
                        || (Boolean.FALSE.equals(column.nullable()) && column.defaultExpression() == null)) {
                    throw new IllegalArgumentException(label + " requires an unambiguous mapped source value.");
                }
                notes.add(label + " omitted from INSERT ("
                        + (sourceNames.folded(name).isEmpty() ? "no source match" : "ambiguous case-insensitive source match")
                        + "). Review target defaults and constraints.");
                continue;
            }
            SimpleTemplateRenderer.quote(source, input.name(), origin.name() + " source column");
            SimpleTemplateRenderer.quote(target, name, label);
            bySource.put(input.name(), new ColumnMapping(input, column));
            if (!input.name().equals(name)) {
                notes.add("Case-insensitive column match: " + origin.name() + " column " + input.name()
                        + " to " + label + ".");
            }
        }
        if (bySource.isEmpty()) {
            throw new IllegalArgumentException("No writable mapped columns.");
        }
        List<ColumnMapping> result = new ArrayList<>();
        for (Column column : origin.columns()) {
            ColumnMapping mapping = bySource.get(column.name());
            if (mapping != null) {
                result.add(mapping);
            } else {
                notes.add(origin.name() + " source column " + column.name() + " omitted from SELECT.");
            }
        }
        return List.copyOf(result);
    }

    private static void requireSingleScope(PortableSchema schema, String endpoint) {
        if (schema.tables().stream().map(table -> new Scope(table.name().catalog(), table.name().schema()))
                .distinct().limit(2).count() > 1) {
            throw new IllegalArgumentException("Select one " + endpoint + " catalog and schema using --"
                    + endpoint + "-catalog and --" + endpoint + "-schema.");
        }
    }

    private record Scope(String catalog, String schema) {
    }

    private static <T> T match(String name, NameIndex<T> from, NameIndex<T> to) {
        T exact = to.exact().get(name);
        if (exact != null) {
            return exact;
        }
        List<T> candidates = to.folded(name);
        return candidates.size() == 1 && from.folded(name).size() == 1 ? candidates.get(0) : null;
    }

    private static <T> NameIndex<T> index(List<T> items, Function<T, String> name) {
        Map<String, T> exact = new HashMap<>();
        Map<String, List<T>> folded = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (T item : items) {
            String key = name.apply(item);
            exact.put(key, item);
            folded.computeIfAbsent(key, ignored -> new ArrayList<>()).add(item);
        }
        return new NameIndex<>(exact, folded);
    }

    private record NameIndex<T>(Map<String, T> exact, Map<String, List<T>> byCase) {
        List<T> folded(String name) {
            return byCase.getOrDefault(name, List.of());
        }
    }
}
