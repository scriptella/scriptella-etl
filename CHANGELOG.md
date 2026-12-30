# Changelog

## Unreleased

### Added

* [DuckDB via generic JDBC](docs/duckdb.md), with tested CSV-to-Parquet
  and H2-to-DuckDB examples (#88).

### Fixed

* Keep nine [Scriptella JDBC settings](docs/core-database-compatibility.md#jdbc-connection-properties)
  out of driver connection properties so strict drivers accept batching and other settings (#88).

* Fixed CSV reader resource leaks during script execution and query compilation.

### Changed

* Updated OKF knowledge files to reflect current CLI capabilities and database
  compatibility. Thanks to [@awhitford](https://github.com/awhitford), maker of
  [OKForest](https://www.okforest.ai/), for identifying the documentation gaps
  and contributing the update ([#94](https://github.com/scriptella/scriptella-etl/pull/94)).
* Improved CSV export performance for fields requiring quote or escape handling.

## [1.8.0]

### Added

* Request a successful early exit from an ETL with `etl.exit()` or
  `etl.exit(message)`. The current script or condition finishes, remaining
  ETL elements are skipped, and pending work follows normal commit and cleanup.
  Query providers may still consume rows after the exit request.
* Add SQLite `raw.values=true` for row-level extraction of values as returned
  by Xerial JDBC (#86). See the [SQLite driver guide](docs/sqlite.md#value-extraction).
* Fix SQLite BLOB reads, including empty blobs, NULLs, and mixed storage classes (#86).

* Generate editable PostgreSQL, MariaDB, MySQL, H2 or Oracle schema SQL from live JDBC metadata
  with `create-schema` (#79). The command connects only to the source and
  reports mappings and omissions that need review. Common schemas can be
  applied as generated after review. Offline JSON input is deferred.
  See the [schema generation guide](docs/database-migration.md#generate-and-apply-target-ddl).
* Export portable schema JSON with `inspect` and generate simple or resumable
  ETL artifacts with `create-migration` (#79).

* Validate Oracle-to-Oracle, Oracle-to-PostgreSQL and PostgreSQL-to-Oracle
  migrations with Oracle Free 23.26.2, including flexible recovery on Oracle
  targets. See the [Oracle migration workflow](docs/database-migration.md#oracle) (#79).
* Validate simple and resumable H2-to-H2 migrations with H2 2.4.240. Generated
  H2 identities accept explicit IDs and require a manual counter review after
  loading. Cross-engine H2 migrations are best-effort. See the
  [H2 migration workflow](docs/database-migration.md#h2).

* Validate simple MySQL-to-MySQL, MySQL-to-PostgreSQL and PostgreSQL-to-MySQL
  migrations with MySQL 8.4.11, plus flexible recovery on both MySQL targets.
  Preserve fractional temporal precision in same-engine MySQL and MariaDB
  migration. See the [MySQL migration workflow](docs/database-migration.md#mysql) (#79).

### Changed and fixed

* Optimize CSV parsing and writing to reduce overhead when reading and writing
  rows.

### Upgrade notes

* Use `create-migration` to replace DataMigrator generation in the CLI and Ant.
  Existing generated ETLs continue to run.

## [1.7.0]

Scriptella 1.7.0 reduces repeated SQL parsing overhead in data imports and adds
structured JSON data interchange and execution reporting, while retaining Java
17 as the minimum runtime and build JDK.

### Added

* Added a streaming JSON and JSON Lines driver with typed input and output
  templates, examples, and support for JSON-to-database, database-to-JSON,
  and JSON-to-JSON workflows (#72). See [the JSON guide](docs/json.md).
* Added optional periodic CLI progress reporting with `--progress` (#74).
  Counts describe observed work, not committed rows. See [CLI usage](docs/cli-usage.md).
* Added JSON execution reports for the CLI and Java API (#73), including
  success, failure and cancellation outcomes and available execution metrics.
  Batch, transaction, throughput, warning and other advanced metrics are
  deferred. See [the report guide](docs/reports/execution-report.md).
* Added opt-in connection closure after final use (#19). This commits pending
  work; later failures cannot roll it back. The default remains disabled. See
  [connection lifecycle](docs/connection-lifecycle.md).

### Changed and fixed

* **Faster repeated SQL execution:** reduce parsing and parameter setup for
  eligible static SQL, including repeated INSERTs used in CSV imports (#71).
  Scriptella caches the statement's binding plan while resolving fresh values
  for each execution. Dynamic SQL continues through the existing parser.
* Show elapsed time when ETL or `execute-sql` execution fails (#18).
* Propagate cancellation from `new-tx` scripts so pending transactions are
  rolled back instead of reporting success (#75).
* Added [batching and insert-performance guidance](docs/batching-performance.md).

### Upgrade notes

* Java 17 remains the minimum runtime and build JDK. Existing connection
  lifecycle behavior remains the default.
* JSON output is nontransactional and can remain partial after a failure.
  Driver-reported counts do not guarantee committed rows.
* Vendor JDBC drivers remain external; JSON support requires Jackson Core when
  used outside the bundled distribution.

## [1.6] — 2026-10-05

Scriptella 1.6 adds direct SQL execution, a shared environment-variable
namespace for configuration and credentials, and first-class file-backed
SQLite support. Java 17 remains the minimum runtime and build JDK.

### Added

* Added direct SQL execution without ETL XML (#63).
  `EtlExecutor.newSqlFileExecutor(...)` runs one UTF-8 SQL file through the
  normal executor. The `execute-sql` launcher command takes a JDBC URL,
  optional user, password, and driver class, and exactly one SQL file.
  Property and expression substitution is on by default, including JVM system
  properties such as `${schema}` and `?name` bindings. `--no-substitution`,
  and the Java `substitution` flag, keep dollar and question-mark expressions
  literal in the SQL file. The command reports completion counts unless
  `--no-stat` or `--quiet` is used. Exit status is `0` for success, `1` for
  execution failure, `2` for a missing SQL file, and `3` for invalid or
  missing arguments.
* Added the reserved, read-only `${env.FOO}` namespace for shared expressions,
  ETL configuration, and direct SQL connection settings (#65). A missing
  referenced variable fails without printing a value. Ordinary `${foo}` lookup
  and precedence are unchanged, and connection settings still expand when SQL
  substitution is off. `--password VALUE` remains convenience syntax and can
  expose the password in shell history and process listings; the documented
  alternative is `${env.DB_PASSWORD}` or another protected configuration path.
* Added first-class file-backed SQLite support (#66): a `sqlite` alias,
  canonical `jdbc:sqlite:` recognition, and autodetection. Tests pin Xerial
  SQLite JDBC 3.53.4.0. The driver is external and is not bundled. The
  verified scope is ordinary migration work on a SQLite file, including the
  canonical SQLite → PostgreSQL example. High-precision NUMERIC/REAL values
  can lose precision through SQLite and `Double`; do not treat the migration
  as lossless for arbitrary SQLite numerics.

### Upgrade notes

* Java 17 remains the minimum runtime and build JDK. Scriptella 1.3 remains
  the Java 8 compatibility line.
* Direct SQL, `${env.*}`, and the SQLite alias require Scriptella 1.6.
* `--check` remains experimental and performs only a lightweight static check.
* Vendor JDBC drivers, including Xerial SQLite JDBC, stay external. Supply
  them on the connection `classpath` or the application classpath.
* SQLite support is the verified file-backed contract in
  [docs/sqlite.md](docs/sqlite.md). It is not a version matrix, and it does
  not add SQLite-specific transaction behavior.

## [1.5] — 2026-09-08

Scriptella 1.5 is a focused compatibility and usability release that keeps
the Java 17 baseline while improving current JDBC database support, optional
integration dependencies, and release-time validation.

### Added

* Added first-class PostgreSQL and MariaDB adapters with canonical URL
  autodetection and current preferred driver classes.
* Added an experimental `--check` command that loads and statically checks an
  ETL configuration without opening configured connections or executing it.
* Added credential-safe diagnostics for missing, broken, or URL-incompatible
  JDBC drivers.

### Changed

* Updated the MySQL adapter to the current Connector/J driver class and
  documented a targeted MySQL 8.4.11 / Connector/J 26.7.0 validation lane.
  Oracle and SQL Server use current preferred driver classes but remain
  provisional without real-server matrix results.
* Replaced the vulnerable Commons Lang 2.6 / Velocity 1.7 integration with
  Apache Velocity Engine 2.4.1, Commons Lang 3.20.0, and SLF4J API 1.7.36.
* Updated the optional Spring driver to Spring Framework 7.0.9 and included
  its required standalone runtime dependencies.
* Added release validation on JDK 17 and JDK 25 while retaining Java 17
  class-file output.
* Added public H2 contract coverage for JDBC commit, rollback,
  parameter-binding, and value-flow behavior.

### Upgrade notes

* Java 17 remains the minimum runtime and build JDK. Scriptella 1.3 remains
  the Java 8 compatibility line.
* Vendor JDBC drivers are external dependencies and must be supplied through
  the connection `classpath` or the application runtime classpath.
* The Velocity and Spring optional integrations use new maintained runtime
  dependency sets; review their documented dependencies when upgrading.
* PostgreSQL and MariaDB have full recorded validation for the documented
  versions. MySQL validation is intentionally limited to the targeted lane;
  Oracle and SQL Server remain adapter-level, provisional support.

### Security and compatibility

* Replaced the vulnerable Commons Lang 2.6 / Velocity 1.7 integration with
  Apache Velocity Engine 2.4.1, Commons Lang 3.20.0, and SLF4J API 1.7.36.
  The optional Velocity driver now requires the maintained dependency set.
* Updated the optional Spring driver from the unsupported 5.3.39 line through
  Spring Framework 6.2.12 to the OSS-supported Spring Framework 7.0.9. This
  addresses the later 6.2.x DataBinder and SpEL advisories while retaining
  Java 17 compatibility. See
  [the issue #58 security disposition](https://github.com/scriptella/scriptella-etl/issues/58).
  The standalone source runtime set includes Spring's required Micrometer
  Observation/Common APIs and JSpecify annotations.
* Release CI now builds and tests Maven and Ant paths on JDK 17 and JDK 25.
  Both paths compile Scriptella with a Java 17 class-file baseline.
* PostgreSQL and MariaDB are the tested first-class database targets for
  Scriptella 1.5, using the recorded release-validation matrix. MySQL has one
  targeted validation lane using MySQL Server 8.4.11 and Connector/J 26.7.0;
  it is intentionally not a broad MySQL compatibility matrix.

## [1.4] — 2026-08-14

Scriptella 1.4 is a maintenance and modernization release focused on making
the project easier to build, run, and maintain on current Java platforms while
preserving its lightweight ETL model and existing scripting behavior.

### Changed

* **Java 17** is the build and runtime baseline; Maven and Ant compile with
  **`release=17`** (class-file major version **61**). Scriptella 1.3 remains
  for Java 8.
* **JavaScript** upgraded to the official Rhino 1.9.1 JSR-223 provider. The
  binary and examples distributions bundle `rhino-engine` and `rhino` under
  `lib/`; supported JavaScript aliases fall back to Rhino when the requested
  primary engine is absent.
* **Janino** → 3.1.12, **JavaMail** → `com.sun.mail:javax.mail:1.6.2`,
  **Activation** → 1.1.1, **Ant** → 1.10.17, **Commons Logging** → 1.2.
  Commons JEXL stays on **2.0.1** for 1.4 (2.1.1 rejected: `var`/`return`
  become reserved words and break existing `${var}` scripts).
* **Velocity** → 1.7 with explicit Commons Collections 3.2.2 and Commons Lang
  2.6 dependencies; the bundled `velocity-dep.jar` fat JAR was removed.
* **H2** → 2.4.240 as the bundled database used by tests and examples.

### Removed

* **ODBC / JDBC-ODBC bridge adapter** (`driver="odbc"`,
  `sun.jdbc.odbc.JdbcOdbcDriver`) and the `samples/odbc` example — the JDK
  bridge has not existed since Java 8 and cannot work on the Java 17 baseline.
  Use Scriptella 1.3 only if you still depend on that adapter, or a maintained
  third-party JDBC driver with a normal JDBC connection / `GenericDriver`.
* **HSQLDB 1.8** as the bundled test/sample database, including its adapter,
  committed JAR, license, Maven/Ant dependencies, and provider-specific CSV
  sample. Database-backed tests and examples now use H2 2.4.240.

### Upgrade notes

* JDK 17 is the minimum runtime and build JDK; artifacts use Java 17 bytecode.
  Runtime and Maven builds were tested on Temurin 17 and 21, while release
  packaging uses JDK 17, Ant 1.10.17, and DTDDoc 1.1.0.
* Keep the binary distribution layout intact when using JavaScript. Maven and
  embedded consumers must add `org.mozilla:rhino-engine:1.9.1` to the
  application classpath; a script connection's `classpath` alone is not a
  JSR-223 provider installation mechanism.
* ODBC users: there is no Scriptella `odbc` driver in 1.4.
* Bundled examples that previously created HSQLDB file databases now create H2
  databases. Existing HSQLDB database files are not converted automatically.

## [1.3] — 2026-07-17

Release 1.3 establishes a maintainable Java 8 baseline while preserving the
existing Maven modules, Ant-built all-in-one JAR, and distribution archives.

### Added

* Added a shell-command driver for executing external commands as Scriptella
  scripts or queries ([#32]).
* Added regression coverage for DTD validation of `<include>` inside `<script>`
  ([#29]). The maintained DTD was already correct, so no runtime or DTD change
  was required.
* Added regression coverage confirming that JDBC `ID` result columns take
  precedence over a same-named global property ([#20]). The reported defect was
  not reproducible in the supported Java 8/HSQLDB path.

### Changed

#### Compatibility

* Set Java 8 as the required runtime baseline and Maven bytecode target.
* Switched JavaScript execution from Nashorn-specific behavior to Rhino through
  a JSR 223 adapter, addressing JavaScript compatibility issue [#2].
* Updated project metadata and documentation to describe focused maintenance
  development and the supported release environment.

#### Build and packaging

* Restored reproducible Maven module builds and tests with Maven 3.6 or newer.
* Preserved the Ant 1.10.17 workflow for the all-in-one JAR and binary, source,
  and examples ZIP archives.
* Made Ant test failures fail the build instead of allowing a successful exit.
* Bundled the Rhino engine and JSR 223 adapter, with license material, so Ant
  builds work from a fresh checkout without requiring Maven dependency staging.
* Removed Apache Forrest website generation from the project build while
  retaining Javadoc and DTD documentation generation. Full distribution builds
  continue to use the external DTDDoc 1.1.0 tool.
* Updated the Maven compiler and Javadoc plugins where required for the release
  build; obsolete Cobertura execution was removed from the normal build path.
* Migrated publication from the retired OSSRH service to the Sonatype Central
  Publisher Portal, with manual approval retained before public release.

#### Dependencies

* Reconciled Maven and standalone-distribution Velocity versions at 1.6.2 and
  added explicit distribution license material.
* Added Rhino 1.7.10 and `rhino-js-engine` 1.7.10 for JavaScript execution.
* Aligned the examples distribution with the Maven-managed JavaMail 1.4.1 and
  Activation 1.1 versions and added explicit license material.
* Kept remaining runtime and integration dependencies unchanged to limit
  release risk.

#### Website and documentation

* Replaced the Forrest-generated public website with directly maintained HTML5
  and CSS while preserving the principal public URLs and useful deep links.
* Removed obsolete Forrest assets, generated PDF page variants, and broken-link
  reports from the website repository.
* Updated the README, reference material, project status, build requirements,
  support links, and release wording.

### Upgrade notes

* Java 8 is the supported baseline. Release 1.3 artifacts target Java 8
  bytecode; newer runtimes are not part of the 1.3 compatibility promise.
* JavaScript ETL should explicitly select `language=rhino`. Scripts that depend
  on Nashorn-specific behavior should be tested and adjusted before upgrading.
* The shell driver executes operating-system commands with the permissions of
  the Scriptella process; review command input and deployment permissions before
  enabling it in untrusted workflows.
* Maven consumers continue to use the `org.scriptella` group ID introduced in
  1.2. The module layout and artifact IDs are unchanged.
* Building the full standalone distribution requires Ant 1.10.17 and an
  external DTDDoc 1.1.0 installation; normal Maven builds do not require
  DTDDoc.

### Deferred and known limitations

* JDK 17 compatibility is deferred to Scriptella 1.4. Java 21 compatibility is
  future work after JDK 17 unless later planning changes that target.
* Broad Spring, JavaMail/Jakarta, reporting-plugin, and other dependency
  upgrades remain deferred.
* Issue [#20] remains deferred unless a concrete failing ETL and database/driver
  combination is provided.

## [1.2] — 2019-10-03

* Changed published Maven coordinates to the `org.scriptella` group ID.
* Updated the Janino driver to 3.1.0.

## [1.1] — 2012-12-28

* Added JEXL 2.0 support.
* Added flexible parsing and formatting rules for text and CSV drivers.
* Added JDBC query and script batch execution support.
* Added detection of a missing `query.next()` call.
* Fixed SQL parsing of ternary expressions.

## [1.0] — 2010-05-05

* Added CUBRID support and improved JDBC driver auto-detection.
* Added the `nostat` command-line option.
* Updated the HSQLDB, Velocity, Janino, and H2 dependencies.
* Fixed class loading in EAR deployments, HTTP URL writes, lazy connection
  initialization, DB2 null handling, and CSV/text null expansion.

For changes before 1.0 and additional historical detail, see
[`forrest/status.xml`](forrest/status.xml).

[#2]: https://github.com/scriptella/scriptella-etl/issues/2
[#20]: https://github.com/scriptella/scriptella-etl/issues/20
[#29]: https://github.com/scriptella/scriptella-etl/issues/29
[#32]: https://github.com/scriptella/scriptella-etl/issues/32
[1.6]: https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.6
[1.5]: https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.5
[1.4]: https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.4
[1.3]: https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.3
[1.2]: https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.2
[1.1]: https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.1
[1.0]: https://github.com/scriptella/scriptella-etl/releases/tag/1.0
