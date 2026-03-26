package com.claw.server;

import com.claw.db.ClawDB;
import com.claw.indexer.ClawIndexer;
import com.claw.searcher.ClawSearcher;
import com.claw.stats.ClawStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Main entry point for Claw File Search (Java edition).
 *
 * <p>Configuration priority (highest to lowest):
 * <ol>
 *   <li>CLI arguments (--root, --doc-only, etc.)</li>
 *   <li>Persisted config in SQLite kv table ({@code <indexDir>/claw-state.db}, key "config")</li>
 *   <li>Legacy claw.conf (one path per line)</li>
 * </ol>
 *
 * <p>If no root directories are configured, the server starts anyway and
 * waits for the user to add directories via the web UI settings panel.
 */
public class ClawServer {

    private static final Logger log = LoggerFactory.getLogger(ClawServer.class);

    public static void main(String[] args) throws Exception {
        // ---- Parse arguments ----
        List<String>  cliRoots    = new ArrayList<>();
        Path   indexDir           = Paths.get("claw-index");
        Path   webDir             = resolveWebDir();
        int    port               = 18080;
        int    workers            = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())); // default cap for memory stability on Windows
        Boolean cliDocOnly        = null;   // null = not specified on CLI
        Set<String> skipExt       = new HashSet<>();
        boolean noIndex           = false;
        boolean reindexOnly       = false;
        Integer cliScheduleMinutes = null; // null = not specified on CLI

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--root"       -> cliRoots.add(args[++i]);
                case "--index-dir"  -> indexDir = Paths.get(args[++i]);
                case "--web-dir"    -> webDir = Paths.get(args[++i]);
                case "--port"       -> port = Integer.parseInt(args[++i]);
                case "--workers"    -> workers = Integer.parseInt(args[++i]);
                case "--doc-only"   -> cliDocOnly = true;
                case "--skip-ext"   -> skipExt.addAll(Arrays.asList(args[++i].split(",")));
                case "--no-index"   -> noIndex = true;
                case "--reindex-only" -> reindexOnly = true;
                case "--schedule"   -> cliScheduleMinutes = Integer.parseInt(args[++i]);
                case "--help", "-h" -> { printHelp(); return; }
                default -> log.warn("Unknown argument: {}", args[i]);
            }
        }

        // ---- SQLite state database (must open BEFORE loading config) ----
        Files.createDirectories(indexDir);
        final ClawDB clawDB;
        try {
            clawDB = ClawDB.open(indexDir);
        } catch (java.sql.SQLException e) {
            log.error("Failed to open SQLite state database: {}", e.getMessage(), e);
            throw new RuntimeException("Cannot open claw-state.db", e);
        }

        // ---- Load persisted config from SQLite ----
        final ClawConfig config = ClawConfig.load(clawDB, indexDir);

        // CLI args override persisted config
        if (!cliRoots.isEmpty())          config.roots = new ArrayList<>(cliRoots);
        if (cliDocOnly != null)           config.docOnly = cliDocOnly;
        if (cliScheduleMinutes != null)   config.scheduleMinutes = cliScheduleMinutes;

        // Legacy claw.conf fallback (only if still no roots)
        if (config.roots.isEmpty()) {
            List<String> legacy = loadRootsFromLegacyConf();
            if (!legacy.isEmpty()) {
                config.roots = legacy;
                log.info("Loaded roots from legacy claw.conf: {}", legacy);
            }
        }

        if (config.roots.isEmpty()) {
            log.warn("No root directories configured. Server will start — add directories via the Settings panel.");
        } else {
            log.info("Root directories: {}", config.roots);
        }

        // Save merged config back to SQLite
        config.save(clawDB);

        // ---- Final worker count (may be passed via CLI but not stored) ----
        final int finalWorkers = workers;
        final Set<String> finalSkipExt = skipExt;
        final Path finalIndexDir = indexDir;   // indexDir may have been reassigned above, capture it

        // ---- Indexer factory: rebuild indexer whenever config changes ----
        java.util.function.Supplier<ClawIndexer> indexerFactory = () -> {
            ClawIndexer.Config cfg = new ClawIndexer.Config();
            cfg.workers           = finalWorkers;
            cfg.docOnly           = config.docOnly;
            cfg.extraSkipExt      = finalSkipExt;
            cfg.incremental       = true;
            // Per-file content overrides (persisted in claw-config.json)
            cfg.forceContentPaths = config.forceContentPaths != null
                    ? java.util.Collections.unmodifiableSet(config.forceContentPaths)
                    : java.util.Collections.emptySet();
            cfg.forceSkipPaths    = config.forceSkipPaths != null
                    ? java.util.Collections.unmodifiableSet(config.forceSkipPaths)
                    : java.util.Collections.emptySet();
            try {
                return new ClawIndexer(finalIndexDir, config.rootPaths(), cfg);
            } catch (java.io.IOException e) {
                throw new RuntimeException("Failed to open IndexWriter", e);
            }
        };

        ClawIndexer indexer = indexerFactory.get();

        // ---- reindex-only mode (blocking) ----
        if (reindexOnly) {
            if (!config.roots.isEmpty()) {
                log.info("Starting index with {} worker(s)", finalWorkers);
                ClawIndexer.IndexStats istats = indexer.index();
                log.info("Index complete: {}", istats);
            }
            log.info("--reindex-only flag set, exiting.");
            indexer.close();
            clawDB.close();
            return;
        }

        // ---- Stats store (hit counts + per-root last-indexed timestamps) ----
        ClawStats clawStats = new ClawStats(finalIndexDir, clawDB);

        // ---- Open searcher ----
        ClawSearcher searcher = new ClawSearcher(finalIndexDir, clawStats);

        // ---- Start HTTP server first (so UI is immediately accessible) ----
        ClawHttpServer httpServer = new ClawHttpServer(
                port, searcher, indexer, webDir, config, clawStats, clawDB, indexerFactory);
        httpServer.start();
        log.info("Claw ready. Open http://localhost:{}", port);

        // ---- Shutdown hook ----
        final ClawIndexer finalIndexer = indexer;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down...");
            httpServer.stop();
            try { searcher.close(); } catch (Exception ignored) {}
            finalIndexer.close();
            clawStats.flush();
            clawDB.close();
        }));

        // ---- Startup behaviour ----
        // Do NOT auto-index on service start.
        // Indexing is triggered only by the configured scheduler or manual actions from the UI/API.
        if (noIndex) {
            log.info("Startup auto-index is already disabled; --no-index currently has no additional effect");
        }

        Thread.currentThread().join();
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static Path resolveWebDir() {
        Path dev = Paths.get("src/main/web");
        if (Files.isDirectory(dev)) return dev;
        Path jar = Paths.get("web");
        if (Files.isDirectory(jar)) return jar;
        return Paths.get("src/main/web");
    }

    /** Read legacy claw.conf (one path per line, # comments). */
    private static List<String> loadRootsFromLegacyConf() {
        Path conf = Paths.get("claw.conf");
        if (!Files.exists(conf)) return List.of();
        List<String> roots = new ArrayList<>();
        try (BufferedReader br = Files.newBufferedReader(conf)) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) roots.add(line);
            }
        } catch (IOException e) {
            LoggerFactory.getLogger(ClawServer.class).warn("Cannot read claw.conf: {}", e.getMessage());
        }
        return roots;
    }

    private static void printHelp() {
        System.out.println("""
                Claw File Search — Java + Lucene Edition
                
                Usage: java -jar claw-search.jar [options]
                
                  --root <dir>          Root directory to index (repeatable)
                  --index-dir <dir>     Lucene index location  (default: ./claw-index)
                  --web-dir <dir>       Static web files dir   (default: ./web)
                  --port <n>            HTTP port              (default: 18080)
                  --workers <n>         Indexer threads        (default: CPU cores)
                  --doc-only            Index only document files
                  --skip-ext <exts>     Extra extensions to skip, comma-separated
                  --schedule <minutes>  Auto re-index every N minutes (0=off)
                  --no-index            Skip initial index at startup
                  --reindex-only        Index then exit (no HTTP server)
                  --help                Print this help
                
                Config is persisted in SQLite: <indexDir>/claw-state.db (kv table, key "config").
                Directories and schedule can also be managed from the web UI.
                """);
    }
}
