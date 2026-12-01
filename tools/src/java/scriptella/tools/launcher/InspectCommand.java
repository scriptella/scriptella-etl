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
            "h2", "org.h2.Driver");

    private InspectCommand() {
    }

    static ErrorCode runStandalone(String[] arguments) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        // Drivers may print URL fragments and credentials even when their exceptions are handled.
        // The dedicated CLI process emits only the command's own diagnostics.
        LogManager.getLogManager().reset();
        try (var discard = new PrintStream(OutputStream.nullOutputStream())) {
            System.setOut(discard);
            System.setErr(discard);
            return run(arguments, out, err);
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
            return ErrorCode.UNRECOGNIZED_OPTION;
        }

        PortableSchema schema;
        try {
            Driver driver = findDriver(options.url(), options.protocol());
            try (Connection connection = driver.connect(options.url(), options.properties())) {
                if (connection == null) {
                    err.println("The JDBC driver did not accept the supplied URL. Check its syntax and protocol.");
                    return ErrorCode.FAILED;
                }
                try {
                    String catalog = options.catalog() == null ? connection.getCatalog() : options.catalog();
                    String namespace = options.schema() == null ? currentSchema(connection) : options.schema();
                    schema = JdbcSchemaInspector.inspect(connection, catalog, namespace,
                            options.includes(), options.excludes());
                } catch (SQLException | RuntimeException e) {
                    err.println("Unable to inspect JDBC metadata. Check schema scope and metadata permissions.");
                    return ErrorCode.FAILED;
                }
            }
        } catch (DriverUnavailable e) {
            err.println(e.getMessage());
            return ErrorCode.FAILED;
        } catch (SQLException e) {
            err.println(connectionError(e));
            return ErrorCode.FAILED;
        } catch (LinkageError | RuntimeException e) {
            err.println("JDBC driver initialization or execution failed. Check the driver JAR and its dependencies.");
            return ErrorCode.FAILED;
        }

        try {
            writeSnapshot(schema, options.output());
        } catch (FileAlreadyExistsException e) {
            err.println("The --output destination already exists. Choose a new file.");
            return ErrorCode.FAILED;
        } catch (IOException | SecurityException e) {
            err.println("Unable to write the schema JSON. Check the --output path and permissions.");
            return ErrorCode.FAILED;
        }
        return ErrorCode.OK;
    }

    private static void writeSnapshot(PortableSchema schema, Path destination) throws IOException {
        var output = Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        try (output) {
            PortableSchemaJson.write(schema, output);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(destination);
            } catch (IOException | SecurityException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private static Driver findDriver(String url, String protocol) throws DriverUnavailable {
        try {
            return DriverManager.getDriver(url);
        } catch (SQLException e) {
            String expected = KNOWN_DRIVERS.get(protocol);
            if (expected == null) {
                throw new DriverUnavailable("No JDBC driver accepted the URL. Check the JDBC protocol and place "
                        + "the appropriate driver JAR in lib/.");
            }
            try {
                Class.forName(expected);
            } catch (ClassNotFoundException missing) {
                throw new DriverUnavailable("JDBC driver " + expected + " was not found. Place its JAR in lib/.");
            }
            try {
                return DriverManager.getDriver(url);
            } catch (SQLException rejected) {
                throw new DriverUnavailable("The JDBC driver did not accept the supplied URL. Check its syntax and protocol.");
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
        out.println("  --user USER          JDBC username");
        out.println("  --password-env NAME  Read the JDBC password from an environment variable");
        out.println("  --catalog NAME       Select a catalog (defaults to the current catalog)");
        out.println("  --schema NAME        Select a schema (defaults to the current schema)");
        out.println("  --include NAME       Include an exact table name (repeat for each name)");
        out.println("  --exclude NAME       Exclude an exact table name (repeat for each name)");
        out.println("The output file must not already exist. Use --include=NAME or --exclude=NAME for names starting with '-'.");
        out.println("Place external JDBC driver JARs in the distribution's lib/ directory.");
    }

    private record Options(String url, String protocol, Path output, Properties properties, String catalog,
                           String schema, Set<String> includes, Set<String> excludes) {
        static Options parse(String[] arguments) throws InvalidOption {
            Map<String, String> values = new LinkedHashMap<>();
            Set<String> includes = new LinkedHashSet<>();
            Set<String> excludes = new LinkedHashSet<>();
            for (int i = 0; i < arguments.length; i++) {
                String argument = arguments[i];
                int equals = argument.indexOf('=');
                String option = equals < 0 ? argument : argument.substring(0, equals);
                if (!OPTIONS.contains(option)) {
                    throw new InvalidOption("Unrecognized inspect option. Run inspect --help for usage.");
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
                    throw new InvalidOption("Repeated inspect option " + option);
                }
            }
            String url = values.getOrDefault("--url", "");
            var match = JDBC_URL.matcher(url);
            if (!match.matches()) {
                throw new InvalidOption("inspect requires --url with a JDBC URL (jdbc:protocol:...)");
            }
            String output = values.getOrDefault("--output", "");
            if (output.isEmpty()) {
                throw new InvalidOption("inspect requires --output with a JSON destination");
            }
            Path path;
            try {
                path = Path.of(output);
            } catch (IllegalArgumentException e) {
                throw new InvalidOption("Invalid --output path");
            }
            Properties properties = new Properties();
            String user = values.get("--user");
            if (user != null) {
                properties.setProperty("user", user);
            }
            String passwordEnv = values.get("--password-env");
            if (passwordEnv != null) {
                if (!ENV_NAME.matcher(passwordEnv).matches()) {
                    throw new InvalidOption("--password-env requires an environment variable name");
                }
                String password = System.getenv(passwordEnv);
                if (password == null) {
                    throw new InvalidOption("The --password-env variable is not set");
                }
                properties.setProperty("password", password);
            }
            return new Options(url, match.group(1), path, properties, values.get("--catalog"),
                    values.get("--schema"), includes, excludes);
        }
    }

    private static final class InvalidOption extends Exception {
        InvalidOption(String message) {
            super(message);
        }
    }

    private static final class DriverUnavailable extends Exception {
        DriverUnavailable(String message) {
            super(message);
        }
    }
}
