package com.claw.server;

import com.claw.db.ClawDB;
import com.claw.indexer.ClawIndexer;
import com.claw.model.SearchResult;
import com.claw.searcher.ClawSearcher;
import com.claw.stats.ClawStats;
import com.claw.tagger.SemanticTagger;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Embedded HTTP server.
 *
 * <p>Endpoints:
 * <ul>
 *   <li>GET  /api/search  – full-text search (params: q, page, size, ext, dir, tag, docOnly, sort, mode)</li>
 *   <li>GET  /api/browse  – directory browse</li>
 *   <li>GET  /api/tree    – directory tree facet (param: prefix)</li>
 *   <li>POST /api/index   – trigger manual re-index (body: {root?, incremental?})</li>
 *   <li>POST /api/index/delete  – delete index for a specific root (body: {root})</li>
 *   <li>POST /api/index/rebuild – full rebuild for a specific root (body: {root})</li>
 *   <li>GET  /api/status  – index stats + schedule info + last-indexed timestamps</li>
 *   <li>GET  /api/config  – read current config</li>
 *   <li>POST /api/config  – update config (dirs, schedule, docOnly)</li>
 *   <li>GET  /            – SPA frontend</li>
 * </ul>
 */
public class ClawHttpServer {

    private static final Logger log = LoggerFactory.getLogger(ClawHttpServer.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long CANCEL_WAIT_TIMEOUT_MS = 15_000L;
    private static final long FORCE_DELETE_WAIT_TIMEOUT_MS = 30_000L;


    private final int           port;
    private final Path          webRoot;
    private final ClawConfig    config;
    private final ClawStats     stats;
    private final ClawDB        db;

    private final Supplier<ClawIndexer> indexerFactory;

    private final ClawSearcher  searcher;
    private volatile ClawIndexer indexer;
    /** True while an index/delete job is running. Use compareAndSet to claim the gate. */
    private final AtomicBoolean indexing   = new AtomicBoolean(false);
    private volatile long       lastIndexMs = 0;
    private volatile long       nextIndexMs = 0;

    private HttpServer               server;
    private ScheduledExecutorService scheduler;

    public ClawHttpServer(int port,
                          ClawSearcher searcher,
                          ClawIndexer indexer,
                          Path webRoot,
                          ClawConfig config,
                          ClawStats stats,
                          ClawDB db,
                          Supplier<ClawIndexer> indexerFactory) {
        this.port           = port;
        this.searcher       = searcher;
        this.indexer        = indexer;
        this.webRoot        = webRoot;
        this.config         = config;
        this.stats          = stats;
        this.db             = db;
        this.indexerFactory = indexerFactory;
        // Restore lastIndexMs from DB so service restart shows correct "last indexed" time
        this.lastIndexMs    = db.kvGetLong("last_index_ms", 0L);
    }

    // -----------------------------------------------------------------------
    // Start / Stop
    // -----------------------------------------------------------------------

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/api/search",        this::handleSearch);
        server.createContext("/api/browse",        this::handleBrowse);
        server.createContext("/api/tree",          this::handleTree);
        server.createContext("/api/tags/semantic", this::handleSemanticTags);
        server.createContext("/api/file/read",        this::handleFileRead);
        server.createContext("/api/file/save",        this::handleFileSave);
        server.createContext("/api/file/content-flag",this::handleContentFlag);
        server.createContext("/api/file/download",    this::handleFileDownload);
        server.createContext("/api/file/oo-callback", this::handleOoCallback);
        server.createContext("/api/oo/test",          this::handleOoTest);
        server.createContext("/api/oo/editor",        this::handleOoEditor);
        server.createContext("/api/index/delete",  this::handleIndexDelete);
        server.createContext("/api/index/rebuild", this::handleIndexRebuild);
        server.createContext("/api/index/progress",this::handleIndexProgress);
        server.createContext("/api/index/cancel",  this::handleIndexCancel);
        server.createContext("/api/index/errors",  this::handleIndexErrors);
        server.createContext("/api/index/runs",    this::handleIndexRuns);
        server.createContext("/api/index/skips",   this::handleIndexSkips);
        server.createContext("/api/index",         this::handleIndex);
        server.createContext("/api/status",        this::handleStatus);
        server.createContext("/api/config",        this::handleConfig);
        server.createContext("/",                  this::handleStatic);

        server.start();
        log.info("Claw server started on http://localhost:{}", port);
        startScheduler(config.scheduleMinutes);
    }

    public void stop() {
        if (scheduler != null) scheduler.shutdownNow();
        if (server    != null) server.stop(0);
        stats.flush(); // persist stats on shutdown
    }

    /**
     * Trigger the initial index run in the background.
     * Uses the same {@code indexing} gate as every other operation,
     * so UI-initiated delete/cancel will see the correct state immediately.
     * Call this AFTER {@link #start()} so the HTTP server is already up.
     */
    public void triggerInitialIndex() {
        if (!config.roots.isEmpty()) {
            log.info("Triggering background initial index");
            runIndexInBackground(false, null, true);
        }
    }

    // -----------------------------------------------------------------------
    // Scheduler
    // -----------------------------------------------------------------------

