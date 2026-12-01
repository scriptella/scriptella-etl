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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static scriptella.tools.migration.DependencyPlanner.*;
import static scriptella.tools.migration.PortableSchema.*;

public class DependencyPlannerTest extends TestCase {
    public void testTargetOrderUsesQualifiedMatchesAndDeduplicatesEdges() {
        var child = new TableName("target", "sales", "a_child");
        var parent = new TableName("target", "sales", "z_parent");
        var namesake = new TableName("target", "archive", "z_parent");
        var sourceChild = new TableName("source", null, "renamed_child");
        var sourceParent = new TableName("source", null, "renamed_parent");
        var sourceNamesake = new TableName("source", null, "archive_parent");
        var matches = Map.of(sourceChild, child, sourceParent, parent, sourceNamesake, namesake);
        var foreignKeys = List.of(fk("fk_1", parent), fk("fk_2", parent));
        var plan = targetAware(schema(table(child, foreignKeys), table(parent), table(namesake)), matches);

        assertEquals(Basis.TARGET, plan.basis());
        assertEquals(List.of(new Load(sourceNamesake, namesake), new Load(sourceParent, parent),
                new Load(sourceChild, child)), plan.loads());
        assertEquals(List.of(), plan.diagnostics());
        assertEquals(plan, targetAware(schema(table(namesake), table(parent),
                table(child, List.of(foreignKeys.get(1), foreignKeys.get(0)))), matches));
    }

    public void testSourceOnlyReportsExcludedMissingAndSelfReferences() {
        var child = new TableName("source", "sales", "a_child");
        var parent = new TableName("source", "sales", "z_parent");
        var excluded = new TableName("source", "archive", "z_parent");
        var missing = new TableName("other", "sales", "z_parent");
        var plan = sourceOnly(schema(table(child, List.of(fk("fk_selected", parent),
                fk("fk_unknown", missing), fk(null, child), fk("fk_excluded", excluded))),
                table(parent), table(excluded)), List.of(child, parent));

        assertEquals(Basis.SOURCE_ONLY, plan.basis());
        assertEquals(List.of(new Load(parent, null), new Load(child, null)), plan.loads());
        assertEquals(List.of(
                new Diagnostic(Issue.MISSING_PARENT, List.of(child, missing), "fk_unknown"),
                new Diagnostic(Issue.EXCLUDED_PARENT, List.of(child, excluded), "fk_excluded"),
                new Diagnostic(Issue.SELF_REFERENCE, List.of(child), null)), plan.diagnostics());
    }

    public void testCyclesKeepUpstreamAndDownstreamConstraints() {
        var downstream = name("a_downstream");
        var leaf = name("b_leaf");
        var first = name("c_cycle");
        var second = name("d_cycle");
        var third = name("e_cycle");
        var fourth = name("f_cycle");
        var independent = name("g_independent");
        var upstream = name("z_upstream");
        List<Table> tables = List.of(
                table(first, List.of(fk("first_to_second", second), fk("first_to_upstream", upstream))),
                table(second, List.of(fk("second_to_first", first))),
                table(third, List.of(fk("third_to_fourth", fourth), fk("third_to_first", first))),
                table(fourth, List.of(fk("fourth_to_third", third))),
                table(downstream, List.of(fk("downstream_to_third", third))),
                table(leaf, List.of(fk("leaf_to_downstream", downstream))),
                table(upstream), table(independent));
        List<TableName> selected = tables.stream().map(Table::name).toList();
        var plan = sourceOnly(schema(tables.toArray(Table[]::new)), selected);

        assertEquals(List.of(independent, upstream, first, second, third, fourth, downstream, leaf),
                plan.loads().stream().map(Load::source).toList());
        assertEquals(List.of(new Diagnostic(Issue.CYCLE, List.of(first, second), null),
                new Diagnostic(Issue.CYCLE, List.of(third, fourth), null),
                new Diagnostic(Issue.DOWNSTREAM_OF_CYCLE, List.of(downstream), null),
                new Diagnostic(Issue.DOWNSTREAM_OF_CYCLE, List.of(leaf), null)), plan.diagnostics());

        var reversed = new ArrayList<>(tables);
        Collections.reverse(reversed);
        assertEquals(plan, sourceOnly(schema(reversed.toArray(Table[]::new)),
                reversed.stream().map(Table::name).toList()));
    }

    public void testEmptySelection() {
        assertEquals(new Plan(Basis.SOURCE_ONLY, List.of(), List.of()),
                sourceOnly(schema(table(name("unselected"))), List.of()));
    }

    private static TableName name(String name) {
        return new TableName(null, null, name);
    }

    private static PortableSchema schema(Table... tables) {
        return new PortableSchema(Dialect.GENERIC, List.of(tables), List.of());
    }

    private static Table table(TableName name) {
        return table(name, List.of());
    }

    private static Table table(TableName name, List<ForeignKey> keys) {
        return new Table(name, List.of(), null, keys);
    }

    private static ForeignKey fk(String name, TableName target) {
        return new ForeignKey(name, target, List.of(new ColumnPair(1, "parent_id", "id")),
                null, null, null, false);
    }
}
