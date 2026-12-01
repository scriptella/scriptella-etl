/*
 * Copyright 2006-2012 The Scriptella Project Team.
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

import scriptella.DBTestCase;
import scriptella.core.SystemException;
import scriptella.execution.EtlExecutor;
import scriptella.execution.EtlExecutorException;
import scriptella.tools.migration.PortableSchemaJson;
import scriptella.tools.template.TemplateManagerTest;
import scriptella.util.IOUtils;

import javax.management.MBeanServer;
import javax.management.MalformedObjectNameException;
import javax.management.ObjectName;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests for {@link EtlLauncher}.
 *
 * @author Fyodor Kupolov
 * @version 1.0
 */
public class EtlLauncherTest extends DBTestCase {

    public void testInspectCommandExportsSelectedH2Metadata() throws Exception {
        String url = "jdbc:h2:mem:launcher_inspect";
        var directory = Files.createTempDirectory("scriptella-inspect");
        var output = directory.resolve("schema.json");
        try (var connection = DriverManager.getConnection(url, "fixture_user", "fixture_password");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE \"--order_%\" (id INTEGER PRIMARY KEY)");
            statement.execute("CREATE TABLE ignored (id INTEGER)");
            var launcher = new CapturingLauncher();
            // H2 requires the same credentials on each connection. Use a URL parameter for this fixture only.
            assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"inspect",
                    "--url", url + ";PASSWORD=fixture_password", "--user", "fixture_user",
                    "--include=--order_%", "--output", output.toString()}));
            assertEquals("", launcher.errText());
            String json = Files.readString(output);
            assertFalse(json.contains(url));
            assertFalse(json.contains("fixture_user"));
            assertFalse(json.contains("fixture_password"));
            try (var input = Files.newInputStream(output)) {
                var snapshot = PortableSchemaJson.read(input);
                assertEquals(1, snapshot.tables().size());
                assertEquals("--order_%", snapshot.tables().get(0).name().name());
            }
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(directory);
        }
    }

    public void testInspectPreservesExistingOutput() throws Exception {
        var output = Files.createTempFile("scriptella-inspect-existing", ".json");
        try {
            Files.writeString(output, "customized schema");
            var launcher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.FAILED, launcher.launch(new String[]{"inspect",
                    "--url", "jdbc:h2:mem:launcher_inspect_existing", "--output", output.toString()}));
            assertTrue(launcher.errText().contains("destination already exists"));
            assertEquals("customized schema", Files.readString(output));
        } finally {
            Files.deleteIfExists(output);
        }
    }

    public void testInspectRejectsOptionLikeOutputValue() {
        var launcher = new CapturingLauncher();
        assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION, launcher.launch(new String[]{"inspect",
                "--url", "jdbc:h2:mem:launcher_inspect", "--output", "--unknown"}));
        assertTrue(launcher.errText().contains("Missing value for --output"));
    }

    public void testMigrationArgumentErrorsPointToCommandHelp() {
        var launcher = new CapturingLauncher();
        for (String command : List.of("inspect", "create-schema", "create-migration")) {
            launcher.reset();
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION, launcher.launch(new String[]{command}));
            assertEquals("", launcher.outText());
            assertTrue(launcher.errText().contains("requires a JDBC URL"));
            assertTrue(launcher.errText().contains("scriptella.sh " + command + " --help"));
        }
    }

    public void testCreateSchemaValidatesDialectAndUnqualifiedNames() throws Exception {
        String url = "jdbc:h2:mem:launcher_schema";
        var directory = Files.createTempDirectory("scriptella-create-schema");
        var output = directory.resolve("schema.sql");
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE \"--order_%\" (id INTEGER PRIMARY KEY)");
            var launcher = new CapturingLauncher();
            String[] arguments = {"create-schema", "--source", url, "--source-user", "sa", "--include=--order_%",
                    "--output", output.toString()};
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION, launcher.launch(new String[]{
                    "create-schema", "--source", url, "--source-user", "sa", "--dialect", "sqlite", "--output", output.toString()}));
            assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{
                    "create-schema", "--source", url, "--source-user", "sa", "--include=--order_%", "--dialect", "h2",
                    "--output", output.toString()}));
            assertEquals(EtlLauncher.ErrorCode.FAILED, launcher.launch(arguments));
            assertTrue(launcher.errText().contains("already exists"));
            assertTrue(Files.readString(output).contains("CREATE TABLE \"--order_%\" ("));
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(directory);
        }
    }

    public void testH2MigrationFromLiveSchema() throws Exception {
        var root = Files.createTempDirectory("scriptella-h2-migration");
        String sourceUrl = "jdbc:h2:file:" + root.resolve("source");
        String targetUrl = "jdbc:h2:file:" + root.resolve("target");
        var snapshotPath = root.resolve("schema.json");
        var ddl = root.resolve("schema.sql");
        var migration = root.resolve("migrate.etl.xml");
        var launcher = new CapturingLauncher();
        try {
            try (var source = DriverManager.getConnection(sourceUrl, "sa", "");
                 var sql = source.createStatement()) {
                sql.execute("""
                        CREATE TABLE "z Parent" (
                            "Id" BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                            "select" VARCHAR(40) NOT NULL DEFAULT 'O''Brien',
                            enabled BOOLEAN DEFAULT TRUE,
                            amount DECIMAL(12,2) DEFAULT 12.50,
                            payload VARBINARY(30),
                            "DAY" DATE,
                            moment TIMESTAMP(9)
                        );
                        CREATE TABLE "a Child" (
                            pid BIGINT REFERENCES "z Parent" ("Id") ON DELETE CASCADE,
                            seq INTEGER,
                            note CHAR(4),
                            PRIMARY KEY (pid, seq)
                        );
                        CREATE TABLE "b Detail" (
                            pid BIGINT, seq INTEGER, line INTEGER,
                            PRIMARY KEY (seq, pid, line),
                            FOREIGN KEY (pid, seq) REFERENCES "a Child" (pid, seq)
                        );
                        CREATE TABLE "edge" (
                            id INTEGER PRIMARY KEY,
                            u UUID, j JSON, a INTEGER ARRAY,
                            computed INTEGER GENERATED ALWAYS AS (1 + 2),
                            created TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                        );
                        INSERT INTO "z Parent" ("Id", payload, "DAY", moment) OVERRIDING SYSTEM VALUE
                            VALUES (41, X'00FF80', DATE '2026-01-02', TIMESTAMP '2026-01-02 03:04:05.123456789');
                        INSERT INTO "z Parent" ("Id", "select", enabled, amount) OVERRIDING SYSTEM VALUE
                            VALUES (42, 'Grüße', FALSE, NULL);
                        INSERT INTO "a Child" VALUES (41, 1, NULL), (41, 2, ''), (42, 1, 'é');
                        INSERT INTO "b Detail" VALUES (41, 2, 3);
                        """);
            }
            assertCommand(launcher, "inspect", "--url", sourceUrl, "--user", "sa", "--output", snapshotPath.toString());
            try (var input = Files.newInputStream(snapshotPath)) {
                var snapshot = PortableSchemaJson.read(input);
                assertEquals("H2", snapshot.dialect().name());
                assertEquals(4, snapshot.tables().size());
            }

            assertCommand(launcher, "create-schema", "--source", sourceUrl, "--source-user", "sa",
                    "--output", ddl.toString());
            String review = launcher.errText();
            for (String note : List.of("GENERATED BY DEFAULT AS IDENTITY", "unsupported type UUID",
                    "unsupported type JSON", "unsupported type INTEGER ARRAY", "missing generation expression",
                    "omitted its source default")) {
                assertTrue(review, review.contains(note));
            }
            assertCommand(launcher, "execute-sql", "--url", targetUrl, "--user", "sa", "--no-jmx", ddl.toString());
            assertCommand(launcher, "create-migration", "--source", sourceUrl, "--source-user", "sa",
                    "--target", targetUrl, "--target-user", "sa", "--exclude", "edge", "--output", migration.toString());
            Files.writeString(root.resolve("migration.properties"), """
                    source.driver=org.h2.Driver
                    source.url=%s
                    source.user=sa
                    source.password=
                    target.driver=org.h2.Driver
                    target.url=%s
                    target.user=sa
                    target.password=
                    """.formatted(sourceUrl, targetUrl));
            Files.writeString(migration, Files.readString(migration).replace("</description>", """
                    </description>
                        <properties><include href="migration.properties"/></properties>
                    """));
            assertCommand(launcher, "--no-jmx", migration.toString());

            try (var target = DriverManager.getConnection(targetUrl, "sa", "");
                 var sql = target.createStatement()) {
                try (var rows = sql.executeQuery("SELECT * FROM \"z Parent\" ORDER BY \"Id\"")) {
                    assertTrue(rows.next());
                    assertEquals(41L, rows.getLong("Id"));
                    assertEquals("O'Brien", rows.getString("select"));
                    assertEquals(Boolean.TRUE, rows.getObject("ENABLED"));
                    assertEquals(new java.math.BigDecimal("12.50"), rows.getBigDecimal("AMOUNT"));
                    assertEquals("00ff80", java.util.HexFormat.of().formatHex(rows.getBytes("PAYLOAD")));
                    assertEquals("2026-01-02", rows.getDate("DAY").toString());
                    assertEquals("2026-01-02 03:04:05.123456789", rows.getTimestamp("MOMENT").toString());
                    assertTrue(rows.next());
                    assertEquals(42L, rows.getLong("Id"));
                    assertEquals("Grüße", rows.getString("select"));
                    assertEquals(Boolean.FALSE, rows.getObject("ENABLED"));
                    for (String column : List.of("AMOUNT", "PAYLOAD", "DAY", "MOMENT")) {
                        assertNull(rows.getObject(column));
                    }
                    assertFalse(rows.next());
                }
                try (var rows = sql.executeQuery("SELECT * FROM \"a Child\" ORDER BY pid, seq")) {
                    for (Object[] expected : new Object[][]{{41L, 1, null}, {41L, 2, "    "}, {42L, 1, "é   "}}) {
                        assertTrue(rows.next());
                        for (int i = 0; i < expected.length; i++) {
                            assertEquals(expected[i], rows.getObject(i + 1));
                        }
                    }
                    assertFalse(rows.next());
                }
                try (var rows = sql.executeQuery("SELECT * FROM \"b Detail\"")) {
                    assertTrue(rows.next());
                    assertEquals(41L, rows.getLong("PID"));
                    assertEquals(2, rows.getInt("SEQ"));
                    assertEquals(3, rows.getInt("LINE"));
                    assertFalse(rows.next());
                }
                assertH2Constraint(sql, "INSERT INTO \"a Child\" VALUES (41, 1, NULL)", "23505");
                assertH2Constraint(sql, "INSERT INTO \"b Detail\" VALUES (42, 2, 3)", "23506");
                sql.execute("DELETE FROM \"z Parent\" WHERE \"Id\" = 42");
                try (var rows = sql.executeQuery("SELECT COUNT(*) FROM \"a Child\" WHERE pid = 42")) {
                    assertTrue(rows.next());
                    assertEquals(0, rows.getInt(1));
                }
                sql.execute("INSERT INTO \"z Parent\" DEFAULT VALUES");
                sql.execute("ALTER TABLE \"z Parent\" ALTER COLUMN \"Id\" RESTART WITH 43");
                sql.execute("INSERT INTO \"z Parent\" DEFAULT VALUES");
                try (var rows = sql.executeQuery("SELECT \"Id\", \"select\", amount FROM \"z Parent\" ORDER BY \"Id\"")) {
                    for (long id : new long[]{1, 41, 43}) {
                        assertTrue(rows.next());
                        assertEquals(id, rows.getLong(1));
                        assertEquals("O'Brien", rows.getString(2));
                        assertEquals("12.50", rows.getString(3));
                    }
                    assertFalse(rows.next());
                }
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private static void assertCommand(CapturingLauncher launcher, String... arguments) {
        launcher.reset();
        var actual = launcher.launch(arguments);
        assertEquals(launcher.errText(), EtlLauncher.ErrorCode.OK, actual);
    }

    private static void assertH2Constraint(java.sql.Statement sql, String command, String state) throws SQLException {
        try {
            sql.execute(command);
            fail("Expected SQLState " + state + " for " + command);
        } catch (SQLException e) {
            assertEquals(state, e.getSQLState());
        }
    }

    public void testCreateMigrationSelectsAndExecutesLiveMappings() throws Exception {
        String sourceUrl = "jdbc:h2:mem:launcher_migration_source";
        String targetUrl = "jdbc:h2:mem:launcher_migration_target";
        var directory = Files.createTempDirectory("scriptella-create-migration");
        var output = directory.resolve("migrate.etl.xml");
        try (var source = DriverManager.getConnection(sourceUrl, "fixture_user", "fixture_password");
             var target = DriverManager.getConnection(targetUrl, "sa", "");
             var from = source.createStatement();
             var to = target.createStatement()) {
            from.execute("CREATE SCHEMA old_data");
            to.execute("CREATE SCHEMA new_data");
            from.execute("CREATE TABLE old_data.z_parent (id INT, original INT)");
            from.execute("""
                    CREATE TABLE old_data.a_child (ref INT, "Value" INT)
                    """);
            from.execute("CREATE TABLE old_data.missing_target (id INT)");
            from.execute("CREATE TABLE old_data.needs_value (id INT)");
            from.execute("CREATE TABLE old_data.excluded (id INT)");
            from.execute("CREATE TABLE old_data.ambiguous (id INT)");
            from.execute("CREATE TABLE old_data.unsafe (id INT)");
            from.execute("INSERT INTO old_data.z_parent VALUES (41, 200)");
            from.execute("INSERT INTO old_data.a_child VALUES (41, 7)");

            to.execute("CREATE TABLE new_data.z_parent (id INT PRIMARY KEY, extra INT NOT NULL DEFAULT 8)");
            to.execute("""
                    CREATE TABLE new_data."a_child" (ref INT REFERENCES new_data.z_parent(id), "value" BIGINT,
                        computed BIGINT GENERATED ALWAYS AS ("value" * 2))
                    """);
            to.execute("CREATE TABLE new_data.needs_value (id INT, other INT NOT NULL)");
            to.execute("CREATE TABLE new_data.excluded (id INT)");
            to.execute("CREATE TABLE new_data.target_only (id INT)");
            to.execute("CREATE TABLE new_data.\"Ambiguous\" (id INT)");
            to.execute("CREATE TABLE new_data.\"ambiguous\" (id INT)");
            to.execute("CREATE TABLE new_data.unsafe (\"i$d\" INT)");
            from.execute("ALTER TABLE old_data.unsafe RENAME COLUMN id TO \"i$d\"");

            var launcher = new CapturingLauncher();
            String[] args = {"create-migration", "--source", sourceUrl + ";PASSWORD=fixture_password",
                    "--source-user", "fixture_user", "--source-schema", "OLD_DATA",
                    "--target", targetUrl, "--target-user", "sa", "--target-schema", "NEW_DATA",
                    "--include", "A_CHILD", "--include", "Z_PARENT", "--include", "NEEDS_VALUE",
                    "--include", "MISSING_TARGET", "--include", "EXCLUDED", "--exclude", "EXCLUDED",
                    "--include", "AMBIGUOUS", "--include", "UNSAFE", "--include", "NOT_FOUND",
                    "--output", output.toString()};
            var result = launcher.launch(args);
            assertEquals(launcher.errText(), EtlLauncher.ErrorCode.OK, result);
            String xml = Files.readString(output);
            assertTrue(launcher.outText().contains("Included 2 table(s), omitted 4 of 6"));
            assertTrue(launcher.outText().contains("Unmatched explicit includes: 1."));
            assertTrue(xml.contains("H2 to H2 migration.\n        Review the SQL and target constraints"));
            for (String review : List.of("no matching target table", "requires an unambiguous mapped source value",
                    "ambiguous case-insensitive target match", "Identifier requires manual SQL rendering",
                    "Case-insensitive table match", "Case-insensitive column match", "Included table not found",
                    "computed and omitted", "omitted from SELECT", "Review JDBC conversion")) {
                assertTrue(review, xml.contains(review));
                assertTrue(review, launcher.errText().contains(review));
            }
            assertFalse(xml.contains("EXCLUDED"));
            assertFalse(xml.contains("TARGET_ONLY"));
            assertFalse(xml.contains("fixture_user"));
            assertFalse(xml.contains("fixture_password"));
            assertFalse(xml.contains(sourceUrl));
            assertFalse(xml.contains(targetUrl));
            try (var rows = to.executeQuery("SELECT COUNT(*) FROM new_data.z_parent")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
            launcher.reset();
            assertEquals(EtlLauncher.ErrorCode.FAILED, launcher.launch(args));
            assertTrue(launcher.errText().contains("destination already exists"));
            assertEquals(xml, Files.readString(output));

            EtlExecutor.newExecutor(output.toUri().toURL(), Map.of(
                    "source.driver", "org.h2.Driver", "source.url", sourceUrl,
                    "source.user", "fixture_user", "source.password", "fixture_password",
                    "target.driver", "org.h2.Driver", "target.url", targetUrl,
                    "target.user", "sa", "target.password", "")).execute();
            try (var rows = to.executeQuery("""
                    SELECT p.id, p.extra, c."value", c.computed
                    FROM new_data.z_parent p JOIN new_data."a_child" c ON p.id = c.ref
                    """)) {
                assertTrue(rows.next());
                assertEquals(41, rows.getInt(1));
                assertEquals(8, rows.getInt(2));
                assertEquals(7, rows.getInt(3));
                assertEquals(14, rows.getInt(4));
                assertFalse(rows.next());
            }
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(directory);
        }
    }

    public void testCreateMigrationReusesSourceInspectionOnlyWhenTargetIsOmitted() throws Exception {
        String url = "jdbc:h2:mem:launcher_counted_migration";
        String alias = "jdbc:counted:launcher_migration";
        var connections = new AtomicInteger();
        var driver = new org.h2.Driver() {
            @Override
            public boolean acceptsURL(String candidate) {
                return alias.equals(candidate);
            }

            @Override
            public Connection connect(String candidate, Properties properties) throws SQLException {
                if (!acceptsURL(candidate)) {
                    return null;
                }
                connections.incrementAndGet();
                return super.connect(url, properties);
            }
        };
        var root = Files.createTempDirectory("scriptella-migrate-source");
        try (var connection = DriverManager.getConnection(url, "sa", "");
             var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE ITEMS (ID INT PRIMARY KEY)");
            DriverManager.registerDriver(driver);

            var launcher = new CapturingLauncher();
            var simple = root.resolve("source-only.etl.xml");
            var flexible = root.resolve("flexible");
            var explicit = root.resolve("explicit.etl.xml");
            String info = "No target specified. Using source database metadata for both endpoints.";
            String description = "Generated using source database metadata for both endpoints.";

            assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"create-migration",
                    "--source", alias, "--source-user", "sa", "--output", simple.toString()}));
            assertEquals(1, connections.get());
            assertTrue(launcher.outText().contains(info));
            assertFalse(launcher.errText().contains(info));
            assertTrue(Files.readString(simple).contains("H2 to H2 migration.\n        " + description));

            launcher.reset();
            assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"create-migration",
                    "--source", alias, "--source-user", "sa", "--mode", "flexible", "--output", flexible.toString()}));
            assertEquals(2, connections.get());
            assertTrue(launcher.outText().contains(info));
            assertTrue(Files.readString(flexible.resolve("001-items.etl.xml"))
                    .contains("H2 to H2 migration.\n        " + description + "\n        Step 001: ITEMS."));

            launcher.reset();
            assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"create-migration",
                    "--source", alias, "--source-user", "sa", "--target", alias, "--target-user", "sa",
                    "--output", explicit.toString()}));
            assertEquals(4, connections.get());
            assertFalse(launcher.outText().contains(info));
            assertFalse(Files.readString(explicit).contains(description));
        } finally {
            DriverManager.deregisterDriver(driver);
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    public void testCreateMigrationRejectsTargetOptionsWithoutTarget() {
        var launcher = new CapturingLauncher();
        for (String option : List.of("--target-user", "--target-password-env", "--target-catalog", "--target-schema")) {
            launcher.reset();
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION, launcher.launch(new String[]{"create-migration",
                    "--source", "jdbc:unavailable:fixture", option, "fixture", "--output", "unused.etl.xml"}));
            assertTrue(launcher.errText().contains(option + " requires --target"));
        }
    }

    public void testCreateMigrationFailsWithoutUsableMappings() throws Exception {
        String sourceUrl = "jdbc:h2:mem:launcher_migration_unmatched";
        var directory = Files.createTempDirectory("scriptella-create-migration");
        var output = directory.resolve("migrate.etl.xml");
        try (var source = DriverManager.getConnection(sourceUrl);
             var statement = source.createStatement()) {
            statement.execute("CREATE TABLE unmatched (id INT)");
            var launcher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.FAILED, launcher.launch(new String[]{"create-migration",
                    "--source", sourceUrl, "--target", "jdbc:h2:mem:launcher_migration_empty",
                    "--output", output.toString()}));
            assertTrue(launcher.errText().contains("no matching target table"));
            assertFalse(Files.exists(output));
        } finally {
            Files.deleteIfExists(output);
            Files.deleteIfExists(directory);
        }
    }

    public void testCreateFlexibleMigrationSharesPropertiesAndPreservesProgress() throws Exception {
        String sourceUrl = "jdbc:h2:mem:launcher_flexible_source";
        String targetUrl = "jdbc:h2:mem:launcher_flexible_target";
        var root = Files.createTempDirectory("scriptella-flexible");
        var output = root.resolve("migration with spaces");
        var subset = root.resolve("child only");
        try (var source = DriverManager.getConnection(sourceUrl, "fixture_user", "fixture_password");
             var target = DriverManager.getConnection(targetUrl, "sa", "");
             var from = source.createStatement();
             var to = target.createStatement()) {
            from.execute("CREATE TABLE Z_PARENT (ID INT PRIMARY KEY)");
            from.execute("CREATE TABLE A_CHILD (PARENT_ID INT REFERENCES Z_PARENT(ID))");
            from.execute("INSERT INTO Z_PARENT VALUES (41)");
            from.execute("INSERT INTO A_CHILD VALUES (41)");
            var launcher = new CapturingLauncher();
            var ddl = root.resolve("schema.sql");
            assertCommand(launcher, "create-schema", "--source", sourceUrl + ";PASSWORD=fixture_password",
                    "--source-user", "fixture_user", "--output", ddl.toString());
            to.execute(Files.readString(ddl));
            to.execute("CREATE SCHEMA CONTROL");
            List<String> args = List.of("create-migration", "--mode", "flexible",
                    "--source", sourceUrl + ";PASSWORD=fixture_password", "--source-user", "fixture_user",
                    "--target", targetUrl, "--target-user", "sa", "--progress-schema", "CONTROL",
                    "--progress-table", "steps", "--migration-id", "cutover");
            var full = new ArrayList<>(args);
            full.addAll(List.of("--output", output.toString()));
            assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(full.toArray(String[]::new)));
            assertTrue(launcher.outText().contains("Migration ID: cutover"));
            try (var files = Files.list(output)) {
                assertEquals(List.of("001-z_parent.etl.xml", "002-a_child.etl.xml", "README.md", "migration.properties",
                        "run-migration.sh", "setup-progress.sql"),
                        files.map(file -> file.getFileName().toString()).sorted().toList());
            }
            String parent = Files.readString(output.resolve("001-z_parent.etl.xml"));
            String child = Files.readString(output.resolve("002-a_child.etl.xml"));
            assertTrue(child.contains("H2 to H2 migration.\n        Step 002: A_CHILD."));
            assertTrue(child.contains("Step 002 already completed: A_CHILD"));
            String runner = Files.readString(output.resolve("run-migration.sh"));
            assertTrue(runner.contains("for step in 001-z_parent.etl.xml 002-a_child.etl.xml"));
            String readme = Files.readString(output.resolve("README.md"));
            assertTrue(readme.contains("| `001-z_parent.etl.xml` |"));
            assertTrue(readme.contains("| `002-a_child.etl.xml` |"));
            assertTrue(parent.contains("INSERT INTO \"PUBLIC\".\"Z_PARENT\""));
            assertTrue(child.contains("INSERT INTO \"PUBLIC\".\"A_CHILD\""));
            assertTrue(parent.contains("<include href=\"migration.properties\"/>"));
            assertTrue(child.contains("<include href=\"migration.properties\"/>"));
            assertEquals(EtlLauncher.ErrorCode.FAILED, launcher.launch(full.toArray(String[]::new)));
            assertEquals(child, Files.readString(output.resolve("002-a_child.etl.xml")));

            String properties = """
                    source.driver=org.h2.Driver
                    source.url=%s
                    source.user=fixture_user
                    source.password=fixture_password
                    target.driver=org.h2.Driver
                    target.url=%s
                    target.user=sa
                    target.password=
                    """.formatted(sourceUrl, targetUrl);
            var propertiesFile = output.resolve("migration.properties");
            if (Files.getFileStore(output).supportsFileAttributeView(PosixFileAttributeView.class)) {
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(propertiesFile));
            }
            String blank = Files.readString(propertiesFile);
            for (String secret : List.of(sourceUrl, targetUrl, "fixture_user", "fixture_password")) {
                assertFalse(parent.contains(secret));
                assertFalse(child.contains(secret));
                assertFalse(blank.contains(secret));
            }
            assertTrue(blank.contains("source.password=\n"));
            Files.writeString(propertiesFile, properties);
            to.execute(Files.readString(output.resolve("setup-progress.sql")));
            EtlExecutor.newExecutor(output.resolve("001-z_parent.etl.xml").toUri().toURL()).execute();
            EtlExecutor.newExecutor(output.resolve("002-a_child.etl.xml").toUri().toURL()).execute();
            try (var rows = to.executeQuery("SELECT PARENT_ID FROM A_CHILD")) {
                assertTrue(rows.next());
                assertEquals(41, rows.getInt(1));
                assertFalse(rows.next());
            }

            var partial = new ArrayList<>(args);
            partial.addAll(List.of("--include", "A_CHILD", "--output", subset.toString()));
            launcher.reset();
            assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(partial.toArray(String[]::new)));
            assertTrue(launcher.errText().contains("references excluded parent"));
            Files.writeString(subset.resolve("migration.properties"), properties.replace(sourceUrl, "jdbc:unavailable:"));
            EtlExecutor.newExecutor(subset.resolve("001-a_child.etl.xml").toUri().toURL()).execute();
            try (var rows = to.executeQuery("SELECT COUNT(*) FROM A_CHILD")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
            try (var rows = to.executeQuery("SELECT COUNT(*) FROM CONTROL.\"steps\" WHERE \"migration_id\" = 'cutover'")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    public void testRetiredDataMigratorReturnsFailure() {
        assertEquals(EtlLauncher.ErrorCode.FAILED, new CapturingLauncher().launch(
                new String[]{"--template", "DataMigrator"}));
    }

    public void testLaunch() {
        final List<String> files = new ArrayList<String>();

        EtlLauncher etlLauncher = new EtlLauncher() {
            @Override
            protected boolean isFile(File file) {
                return file.getName().indexOf("_nofile_") < 0;
            }

            @Override
            public void execute(final File file) {
                files.add(file.getName());
            }
        };
        assertEquals(EtlLauncher.ErrorCode.OK, etlLauncher.launch(new String[]{"-v"}));
        assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION, etlLauncher.launch(new String[]{"-nosuchproperty"}));
        assertEquals(EtlLauncher.ErrorCode.OK, etlLauncher.launch(new String[]{"-h"}));
        assertEquals(EtlLauncher.ErrorCode.OK, etlLauncher.launch(new String[]{}));
        assertEquals(1, files.size());
        assertEquals("etl.xml", files.get(0));
        files.clear();
        assertEquals(EtlLauncher.ErrorCode.FILE_NOT_FOUND, etlLauncher.launch(new String[]{"_nofile_", "etl.xml"}));
        assertEquals(0, files.size());
    }

    public void testNoEtlFile() {
        CapturingLauncher etlLauncher = new CapturingLauncher() {
            @Override
            protected boolean isFile(File file) {
                return false;
            }
        };
        assertEquals(EtlLauncher.ErrorCode.FILE_NOT_FOUND, etlLauncher.launch(new String[]{}));
        String err = etlLauncher.errText();
        assertTrue(err.contains("ETL file etl.xml was not found."));
        assertTrue(err.contains("Run with --help for usage."));
    }

    public void testExplicitMissingFileHasNoDefaultHint() {
        CapturingLauncher etlLauncher = new CapturingLauncher() {
            @Override
            protected boolean isFile(File file) {
                return false;
            }

            @Override
            public void execute(final File file) {
                fail("ETL must not execute when file is missing");
            }
        };
        assertEquals(EtlLauncher.ErrorCode.FILE_NOT_FOUND,
                etlLauncher.launch(new String[]{"missing.etl.xml"}));
        String err = etlLauncher.errText();
        assertTrue(err.contains("ETL file"));
        assertTrue(err.contains("was not found"));
        assertFalse(err.contains("Run with --help for usage."));
    }

    public void testHelpOptions() {
        CapturingLauncher launcher = new CapturingLauncher();
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"--help"}));
        String help = launcher.outText();
        assertTrue(help.contains("Scriptella ETL"));
        assertTrue(help.contains("ETL"));
        assertTrue(help.contains("databases"));
        assertTrue(help.contains("files"));
        assertTrue(help.contains("SQL"));
        assertTrue(help.contains("--help"));
        assertTrue(help.contains("--version"));
        assertTrue(help.contains("--debug"));
        assertTrue(help.contains("--quiet"));
        assertTrue(help.contains("--check"));
        assertTrue(help.contains("--no-stat"));
        assertTrue(help.contains("--no-jmx"));
        assertTrue(help.contains("--template"));
        assertFalse(help.toLowerCase().contains("agent"));
        assertFalse(help.toLowerCase().contains(" ai"));
        assertFalse(help.toLowerCase().contains("artificial intelligence"));

        launcher.reset();
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"execute-sql", "--help"}));
        assertTrue(launcher.outText().contains("--report=FILE"));

        launcher.reset();
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"-h"}));
        assertTrue(launcher.outText().contains("Scriptella ETL"));

        launcher.reset();
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"-help"}));
        assertTrue(launcher.outText().contains("Scriptella ETL"));
    }

    public void testVersionOptions() {
        CapturingLauncher launcher = new CapturingLauncher();
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"--version"}));
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"-v"}));
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"-version"}));
    }

    public void testCheckLoadsConfigurationWithoutExecutingIt() {
        final boolean[] executed = {false};
        CapturingLauncher launcher = new CapturingLauncher() {
            @Override
            public void execute(File file) {
                executed[0] = true;
                fail("--check must not execute the ETL");
            }
        };

        String file = getBasedir() + "src/test/scriptella/tools/launcher/EtlLauncherTest";
        assertEquals(EtlLauncher.ErrorCode.OK,
                launcher.launch(new String[]{"--check", file}));
        assertFalse(executed[0]);
        assertTrue(launcher.outText().contains("CHECK OK"));
    }

    public void testCheckReportsInvalidDriver() {
        CapturingLauncher launcher = new CapturingLauncher();
        String file = getBasedir() + "src/test/scriptella/tools/launcher/EtlLauncherCheckInvalidDriver.etl.xml";

        assertEquals(EtlLauncher.ErrorCode.FAILED,
                launcher.launch(new String[]{"--check", file}));
        assertTrue(launcher.errText().contains("CHECK FAILED"));
        assertTrue(launcher.errText().contains("was not found"));
    }

    public void testCheckReportsMalformedXml() {
        CapturingLauncher launcher = new CapturingLauncher();
        String file = getBasedir() + "src/test/scriptella/tools/launcher/EtlLauncherCheckMalformed.etl.xml";

        assertEquals(EtlLauncher.ErrorCode.FAILED,
                launcher.launch(new String[]{"--check", file}));
        assertTrue(launcher.errText().contains("CHECK FAILED"));
    }

    public void testCanonicalAndLegacyOptionsRecognized() {
        final boolean[] nostat = {false};
        final boolean[] nojmx = {false};
        final boolean[] executed = {false};
        final boolean[] templateInvoked = {false};

        EtlLauncher launcher = new EtlLauncher() {
            @Override
            public void setNoStat(boolean suppressStatistics) {
                nostat[0] = suppressStatistics;
            }

            @Override
            public void setNoJmx(boolean noJmx) {
                nojmx[0] = noJmx;
            }

            @Override
            protected boolean isFile(File file) {
                return true;
            }

            @Override
            public void execute(File file) {
                executed[0] = true;
            }

            @Override
            protected ErrorCode template(List<String> args) {
                templateInvoked[0] = true;
                return ErrorCode.OK;
            }
        };

        assertEquals(EtlLauncher.ErrorCode.OK,
                launcher.launch(new String[]{"--debug", "--quiet", "--no-stat", "--no-jmx", "etl.xml"}));
        assertTrue(nostat[0]);
        assertTrue(nojmx[0]);
        assertTrue(executed[0]);

        nostat[0] = false;
        nojmx[0] = false;
        executed[0] = false;
        assertEquals(EtlLauncher.ErrorCode.OK,
                launcher.launch(new String[]{"-debug", "-quiet", "-nostat", "-nojmx", "etl.xml"}));
        assertTrue(nostat[0]);
        assertTrue(nojmx[0]);
        assertTrue(executed[0]);

        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"--template"}));
        assertTrue(templateInvoked[0]);
        templateInvoked[0] = false;
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{"-template"}));
        assertTrue(templateInvoked[0]);
    }

    public void testPrefixOptionsRejected() {
        final boolean[] executed = {false};
        CapturingLauncher launcher = new CapturingLauncher() {
            @Override
            protected boolean isFile(File file) {
                return true;
            }

            @Override
            public void execute(File file) {
                executed[0] = true;
            }
        };

        String[] prefixes = {"-hello", "-quietly", "-version-extra", "-debugX", "-templateX", "-nostatX"};
        for (String option : prefixes) {
            executed[0] = false;
            launcher.reset();
            assertEquals("Expected unrecognized for " + option,
                    EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION,
                    launcher.launch(new String[]{option, "etl.xml"}));
            assertTrue(launcher.errText().contains("Unrecognized option " + option));
            assertEquals("", launcher.outText());
            assertFalse("ETL must not run for " + option, executed[0]);
        }
    }

    public void testUnknownOptionDoesNotExecute() {
        final List<String> files = new ArrayList<String>();
        CapturingLauncher launcher = new CapturingLauncher() {
            @Override
            protected boolean isFile(File file) {
                return true;
            }

            @Override
            public void execute(File file) {
                files.add(file.getName());
            }
        };
        assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION,
                launcher.launch(new String[]{"etl.xml", "--unknown"}));
        assertTrue(files.isEmpty());
        assertTrue(launcher.errText().contains("Unrecognized option --unknown"));
    }

    public void testMultiFileExecutionAndExitCodes() {
        final List<String> files = new ArrayList<String>();
        final boolean[] failSecond = {false};

        EtlLauncher launcher = new EtlLauncher() {
            @Override
            protected boolean isFile(File file) {
                return file.getName().indexOf("_nofile_") < 0;
            }

            @Override
            public void execute(File file) throws EtlExecutorException {
                files.add(file.getName());
                if (failSecond[0] && files.size() == 2) {
                    // SystemException is treated as a normal ETL failure, not a possible bug.
                    throw new EtlExecutorException(new SystemException("forced failure"));
                }
            }
        };

        assertEquals(EtlLauncher.ErrorCode.OK,
                launcher.launch(new String[]{"one.etl.xml", "two.etl.xml"}));
        assertEquals(2, files.size());
        assertEquals("one.etl.xml", files.get(0));
        assertEquals("two.etl.xml", files.get(1));

        files.clear();
        failSecond[0] = true;
        assertEquals(EtlLauncher.ErrorCode.FAILED,
                launcher.launch(new String[]{"one.etl.xml", "two.etl.xml"}));
        assertEquals(2, files.size());
    }

    public void testFile() {
        EtlLauncher launcher = new EtlLauncher();
        assertEquals(EtlLauncher.ErrorCode.OK, launcher.launch(new String[]{
                getBasedir() + "src/test/scriptella/tools/launcher/EtlLauncherTest"}));
    }

    public void testFailureReportsElapsedTime() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("scriptella-failure", ".etl.xml");
        try {
            java.nio.file.Files.writeString(file, "<!DOCTYPE etl SYSTEM 'http://scriptella.org/dtd/etl.dtd'>"
                    + "<etl><connection id='db' driver='org.h2.Driver' url='jdbc:h2:mem:failureTime'/>"
                    + "<script connection-id='db'>INVALID SQL;</script></etl>");
            for (String option : new String[]{"--debug", "--quiet", "--no-stat"}) {
                ByteArrayOutputStream errors = new ByteArrayOutputStream();
                PrintStream previousErr = System.err;
                CapturingLauncher launcher = new CapturingLauncher();
                try {
                    System.setErr(new PrintStream(errors));
                    assertEquals(EtlLauncher.ErrorCode.FAILED,
                            launcher.launch(new String[]{option, "--no-jmx", file.toString()}));
                } finally {
                    System.setErr(previousErr);
                }
                String output = errors.toString();
                assertTrue(output, output.matches("(?s).*execution failed after [0-9]+ ms\\..*"));
                assertTrue(output, output.contains("INVALID SQL"));
                assertFalse(output, output.contains("Successfully executed"));
                if ("--debug".equals(option)) {
                    assertTrue(launcher.errText().contains("Debug Stack Trace"));
                    assertTrue(launcher.errText().contains("\tat "));
                }
            }
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    public void testReportCoversSetupFailureAndReportWriteFailure() throws Exception {
        java.nio.file.Path malformed = java.nio.file.Files.createTempFile("scriptella-report-setup", ".etl.xml");
        java.nio.file.Path report = java.nio.file.Files.createTempFile("scriptella-report-output", ".json");
        java.nio.file.Path successful = java.nio.file.Files.createTempFile("scriptella-report-success", ".etl.xml");
        java.nio.file.Path missingDestination = report.resolveSibling(report.getFileName() + "-missing/report.json");
        try {
            java.nio.file.Files.writeString(malformed, "<etl>");
            CapturingLauncher setupLauncher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.FAILED, setupLauncher.launch(new String[]{
                    "--no-jmx", "--report=" + report, malformed.toString()}));
            String setupReport = java.nio.file.Files.readString(report);
            assertTrue(setupReport.contains("\"category\":\"setup\""));
            assertTrue(setupReport.contains("\"complete\":false"));

            java.nio.file.Files.writeString(successful,
                    "<!DOCTYPE etl SYSTEM 'http://scriptella.org/dtd/etl.dtd'>"
                            + "<etl><connection id='db' driver='org.h2.Driver' url='jdbc:h2:mem:reportSuccess'/></etl>");
            CapturingLauncher successfulLauncher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.OK, successfulLauncher.launch(new String[]{
                    "--no-jmx", "--report=" + report, successful.toString()}));
            String successReport = java.nio.file.Files.readString(report);
            assertTrue(successReport.contains("\"outcome\":\"success\""));
            assertTrue(successReport.contains("\"complete\":true"));

            CapturingLauncher noStatisticsLauncher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.OK, noStatisticsLauncher.launch(new String[]{
                    "--no-stat", "--no-jmx", "--report=" + report, successful.toString()}));
            assertTrue(java.nio.file.Files.readString(report).contains("\"metrics\":null"));

            CapturingLauncher writeFailureLauncher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.FAILED, writeFailureLauncher.launch(new String[]{
                    "--no-jmx", "--report=" + missingDestination, successful.toString()}));
            assertTrue(writeFailureLauncher.errText().contains(
                    "Unable to write execution report " + missingDestination + ": NoSuchFileException"));

            ByteArrayOutputStream primaryError = new ByteArrayOutputStream();
            PrintStream previousErr = System.err;
            CapturingLauncher executionAndWriteFailure = new CapturingLauncher();
            try {
                System.setErr(new PrintStream(primaryError));
                assertEquals(EtlLauncher.ErrorCode.FAILED, executionAndWriteFailure.launch(new String[]{
                        "--no-jmx", "--report=" + missingDestination, malformed.toString()}));
            } finally {
                System.setErr(previousErr);
            }
            assertTrue(executionAndWriteFailure.errText().contains("Unable to write execution report"));
            assertTrue("The original setup failure remains the logged failure",
                    primaryError.toString().contains("XML document structures must start and end"));

            CapturingLauncher multipleFiles = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION, multipleFiles.launch(new String[]{
                    "--report=" + report, successful.toString(), successful.toString()}));
            assertTrue(multipleFiles.errText().contains("--report requires exactly one execution"));

            CapturingLauncher invalidPathLauncher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION, invalidPathLauncher.launch(new String[]{
                    "--report=" + String.valueOf((char) 0), successful.toString()}));
            assertTrue(invalidPathLauncher.errText().contains("Invalid --report destination"));
        } finally {
            java.nio.file.Files.deleteIfExists(malformed);
            java.nio.file.Files.deleteIfExists(report);
            java.nio.file.Files.deleteIfExists(successful);
        }
    }

    public void testReportDestinationCannotOverwriteInput() throws Exception {
        java.nio.file.Path etl = java.nio.file.Files.createTempFile("scriptella-report-collision", ".etl.xml");
        java.nio.file.Path sql = java.nio.file.Files.createTempFile("scriptella-report-collision", ".sql");
        String etlContents = "<etl>preserve ETL input</etl>";
        String sqlContents = "SELECT 'preserve SQL input';";
        try {
            java.nio.file.Files.writeString(etl, etlContents);
            java.nio.file.Files.writeString(sql, sqlContents);

            CapturingLauncher etlLauncher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION,
                    etlLauncher.launch(new String[]{"--report=" + etl, etl.toString()}));
            assertTrue(etlLauncher.errText().contains("report destination must differ from the ETL input"));
            assertEquals(etlContents, java.nio.file.Files.readString(etl));

            String normalizedSqlReport = sql.getParent().resolve(".").resolve(sql.getFileName()).toString();
            CapturingLauncher sqlLauncher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION,
                    sqlLauncher.launch(new String[]{"execute-sql", "--url", "jdbc:h2:mem:unused",
                            "--report=" + normalizedSqlReport, sql.toString()}));
            assertTrue(sqlLauncher.errText().contains("report destination must differ from the SQL input"));
            assertEquals(sqlContents, java.nio.file.Files.readString(sql));
        } finally {
            java.nio.file.Files.deleteIfExists(etl);
            java.nio.file.Files.deleteIfExists(sql);
        }
    }

    public void testReportDestinationCannotOverwriteThroughSymlinkedDirectory() throws Exception {
        java.nio.file.Path root = java.nio.file.Files.createTempDirectory("scriptella-report-symlink");
        java.nio.file.Path actualDirectory = root.resolve("releases/v1");
        java.nio.file.Files.createDirectories(actualDirectory);
        java.nio.file.Path aliasDirectory = root.resolve("current");
        java.nio.file.Path input = actualDirectory.resolve("import.etl.xml");
        java.nio.file.Path report = aliasDirectory.resolve("import.etl.xml");
        String contents = "<etl>preserve symlinked input</etl>";
        try {
            try {
                java.nio.file.Files.createSymbolicLink(aliasDirectory, actualDirectory);
            } catch (UnsupportedOperationException | java.io.IOException unsupported) {
                // Windows can reject symlink creation. Skipping keeps the suite portable.
                return;
            }
            java.nio.file.Files.writeString(input, contents);
            CapturingLauncher launcher = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION,
                    launcher.launch(new String[]{"--report=" + report, input.toString()}));
            assertTrue(launcher.errText().contains("report destination must differ from the ETL input"));
            assertEquals(contents, java.nio.file.Files.readString(input));
        } finally {
            java.nio.file.Files.deleteIfExists(input);
            java.nio.file.Files.deleteIfExists(aliasDirectory);
            java.nio.file.Files.deleteIfExists(actualDirectory);
            java.nio.file.Files.deleteIfExists(actualDirectory.getParent());
            java.nio.file.Files.deleteIfExists(root);
        }
    }

    public void testReportRejectedForTemplateGenerationInEitherOptionOrder() {
        final boolean[] templateCalled = {false};
        CapturingLauncher launcher = new CapturingLauncher() {
            @Override
            protected ErrorCode template(List<String> args) {
                templateCalled[0] = true;
                return ErrorCode.OK;
            }
        };
        assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION,
                launcher.launch(new String[]{"--report=output.json", "--template"}));
        assertTrue(launcher.errText().contains("--report requires execution"));
        assertFalse(templateCalled[0]);
        launcher.reset();
        assertEquals(EtlLauncher.ErrorCode.UNRECOGNIZED_OPTION,
                launcher.launch(new String[]{"--template", "--report=output.json"}));
        assertTrue(launcher.errText().contains("--report requires execution"));
        assertFalse(templateCalled[0]);
    }

    public void testExecuteSqlWritesSuccessAndPartialFailureReports() throws Exception {
        java.nio.file.Path sql = java.nio.file.Files.createTempFile("scriptella-sql-report", ".sql");
        java.nio.file.Path report = java.nio.file.Files.createTempFile("scriptella-sql-report", ".json");
        String database = "jdbc:h2:mem:sqlReport" + Long.toHexString(System.nanoTime())
                + ";MODE=LEGACY;DB_CLOSE_DELAY=-1";
        try {
            java.nio.file.Files.writeString(sql, "CREATE TABLE t(id INT PRIMARY KEY); INSERT INTO t VALUES (1);");
            CapturingLauncher success = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.OK, success.launch(new String[]{
                    "execute-sql", "--url", database, "--no-jmx",
                    "--report=" + report, sql.toString()}));
            String successJson = java.nio.file.Files.readString(report);
            assertTrue(successJson.contains("\"outcome\":\"success\""));
            assertTrue(successJson.contains("\"executedStatements\":2"));

            java.nio.file.Files.writeString(sql, "INSERT INTO t VALUES (2); INSERT INTO t VALUES (2);");
            CapturingLauncher failure = new CapturingLauncher();
            assertEquals(EtlLauncher.ErrorCode.FAILED, failure.launch(new String[]{
                    "execute-sql", "--url", database, "--no-jmx",
                    "--report=" + report, sql.toString()}));
            String failureJson = java.nio.file.Files.readString(report);
            assertTrue(failureJson.contains("\"outcome\":\"failed\""));
            assertTrue(failureJson.contains("\"complete\":false"));
            assertTrue(failureJson, failureJson.contains("\"executedStatements\":1"));
        } finally {
            java.nio.file.Files.deleteIfExists(sql);
            java.nio.file.Files.deleteIfExists(report);
        }
    }

    public void testExecuteSqlReportWriteFailureDoesNotHideError() throws Exception {
        java.nio.file.Path sql = java.nio.file.Files.createTempFile("scriptella-sql-error", ".sql");
        java.nio.file.Path report = java.nio.file.Files.createTempFile("scriptella-sql-error", ".json");
        java.nio.file.Path missingDestination = report.resolveSibling(report.getFileName() + "-missing/report.json");
        final Error error = new Error("simulated");
        try {
            java.nio.file.Files.writeString(sql, "CREATE TABLE t(id INT);");
            for (java.nio.file.Path destination : new java.nio.file.Path[]{report, missingDestination}) {
                CapturingLauncher launcher = new CapturingLauncher() {
                    @Override
                    protected PrintStream getOut() {
                        throw error;
                    }
                };
                Error propagated = null;
                try {
                    launcher.launch(new String[]{"execute-sql", "--url", "jdbc:h2:mem:sqlError", "--no-jmx",
                            "--report=" + destination, sql.toString()});
                } catch (Error e) {
                    propagated = e;
                }
                assertSame(launcher.errText(), error, propagated);
            }
            assertTrue(java.nio.file.Files.readString(report).contains("\"outcome\":\"failed\""));
        } finally {
            java.nio.file.Files.deleteIfExists(sql);
            java.nio.file.Files.deleteIfExists(report);
        }
    }

    public void testExtensionlessFileInDottedDirectory() throws FileNotFoundException {
        EtlLauncher launcher = new EtlLauncher() {
            @Override
            protected boolean isFile(File file) {
                return file.getPath().endsWith("script.etl.xml");
            }
        };
        assertEquals(new File("parent.with.dot/script.etl.xml").getAbsoluteFile(),
                launcher.resolveFile(null, "parent.with.dot/script"));
    }

    /**
     * Tests if JMX monitoring is enabled during execution.
     */
    public void testJmx() throws FileNotFoundException, MalformedURLException, MalformedObjectNameException {
        final EtlLauncher launcher = new EtlLauncher();
        final String fileName = getBasedir() + "src/test/scriptella/tools/launcher/EtlLauncherTestJmx";
        URL u = IOUtils.toUrl(launcher.resolveFile(null, fileName));
        final ObjectName mbeanName = new ObjectName("scriptella:type=etl,url=" + ObjectName.quote(u.toString()));
        final MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
        Callable r = new Callable() {
            public String call() throws Exception {
                try {
                    final Number n = (Number) srv.getAttribute(
                            mbeanName,
                            "ExecutedStatementsCount");
                    assertEquals(1, n.intValue());
                } catch (Exception e) {
                    fail(e.getMessage());
                }
                //Check if cancellation is working
                srv.invoke(mbeanName, "cancel", null, null);
                return "";
            }
        };
        launcher.setProperties(Collections.singletonMap("callback", r));

        assertEquals(EtlLauncher.ErrorCode.FAILED, launcher.launch(new String[]{fileName}));
        assertFalse(srv.isRegistered(mbeanName));
    }

    /**
     * Tests -t option
     */
    public void testTemplate() {
        EtlLauncher etl = new EtlLauncher();
        TemplateManagerTest.TestTemplate.created = false;
        etl.launch(new String[]{"-t", "TemplateManagerTest$TestTemplate"});
        assertTrue(TemplateManagerTest.TestTemplate.created);
    }


    public void testNoStat() {

        final boolean[] nostat = {false};
        final boolean[] executed = {false};
        EtlLauncher l = new EtlLauncher() {
            public void setNoStat(boolean suppressStatistics) {
                nostat[0] = suppressStatistics;
            }


            protected boolean isFile(File file) {
                return true;
            }

            public void execute(File file) throws EtlExecutorException {
                executed[0] = true;

            }
        };
        l.launch(new String[]{"-d", "-nostat"});
        assertTrue("-nostat does not work", nostat[0]);
        assertTrue("script was not executed", executed[0]);
    }

    /**
     * Fix for running inside different environments Maven/Ant or IDE when current directory is different.
     *
     * @return absolute path to basedir directory if basedir property is specified, otherwise empty string
     */
    private String getBasedir() {
        //If running inside Maven the basedir property is set,
        // otherwise assume we run inside IDE/Maven with current directory set to root project
        String basedir = System.getProperty("basedir");
        return basedir != null ? new File(basedir).getAbsolutePath() + '/' : "tools/";
    }

    /**
     * Launcher that captures stdout/stderr for assertions.
     */
    private static class CapturingLauncher extends EtlLauncher {
        private final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        private final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        private final PrintStream out = new PrintStream(outBuf);
        private final PrintStream err = new PrintStream(errBuf);

        @Override
        protected PrintStream getOut() {
            return out;
        }

        @Override
        protected PrintStream getErr() {
            return err;
        }

        void reset() {
            out.flush();
            err.flush();
            outBuf.reset();
            errBuf.reset();
        }

        String outText() {
            out.flush();
            return outBuf.toString();
        }

        String errText() {
            err.flush();
            return errBuf.toString();
        }
    }

}
