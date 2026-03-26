package com.claw.server;

import com.claw.db.ClawDB;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Persistent application configuration stored in the SQLite {@code kv} table
 * (key {@code "config"}, value = JSON).
 *
 * <p>On first startup the config is migrated automatically from the legacy
 * {@code claw-config.json} file if it exists, so existing deployments keep
 * their settings without manual intervention.
 *
 * <p>Fields:
 * <ul>
 *   <li>{@code roots}             – list of root directories to index</li>
 *   <li>{@code docOnly}           – whether to index document files only</li>
 *   <li>{@code scheduleMinutes}   – auto re-index interval in minutes (0 = disabled)</li>
 *   <li>{@code onlyofficeUrl}     – OnlyOffice Document Server URL</li>
 *   <li>{@code clawExternalUrl}   – external URL for OnlyOffice callbacks</li>
 *   <li>{@code forceContentPaths} – paths forced to have content extracted</li>
 *   <li>{@code forceSkipPaths}    – paths forced to skip content extraction</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ClawConfig {

    private static final Logger log = LoggerFactory.getLogger(ClawConfig.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Legacy config file name — used only for one-time migration on first startup. */
    private static final String LEGACY_CONFIG_FILE = "claw-config.json";

    // ---- Fields (public for Jackson) ----
    public List<String> roots           = new ArrayList<>();
    public boolean      docOnly         = false;
    public int          scheduleMinutes = 0;   // 0 = disabled
    /** OnlyOffice Document Server URL, e.g. http://localhost:8088 */
    public String       onlyofficeUrl   = "";
    /**
     * External base URL at which this server is reachable by OnlyOffice Document Server.
     * Required when OnlyOffice runs inside Docker: set to the host machine's LAN IP,
     * e.g. {@code http://192.168.1.100:18080}.
     * Leave empty to fall back to {@code http://localhost:<port>}.
     */
    public String       clawExternalUrl = "";

    /**
     * Paths that are <b>forced to have content indexed</b>, regardless of size limits or
     * other auto-skip rules.  Each entry is a canonical absolute path (forward slashes).
     */
    public Set<String> forceContentPaths = new LinkedHashSet<>();

    /**
     * Paths that are <b>forced to skip content extraction</b> unconditionally.
     * The file is still indexed as filename-only, but text extraction is never attempted.
     * Takes precedence over {@code forceContentPaths} when both are set for the same file.
     */
    public Set<String> forceSkipPaths = new LinkedHashSet<>();

    // ---- Transient: kept only to locate the legacy JSON file during migration ----
    private transient Path indexDir;

    // -----------------------------------------------------------------------
    // Factory
    // -----------------------------------------------------------------------

    /**
     * Load config from the SQLite {@code kv} table via the provided {@link ClawDB}.
     *
     * <p>Migration: if no config exists in the DB yet but a legacy
     * {@code claw-config.json} is present in {@code indexDir}, it is read once,
     * saved to the DB, and the JSON file is renamed to {@code claw-config.json.bak}
     * so subsequent restarts use the DB exclusively.
     *
     * @param db       open ClawDB instance (must already be initialised)
     * @param indexDir the application's index directory (used only for migration)
     */
    public static ClawConfig load(ClawDB db, Path indexDir) {
        ClawConfig cfg = null;

        // 1. Try loading from DB
        String json = db.loadConfig();
        if (json != null && !json.isBlank()) {
            try {
                cfg = JSON.readValue(json, ClawConfig.class);
                log.info("Config loaded from SQLite kv[config]");
            } catch (IOException e) {
                log.warn("Config JSON parse error in DB, using defaults: {}", e.getMessage());
            }
        }

        // 2. No DB config yet — attempt one-time migration from legacy JSON file
        if (cfg == null) {
            cfg = migrateFromLegacyJson(db, indexDir);
        }

        // 3. Still nothing — start with defaults and persist immediately
        if (cfg == null) {
            cfg = new ClawConfig();
            log.info("No existing config found, using defaults");
            cfg.indexDir = indexDir;
            cfg.save(db);
        } else {
            cfg.indexDir = indexDir;
        }

        return cfg;
    }

    /**
     * Attempt to read the legacy {@code claw-config.json} file and migrate it
     * into the DB.  Returns the migrated config, or {@code null} if the file
     * does not exist or cannot be parsed.
     */
    private static ClawConfig migrateFromLegacyJson(ClawDB db, Path indexDir) {
        Path legacyFile = indexDir.resolve(LEGACY_CONFIG_FILE);
        if (!Files.exists(legacyFile)) return null;
        try {
            ClawConfig cfg = JSON.readValue(legacyFile.toFile(), ClawConfig.class);
            cfg.indexDir = indexDir;
            cfg.save(db);
            log.info("Migrated config from {} to SQLite kv[config]", legacyFile);
            // Rename the old file so it is no longer picked up on next start
            Path backup = indexDir.resolve(LEGACY_CONFIG_FILE + ".bak");
            try {
                Files.move(legacyFile, backup, StandardCopyOption.REPLACE_EXISTING);
                log.info("Legacy config file renamed to {}", backup.getFileName());
            } catch (IOException mv) {
                log.warn("Could not rename legacy config file: {}", mv.getMessage());
            }
            return cfg;
        } catch (IOException e) {
            log.warn("Could not read legacy config file {}: {}", legacyFile, e.getMessage());
            return null;
        }
    }

    // -----------------------------------------------------------------------
    // Persistence
    // -----------------------------------------------------------------------

    /**
     * Persist the current config to the SQLite {@code kv} table.
     *
     * @param db open ClawDB instance
     */
    public synchronized void save(ClawDB db) {
        try {
            String json = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(this);
            db.saveConfig(json);
        } catch (IOException e) {
            log.error("Failed to serialise config: {}", e.getMessage());
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** Convert roots list to Path list, skipping invalid entries. */
    public List<Path> rootPaths() {
        List<Path> list = new ArrayList<>();
        for (String r : roots) {
            if (r != null && !r.isBlank()) {
                Path p = Paths.get(r.trim());
                if (Files.isDirectory(p)) {
                    list.add(p);
                } else {
                    log.warn("Root directory not found, skipping: {}", r);
                }
            }
        }
        return list;
    }

    @Override
    public String toString() {
        return "ClawConfig{roots=" + roots + ", docOnly=" + docOnly
                + ", scheduleMinutes=" + scheduleMinutes + "}";
    }
}
