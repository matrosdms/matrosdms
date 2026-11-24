/*
 * Copyright (c) 2026 Matrosdms
 * This program is dual-licensed under:
 * GNU Affero General Public License (AGPL v3) - Open Source, Copyleft.
 * Commercial License - Proprietary, Closed Source.
 * See the LICENSE file for full details.
 */
package net.schwehla.matrosdms.ai.strategy;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.ahocorasick.trie.Emit;
import org.ahocorasick.trie.Trie;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Component;

import net.schwehla.matrosdms.ai.IPredictionStrategy;
import net.schwehla.matrosdms.domain.ai.ClassificationCandidates;
import net.schwehla.matrosdms.domain.ai.ClassificationCandidates.Candidate;
import net.schwehla.matrosdms.domain.inbox.Prediction;
import net.schwehla.matrosdms.domain.search.EOperator;
import net.schwehla.matrosdms.domain.search.ESearchDimension;
import net.schwehla.matrosdms.domain.search.MSearchResult;
import net.schwehla.matrosdms.search.SearchCriteria;
import net.schwehla.matrosdms.service.SearchService;
import net.schwehla.matrosdms.service.message.DigestResultMessage;

import opennlp.tools.tokenize.SimpleTokenizer;

@Component
public class HeuristicPredictionStrategy implements IPredictionStrategy {

	private static final Logger log = LoggerFactory.getLogger(HeuristicPredictionStrategy.class);

	@Autowired
	private SearchService searchService;

	@Autowired
	private ContextHistoryService contextHistoryService;

	@Override
	public String getId() {
		return "heuristic";
	}

