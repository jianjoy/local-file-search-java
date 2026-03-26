package com.claw.model;

/**
 * Represents a single file entry in the Lucene index.
 */
public class FileDoc {

    /** Absolute path of the file */
    public final String path;

    /** File name (last segment) */
    public final String name;

    /** File extension (lower-case, no dot), e.g. "pdf", "txt" */
    public final String ext;

    /** File size in bytes */
    public final long size;

    /** Last-modified epoch millis */
    public final long mtime;

    /** Extracted text content (may be empty for binary files) */
    public final String content;

    /** Parent directory path */
    public final String dir;

    public FileDoc(String path, String name, String ext, long size, long mtime,
                   String content, String dir) {
        this.path    = path;
        this.name    = name;
        this.ext     = ext;
        this.size    = size;
        this.mtime   = mtime;
        this.content = content;
        this.dir     = dir;
    }
}
