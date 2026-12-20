package io.github.jnesew.comicviewer.archive;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;

import io.github.jnesew.comicviewer.model.ComicMetadata;
import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.document.DocumentInfo;
import io.github.jnesew.comicviewer.document.DocumentPageIndex;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.SeriesMetadata;
import io.github.jnesew.comicviewer.util.CacheKey;
import io.github.jnesew.comicviewer.util.InputLimits;
import io.github.jnesew.comicviewer.util.InputLimits.LimitExceededException;
import io.github.jnesew.comicviewer.util.NaturalOrder;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Random-access CBZ or image-page EPUB session with progressive background indexing. */
public final class ComicArchive implements ComicDocument {
    private final Uri uri;
    private final String key;
    private final String title;
    private final long documentSize;
    private final long documentModified;
    private final ArchiveEntries zipFile;
    private final ParcelFileDescriptor descriptor;
    private final File cachedArchive;
    private final List<String> pageNames;
    private final String coverName;
    private final boolean rightToLeft;
    private final SeriesMetadata seriesMetadata;
    private final ComicMetadata metadata;
    private final DocumentPageIndex pageIndex;
    private volatile boolean indexComplete;
    private volatile boolean closed;

    private ComicArchive(
            Uri uri,
            DocumentInfo document,
            ArchiveEntries zipFile,
            ParcelFileDescriptor descriptor,
            File cachedArchive,
            List<String> pageNames,
            String coverName,
            boolean rightToLeft,
            SeriesMetadata seriesMetadata,
            String parsedTitle,
            ComicMetadata metadata,
            DocumentPageIndex pageIndex,
            boolean indexComplete) {
        this.metadata = metadata;
        this.uri = uri;
        this.key = uri.toString();
        this.title = parsedTitle == null || parsedTitle.trim().isEmpty()
                ? document.title : parsedTitle.trim();
        this.documentSize = document.size;
        this.documentModified = document.modified;
        this.zipFile = zipFile;
        this.descriptor = descriptor;
        this.cachedArchive = cachedArchive;
        this.pageNames = Collections.unmodifiableList(new ArrayList<>(pageNames));
        this.coverName = coverName == null || coverName.isEmpty() ? pageNames.get(0) : coverName;
        this.rightToLeft = rightToLeft;
        this.seriesMetadata = seriesMetadata == null ? SeriesMetadata.EMPTY : seriesMetadata;
        this.pageIndex = pageIndex;
        this.indexComplete = indexComplete;
    }