	@Override
	public void analyze(String fullText, String filename, ClassificationCandidates candidates,
			DigestResultMessage result) {
		long start = System.currentTimeMillis();

		Prediction p = result.getPrediction();
		Map<String, Double> fieldConf = new LinkedHashMap<>();
		LocalDate today = LocalDate.now();
		// Set by the metadata step from the file itself (sent date and subject of an e-mail):
		// more reliable than anything guessed from the text, so it is kept.
		LocalDate dateFromFile = p.getDocumentDate();
		String titleFromFile = p.getTitle();

		// 1. Normalize text if available
		String normalizedText = (fullText != null && !fullText.isBlank()) ? normalizeText(fullText) : "";
		String safeFilename = filename != null ? filename.toLowerCase() : "";

		// ── PHASE A: Context detection ──────────────────────────────────────────────

		// A0. The series the document continues ("Bezügemitteilung 2026-05" → the November one):
		// context and type of its latest documents, the user's current way of filing it.
		Candidate selectedContext = null;
		Optional<SeriesFinder.Series> series = findSeries(fullText, filename, candidates);
		if (series.isPresent()) {
			SeriesFinder.Series s = series.get();
			selectedContext = candidates.contexts().stream()
					.filter(c -> c.uuid().equals(s.contextUuid()))
					.findFirst().orElse(null);
			if (selectedContext != null) {
				p.setContext(selectedContext.uuid());
				p.setSummary("Series '" + s.name() + "': " + s.agreeing() + " of the latest " + s.considered()
						+ " in '" + selectedContext.name() + "'");
				fieldConf.put("context", s.confidence());
			}
		}

		// A1. Dynamic Filename History Scoring
		// Scores each context by comparing the incoming filename against filenames
		// that have already been filed there — no stored patterns needed.
		if (selectedContext == null && !safeFilename.isBlank()) {
			FilenameMatch byName = scoreContextByFilenameHistory(safeFilename, candidates.contexts());
			if (byName != null) {
				selectedContext = byName.context();
				p.setContext(selectedContext.uuid());
				p.setSummary("File name like those in '" + selectedContext.name() + "' ("
						+ String.join(", ", byName.shared()) + ")");
				fieldConf.put("context", byName.confidence());
				log.debug("Heuristic: context matched via filename history → '{}'", selectedContext.name());
			}
		}

		// A2. Text-based Aho-Corasick (score-based, picks highest-frequency match)
		if (selectedContext == null && !normalizedText.isBlank()) {
			Map<String, Candidate> contextMap = new HashMap<>();
			Trie.TrieBuilder builder = Trie.builder().ignoreCase().ignoreOverlaps().onlyWholeWords();
			for (Candidate c : candidates.contexts()) {
				String name = c.name().toLowerCase();
				if (name.length() < 3)
					continue; // Skip very short names (too many false positives)
				builder.addKeyword(name);
				contextMap.put(name, c);
			}
			Trie trie = builder.build();

			Collection<Emit> emits = trie.parseText(normalizedText);
			if (!emits.isEmpty()) {
				// Score by frequency: count how many times each candidate name appears
				Map<Candidate, Long> scores = new HashMap<>();
				for (Emit e : emits) {
					Candidate c = contextMap.get(e.getKeyword().toLowerCase());
					if (c != null)
						scores.merge(c, 1L, Long::sum);
				}
				Optional<Map.Entry<Candidate, Long>> best = scores.entrySet().stream()
						.max(Comparator.comparingLong(Map.Entry::getValue));

				if (best.isPresent()) {
					selectedContext = best.get().getKey();
					p.setContext(selectedContext.uuid());
					p.setSummary(
							"Matched folder '" + selectedContext.name() + "' (" + best.get().getValue() + "x in text)");
					// Confidence scales with frequency: 1 hit = 0.80, 3+ hits = 0.92
					double textConf = Math.min(0.92, 0.80 + (best.get().getValue() - 1) * 0.06);
					fieldConf.put("context", textConf);
				}
			}
		}

		// ── PHASE B: Kind detection ─────────────────────────────────────────────────

		// B0. The type of the series' latest documents
		if (selectedContext != null && series.isPresent()
				&& selectedContext.uuid().equals(series.get().contextUuid())) {
			SeriesFinder.kind(series.get(), candidates.kinds()).ifPresent(k -> {
				p.setKind(k.uuid());
				fieldConf.put("kind", 0.85);
				appendSummary(p, "Type '" + k.name() + "' like the series");
			});
		}

		if (selectedContext != null && !fieldConf.containsKey("kind")) {
			// B1. Majority-vote : last N documents filed into this context → most common
			// kind
			boolean kindMatched = proposeBestKindFromContext(selectedContext.uuid(), candidates.kinds(), p);
			if (kindMatched) {
				fieldConf.put("kind", 0.72);
			}
		}

		// B2. Semantic similarity: search nearest-neighbour docs by fulltext →
		// cross-ref kind
		if (!fieldConf.containsKey("kind") && !normalizedText.isBlank()) {
			boolean semanticKind = proposeSimilarDocKind(normalizedText, candidates.kinds(), p,
					selectedContext != null ? selectedContext.uuid() : null);
			if (semanticKind) {
				fieldConf.put("kind", 0.68);
			}
		}

		// B3. Text-based kind keyword scoring (independent fallback)
		if (!fieldConf.containsKey("kind") && !normalizedText.isBlank()) {
			Candidate bestKind = scoreKindFromText(normalizedText, candidates.kinds());
			if (bestKind != null) {
				p.setKind(bestKind.uuid());
				if (p.getSummary() == null || p.getSummary().isBlank()) {
					p.setSummary("Document type '" + bestKind.name() + "' detected from content");
				}
				fieldConf.put("kind", 0.65);
			}
		}

		// ── PHASE C: Issue date ──────────────────────────────────────────────────────
		// Use the RAW text, not the OpenNLP-normalized text: the tokenizer inserts
		// spaces around punctuation ("2024-03-05" -> "2024 - 03 - 05"), which the
		// date regex can never match. IssueDateFinder skips the text layer's own
		// processed_date, which used to be taken as the date of every document.
		if (dateFromFile != null) {
			fieldConf.put("documentDate", 0.95);
		} else {
			Optional<IssueDateFinder.Found> found = IssueDateFinder.find(fullText, today)
					.or(() -> IssueDateFinder.fromFilename(filename, today));
			p.setDocumentDate(found.map(IssueDateFinder.Found::date).orElse(null));
			found.ifPresent(f -> {
				fieldConf.put("documentDate", f.confidence());
				appendSummary(p, "Date: " + f.evidence());
			});
		}

		// ── PHASE E: Title ───────────────────────────────────────────────────────────
		if (titleFromFile != null) {
			fieldConf.put("title", 0.90);
		} else {
			proposeTitle(fullText, filename, selectedContext, series, candidates, p).ifPresent(t -> {
				p.setTitle(t.title());
				fieldConf.put("title", t.confidence());
				appendSummary(p, "Title: " + t.evidence());
			});
		}

		// ── PHASE D: Metadata ────────────────────────────────────────────────────────
		p.setStrategyId("heuristic");
		p.setFieldConfidences(fieldConf);
		p.setConfidence(fieldConf.values().stream().mapToDouble(Double::doubleValue).average().orElse(0.0));

		log.debug("Heuristic: {}ms '{}' → context={} kind={} conf={}",
				System.currentTimeMillis() - start, filename,
				p.getContext(), p.getKind(), String.format("%.2f", p.getConfidence()));
	}

