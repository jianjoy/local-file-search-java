package com.claw.stats;

import com.claw.db.ClawDB;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Statistics façade backed by {@link ClawDB}.
 *
 * <p>All durability goes through SQLite.  An in-memory cache of hit-counts
 * avoids a DB round-trip on every search result, and is flushed to SQLite
 * asynchronously (max 30 s).
 *
 * <p>On first startup after the migration from JSON, the old
 * {@code claw-stats.json} is read and its data is imported into SQLite.
 */
public class ClawStats {

    private static final Logger log = LoggerFactory.getLogger(ClawStats.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long FLUSH_INTERVAL_MS = 30_000;

    private final ClawDB db;

    /** In-memory hit-count cache; flushed periodically to SQLite. */
    private final ConcurrentHashMap<String, AtomicLong> hitCache = new ConcurrentHashMap<>();
    private volatile long lastFlushMs = 0;
    private volatile boolean dirty = false;

    // -----------------------------------------------------------------------
    // Construction
    // -----------------------------------------------------------------------

    public ClawStats(Path indexDir, ClawDB db) {
        this.db = db;
        maybeMigrateFromJson(indexDir);
    }

    // -----------------------------------------------------------------------
    // Hit counts
    // -----------------------------------------------------------------------

    /**
     * Record that all {@code paths} appeared in a search result.
     * Updates the in-memory cache immediately; flushes to SQLite when needed.
     */
    public void recordHits(List<String> paths) {
        for (String p : paths) {
            hitCache.computeIfAbsent(p, k -> new AtomicLong(0)).incrementAndGet();
        }
        dirty = true;
        maybeFlushHits();
    }

    /** Returns the hit count for a single path (0 if never seen). */
    public long getHitCount(String path) {
        AtomicLong cached = hitCache.get(path);
        if (cached != null) return cached.get();
        return db.getHitCount(path);
    }

    // -----------------------------------------------------------------------
    // Last-indexed timestamps
    // -----------------------------------------------------------------------

    /** Record that {@code rootPath} was re-indexed at {@code timestampMs}. */
    public void setLastIndexed(String rootPath, long timestampMs) {
        db.setLastIndexed(rootPath, timestampMs);
    }

    /** Returns root path → last-indexed timestamp map (epoch ms). */
    public Map<String, Long> getLastIndexed() {
        return db.getLastIndexed();
    }

    // -----------------------------------------------------------------------
    // Last index-run statistics (delegation to ClawDB)
    // -----------------------------------------------------------------------

    /**
     * Persist the completed run snapshot.
     *
     * @param snapshot map with keys: walked/indexed/skipped/failed/deleted/
     *                 skipDetail/failDetail/time/phase/trigger/incremental/roots
     */
    public void setLastIndexStats(Map<String, Object> snapshot) {
        // The canonical record is the index_runs row written by ClawHttpServer.
        // This method exists for backward-compat; it stores the snapshot in kv
        // so that legacy code reading getLastIndexStats() still works.
        try {
            db.kvPut("last_index_stats", JSON.writeValueAsString(snapshot));
        } catch (Exception e) {
            log.warn("setLastIndexStats kv write error: {}", e.getMessage());
        }
    }

    /**
     * Returns the most recent completed index-run statistics, or null if none.
     * Prefers the structured {@code index_runs} table; falls back to kv.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getLastIndexStats() {
        Map<String, Object> fromTable = db.getLastIndexRun();
        if (fromTable != null) return fromTable;

        // Fallback: kv entry written by setLastIndexStats or migrated from JSON
        String raw = db.kvGet("last_index_stats");
        if (raw == null) return null;
        try {
            return JSON.readValue(raw, Map.class);
        } catch (Exception e) {
            log.warn("Corrupt last_index_stats in kv: {}", e.getMessage());
            return null;
        }
    }

    // -----------------------------------------------------------------------
    // Flush
    // -----------------------------------------------------------------------

    private void maybeFlushHits() {
        long now = System.currentTimeMillis();
        if (dirty && now - lastFlushMs > FLUSH_INTERVAL_MS) {
            flushHits();
        }
    }

    /**
     * Flush in-memory hit-count cache to SQLite immediately.
     * Thread-safe: can be called from any thread at shutdown.
     */
    public synchronized void flush() {
        flushHits();
    }

    private synchronized void flushHits() {
        if (hitCache.isEmpty()) return;
        List<String> paths = new ArrayList<>();
        Map<String, Long> deltas = new LinkedHashMap<>();
        for (Map.Entry<String, AtomicLong> e : hitCache.entrySet()) {
            long count = e.getValue().getAndSet(0);
            if (count > 0) {
                paths.add(e.getKey());
                deltas.put(e.getKey(), count);
            }
        }
        if (!paths.isEmpty()) {
            // Batch upsert into SQLite
            db.recordHits(paths);
        }
        lastFlushMs = System.currentTimeMillis();
        dirty = false;
    }

    // -----------------------------------------------------------------------
    // Migration from legacy claw-stats.json
    // -----------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private void maybeMigrateFromJson(Path indexDir) {
        if (db.isMigrationDone()) {
            log.debug("ClawStats: SQLite migration already done, skipping JSON import");
            return;
        }
        Path statsFile = indexDir.resolve("claw-stats.json");
        if (!Files.exists(statsFile)) {
            db.markMigrationDone();
            return;
        }
        try {
            Map<String, Object> data = JSON.readValue(statsFile.toFile(), Map.class);

            // Migrate hit counts
            Object hits = data.get("hitCounts");
            if (hits instanceof Map<?, ?> hm) {
                List<String> paths = new ArrayList<>();
                hm.forEach((k, v) -> {
                    if (k instanceof String ks && v instanceof Number n) {
                        long cnt = n.longValue();
                        for (long i = 0; i < cnt; i++) paths.add(ks);
                    }
                });
                if (!paths.isEmpty()) db.recordHits(paths);
            }

            // Migrate per-root timestamps
            Object li = data.get("lastIndexed");
            if (li instanceof Map<?, ?> lm) {
                lm.forEach((k, v) -> {
                    if (k instanceof String ks && v instanceof Number n) {
                        db.setLastIndexed(ks, n.longValue());
                    }
                });
            }

            // Migrate last-run stats snapshot to kv for the fallback path
            Object lis = data.get("lastIndexStats");
            if (lis instanceof Map<?, ?> sm) {
                Map<String, Object> snap = new LinkedHashMap<>();
                sm.forEach((k, v) -> { if (k instanceof String ks) snap.put(ks, v); });
                try {
                    db.kvPut("last_index_stats", JSON.writeValueAsString(snap));
                } catch (Exception ignored) {}
            }

            db.markMigrationDone();
            log.info("Migrated legacy claw-stats.json into SQLite");
        } catch (IOException e) {
            log.warn("Failed to migrate claw-stats.json: {}", e.getMessage());
            db.markMigrationDone(); // Don't retry on corrupt file
        }
    }
}
