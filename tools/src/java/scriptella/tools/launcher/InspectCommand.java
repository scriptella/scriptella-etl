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

import scriptella.tools.migration.JdbcSchemaInspector;
import scriptella.tools.migration.PortableSchema;
import scriptella.tools.migration.PortableSchemaJson;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.logging.LogManager;
import java.util.regex.Pattern;

import static scriptella.tools.launcher.EtlLauncher.ErrorCode;

final class InspectCommand {
    private static final Set<String> OPTIONS = Set.of("--url", "--output", "--user", "--password-env",
            "--catalog", "--schema", "--include", "--exclude");
    private static final Pattern JDBC_URL = Pattern.compile("jdbc:([a-zA-Z0-9_-]+):.+");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Map<String, String> KNOWN_DRIVERS = Map.of(
            "postgresql", "org.postgresql.Driver",
            "mariadb", "org.mariadb.jdbc.Driver",
            "mysql", "com.mysql.cj.jdbc.Driver",
            "h2", "org.h2.Driver",
            "oracle", "oracle.jdbc.OracleDriver");

    private InspectCommand() {
    }

    static ErrorCode runStandalone(BiFunction<PrintStream, PrintStream, ErrorCode> command) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        // Drivers may print URL fragments and credentials even when their exceptions are handled.
        // The dedicated CLI process emits only the command's own diagnostics.
        LogManager.getLogManager().reset();
        try (var discard = new PrintStream(OutputStream.nullOutputStream())) {
            System.setOut(discard);
            System.setErr(discard);
            return command.apply(out, err);
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
    }

    static ErrorCode run(String[] arguments, PrintStream out, PrintStream err) {
        if (arguments.length == 1 && ("--help".equals(arguments[0]) || "-h".equals(arguments[0]))) {
            printUsage(out);
            return ErrorCode.OK;
        }

        Options options;
        try {
            options = Options.parse(arguments);
        } catch (InvalidOption e) {
            err.println(e.getMessage());
            err.println("Run scriptella.sh inspect --help for usage.");
            return ErrorCode.UNRECOGNIZED_OPTION;
        }

        PortableSchema schema;
        try {
            schema = inspect(options.endpoint(), options.includes(), options.excludes()).schema();
        } catch (InspectionFailure e) {
            err.println(e.getMessage());
            return ErrorCode.FAILED;
        }

        try {
            writeNew(options.output(), output -> PortableSchemaJson.write(schema, output));
        } catch (FileAlreadyExistsException e) {
            err.println("The --output destination already exists. Choose a new file.");
            return ErrorCode.FAILED;
        } catch (IOException | SecurityException e) {
            err.println("Unable to write the schema JSON. Check the --output path and permissions.");
            return ErrorCode.FAILED;
        }
        return ErrorCode.OK;
    }

    @FunctionalInterface
    interface OutputWriter {
        void write(OutputStream output) throws IOException;
    }

