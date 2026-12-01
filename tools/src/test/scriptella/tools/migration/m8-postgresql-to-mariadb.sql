-- Scriptella schema DDL for MariaDB
-- Review before applying in the intended target database and schema.
-- Review indexes, unique and check constraints, collation and other database objects separately.
-- Review: Fixture source diagnostic
-- Review: TableName[catalog=origin, schema=app, name=child] foreign key deferred referencing TableName[catalog=origin, schema=app, name=order"s`] omitted (deferrable constraint). Review whether an immediate constraint is suitable.
-- Review: TableName[catalog=origin, schema=app, name=child] foreign key excluded referencing TableName[catalog=origin, schema=external, name=missing] omitted (parent outside the selection or missing). Select or create the parent and review the constraint.
-- Review: TableName[catalog=origin, schema=app, name=child] foreign key ordinary referencing TableName[catalog=origin, schema=app, name=order"s`] may exceed MariaDB InnoDB index size limits. Review indexed column lengths, target character set and InnoDB settings.
-- Review: TableName[catalog=origin, schema=app, name=child] foreign key set-default referencing TableName[catalog=origin, schema=app, name=order"s`] omitted (unsupported or unknown referential action). Review the source constraint.
-- Review: TableName[catalog=origin, schema=app, name=child] foreign key set-null referencing TableName[catalog=origin, schema=app, name=order"s`] omitted (SET NULL requires nullable child columns in MariaDB). Review child nullability or choose a different referential action before adding the constraint.
-- Review: TableName[catalog=origin, schema=app, name=child] primary key may exceed MariaDB InnoDB index size limits. Review indexed column lengths, target character set and InnoDB settings.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column amount mapped to DECIMAL(38,10). Review unbounded or unsupported numeric dimensions.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column created mapped to DATETIME(6). Review time zone semantics.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column created omitted its source default. Define an equivalent target default manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column document mapped to JSON. Review JSON representation and operators.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column id omitted automatic value generation. Define the intended identity or sequence manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column memo mapped to LONGTEXT. Review text size limits.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column payload mapped to LONGBLOB. Review binary length and padding.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column unknown omitted (unsupported type opaque). Define it manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] primary key may exceed MariaDB InnoDB index size limits. Review indexed column lengths, target character set and InnoDB settings.

CREATE TABLE `child` (
    `id` BIGINT NOT NULL,
    `name` VARCHAR(800) NOT NULL,
    PRIMARY KEY (`id`, `name`)
) ENGINE=InnoDB;

CREATE TABLE `order"s``` (
    `id` BIGINT NOT NULL,
    `name` VARCHAR(800) DEFAULT 'O''Brien' NOT NULL,
    `signed` SMALLINT DEFAULT -42 NOT NULL,
    `flags` BOOLEAN DEFAULT TRUE NOT NULL,
    `narrow` SMALLINT DEFAULT 0 NOT NULL,
    `amount` DECIMAL(38,10) NOT NULL,
    `payload` LONGBLOB NOT NULL,
    `memo` LONGTEXT NOT NULL,
    `clock` TIME(6) NOT NULL,
    `created` DATETIME(6) NOT NULL,
    `document` JSON NOT NULL,
    PRIMARY KEY (`id`, `name`)
) ENGINE=InnoDB;

ALTER TABLE `child` ADD FOREIGN KEY (`id`, `name`) REFERENCES `order"s``` (`id`, `name`) ON UPDATE NO ACTION ON DELETE CASCADE;
