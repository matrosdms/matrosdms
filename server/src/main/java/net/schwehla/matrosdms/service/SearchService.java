/*
 * Copyright (c) 2026 Matrosdms
 * This program is dual-licensed under:
 * GNU Affero General Public License (AGPL v3) - Open Source, Copyleft.
 * Commercial License - Proprietary, Closed Source.
 * See the LICENSE file for full details.
 */
package net.schwehla.matrosdms.service;

import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;

import org.apache.lucene.index.CorruptIndexException;
import org.apache.lucene.index.IndexFormatTooNewException;
import org.apache.lucene.index.IndexFormatTooOldException;
import org.apache.lucene.index.IndexNotFoundException;
import org.hibernate.search.engine.search.common.BooleanOperator;
import org.hibernate.search.engine.search.predicate.dsl.PredicateFinalStep;
import org.hibernate.search.engine.search.predicate.dsl.SearchPredicateFactory;
import org.hibernate.search.engine.search.query.SearchResult;
import org.hibernate.search.mapper.orm.session.SearchSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import net.schwehla.matrosdms.domain.search.ESearchDimension;
import net.schwehla.matrosdms.domain.search.MSearchResult;
import net.schwehla.matrosdms.entity.DBItem;
import net.schwehla.matrosdms.search.SearchCriteria;
import net.schwehla.matrosdms.service.domain.AttributeLookupService;

@Service
public class SearchService {

	@Autowired
	private EntityManager entityManager;

	@Autowired
	private EntityManagerFactory entityManagerFactory;

	@Autowired
	private AttributeLookupService attributeLookupService;

	@Transactional(readOnly = true)
	public void indexSingleItem(Long itemId) {
		SearchSession searchSession = org.hibernate.search.mapper.orm.Search.session(entityManager);
		DBItem item = entityManager.find(DBItem.class, itemId);
		if (item != null) {
			searchSession.indexingPlan().addOrUpdate(item);
		}
	}

	/** Opens the index readers, so it fails when Lucene cannot read the index on disk. */
	@Transactional(readOnly = true)
	public long countIndexedItems() {
		return org.hibernate.search.mapper.orm.Search.session(entityManager)
				.search(DBItem.class)
				.where(f -> f.matchAll())
				.fetchTotalHitCount();
	}

	/**
	 * True when a failure says the index on disk is unusable as such: written in a format this
	 * Lucene does not read (an index from an older release) or damaged. The index is derived from
	 * the database, so the answer is a rebuild, not a compatibility layer for old formats.
	 */
	public static boolean isUnreadableIndex(Throwable failure) {
		Throwable t = failure;
		for (int depth = 0; t != null && depth < 20; depth++, t = t.getCause()) {
			if (t instanceof IndexFormatTooOldException || t instanceof IndexFormatTooNewException
					|| t instanceof CorruptIndexException || t instanceof IndexNotFoundException) {
				return true;
			}
			// A codec that is not on the classpath: Lucene 9.12 dropped Lucene99 (MatrosDMS <= 1.4.2)
			if (t instanceof IllegalArgumentException && t.getMessage() != null
					&& t.getMessage().startsWith("Could not load codec")) {
				return true;
			}
		}
		return false;
	}

	@Transactional(readOnly = true)
	public List<String> getAllIndexedUuids() {
		SearchSession searchSession = org.hibernate.search.mapper.orm.Search.session(entityManager);
		return searchSession.search(DBItem.class)
				.select(f -> f.field("uuid", String.class))
				.where(f -> f.matchAll())
				.fetchAllHits();
	}

	/**
	 * Title, context, types, issue date and file name of every filed document that is not archived,
	 * straight from the index: what the classifier needs to recognise a series ("Bezügemitteilung
	 * 2026-05") and where its latest documents went.
	 */
	@Transactional(readOnly = true)
	@SuppressWarnings("unchecked")
	public List<MSearchResult> allFiledTitles() {
		SearchSession searchSession = org.hibernate.search.mapper.orm.Search.session(entityManager);
		return searchSession.search(DBItem.class)
				.select(f -> f.composite(
						f.field("uuid", String.class),
						f.field("name", String.class),
						f.field("infoContext.name", String.class),
						f.field("infoContext.uuid", String.class),
						f.field("kindList.name", String.class).multi(),
						f.field("issueDate", LocalDate.class),
						f.field("filename", String.class)))
				.where(f -> f.bool()
						.must(f.matchAll())
						.mustNot(f.match().field("isArchived").matching(true)))
				.fetchAllHits()
				.stream()
				.map(hit -> new MSearchResult((String) hit.get(0), (String) hit.get(1), null, (String) hit.get(2),
						(String) hit.get(3), null, null, null, (List<String>) hit.get(4), (LocalDate) hit.get(5), null,
						(String) hit.get(6), 1f, null))
				.collect(Collectors.toList());
	}

