package com.claw.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite-backed persistence layer for Claw state.
 *
 * <h2>Tables</h2>
 * <pre>
 * kv(key TEXT PK, value TEXT, updated_at INTEGER)
 *   — generic key-value store for scalars (lastIndexMs, port, etc.)
 *
 * index_runs(id INTEGER PK AUTOINCREMENT,
 *            trigger TEXT,          -- 'manual' | 'scheduler'
 *            roots   TEXT,          -- JSON array of root paths
 *            incremental INTEGER,   -- 0/1
 *            phase   TEXT,          -- DONE | CANCELLED | ERROR
 *            walked  INTEGER, indexed INTEGER, skipped INTEGER,
 *            failed  INTEGER, deleted INTEGER,
 *            skip_too_large INTEGER, skip_type INTEGER, skip_hidden INTEGER,
 *            skip_unchanged INTEGER, skip_access_error INTEGER,
 *            fail_parse INTEGER, fail_index INTEGER,
 *            started_at INTEGER, finished_at INTEGER)
 *
 * index_errors(id INTEGER PK AUTOINCREMENT,
 *              run_id    INTEGER,     -- references index_runs.id (0 if unknown)
 *              error_type TEXT,       -- 'parse' | 'index' | 'access'
 *              file_path  TEXT,       -- absolute path (forward slashes)
 *              file_name  TEXT,       -- filename component only
 *              file_ext   TEXT,       -- extension without dot
 *              file_size  INTEGER,    -- bytes (-1 if unknown)
 *              message    TEXT,       -- error summary / first line of exception message
 *              occurred_at INTEGER)   -- epoch-ms
 *   — per-file indexing error log (kept up to MAX_INDEX_ERRORS rows)
 *
 * file_hits(path TEXT PK, hit_count INTEGER, last_hit INTEGER)
 *   — per-file search hit counter
 *
 * root_indexed(root TEXT PK, last_indexed INTEGER)
 *   — per-root last successful index timestamp
 * </pre>
 *
 * <p>All writes are serialised through a single {@link ReentrantLock} to keep
 * SQLite's single-writer model happy without enabling WAL mode.  Reads are
 * also synchronised to avoid "database is locked" errors from the same JVM.
 */
