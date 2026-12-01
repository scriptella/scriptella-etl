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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import static scriptella.tools.migration.PortableSchema.*;

/** Renders resolved table and column mappings as one ordinary Scriptella ETL. */
public final class SimpleTemplateRenderer {
    private SimpleTemplateRenderer() {
    }

    public record ColumnMapping(Column source, Column target) {
        public ColumnMapping {
            Objects.requireNonNull(source);
            Objects.requireNonNull(target);
        }
    }

    /** XML is intended to be written as UTF-8. Review notes also appear in the XML description. */
    public record Template(String xml, List<String> diagnostics) {
        public Template {
            diagnostics = List.copyOf(diagnostics);
        }
    }

    /**
     * Renders a target-aware plan in load order. Each source table has a list of resolved
     * column mappings in projection order. Supply selection, omission and mapping review
     * notes from the caller in reviewNotes. Connection values are external ETL properties.
     * Generic SQL uses at most one catalog scope per endpoint. When a catalog is known,
     * the generated review notes identify the catalog the connection must use.
     */
    public static Template render(Dialect source, Dialect target, DependencyPlanner.Plan plan,
                                  Map<TableName, List<ColumnMapping>> mappings, List<String> reviewNotes) {
        return render(source, target, plan, mappings, reviewNotes, migrationTitle(source, target, null, null));
    }

    public static Template render(Dialect source, Dialect target, DependencyPlanner.Plan plan,
                                  Map<TableName, List<ColumnMapping>> mappings, List<String> reviewNotes,
                                  String migrationTitle) {
        List<String> diagnostics = reviewPlan(source, target, plan, reviewNotes);
        StringBuilder steps = new StringBuilder();
        for (DependencyPlanner.Load load : plan.loads()) {
            appendLoad(steps, source, target, load, mappings, diagnostics);
        }
        return template(steps, diagnostics, false, null, migrationTitle + ".");
    }

    static List<String> reviewPlan(Dialect source, Dialect target, DependencyPlanner.Plan plan,
                                   List<String> reviewNotes) {
        Objects.requireNonNull(source);
        Objects.requireNonNull(target);
        if (plan.loads().isEmpty()) {
            throw new IllegalArgumentException("A nonempty target-aware load plan is required");
        }

        List<String> diagnostics = new ArrayList<>(List.copyOf(reviewNotes));
        if (source != target && (source == Dialect.H2 || target == Dialect.H2)) {
            diagnostics.add(H2DdlDialect.CROSS_ENGINE_REVIEW);
        }
        if (source == Dialect.GENERIC) {
            reviewGenericCatalog("source", plan.loads().stream().map(DependencyPlanner.Load::source).toList(),
                    diagnostics);
        }
        if (target == Dialect.GENERIC) {
            reviewGenericCatalog("target", plan.loads().stream().map(DependencyPlanner.Load::target).toList(),
                    diagnostics);
        }
        for (DependencyPlanner.Diagnostic diagnostic : plan.diagnostics()) {
            diagnostics.add(dependencyNote(diagnostic));
        }
        return diagnostics;
    }

    public static String migrationTitle(Dialect source, Dialect target, String sourceProduct, String targetProduct) {
        return databaseName(source, sourceProduct) + " to " + databaseName(target, targetProduct) + " migration";
    }

    private static String databaseName(Dialect dialect, String product) {
        return switch (dialect) {
            case POSTGRESQL -> "PostgreSQL";
            case MARIADB -> "MariaDB";
            case MYSQL -> "MySQL";
            case H2 -> "H2";
            case ORACLE -> "Oracle";
            case GENERIC -> product == null || product.isBlank() ? "JDBC database" : product.strip().replaceAll("\\s+", " ");
        };
    }

    static Template template(CharSequence steps, List<String> diagnostics, boolean flexible,
                             String propertiesFile, String description) {
        StringBuilder xml = new StringBuilder("""
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE etl SYSTEM "http://scriptella.org/dtd/etl.dtd">
                <etl>
                    <description>
                        %s
                        Review the SQL and target constraints before execution.
                """.formatted(xmlText(description).replace("\n", "\n        ")));
        if (propertiesFile == null) {
            xml.append("""
                            Set source.driver, source.url, source.user, source.password and the corresponding target properties externally.
                            Use empty user or password values when appropriate.
                    """);
        }
        for (String diagnostic : diagnostics) {
            xml.append("        Review: ").append(xmlText(diagnostic)).append('\n');
        }
        xml.append("""
                    </description>
                """);
        if (propertiesFile != null) {
            xml.append("""
                        <properties>
                            <include href="%s"/>
                        </properties>
                    """.formatted(propertiesFile));
        }
        if (propertiesFile == null) {
            xml.append("""
                        <!-- Uncomment to load properties from a file beside this ETL.
                        <properties><include href="migration.properties"/></properties>
                        -->
                    """);
        }
        if (flexible) {
            xml.append("    <connection id=\"migration-control\" driver=\"jexl\"/>\n");
        }
        xml.append("""
                    <connection id="source" driver="${source.driver}" url="${source.url}"%s
                                user="${source.user}" password="${source.password}">
                        keepformat=true
                    </connection>
                    <connection id="target" driver="${target.driver}" url="${target.url}"
                                user="${target.user}" password="${target.password}">
                        keepformat=true
                    </connection>
                """.formatted(flexible ? " lazy-init=\"true\"" : ""));
        return new Template(xml.append(steps).append("</etl>\n").toString(), diagnostics);
    }

