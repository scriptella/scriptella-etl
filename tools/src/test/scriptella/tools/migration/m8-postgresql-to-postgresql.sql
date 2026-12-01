-- Scriptella schema DDL for PostgreSQL
-- Review before applying in the intended target database and schema.
-- Review indexes, unique and check constraints, collation and other database objects separately.
-- Review: Fixture source diagnostic
-- Review: TableName[catalog=origin, schema=app, name=child] foreign key excluded referencing TableName[catalog=origin, schema=external, name=missing] omitted (parent outside the selection or missing). Select or create the parent and review the constraint.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column created omitted its source default. Define an equivalent target default manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column id omitted automatic value generation. Define the intended identity or sequence manually.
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
    "flags" BOOLEAN DEFAULT TRUE NOT NULL,
    "narrow" SMALLINT DEFAULT 0 NOT NULL,
    "amount" NUMERIC NOT NULL,
    "payload" BYTEA NOT NULL,
    "memo" TEXT NOT NULL,
    "clock" TIME(6) NOT NULL,
    "created" TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    "document" JSONB NOT NULL,
    PRIMARY KEY ("id", "name")
);

ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE CASCADE;
ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE SET DEFAULT;
ALTER TABLE "child" ADD FOREIGN KEY ("id", "name") REFERENCES "order""s`" ("id", "name") ON UPDATE NO ACTION ON DELETE SET NULL;