    private synchronized void startScheduler(int intervalMinutes) {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler  = null;
            nextIndexMs = 0;
        }
        if (intervalMinutes <= 0) {
            log.info("Auto-index scheduler disabled");
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "claw-scheduler");
            t.setDaemon(true);
            return t;
        });
        long delayMs = intervalMinutes * 60_000L;
        scheduler.scheduleAtFixedRate(this::runScheduledIndex, delayMs, delayMs, TimeUnit.MILLISECONDS);
        nextIndexMs = System.currentTimeMillis() + delayMs;
        log.info("Auto-index scheduled every {} minute(s)", intervalMinutes);
    }

    private void runScheduledIndex() {
        nextIndexMs = System.currentTimeMillis() + config.scheduleMinutes * 60_000L;
        log.info("Scheduled auto-index triggered");
        runIndexInBackground(true);
    }

    // -----------------------------------------------------------------------
    // Handlers
    // -----------------------------------------------------------------------

    private void handleSearch(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        Map<String, String> p = parseQuery(ex.getRequestURI());
        try {
            SearchResult result = searcher.search(
                    p.getOrDefault("q", ""),
                    intParam(p, "page", 0),
                    intParam(p, "size", 20),
                    p.get("ext"),
                    p.get("dir"),
                    p.get("tag"),
                    p.get("semanticTag"),                        // semantic label filter
                    boolParam(p, "docOnly", false),
                    p.getOrDefault("sort", ""),
                    p.getOrDefault("sort_dir", "desc"),         // asc | desc
                    p.getOrDefault("mode", "all")   // "filename" | "content" | "all"
            );
            sendJson(ex, 200, result);
        } catch (Exception e) {
            log.error("Search error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleBrowse(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        Map<String, String> p = parseQuery(ex.getRequestURI());
        try {
            SearchResult result = searcher.browse(
                    p.getOrDefault("dir", ""),
                    intParam(p, "page", 0),
                    intParam(p, "size", 50),
                    boolParam(p, "docOnly", false)
            );
            sendJson(ex, 200, result);
        } catch (Exception e) {
            log.error("Browse error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleTree(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        Map<String, String> p = parseQuery(ex.getRequestURI());
        try {
            List<Map<String, Object>> tree = searcher.directoryTree(p.get("prefix"));
            sendJson(ex, 200, tree);
        } catch (Exception e) {
            log.error("Tree error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    /**
     * GET /api/tags/semantic
     * Returns the full set of vendor and category labels used by {@link SemanticTagger}.
     * Response: { "vendor": [...], "category": [...] }
     */
    private void handleSemanticTags(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            sendJson(ex, 200, SemanticTagger.allLabelsGrouped());
        } catch (Exception e) {
            log.error("SemanticTags error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleIndex(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        if (indexing.get()) { sendJson(ex, 409, Map.of("status", "already_running")); return; }
        if (config.roots.isEmpty()) { sendJson(ex, 400, Map.of("status", "no_roots", "message", "请先在设置中添加索引目录")); return; }

        // Optional body: {root: "...", incremental: true/false}
        String root = null;
        boolean incremental = true; // default to incremental
        try {
            byte[] body = ex.getRequestBody().readAllBytes();
            if (body.length > 0) {
                @SuppressWarnings("unchecked")
                Map<String, Object> req = JSON.readValue(body, Map.class);
                if (req.containsKey("root")) root = (String) req.get("root");
                if (req.containsKey("incremental")) incremental = Boolean.TRUE.equals(req.get("incremental"));
            }
        } catch (Exception ignored) {}

        final String targetRoot = root;
        final boolean isIncremental = incremental;
        runIndexInBackground(false, targetRoot, isIncremental);
        sendJson(ex, 202, Map.of("status", "started"));
    }

    /** Read a text file's content for online editing. GET /api/file/read?path=... */
    private void handleFileRead(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        Map<String, String> p = parseQuery(ex.getRequestURI());
        String pathStr = p.get("path");
        if (pathStr == null || pathStr.isBlank()) { sendError(ex, 400, "path is required"); return; }
        try {
            Path file = Paths.get(pathStr).toAbsolutePath().normalize();
            if (!isUnderConfiguredRoot(file)) { sendError(ex, 403, "Access denied: path is outside indexed roots"); return; }
            if (!Files.exists(file) || Files.isDirectory(file)) { sendError(ex, 404, "File not found"); return; }
            long size = Files.size(file);
            if (size > 5 * 1024 * 1024) { sendError(ex, 413, "File too large for online editing (max 5 MB)"); return; }
            // Detect charset: try UTF-8 first, fall back to ISO-8859-1 (platform-independent).
            // ISO-8859-1 is a lossless fallback—every byte 0x00-0xFF maps to a Unicode code point,
            // unlike Charset.defaultCharset() which varies by OS locale (GBK on Chinese Windows, etc.).
            String content;
            try {
                content = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.nio.charset.MalformedInputException e) {
                content = Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1);
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("path",    file.toString());
            resp.put("name",    file.getFileName().toString());
            resp.put("size",    size);
            resp.put("content", content);
            sendJson(ex, 200, resp);
        } catch (Exception e) {
            log.error("File read error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    /** Save (overwrite) a text file. POST /api/file/save  body: {path, content} */
    private void handleFileSave(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            byte[] body = ex.getRequestBody().readAllBytes();
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JSON.readValue(body, Map.class);
            String pathStr = (String) req.get("path");
            String content = (String) req.get("content");
            if (pathStr == null || pathStr.isBlank()) { sendError(ex, 400, "path is required"); return; }
            if (content == null) { sendError(ex, 400, "content is required"); return; }
            Path file = Paths.get(pathStr).toAbsolutePath().normalize();
            if (!isUnderConfiguredRoot(file)) { sendError(ex, 403, "Access denied: path is outside indexed roots"); return; }
            if (Files.isDirectory(file)) { sendError(ex, 400, "Path is a directory"); return; }
            Files.writeString(file, content, java.nio.charset.StandardCharsets.UTF_8);
            sendJson(ex, 200, Map.of("status", "ok", "path", file.toString(), "size", Files.size(file)));
        } catch (Exception e) {
            log.error("File save error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    /** Check that the given file is located under one of the configured index roots. */
    private boolean isUnderConfiguredRoot(Path file) {
        for (String root : config.roots) {
            try {
                Path rootPath = Paths.get(root).toAbsolutePath().normalize();
                if (file.startsWith(rootPath)) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    /**
     * Manage per-file content-indexing override flags.
     *
     * <ul>
     *   <li>GET  /api/file/content-flag?path=... — returns current flag for the path</li>
     *   <li>POST /api/file/content-flag          — body: {path, flag:"force"|"skip"|"none"}</li>
     * </ul>
     *
     * <p>Response: { path, flag: "force" | "skip" | "none" }
     * <ul>
     *   <li>"force" — override all rules, always index content</li>
     *   <li>"skip"  — override all rules, never index content (name-only)</li>
     *   <li>"none"  — remove any override, apply normal rules</li>
     * </ul>
     */
    private void handleContentFlag(HttpExchange ex) throws IOException {
        final String method = ex.getRequestMethod().toUpperCase();
        if ("GET".equals(method)) {
            Map<String, String> p = parseQuery(ex.getRequestURI());
            String pathStr = p.get("path");
            if (pathStr == null || pathStr.isBlank()) { sendError(ex, 400, "path is required"); return; }
            String canonical = Paths.get(pathStr).toAbsolutePath().normalize().toString().replace('\\', '/');
            String flag = "none";
            if (config.forceSkipPaths != null && config.forceSkipPaths.contains(canonical)) flag = "skip";
            else if (config.forceContentPaths != null && config.forceContentPaths.contains(canonical)) flag = "force";
            sendJson(ex, 200, Map.of("path", canonical, "flag", flag));
            return;
        }
        if ("POST".equals(method)) {
            try {
                byte[] body = ex.getRequestBody().readAllBytes();
                @SuppressWarnings("unchecked")
                Map<String, Object> req = JSON.readValue(body, Map.class);
                String pathStr = (String) req.get("path");
                String flag    = (String) req.get("flag");  // "force" | "skip" | "none"
                if (pathStr == null || pathStr.isBlank()) { sendError(ex, 400, "path is required"); return; }
                if (flag == null) flag = "none";
                String canonical = Paths.get(pathStr).toAbsolutePath().normalize().toString().replace('\\', '/');

                if (config.forceContentPaths == null) config.forceContentPaths = new java.util.LinkedHashSet<>();
                if (config.forceSkipPaths    == null) config.forceSkipPaths    = new java.util.LinkedHashSet<>();

                // Remove from both sets first, then add to the appropriate one
                config.forceContentPaths.remove(canonical);
                config.forceSkipPaths.remove(canonical);
                switch (flag) {
                    case "force" -> config.forceContentPaths.add(canonical);
                    case "skip"  -> config.forceSkipPaths.add(canonical);
                    // "none" → already removed above
                }
                config.save(db);
                sendJson(ex, 200, Map.of("path", canonical, "flag", flag, "status", "ok"));
            } catch (Exception e) {
                log.error("Content flag update error", e);
                sendError(ex, 500, e.getMessage());
            }
            return;
        }
        sendError(ex, 405, "Method Not Allowed");
    }

    /**
     * GET /api/file/download?path=...
     * OnlyOffice pulls the document from this endpoint when opening the editor.
     */
    private void handleFileDownload(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        Map<String, String> p = parseQuery(ex.getRequestURI());
        String pathStr = p.get("path");
        if (pathStr == null || pathStr.isBlank()) { sendError(ex, 400, "path is required"); return; }
        try {
            Path file = Paths.get(pathStr).toAbsolutePath().normalize();
            if (!isUnderConfiguredRoot(file)) { sendError(ex, 403, "Access denied"); return; }
            if (!Files.exists(file) || Files.isDirectory(file)) { sendError(ex, 404, "File not found"); return; }

            String fname   = file.getFileName().toString();
            String ext     = fname.contains(".") ? fname.substring(fname.lastIndexOf('.') + 1).toLowerCase() : "";
            String mime    = guessMimeForOffice(ext);
            long   size    = Files.size(file);

            // inline=1  → browser renders inline (PDF preview); default → force download
            boolean inlineMode = "1".equals(p.get("inline"));

            // RFC 5987: encode filename* with UTF-8 so non-ASCII chars (e.g. Chinese) in
            // the filename don't cause HPE_INVALID_HEADER_TOKEN in downstream HTTP parsers.
            String fnameEncoded = java.net.URLEncoder.encode(fname, StandardCharsets.UTF_8)
                                      .replace("+", "%20");
            String dispositionType = inlineMode ? "inline" : "attachment";
            String contentDisposition = dispositionType + "; filename=\""
                + fname.replaceAll("[^\\x20-\\x7E]", "_") + "\"; "
                + "filename*=UTF-8''" + fnameEncoded;
            ex.getResponseHeaders().set("Content-Type",        mime);
            ex.getResponseHeaders().set("Content-Disposition", contentDisposition);
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            ex.sendResponseHeaders(200, size);
            try (OutputStream os = ex.getResponseBody();
                 InputStream  is = Files.newInputStream(file)) {
                is.transferTo(os);
            }
        } catch (Exception e) {
            log.error("File download error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    /**
     * OnlyOffice save callback.
     * POST /api/file/oo-callback?path=...
     *
     * OnlyOffice calls this endpoint when a user saves a document.
     * Body: { "status": 2, "url": "http://onlyoffice-server/download/...", ... }
     * Status 2 = document ready for saving; status 6 = force-save.
     */
    private void handleOoCallback(HttpExchange ex) throws IOException {
        // OnlyOffice requires a JSON response {"error":0} to acknowledge
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, OPTIONS");
            ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            ex.sendResponseHeaders(200, -1);
            return;
        }
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }

        Map<String, String> qp = parseQuery(ex.getRequestURI());
        String pathStr = qp.get("path");

        try {
            byte[] body = ex.getRequestBody().readAllBytes();
            @SuppressWarnings("unchecked")
            Map<String, Object> cb = JSON.readValue(body, Map.class);

            int status = cb.containsKey("status") ? ((Number) cb.get("status")).intValue() : 0;
            log.info("OnlyOffice callback: status={} path={}", status, pathStr);

            // status 2 = ready to save; status 6 = force-save requested
            if ((status == 2 || status == 6) && pathStr != null && !pathStr.isBlank()) {
                String downloadUrl = (String) cb.get("url");
                if (downloadUrl == null || downloadUrl.isBlank()) {
                    log.warn("OnlyOffice callback: no download URL in body");
                } else {
                    Path target = Paths.get(pathStr).toAbsolutePath().normalize();
                    if (!isUnderConfiguredRoot(target)) {
                        log.warn("OnlyOffice callback: path outside configured roots: {}", pathStr);
                    } else {
                        // Download the saved file from OnlyOffice and overwrite
                        HttpURLConnection conn = (HttpURLConnection) new URL(downloadUrl).openConnection();
                        conn.setConnectTimeout(10_000);
                        conn.setReadTimeout(60_000);
                        try (InputStream in = conn.getInputStream()) {
                            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                        } finally {
                            conn.disconnect();
                        }
                        log.info("OnlyOffice: saved {} bytes to {}", Files.size(target), target);
                    }
                }
            }

            // Always respond {"error":0} so OnlyOffice doesn't retry
            byte[] resp = "{\"error\":0}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }

        } catch (Exception e) {
            log.error("OO callback error", e);
            // Still return {"error":0} to avoid endless retry from OnlyOffice
            byte[] resp = "{\"error\":0}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            ex.sendResponseHeaders(200, resp.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(resp); }
        }
    }

    /**
     * GET /api/oo/test — server-side proxy to test OnlyOffice connectivity.
     * Avoids CORS issues when the browser tries to directly fetch the OnlyOffice server.
     * Query param: url=http://localhost:8088
     */
    private void handleOoTest(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        Map<String, String> p = parseQuery(ex.getRequestURI());
        String ooUrl = p.get("url");
        if (ooUrl == null || ooUrl.isBlank()) { sendError(ex, 400, "url is required"); return; }
        ooUrl = ooUrl.trim().replaceAll("/+$", "");
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(ooUrl + "/healthcheck").openConnection();
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(5_000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            String body;
            try (InputStream is = (code < 400) ? conn.getInputStream() : conn.getErrorStream()) {
                body = is != null ? new String(is.readAllBytes(), StandardCharsets.UTF_8) : "";
            }
            conn.disconnect();
            boolean ok = code >= 200 && code < 400 && (body.trim().equalsIgnoreCase("true") || body.trim().equalsIgnoreCase("ok"));
            sendJson(ex, 200, Map.of("ok", ok, "httpCode", code, "body", body.trim()));
        } catch (Exception e) {
            sendJson(ex, 200, Map.of("ok", false, "error", e.getMessage()));
        }
    }

    /**
     * GET /api/oo/editor — serves an HTML page that initialises the OnlyOffice editor.
     * The page is served from the Claw server (http://localhost:18080) so it has a proper
     * origin instead of blob: null, which allows OnlyOffice api.js to work correctly.
     *
     * Query params: path (file path), ooUrl (OnlyOffice base URL)
     */
    private void handleOoEditor(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        Map<String, String> p = parseQuery(ex.getRequestURI());
        String filePath = p.get("path");
        String ooUrl    = p.get("ooUrl");
        // mode=edit (default) | view — view mode disables editing and omits callbackUrl
        boolean viewMode = "view".equalsIgnoreCase(p.getOrDefault("mode", "edit"));
        if (filePath == null || filePath.isBlank()) { sendError(ex, 400, "path is required"); return; }
        if (ooUrl == null || ooUrl.isBlank()) { sendError(ex, 400, "ooUrl is required"); return; }
        ooUrl = ooUrl.trim().replaceAll("/+$", "");

        Path file = Paths.get(filePath).toAbsolutePath().normalize();
        String filename = file.getFileName().toString();
        String ext = filename.contains(".") ? filename.substring(filename.lastIndexOf('.') + 1).toLowerCase() : "";
        long lastModified = 0L;
        try {
            lastModified = Files.getLastModifiedTime(file).toMillis();
        } catch (Exception ignored) {}

        // Build absolute callback/download URLs.
        // When OnlyOffice runs in Docker it cannot reach "localhost" on the host machine,
        // so the user can configure clawExternalUrl (e.g. http://192.168.1.100:18080).
        // Fall back to http://localhost:<port> if the field is blank (same-host deployment).
        String listenPort  = String.valueOf(((java.net.InetSocketAddress) ex.getLocalAddress()).getPort());
        String clawBase;
        String extUrl = (config.clawExternalUrl == null) ? "" : config.clawExternalUrl.trim().replaceAll("/+$", "");
        if (!extUrl.isEmpty()) {
            clawBase = extUrl;
        } else {
            clawBase = "http://localhost:" + listenPort;
        }
        String encodedPath = java.net.URLEncoder.encode(file.toString(), StandardCharsets.UTF_8);
        String downloadUrl = clawBase + "/api/file/download?path=" + encodedPath;
        String callbackUrl = clawBase + "/api/file/oo-callback?path=" + encodedPath;

        // OnlyOffice document.key must be a compact ASCII-safe identifier.
        // Never use raw Windows paths here: drive letters, slashes and non-ASCII chars
        // leak into the internal /doc/{key}/... session URL and can cause 400 / WS failures.
        String docKey = "oo_" + sha256Hex(file.toString() + "|" + lastModified).substring(0, 32);

        // Determine doc type
        String docType = switch (ext) {
            case "docx","doc","odt","rtf" -> "word";
            case "xlsx","xls","ods","csv" -> "cell";
            case "pptx","ppt","odp"       -> "slide";
            default -> "word";
        };

        // Build editorConfig JSON via Jackson to avoid any String.format / .formatted()
        // issues: URL-encoded paths contain % characters (e.g. %3A, %5C, %E6) that
        // String.format treats as format specifiers and throws MissingFormatArgumentException.
        Map<String, Object> permissions = new java.util.LinkedHashMap<>();
        permissions.put("edit",     !viewMode);
        permissions.put("download", true);

        Map<String, Object> document = new java.util.LinkedHashMap<>();
        document.put("fileType", ext);
        document.put("key",      docKey);
        document.put("title",    filename);
        document.put("url",      downloadUrl);
        document.put("permissions", permissions);

        Map<String, Object> customization = new java.util.LinkedHashMap<>();
        customization.put("autosave",   true);
        customization.put("forcesave",  false);
        customization.put("comments",   false);

        Map<String, Object> editorCfg = new java.util.LinkedHashMap<>();
        if (!viewMode) {
            editorCfg.put("callbackUrl", callbackUrl);
        }
        editorCfg.put("mode",        viewMode ? "view" : "edit");
        editorCfg.put("lang",        "zh-CN");
        editorCfg.put("customization", customization);

        Map<String, Object> config = new java.util.LinkedHashMap<>();
        config.put("document",     document);
        config.put("documentType", docType);
        config.put("editorConfig", editorCfg);

        String editorConfig = JSON.writeValueAsString(config);

        // Build HTML via concatenation — NOT .formatted() — because editorConfig / ooUrl
        // may contain % characters that .formatted() would interpret as format specifiers.
        String html = "<!DOCTYPE html>\n"
            + "<html><head><meta charset=\"UTF-8\">\n"
            + "<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden}</style>\n"
            + "</head><body>\n"
            + "<div id=\"editor\" style=\"width:100%;height:100vh\"></div>\n"
            + "<script src=\"" + ooUrl + "/web-apps/apps/api/documents/api.js\"></script>\n"
            + "<script>\n"
            + "var docEditor = new DocsAPI.DocEditor('editor', " + editorConfig + ");\n"
            + "</script>\n"
            + "</body></html>\n";

        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    /** MIME types for Office documents. */
    private static String guessMimeForOffice(String ext) {
        return switch (ext) {
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "doc"  -> "application/msword";
            case "xls"  -> "application/vnd.ms-excel";
            case "ppt"  -> "application/vnd.ms-powerpoint";
            case "odt"  -> "application/vnd.oasis.opendocument.text";
            case "ods"  -> "application/vnd.oasis.opendocument.spreadsheet";
            case "odp"  -> "application/vnd.oasis.opendocument.presentation";
            case "pdf"  -> "application/pdf";
            default     -> "application/octet-stream";
        };
    }

    /**
     * POST /api/index/delete
     * body: { "root": "...", "force": false }
     *
     * <p>Async: returns 202 immediately, then the frontend polls /api/index/progress.
     *
     * <p>If another index/delete job is active:
     * <ul>
     *   <li>Without {@code "force":true} → returns 409 with {@code canForce:true} so the UI can offer
     *       a "cancel and delete" button.</li>
     *   <li>With {@code "force":true} → requests cancellation of the running job, returns 202 immediately,
     *       then a background thread waits for it to stop (up to 30 s) and proceeds with the delete.</li>
     * </ul>
     */
    private void handleIndexDelete(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            byte[] body = ex.getRequestBody().readAllBytes();
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JSON.readValue(body, Map.class);
            String root  = (String)  req.get("root");
            boolean force = Boolean.TRUE.equals(req.get("force"));
            if (root == null || root.isBlank()) { sendError(ex, 400, "root is required"); return; }

            final String rootFinal = root.trim();
            final String rootLabel = Paths.get(rootFinal).getFileName() != null
                    ? Paths.get(rootFinal).getFileName().toString() : rootFinal;
            ClawIndexer.IndexProgress prog = indexer.getProgress();

            if (indexing.get()) {
                if (!force) {
                    sendJson(ex, 409, Map.of(
                            "status",   "already_running",
                            "canForce", true,
                            "message",  "当前有索引任务正在运行，可以先终止再删除"));
                    return;
                }

                log.info("Force-delete requested for {}; cancelling current index job", rootFinal);
                prog.operation = "delete";
                prog.active = true;
                prog.phase = "DELETING";
                prog.cancelRequested = true;
                prog.statusText = "正在终止当前索引任务，待其释放锁后删除目录索引";
                prog.walked = 0;
                prog.indexed = 0;
                prog.skipped = 0;
                prog.failed = 0;
                prog.deleted = 0;
                prog.currentFile = rootLabel;
                prog.startMs = System.currentTimeMillis();
                prog.endMs = 0;
                indexer.cancel();

                Thread.ofVirtual().start(() -> {
                    if (!waitForIndexStop(FORCE_DELETE_WAIT_TIMEOUT_MS)) {
                        log.error("Force-delete: index job did not finish within {} ms for {}", FORCE_DELETE_WAIT_TIMEOUT_MS, rootFinal);
                        markProgressError(indexer.getProgress(), "终止索引超时，索引线程仍未释放；请检查日志中的卡住文件");
                        return;
                    }
                    if (!indexing.compareAndSet(false, true)) {
                        log.warn("Force-delete: gate was re-claimed by another job for {}", rootFinal);
                        markProgressError(indexer.getProgress(), "终止后删除失败：有新的任务抢先启动，请稍后重试");
                        return;
                    }
                    try {
                        ClawIndexer.IndexProgress p2 = indexer.getProgress();
                        p2.operation = "delete";
                        p2.active = true;
                        p2.phase = "DELETING";
                        p2.cancelRequested = false;
                        p2.statusText = "索引已终止，正在删除目录索引";
                        p2.currentFile = rootLabel;
                        p2.startMs = System.currentTimeMillis();
                        p2.endMs = 0;

                        Path rootPath = Paths.get(rootFinal);
                        long deleted = indexer.deleteRoot(rootPath, 30);
                        searcher.refresh();
                        stats.setLastIndexed(rootFinal, 0L);
                        stats.flush();
                        // Record this delete in index_runs so /api/status returns phase=DELETE
                        long finishMs2 = System.currentTimeMillis();
                        db.insertDeleteRun("[\"" + rootFinal.replace("\\", "\\\\") + "\"]",
                                deleted, p2.startMs, finishMs2);
                        db.kvPut("last_index_stats", null);   // clear stale kv snapshot
                        log.info("Force-delete finished: removed {} docs from {}", deleted, rootFinal);
                    } catch (ClawIndexer.LockTimeoutException e) {
                        log.error("Force-delete lock timeout for {}: {}", rootFinal, e.getMessage());
                        markProgressError(indexer.getProgress(), "删除索引时等待写锁超时，请稍后重试");
                    } catch (Exception e) {
                        log.error("Force-delete error for {}: {}", rootFinal, e.getMessage(), e);
                        markProgressError(indexer.getProgress(), "删除索引失败：" + e.getMessage());
                    } finally {
                        indexing.set(false);
                    }
                });
                sendJson(ex, 202, Map.of("status", "started", "root", rootFinal, "force", true));
                return;
            }

            if (!indexing.compareAndSet(false, true)) {
                sendJson(ex, 409, Map.of("status", "already_running", "canForce", true,
                        "message", "当前有索引任务正在运行，可以先终止再删除"));
                return;
            }

            prog.operation = "delete";
            prog.cancelRequested = false;
            prog.statusText = "正在删除目录索引";
            prog.active = true;
            prog.phase = "DELETING";
            prog.walked = 0;
            prog.indexed = 0;
            prog.skipped = 0;
            prog.failed = 0;
            prog.deleted = 0;
            prog.currentFile = rootLabel;
            prog.startMs = System.currentTimeMillis();
            prog.endMs = 0;

            Thread.ofVirtual().start(() -> {
                long startMs = System.currentTimeMillis();
                try {
                    Path rootPath = Paths.get(rootFinal);
                    long deleted = indexer.deleteRoot(rootPath, 60);
                    searcher.refresh();
                    stats.setLastIndexed(rootFinal, 0L);
                    stats.flush();
                    // Record this delete in index_runs so /api/status returns phase=DELETE
                    // and the frontend can clear stale last-index statistics.
                    long finishMs = System.currentTimeMillis();
                    db.insertDeleteRun("[\"" + rootFinal.replace("\\", "\\\\") + "\"]",
                            deleted, startMs, finishMs);
                    db.kvPut("last_index_stats", null);   // clear stale kv snapshot
                    log.info("Index delete finished: removed {} docs from {}", deleted, rootFinal);
                } catch (ClawIndexer.LockTimeoutException e) {
                    log.error("Index delete lock timeout for {}: {}", rootFinal, e.getMessage());
                    markProgressError(indexer.getProgress(), "删除索引时等待写锁超时，请稍后再试");
                } catch (Exception e) {
                    log.error("Index delete error for {}: {}", rootFinal, e.getMessage(), e);
                    markProgressError(indexer.getProgress(), "删除索引失败：" + e.getMessage());
                } finally {
                    indexing.set(false);
                }
            });
            sendJson(ex, 202, Map.of("status", "started", "root", rootFinal));
        } catch (Exception e) {
            indexing.set(false);
            log.error("Index delete request error", e);
            sendError(ex, 500, e.getMessage());
        }
    }


    /** Full rebuild of index for a specific root directory. */
    private void handleIndexRebuild(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        if (indexing.get()) { sendJson(ex, 409, Map.of("status", "already_running")); return; }
        try {
            byte[] body = ex.getRequestBody().readAllBytes();
            @SuppressWarnings("unchecked")
            Map<String, Object> req = JSON.readValue(body, Map.class);
            String root = (String) req.get("root");
            if (root == null || root.isBlank()) { sendError(ex, 400, "root is required"); return; }
            runIndexInBackground(false, root, false); // force full rebuild for this root
            sendJson(ex, 202, Map.of("status", "started", "root", root));
        } catch (Exception e) {
            log.error("Index rebuild error", e);
            sendError(ex, 500, e.getMessage());
        }
    }

    private void handleStatus(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("totalDocs",       searcher.totalDocs());
            status.put("indexing",        indexing.get());
            status.put("lastIndexMs",     lastIndexMs);
            status.put("nextIndexMs",     nextIndexMs);
            status.put("scheduleMinutes", config.scheduleMinutes);
            status.put("roots",           config.roots);
            status.put("lastIndexed",     stats.getLastIndexed()); // per-root timestamps from SQLite
            status.put("lastIndexStats",  stats.getLastIndexStats()); // last run counts from SQLite (may be null)
            // Embed live progress when indexing is active (or just finished)
            status.put("progress",        indexer.getProgress().toMap());
            // Recent index run history from SQLite (last 50 runs)
            status.put("indexRunHistory", db.getRecentIndexRuns(50));
            sendJson(ex, 200, status);
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    /** GET /api/index/progress — lightweight endpoint returning only the live progress snapshot. */
    private void handleIndexProgress(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            // Include the authoritative `indexing` gate so the frontend can distinguish
            // "progress.active just hasn't been set yet" from "truly idle".
            java.util.Map<String, Object> snap = new java.util.LinkedHashMap<>(indexer.getProgress().toMap());
            snap.put("indexingGate", indexing.get());
            sendJson(ex, 200, snap);
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    /**
     * GET /api/index/errors — query per-file indexing error log from SQLite.
     *
     * <p>Query params:
     * <ul>
     *   <li>{@code from}      — epoch-ms start (0 = no lower bound)</li>
     *   <li>{@code to}        — epoch-ms end (0 = no upper bound)</li>
     *   <li>{@code runId}     — filter by index run id (0 = all)</li>
     *   <li>{@code errorType} — filter by error type: "parse" | "index" | "access" (omit = all)</li>
     *   <li>{@code limit}     — max rows (default 200, max 500)</li>
     *   <li>{@code offset}    — pagination offset (default 0)</li>
     * </ul>
     *
     * <p>DELETE /api/index/errors — clear all error records.
     */
    private void handleIndexErrors(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod().toUpperCase();
        if ("DELETE".equals(method)) {
            try {
                db.clearIndexErrors();
                sendJson(ex, 200, Map.of("status", "ok", "message", "所有索引错误记录已清除"));
            } catch (Exception e) {
                sendError(ex, 500, e.getMessage());
            }
            return;
        }
        if (!"GET".equals(method)) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            Map<String, String> p = parseQuery(ex.getRequestURI());
            long fromMs    = longParam(p, "from",      0L);
            long toMs      = longParam(p, "to",        0L);
            long runId     = longParam(p, "runId",     0L);
            String errType = p.getOrDefault("errorType", "").trim();
            int  limit     = Math.min(intParam(p, "limit", 500), 500);
            int  offset    = intParam(p, "offset", 0);

            List<Map<String, Object>> errors = db.queryIndexErrors(
                    fromMs, toMs, runId, errType.isBlank() ? null : errType, limit, offset);
            long total = db.countIndexErrors(fromMs, toMs, runId, errType.isBlank() ? null : errType);

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("total",  total);
            resp.put("offset", offset);
            resp.put("limit",  limit);
            resp.put("errors", errors);
            sendJson(ex, 200, resp);
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    /**
     * DELETE /api/index/runs?id={runId} — delete a single index run record and its
     * associated error/skip records from SQLite.
     *
     * <p>Query params:
     * <ul>
     *   <li>{@code id} — the {@code index_runs.id} to delete (required)</li>
     * </ul>
     */
    private void handleIndexRuns(HttpExchange ex) throws IOException {
        if (!"DELETE".equals(ex.getRequestMethod().toUpperCase())) {
            sendError(ex, 405, "Method Not Allowed");
            return;
        }
        try {
            Map<String, String> p = parseQuery(ex.getRequestURI());
            long runId = longParam(p, "id", 0L);
            if (runId <= 0) {
                sendError(ex, 400, "Missing or invalid parameter: id");
                return;
            }
            boolean deleted = db.deleteIndexRun(runId);
            if (deleted) {
                sendJson(ex, 200, Map.of("status", "ok", "id", runId));
            } else {
                sendError(ex, 404, "Run not found: " + runId);
            }
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    /**
     * GET /api/index/skips — query per-file skip log from SQLite.
     *
     * <p>Query params:
     * <ul>
     *   <li>{@code type}   — filter by skip_type: "tooLarge" | "type" | "hidden" | "unchanged" (omit for all)</li>
     *   <li>{@code runId}  — filter by index run id (0 = all)</li>
     *   <li>{@code limit}  — max rows (default 200, max 500)</li>
     *   <li>{@code offset} — pagination offset (default 0)</li>
     * </ul>
     *
     * <p>DELETE /api/index/skips — clear all skip records.
     */
    private void handleIndexSkips(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod().toUpperCase();
        if ("DELETE".equals(method)) {
            try {
                db.clearIndexSkips();
                sendJson(ex, 200, Map.of("status", "ok", "message", "所有跳过记录已清除"));
            } catch (Exception e) {
                sendError(ex, 500, e.getMessage());
            }
            return;
        }
        if (!"GET".equals(method)) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            Map<String, String> p = parseQuery(ex.getRequestURI());
            String type   = p.getOrDefault("type", "").trim();
            long   runId  = longParam(p, "runId", 0L);
            int    limit  = Math.min(intParam(p, "limit", 200), 500);
            int    offset = intParam(p, "offset", 0);

            Map<String, Object> result = db.getIndexSkips(
                type.isBlank() ? null : type, runId, limit, offset);
            sendJson(ex, 200, result);
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    /** POST /api/index/cancel — request cancellation of the currently running index job. */
    private void handleIndexCancel(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) { sendError(ex, 405, "Method Not Allowed"); return; }
        try {
            if (!indexing.get()) {
                sendJson(ex, 200, Map.of("status", "not_running"));
                return;
            }
            ClawIndexer.IndexProgress progress = indexer.getProgress();
            if ("delete".equals(progress.operation)) {
                sendJson(ex, 409, Map.of(
                        "status", "not_cancellable",
                        "phase", progress.phase,
                        "active", progress.active,
                        "statusText", progress.statusText == null || progress.statusText.isBlank()
                                ? "当前正在执行删除索引操作，不支持再次终止"
                                : progress.statusText
                ));
                return;
            }
            progress.cancelRequested = true;
            progress.statusText = "已发送终止信号，正在等待当前任务安全退出";
            indexer.cancel();
            sendJson(ex, 200, Map.of(
                    "status", "cancel_requested",
                    "phase", progress.phase,
                    "active", true,
                    "timeoutMs", CANCEL_WAIT_TIMEOUT_MS,
                    "statusText", progress.statusText
            ));
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }


    private void handleConfig(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod().toUpperCase();

        if ("GET".equals(method)) {
            sendJson(ex, 200, buildConfigResponse());
            return;
        }

        if ("POST".equals(method)) {
            try {
                byte[] body = ex.getRequestBody().readAllBytes();
                @SuppressWarnings("unchecked")
                Map<String, Object> req = JSON.readValue(body, Map.class);

                boolean changed         = false;
                boolean scheduleChanged = false;

                if (req.containsKey("roots")) {
                    @SuppressWarnings("unchecked")
                    List<String> newRoots = (List<String>) req.get("roots");
                    config.roots = new ArrayList<>(
                            newRoots.stream()
                                    .filter(r -> r != null && !r.isBlank())
                                    .map(String::trim)
                                    .distinct()
                                    .toList());
                    changed = true;
                }
                if (req.containsKey("docOnly")) {
                    config.docOnly = Boolean.TRUE.equals(req.get("docOnly"));
                    changed = true;
                }
                if (req.containsKey("scheduleMinutes")) {
                    int mins = ((Number) req.get("scheduleMinutes")).intValue();
                    if (mins != config.scheduleMinutes) {
                        config.scheduleMinutes = Math.max(0, mins);
                        scheduleChanged = true;
                    }
                    changed = true;
                }

                if (req.containsKey("onlyofficeUrl")) {
                    String ooUrl = (String) req.get("onlyofficeUrl");
                    config.onlyofficeUrl = ooUrl == null ? "" : ooUrl.trim();
                    changed = true;
                }

                if (req.containsKey("clawExternalUrl")) {
                    String extUrl = (String) req.get("clawExternalUrl");
                    config.clawExternalUrl = extUrl == null ? "" : extUrl.trim();
                    changed = true;
                }

                if (changed) {
                    config.save(db);
                    // Update roots on existing indexer — do NOT create a new one
                    // (creating a new ClawIndexer would try to open a second IndexWriter,
                    //  causing LockObtainFailedException)
                    indexer.updateRoots(config.rootPaths());
                }
                if (scheduleChanged) startScheduler(config.scheduleMinutes);

                sendJson(ex, 200, buildConfigResponse());
            } catch (Exception e) {
                log.error("Config update error", e);
                sendError(ex, 400, e.getMessage());
            }
            return;
        }

        if ("OPTIONS".equals(method)) {
            ex.getResponseHeaders().set("Access-Control-Allow-Origin",  "*");
            ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            ex.sendResponseHeaders(204, -1);
            return;
        }

        sendError(ex, 405, "Method Not Allowed");
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if ("/".equals(path) || path.isEmpty()) path = "/index.html";
        Path file = webRoot.resolve(path.substring(1)).normalize();
        if (!file.startsWith(webRoot) || !Files.isRegularFile(file)) {
            file = webRoot.resolve("index.html");
        }
        if (!Files.isRegularFile(file)) { sendError(ex, 404, "Not Found"); return; }
        String mime = guessMime(file.getFileName().toString());
        byte[] body = Files.readAllBytes(file);
        ex.getResponseHeaders().set("Content-Type",   mime);
        ex.getResponseHeaders().set("Cache-Control",  "no-cache");
        ex.sendResponseHeaders(200, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    // -----------------------------------------------------------------------
    private void runIndexInBackground(boolean fromScheduler) {
        runIndexInBackground(fromScheduler, null, true);
    }

    /**
     * @param fromScheduler  true if triggered by scheduler
     * @param targetRoot     null = all roots; non-null = specific root only
     * @param incremental    true = incremental, false = full rebuild
     */
    private void runIndexInBackground(boolean fromScheduler, String targetRoot, boolean incremental) {
        if (!indexing.compareAndSet(false, true)) return; // gate: only one job at a time
        Thread.ofVirtual().start(() -> {
            // Insert an index_run record immediately so it's visible during the run
            long runStartMs = System.currentTimeMillis();
            long runId = -1L;
            try {
                // Sync per-file content overrides from config before every run
                indexer.updateOverridePaths(config.forceContentPaths, config.forceSkipPaths);
                List<java.nio.file.Path> roots;
                if (targetRoot != null && !targetRoot.isBlank()) {
                    java.nio.file.Path rp = java.nio.file.Paths.get(targetRoot.trim());
                    if (!java.nio.file.Files.isDirectory(rp)) {
                        log.warn("Target root does not exist: {}", targetRoot);
                        markProgressError(indexer.getProgress(), "目标目录不存在，无法开始索引");
                        return; // indexing released in finally
                    }
                    roots = List.of(rp);
                } else {
                    roots = config.rootPaths();
                }

                // Build roots JSON for DB record
                String rootsJson = JSON.writeValueAsString(
                        roots.stream().map(java.nio.file.Path::toString).toList());

                // Insert run record (phase=RUNNING)
                String trigger = fromScheduler ? "scheduler" : "manual";
                runId = db.insertIndexRun(trigger, rootsJson, incremental, runStartMs);

                // Pass DB + runId to the indexer so it can record per-file error details
                indexer.setErrorDb(db, runId);

                log.info("{} re-index started (incremental={}) roots: {}",
                        fromScheduler ? "Scheduled" : "Manual", incremental, roots);
                ClawIndexer.IndexStats s = indexer.index(roots, incremental);
                if (indexer.isCancelRequested()) {
                    log.info("Re-index cancelled before completion: {}", s);
                    if (runId > 0) {
                        ClawIndexer.IndexProgress p = indexer.getProgress();
                        db.updateIndexRun(runId, "CANCELLED",
                                p.walked, p.indexed, p.skipped, p.failed, p.deleted,
                                p.skipTooLarge, p.skipType, p.skipHidden, p.skipUnchanged, p.skipAccessError,
                                p.failedParse, p.failedIndex, System.currentTimeMillis());
                    }
                    return;
                }
                searcher.refresh();
                long now = System.currentTimeMillis();
                lastIndexMs = now;
                db.kvPutLong("last_index_ms", now); // persist so restart sees it

                // Record per-root timestamps
                for (java.nio.file.Path rp : roots) {
                    stats.setLastIndexed(rp.toString(), now);
                }

                // Update the index_run record with final statistics
                ClawIndexer.IndexProgress progress = indexer.getProgress();
                if (runId > 0) {
                    db.updateIndexRun(runId, "DONE",
                            progress.walked, progress.indexed, progress.skipped,
                            progress.failed, progress.deleted,
                            progress.skipTooLarge, progress.skipType, progress.skipHidden,
                            progress.skipUnchanged, progress.skipAccessError,
                            progress.failedParse, progress.failedIndex, now);
                }

                // Also maintain the legacy kv snapshot for backward compat
                Map<String, Object> snap = new LinkedHashMap<>();
                snap.put("time",       now);
                snap.put("walked",     progress.walked);
                snap.put("indexed",    progress.indexed);
                snap.put("skipped",    progress.skipped);
                snap.put("failed",     progress.failed);
                snap.put("deleted",    progress.deleted);
                if (progress.toMap().get("skipDetail") instanceof Map<?,?> sd) snap.put("skipDetail", sd);
                if (progress.toMap().get("failDetail") instanceof Map<?,?> fd) snap.put("failDetail", fd);
                stats.setLastIndexStats(snap);
                stats.flush();

                progress.cancelRequested = false;
                progress.statusText = "索引已完成并已刷新搜索器";
                log.info("Re-index finished: {}", s);
            } catch (InterruptedException e) {
                if (indexer.isCancelRequested()) {
                    Thread.currentThread().interrupt();
                    log.info("Background re-index thread interrupted after cancellation request");
                    if (runId > 0) {
                        ClawIndexer.IndexProgress p = indexer.getProgress();
                        db.updateIndexRun(runId, "CANCELLED",
                                p.walked, p.indexed, p.skipped, p.failed, p.deleted,
                                p.skipTooLarge, p.skipType, p.skipHidden, p.skipUnchanged, p.skipAccessError,
                                p.failedParse, p.failedIndex, System.currentTimeMillis());
                    }
                } else {
                    log.error("Re-index interrupted unexpectedly", e);
                    markProgressError(indexer.getProgress(), "后台索引线程被意外中断");
                    if (runId > 0) {
                        db.updateIndexRun(runId, "ERROR", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                                System.currentTimeMillis());
                    }
                }
            } catch (Exception e) {
                log.error("Re-index failed", e);
                markProgressError(indexer.getProgress(), "索引失败：" + e.getMessage());
                if (runId > 0) {
                    ClawIndexer.IndexProgress p = indexer.getProgress();
                    db.updateIndexRun(runId, "ERROR",
                            p.walked, p.indexed, p.skipped, p.failed, p.deleted,
                            p.skipTooLarge, p.skipType, p.skipHidden, p.skipUnchanged, p.skipAccessError,
                            p.failedParse, p.failedIndex, System.currentTimeMillis());
                }
            } finally {
                indexer.setErrorDb(null, 0L); // clear DB reference after run
                indexing.set(false); // always release
            }
        });
    }



    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static void markProgressError(ClawIndexer.IndexProgress progress, String message) {
        progress.phase = "ERROR";
        progress.active = false;
        progress.cancelRequested = false;
        progress.statusText = message;
        progress.endMs = System.currentTimeMillis();
        progress.currentFile = "";
    }

    private boolean waitForIndexStop(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (indexing.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !indexing.get();
    }

    private Map<String, Object> buildConfigResponse() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("roots",             config.roots);
        m.put("docOnly",           config.docOnly);
        m.put("scheduleMinutes",   config.scheduleMinutes);
        m.put("onlyofficeUrl",     config.onlyofficeUrl   == null ? "" : config.onlyofficeUrl);
        m.put("clawExternalUrl",   config.clawExternalUrl == null ? "" : config.clawExternalUrl);
        m.put("forceContentPaths", config.forceContentPaths != null
                ? new ArrayList<>(config.forceContentPaths) : List.of());
        m.put("forceSkipPaths",    config.forceSkipPaths != null
                ? new ArrayList<>(config.forceSkipPaths)    : List.of());
        return m;
    }

    private void sendJson(HttpExchange ex, int code, Object obj) throws IOException {
        byte[] body = JSON.writeValueAsBytes(obj);
        ex.getResponseHeaders().set("Content-Type",              "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(body); }
    }

    private void sendError(HttpExchange ex, int code, String msg) throws IOException {
        sendJson(ex, code, Map.of("error", msg == null ? "" : msg));
    }

    private static Map<String, String> parseQuery(URI uri) {
        Map<String, String> map = new HashMap<>();
        String q = uri.getRawQuery();
        if (q == null || q.isBlank()) return map;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            String key = URLDecoder.decode(pair.substring(0, eq),  StandardCharsets.UTF_8);
            String val = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            map.put(key, val);
        }
        return map;
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 unavailable", e);
        }
    }

    private static int intParam(Map<String, String> p, String key, int def) {
        try { return Integer.parseInt(p.getOrDefault(key, String.valueOf(def))); }
        catch (NumberFormatException e) { return def; }
    }

    private static long longParam(Map<String, String> p, String key, long def) {
        try { return Long.parseLong(p.getOrDefault(key, String.valueOf(def))); }
        catch (NumberFormatException e) { return def; }
    }

    private static boolean boolParam(Map<String, String> p, String key, boolean def) {
        String v = p.get(key);
        if (v == null) return def;
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    private static String guessMime(String filename) {
        if (filename.endsWith(".html")) return "text/html; charset=utf-8";
        if (filename.endsWith(".js"))   return "application/javascript; charset=utf-8";
        if (filename.endsWith(".css"))  return "text/css; charset=utf-8";
        if (filename.endsWith(".json")) return "application/json; charset=utf-8";
        if (filename.endsWith(".svg"))  return "image/svg+xml";
        if (filename.endsWith(".png"))  return "image/png";
        if (filename.endsWith(".ico"))  return "image/x-icon";
        return "application/octet-stream";
    }
}
