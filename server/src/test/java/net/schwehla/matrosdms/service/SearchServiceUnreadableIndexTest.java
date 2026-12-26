/*
 * Copyright (c) 2026 Matrosdms
 * This program is dual-licensed under:
 * GNU Affero General Public License (AGPL v3) - Open Source, Copyleft.
 * Commercial License - Proprietary, Closed Source.
 * See the LICENSE file for full details.
 */
package net.schwehla.matrosdms.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.lucene.index.CorruptIndexException;
import org.apache.lucene.index.IndexFormatTooOldException;
import org.apache.lucene.store.LockObtainFailedException;
import org.hibernate.search.util.common.SearchException;
import org.junit.jupiter.api.Test;

/** Which index failures make the start-up check rebuild the index from the database. */
class SearchServiceUnreadableIndexTest {

	@Test
	void anIndexInACodecLuceneNoLongerShipsIsUnreadable() {
		// What Hibernate Search 8.4 / Lucene 9.12 reports for an index written by MatrosDMS <= 1.4.2
		var spi = new IllegalArgumentException(
				"An SPI class of type org.apache.lucene.codecs.Codec with name 'Lucene99' does not exist.");
		var codec = new IllegalArgumentException(
				"Could not load codec 'Lucene99'. Did you forget to add lucene-backward-codecs.jar?", spi);
		var failure = new SearchException("HSEARCH000284: Unable to open index readers: " + codec.getMessage(), codec);

		assertThat(SearchService.isUnreadableIndex(failure)).isTrue();
	}

	@Test
	void anOldOrDamagedIndexIsUnreadable() {
		assertThat(SearchService.isUnreadableIndex(
				new SearchException("open", new IndexFormatTooOldException("segments_3", "format 7")))).isTrue();
		assertThat(SearchService.isUnreadableIndex(
				new RuntimeException(new CorruptIndexException("checksum failed", "_0.cfs")))).isTrue();
	}

	@Test
	void otherFailuresAreNoReasonToThrowTheIndexAway() {
		assertThat(SearchService.isUnreadableIndex(
				new SearchException("lock", new LockObtainFailedException("write.lock held")))).isFalse();
		assertThat(SearchService.isUnreadableIndex(new IllegalArgumentException("Unknown field 'foo'"))).isFalse();
		assertThat(SearchService.isUnreadableIndex(new IllegalStateException("database down"))).isFalse();
		assertThat(SearchService.isUnreadableIndex(null)).isFalse();
	}
}