	@Transactional(readOnly = true)
	public Page<MSearchResult> search(SearchCriteria rootCriteria, int offset, int limit) {
		if (rootCriteria == null) {
			return new PageImpl<>(Collections.emptyList());
		}

		SearchSession searchSession = org.hibernate.search.mapper.orm.Search.session(entityManager);

		int pageNumber = offset / (limit > 0 ? limit : 20);
		Pageable pageable = PageRequest.of(pageNumber, limit);

		SearchResult<List<?>> result = searchSession
				.search(DBItem.class)
				.select(
						f -> f.composite(
								f.field("uuid", String.class),
								f.field("name", String.class),
								f.field("description", String.class),
								f.field("infoContext.name", String.class),
								f.field("infoContext.uuid", String.class),
								f.field("store.shortname", String.class),
								f.field("store.uuid", String.class),
								f.field("storageItemIdentifier", String.class),
								f.field("kindList.name", String.class).multi(),
								f.field("issueDate", LocalDate.class),
								f.field("stage", String.class),
								f.field("filename", String.class),
								f.score(),
								f.highlight("fulltext")))
				.where(f -> f.bool()
						.must(buildPredicate(f, rootCriteria))
						.mustNot(f.match().field("isArchived").matching(true)))
				.fetch(offset, limit);

		// Find max score for normalization
		float maxScore = result.hits().stream()
				.map(hit -> (float) hit.get(12)) // Score is at index 12
				.max(Float::compare)
				.orElse(1f);
		if (maxScore <= 0)
			maxScore = 1f;

		final float normalizer = maxScore;

		List<MSearchResult> dtos = result.hits().stream()
				.map(
						hit -> {
							// 0:uuid, 1:name, 2:desc, 3:ctxName, 4:ctxUuid, 5:storeName, 6:storeUuid,
							// 7:storeNum, 8:tags, 9:date, 10:stage, 11:filename, 12:score, 13:highlight

							List<String> fragments = (List<String>) hit.get(13);
							String highlight = (fragments != null && !fragments.isEmpty())
									? String.join("...", fragments)
									: null;

							float rawScore = (float) hit.get(12);
							float normalizedScore = rawScore / normalizer;

							return new MSearchResult(
									(String) hit.get(0),
									(String) hit.get(1),
									(String) hit.get(2),
									(String) hit.get(3),
									(String) hit.get(4),
									(String) hit.get(5),
									(String) hit.get(6),
									(String) hit.get(7),
									(List<String>) hit.get(8),
									(LocalDate) hit.get(9),
									(String) hit.get(10),
									(String) hit.get(11),
									normalizedScore,
									highlight);
						})
				.collect(Collectors.toList());

		return new PageImpl<>(dtos, pageable, result.total().hitCount());
	}

	private PredicateFinalStep buildPredicate(SearchPredicateFactory f, SearchCriteria node) {

		if (node.getType() == SearchCriteria.Type.GROUP) {
			var bool = f.bool();

			if (node.getChildren() != null) {
				for (SearchCriteria child : node.getChildren()) {
					PredicateFinalStep childPred = buildPredicate(f, child);

					switch (node.getLogic()) {
						case AND -> bool.must(childPred);
						case OR -> bool.should(childPred);
						case NOT -> bool.mustNot(childPred);
					}
				}
			}

			return bool;
		}

		return buildLeaf(f, node);
	}

