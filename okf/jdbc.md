---
type: Compatibility reference
title: Scriptella JDBC support and tested databases
description: Scriptella supports JDBC databases broadly, with a smaller documented set of tested server and driver combinations.
tags: [scriptella, databases, jdbc, compatibility, validation]
sources:
  - id: compatibility
    resource: https://github.com/scriptella/scriptella-etl/blob/master/docs/core-database-compatibility.md
    title: Core database compatibility
  - id: sqlite
    resource: https://github.com/scriptella/scriptella-etl/blob/master/docs/sqlite.md
    title: SQLite guide
  - id: changelog
    resource: https://github.com/scriptella/scriptella-etl/blob/master/CHANGELOG.md
    title: Scriptella changelog
---

# JDBC database support

Scriptella is not limited to a fixed database catalog. `scriptella-core`
contains a generic JDBC bridge and can work with JDBC databases broadly when a
compatible vendor JDBC driver and its fully qualified driver class are
supplied.

The optional [`scriptella-drivers` module](providers.md) also provides
convenient aliases for a number of databases, including both commonly used and
more specialized databases. These aliases are conveniences rather than the
boundary of Scriptella's JDBC support.

# Tested databases

The following table records the server and driver combinations for which the
project maintains compatibility guidance and validation evidence. It is
qualified evidence, not a simple supported/unsupported boolean and not an
industry certification.

| Database | Scriptella alias | Preferred JDBC class | Canonical JDBC URL prefix | Tested server and JDBC driver | Validation scope |
| --- | --- | --- | --- | --- | --- |
| PostgreSQL | `postgresql` | `org.postgresql.Driver` | `jdbc:postgresql:` | PostgreSQL `17.11` / pgJDBC `42.7.13` | 1.7.0 packaged JDBC contract; 1.8.0 Testcontainers ETL copy and rollback |
| MariaDB | `mariadb` | `org.mariadb.jdbc.Driver` | `jdbc:mariadb:` | MariaDB `11.8.8` / Connector/J `3.5.7` | 1.7.0 packaged JDBC contract; 1.8.0 Testcontainers ETL copy and rollback |
| MySQL | `mysql` | `com.mysql.cj.jdbc.Driver` | `jdbc:mysql:` | MySQL `8.4.11` / Connector/J `26.7.0` | 1.7.0 targeted packaged JDBC contract for one server and driver pair |
| Oracle Database | `oracle` | `oracle.jdbc.OracleDriver` | `jdbc:oracle:` | Oracle Free `23.26.2` / ojdbc17 `23.26.3.0.0` | 1.8.0 Testcontainers ETL copy and rollback |
| Microsoft SQL Server | `mssql` | `com.microsoft.sqlserver.jdbc.SQLServerDriver` | `jdbc:sqlserver:` | SQL Server `2022-CU26` on Linux / mssql-jdbc `13.6.0.jre11` | 1.8.0 Testcontainers ETL copy and rollback |
| SQLite | `sqlite` | `org.sqlite.JDBC` | `jdbc:sqlite:` | SQLite `3.53.4` bundled with Xerial SQLite JDBC `3.53.4.0` | 1.8.0 file-backed JDBC tests, including binary and raw values |

Each result covers the listed server and driver versions and the named scope
only. The MySQL result does not imply a broad MySQL compatibility matrix. The
SQLite result covers ordinary work on a database file; high-precision NUMERIC
and REAL values can lose precision.

This table covers general JDBC and ETL compatibility. The schema and migration
generators have their own tested directions and driver versions, recorded under
[migration certification](https://github.com/scriptella/scriptella-etl/blob/master/docs/core-database-compatibility.md#migration-certification).

This table is not an exhaustive list of databases Scriptella can use.

# Other JDBC databases

Other JDBC databases, including databases for which Scriptella has existing
built-in adapters, may be used outside this table. For example,
the `scriptella-drivers` module includes adapters for H2, DB2, CUBRID, Derby,
AS/400, Sybase, and others. A database does not need to appear in the
tested databases table to be usable through JDBC. For a database
without a convenient alias, supply its compatible vendor JDBC driver and fully
qualified driver class through the normal [provider model](providers.md).

# External drivers

Vendor JDBC drivers are not bundled by `scriptella-core`. Supply the vendor JAR
through the application runtime classpath or the ETL connection's `classpath`
attribute. The [first-migration example](examples/first-migration.md) shows
this as an external deployment input.
