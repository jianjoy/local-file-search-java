package com.claw.searcher;

import com.claw.filter.FileTypeFilter;
import com.claw.indexer.ClawIndexer;
import com.claw.model.SearchItem;
import com.claw.model.SearchResult;
import com.claw.stats.ClawStats;
import com.claw.util.PinyinUtil;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.classic.MultiFieldQueryParser;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.search.*;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.MMapDirectory;
import org.apache.lucene.store.NIOFSDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/**
 * Thread-safe Lucene searcher.
 *
 * <p>Wraps a {@link SearcherManager} for near-realtime (NRT) reader refreshes.
 * Supports:
 * <ul>
 *   <li>Full-text search across name, path, content</li>
 *   <li>Extension / directory / tag filtering</li>
 *   <li>doc-only mode</li>
 *   <li>Sort by relevance, mtime, size, name</li>
 *   <li>Pagination</li>
 *   <li>Directory tree facet ({@link #directoryTree})</li>
 *   <li>Hit-count tracking via {@link ClawStats}</li>
 * </ul>
 */
public class ClawSearcher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClawSearcher.class);
    private static final int TOTAL_CAP = 2000;

    private final FSDirectory     indexDir;
    private final SearcherManager searcherMgr;
    private final Analyzer        analyzer;
    private final ClawStats       stats;

    public ClawSearcher(Path indexDirPath, ClawStats stats) throws IOException {
        this.indexDir = openFSDirectory(indexDirPath);
        this.analyzer = new StandardAnalyzer();
        this.stats    = stats;
        // Ensure index exists (create empty if needed)
        if (!DirectoryReader.indexExists(this.indexDir)) {
            log.info("Index not found, creating empty index at {}", indexDirPath);
            try (IndexWriter w = new IndexWriter(this.indexDir,
                    new IndexWriterConfig(this.analyzer))) {
                w.commit();
            }
        }
        this.searcherMgr = new SearcherManager(this.indexDir, new SearcherFactory());
    }

    /**
     * Open a Lucene FSDirectory, preferring MMapDirectory on 64-bit JVMs and
     * falling back to NIOFSDirectory on 32-bit platforms or when MMap is unavailable.
     */
    private static FSDirectory openFSDirectory(Path dir) throws IOException {
        String arch = System.getProperty("os.arch", "");
        boolean is64bit = arch.contains("64") || arch.equalsIgnoreCase("amd64")
                || arch.equalsIgnoreCase("x86_64") || arch.equalsIgnoreCase("aarch64");
        if (is64bit) {
            try {
                return MMapDirectory.open(dir);
            } catch (UnsupportedOperationException e) {
                log.warn("MMapDirectory not supported ({}), falling back to NIOFSDirectory: {}", arch, e.getMessage());
            }
        } else {
            log.info("32-bit JVM detected (arch={}), using NIOFSDirectory instead of MMapDirectory", arch);
        }
        return NIOFSDirectory.open(dir);
    }

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /** Refresh the underlying reader (call after indexing finishes). */
    public void refresh() throws IOException {
        searcherMgr.maybeRefreshBlocking();
    }

    /**
     * Execute a search query.
     *
     * @param query       raw user query (may be empty → browse all)
     * @param page        0-based page number
     * @param size        results per page
     * @param ext         filter by extension (null = all)
     * @param dir         filter by directory prefix (null = all)
     * @param tag         filter by smart tag (null = all)
     * @param semanticTag filter by semantic label (null = all); supports comma-separated OR
     * @param docOnly     restrict to document extensions
     * @param sort        "score" | "mtime" | "size" | "name" | "ext"
     * @param sortDir     "asc" | "desc" (default desc; ignored for relevance sort)
     * @param searchMode  "filename" = search name only; "content" = content only;
     *                    "all" or null = search name + path + content (default)
     */
    public SearchResult search(String query, int page, int size,
                               String ext, String dir, String tag, String semanticTag,
                               boolean docOnly, String sort, String sortDir, String searchMode)
            throws IOException, ParseException {
        long t0 = System.currentTimeMillis();

        query = query == null ? "" : query.trim();

        if (size <= 0)  size = 20;
        if (size > 200) size = 200;
        if (page < 0)   page = 0;

        IndexSearcher searcher = searcherMgr.acquire();
        try {
            Query luceneQuery = buildQuery(query, ext, dir, tag, semanticTag, docOnly, searchMode);
            Sort  luceneSort  = buildSort(sort, query.isEmpty(), sortDir);

            int maxDocs = Math.max((page + 1) * size, TOTAL_CAP + 1);
            TopDocs topDocs = searcher.search(luceneQuery, maxDocs, luceneSort, !query.isEmpty());

            long totalHits    = topDocs.totalHits.value;
            boolean isEst     = topDocs.totalHits.relation == TotalHits.Relation.GREATER_THAN_OR_EQUAL_TO
                                || totalHits > TOTAL_CAP;
            long reportedTotal = isEst ? -1L : totalHits;

            int from = page * size;
            int to   = Math.min(from + size, topDocs.scoreDocs.length);
            List<SearchItem> items = new ArrayList<>(Math.max(0, to - from));
            List<String> hitPaths  = new ArrayList<>(Math.max(0, to - from));

            for (int i = from; i < to; i++) {
                ScoreDoc sd  = topDocs.scoreDocs[i];
                Document doc = searcher.doc(sd.doc);

                String path = doc.get("path");
                hitPaths.add(path);

                // Parse stored tags
                String tagsRaw = doc.get("tags");
                List<String> tags = (tagsRaw == null || tagsRaw.isBlank())
                        ? List.of()
                        : Arrays.asList(tagsRaw.split(","));

                // Parse semantic labels
                String semRaw = doc.get("semantic_tags");
                List<String> semTags = (semRaw == null || semRaw.isBlank())
                        ? List.of()
                        : Arrays.asList(semRaw.split(","));

                // name_only flag
                boolean nameOnly = "1".equals(doc.get("name_only"));

                long hitCount = stats.getHitCount(path);

                items.add(new SearchItem(
                        path,
                        doc.get("name"),
                        doc.get("ext"),
                        longVal(doc, "size"),
                        longVal(doc, "mtime"),
                        doc.get("dir"),
                        "",
                        sd.score,
                        tags,
                        hitCount,
                        nameOnly,
                        semTags
                ));
            }

            // Record hits asynchronously (fire-and-forget, won't block search)
            if (!hitPaths.isEmpty()) {
                Thread.ofVirtual().start(() -> stats.recordHits(hitPaths));
            }

            // Apply hits-based sort (application-layer, since hitCount lives in SQLite not Lucene)
            if ("hits".equalsIgnoreCase(sort)) {
                boolean hitsDesc = !"asc".equalsIgnoreCase(sortDir);
                items.sort((a, b) -> hitsDesc
                        ? Long.compare(b.hitCount, a.hitCount)
                        : Long.compare(a.hitCount, b.hitCount));
            }

            long elapsed = System.currentTimeMillis() - t0;
            return new SearchResult(query, page, size, reportedTotal, items, elapsed, docOnly);

        } finally {
            searcherMgr.release(searcher);
        }
    }

    /** Backward-compatible overload: semanticTag present, no sortDir (defaults to "desc"). */
    public SearchResult search(String query, int page, int size,
                               String ext, String dir, String tag, String semanticTag,
                               boolean docOnly, String sort, String searchMode)
            throws IOException, ParseException {
        return search(query, page, size, ext, dir, tag, semanticTag, docOnly, sort, "desc", searchMode);
    }

    /** Backward-compatible overload (searchMode defaults to "all", no semanticTag). */
    public SearchResult search(String query, int page, int size,
                               String ext, String dir, String tag,
                               boolean docOnly, String sort, String searchMode)
            throws IOException, ParseException {
        return search(query, page, size, ext, dir, tag, null, docOnly, sort, "desc", searchMode);
    }

    /** Backward-compatible overload (searchMode defaults to "all"). */
    public SearchResult search(String query, int page, int size,
                               String ext, String dir, String tag,
                               boolean docOnly, String sort)
            throws IOException, ParseException {
        return search(query, page, size, ext, dir, tag, null, docOnly, sort, "desc", "all");
    }

    /** Browse a directory (delegates to search with empty query). */
    public SearchResult browse(String dirPath, int page, int size, boolean docOnly)
            throws IOException, ParseException {
        if (size <= 0) size = 50;
        if (size > 200) size = 200;
        if (page < 0) page = 0;
        dirPath = dirPath == null ? "" : dirPath;
        return search("", page, size, null, dirPath, null, null, docOnly, "name", "all");
    }

    /**
     * Build a directory tree from the index.
     *
     * <p>Returns a list of {@code {dir, count}} entries representing every unique
     * directory that has at least one indexed file.  Entries are sorted
     * alphabetically, giving the caller a flat list that the frontend can
     * reassemble into a tree.
     *
     * @param prefix optional prefix filter (null/empty = all)
     */
    public List<Map<String, Object>> directoryTree(String prefix) throws IOException {
        IndexSearcher searcher = searcherMgr.acquire();
        try {
            IndexReader reader = searcher.getIndexReader();
            // Collect all unique dir_idx terms and their document frequencies
            Map<String, Integer> dirCounts = new TreeMap<>();
            Terms terms = MultiTerms.getTerms(reader, "dir_idx");
            if (terms != null) {
                TermsEnum te = terms.iterator();
                while (te.next() != null) {
                    String dirVal = te.term().utf8ToString();
                    if (prefix == null || prefix.isBlank() || dirVal.startsWith(prefix)) {
                        dirCounts.put(dirVal, te.docFreq());
                    }
                }
            }
            List<Map<String, Object>> result = new ArrayList<>(dirCounts.size());
            dirCounts.forEach((d, cnt) -> {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("dir", d);
                entry.put("count", cnt);
                result.add(entry);
            });
            return result;
        } finally {
            searcherMgr.release(searcher);
        }
    }

    /**
     * Returns total number of documents in the index.
     */
    public int totalDocs() throws IOException {
        IndexSearcher searcher = searcherMgr.acquire();
        try {
            return searcher.getIndexReader().numDocs();
        } finally {
            searcherMgr.release(searcher);
        }
    }

    @Override
    public void close() throws IOException {
        searcherMgr.close();
        indexDir.close();
        analyzer.close();
    }

    // -----------------------------------------------------------------------
    // Private helpers
    // -----------------------------------------------------------------------

    private Query buildQuery(String queryStr, String ext, String dir,
                             String tag, String semanticTag,
                             boolean docOnly, String searchMode) throws ParseException {
        BooleanQuery.Builder builder = new BooleanQuery.Builder();

        // Full-text clause
        String mode = searchMode == null ? "all" : searchMode.toLowerCase();
        if (!queryStr.isEmpty()) {
            String escaped = MultiFieldQueryParser.escape(queryStr);

            // Detect if the query might be pinyin input (pure ASCII, no operators)
            // If so, also search the name_pinyin field with the same token.
            boolean isPinyinCandidate = PinyinUtil.isAsciiOnly(queryStr)
                    && !queryStr.contains("\"")
                    && !queryStr.contains(":");

            Query textQuery;
            if ("filename".equals(mode)) {
                // Search only the file name — exclude path_idx to avoid false positives
                // from parent directory names that happen to contain the search token.
                Query mainQ = buildMultiField(
                        new String[]{"name_idx"},
                        Map.of("name_idx", 3.0f),
                        escaped, analyzer);
                if (isPinyinCandidate) {
                    Query pinyinQ = buildMultiField(
                            new String[]{"name_pinyin"},
                            Map.of("name_pinyin", 2.5f),
                            escaped, analyzer);
                    BooleanQuery.Builder orB = new BooleanQuery.Builder();
                    orB.add(mainQ,   BooleanClause.Occur.SHOULD);
                    orB.add(pinyinQ, BooleanClause.Occur.SHOULD);
                    orB.setMinimumNumberShouldMatch(1);
                    textQuery = orB.build();
                } else {
                    textQuery = mainQ;
                }
            } else if ("content".equals(mode)) {
                // Search only file content
                textQuery = buildMultiField(
                        new String[]{"content"},
                        Map.of("content", 1.0f),
                        escaped, analyzer);
            } else {
                // Default "all": search name + path + content
                Query mainQ = buildMultiField(
                        new String[]{"name_idx", "path_idx", "content"},
                        Map.of("name_idx", 3.0f, "path_idx", 1.5f, "content", 1.0f),
                        escaped, analyzer);
                if (isPinyinCandidate) {
                    Query pinyinQ = buildMultiField(
                            new String[]{"name_pinyin"},
                            Map.of("name_pinyin", 2.5f),
                            escaped, analyzer);
                    BooleanQuery.Builder orB = new BooleanQuery.Builder();
                    orB.add(mainQ,   BooleanClause.Occur.SHOULD);
                    orB.add(pinyinQ, BooleanClause.Occur.SHOULD);
                    orB.setMinimumNumberShouldMatch(1);
                    textQuery = orB.build();
                } else {
                    textQuery = mainQ;
                }
            }
            builder.add(textQuery, BooleanClause.Occur.MUST);
        } else {
            builder.add(new MatchAllDocsQuery(), BooleanClause.Occur.MUST);
            // In "content" mode with empty query, exclude name-only (binary) files —
            // they have no content field and are irrelevant to a content browse.
            if ("content".equals(mode)) {
                builder.add(new TermQuery(new Term("name_only", "1")),
                        BooleanClause.Occur.MUST_NOT);
            }
        }

        // Extension filter — supports comma-separated multi-value (OR semantics)
        if (ext != null && !ext.isBlank()) {
            String[] exts = ext.split(",");
            if (exts.length == 1) {
                builder.add(new TermQuery(new Term("ext_idx", exts[0].toLowerCase().trim())),
                        BooleanClause.Occur.FILTER);
            } else {
                BooleanQuery.Builder extOr = new BooleanQuery.Builder();
                for (String e : exts) {
                    String et = e.toLowerCase().trim();
                    if (!et.isEmpty()) {
                        extOr.add(new TermQuery(new Term("ext_idx", et)), BooleanClause.Occur.SHOULD);
                    }
                }
                extOr.setMinimumNumberShouldMatch(1);
                builder.add(extOr.build(), BooleanClause.Occur.FILTER);
            }
        }

        // Directory prefix filter
        // Matches both files directly in this dir (exact) AND files in any subdirectory (prefix).
        if (dir != null && !dir.isBlank()) {
            String normalDir = dir.replace('\\', '/').replaceAll("/+$", ""); // strip trailing slashes
            BooleanQuery.Builder dirClause = new BooleanQuery.Builder();
            // Files whose parent dir IS exactly this directory
            dirClause.add(new TermQuery(new Term("dir_idx", normalDir)),
                    BooleanClause.Occur.SHOULD);
            // Files inside any subdirectory (dir starts with "normalDir/")
            dirClause.add(new PrefixQuery(new Term("dir_idx", normalDir + "/")),
                    BooleanClause.Occur.SHOULD);
            dirClause.setMinimumNumberShouldMatch(1);
            builder.add(dirClause.build(), BooleanClause.Occur.FILTER);
        }

        // Tag exact-match filter
        if (tag != null && !tag.isBlank()) {
            builder.add(new TermQuery(new Term("tag", tag.toLowerCase().trim())),
                    BooleanClause.Occur.FILTER);
        }

        // Semantic label filter — supports comma-separated multi-value (OR semantics)
        if (semanticTag != null && !semanticTag.isBlank()) {
            String[] stags = semanticTag.split(",");
            if (stags.length == 1) {
                builder.add(new TermQuery(new Term("semantic_tag", stags[0].trim())),
                        BooleanClause.Occur.FILTER);
            } else {
                BooleanQuery.Builder stagOr = new BooleanQuery.Builder();
                for (String st : stags) {
                    String strim = st.trim();
                    if (!strim.isEmpty()) {
                        stagOr.add(new TermQuery(new Term("semantic_tag", strim)),
                                BooleanClause.Occur.SHOULD);
                    }
                }
                stagOr.setMinimumNumberShouldMatch(1);
                builder.add(stagOr.build(), BooleanClause.Occur.FILTER);
            }
        }

        // Doc-only filter
        if (docOnly) {
            BooleanQuery.Builder extFilter = new BooleanQuery.Builder();
            for (String docExt : FileTypeFilter.DOC_EXTENSIONS) {
                extFilter.add(new TermQuery(new Term("ext_idx", docExt)),
                        BooleanClause.Occur.SHOULD);
            }
            extFilter.setMinimumNumberShouldMatch(1);
            builder.add(extFilter.build(), BooleanClause.Occur.FILTER);
        }

        return builder.build();
    }

    private Sort buildSort(String sortKey, boolean emptyQuery, String sortDir) {
        if (sortKey == null) sortKey = "";
        // desc = reverse (true for numerics means largest-first; for STRING reverse means Z→A).
        boolean desc = !"asc".equalsIgnoreCase(sortDir);
        return switch (sortKey.toLowerCase()) {
            case "mtime" -> new Sort(new SortField("mtime_sort", SortField.Type.LONG,  desc));
            case "size"  -> new Sort(new SortField("size_sort",  SortField.Type.LONG,  desc));
            case "name"  -> new Sort(new SortField("name_sort",  SortField.Type.STRING, desc));
            case "ext"   -> new Sort(new SortField("ext_sort",    SortField.Type.STRING, desc));
            // "hits" sort is applied at application layer after hitCount is fetched from SQLite
            case "hits"  -> emptyQuery
                    ? new Sort(new SortField("mtime_sort", SortField.Type.LONG, true))
                    : Sort.RELEVANCE;
            default      -> emptyQuery
                    ? new Sort(new SortField("mtime_sort", SortField.Type.LONG, true))
                    : Sort.RELEVANCE;
        };
    }

    /** Backward-compatible 2-arg variant (always descending). */
    private Sort buildSort(String sortKey, boolean emptyQuery) {
        return buildSort(sortKey, emptyQuery, "desc");
    }

    private static long longVal(Document doc, String field) {
        IndexableField f = doc.getField(field);
        return f == null ? 0L : f.numericValue().longValue();
    }

    /**
     * Build a MultiFieldQueryParser query with AND operator and per-field boosts.
     */
    private static Query buildMultiField(String[] fields, Map<String, Float> boosts,
                                         String escaped, Analyzer analyzer)
            throws ParseException {
        MultiFieldQueryParser mfp = new MultiFieldQueryParser(fields, analyzer, boosts);
        mfp.setDefaultOperator(org.apache.lucene.queryparser.classic.QueryParser.Operator.AND);
        mfp.setAllowLeadingWildcard(false);
        return mfp.parse(escaped);
    }
}
