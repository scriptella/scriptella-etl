-- Scriptella schema DDL for PostgreSQL
-- Review before applying in the intended target database and schema.
-- Review indexes, unique and check constraints, collation and other database objects separately.
-- Review: Fixture source diagnostic
-- Review: TableName[catalog=origin, schema=app, name=child] foreign key excluded referencing TableName[catalog=origin, schema=external, name=missing] omitted (parent outside the selection or missing). Select or create the parent and review the constraint.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column amount mapped to NUMERIC(20,4). Review unsigned range.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column clock mapped to TIME(6). Review MariaDB TIME durations outside PostgreSQL's time-of-day range.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column created mapped to TIMESTAMP(6). Review session time-zone conversion lost when mapping MariaDB TIMESTAMP to PostgreSQL TIMESTAMP WITHOUT TIME ZONE.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column created omitted its source default. Define an equivalent target default manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column document mapped to TEXT. Review character length and padding.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column flags mapped to SMALLINT. Review BOOLEAN or TINYINT(1) ambiguity.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column id omitted automatic value generation. Define the intended identity or sequence manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column memo mapped to TEXT. Review text size limits.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column narrow mapped to SMALLINT. Review unsigned range constraints.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column payload mapped to BYTEA. Review binary length and padding.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column unknown omitted (unsupported type opaque). Define it manually.

CREATE TABLE "child" (
    "id" BIGINT NOT NULL,
    "name" VARCHAR(800) NOT NULL,
    PRIMARY KEY ("id", "name")
);

CREATE TABLE "order""s`" (
    "id" BIGINT NOT NULL,
    "name" VARCHAR(800) DEFAULT 'O''Brien' NOT NULL,
    "signed" SMALLINT DEFAULT -42 NOT NULL,
    "flags" SMALLINT DEFAULT 1 NOT NULL,
    "narrow" SMALLINT DEFAULT 0 NOT NULL,
    "amount" NUMERIC(20,4) NOT NULL,
    "payload" BYTEA NOT NULL,
    "memo" TEXT NOT NULL,
    "clock" TIME(6) NOT NULL,
    "created" TIMESTAMP(6) NOT NULL,
    "document" TEXT NOT NULL,
    PRIMARY KEY ("id", "name")
);

ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE CASCADE;
ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE SET DEFAULT;
ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE SET NULL;