    public static ComicArchive open(
            Context context,
            Uri uri,
            DocumentInfo document,
            boolean epubExpected,
            int preferredPage,
            List<PageInfo> cachedPages,
            long cachedDocumentSize,
            long cachedDocumentModified,
            ProgressCallback callback) throws IOException {
        var resolver = context.getContentResolver();
        update(callback, context.getString(R.string.reader_opening_named, document.title));

        ParcelFileDescriptor descriptor = null;
        File cachedArchive = null;
        ArchiveEntries zipFile = null;
        try {
            InputLimits.validateDocumentSize(document.size);
            descriptor = resolver.openFileDescriptor(uri, "r");
            if (descriptor != null) {
                long descriptorSize = descriptor.getStatSize();
                InputLimits.validateDocumentSize(descriptorSize);
                boolean compareCopy = !epubExpected && callback != null && callback.copyArchiveForComparison();
                if (callback != null) callback.checkpoint("descriptor_ready");
                if (!epubExpected && !compareCopy && descriptorSize > 0) {
                    DescriptorZip.Reader reader = positionedReader(descriptor, descriptorSize,
                            context.getString(R.string.error_archive_changed));
                    if (reader != null) {
                        DescriptorZip direct = new DescriptorZip(reader, descriptorSize);
                        // ZIPs without an EPUB suffix may still be EPUBs. Leave those to EpubParser.
                        if (direct.getEntry("META-INF/container.xml") == null) {
                            zipFile = direct;
                        } else direct.close();
                    }
                }
                if (zipFile == null && !compareCopy && descriptorSize >= 0) {
                    try {
                        zipFile = new ArchiveEntries.Platform(new ZipFile("/proc/self/fd/" + descriptor.getFd()));
                    } catch (IOException ignored) {
                        // A read grant need not permit reopening the descriptor by path.
                    }
                }
                if (zipFile == null) {
                    descriptor.close();
                    descriptor = null;
                }
            }

            if (zipFile == null) {
                if (callback != null) callback.checkpoint("copy_start");
                update(callback, context.getString(R.string.reader_preparing_archive));
                File archiveCache = new File(context.getCacheDir(), "archive_sessions");
                if (!archiveCache.exists() && !archiveCache.mkdirs()) {
                    throw new IOException(context.getString(R.string.error_archive_cache_create));
                }
                cachedArchive = new File(archiveCache, CacheKey.digest(uri.toString()) + ".zip");
                try (InputStream source = resolver.openInputStream(uri)) {
                    if (source == null) {
                        throw new IOException(context.getString(R.string.error_document_unreadable));
                    }
                    InputLimits.copyAtomically(
                            source, cachedArchive, InputLimits.MAX_DOCUMENT_BYTES,
                            InputLimits.Reason.DOCUMENT_BYTES,
                            context.getString(R.string.error_archive_cache_replace),
                            context.getString(R.string.error_archive_cache_finish));
                }
                if (callback != null) callback.checkpoint("copy_ready");
                zipFile = new ArchiveEntries.Platform(new ZipFile(cachedArchive));
            }
            if (callback != null) {
                callback.checkpoint("zip_ready");
                callback.archiveAccess(cachedArchive != null ? "copy" :
                        zipFile instanceof DescriptorZip ? "direct" : "platform",
                        cachedArchive == null ? 0L : cachedArchive.length());
            }
            ZipFile platform = zipFile instanceof ArchiveEntries.Platform source ? source.file() : null;
            boolean isEpub = platform != null && EpubParser.looksLikeEpub(platform);
            if (isEpub || epubExpected) InputLimits.validateArchive(platform);

            ArrayList<String> names;
            String coverName;
            String parsedTitle = "";
            boolean rightToLeft = false;
            SeriesMetadata seriesMetadata = SeriesMetadata.EMPTY;
            ComicMetadata metadata = ComicMetadata.EMPTY;
            if (epubExpected && !isEpub) {
                throw new IOException(context.getString(R.string.error_invalid_epub));
            }
            if (isEpub) {
                try {
                    EpubParser.Result epub = EpubParser.parse(platform);
                    names = new ArrayList<>(epub.pageNames);
                    coverName = epub.coverName;
                    parsedTitle = epub.title;
                    rightToLeft = epub.rightToLeft;
                    seriesMetadata = new SeriesMetadata(epub.seriesName, epub.seriesNumber);
                } catch (EpubParser.EpubException exception) {
                    throw epubError(context, exception);
                }
            } else {
                CbzDirectory directory = scanCbz(zipFile, callback);
                names = directory.pages();
                metadata = ComicInfoParser.parseEntry(zipFile, directory.metadata());
                seriesMetadata = metadata.series;
                parsedTitle = metadata.title;
                rightToLeft = metadata.manga == ComicMetadata.Manga.RIGHT_TO_LEFT;
                coverName = names.isEmpty() ? "" : names.get(metadata.coverPage(names.size()));
            }
            if (callback != null) callback.checkpoint("metadata_ready");
            if (names.isEmpty()) throw new IOException(context.getString(R.string.error_no_pages));

            boolean cacheValid = fingerprintMatches(
                    document, cachedDocumentSize, cachedDocumentModified) &&
                    cachedIndexMatches(cachedPages, names);
            DocumentPageIndex pageIndex;
            if (cacheValid) {
                pageIndex = DocumentPageIndex.cached(cachedPages);
            } else {
                int target = clamp(preferredPage, 0, names.size() - 1);
                PageInfo targetInfo = decodePageInfo(
                        context, zipFile, names.get(target));
                pageIndex = DocumentPageIndex.provisional(names.size(), target, targetInfo,
                        i -> new PageInfo(names.get(i), targetInfo.width, targetInfo.height, false));
            }
            if (zipFile instanceof DescriptorZip direct) direct.verifySource();
            update(callback, context.getString(R.string.reader_ready));
            return new ComicArchive(uri, document, zipFile, descriptor, cachedArchive,
                    names, coverName, rightToLeft, seriesMetadata, parsedTitle, metadata,
                    pageIndex, cacheValid);
        } catch (LimitExceededException exception) {
            closeQuietly(zipFile, descriptor);
            deleteQuietly(cachedArchive);
            throw limitError(context, exception);
        } catch (ZipException exception) {
            closeQuietly(zipFile, descriptor);
            deleteQuietly(cachedArchive);
            throw new IOException(context.getString(
                    epubExpected ? R.string.error_invalid_epub : R.string.error_invalid_archive),
                    exception);
        } catch (IOException | RuntimeException exception) {
            closeQuietly(zipFile, descriptor);
            deleteQuietly(cachedArchive);
            if (exception instanceof IOException ioException) throw ioException;
            throw new IOException(context.getString(R.string.error_open_generic), exception);
        }
    }