public class ClawDB implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClawDB.class);
    private static final int SCHEMA_VERSION = 1;
    /** Maximum rows kept in index_errors; oldest rows are pruned when exceeded. */
    private static final int MAX_INDEX_ERRORS = 10_000;

    private final Connection conn;
    private final ReentrantLock lock = new ReentrantLock();

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    /**
     * Open (or create) the Claw state database at {@code <indexDir>/claw-state.db}.
     */
    public static ClawDB open(Path indexDir) throws SQLException {
        String url = "jdbc:sqlite:" + indexDir.resolve("claw-state.db").toString().replace("\\", "/");
        Connection c = DriverManager.getConnection(url);
        return new ClawDB(c);
    }

    private ClawDB(Connection conn) throws SQLException {
        this.conn = conn;
        // Performance pragmas — safe for our single-writer use-case
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA busy_timeout=5000");
        }
        initSchema();
    }

    private void initSchema() throws SQLException {
        lock.lock();
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS schema_version (
                    version INTEGER NOT NULL
                )""");
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS kv (
                    key        TEXT PRIMARY KEY,
                    value      TEXT,
                    updated_at INTEGER NOT NULL DEFAULT (unixepoch('now') * 1000)
                )""");
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS index_runs (
                    id               INTEGER PRIMARY KEY AUTOINCREMENT,
                    trigger          TEXT    NOT NULL DEFAULT 'manual',
                    roots            TEXT    NOT NULL DEFAULT '[]',
                    incremental      INTEGER NOT NULL DEFAULT 1,
                    phase            TEXT    NOT NULL DEFAULT 'DONE',
                    walked           INTEGER NOT NULL DEFAULT 0,
                    indexed          INTEGER NOT NULL DEFAULT 0,
                    skipped          INTEGER NOT NULL DEFAULT 0,
                    failed           INTEGER NOT NULL DEFAULT 0,
                    deleted          INTEGER NOT NULL DEFAULT 0,
                    skip_too_large   INTEGER NOT NULL DEFAULT 0,
                    skip_type        INTEGER NOT NULL DEFAULT 0,
                    skip_hidden      INTEGER NOT NULL DEFAULT 0,
                    skip_unchanged   INTEGER NOT NULL DEFAULT 0,
                    skip_access_err  INTEGER NOT NULL DEFAULT 0,
                    fail_parse       INTEGER NOT NULL DEFAULT 0,
                    fail_index       INTEGER NOT NULL DEFAULT 0,
                    started_at       INTEGER NOT NULL DEFAULT 0,
                    finished_at      INTEGER NOT NULL DEFAULT 0
                )""");
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS file_hits (
                    path       TEXT PRIMARY KEY,
                    hit_count  INTEGER NOT NULL DEFAULT 0,
                    last_hit   INTEGER NOT NULL DEFAULT 0
                )""");
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS root_indexed (
                    root         TEXT PRIMARY KEY,
                    last_indexed INTEGER NOT NULL DEFAULT 0
                )""");
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS index_errors (
                    id           INTEGER PRIMARY KEY AUTOINCREMENT,
                    run_id       INTEGER NOT NULL DEFAULT 0,
                    error_type   TEXT    NOT NULL DEFAULT 'parse',
                    file_path    TEXT    NOT NULL DEFAULT '',
                    file_name    TEXT    NOT NULL DEFAULT '',
                    file_ext     TEXT    NOT NULL DEFAULT '',
                    file_size    INTEGER NOT NULL DEFAULT -1,
                    message      TEXT    NOT NULL DEFAULT '',
                    stack_trace  TEXT    NOT NULL DEFAULT '',
                    occurred_at  INTEGER NOT NULL DEFAULT 0
                )""");
            // Migrate existing DB: add stack_trace column if absent (idempotent)
            try { st.executeUpdate("ALTER TABLE index_errors ADD COLUMN stack_trace TEXT NOT NULL DEFAULT ''"); }
            catch (SQLException ignored) { /* column already exists */ }
            st.executeUpdate(
                "CREATE INDEX IF NOT EXISTS idx_index_errors_occurred ON index_errors(occurred_at DESC)");
            // ── index_skips table ────────────────────────────────────────────────
            st.executeUpdate("""
                CREATE TABLE IF NOT EXISTS index_skips (
                    id           INTEGER PRIMARY KEY AUTOINCREMENT,
                    run_id       INTEGER NOT NULL DEFAULT 0,
                    skip_type    TEXT    NOT NULL DEFAULT 'tooLarge',
                    file_path    TEXT    NOT NULL DEFAULT '',
                    file_name    TEXT    NOT NULL DEFAULT '',
                    file_ext     TEXT    NOT NULL DEFAULT '',
                    file_size    INTEGER NOT NULL DEFAULT -1,
                    skip_reason  TEXT    NOT NULL DEFAULT '',
                    occurred_at  INTEGER NOT NULL DEFAULT 0
                )""");
            st.executeUpdate(
                "CREATE INDEX IF NOT EXISTS idx_index_skips_occurred ON index_skips(occurred_at DESC)");
            st.executeUpdate(
                "CREATE INDEX IF NOT EXISTS idx_index_skips_type ON index_skips(skip_type)");
            // Ensure schema_version row exists
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM schema_version")) {
                if (rs.next() && rs.getInt(1) == 0) {
                    st.executeUpdate("INSERT INTO schema_version VALUES (" + SCHEMA_VERSION + ")");
                }
            }
        } finally {
            lock.unlock();
        }
        log.info("ClawDB schema initialised (version {})", SCHEMA_VERSION);
    }

    @Override
    public void close() {
        try {
            if (!conn.isClosed()) conn.close();
            log.info("ClawDB closed");
        } catch (SQLException e) {
            log.warn("ClawDB close error: {}", e.getMessage());
        }
    }

    // -----------------------------------------------------------------------
    // KV helpers
    // -----------------------------------------------------------------------

    /** Store a string value. */
    public void kvPut(String key, String value) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO kv(key,value,updated_at) VALUES(?,?,?) " +
                "ON CONFLICT(key) DO UPDATE SET value=excluded.value, updated_at=excluded.updated_at")) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("kvPut({}) error: {}", key, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /** Retrieve a string value (null if absent). */
    public String kvGet(String key) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM kv WHERE key=?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            log.warn("kvGet({}) error: {}", key, e.getMessage());
            return null;
        } finally {
            lock.unlock();
        }
    }

    /** Store a long value. */
    public void kvPutLong(String key, long value) {
        kvPut(key, String.valueOf(value));
    }

    /** Retrieve a long value (defaultValue if absent or not parseable). */
    public long kvGetLong(String key, long defaultValue) {
        String v = kvGet(key);
        if (v == null) return defaultValue;
        try { return Long.parseLong(v); } catch (NumberFormatException e) { return defaultValue; }
    }

    // -----------------------------------------------------------------------
    // Index runs
    // -----------------------------------------------------------------------

    /**
     * Insert a new index-run record and return its generated id.
     * Called at the start of a run to obtain the run ID.
     */
    public long insertIndexRun(String trigger, String rootsJson, boolean incremental, long startedAt) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO index_runs(trigger,roots,incremental,phase,started_at) VALUES(?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, trigger);
            ps.setString(2, rootsJson);
            ps.setInt(3, incremental ? 1 : 0);
            ps.setString(4, "RUNNING");
            ps.setLong(5, startedAt);
            ps.executeUpdate();
            try (ResultSet gen = ps.getGeneratedKeys()) {
                return gen.next() ? gen.getLong(1) : -1L;
            }
        } catch (SQLException e) {
            log.warn("insertIndexRun error: {}", e.getMessage());
            return -1L;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Update an existing index-run record on completion/cancellation/error.
     */
    public void updateIndexRun(long runId, String phase,
                               long walked, long indexed, long skipped, long failed, long deleted,
                               long skipTooLarge, long skipType, long skipHidden,
                               long skipUnchanged, long skipAccessErr,
                               long failParse, long failIndex,
                               long finishedAt) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE index_runs SET
                  phase=?, walked=?, indexed=?, skipped=?, failed=?, deleted=?,
                  skip_too_large=?, skip_type=?, skip_hidden=?, skip_unchanged=?, skip_access_err=?,
                  fail_parse=?, fail_index=?, finished_at=?
                WHERE id=?""")) {
            ps.setString(1, phase);
            ps.setLong(2, walked);
            ps.setLong(3, indexed);
            ps.setLong(4, skipped);
            ps.setLong(5, failed);
            ps.setLong(6, deleted);
            ps.setLong(7, skipTooLarge);
            ps.setLong(8, skipType);
            ps.setLong(9, skipHidden);
            ps.setLong(10, skipUnchanged);
            ps.setLong(11, skipAccessErr);
            ps.setLong(12, failParse);
            ps.setLong(13, failIndex);
            ps.setLong(14, finishedAt);
            ps.setLong(15, runId);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("updateIndexRun({}) error: {}", runId, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Return the most recent completed index run as a Map ready for JSON serialisation,
     * or null if no run has ever been recorded.
     * Includes DELETE phase so callers can detect a delete operation and clear stale stats.
     */
    public Map<String, Object> getLastIndexRun() {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id,trigger,roots,incremental,phase,
                       walked,indexed,skipped,failed,deleted,
                       skip_too_large,skip_type,skip_hidden,skip_unchanged,skip_access_err,
                       fail_parse,fail_index,started_at,finished_at
                FROM index_runs
                WHERE phase IN ('DONE','CANCELLED','ERROR','DELETE')
                ORDER BY id DESC LIMIT 1""")) {
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return indexRunRowToMap(rs);
            }
        } catch (SQLException e) {
            log.warn("getLastIndexRun error: {}", e.getMessage());
            return null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Insert a completed delete-index record into {@code index_runs}.
     * This ensures {@link #getLastIndexRun()} returns a DELETE-phase row after a delete,
     * so callers (frontend) can detect and clear stale statistics.
     *
     * @param rootsJson  JSON array string of the deleted root path(s)
     * @param deleted    number of Lucene documents removed
     * @param startedAt  epoch-ms when the delete started
     * @param finishedAt epoch-ms when the delete finished
     */
    public void insertDeleteRun(String rootsJson, long deleted, long startedAt, long finishedAt) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO index_runs(trigger,roots,incremental,phase,
                    walked,indexed,skipped,failed,deleted,
                    skip_too_large,skip_type,skip_hidden,skip_unchanged,skip_access_err,
                    fail_parse,fail_index,started_at,finished_at)
                VALUES('manual',?,0,'DELETE',0,0,0,0,?,0,0,0,0,0,0,0,?,?)""")) {
            ps.setString(1, rootsJson);
            ps.setLong(2, deleted);
            ps.setLong(3, startedAt);
            ps.setLong(4, finishedAt);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("insertDeleteRun error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Return the N most recent index runs (including running ones) for the history view.
     */
    public List<Map<String, Object>> getRecentIndexRuns(int limit) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id,trigger,roots,incremental,phase,
                       walked,indexed,skipped,failed,deleted,
                       skip_too_large,skip_type,skip_hidden,skip_unchanged,skip_access_err,
                       fail_parse,fail_index,started_at,finished_at
                FROM index_runs ORDER BY id DESC LIMIT ?""")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> list = new ArrayList<>();
                while (rs.next()) list.add(indexRunRowToMap(rs));
                return list;
            }
        } catch (SQLException e) {
            log.warn("getRecentIndexRuns error: {}", e.getMessage());
            return List.of();
        } finally {
            lock.unlock();
        }
    }

    private static Map<String, Object> indexRunRowToMap(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id",          rs.getLong("id"));
        m.put("trigger",     rs.getString("trigger"));
        m.put("roots",       rs.getString("roots"));          // JSON string
        m.put("incremental", rs.getInt("incremental") != 0);
        m.put("phase",       rs.getString("phase"));
        m.put("walked",      rs.getLong("walked"));
        m.put("indexed",     rs.getLong("indexed"));
        m.put("skipped",     rs.getLong("skipped"));
        m.put("failed",      rs.getLong("failed"));
        m.put("deleted",     rs.getLong("deleted"));
        // sub-categories as nested map for frontend compatibility
        Map<String, Object> skipDetail = new LinkedHashMap<>();
        skipDetail.put("tooLarge",    rs.getLong("skip_too_large"));
        skipDetail.put("type",        rs.getLong("skip_type"));
        skipDetail.put("hidden",      rs.getLong("skip_hidden"));
        skipDetail.put("unchanged",   rs.getLong("skip_unchanged"));
        skipDetail.put("accessError", rs.getLong("skip_access_err"));
        m.put("skipDetail", skipDetail);
        Map<String, Object> failDetail = new LinkedHashMap<>();
        failDetail.put("parse", rs.getLong("fail_parse"));
        failDetail.put("index", rs.getLong("fail_index"));
        m.put("failDetail", failDetail);
        m.put("startedAt",   rs.getLong("started_at"));
        m.put("finishedAt",  rs.getLong("finished_at"));
        // Alias "time" for backward-compat with frontend expecting lastIndexStats.time
        m.put("time",        rs.getLong("finished_at"));
        return m;
    }

    /**
     * Delete a single index run record (and its associated error/skip records) by id.
     *
     * @param runId  the {@code id} column value of the {@code index_runs} row to delete
     * @return true if a row was deleted
     */
    public boolean deleteIndexRun(long runId) {
        lock.lock();
        try {
            conn.setAutoCommit(false);
            // Cascade-delete associated errors and skips first
            try (PreparedStatement ps1 = conn.prepareStatement(
                    "DELETE FROM index_errors WHERE run_id = ?")) {
                ps1.setLong(1, runId);
                ps1.executeUpdate();
            }
            try (PreparedStatement ps2 = conn.prepareStatement(
                    "DELETE FROM index_skips WHERE run_id = ?")) {
                ps2.setLong(1, runId);
                ps2.executeUpdate();
            }
            int affected;
            try (PreparedStatement ps3 = conn.prepareStatement(
                    "DELETE FROM index_runs WHERE id = ?")) {
                ps3.setLong(1, runId);
                affected = ps3.executeUpdate();
            }
            conn.commit();
            conn.setAutoCommit(true);
            return affected > 0;
        } catch (SQLException e) {
            try { conn.rollback(); conn.setAutoCommit(true); } catch (SQLException ignored) {}
            log.warn("deleteIndexRun error: {}", e.getMessage());
            return false;
        } finally {
            lock.unlock();
        }
    }

    // -----------------------------------------------------------------------
    // File hit counts
    // -----------------------------------------------------------------------

    /**
     * Increment hit counts for all given paths (batch upsert).
     */
    public void recordHits(List<String> paths) {
        if (paths == null || paths.isEmpty()) return;
        long now = System.currentTimeMillis();
        lock.lock();
        try {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO file_hits(path,hit_count,last_hit) VALUES(?,1,?) " +
                    "ON CONFLICT(path) DO UPDATE SET hit_count=hit_count+1, last_hit=excluded.last_hit")) {
                for (String path : paths) {
                    ps.setString(1, path);
                    ps.setLong(2, now);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        } catch (SQLException e) {
            try { conn.rollback(); } catch (SQLException ignored) {}
            log.warn("recordHits error: {}", e.getMessage());
        } finally {
            try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
            lock.unlock();
        }
    }

    /** Get hit count for a single path. */
    public long getHitCount(String path) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT hit_count FROM file_hits WHERE path=?")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            log.warn("getHitCount error: {}", e.getMessage());
            return 0L;
        } finally {
            lock.unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Per-root last-indexed timestamps
    // -----------------------------------------------------------------------

    /** Record that a root was successfully indexed at the given epoch-ms. */
    public void setLastIndexed(String root, long timestampMs) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO root_indexed(root,last_indexed) VALUES(?,?) " +
                "ON CONFLICT(root) DO UPDATE SET last_indexed=excluded.last_indexed")) {
            ps.setString(1, root);
            ps.setLong(2, timestampMs);
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("setLastIndexed error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /** Return all root → last_indexed pairs. */
    public Map<String, Long> getLastIndexed() {
        lock.lock();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT root, last_indexed FROM root_indexed")) {
            Map<String, Long> m = new LinkedHashMap<>();
            while (rs.next()) m.put(rs.getString(1), rs.getLong(2));
            return m;
        } catch (SQLException e) {
            log.warn("getLastIndexed error: {}", e.getMessage());
            return Map.of();
        } finally {
            lock.unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Config persistence
    // -----------------------------------------------------------------------

    private static final String CONFIG_KV_KEY = "config";

    /**
     * Persist the application configuration as a JSON string in the {@code kv} table.
     * The entire config object is serialised to a single row with key {@code "config"}.
     *
     * @param configJson  the config serialised to a JSON string (done by the caller via Jackson)
     */
    public void saveConfig(String configJson) {
        kvPut(CONFIG_KV_KEY, configJson);
        log.info("Config saved to SQLite kv[{}]", CONFIG_KV_KEY);
    }

    /**
     * Load the previously saved configuration JSON string, or {@code null} if none exists.
     */
    public String loadConfig() {
        return kvGet(CONFIG_KV_KEY);
    }

    // -----------------------------------------------------------------------
    // Migration helpers: import legacy JSON stats once on first startup
    // -----------------------------------------------------------------------

    /**
     * Returns true if migration from legacy claw-stats.json has already been done,
     * i.e. the "migrated_from_json" kv key exists.
     */
    public boolean isMigrationDone() {
        return "1".equals(kvGet("migrated_from_json"));
    }

    public void markMigrationDone() {
        kvPut("migrated_from_json", "1");
    }

    // -----------------------------------------------------------------------
    // Index error log
    // -----------------------------------------------------------------------

    /**
     * Record a single per-file indexing error.
     *
     * @param runId      the index_runs.id for the current run (0 if unavailable)
     * @param errorType  "parse" | "index" | "access"
     * @param filePath   absolute path (forward slashes)
     * @param fileName   filename component only
     * @param fileExt    extension without dot (lower-case)
     * @param fileSize   file size in bytes (-1 if unknown)
     * @param message    short error summary (first line of exception message, truncated to 500 chars)
     * @param stackTrace full stack trace string (truncated to 3000 chars; empty string if not available)
     */
    public void insertIndexError(long runId, String errorType,
                                 String filePath, String fileName, String fileExt,
                                 long fileSize, String message, String stackTrace) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO index_errors(run_id,error_type,file_path,file_name,file_ext,file_size,message,stack_trace,occurred_at)" +
                " VALUES(?,?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, runId);
            ps.setString(2, errorType != null ? errorType : "parse");
            ps.setString(3, filePath  != null ? filePath  : "");
            ps.setString(4, fileName  != null ? fileName  : "");
            ps.setString(5, fileExt   != null ? fileExt   : "");
            ps.setLong(6, fileSize);
            // Truncate message to 500 chars to avoid oversized rows
            String msg = message != null ? message : "";
            if (msg.length() > 500) msg = msg.substring(0, 500) + "…";
            ps.setString(7, msg);
            // Truncate stack trace to 3000 chars
            String st2 = stackTrace != null ? stackTrace : "";
            if (st2.length() > 3000) st2 = st2.substring(0, 3000) + "\n…(truncated)";
            ps.setString(8, st2);
            ps.setLong(9, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("insertIndexError error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
        // Prune oldest rows if table exceeds MAX_INDEX_ERRORS
        pruneIndexErrors();
    }

    private void pruneIndexErrors() {
        lock.lock();
        try (Statement st = conn.createStatement()) {
            // Delete rows beyond the retention limit (keeping the newest MAX_INDEX_ERRORS)
            st.executeUpdate(
                "DELETE FROM index_errors WHERE id NOT IN " +
                "(SELECT id FROM index_errors ORDER BY occurred_at DESC LIMIT " + MAX_INDEX_ERRORS + ")");
        } catch (SQLException e) {
            log.warn("pruneIndexErrors error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Query index errors, optionally filtered by a day range (UTC epoch-ms window) and/or runId / errorType.
     *
     * @param fromMs    start of range (0 = no lower bound)
     * @param toMs      end of range (0 = no upper bound)
     * @param runId     filter by run id (&lt;= 0 = all runs)
     * @param errorType filter by error_type ("parse"/"index"/"access"/null = all)
     * @param limit     max rows to return (0 = use default 500)
     * @param offset    pagination offset
     * @return list of error rows as maps ready for JSON serialisation
     */
    public List<Map<String, Object>> queryIndexErrors(long fromMs, long toMs,
                                                      long runId, String errorType,
                                                      int limit, int offset) {
        if (limit <= 0) limit = 500;
        lock.lock();
        try {
            StringBuilder sql = new StringBuilder(
                "SELECT id,run_id,error_type,file_path,file_name,file_ext,file_size,message,stack_trace,occurred_at" +
                " FROM index_errors WHERE 1=1");
            List<Object> params = new ArrayList<>();
            if (fromMs    > 0)                      { sql.append(" AND occurred_at >= ?"); params.add(fromMs); }
            if (toMs      > 0)                      { sql.append(" AND occurred_at <= ?"); params.add(toMs);   }
            if (runId     > 0)                      { sql.append(" AND run_id = ?");        params.add(runId);  }
            if (errorType != null && !errorType.isBlank()) {
                sql.append(" AND error_type = ?"); params.add(errorType.trim());
            }
            sql.append(" ORDER BY occurred_at DESC LIMIT ? OFFSET ?");
            params.add(limit);
            params.add(offset);
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    Object v = params.get(i);
                    if (v instanceof Long l) ps.setLong(i + 1, l);
                    else if (v instanceof Integer iv) ps.setInt(i + 1, iv);
                    else ps.setObject(i + 1, v);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> list = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id",          rs.getLong("id"));
                        m.put("runId",       rs.getLong("run_id"));
                        m.put("errorType",   rs.getString("error_type"));
                        m.put("filePath",    rs.getString("file_path"));
                        m.put("fileName",    rs.getString("file_name"));
                        m.put("fileExt",     rs.getString("file_ext"));
                        m.put("fileSize",    rs.getLong("file_size"));
                        m.put("message",     rs.getString("message"));
                        m.put("stackTrace",  rs.getString("stack_trace"));
                        m.put("occurredAt",  rs.getLong("occurred_at"));
                        list.add(m);
                    }
                    return list;
                }
            }
        } catch (SQLException e) {
            log.warn("queryIndexErrors error: {}", e.getMessage());
            return List.of();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the total count of index errors (optionally filtered by time range, runId and errorType).
     */
    public long countIndexErrors(long fromMs, long toMs, long runId, String errorType) {
        lock.lock();
        try {
            StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM index_errors WHERE 1=1");
            List<Object> params = new ArrayList<>();
            if (fromMs    > 0)                           { sql.append(" AND occurred_at >= ?"); params.add(fromMs); }
            if (toMs      > 0)                           { sql.append(" AND occurred_at <= ?"); params.add(toMs);   }
            if (runId     > 0)                           { sql.append(" AND run_id = ?");        params.add(runId);  }
            if (errorType != null && !errorType.isBlank()) { sql.append(" AND error_type = ?"); params.add(errorType.trim()); }
            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    Object v = params.get(i);
                    if (v instanceof Long l) ps.setLong(i + 1, l);
                    else ps.setObject(i + 1, v);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        } catch (SQLException e) {
            log.warn("countIndexErrors error: {}", e.getMessage());
            return 0L;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Clear all index error records (used by the UI "Clear" action).
     */
    public void clearIndexErrors() {
        lock.lock();
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM index_errors");
        } catch (SQLException e) {
            log.warn("clearIndexErrors error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Index skip log (index_skips table)
    // -----------------------------------------------------------------------

    /** Maximum rows kept in index_skips; oldest rows are pruned when exceeded. */
    private static final int MAX_INDEX_SKIPS = 5_000;

    /**
     * Record a single per-file skip event.
     *
     * @param runId      the index_runs.id for the current run (0 if unavailable)
     * @param skipType   "tooLarge" | "type"
     * @param filePath   absolute path (forward slashes)
     * @param fileName   filename component only
     * @param fileExt    extension without dot (lower-case)
     * @param fileSize   file size in bytes (-1 if unknown)
     * @param skipReason human-readable reason (e.g. "文件过大 (52.3 MB > 50 MB限制)" or "扩展名不支持: .log")
     */
    public void insertIndexSkip(long runId, String skipType,
                                String filePath, String fileName, String fileExt,
                                long fileSize, String skipReason) {
        lock.lock();
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO index_skips(run_id,skip_type,file_path,file_name,file_ext,file_size,skip_reason,occurred_at)" +
                " VALUES(?,?,?,?,?,?,?,?)")) {
            ps.setLong(1, runId);
            ps.setString(2, skipType  != null ? skipType  : "tooLarge");
            ps.setString(3, filePath  != null ? filePath  : "");
            ps.setString(4, fileName  != null ? fileName  : "");
            ps.setString(5, fileExt   != null ? fileExt   : "");
            ps.setLong(6, fileSize);
            ps.setString(7, skipReason != null
                ? (skipReason.length() > 500 ? skipReason.substring(0, 500) : skipReason)
                : "");
            ps.setLong(8, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            log.warn("insertIndexSkip error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
        pruneIndexSkips();
    }

    private void pruneIndexSkips() {
        lock.lock();
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(
                "DELETE FROM index_skips WHERE id NOT IN " +
                "(SELECT id FROM index_skips ORDER BY occurred_at DESC LIMIT " + MAX_INDEX_SKIPS + ")");
        } catch (SQLException e) {
            log.warn("pruneIndexSkips error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Query index skip records.
     *
     * @param skipType  filter by skip type ("tooLarge"/"type"/"hidden"/"unchanged"/"access"/null = all)
     * @param runId     filter by run id (&lt;= 0 = all runs)
     * @param limit     max rows (default 500, max 500)
     * @param offset    pagination offset
     * @return map with keys "skips" (List) and "total" (Long)
     */
    public Map<String, Object> getIndexSkips(String skipType, long runId, int limit, int offset) {
        if (limit <= 0 || limit > 500) limit = 500;
        lock.lock();
        try {
            StringBuilder sql = new StringBuilder(
                "SELECT id,run_id,skip_type,file_path,file_name,file_ext,file_size,skip_reason,occurred_at" +
                " FROM index_skips WHERE 1=1");
            List<Object> params = new ArrayList<>();
            if (skipType != null && !skipType.isBlank()) { sql.append(" AND skip_type=?");  params.add(skipType); }
            if (runId > 0)                               { sql.append(" AND run_id=?");      params.add(runId);    }
            sql.append(" ORDER BY occurred_at DESC LIMIT ? OFFSET ?");
            params.add(limit);
            params.add(offset);

            try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                for (int i = 0; i < params.size(); i++) {
                    Object v = params.get(i);
                    if (v instanceof String s)   ps.setString(i + 1, s);
                    else if (v instanceof Long l) ps.setLong(i + 1, l);
                    else if (v instanceof Integer iv) ps.setInt(i + 1, iv);
                    else ps.setObject(i + 1, v);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    List<Map<String, Object>> list = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id",          rs.getLong("id"));
                        m.put("runId",       rs.getLong("run_id"));
                        m.put("skipType",    rs.getString("skip_type"));
                        m.put("filePath",    rs.getString("file_path"));
                        m.put("fileName",    rs.getString("file_name"));
                        m.put("fileExt",     rs.getString("file_ext"));
                        m.put("fileSize",    rs.getLong("file_size"));
                        m.put("skipReason",  rs.getString("skip_reason"));
                        m.put("occurredAt",  rs.getLong("occurred_at"));
                        list.add(m);
                    }
                    // Count total matching rows
                    StringBuilder cntSql = new StringBuilder("SELECT COUNT(*) FROM index_skips WHERE 1=1");
                    List<Object> cntParams = new ArrayList<>();
                    if (skipType != null && !skipType.isBlank()) { cntSql.append(" AND skip_type=?"); cntParams.add(skipType); }
                    if (runId > 0)                               { cntSql.append(" AND run_id=?");    cntParams.add(runId);    }
                    long total = 0;
                    try (PreparedStatement cps = conn.prepareStatement(cntSql.toString())) {
                        for (int i = 0; i < cntParams.size(); i++) {
                            Object v = cntParams.get(i);
                            if (v instanceof String s)   cps.setString(i + 1, s);
                            else if (v instanceof Long l) cps.setLong(i + 1, l);
                            else cps.setObject(i + 1, v);
                        }
                        try (ResultSet crs = cps.executeQuery()) {
                            if (crs.next()) total = crs.getLong(1);
                        }
                    }
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("skips", list);
                    result.put("total", total);
                    return result;
                }
            }
        } catch (SQLException e) {
            log.warn("getIndexSkips error: {}", e.getMessage());
            return Map.of("skips", List.of(), "total", 0L);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Clear all index skip records.
     */
    public void clearIndexSkips() {
        lock.lock();
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM index_skips");
        } catch (SQLException e) {
            log.warn("clearIndexSkips error: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }
}

