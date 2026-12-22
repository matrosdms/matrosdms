/*
 * Copyright (c) 2026 Matrosdms
 * This program is dual-licensed under:
 * GNU Affero General Public License (AGPL v3) - Open Source, Copyleft.
 * Commercial License - Proprietary, Closed Source.
 * See the LICENSE file for full details.
 */
package net.schwehla.matrosdms.config.database;

import java.util.Locale;

import org.hibernate.boot.model.naming.Identifier;
import org.hibernate.boot.model.naming.PhysicalNamingStrategy;
import org.hibernate.engine.jdbc.env.spi.JdbcEnvironment;

/**
 * Column and table names exactly as Spring Boot 3 / Hibernate 6 made them, which is how every
 * existing schema was created: an underscore goes only between a lower-case letter and an upper-case
 * one followed by a lower-case letter, so "dateCreated" is date_created but "sha256Original" is
 * sha256original. Hibernate 7's snake case strategy (the Boot 4 default) and its own
 * CamelCaseToUnderscoresNamingStrategy (deprecated for removal) also split after a digit and would
 * look for sha256_original, which no existing database has.
 */
public class Boot3PhysicalNamingStrategy implements PhysicalNamingStrategy {

	@Override
	public Identifier toPhysicalCatalogName(Identifier name, JdbcEnvironment env) {
		return apply(name);
	}

	@Override
	public Identifier toPhysicalSchemaName(Identifier name, JdbcEnvironment env) {
		return apply(name);
	}

	@Override
	public Identifier toPhysicalTableName(Identifier name, JdbcEnvironment env) {
		return apply(name);
	}

	@Override
	public Identifier toPhysicalSequenceName(Identifier name, JdbcEnvironment env) {
		return apply(name);
	}

	@Override
	public Identifier toPhysicalColumnName(Identifier name, JdbcEnvironment env) {
		return apply(name);
	}

	static Identifier apply(Identifier name) {
		if (name == null)
			return null;
		StringBuilder builder = new StringBuilder(name.getText().replace('.', '_'));
		for (int i = 1; i < builder.length() - 1; i++) {
			if (Character.isLowerCase(builder.charAt(i - 1)) && Character.isUpperCase(builder.charAt(i))
					&& Character.isLowerCase(builder.charAt(i + 1)))
				builder.insert(i++, '_');
		}
		return new Identifier(builder.toString().toLowerCase(Locale.ROOT), name.isQuoted());
	}
}