    @Override
    public void buildPageIndex(
            Context context, ProgressCallback progress, IndexCallback callback) throws IOException {
        if (Thread.currentThread().isInterrupted() || callback.isCancelled()) return;
        if (indexComplete) {
            if (zipFile instanceof DescriptorZip direct) direct.verifySource();
            callback.onComplete(snapshotPages());
            return;
        }
        IOException failure = null;
        for (int index = 0; index < count(); index++) {
            if (Thread.currentThread().isInterrupted() || callback.isCancelled()) return;
            ensureOpen();
            if (!pageIndex.indexed(index)) {
                try {
                    PageInfo decoded = decodePageInfo(context, zipFile, pageNames.get(index));
                    pageIndex.publish(index, decoded);
                } catch (IOException | RuntimeException exception) {
                    if (Thread.currentThread().isInterrupted() || callback.isCancelled() || closed) return;
                    // A broken image can be skipped. A stale archive invalidates the entire index.
                    if (zipFile instanceof DescriptorZip direct) direct.checkOpen();
                    if (failure == null) failure = exception instanceof IOException io ? io
                            : new IOException("Android could not inspect this page.", exception);
                }
            }
            pageIndex.reportProgress(index, context, progress, callback);
        }
        if (Thread.currentThread().isInterrupted() || callback.isCancelled()) return;
        if (failure != null) throw failure;
        if (zipFile instanceof DescriptorZip direct) direct.verifySource();
        indexComplete = true;
        callback.onComplete(snapshotPages());
    }

    @Override
    public Uri uri() {
        return uri;
    }

    @Override
    public String key() {
        return key;
    }

    @Override
    public String title() {
        return title;
    }

    @Override
    public long documentSize() {
        return documentSize;
    }

    @Override
    public long documentModified() {
        return documentModified;
    }

    @Override
    public int count() {
        return pageIndex.size();
    }

    @Override
    public int indexedPages() {
        return pageIndex.indexedCount();
    }

    @Override
    public boolean isIndexComplete() {
        return indexComplete;
    }

    @Override
    public boolean suggestedRightToLeft() {
        return rightToLeft;
    }

    @Override
    public ComicMetadata metadata() { return metadata; }

    @Override
    public SeriesMetadata seriesMetadata() {
        return seriesMetadata;
    }

    @Override
    public List<PageInfo> pages() {
        return pageIndex.view();
    }

