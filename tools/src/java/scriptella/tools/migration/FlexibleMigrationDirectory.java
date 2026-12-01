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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import static scriptella.tools.migration.FlexibleTemplateRenderer.Progress;
import static scriptella.tools.migration.FlexibleTemplateRenderer.Step;
import static scriptella.tools.migration.PortableSchema.Dialect;

/** Writes the runnable files for a single flexible migration. */
public final class FlexibleMigrationDirectory {
    private static final String PROPERTIES_FILE = "migration.properties";
    private static final String SETUP_FILE = "setup-progress.sql";
    private static final String RUNNER_FILE = "run-migration.sh";
    private static final String README_FILE = "README.md";

    private FlexibleMigrationDirectory() {
    }

    public static List<String> write(Path directory, Dialect source, Dialect target,
                                     MigrationSelection.Selection selection, List<String> notes,
                                     Progress progress, String migrationTitle) throws IOException {
        var templates = FlexibleTemplateRenderer.render(source, target, selection.plan(),
                selection.mappings(), notes, progress, PROPERTIES_FILE, migrationTitle);
        var steps = templates.steps();
        List<Path> created = new ArrayList<>();
        Files.createDirectory(directory);
        try {
            writeFile(directory, PROPERTIES_FILE, """
                    # Fill in the runtime connection settings before running the ETLs.
                    source.driver=
                    source.url=
                    source.user=
                    source.password=
                    target.driver=
                    target.url=
                    target.user=
                    target.password=
                    """, created);
            writeFile(directory, SETUP_FILE, templates.setupSql(), created);
            for (Step step : steps) {
                writeFile(directory, step.fileName(), step.template().xml(), created);
            }
            writeFile(directory, RUNNER_FILE, runner(steps), created);
            writeFile(directory, README_FILE, readme(progress, steps), created);
        } catch (IOException | RuntimeException e) {
            for (Path file : created) {
                deleteOnFailure(file, e);
            }
            deleteOnFailure(directory, e);
            throw e;
        }

        var diagnostics = new LinkedHashSet<String>();
        for (Step step : steps) {
            diagnostics.addAll(step.template().diagnostics());
        }
        return List.copyOf(diagnostics);
    }

    private static void writeFile(Path directory, String name, String contents, List<Path> created) throws IOException {
        Path file = directory.resolve(name);
        if (PROPERTIES_FILE.equals(name)
                && Files.getFileStore(directory).supportsFileAttributeView(PosixFileAttributeView.class)) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
        }
        created.add(file);
        Files.writeString(file, contents, StandardOpenOption.WRITE);
    }

    private static void deleteOnFailure(Path path, Exception failure) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException | SecurityException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }

    private static String runner(List<Step> steps) {
        StringBuilder script = new StringBuilder("""
                #!/bin/sh
                set -eu
                directory=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
                launcher=${SCRIPTELLA:-scriptella.sh}

                for step in""");
        for (Step step : steps) {
            script.append(' ').append(step.fileName());
        }
        script.append("""

                do
                    printf '%s\\n' "Running $step"
                    "$launcher" "$directory/$step"
                done
                """);
        return script.toString();
    }

    private static String readme(Progress progress, List<Step> steps) {
        StringBuilder text = new StringBuilder("""
                # Flexible migration

                Migration ID `%s`

                ## Setup

                - Review each ETL's SQL and its description, including any omitted loads.
                  Review target constraints and keep the source data stable throughout the migration.
                - Fill in `%s` beside the ETLs. Use JDBC driver class names and URLs,
                  plus usernames and passwords where required. Use references like `${env.TARGET_PASSWORD}`
                  for exported passwords. The file is created owner-only on POSIX
                  filesystems. On other filesystems, restrict access using the local file permissions
                  before adding credentials. Make the JDBC drivers available in the Scriptella distribution's `lib/` directory.
                - Apply `%s` on the target before running any step. With Scriptella, use
                  `execute-sql --no-substitution`. Use the same
                  catalog and schema resolution as the ETL target connection, especially for an
                  unqualified progress table. If the table already exists, verify that it matches
                  the setup DDL and is transactional before reusing it.

                ## Run and continue

                Run `sh %s` in this directory. Put `scriptella.sh` on PATH or set
                `SCRIPTELLA` to the path of the launcher. The runner logs each ETL and stops at
                the first failure. To invoke one ETL directly, run `scriptella.sh %s`
                for the first step or choose another step whose prerequisites are satisfied.

                After fixing a failure, rerun the same script or invoke the failed ETL directly.
                Completed steps exit successfully before reading the source. Each table is one transaction,
                and retrying an incomplete step replays that entire table. Use the same migration
                ID, step IDs, target and progress table when continuing. Run at most one script or
                direct step at a time for this migration ID.

                You can edit individual ETLs for filters and transformations. See the
                [JDBC batching and fetch-size guide](https://scriptella.org/reference/index.html#Performance+and+batching)
                for tuning. Use
                transactional target tables. Keep the completion check first and the data inserts
                and completion write in one target transaction. If you rename or reorder steps,
                update the runner's file list. The file numbers specify execution order. Progress
                uses the IDs below.

                ## Manual reset

                Stop execution and identify the affected steps and their downstream dependencies.
                Restore the affected target data to a state safe for replay, then delete just the
                corresponding progress rows using both `migration_id` and `step_id`. Restore the
                data and delete the markers in a single target transaction where supported.
                Deleting only a marker can replay inserts over existing rows. Resume in dependency order.

                ## Execution order and step IDs

                | ETL | Step ID |
                | --- | --- |
                """.formatted(progress.migrationId(), PROPERTIES_FILE, SETUP_FILE, RUNNER_FILE, steps.get(0).fileName()));
        for (Step step : steps) {
            text.append("| `").append(step.fileName()).append("` | `").append(step.stepId()).append("` |\n");
        }
        return text.toString();
    }
}