    static void writeNew(Path destination, OutputWriter writer) throws IOException {
        var output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try (output) {
            writer.write(output);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(destination);
            } catch (IOException | SecurityException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    static JdbcSchemaInspector.Inspection inspect(Endpoint endpoint, Set<String> includes, Set<String> excludes)
            throws InspectionFailure {
        try {
            Driver driver = findDriver(endpoint.url(), endpoint.protocol());
            try (Connection connection = driver.connect(endpoint.url(), endpoint.properties())) {
                if (connection == null) {
                    throw new InspectionFailure(
                            "The JDBC driver did not accept the supplied URL. Check its syntax and protocol.");
                }
                try {
                    String catalog = endpoint.catalog() == null ? connection.getCatalog() : endpoint.catalog();
                    String namespace = endpoint.schema() == null ? currentSchema(connection) : endpoint.schema();
                    if ("oracle".equals(endpoint.protocol()) && (namespace == null || namespace.isBlank())) {
                        throw new InspectionFailure("Specify the Oracle schema using its exact JDBC metadata spelling.");
                    }
                    return JdbcSchemaInspector.inspectWithProduct(connection, catalog, namespace, includes, excludes);
                } catch (SQLException | RuntimeException e) {
                    throw new InspectionFailure(
                            "Unable to inspect JDBC metadata. Check schema scope and metadata permissions.");
                }
            }
        } catch (SQLException e) {
            throw new InspectionFailure(connectionError(e));
        } catch (LinkageError | RuntimeException e) {
            throw new InspectionFailure(
                    "JDBC driver initialization or execution failed. Check the driver JAR and its dependencies.");
        }
    }

    private static Driver findDriver(String url, String protocol) throws InspectionFailure {
        try {
            return DriverManager.getDriver(url);
        } catch (SQLException e) {
            String expected = KNOWN_DRIVERS.get(protocol);
            if (expected == null) {
                throw new InspectionFailure("No JDBC driver accepted the URL. Check the JDBC protocol and place "
                        + "the appropriate driver JAR in lib/.");
            }
            try {
                Class.forName(expected);
            } catch (ClassNotFoundException missing) {
                throw new InspectionFailure("JDBC driver " + expected + " was not found. Place its JAR in lib/.");
            }
            try {
                return DriverManager.getDriver(url);
            } catch (SQLException rejected) {
                throw new InspectionFailure("The JDBC driver did not accept the supplied URL. Check its syntax and protocol.");
            }
        }
    }

    private static String currentSchema(Connection connection) throws SQLException {
        try {
            return connection.getSchema();
        } catch (SQLFeatureNotSupportedException | AbstractMethodError e) {
            return null;
        }
    }

    // Drivers can include URL fragments and credentials in their exception messages.
    private static String connectionError(SQLException error) {
        String state = error.getSQLState();
        if (state != null && state.startsWith("28")) {
            return "JDBC authentication failed. Check the username and password.";
        }
        if (state != null && state.startsWith("08")) {
            return "JDBC connection failed. Check the server address, port and availability.";
        }
        return "JDBC connection failed. Check the URL syntax, connection settings and database availability.";
    }

    private static void printUsage(PrintStream out) {
        out.println("Usage: scriptella.sh inspect --url jdbc:... --output FILE [options]");
        out.println("Read-only JDBC metadata inspection. Writes a versioned UTF-8 JSON snapshot.");
        out.println("  -h, --help           Show this help");
        out.println("  --user USER          JDBC username");
        out.println("  --password-env NAME  Read the JDBC password from an environment variable");
        out.println("  --catalog NAME       Select a catalog (defaults to the current catalog)");
        out.println("  --schema NAME        Select a schema (defaults to the current schema)");
        out.println("  --include NAME       Include an exact table name (repeat for each name)");
        out.println("  --exclude NAME       Exclude an exact table name (repeat for each name)");
        out.println("With no --include, select all tables in scope. Excludes take precedence.");
        out.println("Use --option=VALUE for values starting with '-'. The output file must be new.");
        out.println("Install the JDBC driver in lib/. The snapshot contains metadata and diagnostics.");
        out.println("Exit: 0 success (snapshot or help), 1 inspection/output failure, 3 invalid arguments.");
        out.println("Example: scriptella.sh inspect --url jdbc:h2:./source --user sa --output source.json");
        out.println("Next: create-schema --help to generate SQL, or inspect the target after migration.");
    }

    private record Options(Endpoint endpoint, Path output, Set<String> includes, Set<String> excludes) {
        static Options parse(String[] arguments) throws InvalidOption {
            var parsed = parseOptions("inspect", OPTIONS, arguments);
            return new Options(Endpoint.parse(parsed.values(), "--url", "--"),
                    outputPath(parsed.values()), parsed.includes(), parsed.excludes());
        }
    }

    record Arguments(Map<String, String> values, Set<String> includes, Set<String> excludes) {
    }

    static Arguments parseOptions(String command, Set<String> allowed, String[] arguments) throws InvalidOption {
        Map<String, String> values = new LinkedHashMap<>();
        Set<String> includes = new LinkedHashSet<>();
        Set<String> excludes = new LinkedHashSet<>();
        for (int i = 0; i < arguments.length; i++) {
            String argument = arguments[i];
            int equals = argument.indexOf('=');
            String option = equals < 0 ? argument : argument.substring(0, equals);
            if (!allowed.contains(option)) {
                throw new InvalidOption("Unrecognized " + command + " option.");
            }
            boolean tableFilter = "--include".equals(option) || "--exclude".equals(option);
            String value;
            if (equals >= 0) {
                value = argument.substring(equals + 1);
            } else if (++i == arguments.length || arguments[i].startsWith("-")) {
                throw new InvalidOption("Missing value for " + option);
            } else {
                value = arguments[i];
            }
            if (tableFilter) {
                if (value.isEmpty()) {
                    throw new InvalidOption("Expected a nonempty literal table name for " + option);
                }
                (option.equals("--include") ? includes : excludes).add(value);
            } else if (values.putIfAbsent(option, value) != null) {
                throw new InvalidOption("Repeated " + command + " option " + option);
            }
        }
        return new Arguments(values, includes, excludes);
    }

    static Path outputPath(Map<String, String> values) throws InvalidOption {
        String output = values.getOrDefault("--output", "");
        if (output.isEmpty()) {
            throw new InvalidOption("--output requires a destination path");
        }
        try {
            return Path.of(output);
        } catch (IllegalArgumentException e) {
            throw new InvalidOption("Invalid --output path");
        }
    }

    record Endpoint(String url, String protocol, Properties properties, String catalog, String schema) {
        static Endpoint parse(Map<String, String> values, String urlOption, String prefix) throws InvalidOption {
            String url = values.getOrDefault(urlOption, "");
            var match = JDBC_URL.matcher(url);
            if (!match.matches()) {
                throw new InvalidOption(urlOption + " requires a JDBC URL (jdbc:protocol:...)");
            }
            Properties properties = new Properties();
            String user = values.get(prefix + "user");
            if (user != null) {
                properties.setProperty("user", user);
            }
            String passwordEnv = values.get(prefix + "password-env");
            if (passwordEnv != null) {
                if (!ENV_NAME.matcher(passwordEnv).matches()) {
                    throw new InvalidOption(prefix + "password-env requires an environment variable name");
                }
                String password = System.getenv(passwordEnv);
                if (password == null) {
                    throw new InvalidOption("Environment variable " + passwordEnv + " (from " + prefix + "password-env) is not set");
                }
                properties.setProperty("password", password);
            }
            return new Endpoint(url, match.group(1), properties, values.get(prefix + "catalog"),
                    values.get(prefix + "schema"));
        }
    }

    static final class InvalidOption extends Exception {
        InvalidOption(String message) {
            super(message);
        }
    }

    static final class InspectionFailure extends Exception {
        InspectionFailure(String message) {
            super(message);
        }
    }
}
