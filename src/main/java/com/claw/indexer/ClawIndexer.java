package com.claw.indexer;

import com.claw.db.ClawDB;
import com.claw.filter.FileTypeFilter;
import com.claw.tagger.SemanticTagger;
import com.claw.util.PinyinUtil;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.MMapDirectory;
import org.apache.lucene.store.NIOFSDirectory;
import org.apache.lucene.util.Bits;
import org.apache.tika.Tika;
import org.apache.tika.exception.TikaException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Multi-threaded file indexer backed by Apache Lucene.
 *
 * <h2>True incremental indexing</h2>
 * <p>On each run we build an in-memory snapshot {@code path → (mtime, size)} from
 * the existing Lucene index.  During the walk phase we compare every discovered
 * file against that snapshot:
 * <ul>
 *   <li>If {@code mtime} and {@code size} are identical → skip (unchanged)</li>
 *   <li>Otherwise → enqueue for full re-parse and re-index (updateDocument)</li>
 * </ul>
 * After the walk we delete index entries for files that no longer exist on disk.
 *
 * <h2>Smart tags</h2>
 * <p>File names are tokenised by splitting on common delimiters
 * ({@code _}, {@code -}, {@code .}, camelCase boundaries, digit/letter transitions).
 * The resulting tokens are stored as a multi-value {@code tags} field, enabling
 * exact-match tag filtering.
 */
