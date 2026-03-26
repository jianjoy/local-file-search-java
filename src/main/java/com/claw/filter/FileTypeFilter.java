package com.claw.filter;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * Defines which file extensions are considered "documents" (text-searchable content).
 *
 * <p>In "doc-only" mode, only files whose extension is in {@link #DOC_EXTENSIONS}
 * are indexed / searched.
 *
 * <p>In the default mode ALL files are indexed:
 * <ul>
 *   <li>Document files ({@link #DOC_EXTENSIONS}) — full content extracted + indexed</li>
 *   <li>Other files ({@link #BINARY_EXTENSIONS} and unknown) — only the file <em>name</em>
 *       is indexed (no content extraction), so they still appear in filename searches.</li>
 * </ul>
 *
 * <p>The only files <em>completely</em> excluded even in full mode are those in
 * {@link #ALWAYS_SKIP_EXTENSIONS} (lock files, temp files, OS metadata etc.).
 *
 * <p>Users can also pass a custom exclusion set at runtime to exclude additional
 * extensions (e.g. large media files on a per-deployment basis).
 */
public final class FileTypeFilter {

    // -----------------------------------------------------------------------
    // Document extensions – files we WANT to index
    // -----------------------------------------------------------------------
    public static final Set<String> DOC_EXTENSIONS;
    static {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        // Plain text
        s.add("txt"); s.add("log"); s.add("md"); s.add("markdown");
        s.add("rst"); s.add("adoc"); s.add("asciidoc"); s.add("tex");
        s.add("csv"); s.add("tsv");
        // Code / config
        s.add("java"); s.add("kt"); s.add("scala");
        s.add("py"); s.add("rb"); s.add("php");
        s.add("js"); s.add("ts"); s.add("jsx"); s.add("tsx");
        s.add("html"); s.add("htm"); s.add("xml"); s.add("xhtml");
        s.add("css"); s.add("scss"); s.add("less");
        s.add("json"); s.add("yaml"); s.add("yml"); s.add("toml");
        s.add("ini"); s.add("conf"); s.add("cfg"); s.add("properties");
        s.add("env"); s.add("sh"); s.add("bash"); s.add("zsh");
        s.add("bat"); s.add("cmd"); s.add("ps1");
        s.add("c"); s.add("cpp"); s.add("cc"); s.add("h"); s.add("hpp");
        s.add("cs"); s.add("go"); s.add("rs"); s.add("swift");
        s.add("r"); s.add("m"); s.add("sql"); s.add("graphql");
        s.add("proto"); s.add("thrift"); s.add("avsc");
        s.add("gradle"); s.add("groovy"); s.add("clj");
        s.add("lua"); s.add("perl"); s.add("pl");
        s.add("dart"); s.add("elm"); s.add("ex"); s.add("exs");
        s.add("vue"); s.add("svelte"); s.add("dockerfile");
        s.add("makefile"); s.add("cmake");
        // Office / document formats (content extracted by Tika)
        s.add("pdf");
        s.add("doc"); s.add("docx");
        s.add("xls"); s.add("xlsx");
        s.add("ppt"); s.add("pptx");
        s.add("odt"); s.add("ods"); s.add("odp");
        s.add("rtf"); s.add("epub");
        DOC_EXTENSIONS = Collections.unmodifiableSet(s);
    }

    // -----------------------------------------------------------------------
    // Non-document (binary / archive / executable) extensions to SKIP
    // -----------------------------------------------------------------------
    public static final Set<String> BINARY_EXTENSIONS;
    static {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        // Executables / libraries
        s.add("exe"); s.add("dll"); s.add("so"); s.add("dylib");
        s.add("sys"); s.add("drv"); s.add("com"); s.add("msi");
        s.add("deb"); s.add("rpm"); s.add("apk"); s.add("ipa");
        s.add("app"); s.add("dmg"); s.add("pkg");
        // Archives
        s.add("zip"); s.add("tar"); s.add("gz"); s.add("bz2");
        s.add("xz"); s.add("7z"); s.add("rar"); s.add("lz4");
        s.add("zst"); s.add("cab"); s.add("iso"); s.add("img");
        s.add("whl"); s.add("jar"); s.add("war"); s.add("ear");
        s.add("tgz"); s.add("tbz2");
        // Images
        s.add("jpg"); s.add("jpeg"); s.add("png"); s.add("gif");
        s.add("bmp"); s.add("ico"); s.add("svg"); s.add("webp");
        s.add("tiff"); s.add("tif"); s.add("psd"); s.add("ai");
        s.add("raw"); s.add("cr2"); s.add("nef"); s.add("heic");
        // Audio / video
        s.add("mp3"); s.add("wav"); s.add("flac"); s.add("aac");
        s.add("ogg"); s.add("m4a"); s.add("wma");
        s.add("mp4"); s.add("mkv"); s.add("avi"); s.add("mov");
        s.add("wmv"); s.add("flv"); s.add("webm"); s.add("m4v");
        // Database / compiled
        s.add("db"); s.add("sqlite"); s.add("mdb"); s.add("accdb");
        s.add("class"); s.add("pyc"); s.add("pyo"); s.add("o");
        s.add("obj"); s.add("pdb"); s.add("lib"); s.add("a");
        // Fonts
        s.add("ttf"); s.add("otf"); s.add("woff"); s.add("woff2"); s.add("eot");
        BINARY_EXTENSIONS = Collections.unmodifiableSet(s);
    }

    // -----------------------------------------------------------------------
    // Plain-text extensions – read directly as UTF-8 (no Tika needed)
    // -----------------------------------------------------------------------
    /**
     * Extensions that are pure text files and can be read directly as UTF-8
     * without involving Tika.  Direct reads are faster, avoid Tika's MIME
     * detection overhead, and are more reliable for common code/data files.
     *
     * <p>Note: these extensions are also members of {@link #DOC_EXTENSIONS};
     * the separate set is kept for fast lookup.
     */
    public static final Set<String> PLAIN_TEXT_EXTENSIONS;
    static {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        // Plain text / markup
        s.add("txt"); s.add("log"); s.add("md"); s.add("markdown");
        s.add("rst"); s.add("adoc"); s.add("asciidoc"); s.add("tex");
        s.add("csv"); s.add("tsv");
        // Code / scripting
        s.add("java"); s.add("kt"); s.add("scala");
        s.add("py"); s.add("rb"); s.add("php");
        s.add("js"); s.add("ts"); s.add("jsx"); s.add("tsx");
        s.add("html"); s.add("htm"); s.add("xml"); s.add("xhtml");
        s.add("css"); s.add("scss"); s.add("less");
        s.add("json"); s.add("yaml"); s.add("yml"); s.add("toml");
        s.add("ini"); s.add("conf"); s.add("cfg"); s.add("properties");
        s.add("env"); s.add("sh"); s.add("bash"); s.add("zsh");
        s.add("bat"); s.add("cmd"); s.add("ps1");
        s.add("c"); s.add("cpp"); s.add("cc"); s.add("h"); s.add("hpp");
        s.add("cs"); s.add("go"); s.add("rs"); s.add("swift");
        s.add("r"); s.add("m");
        // Database / query
        s.add("sql"); s.add("graphql");
        // Interface definition / serialization
        s.add("proto"); s.add("thrift"); s.add("avsc");
        // Build / scripting
        s.add("gradle"); s.add("groovy"); s.add("clj");
        s.add("lua"); s.add("perl"); s.add("pl");
        s.add("dart"); s.add("elm"); s.add("ex"); s.add("exs");
        s.add("vue"); s.add("svelte");
        s.add("makefile"); s.add("cmake");
        s.add("dockerfile");
        PLAIN_TEXT_EXTENSIONS = Collections.unmodifiableSet(s);
    }

    // -----------------------------------------------------------------------
    // Extensions to ALWAYS skip (OS metadata, lock files, temp files …)
    // These are never indexed even in full mode.
    // -----------------------------------------------------------------------
    public static final Set<String> ALWAYS_SKIP_EXTENSIONS;
    static {
        Set<String> s = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        // OS / editor temp / lock
        s.add("tmp"); s.add("temp"); s.add("bak"); s.add("swp"); s.add("swo");
        s.add("lock"); s.add("lck");
        // Thumbnails / caches
        s.add("thumbs"); s.add("ds_store");
        ALWAYS_SKIP_EXTENSIONS = Collections.unmodifiableSet(s);
    }

    private FileTypeFilter() {}

    /**
     * Returns the extension (lower-case, no dot) of the given filename.
     * Returns "" if there is no extension.
     */
    public static String extOf(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) return "";
        return filename.substring(dot + 1).toLowerCase();
    }

    /**
     * Returns {@code true} if the file should be indexed (at minimum as filename-only).
     *
     * <p>In doc-only mode, only {@link #DOC_EXTENSIONS} pass.
     * In full mode, every file passes EXCEPT those in {@link #ALWAYS_SKIP_EXTENSIONS}
     * and any caller-supplied extra-skip set.
     *
     * @param filename  file name (not full path)
     * @param docOnly   if true, only DOC_EXTENSIONS pass
     * @param extraSkip additional extensions to skip (may be null)
     */
    public static boolean shouldIndex(String filename, boolean docOnly,
                                      Set<String> extraSkip) {
        String ext = extOf(filename);
        if (ALWAYS_SKIP_EXTENSIONS.contains(ext)) return false;
        if (extraSkip != null && extraSkip.contains(ext)) return false;
        if (docOnly) {
            return DOC_EXTENSIONS.contains(ext);
        }
        // Full mode: all files pass (binary files are indexed as filename-only)
        return true;
    }

    /**
     * Convenience overload with no extra exclusions.
     */
    public static boolean shouldIndex(String filename, boolean docOnly) {
        return shouldIndex(filename, docOnly, null);
    }

    /**
     * Returns {@code true} if Tika should try to extract text content from this file.
     * We skip content extraction for binary/media files — they are still indexed
     * but only by their filename.
     */
    public static boolean shouldExtractContent(String ext) {
        return DOC_EXTENSIONS.contains(ext);
    }

    /**
     * Returns {@code true} if the file is in a known binary/non-text category and
     * should therefore be indexed as <em>filename-only</em> (no content extraction).
     * This is the complement of {@link #shouldExtractContent}.
     */
    public static boolean isNameOnlyIndex(String ext) {
        return !DOC_EXTENSIONS.contains(ext);
    }

    /**
     * Returns {@code true} if the file can be read as plain UTF-8 text directly,
     * without invoking Tika.  This is faster and more reliable for well-known
     * code / config / data file types.
     */
    public static boolean isPlainText(String ext) {
        return PLAIN_TEXT_EXTENSIONS.contains(ext);
    }
}
