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
package scriptella.tools.launcher;

import scriptella.tools.migration.FlexibleMigrationDirectory;
import scriptella.tools.migration.FlexibleTemplateRenderer;
import scriptella.tools.migration.FlexibleTemplateRenderer.Progress;
import scriptella.tools.migration.JdbcSchemaInspector.Inspection;
import scriptella.tools.migration.MigrationSelection;
import scriptella.tools.migration.PortableSchema;
import scriptella.tools.migration.SimpleTemplateRenderer;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static scriptella.tools.launcher.EtlLauncher.ErrorCode;

final class CreateMigrationCommand {
    private static final Set<String> FLEXIBLE_OPTIONS = Set.of(
            "--migration-id", "--progress-table", "--progress-schema", "--progress-catalog");
    private static final Set<String> OPTIONS = Set.of("--source", "--target", "--output", "--include", "--exclude",
            "--source-user", "--source-password-env", "--source-catalog", "--source-schema",
            "--target-user", "--target-password-env", "--target-catalog", "--target-schema", "--mode",
            "--migration-id", "--progress-table", "--progress-schema", "--progress-catalog");

    private CreateMigrationCommand() {
    }

    static ErrorCode run(String[] arguments, PrintStream out, PrintStream err) {
        if (arguments.length == 1 && ("--help".equals(arguments[0]) || "-h".equals(arguments[0]))) {
            printUsage(out);
            return ErrorCode.OK;
        }
        InspectCommand.Arguments options;
        InspectCommand.Endpoint sourceEndpoint;
        InspectCommand.Endpoint targetEndpoint;
        Path path;
        Progress progress;
        try {
            options = InspectCommand.parseOptions("create-migration", OPTIONS, arguments);
            progress = parseProgress(options.values());
            sourceEndpoint = InspectCommand.Endpoint.parse(options.values(), "--source", "--source-");
            targetEndpoint = parseTarget(options.values());
            path = InspectCommand.outputPath(options.values());
        } catch (InspectCommand.InvalidOption | IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println("Run scriptella.sh create-migration --help for usage.");
            return ErrorCode.UNRECOGNIZED_OPTION;
        }

        Inspection sourceInspection;
        Inspection targetInspection;
        try {
            sourceInspection = InspectCommand.inspect(sourceEndpoint, options.includes(), options.excludes());
        } catch (InspectCommand.InspectionFailure e) {
            err.println("Source: " + e.getMessage());
            return ErrorCode.FAILED;
        }
        if (targetEndpoint == null) {
            targetInspection = sourceInspection;
            out.println("No target specified. Using source database metadata for both endpoints.");
        } else {
            try {
                targetInspection = InspectCommand.inspect(targetEndpoint, Set.of(), Set.of());
            } catch (InspectCommand.InspectionFailure e) {
                err.println("Target: " + e.getMessage());
                return ErrorCode.FAILED;
            }
        }

        PortableSchema source = sourceInspection.schema();
        PortableSchema target = targetInspection.schema();
        String migrationTitle = SimpleTemplateRenderer.migrationTitle(source.dialect(), target.dialect(),
                sourceInspection.productName(), targetInspection.productName());
        if (targetEndpoint == null) {
            migrationTitle += ".\nGenerated using source database metadata for both endpoints";
        }
        String artifact = progress == null ? "migration ETL" : "migration directory";
        List<String> diagnostics;
        String summary;
        try {
            var selection = MigrationSelection.select(source, target);
            int included = selection.plan().loads().size();
            var notes = new ArrayList<>(selection.diagnostics());
            notes.addAll(sourceInspection.unmatchedIncludes());
            if (included == 0) {
                notes.forEach(note -> err.println("Review: " + note));
                err.println("No " + artifact + " written. No selected source table has a usable target mapping.");
                return ErrorCode.FAILED;
            }
            summary = "Included " + included + " table(s), omitted " + selection.omittedTables()
                    + " of " + source.tables().size() + " selected source table(s).";
            if (!sourceInspection.unmatchedIncludes().isEmpty()) {
                summary += " Unmatched explicit includes: " + sourceInspection.unmatchedIncludes().size() + ".";
            }
            notes.add(0, summary);
            var sourceTables = new HashSet<PortableSchema.TableName>();
            var targetTables = new HashSet<PortableSchema.TableName>();
            for (var load : selection.plan().loads()) {
                sourceTables.add(load.source());
                targetTables.add(load.target());
            }
            selection.plan().diagnostics().forEach(note -> targetTables.addAll(note.tables()));
            sourceInspection.migrationDiagnostics(sourceTables).forEach(note -> notes.add("Source metadata: " + note));
            if (targetEndpoint != null) {
                targetInspection.migrationDiagnostics(targetTables).forEach(note -> notes.add("Target metadata: " + note));
            }
            if (progress == null) {
                var template = SimpleTemplateRenderer.render(source.dialect(), target.dialect(),
                        selection.plan(), selection.mappings(), notes, migrationTitle);
                InspectCommand.writeNew(path, output -> output.write(template.xml().getBytes(StandardCharsets.UTF_8)));
                diagnostics = template.diagnostics();
            } else {
                diagnostics = FlexibleMigrationDirectory.write(path, source.dialect(), target.dialect(),
                        selection, notes, progress, migrationTitle);
            }
        } catch (IllegalArgumentException e) {
            err.println("No " + artifact + " written. " + e.getMessage());
            return ErrorCode.FAILED;
        } catch (FileAlreadyExistsException e) {
            err.println("The --output destination already exists. Choose a new "
                    + (progress == null ? "file." : "directory."));
            return ErrorCode.FAILED;
        } catch (IOException | SecurityException e) {
            err.println("Unable to write the " + artifact + ". Check the --output path and permissions.");
            return ErrorCode.FAILED;
        }
        if (progress == null) {
            out.println(summary + " Review the template before executing it.");
        } else {
            out.println(summary + " Review the steps before executing them.");
            out.println("Migration ID: " + progress.migrationId());
        }
        diagnostics.stream().skip(1).forEach(note -> err.println("Review: " + note));
        return ErrorCode.OK;
    }

