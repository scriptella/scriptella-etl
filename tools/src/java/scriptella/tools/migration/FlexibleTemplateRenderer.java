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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static scriptella.tools.migration.PortableSchema.*;
import static scriptella.tools.migration.SimpleTemplateRenderer.*;

/** Renders one independently executable ETL per load and explicit progress-table setup SQL. */
public final class FlexibleTemplateRenderer {
    public static final String DEFAULT_PROGRESS_TABLE = "scriptella_migration_progress";

    private FlexibleTemplateRenderer() {
    }

    /** Use the same migration ID and table for every restart of a migration. */
    public record Progress(String migrationId, TableName table) {
        public Progress {
            Objects.requireNonNull(table);
            if (migrationId == null || !migrationId.matches("[a-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Migration ID must contain 1 to 64 lowercase ASCII letters, "
                        + "digits, underscores or hyphens");
            }
        }

        public Progress(String migrationId) {
            this(migrationId, new TableName(null, null, DEFAULT_PROGRESS_TABLE));
        }
    }

    public record Step(String fileName, String stepId, DependencyPlanner.Load load, Template template) {
    }

    public record Templates(String setupSql, List<Step> steps) {
        public Templates {
            steps = List.copyOf(steps);
        }
    }

    /**
     * Uses the same resolved mappings as simple mode. Supply the connection properties
     * externally to each ETL and apply the setup SQL on the target before running the steps.
     */
    public static Templates render(Dialect source, Dialect target, DependencyPlanner.Plan plan,
                                   Map<TableName, List<ColumnMapping>> mappings, List<String> reviewNotes,
                                   Progress progress) {
        return render(source, target, plan, mappings, reviewNotes, progress, null,
                migrationTitle(source, target, null, null));
    }

    static Templates render(Dialect source, Dialect target, DependencyPlanner.Plan plan,
                            Map<TableName, List<ColumnMapping>> mappings, List<String> reviewNotes,
                            Progress progress, String propertiesFile, String migrationTitle) {
        List<String> sharedNotes = reviewPlan(source, target, plan, reviewNotes);
        validateProgressLocation(target, plan, progress.table());
        String progressTable = tableSql(target, progress.table());
        String migrationColumn = quote(target, "migration_id", "progress column");
        String stepColumn = quote(target, "step_id", "progress column");
        String setup = """
                CREATE TABLE %s (
                    %s VARCHAR(64) NOT NULL,
                    %s VARCHAR(64) NOT NULL,
                    PRIMARY KEY (%s, %s)
                )%s;
                """.formatted(progressTable, migrationColumn, stepColumn, migrationColumn, stepColumn,
                usesBackticks(target) ? " ENGINE=InnoDB" : "");

        sharedNotes.add("Apply the progress-table setup SQL on the target before running this step. "
                + "Keep the business inserts and completion record in the same target transaction.");
        sharedNotes.add("Use one runner at a time for migration " + progress.migrationId() + ".");
        int width = Math.max(3, Integer.toString(plan.loads().size()).length());
        String numberPattern = "%0" + width + "d";
        List<Step> steps = new ArrayList<>(plan.loads().size());
        for (DependencyPlanner.Load load : plan.loads()) {
            String sourceName = load.source().name();
            String stepNumber = String.format(Locale.ROOT, numberPattern, steps.size() + 1);
            String fileName = stepNumber + "-" + fileTableName(sourceName) + ".etl.xml";
            String completionTable = xmlText(sourceName.replace("\\", "\\\\").replace("\"", "\\\""));
            String step = stepId(load);
            String migrationValue = "'" + progress.migrationId() + "'";
            String stepValue = "'" + step + "'";
            String check = "SELECT " + stepColumn + " FROM " + progressTable
                    + " WHERE " + migrationColumn + " = " + migrationValue + " AND " + stepColumn + " = " + stepValue;
            String complete = "INSERT INTO " + progressTable + " (" + migrationColumn + ", " + stepColumn
                    + ") VALUES (" + migrationValue + ", " + stepValue + ")";
            StringBuilder elements = new StringBuilder("""

                    <query connection-id="target">
                        %s
                        <script connection-id="migration-control">
                            etl.exit("Step %s already completed: %s");
                        </script>
                    </query>
                """.formatted(xmlText(check), stepNumber, completionTable));
            List<String> diagnostics = new ArrayList<>(sharedNotes);
            appendLoad(elements, source, target, load, mappings, diagnostics);
            elements.append("""

                    <script connection-id="target">
                        %s
                    </script>
                """.formatted(xmlText(complete)));
            String description = migrationTitle + ".\nStep " + stepNumber + ": " + sourceName + ".";
            steps.add(new Step(fileName, step, load, template(elements, diagnostics, true, propertiesFile, description)));
        }
        return new Templates(setup, steps);
    }

    private static String fileTableName(String name) {
        String safeName = name.replaceAll("[^A-Za-z0-9_-]+", "_").toLowerCase(Locale.ROOT);
        // Leave room for the sequence number and extension in a filesystem path component.
        return safeName.substring(0, Math.min(safeName.length(), 80));
    }

    private static void validateProgressLocation(Dialect target, DependencyPlanner.Plan plan, TableName progress) {
        boolean catalogQualified = usesBackticks(target);
        if (catalogQualified && progress.schema() != null) {
            throw new IllegalArgumentException("Use the catalog to specify the progress database for " + target);
        }
        String progressQualifier = sqlQualifier(target, progress);
        for (DependencyPlanner.Load load : plan.loads()) {
            TableName destination = load.target();
            if (!catalogQualified && progress.catalog() != null && !progress.catalog().equals(destination.catalog())) {
                throw new IllegalArgumentException("Progress table catalog must match the target connection catalog");
            }
            String destinationQualifier = sqlQualifier(target, destination);
            if (progress.name().equalsIgnoreCase(destination.name())
                    && (progressQualifier == null || destinationQualifier == null
                    || progressQualifier.equalsIgnoreCase(destinationQualifier))) {
                throw new IllegalArgumentException("Progress table may overlap a target load table " + destination);
            }
        }
    }

    private static String stepId(DependencyPlanner.Load load) {
        // Frame nullable components individually so dots and other name characters cannot collide.
        StringBuilder identity = new StringBuilder();
        for (TableName table : List.of(load.source(), load.target())) {
            appendIdentity(identity, table.catalog());
            appendIdentity(identity, table.schema());
            appendIdentity(identity, table.name());
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(identity.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", e);
        }
    }

    private static void appendIdentity(StringBuilder identity, String name) {
        if (name == null) {
            identity.append("-1:");
        } else {
            identity.append(name.length()).append(':').append(name);
        }
    }
}