    @Override
    public List<PageInfo> snapshotPages() {
        return pageIndex.snapshot();
    }

    @Override
    public PageInfo page(int index) {
        return pageIndex.get(index);
    }

    @Override
    public synchronized InputStream openPage(int index) throws IOException {
        ensureOpen();
        ZipEntry entry = zipFile.getEntry(pageNames.get(index));
        if (entry == null) throw new IOException("Page entry is missing.");
        InputLimits.validatePageEntry(entry);
        return new BufferedInputStream(InputLimits.bounded(
                zipFile.getInputStream(entry), InputLimits.MAX_PAGE_BYTES,
                InputLimits.Reason.PAGE_BYTES), 128 * 1024);
    }

    @Override
    public synchronized void extractPage(int index, File destination) throws IOException {
        extractEntry(pageNames.get(index), destination);
    }

    @Override
    public synchronized void extractCover(File destination) throws IOException {
        extractEntry(coverName, destination);
    }

    private void extractEntry(String entryName, File destination) throws IOException {
        ensureOpen();
        ZipEntry entry = zipFile.getEntry(entryName);
        if (entry == null) throw new IOException("Page entry is missing.");
        InputLimits.validatePageEntry(entry);
        try (InputStream source = new BufferedInputStream(
                zipFile.getInputStream(entry), 128 * 1024)) {
            InputLimits.copyAtomically(
                    source, destination, InputLimits.MAX_PAGE_BYTES,
                    InputLimits.Reason.PAGE_BYTES,
                    "Could not refresh the page cache.",
                    "Could not finish caching a page.");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        closeQuietly(zipFile, descriptor);
        deleteQuietly(cachedArchive);
    }

    private synchronized void ensureOpen() throws IOException {
        if (closed) throw new IOException("The archive has been closed.");
    }

    private static PageInfo decodePageInfo(Context context, ArchiveEntries zipFile, String name)
            throws IOException {
        ZipEntry entry = zipFile.getEntry(name);
        if (entry == null) throw new IOException(context.getString(R.string.error_page_missing));
        InputLimits.validatePageEntry(entry);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream stream = new BufferedInputStream(InputLimits.bounded(
                zipFile.getInputStream(entry), InputLimits.MAX_PAGE_BYTES,
                InputLimits.Reason.PAGE_BYTES), 64 * 1024)) {
            BitmapFactory.decodeStream(stream, null, options);
        }
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            throw new IOException(context.getString(R.string.error_decode_image, name));
        }
        InputLimits.validateImageDimensions(options.outWidth, options.outHeight);
        return new PageInfo(name, options.outWidth, options.outHeight);
    }

    record CbzDirectory(ArrayList<String> pages, ZipEntry metadata) { }

    static CbzDirectory scanCbz(ArchiveEntries zipFile, ProgressCallback callback) throws IOException {
        InputLimits.ArchiveBudget budget = new InputLimits.ArchiveBudget();
        ArrayList<String> names = new ArrayList<>();
        ZipEntry metadata = null;
        boolean ordered = true;
        Enumeration<? extends ZipEntry> entries = zipFile.entries();
        while (entries.hasMoreElements()) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            ZipEntry entry = entries.nextElement();
            budget.include(entry);
            if (entry.isDirectory()) continue;
            if (metadata == null && ComicInfoParser.isMetadata(entry)) metadata = entry;
            String name = entry.getName();
            if (name.startsWith("__MACOSX/") || name.startsWith("._", name.lastIndexOf('/') + 1)) continue;
            int dot = name.lastIndexOf('.');
            if (dot < 0 || name.length() - dot > 5) continue;
            switch (name.substring(dot).toLowerCase(Locale.ROOT)) {
                case ".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp" -> { }
                default -> { continue; }
            }
            InputLimits.validatePageEntry(entry);
            InputLimits.validatePageCount(names.size() + 1);
            if (ordered && !names.isEmpty()) {
                ordered = NaturalOrder.INSTANCE.compare(names.get(names.size() - 1), name) <= 0;
            }
            names.add(name);
        }
        if (callback != null) callback.checkpoint("entries_listed");
        if (!ordered) names.sort(NaturalOrder.INSTANCE);
        if (callback != null) callback.checkpoint("pages_sorted");
        return new CbzDirectory(names, metadata);
    }

    private static boolean cachedIndexMatches(List<PageInfo> cached, List<String> names) {
        if (cached == null || cached.size() != names.size() || cached.isEmpty()) return false;
        for (int index = 0; index < names.size(); index++) {
            PageInfo page = cached.get(index);
            if (!names.get(index).equals(page.name)) return false;
            try {
                InputLimits.validateImageDimensions(page.width, page.height);
            } catch (LimitExceededException exception) {
                return false;
            }
        }
        return true;
    }

    private static boolean fingerprintMatches(DocumentInfo current, long oldSize, long oldModified) {
        if (current.size >= 0L && oldSize >= 0L && current.size != oldSize) return false;
        return current.modified < 0L || oldModified < 0L || current.modified == oldModified;
    }

    private static IOException epubError(Context context, EpubParser.EpubException exception) {
        int message = switch (exception.code) {
            case UNSUPPORTED_LAYOUT -> R.string.error_epub_unsupported_layout;
            case UNSAFE_RESOURCE -> R.string.error_epub_unsafe_resource;
            case ENCRYPTED -> R.string.error_epub_encrypted;
            case NO_PAGES -> R.string.error_epub_no_pages;
            default -> R.string.error_invalid_epub;
        };
        return new IOException(context.getString(message), exception);
    }

    private static IOException limitError(Context context, LimitExceededException exception) {
        int message = switch (exception.reason) {
            case PAGE_COUNT -> R.string.error_too_many_pages;
            case PAGE_BYTES, IMAGE_DIMENSIONS -> R.string.error_page_too_large;
            default -> R.string.error_document_too_large;
        };
        return new IOException(context.getString(message), exception);
    }

    private static void update(ProgressCallback callback, String message) {
        if (callback != null) callback.update(message);
    }

    /** Only a failed capability probe can switch paths. Never retry a rejected ZIP. */
    private static DescriptorZip.Reader positionedReader(ParcelFileDescriptor descriptor, long size,
            String changedMessage) throws IOException {
        java.io.FileDescriptor fd = descriptor.getFileDescriptor();
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
        StructStat initial;
        try {
            initial = Os.fstat(fd);
            if (initial.st_size != size) throw new IOException(changedMessage);
            if (Os.pread(fd, new byte[1], 0, 1, size - 1) != 1) return null;
        } catch (ErrnoException unavailable) {
            return null;
        }
        return new DescriptorZip.Reader() {
            @Override public int read(long position, byte[] bytes, int offset, int count) throws IOException {
                try {
                    return Os.pread(fd, bytes, offset, count, position);
                } catch (ErrnoException error) {
                    throw new IOException(error);
                }
            }

            @Override public void verifyUnchanged() throws IOException {
                try {
                    StructStat current = Os.fstat(fd);
                    if (current.st_size != size || current.st_mtime != initial.st_mtime ||
                            (Build.VERSION.SDK_INT >= 27 && !current.st_mtim.equals(initial.st_mtim))) {
                        throw new IOException(changedMessage);
                    }
                } catch (ErrnoException error) {
                    throw new IOException(error);
                }
            }
        };
    }

    private static void closeQuietly(ArchiveEntries zipFile, ParcelFileDescriptor descriptor) {
        try {
            if (zipFile != null) zipFile.close();
        } catch (IOException ignored) {
        }
        try {
            if (descriptor != null) descriptor.close();
        } catch (IOException ignored) {
        }
    }

    private static void deleteQuietly(File file) {
        if (file != null && file.exists()) file.delete();
    }

    private static int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }
}
