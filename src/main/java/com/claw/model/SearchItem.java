package com.claw.model;

import java.util.List;

/**
 * A single hit in the search results list.
 */
public class SearchItem {

    public final String      path;
    public final String      name;
    public final String      ext;
    public final long        size;
    public final long        mtime;
    public final String      dir;
    /** Highlighted snippet from content (may be empty) */
    public final String      snippet;
    /** Lucene relevance score */
    public final float       score;
    /** Smart tags extracted from file name and parent directory names */
    public final List<String> tags;
    /** Number of times this file has appeared in search results */
    public final long        hitCount;
    /**
     * True if this file was indexed as filename-only (no content extracted).
     * This is the case for binary / media / executable files in full-index mode.
     */
    public final boolean     nameOnly;
    /** Semantic category labels assigned by SemanticTagger (may be empty). */
    public final List<String> semanticTags;

    public SearchItem(String path, String name, String ext, long size, long mtime,
                      String dir, String snippet, float score,
                      List<String> tags, long hitCount) {
        this(path, name, ext, size, mtime, dir, snippet, score, tags, hitCount, false, List.of());
    }

    public SearchItem(String path, String name, String ext, long size, long mtime,
                      String dir, String snippet, float score,
                      List<String> tags, long hitCount, boolean nameOnly, List<String> semanticTags) {
        this.path         = path;
        this.name         = name;
        this.ext          = ext;
        this.size         = size;
        this.mtime        = mtime;
        this.dir          = dir;
        this.snippet      = snippet;
        this.score        = score;
        this.tags         = tags;
        this.hitCount     = hitCount;
        this.nameOnly     = nameOnly;
        this.semanticTags = semanticTags == null ? List.of() : semanticTags;
    }
}