    private static void reviewGenericCatalog(String endpoint, List<TableName> tables, List<String> diagnostics) {
        List<String> catalogs = tables.stream().map(TableName::catalog).distinct().toList();
        if (catalogs.size() > 1) {
            throw new IllegalArgumentException("Generic " + endpoint
                    + " SQL cannot qualify tables across catalog scopes " + catalogs
                    + ". Select tables from one catalog.");
        }
        String catalog = catalogs.get(0);
        if (catalog != null) {
            diagnostics.add("Generic " + endpoint + " SQL uses schema and table names. Configure the "
                    + endpoint + " connection to use catalog " + catalog + ".");
        }
    }

    static void appendLoad(StringBuilder xml, Dialect source, Dialect target, DependencyPlanner.Load load,
                           Map<TableName, List<ColumnMapping>> mappings, List<String> diagnostics) {
        List<ColumnMapping> columns = mappings.get(load.source());
        if (columns == null) {
            throw new IllegalArgumentException("Missing column mappings for " + load.source());
        }
        String from = tableSql(source, load.source());
        String into = tableSql(target, load.target());
        Set<String> sourceNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> targetNames = new HashSet<>();
        List<String> projections = new ArrayList<>();
        List<String> destinations = new ArrayList<>();
        List<String> bindings = new ArrayList<>();
        for (ColumnMapping column : columns) {
            sourceNames.add(column.source().name());
        }
        int nextAlias = 1;
        for (ColumnMapping mapping : columns) {
            Column origin = mapping.source();
            Column destination = mapping.target();
            String label = into + " column " + destination.name();
            if (!targetNames.add(destination.name())) {
                throw new IllegalArgumentException("Duplicate mapping for " + label);
            }
            if (Boolean.TRUE.equals(destination.generated()) && !Boolean.TRUE.equals(destination.autoIncrement())) {
                diagnostics.add(label + " is computed and omitted from INSERT.");
                continue;
            }
            if (Boolean.TRUE.equals(destination.autoIncrement())) {
                diagnostics.add(label + " uses an explicit identity value. Review INSERT support and sequence state.");
            }
            if (destination.generated() == null || destination.autoIncrement() == null) {
                diagnostics.add(label + " has incomplete generation metadata. Verify that explicit INSERT is allowed.");
            }
            boolean timePair = origin.type().family() == Family.TIME && destination.type().family() == Family.TIME;
            boolean textTime = timePair && supportsTimeProjection(source, target);
            if (textTime) {
                reviewTime(source, target, origin.type(), destination.type(), label, diagnostics);
            } else {
                if (requiresConversionReview(origin.type(), destination.type())) {
                    diagnostics.add(label + " maps " + typeName(origin.type()) + " to " + typeName(destination.type())
                            + ". Review JDBC conversion and value ranges.");
                }
                if (origin.type().family() == Family.TIME) {
                    diagnostics.add(label + " uses an unverified TIME mapping. Review value ranges and fractional precision.");
                }
            }
            if (Boolean.FALSE.equals(destination.nullable()) && !Boolean.FALSE.equals(origin.nullable())) {
                diagnostics.add(label + " requires a value. Verify that the source contains no NULLs.");
            }

            // JDBC exposes both physical names and aliases to Scriptella's row parameter map.
            String alias;
            do {
                alias = "c" + nextAlias++;
            } while (sourceNames.contains(alias));
            String projection = quote(source, origin.name(), from + " source column");
            String binding = "?{" + alias + "}";
            if (textTime) {
                // Carry the database's TIME representation past the legacy JDBC Time conversion.
                projection = "CAST(" + projection + " AS " + (usesBackticks(source) ? "CHAR" : "VARCHAR") + ")";
                if (target == Dialect.POSTGRESQL) {
                    binding = "CAST(" + binding + " AS TIME)";
                }
            }
            projections.add(projection + " AS " + alias);
            destinations.add(quote(target, destination.name(), into + " target column"));
            bindings.add(binding);
        }
        if (projections.isEmpty()) {
            throw new IllegalArgumentException("No writable mapped columns for " + load.target());
        }
        xml.append("\n    <query connection-id=\"source\">\n        SELECT ")
                .append(xmlText(String.join(", ", projections)))
                .append("\n        FROM ").append(xmlText(from))
                .append("\n        <script connection-id=\"target\">\n            INSERT INTO ")
                .append(xmlText(into)).append(" (").append(xmlText(String.join(", ", destinations)))
                .append(")\n            VALUES (").append(String.join(", ", bindings))
                .append(")\n        </script>\n    </query>\n");
    }

