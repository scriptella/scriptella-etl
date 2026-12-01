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
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column created omitted its source default. Define an equivalent target default manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column document mapped to LONGTEXT. Review character length and padding.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column id uses a fresh AUTO_INCREMENT counter. Review the next value after loading data.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] column unknown omitted (unsupported type opaque). Define it manually.
-- Review: TableName[catalog=origin, schema=app, name=order"s`] primary key may exceed MariaDB InnoDB index size limits. Review indexed column lengths, target character set and InnoDB settings.

CREATE TABLE `child` (
    `id` BIGINT NOT NULL,
    `name` VARCHAR(800) NOT NULL,
    PRIMARY KEY (`id`, `name`)
) ENGINE=InnoDB;

CREATE TABLE `order"s``` (
    `id` BIGINT AUTO_INCREMENT NOT NULL,
    `name` VARCHAR(800) DEFAULT 'O''Brien' NOT NULL,
    `signed` SMALLINT DEFAULT -42 NOT NULL,
    `flags` TINYINT(1) DEFAULT TRUE NOT NULL,
    `narrow` TINYINT UNSIGNED DEFAULT 0 NOT NULL,
    `amount` DECIMAL(20,4) UNSIGNED NOT NULL,
    `payload` VARBINARY(40) NOT NULL,
    `memo` MEDIUMTEXT NOT NULL,
    `clock` TIME(6) NOT NULL,
    `created` TIMESTAMP(6) NOT NULL,
    `document` LONGTEXT NOT NULL,
    PRIMARY KEY (`id`, `name`)
) ENGINE=InnoDB;

ALTER TABLE `child` ADD FOREIGN KEY (`id`, `name`) REFERENCES `order"s``` (`id`, `name`) ON UPDATE NO ACTION ON DELETE CASCADE;
