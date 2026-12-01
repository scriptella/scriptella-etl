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

import scriptella.tools.migration.PortableSchema;
import scriptella.tools.migration.SchemaDdlRenderer;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.Set;

import static scriptella.tools.launcher.EtlLauncher.ErrorCode;
import static scriptella.tools.migration.PortableSchema.Dialect;

final class CreateSchemaCommand {
    private static final Set<String> OPTIONS = Set.of("--source", "--output", "--dialect", "--include", "--exclude",
            "--source-user", "--source-password-env", "--source-catalog", "--source-schema");

    private CreateSchemaCommand() {
    }

    static ErrorCode run(String[] arguments, PrintStream out, PrintStream err) {
        if (arguments.length == 1 && Set.of("--help", "-h").contains(arguments[0])) {
            out.println("Usage: scriptella.sh create-schema --source jdbc:... --output schema.sql [options]");
            out.println("Reads live JDBC metadata and writes UTF-8 DDL without applying it.");
            out.println("  -h, --help  Show this help");
            out.println("  --dialect postgresql|mariadb|mysql|h2|oracle  Default: the source dialect, if supported");
            out.println("  --source-user USER, --source-password-env NAME  JDBC username and password variable");
            out.println("  --source-catalog NAME, --source-schema NAME  Default: current JDBC catalog and schema");
            out.println("  --include NAME, --exclude NAME  Select exact source table names (repeat for each name)");
            out.println("With no --include, select all tables in scope. Excludes take precedence.");
            out.println("Use --option=VALUE for values starting with '-'. The output file must be new.");
            out.println("Install the JDBC driver in lib/. Review the SQL and any Review: messages on stderr.");
            out.println("Exit: 0 success (SQL or help, review may remain), 1 generation failure, 3 invalid arguments.");
            out.println("Example: scriptella.sh create-schema --source jdbc:h2:./source --source-user sa --output schema.sql");
            out.println("Next: use execute-sql --no-substitution to apply reviewed DDL, then create-migration --help.");
            return ErrorCode.OK;
        }
        InspectCommand.Arguments options;
        InspectCommand.Endpoint endpoint;
        Path path;
        Dialect dialect;
        try {
            options = InspectCommand.parseOptions("create-schema", OPTIONS, arguments);
            endpoint = InspectCommand.Endpoint.parse(options.values(), "--source", "--source-");
            path = InspectCommand.outputPath(options.values());
            dialect = switch (options.values().getOrDefault("--dialect", "")) {
                case "postgresql" -> Dialect.POSTGRESQL;
                case "mariadb" -> Dialect.MARIADB;
                case "mysql" -> Dialect.MYSQL;
                case "h2" -> Dialect.H2;
                case "oracle" -> Dialect.ORACLE;
                default -> {
                    if (options.values().containsKey("--dialect")) {
                        throw new InspectCommand.InvalidOption("--dialect must be postgresql, mariadb, mysql, h2, or oracle");
                    }
                    yield null;
                }
            };
        } catch (InspectCommand.InvalidOption | IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println("Run scriptella.sh create-schema --help for usage.");
            return ErrorCode.UNRECOGNIZED_OPTION;
        }
        try {
            PortableSchema schema = InspectCommand.inspect(endpoint, options.includes(), options.excludes()).schema();
            if (schema.tables().isEmpty()) {
                schema.diagnostics().forEach(note -> err.println("Review: " + note));
            }
            var ddl = SchemaDdlRenderer.render(schema, dialect == null ? schema.dialect() : dialect);
            InspectCommand.writeNew(path, output -> output.write(ddl.sql().getBytes(StandardCharsets.UTF_8)));
            ddl.diagnostics().forEach(note -> err.println("Review: " + note));
            out.println("Generated DDL for " + schema.tables().size() + " table(s). Review the SQL before applying it.");
            return ErrorCode.OK;
        } catch (InspectCommand.InspectionFailure | IllegalArgumentException e) {
            err.println("No schema SQL written. " + e.getMessage());
        } catch (FileAlreadyExistsException e) {
            err.println("The --output destination already exists. Choose a new file.");
        } catch (IOException | SecurityException e) {
            err.println("Unable to write schema SQL. Check the --output path and permissions.");
        }
        return ErrorCode.FAILED;
    }
}
