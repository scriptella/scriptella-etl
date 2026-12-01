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
import scriptella.execution.EtlExecutor;
import scriptella.execution.EtlExecutorException;

import java.nio.file.Files;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static scriptella.tools.migration.FlexibleTemplateRenderer.*;
import static scriptella.tools.migration.PortableSchema.*;
import static scriptella.tools.migration.SimpleTemplateRenderer.ColumnMapping;

public class FlexibleTemplateRendererTest extends TestCase {
    public void testFlexibleStepsExecuteSkipRollBackAndResume() throws Exception {
        String sourceUrl = "jdbc:h2:mem:migration-flex-source";
        String targetUrl = "jdbc:h2:mem:migration-flex-target";
        try (var source = DriverManager.getConnection(sourceUrl, "sa", "");
             var target = DriverManager.getConnection(targetUrl, "sa", "");
             var sourceSql = source.createStatement();
             var targetSql = target.createStatement()) {
            sourceSql.execute("CREATE TABLE \"z parent & \"\"old\"\"\" (id INT, c1 INT)");
            sourceSql.execute("CREATE TABLE a_child (id INT, parent_id INT)");
            sourceSql.execute("INSERT INTO \"z parent & \"\"old\"\"\" VALUES (23, 99)");
            sourceSql.execute("INSERT INTO a_child VALUES (7, 23)");
            targetSql.execute("CREATE TABLE z_parent (id INT PRIMARY KEY, payload INT)");
            targetSql.execute("CREATE TABLE a_child (id INT PRIMARY KEY, parent_id INT REFERENCES z_parent(id))");
            targetSql.execute("CREATE SCHEMA \"Control & Ops\"");

            var sourceSchema = JdbcSchemaInspector.inspect(source, source.getCatalog(), "PUBLIC", Set.of(), Set.of());
            var targetSchema = JdbcSchemaInspector.inspect(target, target.getCatalog(), "PUBLIC", Set.of(), Set.of());
            Table sourceParent = sourceSchema.tables().get(1);
            Table sourceChild = sourceSchema.tables().get(0);
            Table targetParent = targetSchema.tables().get(1);
            Table targetChild = targetSchema.tables().get(0);
            var plan = DependencyPlanner.targetAware(targetSchema,
                    Map.of(sourceParent.name(), targetParent.name(), sourceChild.name(), targetChild.name()));
            var mapping = Map.of(sourceParent.name(), pairs(sourceParent, targetParent),
                    sourceChild.name(), pairs(sourceChild, targetChild));
            var progress = new Progress("cutover-1", new TableName(target.getCatalog(), "Control & Ops", "load log"));
            var output = render(Dialect.GENERIC, Dialect.GENERIC, plan, mapping,
                    List.of("Review <source> & <target>."), progress);
            var parent = output.steps().get(0);
            var child = output.steps().get(1);

            assertEquals(List.of("001-z_parent_old_.etl.xml", "002-a_child.etl.xml"),
                    output.steps().stream().map(Step::fileName).toList());
            assertEquals(targetParent.name(), parent.load().target());
            assertTrue(parent.template().xml().contains("Step 001 already completed: z parent &amp; \\\"old\\\""));
            assertEquals(targetChild.name(), child.load().target());
            assertTrue(parent.template().xml().contains("Review &lt;source&gt; &amp; &lt;target&gt;."));
            assertTrue(parent.template().xml().contains("\"ID\" AS c2, \"C1\" AS c3"));
            assertTrue(output.setupSql().contains("CREATE TABLE \"Control & Ops\".\"load log\""));
            String markers = "\"Control & Ops\".\"load log\"";
            targetSql.execute(output.setupSql());
            var withoutParent = DependencyPlanner.targetAware(targetSchema, Map.of(sourceChild.name(), targetChild.name()));
            var renumbered = render(Dialect.GENERIC, Dialect.GENERIC, withoutParent, mapping, List.of(), progress)
                    .steps().get(0);
            assertEquals("001-a_child.etl.xml", renumbered.fileName());
            assertEquals(child.stepId(), renumbered.stepId());
            assertTrue(child.template().xml().contains("Step 002: A_CHILD."));
            assertTrue(renumbered.template().xml().contains("Step 001: A_CHILD."));

            execute(parent, sourceUrl, targetUrl);
            assertEquals(99, scalar(targetSql, "SELECT payload FROM z_parent WHERE id = 23"));
            assertEquals(1, scalar(targetSql, "SELECT COUNT(*) FROM " + markers));
            execute(parent, "jdbc:unavailable-source:", targetUrl);
            assertEquals(1, scalar(targetSql, "SELECT COUNT(*) FROM z_parent"));

            targetSql.execute("ALTER TABLE " + markers
                    + " ADD CONSTRAINT reject_child CHECK (\"step_id\" <> '" + child.stepId() + "')");
            try {
                execute(child, sourceUrl, targetUrl);
                fail("Expected completion write to fail");
            } catch (EtlExecutorException e) {
                assertNotNull(e.getLastProvider());
                var failure = e.getLastProvider().getNativeException();
                assertNotNull(failure);
                assertTrue(failure.getMessage(), failure.getMessage().contains("REJECT_CHILD"));
            }
            assertEquals(0, scalar(targetSql, "SELECT COUNT(*) FROM a_child"));
            assertEquals(1, scalar(targetSql, "SELECT COUNT(*) FROM " + markers));

            targetSql.execute("ALTER TABLE " + markers + " DROP CONSTRAINT reject_child");
            execute(child, sourceUrl, targetUrl);
            execute(child, "jdbc:unavailable-source:", targetUrl);
            assertEquals(23, scalar(targetSql, "SELECT parent_id FROM a_child WHERE id = 7"));
            assertEquals(2, scalar(targetSql, "SELECT COUNT(*) FROM " + markers
                    + " WHERE \"migration_id\" = 'cutover-1'"));
        }
    }