	/** How many documents of the target context are compared for the title. */
	static final int TITLE_NEIGHBOURS = 30;

	/**
	 * Your own naming first when the document clearly continues a series in its context, else the
	 * letter's subject line, else a weaker match from the context, else (for scanner file names only)
	 * type, context and year. Without a suggestion the form starts from the file name.
	 */
	private Optional<TitleProposer.Proposal> proposeTitle(String fullText, String filename, Candidate context,
			Optional<SeriesFinder.Series> series, ClassificationCandidates candidates, Prediction p) {
		Optional<TitleProposer.Proposal> similar = Optional.empty();
		if (context != null) {
			try {
				List<MSearchResult> neighbours;
				if (series.isPresent() && series.get().contextUuid().equals(context.uuid())) {
					// the series' own documents, not whichever 30 of the context the index returns first
					neighbours = series.get().members();
				} else {
					SearchCriteria criteria = new SearchCriteria();
					criteria.setField(ESearchDimension.CONTEXT);
					criteria.setOperator(EOperator.EQ);
					criteria.setValue(context.uuid());
					neighbours = searchService.search(criteria, 0, TITLE_NEIGHBOURS).getContent();
				}
				similar = TitleProposer.fromSimilarDocument(neighbours, fullText, filename, p.getDocumentDate());
			} catch (Exception e) {
				log.warn("Title from similar documents failed: {}", e.getMessage());
			}
		}
		if (similar.isPresent() && similar.get().confidence() >= 0.70)
			return similar;

		Optional<TitleProposer.Proposal> subject = TitleProposer.fromSubjectLine(fullText);
		if (subject.isPresent())
			return subject;
		if (similar.isPresent())
			return similar;

		if (filename != null && TitleProposer.looksGenerated(filename)) {
			String kindName = candidates.kinds().stream()
					.filter(k -> k.uuid().equals(p.getKind()))
					.map(Candidate::name)
					.findFirst().orElse(null);
			return TitleProposer.composed(kindName, context != null ? context.name() : null, p.getDocumentDate());
		}
		return Optional.empty();
	}

	private Optional<SeriesFinder.Series> findSeries(String fullText, String filename,
			ClassificationCandidates candidates) {
		if (contextHistoryService == null || candidates.contexts().isEmpty())
			return Optional.empty();
		try {
			Set<String> contexts = candidates.contexts().stream().map(Candidate::uuid).collect(Collectors.toSet());
			return SeriesFinder.find(contextHistoryService.getFiledTitles(), fullText, filename, contexts);
		} catch (Exception e) {
			log.warn("Series lookup failed: {}", e.getMessage());
			return Optional.empty();
		}
	}

	private static void appendSummary(Prediction p, String text) {
		p.setSummary(p.getSummary() == null || p.getSummary().isBlank() ? text : p.getSummary() + "; " + text);
	}

	/** A context whose filed file names resemble the incoming one, and the words they share. */
	record FilenameMatch(Candidate context, double overlap, Set<String> shared) {

		/** 0.78 at the minimum overlap, 0.90 for a name made the same way. */
		double confidence() {
			return 0.60 + 0.30 * overlap;
		}
	}

