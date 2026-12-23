package com.javforge.app.model;

import java.io.File;

/** 文件列表里的一项 */
public class FileEntry {

    public final File file;
    public final String name;
    public final boolean isDir;
    public final long size;
    public final long lastModified;

    public FileEntry(File file) {
        this.file = file;
        this.name = file.getName();
        this.isDir = file.isDirectory();
        this.size = isDir ? 0L : file.length();
        this.lastModified = file.lastModified();
    }
}
