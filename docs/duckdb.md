# DuckDB with Scriptella

**Upcoming in 1.9.0** — Official DuckDB support is available in source builds.
The batched copy example requires the JDBC property filtering added for 1.9.0.

Use the generic JDBC driver with one external `org.duckdb:duckdb_jdbc` JAR
on the runtime classpath. Choose a JAR containing native code for your JVM
platform. We tested 1.5.6.0 on Intel macOS and 2.0.1.0 on Linux amd64.
The 2.0.1.0 JAR lacks the Intel macOS native library.

Use `jdbc:duckdb:` for a temporary in-memory database or a URL such as
`jdbc:duckdb:/data/sales.db` for a persistent file. Automatic discovery
works with the JAR on the runtime classpath. To select the driver explicitly,
set `driver="org.duckdb.DuckDBDriver"`. Omit credentials and leave
`autocommit` and `transaction.isolation` unset. DuckDB checks connection
options and may reject unfamiliar names.

## Aggregate a CSV and export Parquet

For files DuckDB can read directly, run the transformation inside DuckDB
to avoid passing each row through JDBC. Save this as an ETL file and adjust
the absolute paths. Use a CSV with the header `region,cents` and a fresh
output path. The rows `West,10`, `East,20` and `West,30` produce totals
of 40 for West and 20 for East. Database rollback does not undo file writes.

```xml
<!DOCTYPE etl SYSTEM "http://scriptella.org/dtd/etl.dtd">
<etl>
    <connection id="db" url="jdbc:duckdb:"/>
    <script>
        COPY (
            SELECT region, sum(cents)::BIGINT AS revenue
            FROM read_csv('/data/sales.csv', header=true)
            GROUP BY region
        ) TO '/data/summary.parquet' (FORMAT PARQUET);
    </script>
</etl>
```

## Copy rows from H2 into DuckDB

Add the H2 JDBC JAR to the runtime classpath too. Start with a fresh DuckDB
file in a writable directory. The setup connection creates the target table
in a separate ETL run so it exists before batching starts.

```xml
<!DOCTYPE etl SYSTEM "http://scriptella.org/dtd/etl.dtd">
<etl>
    <connection id="db" url="jdbc:duckdb:/data/sales.db"/>
    <script>CREATE TABLE sales(id INTEGER PRIMARY KEY, cents INTEGER)</script>
</etl>
```

Run this second ETL to copy three rows in one full batch and one partial
batch. Replace the source URL and query with your own to load existing data.
A duplicate key aborts the load and rolls back prior inserts in the transaction.

```xml
<!DOCTYPE etl SYSTEM "http://scriptella.org/dtd/etl.dtd">
<etl>
    <connection id="target" url="jdbc:duckdb:/data/sales.db">
        statement.batchSize=2
        threads=1
    </connection>
    <connection id="source" driver="h2" url="jdbc:h2:mem:"/>
    <query connection-id="source">
        SELECT X AS id, X * 10 AS cents FROM SYSTEM_RANGE(1,3) ORDER BY X
        <script connection-id="target">
            INSERT INTO sales VALUES (?id, ?cents)
        </script>
    </query>
</etl>
```

Scriptella consumes `statement.batchSize` and forwards `threads` to DuckDB.
See [JDBC connection properties](core-database-compatibility.md#jdbc-connection-properties).
This support covers ETL scripts. The database migration toolkit has no DuckDB target.

## Run the integration tests

From the repository root run `mvn -Pduckdb -pl drivers -am test`.
The profile adds DuckDB JDBC 1.5.6.0 only to the test classpath.
On Linux amd64 add `-Dduckdb.jdbc.version=2.0.1.0` to exercise that version.