	/** How much of the shorter name the shared words must cover. */
	static final double FILENAME_MIN_OVERLAP = 0.6;

	/** Words of file names that say nothing about where a document belongs. */
	private static final Set<String> FILENAME_NOISE = Set.of("der", "die", "das", "den", "dem", "des", "und", "oder",
			"für", "fuer", "von", "vom", "mit", "zum", "zur", "bei", "bis", "auf", "aus", "nach", "ihr", "ihre", "the",
			"and", "for", "scan", "scanned", "img", "image", "dok", "doc", "document", "dokument", "datei", "file",
			"seite", "page", "kopie", "copy", "neu", "new");

	private static final java.util.regex.Pattern FILENAME_WORD = java.util.regex.Pattern.compile("\\p{L}{3,}");

	/**
	 * The context whose filed file names the incoming one resembles: a scanner or a person naming files
	 * the same way ("BAMF_BEZUEGE_2026_05.pdf", "vbl_2013.pdf") says where the next one goes. Each
	 * filed name is compared on its own with the incoming one, by the words they share, without
	 * digits, the extension and filler words. A match needs two shared words, or the same words on both
	 * sides, covering at least {@link #FILENAME_MIN_OVERLAP} of the shorter name. A shared extension
	 * and a "für" used to be enough: an OCR first line as file name then decided the context of almost
	 * every PDF. Two contexts matching equally well decide nothing.
	 */
	FilenameMatch scoreContextByFilenameHistory(String incomingFilename, List<Candidate> contexts) {
		if (contexts == null || contexts.isEmpty() || incomingFilename == null || incomingFilename.isBlank())
			return null;
		Set<String> incoming = filenameWords(incomingFilename);
		if (incoming.isEmpty())
			return null;

		FilenameMatch best = null;
		boolean tie = false;
		for (Candidate ctx : contexts) {
			try {
				// Cached (5 min TTL) - otherwise this is one Lucene search per
				// context for every single ingested document
				for (String filed : contextHistoryService.getRecentFilenames(ctx.uuid())) {
					Set<String> words = filenameWords(filed);
					Set<String> shared = new java.util.TreeSet<>(incoming);
					shared.retainAll(words);
					if (shared.isEmpty() || (shared.size() < 2 && !words.equals(incoming)))
						continue;
					double overlap = (double) shared.size() / Math.min(incoming.size(), words.size());
					if (overlap < FILENAME_MIN_OVERLAP)
						continue;
					int order = best == null ? 1
							: Comparator.comparingDouble(FilenameMatch::overlap)
									.thenComparingInt(m -> m.shared().size())
									.compare(new FilenameMatch(ctx, overlap, shared), best);
					if (order > 0) {
						tie = false;
						best = new FilenameMatch(ctx, overlap, shared);
					} else if (order == 0 && !best.context().uuid().equals(ctx.uuid())) {
						tie = true;
					}
				}
			} catch (Exception e) {
				log.warn("scoreContextByFilenameHistory failed for context '{}': {}", ctx.name(), e.getMessage());
			}
		}
		if (best == null || tie)
			return null;
		log.debug("Heuristic filename-history: '{}' overlap={} shared={}", best.context().name(),
				String.format("%.2f", best.overlap()), best.shared());
		return best;
	}

	/** The words of a file name: letters only, without its extension and filler words. */
	static Set<String> filenameWords(String filename) {
		String base = TitleProposer.withoutExtension(filename).toLowerCase();
		Set<String> words = new java.util.HashSet<>();
		java.util.regex.Matcher m = FILENAME_WORD.matcher(base);
		while (m.find())
			if (!FILENAME_NOISE.contains(m.group()))
				words.add(m.group());
		return words;
	}

