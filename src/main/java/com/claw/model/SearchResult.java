package com.claw.model;

import java.util.List;

/**
 * Search result page returned by the server as JSON.
 */
public class SearchResult {

    public final String query;
    public final int page;
    public final int pageSize;
    /** -1 means "more than the capped estimate (2000+)" */
    public final long total;
    public final List<SearchItem> items;
    public final long elapsedMs;
    public final boolean docOnly;

    public SearchResult(String query, int page, int pageSize, long total,
                        List<SearchItem> items, long elapsedMs, boolean docOnly) {
        this.query     = query;
        this.page      = page;
        this.pageSize  = pageSize;
        this.total     = total;
        this.items     = items;
        this.elapsedMs = elapsedMs;
        this.docOnly   = docOnly;
    }
}
