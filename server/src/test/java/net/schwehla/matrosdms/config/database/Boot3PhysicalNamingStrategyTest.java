/*
 * Copyright (c) 2026 Matrosdms
 * This program is dual-licensed under:
 * GNU Affero General Public License (AGPL v3) - Open Source, Copyleft.
 * Commercial License - Proprietary, Closed Source.
 * See the LICENSE file for full details.
 */
package net.schwehla.matrosdms.config.database;

import static org.assertj.core.api.Assertions.assertThat;

import org.hibernate.boot.model.naming.Identifier;
import org.junit.jupiter.api.Test;

class Boot3PhysicalNamingStrategyTest {

	private static String physical(String logical) {
		return Boot3PhysicalNamingStrategy.apply(Identifier.toIdentifier(logical)).getText();
	}

	@Test
	void namesAreThoseOfTheExistingSchema() {
		// item_metadata in V10__init_database.sql
		assertThat(physical("sha256Original")).isEqualTo("sha256original");
		assertThat(physical("sha256Stored")).isEqualTo("sha256stored");
		assertThat(physical("sha256_canonical")).isEqualTo("sha256_canonical");
		assertThat(physical("ItemMetadata")).isEqualTo("item_metadata");
		assertThat(physical("FILE_ID")).isEqualTo("file_id");
		assertThat(physical("dateCreated")).isEqualTo("date_created");
		// no underscore before a run of capitals
		assertThat(physical("itemUUID")).isEqualTo("itemuuid");
		// a path (embedded attribute) becomes underscores
		assertThat(physical("a.b")).isEqualTo("a_b");
	}
}