    private static boolean supportsTimeProjection(Dialect source, Dialect target) {
        return source == target && (source == Dialect.POSTGRESQL || source == Dialect.H2 || usesBackticks(source))
                || source == Dialect.POSTGRESQL && usesBackticks(target)
                || usesBackticks(source) && target == Dialect.POSTGRESQL;
    }

    private static void reviewTime(Dialect source, Dialect target, ColumnType origin, ColumnType destination,
                                   String label, List<String> diagnostics) {
        Integer from = origin.temporalPrecision();
        Integer to = destination.temporalPrecision();
        if (from == null || to == null) {
            diagnostics.add(label + " has unknown TIME precision. Verify that the target retains source fractional digits.");
        } else if (to < from) {
            diagnostics.add(label + " has narrower TIME precision (" + to + ") than the source (" + from
                    + "). Fractional digits may be lost.");
        }
        if (usesBackticks(source) && target == Dialect.POSTGRESQL) {
            diagnostics.add(label + " may contain TIME durations outside PostgreSQL's time-of-day range "
                    + "(00:00:00 through 24:00:00). Review the source values.");
        }
    }

    private static boolean requiresConversionReview(ColumnType source, ColumnType target) {
        if (source.family() == Family.CHARACTER && target.family() == Family.CHARACTER
                && source.jdbcCode() != null && source.jdbcCode().equals(target.jdbcCode())
                && source.length() != null && target.length() != null && target.length() >= source.length()) {
            // Drivers can report different DECIMAL_DIGITS for the same character type.
            return false;
        }
        return source.family() == Family.UNKNOWN || source.family() != target.family()
                || !Objects.equals(source.jdbcCode(), target.jdbcCode())
                || !Objects.equals(source.columnSize(), target.columnSize())
                || !Objects.equals(source.decimalDigits(), target.decimalDigits())
                || !Objects.equals(source.unsigned(), target.unsigned());
    }

    private static String typeName(ColumnType type) {
        return type.nativeName() == null ? type.family().name() : type.nativeName();
    }

    private static String dependencyNote(DependencyPlanner.Diagnostic diagnostic) {
        List<TableName> tables = diagnostic.tables();
        String table = tables.get(0).toString();
        String key = diagnostic.constraint() == null ? "" : " (constraint " + diagnostic.constraint() + ")";
        return switch (diagnostic.issue()) {
            case EXCLUDED_PARENT -> table + key + " references excluded parent " + tables.get(1)
                    + ". Verify or preload referenced rows.";
            case MISSING_PARENT -> table + key + " references parent " + tables.get(1)
                    + " absent from target metadata. Verify or preload referenced rows.";
            case SELF_REFERENCE -> table + key + " references itself. Review row order.";
            case CYCLE -> "Foreign key cycle among " + tables + ". Review the load strategy.";
            case DOWNSTREAM_OF_CYCLE -> table + " depends on a foreign key cycle. Review prerequisite loads.";
        };
    }

    static boolean usesBackticks(Dialect dialect) {
        return dialect == Dialect.MARIADB || dialect == Dialect.MYSQL;
    }

    static String tableSql(Dialect dialect, TableName table) {
        String qualifier = sqlQualifier(dialect, table);
        String name = quote(dialect, table.name(), table.toString());
        return qualifier == null ? name : quote(dialect, qualifier, table.toString()) + "." + name;
    }

    static String sqlQualifier(Dialect dialect, TableName table) {
        return usesBackticks(dialect) ? table.catalog() : table.schema();
    }

    static String quote(Dialect dialect, String name, String context) {
        boolean backticks = usesBackticks(dialect);
        // Scriptella scans substitutions even inside quotes and does not tokenize backtick quotes.
        if (name.isEmpty() || name.codePoints().anyMatch(cp -> cp < 0x20 || !isXmlCharacter(cp))
                || name.chars().anyMatch(cp -> "$?;\\".indexOf(cp) >= 0)
                || (backticks && (name.indexOf('"') >= 0 || name.indexOf('\'') >= 0
                || name.contains("--") || name.contains("//") || name.contains("/*")))) {
            throw new IllegalArgumentException("Identifier requires manual SQL rendering in " + context + ": " + name);
        }
        String delimiter = backticks ? "`" : "\"";
        return delimiter + name.replace(delimiter, delimiter + delimiter) + delimiter;
    }

    private static boolean isXmlCharacter(int cp) {
        return cp == '\t' || cp == '\n' || cp == '\r'
                || cp >= 0x20 && cp <= 0xd7ff
                || cp >= 0xe000 && cp <= 0xfffd
                || cp >= 0x10000 && cp <= 0x10ffff;
    }

    static String xmlText(String text) {
        StringBuilder escaped = new StringBuilder(text.length());
        text.codePoints().forEach(cp -> {
            switch (cp) {
                case '&' -> escaped.append("&amp;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                default -> escaped.appendCodePoint(isXmlCharacter(cp) ? cp : 0xfffd);
            }
        });
        return escaped.toString();
    }
}
