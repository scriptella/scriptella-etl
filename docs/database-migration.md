# Database migration

Scriptella 1.8 can inspect a source schema, generate target DDL, and generate
editable ETL files to copy data. Prepare the target separately, review the
generated SQL and ETL, and verify the results from a fresh target connection.
Keep the source stable during the load and any retries.

See the [CLI reference](cli-usage.md#database-migration-commands) for command
options, credentials and exit codes. For a hand-written ETL, see the
[first migration example](first-migration.md).

## PostgreSQL to MariaDB worked example

Start with `customers` and `orders` in PostgreSQL's `public` schema and an
empty MariaDB database named `new`. Put both JDBC driver JARs in the
distribution's `lib/` directory. Export `SOURCE_PASSWORD` and
`TARGET_PASSWORD` for the accounts used during generation.

### Inspect the source

Inspection is optional. The JSON snapshot describes tables, columns, primary
and foreign keys, and review diagnostics visible through JDBC. It omits data
rows and connection credentials. Review metadata such as names and defaults
before sharing.

```sh
scriptella.sh inspect --url jdbc:postgresql://localhost/old \
  --user app --password-env SOURCE_PASSWORD --schema public \
  --include customers --include orders --output source.json
```

### Generate and apply target DDL

`create-schema` reads live source metadata. The JSON snapshot is useful for
review and comparison. Generation connects directly to the source.

```sh
scriptella.sh create-schema --source jdbc:postgresql://localhost/old \
  --source-user app --source-password-env SOURCE_PASSWORD --source-schema public \
  --include customers --include orders --dialect mariadb --output schema.sql
```

Review the SQL header and stderr for omitted columns, uncertain types,
defaults, generated expressions and foreign keys that need attention.
Review indexes, other constraints, collation and database-specific objects
separately. Generated table names are quoted and unqualified. Generation
fails if source tables would collide under the target's naming rules.
Apply the reviewed SQL in the intended target database or schema.

```sh
scriptella.sh execute-sql --no-substitution --url jdbc:mariadb://localhost/new \
  --user app --password '${env.TARGET_PASSWORD}' schema.sql
```

### Generate and run a simple ETL

```sh
scriptella.sh create-migration --source jdbc:postgresql://localhost/old \
  --source-user app --source-password-env SOURCE_PASSWORD --source-schema public \
  --target jdbc:mariadb://localhost/new \
  --target-user app --target-password-env TARGET_PASSWORD \
  --include customers --include orders --output migrate.etl.xml
```

The generator matches exact names first and reports unique case-insensitive
matches. It orders usable loads by target dependencies. Review included
and omitted tables, conversions, required target columns, generated columns,
cyclic foreign keys and references to tables outside the selection.

Unmatched explicit includes appear separately in the generation summary.
A nonempty usable selection still produces an ETL.

Uncomment the properties include between the ETL description and its first
connection.

```xml
<properties><include href="migration.properties"/></properties>
```

Store the connection settings in `migration.properties` beside the ETL.
Export `SOURCE_PASSWORD` and `TARGET_PASSWORD` before running and keep
local credential files out of version control. Use empty values for
unused usernames or passwords.

```properties
source.driver=org.postgresql.Driver
source.url=jdbc:postgresql://localhost/old
source.user=app
source.password=${env.SOURCE_PASSWORD}
target.driver=org.mariadb.jdbc.Driver
target.url=jdbc:mariadb://localhost/new
target.user=app
target.password=${env.TARGET_PASSWORD}
```

Run `scriptella.sh --progress migrate.etl.xml`, then verify row counts, values
and relationships through a fresh target connection.

If the target is still being prepared, omit `--target` to draft either
mode using one source inspection for both endpoints. Before execution,
configure the real target connection and adjust target qualifiers
throughout the generated SQL, including flexible-mode progress references.
For example, a MariaDB INSERT qualified with the old catalog still points
there even when the target URL selects a new catalog. Review the target
column types and precision, especially when moving the draft to another engine.

For a target rename such as `email` to `contact`, select the source value
(e.g. `LOWER("email") AS c2`), add the target column to the INSERT list in the
desired position, and put `?{c2}` in the corresponding VALUES position.
If a required rename caused the table to be omitted, start with a source-only
draft and adjust the target qualifier, column list and bindings.

### Run and recover a flexible migration

For table-level transactions and recovery in an empty target, use the same
endpoint and selection options with `--mode flexible --output migration`.
Retrying an incomplete table replays the whole table. See
[Migrating large datasets](#migrating-large-datasets) for tuning. The new
directory contains numbered ETLs in dependency order, a README, a runner,
`setup-progress.sql` and a shared `migration.properties` file. Populate the
properties file and apply the setup SQL to the target before executing any
step. Use `execute-sql --no-substitution` when applying the file with
Scriptella. If reusing a progress table, verify its definition, scope and
transactional behavior.

Run `sh migration/run-migration.sh` with `scriptella.sh` on PATH or set
`SCRIPTELLA` to its path. The runner logs each step and stops on failure.
Fix the problem and rerun the same directory. Completed steps exit before
reading the source. You can run an individual ETL once its prerequisites
have completed. Run at most one runner or step at a time for a migration ID.

Keep the completion check first and the inserts and marker write in the same
target transaction. Use transactional target tables. Maintain the same
migration ID, step IDs, target and progress table during retries. A table
pair retains its step ID even if a changed selection renumbers the file.
Update the runner's file list if you rename or reorder steps.

For a manual reset, stop execution and identify affected steps and downstream
dependencies. Restore the affected target data to a state safe for replay
and delete only the associated progress rows by both `migration_id` and
`step_id`. Restore data and delete markers in one target transaction where
supported. Resume in dependency order.

## Migrating large datasets

### Tune the JDBC transfer

Enable batching explicitly for repeated parameterized INSERTs. In the target
ETL connection body, try `statement.batchSize=1000`. The default of `0` disables
batching. On the source connection, try `statement.fetchSize=1000` as a hint
for how many result rows to fetch at a time.

Prefer flexible mode when batching tables with foreign-key dependencies.
Each parent step flushes its batches and commits before the child step runs.
In simple mode, different INSERT statements use separate batch groups. A
child's batch can fill and execute while the parent's final batch is still
queued, even when the ETL lists the parent first. Leave batching disabled
unless you explicitly flush pending parent inserts before starting the child
load. For example, set `flushBeforeQuery=true` on the target connection and
run a query on that same connection between the parent and child loads.
The flush executes pending inserts within the current transaction.

For driver-specific batch optimization and cursor requirements, configuration
examples, and benchmark evidence, see the [batching and insert performance
guide](batching-performance.md).

### Choose transaction and recovery boundaries

Flexible mode commits each table separately, which can reduce the size of
target transactions and preserve completed work if a later step fails. On
retry, committed tables are skipped and an interrupted, uncommitted table
is replayed in full. A JDBC batch submission sends queued statements.
The entire table and its completion marker still commit together.
Use transactional target tables, keep autocommit off, and leave
`autocommit.size` unset to preserve that boundary.

### Use native bulk loaders for very large tables

Native loaders such as PostgreSQL COPY and MySQL LOAD DATA may provide higher
throughput than JDBC batching. Generate, review and apply the target schema
for all required tables, then pass `--exclude NAME` to `create-migration`
for each table you plan to load natively. Set up and run those bulk loads
separately. Scriptella generates JDBC ETLs for the selected tables.

Plan one load order across both methods. Commit parent rows before loading
children, regardless of which tool loads them. For example, run the generated
ETL for customers, bulk-load their orders, then run the generated ETL for
order items. Review diagnostics about excluded parents.

Track completion and recover interrupted native loads independently of
Scriptella’s progress table. An uninterrupted run or restart of the generated
runner can reach dependent steps before a native load is complete. For
interleaved loads, run individual flexible-mode ETLs in dependency order or
generate separate simple ETLs for each phase. Start each dependent phase
after its prerequisite loads have committed.

Bulk loader interfaces and formats are database-specific. Cross-database
transfer may require an intermediate file or custom streaming code. Match
column order, encoding, NULL representation and type formats to the target
loader.

### Verify the target

Compare row counts with the expected source counts after any filtering.
Check representative values, especially converted columns, and verify
referential integrity. Where practical, compare checksums using consistent
value serialization and deterministic row ordering across both databases.

## Database compatibility

| Databases | Validated workflows |
| --- | --- |
| PostgreSQL 17.11 and MariaDB 11.8.8 | Simple schema and data migration in all four same-engine and cross-engine directions. Flexible recovery from PostgreSQL to MariaDB. |
| MySQL 8.4.11 | Simple MySQL to MySQL, MySQL to PostgreSQL and PostgreSQL to MySQL. Flexible recovery in both MySQL-target directions. |
| Oracle Free 23.26.2 | Simple Oracle to Oracle, Oracle to PostgreSQL and PostgreSQL to Oracle. Flexible recovery in both Oracle-target directions. |
| H2 2.4.240 | Regular-mode H2 to H2 schema generation, simple ETL and flexible recovery. |

Other JDBC databases can use best-effort inspection and generic ETL
generation. Review the generated qualifiers and use one catalog per generic
endpoint. See the [SQLite adapter guide](sqlite.md) for SQLite-specific
configuration.

### PostgreSQL and MariaDB

For PostgreSQL, select a schema such as `public`. For MariaDB, select a
database using the JDBC catalog. The worked example uses pgjdbc and MariaDB
Connector/J. For same-dialect DDL, omit `--dialect`. Generated
MariaDB identities start with a fresh counter. Review identity generation
and the next counter value after loading. Same-engine MariaDB
preserves fractional `DATETIME`, `TIMESTAMP` and `TIME` in the tested cases.

### MySQL

Put MySQL Connector/J in the distribution's `lib/` directory and use
`com.mysql.cj.jdbc.Driver` in the MySQL ETL connection properties. Install
pgjdbc for PostgreSQL endpoints. The tested driver versions are Connector/J
26.7.0 and pgjdbc 42.7.13.

Select the source database using its JDBC catalog. Use `--dialect mysql`
for cross-engine generation to a MySQL target. Flexible MySQL targets use
the generated InnoDB progress-table setup.

The certified schema covers ordinary scalar columns, bounded text and
binary values, literal text and numeric defaults, primary keys and foreign
keys to primary keys. MySQL-target DDL uses `AUTO_INCREMENT` for supported
auto-increment integer columns that lead the primary key. MySQL advances the
counter after larger positive explicit IDs. Review the next value after
loading and check any special handling for zero IDs. For MySQL-to-PostgreSQL,
configure automatic ID allocation separately if needed.

**Upcoming in 1.9.0** — For MySQL to PostgreSQL, `create-schema` emits
`UNIQUE` constraints for ordinary single-column and composite B-tree keys
in source key order. PostgreSQL assigns the constraint names. Review the
SQL comments for omitted keys, including prefix and expression indexes.
If MySQL cannot supply the required `INFORMATION_SCHEMA.STATISTICS` fields,
check all unique keys manually. An empty result produces no unique constraints
or warning. Inspection can detect gaps in the reported column sequence, but
cannot detect a missing index or missing trailing columns. Compare the DDL
with the source definitions if metadata visibility is limited. Connection
failures and unexpected SQL errors stop inspection.

Keys covering exactly the primary key columns are skipped even if their order
differs. Add a separate index if queries rely on that order. Version 1
inspection snapshots may now include an optional `uniqueKeys` list per table.

Check collation and case sensitivity before loading. For example, a MySQL
key that treats `Sales` and `sales` as equal may allow both after migration.
PostgreSQL's default `UNIQUE` allows repeated keys when any key column is
NULL. Verify that this matches the intended behavior. Review secondary
indexes and foreign keys referencing non-primary keys separately.

Same-engine MySQL retains fractional `DATETIME`, `TIMESTAMP`
and `TIME` in the tested cases. The PostgreSQL/MySQL and PostgreSQL/MariaDB
lanes also preserve unzoned `TIME` for representable values at sufficient
destination precision. Align the source and target session time
zones for `TIMESTAMP` values. MySQL `TIME` durations outside PostgreSQL's
time-of-day range require a reviewed mapping. Supply target definitions for
computed columns and review expression defaults and update clauses. ENUM,
SET, BIT, YEAR, JSON, unsigned boundary values, large LOBs, collation fidelity
and full schema reconstruction are outside the certified scope.

### Oracle

Install the Oracle JDBC Thin driver in the distribution's `lib/` directory.
Use `oracle.jdbc.OracleDriver` in the Oracle endpoint's ETL properties.
For PostgreSQL lanes, install its JDBC driver as well. The tested driver
versions are ojdbc17 23.26.3.0.0 and pgjdbc 42.7.13.

Select one schema using its exact JDBC spelling, usually uppercase for an
unquoted Oracle user. If omitted, the CLI uses the connection's current
schema when available. Apply the generated, unqualified SQL as the empty
target schema owner. For Oracle, the owner needs a tablespace quota and
the `CREATE TABLE` and, for identities, `CREATE SEQUENCE` privileges.

Apply `setup-progress.sql` separately before a flexible load. Oracle commits
implicitly around DDL.

The supported scope is ordinary relational tables with scalar values,
literal text and numeric defaults, primary keys and foreign keys to primary
keys. Oracle `NUMBER`, native binary floats, bounded character types,
`RAW`, `DATE` and unzoned timestamps are mapped. Oracle `DATE` maps to
`TIMESTAMP(0)` on PostgreSQL to preserve time of day. Traditional Oracle
`FLOAT(p)` columns require a manual target mapping. Generated Oracle FK SQL
omits the default actions and emits supported `ON DELETE CASCADE` and
`ON DELETE SET NULL` clauses. Review diagnostics for unsupported actions and
computed columns emitted as ordinary columns.

Oracle target character declarations use character lengths. Check source
BYTE constraints, the target character set and byte ceilings, padding and
Oracle's conversion of empty strings to NULL. Check the precision and
exponent range before loading unbounded PostgreSQL numerics into Oracle.
Unsigned `BIGINT` maps to `NUMBER(20)`. Add a target constraint if writes
must enforce the original unsigned range.
PostgreSQL `bytea` maps to `BLOB`. LOB sizes and batch behavior, zoned
temporal types, generated expressions, PL/SQL, triggers, partitioning and
exact schema reconstruction are outside the certified scope.

Generated Oracle `BY DEFAULT` identities accept explicit IDs. Review and
adjust the identity counter after loading, before allowing generated IDs
(for example, review `ALTER TABLE ... MODIFY ... GENERATED BY DEFAULT AS
IDENTITY (START WITH LIMIT VALUE)` for the target version). Oracle
`NUMBER(38,0)` identity keys map to PostgreSQL `NUMERIC(38,0)` and accept
explicit IDs there. Configure subsequent automatic ID generation manually.

### H2

Use H2 in regular mode with the JDBC driver in `lib/` and
`org.h2.Driver` in the ETL connection properties. The usual default schema is
`PUBLIC`.

H2 schema generation covers common signed numbers, booleans, sized character
and binary data, dates and local times and timestamps, nullability, basic
literal defaults, and primary and foreign keys. Review omitted or uncertain
mappings. UUID, JSON, arrays, large objects, time-zone types, computed
expressions and expression defaults need manual handling. Generated
H2-to-H2 ETLs preserve unzoned `TIME` at sufficient destination precision. H2 compatibility modes and
cross-engine H2 migrations are outside the validated workflow.

JDBC reports both H2 identity modes as auto-increment. Schema generation emits
`GENERATED BY DEFAULT AS IDENTITY` with a diagnostic so inserts can keep the
source IDs. In regular H2 mode these inserts leave the counter unchanged.
Before applications write to the target, choose the intended next value
using the loaded data and the source counter configuration, then adjust it.
For example, if the intended next value is 43:

```sql
ALTER TABLE "Items" ALTER COLUMN "ID" RESTART WITH 43;
```

Review the desired identity mode and synchronize any standalone sequences
manually. See the [H2 SQL command reference](https://h2database.com/html/commands.html#alter_table_alter).
