package io.github.jnesew.comicviewer.archive;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Page and metadata access shared by the platform and descriptor readers. */
interface ArchiveEntries extends Closeable {
    Enumeration<? extends ZipEntry> entries();
    ZipEntry getEntry(String name);
    InputStream getInputStream(ZipEntry entry) throws IOException;

    record Platform(ZipFile file) implements ArchiveEntries {
        @Override public Enumeration<? extends ZipEntry> entries() { return file.entries(); }
        @Override public ZipEntry getEntry(String name) { return file.getEntry(name); }
        @Override public InputStream getInputStream(ZipEntry entry) throws IOException {
            return file.getInputStream(entry);
        }
        @Override public void close() throws IOException { file.close(); }
    }
}