    public void testMariaDbSetupAndStepsShareTheProgressDatabase() {
        var source = new TableName("source", "public", "items");
        var target = new TableName("shop", null, "items");
        var plan = plan(source, target);
        var type = new ColumnType(Family.INTEGER, "INTEGER", Types.INTEGER, 32, 0, null, null, null, null, false);
        var id = new Column("id", 1, type, false, null, false, false);
        var mapping = Map.of(source, List.of(new ColumnMapping(id, id)));
        var progress = new Progress("cutover", new TableName("logs", null, "progress & log"));

        var output = render(Dialect.POSTGRESQL, Dialect.MARIADB, plan, mapping, List.of(), progress);

        assertTrue(output.setupSql().contains("CREATE TABLE `logs`.`progress & log`"));
        assertTrue(output.setupSql().endsWith(") ENGINE=InnoDB;\n"));
        String xml = output.steps().get(0).template().xml();
        assertTrue(xml.contains("PostgreSQL to MariaDB migration."));
        assertTrue(xml.contains("SELECT `step_id` FROM `logs`.`progress &amp; log`"));
        assertTrue(xml.contains("INSERT INTO `logs`.`progress &amp; log`"));
        assertTrue(xml.contains("INSERT INTO `shop`.`items` (`id`)"));
        assertTrue(render(Dialect.POSTGRESQL, Dialect.MARIADB, plan, mapping, List.of(), new Progress("cutover"))
                .setupSql().startsWith("CREATE TABLE `scriptella_migration_progress`"));

        try {
            render(Dialect.POSTGRESQL, Dialect.MARIADB, plan, mapping, List.of(), new Progress("cutover", target));
            fail("Expected a progress table that overlaps a load table to be rejected");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("overlap"));
        }
    }

    private static DependencyPlanner.Plan plan(TableName source, TableName target) {
        var schema = new PortableSchema(Dialect.MARIADB,
                List.of(new Table(target, List.of(), null, List.of())), List.of());
        return DependencyPlanner.targetAware(schema, Map.of(source, target));
    }

    private static List<ColumnMapping> pairs(Table source, Table target) {
        return List.of(new ColumnMapping(source.columns().get(0), target.columns().get(0)),
                new ColumnMapping(source.columns().get(1), target.columns().get(1)));
    }

    private static int scalar(Statement statement, String query) throws Exception {
        try (var rows = statement.executeQuery(query)) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private static void execute(Step step, String source, String target) throws Exception {
        var file = Files.createTempFile("scriptella-migration-flexible-", ".etl.xml");
        try {
            Files.writeString(file, step.template().xml());
            EtlExecutor.newExecutor(file.toUri().toURL(), Map.of(
                    "source.driver", "org.h2.Driver", "source.url", source, "source.user", "sa", "source.password", "",
                    "target.driver", "org.h2.Driver", "target.url", target, "target.user", "sa", "target.password", ""))
                    .execute();
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
