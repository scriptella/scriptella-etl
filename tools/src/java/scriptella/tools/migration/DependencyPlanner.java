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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;

import static scriptella.tools.migration.PortableSchema.*;

/** Plans loads using the foreign keys at the selected endpoint. */
public final class DependencyPlanner {
    private DependencyPlanner() {
    }

    public enum Basis {
        SOURCE_ONLY, TARGET
    }

    public enum Issue {
        /** The referenced table is absent from the supplied metadata. */
        MISSING_PARENT,
        /** The referenced table is known but has no selected load. */
        EXCLUDED_PARENT,
        /** Table ordering cannot determine the required row order. */
        SELF_REFERENCE,
        /** All listed tables are members of the same multi-table cycle. */
        CYCLE,
        /** The table transitively depends on a multi-table cycle. */
        DOWNSTREAM_OF_CYCLE
    }

    /** In a source-only plan, target is null. */
    public record Load(TableName source, TableName target) {
    }

    /**
     * Tables are qualified names at the planning endpoint. Parent diagnostics
     * list child then parent. The constraint name, when known, is supplied
     * for diagnostics about an individual foreign key.
     */
    public record Diagnostic(Issue issue, List<TableName> tables, String constraint) {
        public Diagnostic {
            tables = List.copyOf(tables);
        }
    }

    public record Plan(Basis basis, List<Load> loads, List<Diagnostic> diagnostics) {
        public Plan {
            loads = List.copyOf(loads);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /** The source schema should include unselected tables when known. */
    public static Plan sourceOnly(PortableSchema source, Collection<TableName> selected) {
        Map<TableName, Load> loads = new HashMap<>();
        for (TableName name : selected) {
            loads.put(name, new Load(name, null));
        }
        return plan(Basis.SOURCE_ONLY, source, loads);
    }

    /**
     * Matches are selected source names mapped to their exact target identities.
     * The target schema should include unselected tables when known.
     */
    public static Plan targetAware(PortableSchema target, Map<TableName, TableName> matches) {
        Map<TableName, Load> loads = new HashMap<>();
        matches.forEach((source, destination) -> {
            if (loads.putIfAbsent(destination, new Load(source, destination)) != null) {
                throw new IllegalArgumentException("Multiple loads for target table " + destination);
            }
        });
        return plan(Basis.TARGET, target, loads);
    }

    private static Plan plan(Basis basis, PortableSchema schema, Map<TableName, Load> loads) {
        Map<TableName, Table> tables = new HashMap<>();
        for (Table table : schema.tables()) {
            if (tables.putIfAbsent(table.name(), table) != null) {
                throw new IllegalArgumentException("Duplicate table metadata for " + table.name());
            }
        }
        Map<TableName, Node> nodes = new TreeMap<>(TableName.ORDER);
        for (TableName name : loads.keySet()) {
            nodes.put(name, new Node(name));
        }

        List<Diagnostic> diagnostics = new ArrayList<>();
        for (Node child : nodes.values()) {
            Table table = tables.get(child.name);
            if (table == null) {
                throw new IllegalArgumentException("Missing metadata for planned table " + child.name);
            }
            List<ForeignKey> keys = new ArrayList<>(table.foreignKeys());
            keys.sort(Comparator.comparing(ForeignKey::target, TableName.ORDER)
                    .thenComparing(ForeignKey::name, Comparator.nullsFirst(Comparator.naturalOrder())));
            for (ForeignKey key : keys) {
                Node parent = nodes.get(key.target());
                if (parent == child) {
                    diagnostics.add(new Diagnostic(Issue.SELF_REFERENCE, List.of(child.name), key.name()));
                } else if (parent == null) {
                    Issue issue = tables.containsKey(key.target()) ? Issue.EXCLUDED_PARENT : Issue.MISSING_PARENT;
                    diagnostics.add(new Diagnostic(issue, List.of(child.name, key.target()), key.name()));
                } else if (parent.children.add(child)) {
                    child.parents.add(parent);
                }
            }
        }

        List<Component> components = components(nodes.values());
        PriorityQueue<Component> ready = new PriorityQueue<>(Comparator
                .comparing(component -> component.members.get(0).name, TableName.ORDER));
        for (Component component : components) {
            for (Node parent : component.members) {
                for (Node child : parent.children) {
                    if (child.component != component && component.children.add(child.component)) {
                        child.component.pendingParents++;
                    }
                }
            }
        }
        for (Component component : components) {
            if (component.pendingParents == 0) {
                ready.add(component);
            }
        }

        List<Load> ordered = new ArrayList<>(nodes.size());
        while (!ready.isEmpty()) {
            Component component = ready.remove();
            boolean cyclic = component.members.size() > 1;
            if (cyclic || component.downstream) {
                diagnostics.add(new Diagnostic(cyclic ? Issue.CYCLE : Issue.DOWNSTREAM_OF_CYCLE,
                        component.members.stream().map(node -> node.name).toList(), null));
            }
            for (Node member : component.members) {
                ordered.add(loads.get(member.name));
            }
            for (Component child : component.children) {
                child.downstream |= cyclic || component.downstream;
                if (--child.pendingParents == 0) {
                    ready.add(child);
                }
            }
        }
        return new Plan(basis, ordered, diagnostics);
    }

    /** Two iterative DFS passes identify strongly connected components without recursion. */
    private static List<Component> components(Collection<Node> nodes) {
        ArrayDeque<Node> finished = new ArrayDeque<>();
        ArrayDeque<Visit> path = new ArrayDeque<>();
        Set<Node> visited = new HashSet<>();
        for (Node root : nodes) {
            if (visited.add(root)) {
                path.push(new Visit(root, root.children.iterator()));
                while (!path.isEmpty()) {
                    Visit visit = path.peek();
                    if (visit.children.hasNext()) {
                        Node child = visit.children.next();
                        if (visited.add(child)) {
                            path.push(new Visit(child, child.children.iterator()));
                        }
                    } else {
                        finished.push(path.pop().node);
                    }
                }
            }
        }

        List<Component> components = new ArrayList<>();
        ArrayDeque<Node> pending = new ArrayDeque<>();
        for (Node root : finished) {
            if (root.component == null) {
                Component component = new Component();
                components.add(component);
                root.component = component;
                pending.push(root);
                while (!pending.isEmpty()) {
                    Node node = pending.pop();
                    component.members.add(node);
                    for (Node parent : node.parents) {
                        if (parent.component == null) {
                            parent.component = component;
                            pending.push(parent);
                        }
                    }
                }
                component.members.sort(Comparator.comparing(node -> node.name, TableName.ORDER));
            }
        }
        return components;
    }

    private record Visit(Node node, Iterator<Node> children) {
    }

    private static final class Node {
        private final TableName name;
        private final Set<Node> children = new HashSet<>();
        private final List<Node> parents = new ArrayList<>();
        private Component component;

        private Node(TableName name) {
            this.name = name;
        }
    }

    private static final class Component {
        private final List<Node> members = new ArrayList<>();
        private final Set<Component> children = new HashSet<>();
        private int pendingParents;
        private boolean downstream;
    }
}