	/**
	 * Scores kind candidates by keyword frequency in the normaliszed text.
	 * Returns the best-scoring candidate, or null if no match above threshold.
	 */
	private Candidate scoreKindFromText(String normalizedText, List<Candidate> kinds) {
		if (kinds == null || kinds.isEmpty())
			return null;

		Candidate best = null;
		int bestScore = 0;

		for (Candidate kind : kinds) {
			if (kind.name() == null || kind.name().length() < 3)
				continue;
			int score = countOccurrences(normalizedText, kind.name().toLowerCase());
			// Also check description keywords
			if (kind.description() != null && !kind.description().isBlank()) {
				for (String kw : kind.description().split("[,;\\s]+")) {
					if (kw.length() >= 4) {
						score += countOccurrences(normalizedText, kw.toLowerCase());
					}
				}
			}
			if (score > bestScore) {
				bestScore = score;
				best = kind;
			}
		}
		return bestScore >= 2 ? best : null; // Require at least 2 hits to avoid noise
	}

	private int countOccurrences(String text, String keyword) {
		int count = 0;
		int idx = 0;
		while ((idx = text.indexOf(keyword, idx)) != -1) {
			count++;
			idx += keyword.length();
		}
		return count;
	}

	private String normalizeText(String rawText) {
		// Use OpenNLP SimpleTokenizer to handle punctuation and spacing
		try {
			SimpleTokenizer tokenizer = SimpleTokenizer.INSTANCE;
			String[] tokens = tokenizer.tokenize(rawText);
			return String.join(" ", tokens);
		} catch (Exception e) {
			// Fallback if OpenNLP fails for any reason
			return rawText.replaceAll("\\s+", " ");
		}
	}

	/**
	 * Fetches the N most recent documents stored in the given context and
	 * determines the most common KIND via majority vote.
	 *
	 * Confidence scales with the vote ratio: 4/5 same kind → 0.88, 5/5 → 0.92.
	 * Minimum required: at least 2 votes.
	 *
	 * @return true if a kind was inferred with sufficient confidence
	 */
	private boolean proposeBestKindFromContext(String contextUuid, List<Candidate> kinds, Prediction p) {
		if (kinds == null || kinds.isEmpty())
			return false;
		// Build a reverse name→candidate lookup (case-insensitive)
		Map<String, Candidate> byName = kinds.stream().collect(
				Collectors.toMap(c -> c.name().toLowerCase(), c -> c, (a, b) -> a));

		try {
			SearchCriteria criteria = new SearchCriteria();
			criteria.setField(ESearchDimension.CONTEXT);
			criteria.setOperator(EOperator.EQ);
			criteria.setValue(contextUuid);

			// Fetch last 10 documents from this context
			Page<MSearchResult> results = searchService.search(criteria, 0, 10);
			if (!results.hasContent())
				return false;

			// Build frequency map: kind UUID → vote count
			Map<String, Integer> votes = new LinkedHashMap<>();
			Map<String, Candidate> uuidToCandidate = new HashMap<>();
			int total = 0;

			for (MSearchResult item : results.getContent()) {
				List<String> tags = item.getTags();
				if (tags == null)
					continue;
				for (String tag : tags) {
					Candidate c = byName.get(tag.toLowerCase());
					if (c != null) {
						votes.merge(c.uuid(), 1, Integer::sum);
						uuidToCandidate.put(c.uuid(), c);
						total++;
						break; // One kind per document is enough
					}
				}
			}

			if (votes.isEmpty() || total < 2)
				return false;

			// Majority winner
			Map.Entry<String, Integer> winner = votes.entrySet().stream()
					.max(Comparator.comparingInt(Map.Entry::getValue))
					.orElse(null);
			if (winner == null)
				return false;

			int winnerVotes = winner.getValue();
			Candidate winnerCandidate = uuidToCandidate.get(winner.getKey());
			if (winnerCandidate == null)
				return false;

			p.setKind(winnerCandidate.uuid());
			double voteratio = (double) winnerVotes / results.getContent().size();
			// Scale confidence: 0% match → 0.65, 100% match → 0.92
			double confidence = 0.65 + (voteratio * 0.27);

			String summary = "Type '" + winnerCandidate.name() + "' by history (" + winnerVotes + "/"
					+ results.getContent().size() + " docs in context)";
			p.setSummary(p.getSummary() != null ? p.getSummary() + "; " + summary : summary);

			log.debug("Heuristic majority-vote: kind='{}' votes={}/{} conf={}",
					winnerCandidate.name(), winnerVotes, results.getContent().size(),
					String.format("%.2f", confidence));
			return true;

		} catch (Exception e) {
			log.warn("proposeBestKindFromContext failed: {}", e.getMessage());
		}
		return false;
	}