	private PredicateFinalStep buildLeaf(SearchPredicateFactory f, SearchCriteria node) {

		// Handle missing field gracefully
		if (node.getField() == null) {
			return f.matchAll();
		}

		String fieldBase = node.getField().getLuceneField();
		String val = node.getValue();

		if (val == null)
			val = "";

		return switch (node.getOperator()) {
			case EQ -> {
				// FIXED: UUID Search Implementation
				if ("uuid".equals(fieldBase)) {
					yield f.match().field("uuid").matching(val);
				}
				// ATTRIBUTE: value is encoded as "attrName=attrValue"
				if (node.getField() == ESearchDimension.ATTRIBUTE) {
					int sep = val.indexOf('=');
					if (sep > 0) {
						String attrName = val.substring(0, sep);
						String attrVal = val.substring(sep + 1);
						String uuid = attributeLookupService.getUuid(attrName);
						String field = (uuid != null) ? "attr." + uuid : "attr." + attrName;
						yield f.match().field(field).matching(attrVal);
					}
					yield f.matchAll();
				}
				if ("fulltext".equals(fieldBase)) {
					yield f.match().field(fieldBase).matching(val);
				}
				yield f.match().field(fieldBase + ".uuid").matching(val);
			}

			case CONTAINS -> {
				if (node.getField() == ESearchDimension.FULLTEXT) {
					yield f.simpleQueryString()
							.field("name")
							.boost(3.0f)
							.field("filename")
							.boost(3.0f)
							.field("description")
							.boost(2.0f)
							.field("uuid")
							.boost(10.0f)
							.fields("fulltext", "attr.*", "kindList.name", "infoContext.name")
							.matching(val)
							.defaultOperator(BooleanOperator.AND);
				}
				// ATTRIBUTE fuzzy match: value encoded as "attrName=attrValue"
				if (node.getField() == ESearchDimension.ATTRIBUTE) {
					int sep = val.indexOf('=');
					if (sep > 0) {
						String attrName = val.substring(0, sep);
						String attrVal = val.substring(sep + 1);
						String uuid = attributeLookupService.getUuid(attrName);
						String field = (uuid != null) ? "attr." + uuid : "attr." + attrName;
						yield f.match().field(field).matching(attrVal).fuzzy(1);
					}
					yield f.matchAll();
				}
				yield f.match().field(fieldBase).matching(val).fuzzy(1);
			}

			case GT -> {
				if (node.getField() == ESearchDimension.ATTRIBUTE) {
					int sep = val.indexOf('='); if (sep > 0) { String attrName = val.substring(0, sep); String attrVal = val.substring(sep + 1); String uuid = attributeLookupService.getUuid(attrName); String field = (uuid != null) ? "attr." + uuid : "attr." + attrName; yield f.range().field(field).greaterThan(attrVal); } yield f.matchAll();
				}
				yield f.range().field(fieldBase).greaterThan(val);
			}
			case LT -> {
				if (node.getField() == ESearchDimension.ATTRIBUTE) {
					int sep = val.indexOf('='); if (sep > 0) { String attrName = val.substring(0, sep); String attrVal = val.substring(sep + 1); String uuid = attributeLookupService.getUuid(attrName); String field = (uuid != null) ? "attr." + uuid : "attr." + attrName; yield f.range().field(field).lessThan(attrVal); } yield f.matchAll();
				}
				yield f.range().field(fieldBase).lessThan(val);
			}
			case GTE -> {
				if (node.getField() == ESearchDimension.ATTRIBUTE) {
					int sep = val.indexOf('='); if (sep > 0) { String attrName = val.substring(0, sep); String attrVal = val.substring(sep + 1); String uuid = attributeLookupService.getUuid(attrName); String field = (uuid != null) ? "attr." + uuid : "attr." + attrName; yield f.range().field(field).atLeast(attrVal); } yield f.matchAll();
				}
				yield f.range().field(fieldBase).atLeast(val);
			}
			case LTE -> {
				if (node.getField() == ESearchDimension.ATTRIBUTE) {
					int sep = val.indexOf('='); if (sep > 0) { String attrName = val.substring(0, sep); String attrVal = val.substring(sep + 1); String uuid = attributeLookupService.getUuid(attrName); String field = (uuid != null) ? "attr." + uuid : "attr." + attrName; yield f.range().field(field).atMost(attrVal); } yield f.matchAll();
				}
				yield f.range().field(fieldBase).atMost(val);
			}

			default -> f.matchAll();
		};
	}

	// No @Transactional: the mass indexer manages its own sessions/transactions,
	// an outer transaction only pins a connection for the whole reindex run. Without one,
	// Search.session(entityManager) fails (HSEARCH800016: the shared EntityManager only exists
	// inside a transaction), so the indexer comes from the mapping, which needs no session.
	// The index is dropped and created anew rather than purged: a purge has to open the old index,
	// which fails when it is in a format this Lucene does not read, or damaged.
	public void reindexAll() {
		try {
			org.hibernate.search.mapper.orm.Search.mapping(entityManagerFactory)
					.scope(DBItem.class)
					.massIndexer()
					.dropAndCreateSchemaOnStart(true)
					.startAndWait();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException("Reindexing was interrupted", e);
		}
	}
}