public class ClawIndexer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ClawIndexer.class);
    private static final Logger largeFileLog = LoggerFactory.getLogger("claw.indexer.large-file");
    private static final Logger parseErrorLog = LoggerFactory.getLogger("claw.indexer.parse-error");
    private static final Logger indexErrorLog = LoggerFactory.getLogger("claw.indexer.index-error");
    /** Size limit for plain-text/code content extraction only. Office/PDF not affected. */
    private static final long DEFAULT_MAX_INDEX_FILE_SIZE_BYTES = 20L * 1024 * 1024;


    // Sentinel object placed on the queue to signal "no more files".
    private static final Path POISON = Paths.get("__CLAW_POISON_SENTINEL__");

    // Tag tokenisation: split on _, -, space, dot, slash, and camelCase boundaries
    private static final Pattern TAG_SPLIT = Pattern.compile(
            "[_\\-\\s./\\\\]+|(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|(?<=[a-zA-Z])(?=[0-9])|(?<=[0-9])(?=[a-zA-Z])"
    );

    // -----------------------------------------------------------------------
    // Configuration
    // -----------------------------------------------------------------------
    public static class Config {
        /** Number of worker threads for content extraction (defaults to CPU cores) */
        public int workers = Runtime.getRuntime().availableProcessors();
        /** Max Tika extraction time per file in seconds */
        public int tikaTimeoutSec = 30;
        /** Max content chars extracted per file (0 = unlimited) */
        public int maxContentChars = 1_000_000;
        /** Index only doc-type files */
        public boolean docOnly = false;
        /** Additional extensions to skip (lower-case, no dot) */
        public Set<String> extraSkipExt = Collections.emptySet();
        /** Max RAM buffer for Lucene IndexWriter (MB) */
        public double ramBufferMb = 128.0;
        /**
         * True = smart incremental (skip unchanged files by mtime+size).
         * False = full rebuild (CREATE mode).
         */
        public boolean incremental = true;
        /** Hidden directories/files to skip */
        public boolean skipHidden = true;
        /** Max file size allowed for content indexing; files above this size skip content extraction (name-only) */
        public long maxIndexFileSizeBytes = DEFAULT_MAX_INDEX_FILE_SIZE_BYTES;
        /**
         * Paths that are forced to have full content extracted, regardless of size or type rules.
         * Each entry should be a canonical absolute path (forward slashes, lower-cased on Windows).
         */
        public Set<String> forceContentPaths = Collections.emptySet();
        /**
         * Paths that are forced to skip content extraction unconditionally (name-only index).
         * Checked after forceContentPaths — forceSkip wins if both contain the same path.
         */
        public Set<String> forceSkipPaths = Collections.emptySet();

        public static Config defaults() { return new Config(); }

    }

    private final Path indexDir;
    private volatile List<Path> rootDirs;
    private final Config cfg;

    /**
     * Optional DB reference for writing per-file error records.
     * Set via {@link #setErrorDb(ClawDB, long)} at the start of each run.
     */
    private volatile ClawDB errorDb   = null;
    private volatile long   currentRunId = 0L;

    /**
     * Per-worker Tika InputStreams currently in progress.
     * Each worker registers its stream here before calling Tika so that cancel()
     * can close it to unblock a hung POI/PDFBox read, and removes it on completion.
     * We use a ConcurrentHashMap keyed by Thread so N workers are all tracked.
     */
    private final java.util.concurrent.ConcurrentHashMap<Thread, java.io.InputStream>
            activeTikaStreams = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The worker thread pool for the currently running index() call.
     * Stored so cancel() can call shutdownNow() on it directly.
     */
    private volatile ExecutorService activePool = null;

    /**
     * The outer thread currently executing index(...), i.e. the walker / coordinator thread.
     * cancel() interrupts this thread as well so a long-running Files.walkFileTree/queue.put wait
     * can observe cancellation sooner instead of only relying on worker shutdown.
     */
    private volatile Thread activeIndexThread = null;

    /** Shared IndexWriter — opened in constructor (and re-opened after rollback). */
    private volatile IndexWriter writer;
    /** Serialises concurrent index / deleteRoot calls. */
    private final java.util.concurrent.locks.ReentrantLock indexLock =
            new java.util.concurrent.locks.ReentrantLock();

    /** Set to true to request cancellation of the current index run. */
    private volatile boolean cancelRequested = false;

    public ClawIndexer(Path indexDir, Path rootDir, Config cfg) throws IOException {
        this(indexDir, List.of(rootDir), cfg);
    }

    public ClawIndexer(Path indexDir, List<Path> rootDirs, Config cfg) throws IOException {
        this.indexDir = indexDir;
        this.rootDirs = List.copyOf(rootDirs);
        this.cfg      = cfg;
        // (maxContentChars applied per-worker when creating each local Tika instance)

        // Clear stale write.lock left by a previous crashed JVM before opening the writer
        Path lockFile = indexDir.resolve("write.lock");
        if (Files.exists(lockFile)) {
            try {
                Files.delete(lockFile);
                log.info("Cleared stale write.lock from previous session");
            } catch (IOException e) {
                log.warn("Could not delete stale write.lock (another process may hold it): {}", e.getMessage());
            }
        }

        // Open a long-lived IndexWriter shared across all operations
        this.writer = openWriter();
    }

    /** Open (or re-open) the IndexWriter. Called from constructor and after rollback(). */
    private IndexWriter openWriter() throws IOException {
        FSDirectory fsDir = openFSDirectory(indexDir);
        Analyzer analyzer = new StandardAnalyzer();
        IndexWriterConfig iwc = new IndexWriterConfig(analyzer);
        iwc.setRAMBufferSizeMB(cfg.ramBufferMb);
        iwc.setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND);
        iwc.setMergeScheduler(new ConcurrentMergeScheduler());
        return new IndexWriter(fsDir, iwc);
    }

    /**
     * Open a Lucene FSDirectory for the given path.
     * Prefers MMapDirectory (best read performance on 64-bit OS) but falls back
     * to NIOFSDirectory on 32-bit JVMs or when MMap is explicitly unavailable,
     * preventing OutOfMemoryError on address-space-limited platforms.
     */
    static FSDirectory openFSDirectory(Path dir) throws IOException {
        // MMapDirectory is only safe on 64-bit address spaces.
        // On 32-bit JVMs the address space can be exhausted quickly with large indexes.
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

    /** Release the IndexWriter. Call when the application shuts down. */
    @Override
    public void close() {
        try { writer.close(); } catch (Exception e) { log.warn("IndexWriter close error", e); }
    }

    /**
     * Hot-update the per-file content-override sets without recreating the indexer.
     * Safe to call between (not during) index runs.
     *
     * @param forceContentPaths  paths that must have content extracted (may be null = clear)
     * @param forceSkipPaths     paths that must skip content extraction (may be null = clear)
     */
    public void updateOverridePaths(Set<String> forceContentPaths, Set<String> forceSkipPaths) {
        cfg.forceContentPaths = forceContentPaths != null
                ? Collections.unmodifiableSet(new HashSet<>(forceContentPaths))
                : Collections.emptySet();
        cfg.forceSkipPaths    = forceSkipPaths != null
                ? Collections.unmodifiableSet(new HashSet<>(forceSkipPaths))
                : Collections.emptySet();
    }

    /**
     * Set the database and run-id used to persist per-file error records during an index run.
     * Call this before invoking {@link #index(List, boolean)}.
     *
     * @param db    the ClawDB instance (may be null to disable error persistence)
     * @param runId the index_runs.id for the current run (0 if not yet known)
     */
    public void setErrorDb(ClawDB db, long runId) {
        this.errorDb      = db;
        this.currentRunId = runId;
    }

    /**
     * Request cancellation of the currently running index() call.
     * <ol>
     *   <li>Sets {@code cancelRequested} so the walker and workers exit their loops.</li>
     *   <li>Calls {@code shutdownNow()} on the worker pool — sends interrupt to every
     *       worker thread, which unblocks {@code queue.poll()} and most I/O calls.</li>
     *   <li>Closes every InputStream that is currently registered in
     *       {@code activeTikaStreams} — the only reliable way to unblock a hung
     *       POI/PDFBox read that ignores thread interrupts.</li>
     * </ol>
     * The partial work will NOT be committed (rollback is handled in {@link #index}).
     */
    public void cancel() {
        cancelRequested = true;
        progress.cancelRequested = true;
        progress.statusText = "正在终止当前索引任务，等待工作线程退出并回滚未提交变更";
        log.info("Index cancellation requested");

        Thread indexThread = activeIndexThread;
        if (indexThread != null) {
            indexThread.interrupt();
        }

        // Force-interrupt all worker threads
        ExecutorService pool = activePool;
        if (pool != null) {
            pool.shutdownNow();
        }

        // Close every active Tika InputStream to unblock hung POI/PDFBox reads
        int closed = 0;
        for (java.util.Map.Entry<Thread, java.io.InputStream> entry : activeTikaStreams.entrySet()) {
            java.io.InputStream is = activeTikaStreams.remove(entry.getKey());
            if (is != null) {
                try { is.close(); } catch (Exception ignore) {}
                closed++;
            }
        }
        if (closed > 0) {
            log.info("Closed {} active Tika InputStream(s) by cancel()", closed);
        }
    }


    /** Returns true if a cancel has been requested. */
    public boolean isCancelRequested() { return cancelRequested; }

    /**
     * Update the root directories (e.g. after config change).
     * The next call to {@link #index()} will use these new roots.
     */
    public void updateRoots(List<Path> newRoots) {
        this.rootDirs = List.copyOf(newRoots);
        log.info("IndexWriter roots updated: {}", newRoots);
    }

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /**
     * Run index.  If {@code cfg.incremental == true} only changed / new files
     * are processed and deleted files are purged.  Otherwise a full rebuild is done.
     *
     * @return stats about the completed run
     */
    public IndexStats index() throws IOException, InterruptedException {
        return index(rootDirs, cfg.incremental);
    }

    /**
     * Delete all index entries whose {@code id} starts with the given root path.
     *
     * <p>Tries to acquire {@code indexLock} within {@code timeoutSec} seconds.
     * If the lock cannot be obtained in time (e.g. a long index run is active),
     * throws {@link LockTimeoutException} so the caller can surface an error
     * rather than blocking indefinitely.
     *
     * <p>Updates the shared {@link IndexProgress} so the frontend can poll for status.
     *
     * @param root       directory whose index entries should be deleted
     * @param timeoutSec max seconds to wait for the lock (use 0 for a non-blocking try)
     * @return number of deleted documents (may be 0 if nothing was indexed under that root)
     * @throws LockTimeoutException if the lock could not be acquired within the timeout
     */
    public long deleteRoot(Path root, int timeoutSec) throws IOException, LockTimeoutException {
        boolean locked;
        try {
            locked = timeoutSec <= 0
                    ? indexLock.tryLock()
                    : indexLock.tryLock(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LockTimeoutException("Interrupted while waiting for index lock");
        }
        if (!locked) {
            throw new LockTimeoutException(
                    "Index lock not available after " + timeoutSec + "s — another operation is in progress");
        }
        try {
            // Activate progress for the delete operation
            // (caller may have pre-set it; we reset to ensure clean state)
            cancelRequested  = false;
            progress.operation   = "delete";
            progress.cancelRequested = false;
            progress.statusText  = "正在删除目录索引";
            progress.active      = true;
            progress.phase       = "DELETING";
            progress.walked      = 0;
            progress.indexed     = 0;
            progress.skipped     = 0;
            progress.skipTooLarge    = 0;
            progress.skipType        = 0;
            progress.skipHidden      = 0;
            progress.skipUnchanged   = 0;
            progress.skipAccessError = 0;
            progress.failed      = 0;
            progress.failedParse = 0;
            progress.failedIndex = 0;
            progress.deleted     = 0;
            progress.currentFile = root.getFileName() != null ? root.getFileName().toString() : root.toString();
            progress.startMs     = System.currentTimeMillis();
            progress.endMs       = 0;


            try {
                // Normalize to '/' to match indexed id field
                String prefix = root.toAbsolutePath().toString().replace('\\', '/');

                long before;
                try (DirectoryReader reader = DirectoryReader.open(writer)) {
                    before = reader.numDocs();
                } catch (IndexNotFoundException e) {
                    progress.deleted = 0;
                    progress.statusText = "目录索引删除完成，未找到可删除记录";
                    return 0L;
                }

                org.apache.lucene.search.Query delQ =
                    new org.apache.lucene.search.PrefixQuery(
                        new org.apache.lucene.index.Term("id", prefix));
                writer.deleteDocuments(delQ);

                progress.phase = "COMMITTING";
                progress.statusText = "正在提交删除结果并释放索引锁";
                writer.commit();

                long after;
                try (DirectoryReader reader = DirectoryReader.open(writer)) {
                    after = reader.numDocs();
                } catch (IndexNotFoundException e) {
                    after = 0;
                }
                long deleted = before - after;
                progress.deleted = deleted;
                progress.statusText = deleted > 0
                        ? "目录索引删除完成，已移除 " + deleted + " 条记录"
                        : "目录索引删除完成，未找到可删除记录";
                log.info("deleteRoot({}): removed {} docs", prefix, deleted);
                return deleted;
            } finally {
                if (!"ERROR".equals(progress.phase)) {
                    progress.phase = "DONE";
                    progress.statusText = progress.statusText == null || progress.statusText.isBlank()
                            ? "目录索引删除完成"
                            : progress.statusText;
                }
                progress.active      = false;
                progress.endMs       = System.currentTimeMillis();
                progress.currentFile = "";
                progress.cancelRequested = false;
            }
        } finally {
            indexLock.unlock();
        }
    }

    /**
     * Convenience overload: waits up to 10 seconds for the lock.
     */
    public long deleteRoot(Path root) throws IOException, LockTimeoutException {
        return deleteRoot(root, 10);
    }

    /**
     * Thrown when {@link #deleteRoot} cannot obtain the index lock within the allowed time.
     */
    public static class LockTimeoutException extends Exception {
        public LockTimeoutException(String msg) { super(msg); }
    }

    /**
     * Run index on a specific subset of root directories.
     *
     * @param targetRoots  roots to index (must be a sub-set of configured roots)
     * @param incremental  true = incremental, false = full rebuild for the given roots
     */
    public IndexStats index(List<Path> targetRoots, boolean incremental)
            throws IOException, InterruptedException {

        AtomicLong indexed  = new AtomicLong(0);
        AtomicLong skipped  = new AtomicLong(0);
        AtomicLong failed   = new AtomicLong(0);
        AtomicLong walked   = new AtomicLong(0);
        AtomicLong deleted  = new AtomicLong(0);


        indexLock.lock();
        activeIndexThread = Thread.currentThread();
        try {


        // ---- Reset cancel flag & activate progress ----
        cancelRequested = false;
        progress.operation = "index";
        progress.cancelRequested = false;
        progress.statusText = incremental ? "正在执行增量索引" : "正在执行全量重建";
        progress.active = true;
        progress.phase = "SNAPSHOT";
        progress.walked = 0;
        progress.indexed = 0;
        progress.skipped = 0;
        progress.skipTooLarge    = 0;
        progress.skipType        = 0;
        progress.skipHidden      = 0;
        progress.skipUnchanged   = 0;
        progress.skipAccessError = 0;
        progress.failed = 0;
        progress.failedParse = 0;
        progress.failedIndex = 0;
        progress.deleted = 0;
        progress.currentFile = "";
        progress.startMs = System.currentTimeMillis();
        progress.endMs = 0;

        boolean cancelledCleanly = false; // set when cancel is handled cleanly below
        try {
            // ---- If full rebuild of specific roots: delete those roots' documents first ----
            if (!incremental) {
                for (Path root : targetRoots) {
                    String rootPrefix = root.toAbsolutePath().toString().replace('\\', '/');
                    org.apache.lucene.search.Query delQ =
                            new org.apache.lucene.search.PrefixQuery(
                                    new org.apache.lucene.index.Term("id", rootPrefix));
                    writer.deleteDocuments(delQ);
                    log.info("Deleted existing docs under {} for full rebuild", rootPrefix);
                }
            }

            // ---- Build snapshot of existing index (incremental only) ----
            Map<String, long[]> snapshot = incremental
                    ? buildSnapshot(writer)
                    : Collections.emptyMap();

            // Track all on-disk paths to detect deletions later
            Set<String> onDiskPaths = incremental ? new HashSet<>() : null;

            // ---- Bounded queue between walker and parsers ----
            int queueCap = cfg.workers * 64;
            BlockingQueue<Path> queue = new LinkedBlockingQueue<>(queueCap);

            // ---- Start worker threads ----
            // Each worker creates its own Tika instance so they can parse in parallel
            // without sharing state. The pool is stored in activePool so cancel()
            // can call shutdownNow() to interrupt all workers immediately.
            ExecutorService pool = Executors.newFixedThreadPool(cfg.workers,
                    r -> {
                        Thread t = new Thread(r, "claw-indexer");
                        t.setDaemon(true);
                        return t;
                    });
            activePool = pool;

            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < cfg.workers; i++) {
                futures.add(pool.submit(() -> {
                    // Each worker owns its own Tika instance — no shared state
                    Tika localTika = new Tika();
                    localTika.setMaxStringLength(cfg.maxContentChars > 0 ? cfg.maxContentChars : -1);
                    while (true) {
                        // Use poll with timeout so workers can check cancelRequested
                        // even when the queue is empty (e.g. walker is slow or already done).
                        Path p;
                        try {
                            p = queue.poll(200, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        // Check cancel first — works both when p==null (timeout) and p!=null
                        if (cancelRequested) {
                            queue.offer(POISON); // propagate to other workers
                            break;
                        }
                        if (p == null) continue; // timeout, no item yet — loop and re-check
                        if (p == POISON) {
                            queue.offer(POISON);
                            break;
                        }
                        // Update live progress
                        progress.currentFile = p.getFileName().toString();
                        try {
                            indexFile(writer, p, localTika, progress);
                            long idx = indexed.incrementAndGet();
                            progress.indexed = idx;
                        } catch (Exception e) {
                            // If interrupted (from shutdownNow) or cancel in progress, stop silently.
                            // Also treat AlreadyClosedException as a cancel signal — it means the
                            // IndexWriter was already rolled back (cancel path), so no point logging
                            // hundreds of "this IndexWriter is closed" lines.
                            if (Thread.currentThread().isInterrupted() || cancelRequested
                                    || e instanceof org.apache.lucene.store.AlreadyClosedException
                                    || (e.getCause() instanceof org.apache.lucene.store.AlreadyClosedException)) {
                                queue.offer(POISON);
                                break;
                            }
                            long f = failed.incrementAndGet();
                            progress.failed = f;
                            // Distinguish parse-type failures (IOException from plain-text or Tika I/O)
                            // vs Lucene index write failures.
                            // Plain-text read / Tika I/O errors: message contains "Plain-text read failed"
                            // or "Tika parse" / "Tika I/O". Lucene errors come from updateDocument.
                            String msg = e.getMessage() != null ? e.getMessage() : "";
                            String errorType;
                            if (msg.startsWith("Plain-text read failed") || msg.startsWith("Tika")) {
                                progress.failedParse++;
                                errorType = "parse";
                            } else {
                                progress.failedIndex++;
                                errorType = "index";
                            }
                            indexErrorLog.warn("Index worker failed: path={}, message={}", p, e.getMessage(), e);
                            log.warn("Failed to index {}: {}", p, e.getMessage());
                            // Persist per-file error record to DB if available
                            ClawDB edb = errorDb;
                            if (edb != null) {
                                String absPath = p.toAbsolutePath().toString().replace('\\', '/');
                                String fName   = p.getFileName() != null ? p.getFileName().toString() : "";
                                String fExt    = FileTypeFilter.extOf(fName);
                                long   fSize   = -1L;
                                try { fSize = java.nio.file.Files.size(p); } catch (Exception ignored) {}
                                // First line of the error message as summary
                                String summary = msg.lines().findFirst().orElse(msg);
                                edb.insertIndexError(currentRunId, errorType, absPath, fName, fExt, fSize, summary, stackOf(e));
                            }
                        }
                    }
                }));
            }

            try {
                // ---- Walk phase ----
                progress.phase = "WALKING"; // set BEFORE walking so frontend sees correct phase
                progress.statusText = "正在扫描文件并挑选需要处理的变更";
                for (Path root : targetRoots) {
                    if (!Files.exists(root)) {
                        log.warn("Root dir does not exist, skipping: {}", root);
                        continue;
                    }
                    Files.walkFileTree(root, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            // Check for cancellation first
                            if (cancelRequested) return FileVisitResult.TERMINATE;

                            long w = walked.incrementAndGet();
                            progress.walked = w;
                            String name = file.getFileName().toString();

                            if (cfg.skipHidden && isHiddenFile(file)) {
                                long s = skipped.incrementAndGet();
                                progress.skipped = s;
                                progress.skipHidden++;
                                return FileVisitResult.CONTINUE;
                            }
                            if (!FileTypeFilter.shouldIndex(name, cfg.docOnly, cfg.extraSkipExt)) {
                                // Skip: either doc-only mode excluded this extension,
                                // or the extension is in ALWAYS_SKIP (temp/lock files etc.)
                                long s = skipped.incrementAndGet();
                                progress.skipped = s;
                                progress.skipType++;
                                // Persist skip record (only for 'type' skips — not for hidden/unchanged)
                                ClawDB sdb = errorDb;
                                if (sdb != null) {
                                    String absP  = file.toAbsolutePath().toString().replace('\\', '/');
                                    String fExt  = FileTypeFilter.extOf(name);
                                    String reason = cfg.docOnly
                                        ? "非文档格式（仅文档模式）: ." + fExt
                                        : "扩展名不在索引白名单: ." + fExt;
                                    sdb.insertIndexSkip(currentRunId, "type", absP, name, fExt, attrs.size(), reason);
                                }
                                return FileVisitResult.CONTINUE;
                            }

                            long fileSize = attrs.size();
                            String fileExt = FileTypeFilter.extOf(name);
                            // Size limit applies ONLY to plain-text / code files.
                            // Office documents (docx, xlsx, pptx, odt …) and PDF are exempt —
                            // Tika extracts text efficiently from them regardless of file size.
                            // Binary/media files are name-only and are never affected by this limit.
                            if (cfg.maxIndexFileSizeBytes > 0 && fileSize > cfg.maxIndexFileSizeBytes
                                    && FileTypeFilter.isPlainText(fileExt)) {
                                long s = skipped.incrementAndGet();
                                progress.skipped = s;
                                progress.skipTooLarge++;
                                largeFileLog.info("Skip oversized plain-text file: path={}, sizeBytes={}, limitBytes={}",
                                        file.toAbsolutePath(), fileSize, cfg.maxIndexFileSizeBytes);
                                // Persist skip record for tooLarge
                                ClawDB sdb = errorDb;
                                if (sdb != null) {
                                    String absP  = file.toAbsolutePath().toString().replace('\\', '/');
                                    long   limitMb = cfg.maxIndexFileSizeBytes / (1024 * 1024);
                                    long   sizeMb  = fileSize / (1024 * 1024);
                                    String reason  = String.format("文件过大: %d MB（限制 %d MB）", sizeMb, limitMb);
                                    sdb.insertIndexSkip(currentRunId, "tooLarge", absP, name, fileExt, fileSize, reason);
                                }
                                return FileVisitResult.CONTINUE;
                            }


                            String absPath = file.toAbsolutePath().toString().replace('\\', '/');

                            if (onDiskPaths != null) onDiskPaths.add(absPath);

                            // Incremental: check mtime + size
                            if (incremental && snapshot.containsKey(absPath)) {
                                long[] stored = snapshot.get(absPath);
                                long curMtime = attrs.lastModifiedTime().toMillis();
                                long curSize = attrs.size();
                                if (stored[0] == curMtime && stored[1] == curSize) {
                                    long s = skipped.incrementAndGet();
                                    progress.skipped = s;
                                    progress.skipUnchanged++;
                                    return FileVisitResult.CONTINUE; // unchanged
                                }
                            }

                            try {
                                queue.put(file);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return FileVisitResult.TERMINATE;
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes attrs) {
                            if (cancelRequested || Thread.currentThread().isInterrupted()) {
                                return FileVisitResult.TERMINATE;
                            }
                            String name = d.getFileName() == null ? "" : d.getFileName().toString();
                            if (cfg.skipHidden && isHiddenFile(d)) return FileVisitResult.SKIP_SUBTREE;
                            if (SKIP_DIRS.contains(name)) return FileVisitResult.SKIP_SUBTREE;
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            if (cancelRequested || Thread.currentThread().isInterrupted()) {
                                return FileVisitResult.TERMINATE;
                            }
                            long s = skipped.incrementAndGet();
                            progress.skipped = s;
                            progress.skipAccessError++;
                            log.debug("Cannot visit {}: {}", file, exc.getMessage());
                            // Persist access error record to DB
                            ClawDB edb = errorDb;
                            if (edb != null && file != null) {
                                String absPath = file.toAbsolutePath().toString().replace('\\', '/');
                                String fName   = file.getFileName() != null ? file.getFileName().toString() : "";
                                String fExt    = FileTypeFilter.extOf(fName);
                                String summary = exc != null ? (exc.getMessage() != null ? exc.getMessage() : exc.getClass().getSimpleName()) : "Access denied";
                                edb.insertIndexError(currentRunId, "access", absPath, fName, fExt, -1L, summary, stackOf(exc));
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                }

                progress.phase = "PARSING"; // walker done, parsers draining queue
                progress.statusText = cancelRequested
                        ? "正在等待解析线程响应终止请求"
                        : "正在解析文件并写入索引";
                queue.put(POISON);

                pool.shutdown();
                if (cancelRequested) {
                    // cancel() already called shutdownNow() + closed streams.
                    // Just wait briefly for workers to acknowledge the interrupt.
                    pool.shutdownNow(); // safe to call again — idempotent
                    pool.awaitTermination(3, TimeUnit.SECONDS);
                } else {
                    // Normal finish: give workers up to 8 s to finish parsing the remaining queue.
                    // If still stuck (large file), force-interrupt.
                    if (!pool.awaitTermination(8, TimeUnit.SECONDS)) {
                        pool.shutdownNow();
                        pool.awaitTermination(3, TimeUnit.SECONDS);
                    }
                }
            } catch (InterruptedException e) {
                if (cancelRequested) {
                    Thread.currentThread().interrupt();
                    log.info("Index walker interrupted after cancellation request");
                }
                throw e;
            } finally {
                activePool = null; // clear reference after pool is done
            }

            // If cancelled, rollback and skip cleanup/commit
            if (cancelRequested) {
                log.info("Index run cancelled by user, rolling back partial changes");
                progress.statusText = "正在回滚未提交的索引变更";
                try {
                    writer.rollback(); // rollback() closes the writer — must re-open after
                } catch (Exception e) {
                    log.warn("Rollback error", e);
                }
                // Re-open writer so subsequent operations (e.g. deleteRoot) still work
                try {
                    writer = openWriter();
                    log.info("IndexWriter re-opened after rollback");
                } catch (Exception e) {
                    log.error("Failed to re-open IndexWriter after rollback — further index operations may fail", e);
                }
                progress.phase = "CANCELLED";
                progress.active = false;
                progress.endMs = System.currentTimeMillis();
                progress.currentFile = "";
                progress.cancelRequested = false;
                progress.statusText = "索引已终止，未提交变更已回滚";
                cancelledCleanly = true;
                // NOTE: we return here; the inner finally checks cancelledCleanly to skip overwrite
                return new IndexStats(walked.get(), indexed.get(), skipped.get(), progress.skipTooLarge, failed.get(), deleted.get(),
                        progress.elapsedMs());

            }

            // ---- Delete removed files ----
            progress.phase = "CLEANUP";
            progress.statusText = "正在清理已删除文件的旧索引记录";

            if (incremental && onDiskPaths != null) {
                for (String indexedPath : snapshot.keySet()) {
                    if (!onDiskPaths.contains(indexedPath)) {
                        writer.deleteDocuments(new Term("id", indexedPath));
                        long d = deleted.incrementAndGet();
                        progress.deleted = d;
                    }
                }
                if (deleted.get() > 0) {
                    log.info("Purged {} deleted-file entries from index", deleted.get());
                }
            }

            // ---- Commit ----
            progress.phase = "COMMITTING";
            progress.statusText = progress.operation.equals("delete")
                    ? "正在提交删除结果并释放索引锁"
                    : "正在提交索引并刷新磁盘段";
            writer.commit();

            long elapsedMs = progress.elapsedMs();
            IndexStats stats = new IndexStats(walked.get(), indexed.get(),
                    skipped.get(), progress.skipTooLarge, failed.get(), deleted.get(), elapsedMs);

            log.info("Indexing complete: {}", stats);
            return stats;
        } finally {
            // Only overwrite phase with DONE if we didn't already set CANCELLED above
            if (!cancelledCleanly) {
                progress.phase = "DONE";
                progress.active = false;
                progress.endMs = System.currentTimeMillis();
                progress.currentFile = "";
            }
        }
        } finally {
            activeIndexThread = null;
            indexLock.unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Private helpers
    // -----------------------------------------------------------------------


    /**
     * Read the existing index and build a map of {@code absPath → [mtime, size]}.
     * Used to detect unchanged files in incremental mode.
     */
    private Map<String, long[]> buildSnapshot(IndexWriter writer) throws IOException {
        Map<String, long[]> snap = new HashMap<>();
        // Use a DirectoryReader on the not-yet-committed writer
        try (DirectoryReader reader = DirectoryReader.open(writer)) {
            for (org.apache.lucene.index.LeafReaderContext ctx : reader.leaves()) {
                org.apache.lucene.index.LeafReader leaf = ctx.reader();
                Bits liveDocs = leaf.getLiveDocs();
                for (int i = 0; i < leaf.maxDoc(); i++) {
                    if (liveDocs != null && !liveDocs.get(i)) continue; // skip deleted
                    Document doc = leaf.document(i, Set.of("id", "mtime", "size"));
                    String path = doc.get("id");
                    if (path == null) continue;
                    IndexableField mf = doc.getField("mtime");
                    IndexableField sf = doc.getField("size");
                    long mtime = mf != null ? mf.numericValue().longValue() : 0L;
                    long size  = sf != null ? sf.numericValue().longValue() : 0L;
                    snap.put(path, new long[]{mtime, size});
                }
            }
        } catch (IndexNotFoundException e) {
            // Empty index — nothing to snapshot
        }
        log.debug("Snapshot built: {} existing docs", snap.size());
        return snap;
    }

    private void indexFile(IndexWriter writer, Path file, Tika tika) throws IOException {
        indexFile(writer, file, tika, null);
    }

    private void indexFile(IndexWriter writer, Path file, Tika tika, IndexProgress prog) throws IOException {
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(file, BasicFileAttributes.class);
        } catch (IOException e) {
            throw new IOException("Cannot read attributes: " + file, e);
        }

        // Normalize separators to '/' for consistent cross-platform Lucene indexing
        String absPath = file.toAbsolutePath().toString().replace('\\', '/');
        String name    = file.getFileName().toString();
        String ext     = FileTypeFilter.extOf(name);
        long   size    = attrs.size();
        long   mtime   = attrs.lastModifiedTime().toMillis();
        String dirPath = file.getParent() != null
                ? file.getParent().toAbsolutePath().toString().replace('\\', '/') : "";

        // Generate tags from file name (without extension)
        String nameNoExt = ext.isEmpty() ? name
                : name.substring(0, Math.max(0, name.length() - ext.length() - 1));
        List<String> tags = extractTags(nameNoExt);
        // Also add parent directory names as tags (up to 3 levels)
        Path p = file.getParent();
        for (int depth = 0; depth < 3 && p != null; depth++) {
            Path seg = p.getFileName();
            if (seg != null) tags.addAll(extractTags(seg.toString()));
            p = p.getParent();
        }

        // Semantic labels: vendor + category classification
        String parentDirName = file.getParent() != null && file.getParent().getFileName() != null
                ? file.getParent().getFileName().toString() : "";
        List<String> semanticTags = SemanticTagger.tag(name, ext, parentDirName);

        // ── Per-file override flags ─────────────────────────────────────────
        // forceSkipPaths:    always skip content extraction for this file (name-only)
        // forceContentPaths: always extract content, ignoring size limits
        // forceSkip wins if both are set.
        final boolean isForceSkip    = cfg.forceSkipPaths.contains(absPath);
        final boolean isForceContent = !isForceSkip && cfg.forceContentPaths.contains(absPath);

        // Extract text content — only for document-type files.
        // Binary / media / executable files are indexed as filename-only (no content extraction).
        String content = "";
        // shouldExtract: true if we should attempt text extraction
        boolean shouldExtract = !isForceSkip && (isForceContent || FileTypeFilter.shouldExtractContent(ext));
        if (shouldExtract) {
            // For plain-text files, respect size limit unless forceContent is set
            boolean plainText = FileTypeFilter.isPlainText(ext);
            if (!isForceContent && plainText && cfg.maxIndexFileSizeBytes > 0 && size > cfg.maxIndexFileSizeBytes) {
                // Exceeds size limit and not forced — fall through as name-only (handled in walker, but
                // indexFile is also called directly in some paths, so guard here too)
                shouldExtract = false;
            }
        }
        if (shouldExtract) {
            boolean plainText = FileTypeFilter.isPlainText(ext);
            if (plainText) {
                // Plain-text files: read directly as UTF-8 (fast, no Tika overhead)
                try {
                    content = readPlainText(file, cfg.maxContentChars);
                } catch (IOException e) {
                    parseErrorLog.warn("Plain-text read failed: path={}, ext={}, sizeBytes={}, message={}",
                            absPath, ext, size, e.getMessage(), e);
                    throw new IOException("Plain-text read failed: " + file, e);
                }
            } else {
                // Binary document formats (PDF, docx, xlsx …): use Tika.
                // Tika/POI can hang indefinitely on certain malformed .doc/.xls files.
                // We register the InputStream in activeTikaStreams so cancel() can close it
                // to unblock a hung POI/PDFBox read.  The worker thread itself runs the parse
                // inline (no extra executor needed — the worker IS the dedicated thread).
                java.io.InputStream tikaIs = null;
                Thread currentThread = Thread.currentThread();
                try {
                    tikaIs = java.nio.file.Files.newInputStream(file);
                    activeTikaStreams.put(currentThread, tikaIs);
                    // Check cancel right before the potentially-blocking parse
                    if (cancelRequested) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Cancelled before Tika parse of " + file);
                    }
                    try {
                        content = tika.parseToString(tikaIs);
                    } catch (TikaException te) {
                        parseErrorLog.warn("Tika extraction failed: path={}, ext={}, sizeBytes={}, message={}",
                                absPath, ext, size, te.getMessage(), te);
                        if (prog != null) prog.failedParse++;
                        // Record to DB (worker-level catch will also fire, but this path only increments parse count)
                        ClawDB edb = errorDb;
                        if (edb != null) {
                            String summary = te.getMessage() != null ? te.getMessage().lines().findFirst().orElse("") : "TikaException";
                            edb.insertIndexError(currentRunId, "parse", absPath, name, ext, size, summary, stackOf(te));
                        }
                    } catch (OutOfMemoryError oom) {
                        parseErrorLog.error("Tika extraction OOM: path={}, ext={}, sizeBytes={}, message={}",
                                absPath, ext, size, oom.getMessage(), oom);
                        if (prog != null) prog.failedParse++;
                        ClawDB edb = errorDb;
                        if (edb != null) {
                            edb.insertIndexError(currentRunId, "parse", absPath, name, ext, size, "OutOfMemoryError during Tika extraction", stackOf(oom));
                        }
                    }
                } catch (IOException ioe) {
                    // Interrupted by cancel() closing the stream — propagate as interruption
                    if (cancelRequested || currentThread.isInterrupted()) {
                        currentThread.interrupt();
                        throw new IOException("Tika parse interrupted (cancel) for " + file, ioe);
                    }
                    parseErrorLog.warn("Tika I/O failed: path={}, ext={}, sizeBytes={}, message={}",
                            absPath, ext, size, ioe.getMessage(), ioe);
                    throw ioe;
                } finally {
                    activeTikaStreams.remove(currentThread);
                    if (tikaIs != null) {
                        try { tikaIs.close(); } catch (Exception ignore) {}
                    }
                }
            }
        }

        // Build Lucene document
        Document doc = new Document();

        // Stored fields (returned in search results)
        doc.add(new StoredField("path",  absPath));
        doc.add(new StoredField("name",  name));
        doc.add(new StoredField("ext",   ext));
        doc.add(new StoredField("size",  size));
        doc.add(new StoredField("mtime", mtime));
        doc.add(new StoredField("dir",   dirPath));
        // Store tags as a joined string for return to frontend
        doc.add(new StoredField("tags",  String.join(",", tags)));
        // Store semantic labels as a joined string
        if (!semanticTags.isEmpty()) {
            doc.add(new StoredField("semantic_tags", String.join(",", semanticTags)));
        }

        // Indexed / searchable fields
        doc.add(new TextField("name_idx",  name,    Field.Store.NO));
        doc.add(new TextField("path_idx",  absPath, Field.Store.NO));
        doc.add(new StringField("ext_idx", ext,     Field.Store.NO));
        doc.add(new StringField("dir_idx", dirPath, Field.Store.NO));
        // name_only=1 means no content was extracted (binary/media/executable file,
        // or forceSkip flag set, or plain-text file exceeded size limit)
        boolean nameOnly = isForceSkip || (!shouldExtract && !isForceContent)
                        || (FileTypeFilter.isNameOnlyIndex(ext) && content.isEmpty());
        if (nameOnly) {
            doc.add(new StringField("name_only", "1", Field.Store.YES));
        }
        if (!content.isEmpty()) {
            doc.add(new TextField("content", content, Field.Store.NO));
        }

        // Pinyin index: generated from the file name (name without ext) + parent dir names
        // Only needed when Chinese characters are present.
        String pinyinSource = nameNoExt;
        // Also include parent dir name (first level) for paths like /报表/月度数据.xlsx
        Path parentDir = file.getParent();
        if (parentDir != null && parentDir.getFileName() != null) {
            pinyinSource = pinyinSource + " " + parentDir.getFileName().toString();
        }
        if (PinyinUtil.containsChinese(pinyinSource)) {
            String pinyinText = PinyinUtil.toPinyinIndex(nameNoExt);
            // Also index pinyin of each parent dir segment (up to 2 levels)
            Path pp = file.getParent();
            for (int d = 0; d < 2 && pp != null; d++) {
                if (pp.getFileName() != null) {
                    String seg = pp.getFileName().toString();
                    if (PinyinUtil.containsChinese(seg)) {
                        pinyinText = pinyinText + " " + PinyinUtil.toPinyinIndex(seg);
                    }
                }
                pp = pp.getParent();
            }
            if (!pinyinText.isBlank()) {
                doc.add(new TextField("name_pinyin", pinyinText.trim(), Field.Store.NO));
            }
        }

        // Each tag as a separate StringField for exact-match filtering
        for (String tag : tags) {
            doc.add(new StringField("tag", tag.toLowerCase(), Field.Store.NO));
        }
        // Each semantic label as a separate StringField for exact-match filtering
        for (String sl : semanticTags) {
            doc.add(new StringField("semantic_tag", sl, Field.Store.NO));
        }

        // Sort fields
        doc.add(new NumericDocValuesField("mtime_sort", mtime));
        doc.add(new NumericDocValuesField("size_sort",  size));
        // SortedDocValuesField for name sort (STRING sort requires DocValues, not StoredField)
        doc.add(new SortedDocValuesField("name_sort", new org.apache.lucene.util.BytesRef(name.toLowerCase(java.util.Locale.ROOT))));
        // SortedDocValuesField for ext sort
        doc.add(new SortedDocValuesField("ext_sort", new org.apache.lucene.util.BytesRef(ext.toLowerCase(java.util.Locale.ROOT))));

        // Unique ID = absolute path (used for incremental update & snapshot)
        doc.add(new StringField("id", absPath, Field.Store.YES));

        try {
            writer.updateDocument(new Term("id", absPath), doc);
        } catch (RuntimeException | IOException e) {
            indexErrorLog.warn("Lucene update failed: path={}, ext={}, sizeBytes={}, message={}",
                    absPath, ext, size, e.getMessage(), e);
            throw e;
        }
    }


    /**
     * Cross-platform hidden-file check.
     * <ul>
     *   <li>Unix/macOS: names starting with '.' are hidden by convention.</li>
     *   <li>Windows: files/directories may have the HIDDEN attribute set via
     *       Explorer or {@code attrib +h}; {@link Files#isHidden} reads this flag.</li>
     * </ul>
     * <p><b>Important:</b> Windows drive roots (e.g. {@code D:\}) have their
     * {@code dos:hidden} attribute set by the OS but should never be considered
     * hidden for indexing purposes. We guard against this by requiring that the
     * path has a non-empty file-name component before calling
     * {@link Files#isHidden}.</p>
     */
    private static boolean isHiddenFile(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        // No file-name component means this is a filesystem root (e.g. "D:\", "/").
        // Roots must never be skipped regardless of their OS-level attributes.
        if (name.isEmpty()) return false;
        if (name.startsWith(".")) return true;
        try {
            return Files.isHidden(path);
        } catch (IOException e) {
            return false; // treat as not hidden if we can't determine
        }
    }

    /**
     * Read a plain-text file as a String.  Tries UTF-8 first; falls back to
     * ISO-8859-1 (Latin-1) if the file contains bytes that are not valid UTF-8.
     * Latin-1 is a lossless fallback: every byte value maps 1-to-1 to a Unicode
     * code point, so content is always recoverable regardless of the host platform's
     * default charset (avoids platform-dependent behavior from Charset.defaultCharset()).
     * Truncates at {@code maxChars} if configured.
     */
    private static String readPlainText(Path file, int maxChars) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        // Honour maxChars limit (rough byte-to-char estimate)
        String text;
        try {
            text = new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            // Latin-1 never throws: every byte 0x00-0xFF is a valid Latin-1 code point
            text = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        }
        if (maxChars > 0 && text.length() > maxChars) {
            text = text.substring(0, maxChars);
        }
        return text;
    }


    /**
     * Tokenise a name into lower-case tags, discarding very short tokens.
     */
    public static List<String> extractTags(String name) {
        if (name == null || name.isBlank()) return List.of();
        String[] parts = TAG_SPLIT.split(name.trim());
        List<String> result = new ArrayList<>(parts.length);
        for (String part : parts) {
            String t = part.toLowerCase().trim();
            if (t.length() >= 2) result.add(t);
        }
        return result;
    }

    // Directories universally skipped
    private static final Set<String> SKIP_DIRS = Set.of(
            "node_modules", ".git", ".svn", ".hg",
            "__pycache__", ".tox", "venv", ".venv",
            "target", "build", ".gradle",
            "$RECYCLE.BIN", "System Volume Information"
    );

    // -----------------------------------------------------------------------
    // Live progress (updated during indexing, readable from any thread)
    // -----------------------------------------------------------------------

    /**
     * Live snapshot of an in-progress (or just-completed) index run.
     * All fields are read under no lock — callers get a best-effort view.
     */
    public static class IndexProgress {
        /** Indexing phase: IDLE | SNAPSHOT | WALKING | PARSING | CLEANUP | COMMITTING | DONE | CANCELLED */
        public volatile String phase      = "IDLE";
        public volatile String operation  = "idle";
        public volatile boolean cancelRequested = false;
        public volatile String statusText = "";
        public volatile long   walked     = 0;
        public volatile long   indexed    = 0;
        /** Total skipped (all reasons combined) */
        public volatile long   skipped    = 0;
        // ── Skipped sub-categories ──────────────────────────────────────────────
        /** Skipped because file exceeds maxIndexFileSizeBytes */
        public volatile long   skipTooLarge    = 0;
        /** Skipped because extension is not in the index whitelist (type filter) */
        public volatile long   skipType        = 0;
        /** Skipped because the file/dir name starts with '.' (hidden) */
        public volatile long   skipHidden      = 0;
        /** Skipped in incremental mode: mtime+size unchanged since last run */
        public volatile long   skipUnchanged   = 0;
        /** Skipped because the filesystem denied access (visitFileFailed) */
        public volatile long   skipAccessError = 0;
        // ── Failed sub-categories ───────────────────────────────────────────────
        public volatile long   failed     = 0;
        /** Failed during text extraction (Tika / plain-text read) — content may be empty but file is still indexed */
        public volatile long   failedParse = 0;
        /** Failed during Lucene updateDocument write */
        public volatile long   failedIndex = 0;

        public volatile long   deleted    = 0;

        /** Most-recently enqueued file name (best-effort, may be slightly stale) */
        public volatile String currentFile = "";
        /** Epoch-ms when the current run started (0 = not running) */
        public volatile long   startMs    = 0;
        /** Epoch-ms when the run finished (0 = still running) */
        public volatile long   endMs      = 0;
        /** Whether indexing is currently active */
        public volatile boolean active    = false;

        public long elapsedMs() {
            if (startMs == 0) return 0;
            return (endMs > 0 ? endMs : System.currentTimeMillis()) - startMs;
        }

        /** Snapshot the current state as a plain map for JSON serialisation. */
        public java.util.Map<String, Object> toMap() {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("active",      active);
            m.put("phase",       phase);
            m.put("operation",   operation);
            m.put("cancelRequested", cancelRequested);
            m.put("statusText",  statusText);
            m.put("walked",      walked);
            m.put("indexed",     indexed);
            m.put("skipped",     skipped);
            // skipped sub-categories (nested map for cleaner frontend consumption)
            java.util.Map<String, Object> skipDetail = new java.util.LinkedHashMap<>();
            skipDetail.put("tooLarge",    skipTooLarge);
            skipDetail.put("type",        skipType);
            skipDetail.put("hidden",      skipHidden);
            skipDetail.put("unchanged",   skipUnchanged);
            skipDetail.put("accessError", skipAccessError);
            m.put("skipDetail", skipDetail);
            // keep legacy field name for backward compat
            m.put("tooLargeSkipped", skipTooLarge);
            m.put("failed",      failed);
            // failed sub-categories
            java.util.Map<String, Object> failDetail = new java.util.LinkedHashMap<>();
            failDetail.put("parse", failedParse);
            failDetail.put("index", failedIndex);
            m.put("failDetail", failDetail);
            m.put("deleted",     deleted);
            m.put("currentFile", currentFile);
            m.put("elapsedMs",   elapsedMs());
            return m;
        }
    }


    /** The single shared progress instance. Updated during indexing; safe to read at any time. */
    private final IndexProgress progress = new IndexProgress();

    /** Returns the live progress object (never null). */
    public IndexProgress getProgress() { return progress; }

    // -----------------------------------------------------------------------
    // Stats
    // -----------------------------------------------------------------------
    public record IndexStats(long walked, long indexed, long skipped,
                             long tooLargeSkipped, long failed, long deleted, long elapsedMs) {
        @Override
        public String toString() {
            return String.format(
                    "IndexStats{walked=%d, indexed=%d, skipped=%d, tooLargeSkipped=%d, failed=%d, deleted=%d, elapsed=%dms}",
                    walked, indexed, skipped, tooLargeSkipped, failed, deleted, elapsedMs);
        }
    }

    // -----------------------------------------------------------------------
    // Utilities
    // -----------------------------------------------------------------------

    /** Convert a Throwable's stack trace to a compact string (up to 3 KB). */
    private static String stackOf(Throwable t) {
        if (t == null) return "";
        StringWriter sw = new StringWriter(512);
        t.printStackTrace(new PrintWriter(sw, true));
        return sw.toString();
    }

}

