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

import scriptella.tools.migration.MigrationSelection;
import scriptella.tools.migration.PortableSchema;
import scriptella.tools.migration.SimpleTemplateRenderer;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;

import static scriptella.tools.launcher.EtlLauncher.ErrorCode;

final class CreateMigrationCommand {
    private static final Set<String> OPTIONS = Set.of("--source", "--target", "--output", "--include", "--exclude",
            "--source-user", "--source-password-env", "--source-catalog", "--source-schema",
            "--target-user", "--target-password-env", "--target-catalog", "--target-schema");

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
        try {
            options = InspectCommand.parseOptions("create-migration", OPTIONS, arguments);
            sourceEndpoint = InspectCommand.Endpoint.parse(options.values(), "--source", "--source-");
            targetEndpoint = InspectCommand.Endpoint.parse(options.values(), "--target", "--target-");
            path = InspectCommand.outputPath(options.values());
        } catch (InspectCommand.InvalidOption e) {
            err.println(e.getMessage());
            return ErrorCode.UNRECOGNIZED_OPTION;
        }

        PortableSchema source;
        PortableSchema target;
        try {
            source = InspectCommand.inspect(sourceEndpoint, options.includes(), options.excludes());
        } catch (InspectCommand.InspectionFailure e) {
            err.println("Source: " + e.getMessage());
            return ErrorCode.FAILED;
        }
        try {
            target = InspectCommand.inspect(targetEndpoint, Set.of(), Set.of());
        } catch (InspectCommand.InspectionFailure e) {
            err.println("Target: " + e.getMessage());
            return ErrorCode.FAILED;
        }

        SimpleTemplateRenderer.Template template;
        String summary;
        try {
            var selection = MigrationSelection.select(source, target);
            int included = selection.plan().loads().size();
            if (included == 0) {
                selection.diagnostics().forEach(note -> err.println("Review: " + note));
                err.println("No migration ETL written. No selected source table has a usable target mapping.");
                return ErrorCode.FAILED;
            }
            summary = "Included " + included + " table(s), omitted " + selection.omittedTables()
                    + " of " + source.tables().size() + " selected source table(s).";
            var notes = new ArrayList<>(selection.diagnostics());
            notes.add(0, summary);
            template = SimpleTemplateRenderer.render(source.dialect(), target.dialect(),
                    selection.plan(), selection.mappings(), notes);
        } catch (IllegalArgumentException e) {
            err.println("No migration ETL written. " + e.getMessage());
            return ErrorCode.FAILED;
        }
        try {
            InspectCommand.writeNew(path, output -> output.write(template.xml().getBytes(StandardCharsets.UTF_8)));
        } catch (FileAlreadyExistsException e) {
            err.println("The --output destination already exists. Choose a new file.");
            return ErrorCode.FAILED;
        } catch (IOException | SecurityException e) {
            err.println("Unable to write the migration ETL. Check the --output path and permissions.");
            return ErrorCode.FAILED;
        }
        out.println(summary + " Review the template before executing it.");
        template.diagnostics().stream().skip(1).forEach(note -> err.println("Review: " + note));
        return ErrorCode.OK;
    }

    private static void printUsage(PrintStream out) {
        out.println("Usage: scriptella.sh create-migration --source jdbc:... --target jdbc:... --output FILE [options]");
        out.println("  --source-user USER, --target-user USER                  JDBC usernames");
        out.println("  --source-password-env NAME, --target-password-env NAME  Read JDBC passwords from the environment");
        out.println("  --source-catalog NAME, --target-catalog NAME            Default to each connection's current catalog");
        out.println("  --source-schema NAME, --target-schema NAME              Default to each connection's current schema");
        out.println("  --include NAME, --exclude NAME  Select exact source table names (repeat for each name)");
        out.println("The output file must not already exist. Place JDBC driver JARs in the distribution's lib/ directory.");
    }
}
