# SQLite support in Scriptella

Use `driver="sqlite"` with Xerial SQLite JDBC `3.53.4.0` (`org.sqlite.JDBC`):

```xml
<connection id="source" driver="sqlite"
            url="jdbc:sqlite:/absolute/path/source.db"
            classpath="lib/sqlite-jdbc-3.53.4.0.jar"/>
```

Canonical `jdbc:sqlite:` URLs also select SQLite when the driver is omitted
or set to `auto`. The alias is in `scriptella-drivers`; embedded applications
need that module as well as `scriptella-core`. Supply the external Xerial JAR
through the connection `classpath` (relative to the ETL file) or application
runtime classpath. It is a pinned test dependency, not a bundled runtime driver.
Use an existing parent directory and an absolute database path to avoid
working-directory ambiguity. SQLite can create a new file for a missing path;
check source paths before migration to avoid reading an unintended empty file.

The initial support scope is file-backed SQLite for ordinary migration
workloads: schema creation, reads/writes, persistence, signed 64-bit integers,
common numeric values, Unicode/text, NULL versus empty text, successful commit,
and rollback after failure. The adapter uses the existing generic JDBC
implementation; no SQLite-specific transaction architecture is introduced.

The [canonical SQLite → PostgreSQL sample](https://github.com/scriptella/scriptella-etl/tree/master/samples/sqlite-to-postgresql)
seeds the SQLite file with Scriptella and checks the destination with native psql.
The verified boundary is PostgreSQL 17.11 with pgJDBC 42.7.13; it does not imply
verification of other server destinations.

## Value extraction

**Upcoming in 1.8.0.** SQLite BLOB values are read as byte arrays, including
zero-length arrays for empty blobs. SQL NULL returns Java `null`.
Default extraction still uses the cached JDBC column type to select temporal
conversions. For example, a column classified as a timestamp can still apply
timestamp conversion to later rows with a different storage class. Use
`raw.values=true` to reliably preserve arbitrary mixed storage classes as
returned by Xerial JDBC.

Set `raw.values=true` on the source connection to read every query value
through Xerial JDBC's `ResultSet.getObject()`:

```xml
<connection id="source" driver="sqlite"
            url="jdbc:sqlite:/absolute/path/source.db"
            classpath="lib/sqlite-jdbc-3.53.4.0.jar">
    raw.values=true
</connection>
```

The default is `false`, which keeps Scriptella's existing JDBC temporal
conversions. With raw extraction, temporal values stored as TEXT, INTEGER or
REAL arrive as strings or numbers. Use this mode to preserve date-only text,
empty strings, and numeric date representations. Adapt ETL expressions and
destination bindings that expect Java date or timestamp objects. The option
changes query reads. Parameter binding continues to use the existing JDBC rules.
Raw extraction preserves the values Xerial returns. Precision lost in source
storage or during destination affinity conversion cannot be recovered.

## Numeric precision

SQLite's dynamic numeric representation can lose precision for high-precision
decimals. Xerial may expose NUMERIC/REAL as `Double`; generic JDBC transfer to
PostgreSQL NUMERIC can round further. In the investigation, the literal
`1234567890.123456789` became SQLite REAL, read as `1234567890.1234567`, and
arrived as PostgreSQL NUMERIC `1234567890.12346`. Direct JDBC reproduced this
without Scriptella. Do not assume lossless migration of arbitrary SQLite
numeric values.

Explicit conversion is required when exact decimal fidelity matters. Preserve
exact source decimals as TEXT and explicitly convert to BigDecimal or a target
NUMERIC value; this sample does not implement a decimal adapter. Conversion
cannot recover precision already lost in source REAL storage.

## Public compatibility evidence

The small `SQLiteTest` in the drivers module runs against an actual temporary
SQLite file using the pinned Xerial driver. It exercises alias resolution and
auto selection, schema creation, query-to-parameter-bound writes, persistence,
representative values, commit, and deliberate primary-key failure with rollback.
Fresh direct JDBC connections verify stored values and transaction results.
Run it with Java 17 selected:

```sh
mvn -pl drivers -am test -Dtest=SQLiteTest,AutoDriverTest \
    -Dsurefire.failIfNoSpecifiedTests=false
```

The [reproducible #62 investigation](https://gist.github.com/ejboy/e3768dd452cbae4ecf5775e176a0da70)
also verifies SQLite independently with Python sqlite3, the PostgreSQL boundary
with direct pgJDBC and psql, and a direct-JDBC decimal control.
SQLite needs no provisioning container and is not part of the Testcontainers
matrix. No version matrix or broad SQLite suite is implied.

The 1.8.0 tests also cover binary values and mixed storage classes, raw temporal
representations, default timestamp conversion, and batched and non-batched transfers.
WAL, concurrent writers/locking, STRICT mode, foreign-key behavior, boolean
mappings, reverse migrations, and special decimal adapters remain outside this
verified contract.