	/**
	 * Fulltext nearest-neighbour lookup: extracts key terms from the document text,
	 * searches the whole corpus for similar documents, and majority-votes their
	 * KIND tags.
	 *
	 * Optionally scoped to a specific context (AND filter) to reduce false
	 * positives.
	 *
	 * @return true if a kind was inferred from neighbours
	 */
	private boolean proposeSimilarDocKind(String normalizedText, List<Candidate> kinds, Prediction p,
			String limitToContextUuid) {
		if (kinds == null || kinds.isEmpty() || normalizedText.isBlank())
			return false;

		Map<String, Candidate> byName = kinds.stream().collect(
				Collectors.toMap(c -> c.name().toLowerCase(), c -> c, (a, b) -> a));

		try {
			// Extract 3-5 meaningful terms (≥5 chars) from the beginning of the text for
			// the query
			String[] tokens = normalizedText.split("\\s+");
			String queryTerms = java.util.Arrays.stream(tokens)
					.filter(t -> t.length() >= 5 && t.matches("[a-zA-ZäöüÄÖÜß]+"))
					.limit(5)
					.collect(Collectors.joining(" "));

			if (queryTerms.isBlank())
				return false;

			SearchCriteria searchCriteria;
			if (limitToContextUuid != null) {
				// AND(context=X, fulltext contains terms)
				SearchCriteria contextFilter = new SearchCriteria();
				contextFilter.setField(ESearchDimension.CONTEXT);
				contextFilter.setOperator(EOperator.EQ);
				contextFilter.setValue(limitToContextUuid);

				SearchCriteria textFilter = SearchCriteria.forText(queryTerms);

				SearchCriteria group = new SearchCriteria();
				group.setType(net.schwehla.matrosdms.search.SearchCriteria.Type.GROUP);
				group.setLogic(net.schwehla.matrosdms.search.SearchCriteria.Logic.AND);
				group.setChildren(java.util.List.of(contextFilter, textFilter));
				searchCriteria = group;
			} else {
				searchCriteria = SearchCriteria.forText(queryTerms);
			}

			Page<MSearchResult> results = searchService.search(searchCriteria, 0, 5);
			if (!results.hasContent())
				return false;

			// Majority vote on tags across similar documents
			Map<String, Integer> votes = new LinkedHashMap<>();
			Map<String, Candidate> uuidToCandidate = new HashMap<>();

			for (MSearchResult item : results.getContent()) {
				List<String> tags = item.getTags();
				if (tags == null)
					continue;
				for (String tag : tags) {
					Candidate c = byName.get(tag.toLowerCase());
					if (c != null) {
						votes.merge(c.uuid(), 1, Integer::sum);
						uuidToCandidate.put(c.uuid(), c);
						break;
					}
				}
			}

			if (votes.isEmpty())
				return false;

			Map.Entry<String, Integer> winner = votes.entrySet().stream()
					.max(Comparator.comparingInt(Map.Entry::getValue))
					.orElse(null);
			if (winner == null || winner.getValue() < 2)
				return false; // Need at least 2 agreeing neighbours

			Candidate winnerCandidate = uuidToCandidate.get(winner.getKey());
			if (winnerCandidate == null)
				return false;

			p.setKind(winnerCandidate.uuid());
			String summary = "Type '" + winnerCandidate.name() + "' from " + winner.getValue() + " similar documents";
			p.setSummary(p.getSummary() != null ? p.getSummary() + "; " + summary : summary);

			log.debug("Heuristic similarity: kind='{}' from {}/{} neighbours",
					winnerCandidate.name(), winner.getValue(), results.getContent().size());
			return true;

		} catch (Exception e) {
			log.warn("proposeSimilarDocKind failed: {}", e.getMessage());
		}
		return false;
	}
}