    private static InspectCommand.Endpoint parseTarget(Map<String, String> values)
            throws InspectCommand.InvalidOption {
        if (values.containsKey("--target")) {
            return InspectCommand.Endpoint.parse(values, "--target", "--target-");
        }
        for (String option : values.keySet()) {
            if (option.startsWith("--target-")) {
                throw new InspectCommand.InvalidOption(option + " requires --target");
            }
        }
        return null;
    }

    private static Progress parseProgress(Map<String, String> values) throws InspectCommand.InvalidOption {
        String mode = values.getOrDefault("--mode", "simple");
        if ("simple".equals(mode)) {
            if (FLEXIBLE_OPTIONS.stream().anyMatch(values::containsKey)) {
                throw new InspectCommand.InvalidOption("Migration ID and progress options require --mode flexible");
            }
            return null;
        }
        if (!"flexible".equals(mode)) {
            throw new InspectCommand.InvalidOption("--mode must be simple or flexible");
        }
        for (String option : FLEXIBLE_OPTIONS) {
            if ("".equals(values.get(option))) {
                throw new InspectCommand.InvalidOption("Expected a nonempty value for " + option);
            }
        }
        String id = values.get("--migration-id");
        String table = values.getOrDefault("--progress-table", FlexibleTemplateRenderer.DEFAULT_PROGRESS_TABLE);
        return new Progress(id == null ? UUID.randomUUID().toString() : id,
                new PortableSchema.TableName(values.get("--progress-catalog"), values.get("--progress-schema"), table));
    }

    private static void printUsage(PrintStream out) {
        out.println("Usage: scriptella.sh create-migration --source jdbc:... --output PATH [options]");
        out.println("Reads live JDBC metadata and writes ETL artifacts without copying rows.");
        out.println("  -h, --help  Show this help");
        out.println("  --target URL  Inspect a target database (default: reuse source metadata)");
        out.println("  Target inspection options require --target.");
        out.println("  --source-user USER, --target-user USER                  JDBC usernames");
        out.println("  --source-password-env NAME, --target-password-env NAME  Read JDBC passwords from the environment");
        out.println("  --source-catalog NAME, --target-catalog NAME            Default to each connection's current catalog");
        out.println("  --source-schema NAME, --target-schema NAME              Default to each connection's current schema");
        out.println("  --include NAME, --exclude NAME  Select exact source table names (repeat for each name)");
        out.println("  --mode simple|flexible  Write one ETL (default) or a runnable directory");
        out.println("Flexible mode only:");
        out.println("  --migration-id ID     1-64 lowercase ASCII letters, digits, '_' or '-' (default: a new UUID)");
        out.println("  --progress-table NAME  Default: scriptella_migration_progress");
        out.println("  --progress-schema NAME, --progress-catalog NAME  Qualify the progress table where supported");
        out.println("With no --include, select all source tables in scope. Excludes take precedence.");
        out.println("Use --option=VALUE for values starting with '-'. The output path must be new.");
        out.println("Install the JDBC drivers in lib/. Review omitted tables and Review: messages on stderr.");
        out.println("Validated workflows cover PostgreSQL, MariaDB, MySQL, H2 and Oracle (see the migration guide).");
        out.println("Prepare the target schema first (create-schema --help, then execute-sql --help).");
        out.println("Without --target, check and adjust generated target qualifiers before running.");
        out.println("For simple mode, uncomment the properties include in the generated ETL:");
        out.println("  <properties><include href=\"migration.properties\"/></properties>");
        out.println("Beside the ETL, set source.driver, source.url, source.user and source.password");
        out.println("in migration.properties, plus the corresponding target.* keys. Use empty values");
        out.println("for unused credentials or references such as ${env.DB_PASSWORD} for exported secrets.");
        out.println("For H2, set both driver values to org.h2.Driver.");
        out.println("Run: scriptella.sh migrate.etl.xml  (simple mode has no resume tracking).");
        out.println("Flexible mode: fill in migration.properties, apply setup-progress.sql and follow");
        out.println("the generated README. Re-run the same directory after a failure to skip completed");
        out.println("tables and replay the entire incomplete table. Each table's target writes and");
        out.println("completion marker share a transaction.");
        out.println("Exit: 0 success (artifacts or help, review may remain), 1 generation failure, 3 invalid arguments.");
        out.println("Example:");
        out.println("  scriptella.sh create-migration --source jdbc:h2:./source --source-user sa \\");
        out.println("    --target jdbc:h2:./target --target-user sa --output migrate.etl.xml");
        out.println("Verify target rows with a fresh connection after execution.");
    }
}
