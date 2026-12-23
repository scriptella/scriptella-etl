---
type: CLI contract
title: Scriptella command-line interface
description: Scriptella's machine-relevant CLI contract is based on invocation, exit status, and documented safety boundaries.
tags: [scriptella, cli, automation, validation]
sources:
  - id: cli
    resource: https://github.com/scriptella/scriptella-etl/blob/master/docs/cli-usage.md
    title: Scriptella command-line usage contract
  - id: migration
    resource: https://github.com/scriptella/scriptella-etl/blob/master/docs/database-migration.md
    title: Database migration guide
  - id: report
    resource: https://github.com/scriptella/scriptella-etl/blob/master/docs/reports/execution-report.md
    title: Execution report guide
  - id: changelog
    resource: https://github.com/scriptella/scriptella-etl/blob/master/CHANGELOG.md
    title: Scriptella changelog
---

# Invocation

The canonical launcher form for automation is:

```sh
java -jar "$SCRIPTELLA_JAR" --quiet --no-jmx "$ETL_FILE"
```

Use an absolute path for the selected JAR and ETL file. Supported launcher
options include `-h`/`--help`, `-d`/`--debug`, `-q`/`--quiet`, `-v`/`--version`,
`--check`, `--no-stat`, `--no-jmx`, `--progress[=Ns|Nm]`, `--report=FILE`, and
`-t`/`--template`. Prefer the documented double-dash forms in new automation.

`--progress` periodically writes human-readable activity to stderr, every 30
seconds unless an interval is attached (`--progress=10s`). `--report=FILE`
writes a JSON execution report.

# Commands

Besides running ETL files, the launcher accepts these commands:

| Command | Purpose | Since |
| --- | --- | --- |
| `execute-sql` | Run one UTF-8 SQL file against a JDBC connection, without ETL XML. | 1.6 |
| `inspect` | Write portable schema JSON from live JDBC metadata. | 1.8.0 |
| `create-schema` | Generate editable target DDL from a source database. | 1.8.0 |
| `create-migration` | Generate an editable migration ETL, or a directory of resumable steps with `--mode flexible`. | 1.8.0 |

```sh
scriptella.sh execute-sql --url JDBC_URL --user USER schema.sql
scriptella.sh inspect --url JDBC_URL --output schema.json
scriptella.sh create-schema --source JDBC_URL --output schema.sql
scriptella.sh create-migration --source JDBC_URL --output etl.xml
```

`execute-sql` can change the database it connects to. The other three only read
database metadata and write to a new output path. Review generated files before
using them. Use `scriptella.sh COMMAND --help` for each command's options.

`create-migration` replaces `--template DataMigrator`, which exits with status
`1` starting in 1.8.0.

# Exit status

Exit status is authoritative:

| Code | Meaning |
| ---: | --- |
| `0` | ETL or direct SQL execution or static checking succeeded, a command wrote its output, or help/version/template generation succeeded. |
| `1` | ETL or direct SQL execution, `--check`, or template generation failed, or `inspect`, `create-schema`, or `create-migration` failed. |
| `2` | An ETL input file could not be resolved, or the `execute-sql` file is missing. |
| `3` | An unrecognized launcher option or invalid progress interval was supplied, or a command's arguments are missing or invalid. |

When multiple ETL files are supplied, they are processed in argument order;
the final status is `1` if any file fails.

# Static checking and resource resolution

`--check` loads and statically validates the XML/DTD configuration, connection
references, and configured driver class compatibility without creating a
session, opening configured connections, or executing queries/scripts. It may
still read referenced resources such as included properties or XML files. It is
not a sandbox and is not a dry-run guarantee: passing it does not establish
that normal execution will be safe or successful.

Connection URLs, connection `classpath` entries, and `<include href="...">`
resources are generally resolved relative to the directory containing the ETL
file.

Normal Scriptella execution can open connections and have side effects. Use
`--check` only for static validation, not as permission isolation for untrusted
ETL files.

# Output boundary

stdout/stderr are not a stable structured protocol. Help, version, and command
summaries use stdout; logs, warnings, failures, and normally progress/statistics
use stderr, while drivers or child processes may write to either stream. Launcher
statistics and log text are human-readable and must not be treated as a JSON,
event, or other machine API. Use the exit status as the machine contract, and
`--report=FILE` for structured execution results.

See the [security guidance](security.md).
