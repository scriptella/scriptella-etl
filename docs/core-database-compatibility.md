# Core database compatibility

Scriptella supports a broad spectrum of databases through JDBC and other
providers. This page helps users configure Scriptella with common relational
databases and understand their compatibility, including the preferred driver,
driver class, URL, validation status, and known limitations. It is not an
exhaustive list of every database Scriptella can connect to.

Scriptella does not bundle vendor JDBC drivers. Download the appropriate driver
from its vendor and make its JAR available through the connection `classpath`
or the Scriptella runtime classpath.

## Core database validation targets

The table summarizes the tested configurations for general JDBC and ETL
compatibility. See [compatibility validation](#compatibility-validation) for
the release history and [migration certification](#migration-certification)
for the separate workflow coverage and driver versions used in migration runs.

| Database | Scriptella alias | Preferred JDBC class | Canonical URL prefix | Tested server and JDBC driver | Validation scope |
|---|---|---|---|---|---|
| PostgreSQL | `postgresql` | `org.postgresql.Driver` | `jdbc:postgresql:` | PostgreSQL `17.11` / pgJDBC `42.7.13` | 1.7.0 packaged JDBC contract and 1.8.0 Testcontainers ETL copy and rollback |
| MariaDB | `mariadb` | `org.mariadb.jdbc.Driver` | `jdbc:mariadb:` | MariaDB `11.8.8` / Connector/J `3.5.7` | 1.7.0 packaged JDBC contract and 1.8.0 Testcontainers ETL copy and rollback |
| MySQL | `mysql` | `com.mysql.cj.jdbc.Driver` | `jdbc:mysql:` | MySQL `8.4.11` / Connector/J `26.7.0` | 1.7.0 targeted packaged JDBC contract for one server and driver pair |
| Oracle Database | `oracle` | `oracle.jdbc.OracleDriver` | `jdbc:oracle:` | Oracle Free `23.26.2` / ojdbc17 `23.26.3.0.0` | 1.8.0 Testcontainers ETL copy and rollback |
| Microsoft SQL Server | `mssql` | `com.microsoft.sqlserver.jdbc.SQLServerDriver` | `jdbc:sqlserver:` | SQL Server `2022-CU26` on Linux / mssql-jdbc `13.6.0.jre11` | 1.8.0 Testcontainers ETL copy and rollback |
| [DuckDB](duckdb.md) | automatic | `org.duckdb.DuckDBDriver` | `jdbc:duckdb:` | JDBC 1.5.6.0 and 2.0.1.0 | **Upcoming in 1.9.0** — H2 copy, rollback and CSV to Parquet |
| SQLite | `sqlite` | `org.sqlite.JDBC` | `jdbc:sqlite:` | SQLite `3.53.4` bundled with Xerial SQLite JDBC `3.53.4.0` | 1.8.0 file-backed JDBC tests, including binary and raw values |

When upgrading to Scriptella 1.5, use current JDBC driver generations. The
legacy MySQL and Oracle driver class names and the SQL Server 2000, jTDS, and
`jdbc:microsoft:` routes are no longer part of the first-class database
adapter baseline.

## Obtaining drivers

| Database | Vendor distribution | Maven coordinate or JAR pattern |
|---|---|---|
| PostgreSQL | [pgJDBC downloads](https://jdbc.postgresql.org/download/) | `org.postgresql:postgresql:VERSION`; `postgresql-VERSION.jar` |
| MariaDB | [MariaDB Connector/J](https://mariadb.com/docs/connectors/mariadb-connector-j/) | `org.mariadb.jdbc:mariadb-java-client:VERSION`; `mariadb-java-client-VERSION.jar` |
| MySQL | [MySQL Connector/J](https://dev.mysql.com/downloads/connector/j/) | `com.mysql:mysql-connector-j:VERSION`; `mysql-connector-j-VERSION.jar` |
| Oracle Database | [Oracle JDBC downloads](https://www.oracle.com/database/technologies/appdev/jdbc-downloads.html) | `com.oracle.database.jdbc:ojdbc17:VERSION`; `ojdbc17.jar` for JDK 17 and later |
| Microsoft SQL Server | [Microsoft JDBC Driver downloads](https://learn.microsoft.com/sql/connect/jdbc/download-microsoft-jdbc-driver-for-sql-server) | `com.microsoft.sqlserver:mssql-jdbc:VERSION.jre11`; `mssql-jdbc-VERSION.jre11.jar` for JDK 17 |
| SQLite | [Xerial SQLite JDBC](https://github.com/xerial/sqlite-jdbc/releases/tag/3.53.4.0) | `org.xerial:sqlite-jdbc:3.53.4.0`; `sqlite-jdbc-3.53.4.0.jar` |

These coordinates identify external runtime drivers for users and validation;
they are not dependencies of the Scriptella product build or distribution.

## JDBC connection properties

**Upcoming in 1.9.0** — Available in source builds.

The generic JDBC adapter keeps these exact, case-sensitive names for Scriptella
and removes them from the properties passed to the JDBC driver.

* `statement.batchSize`, `statement.cache`, `statement.fetchSize`
* `statement.separator`, `statement.separator.singleline`, `keepformat`, `substitution`
* `autocommit.size`, `flushBeforeQuery`

Other names, including `autocommit`, `transaction.isolation` and vendor options
such as pgJDBC's `reWriteBatchedInserts`, continue to pass through. Individual
adapters may consume additional settings.

## Connection classpath examples

The following examples assume that the ETL file is next to a `lib/` directory.
Connection `classpath` values are resolved relative to the ETL file. Replace
the placeholder credentials with values from a protected properties or secret
store; do not commit passwords to an ETL file.

PostgreSQL:

```xml
<connection id="postgresql" driver="postgresql"
            url="jdbc:postgresql://db.example.com:5432/app"
            user="app_user" password="${db.password}"
            classpath="lib/postgresql-42.7.13.jar"/>
```

MariaDB:

```xml
<connection id="mariadb" driver="mariadb"
            url="jdbc:mariadb://db.example.com:3306/app"
            user="app_user" password="${db.password}"
            classpath="lib/mariadb-java-client-3.5.7.jar"/>
```

MySQL:

```xml
<connection id="mysql" driver="mysql"
            url="jdbc:mysql://db.example.com:3306/app"
            user="app_user" password="${db.password}"
            classpath="lib/mysql-connector-j-26.7.0.jar"/>
```

Oracle Database:

```xml
<connection id="oracle" driver="oracle"
            url="jdbc:oracle:thin:@//db.example.com:1521/app"
            user="app_user" password="${db.password}"
            classpath="lib/ojdbc17.jar"/>
```

Microsoft SQL Server:

```xml
<connection id="mssql" driver="mssql"
            url="jdbc:sqlserver://db.example.com:1433;databaseName=app;encrypt=true;trustServerCertificate=false"
            user="app_user" password="${db.password}"
            classpath="lib/mssql-jdbc-13.6.0.jre11.jar"/>
```

The tested Microsoft JDBC driver uses TLS encryption and validates the server
certificate by default. The SQL Server example states both settings explicitly.
Use a server name that matches the certificate and provide trust material
through the JVM trust store or the driver's `trustStore` properties.
Setting `trustServerCertificate=true` disables certificate validation and is
appropriate only for a controlled local test with a self-signed certificate,
not for production.

See the [Microsoft JDBC encryption guidance](https://learn.microsoft.com/sql/connect/jdbc/connecting-with-ssl-encryption)
for the driver-specific trust-store options.

## Compatibility validation

### Packaged JDBC contract

The [Scriptella 1.7.0 binary ZIP](https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.7.0)
passed the packaged JDBC contract on 2026-11-03 with OpenJDK 25.0.4. The
[1.7.0 evidence record](https://github.com/scriptella/scriptella-etl/blob/d1df61bed63663316b8abc1a16e93773b8dd38e5/docs/core-database-compatibility.md#core-database-validation-targets)
identifies run `2026-11-03T172315Z` and the ZIP SHA-256
`1c8ec413bd4814680afde98081b61222f1158a48acd4a633af4a3eabfc3a3263`.

| Database | Server or engine | JDBC driver |
|---|---|---|
| PostgreSQL | 17.11 | pgJDBC 42.7.13 |
| MariaDB | 11.8.8 | MariaDB Connector/J 3.5.7 |
| MySQL | 8.4.11 | MySQL Connector/J 26.7.0 |
| H2 | 2.4.240 | H2 JDBC 2.4.240 |

The harness checked connection, alias and URL autodetection, parameterized reads
and writes, data transfer between each server database and H2 in both
directions, and commit and rollback through fresh connections. These were
transfers between prepared schemas on 1.7.0. See
[migration certification](#migration-certification) for the packaged checks
of schema generation and generated migration ETLs.

### Public real-database compatibility tests

The [Scriptella Testcontainers suite](https://github.com/scriptella/scriptella-testcontainers)
checks ETL copy, representative JDBC values, and rollback using published
Scriptella artifacts. All four jobs passed in each of these recorded runs.

| Scriptella version | Run |
|---|---|
| 1.5 | [34651591632](https://github.com/scriptella/scriptella-testcontainers/actions/runs/34651591632) |
| 1.6 | [37403043986](https://github.com/scriptella/scriptella-testcontainers/actions/runs/37403043986) |
| 1.7.0 | [41696161604](https://github.com/scriptella/scriptella-testcontainers/actions/runs/41696161604) |
| 1.8.0 | [47894480970](https://github.com/scriptella/scriptella-testcontainers/actions/runs/47894480970) |

The [published compatibility history](https://github.com/scriptella/scriptella-testcontainers/blob/main/docs/compatibility-results.md)
records these same server and JDBC pins for all four runs.

| Database | Server | JDBC driver |
|---|---|---|
| PostgreSQL | 17.11 (Alpine 3.24 image) | pgJDBC 42.7.13 |
| MariaDB | 11.8.8 | MariaDB Connector/J 3.5.7 |
| Oracle Free | 23.26.2 | ojdbc17 23.26.3.0.0 |
| SQL Server | 2022 CU26 on Linux (Ubuntu 22.04 image) | mssql-jdbc 13.6.0.jre11 |

The results cover those container and driver pairs and the focused ETL
contract. Migration generator and recovery results are recorded separately
below. MySQL and SQLite are outside this published-artifact matrix.

## SQLite

The verified file-backed configuration uses SQLite 3.53.4 bundled with
Xerial SQLite JDBC 3.53.4.0. The tests use a real temporary database file,
independently of Testcontainers.

| Scriptella version | Evidence and coverage |
|---|---|
| 1.6 | The [tagged SQLite guide](https://github.com/scriptella/scriptella-etl/blob/scriptella-parent-1.6/docs/sqlite.md#public-compatibility-evidence) records the original file-backed contract and the bounded SQLite-to-PostgreSQL investigation. |
| 1.7.0 | [Release-candidate CI](https://github.com/scriptella/scriptella-etl/actions/runs/41683147031) passed on Java 17 and 25, covering alias and URL selection, schema creation, parameterized reads and writes, representative values, persistence, commit, and rollback. |
| 1.8.0 | The [tagged SQLite guide](https://github.com/scriptella/scriptella-etl/blob/scriptella-parent-1.8.0/docs/sqlite.md#public-compatibility-evidence) records the file-backed tests, including binary values, mixed storage classes, raw temporal values, default timestamp conversion, and batched and non-batched transfers. |

The [SQLite guide](sqlite.md) describes NUMERIC/REAL precision loss and the
limits of the file-backed contract, including WAL, concurrent writers,
STRICT mode, foreign-key behavior, and reverse migration. The
[1.7.0 SQLite-to-PostgreSQL sample](https://github.com/scriptella/scriptella-etl/tree/scriptella-parent-1.7.0/samples/sqlite-to-postgresql)
uses a prepared target. SQLite target DDL generation is outside the 1.8.0
migration certification.

## Migration certification

The 1.8.0 migration evidence covers three distinct checks. Schema generation
applies the generated target DDL and inspects the result. Simple migration
runs the generated data-copy ETL and verifies the loaded rows. Flexible
recovery checks that finished tables are skipped and failed tables can be
replayed after rollback, where listed.

| Tested Scriptella artifact | Database and JDBC versions | Schema generation and simple migration | Flexible verification |
|---|---|---|---|
| Final 1.8.0 binary ZIP | PostgreSQL 17.11 / pgJDBC 42.7.14, MariaDB 11.8.8 / Connector/J 3.5.10 | Same-engine and cross-engine in all four directions | PostgreSQL to MariaDB walkthrough skipped a completed table and loaded the remaining table. |
| Packaged 1.8.0 development builds | PostgreSQL 17.11 / pgJDBC 42.7.13, MariaDB 11.8.8 / Connector/J 3.5.7 | Targeted TIME conversion and precision checks | PostgreSQL to MariaDB rollback and retry, plus a focused PostgreSQL-to-PostgreSQL batched TIME recovery check. |
| Packaged 1.8.0 development build | MySQL 8.4.11 / Connector/J 26.7.0, PostgreSQL 17.11 / pgJDBC 42.7.13 | MySQL to MySQL and both directions between MySQL and PostgreSQL | Rollback and retry in both MySQL-target directions. |
| Packaged 1.8.0 development build | Oracle Free 23.26.2 / ojdbc17 23.26.3.0.0, PostgreSQL 17.11 / pgJDBC 42.7.13 | Oracle to Oracle and both directions between Oracle and PostgreSQL | Rollback and retry in both Oracle-target directions. |
| 1.8.0 development verification, including packaged acceptance | H2 2.4.240 / H2 JDBC 2.4.240 | H2 to H2 in regular mode | Rollback and retry in regular mode. |

The [final 1.8.0 binary ZIP](https://github.com/scriptella/scriptella-etl/releases/tag/scriptella-parent-1.8.0)
passed all four PostgreSQL/MariaDB schema and simple migration checks on Java 17.
The same ZIP passed the [PostgreSQL-to-MariaDB walkthrough](https://scriptella.org/howto/postgresql-mariadb-migration.html),
including the edited simple ETL and flexible resume. The tested ZIP SHA-256 was
`af350713aa49821c6b6c367bef51cb78562e14831f895f5e7ad47216007736ac`.

The packaged development checks used separate 1.8.0-line builds. The
Oracle run used a working tree based on `55f09c6` (ZIP SHA-256
`1d9c46d3e6367ece1c178964d4eede4ab9f38e8787fc2f2e56556c42d1863e90`).
The MySQL run used a working tree based on `bfda70a` (ZIP SHA-256
`415c6fc04acd1cafd86cdc11fe979a8f5e0c472226a567473574d0dd94ef8f87`).
The later TIME and H2 acceptance checks also passed against a snapshot built
from `62d9a10ccbc2ff8dc83aaf973516bddcd322c3f5` (ZIP SHA-256
`6ee8432cece7fec0c333d4fd200c16a7c9096e4e3354a16c442e8befe3eb5914`).

The [tagged migration guide](https://github.com/scriptella/scriptella-etl/blob/scriptella-parent-1.8.0/docs/database-migration.md#database-compatibility)
records the release scope and links the workflows, type limits, and manual
review steps for each target. The
[packaged migration regressions](https://github.com/scriptella/scriptella-testcontainers#packaged-migration-regressions)
describe additional focused MySQL and MariaDB checks that use an explicitly
supplied launcher. They are separate from the published-artifact workflow.

These fixtures cover documented column types and key relationships. Review
generated SQL, type conversions, defaults, and identity counters before
loading. Oracle certification is limited to the documented scalar scope.
Cross-engine H2 is best-effort. Flexible recovery requires transactional target
tables, stable source data, and one active runner per migration ID. An
incomplete step replays the whole table. See the
[migration reference](https://scriptella.org/reference/database-migration.html#compatibility)
for the operational limits and tested directions.

For help with a deployment or to request compatibility validation for another
database, see the [Scriptella support page](https://scriptella.org/support.html).
