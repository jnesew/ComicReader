package io.github.jnesew.comicviewer.library;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import io.github.jnesew.comicviewer.document.ImageFolderDocument;
import io.github.jnesew.comicviewer.data.CoverStore;
import io.github.jnesew.comicviewer.data.ContentFingerprint;
import io.github.jnesew.comicviewer.data.LibraryDatabase;
import io.github.jnesew.comicviewer.data.LibraryFolderScanner;
import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.document.ComicDocumentFactory;
import io.github.jnesew.comicviewer.document.DocumentInfo;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.model.SeriesMetadata;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import android.content.Context;

/** Owns import/backfill tasks and their temporary documents. Reader indexing only shares job claims. */
public final class LibraryImportCoordinator implements AutoCloseable {
    private static final long MAX_MANUAL_FINGERPRINT_BYTES = 128L * 1024L * 1024L;
    public interface Listener {
        default void onItemImported() { onLibraryChanged(); }
        void onLibraryChanged();
        void onImportFinished(int count);
    }
    private final Context context;
    private final LibraryDatabase database;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;
    private Listener listener;
    private final Set<String> libraryJobs = Collections.synchronizedSet(new java.util.HashSet<>());
    private final ExecutorService libraryWorker = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "comic-library-worker");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    public LibraryImportCoordinator(Context context, LibraryDatabase database, Listener listener) {
        this.context = context.getApplicationContext();
        this.database = database;
        this.listener = listener;
    }
    public boolean claimJob(String key) { return libraryJobs.add(key); }
    public void releaseJob(String key) { libraryJobs.remove(key); }
    public boolean isProcessing(String key) { return libraryJobs.contains(key); }
    private void notifyChanged() {
        if (!destroyed && listener != null) listener.onLibraryChanged();
    }
    @Override public void close() {
        destroyed = true;
        listener = null;
        mainHandler.removeCallbacksAndMessages(null);
        libraryWorker.shutdownNow();
    }
    public void awaitStopped() throws InterruptedException {
        libraryWorker.awaitTermination(Long.MAX_VALUE, java.util.concurrent.TimeUnit.NANOSECONDS);
    }
    public void importComics(List<Uri> uris) {
        libraryWorker.execute(() -> {
            int imported = 0;
            for (Uri uri : uris) {
                if (destroyed || Thread.currentThread().isInterrupted()) break;
                if (processLibraryItem(uri, true, null, true)) imported++;
            }
            int count = imported;
            mainHandler.post(() -> {
                if (destroyed) return;
                notifyChanged();
                if (listener != null) listener.onImportFinished(count);
            });
        });
    }

    public void startCoverBackfill() {
        libraryWorker.execute(() -> {
            for (ReadingProgress item : database.coversNeedingBackfill(200)) {
                if (destroyed || Thread.currentThread().isInterrupted()) return;
                processLibraryItem(Uri.parse(item.uri), false, null, false, item);
            }
        });
    }

    public void startMetadataBackfill() {
        libraryWorker.execute(() -> {
            for (ReadingProgress item : database.metadataNeedingBackfill(500)) {
                if (destroyed || Thread.currentThread().isInterrupted()) return;
                String key = item.uri;
                if (!libraryJobs.add(key)) continue;
                try {
                    Uri uri = Uri.parse(key);
                    DocumentInfo document = ComicDocumentFactory.describe(context, uri);
                    List<PageInfo> cachedPages = item.indexComplete
                            ? database.pageIndex(key) : Collections.emptyList();
                    try (ComicDocument opened = ComicDocumentFactory.open(
                            context, uri, document, item.page, cachedPages,
                            item.documentSize, item.documentModified, null)) {
                        database.updateTitle(key, opened.title());
                        applySeriesMetadata(opened, null);
                    }
                } catch (IOException | RuntimeException error) {
                    database.markMetadataFailed(key);
                } finally {
                    libraryJobs.remove(key);
                }
            }
            mainHandler.post(() -> {
                if (!destroyed) notifyChanged();
            });
        });
    }

    /** Hash a few legacy imports per launch without delaying library presentation. */
    public void startFingerprintBackfill() {
        libraryWorker.execute(() -> {
            long remainingBytes = MAX_MANUAL_FINGERPRINT_BYTES;
            int remainingFiles = 4;
            long generation = database.captureVerificationGeneration();
            for (ReadingProgress item : database.manualFingerprintBackfill(16)) {
                if (destroyed || Thread.currentThread().isInterrupted()) return;
                if (remainingFiles == 0 || item.documentSize > remainingBytes) continue;
                if (!libraryJobs.add(item.uri)) continue;
                remainingFiles--;
                remainingBytes -= item.documentSize;
                try {
                    Uri uri = Uri.parse(item.uri);
                    DocumentInfo current = ComicDocumentFactory.describe(context, uri);
                    if (current.size != item.documentSize ||
                            current.modified != item.documentModified) continue;
                    String sample = ContentFingerprint.sample(context, uri, current.size);
                    if (!item.sampleSignature.isEmpty() &&
                            !item.sampleSignature.equals(sample)) continue;
                    String full = ContentFingerprint.full(context, uri, MAX_MANUAL_FINGERPRINT_BYTES);
                    if (!sample.equals(ContentFingerprint.sample(context, uri, current.size)) ||
                            destroyed || Thread.currentThread().isInterrupted()) continue;
                    DocumentInfo after = ComicDocumentFactory.describe(context, uri);
                    if (after.size == current.size && after.modified == current.modified) {
                        database.retainManualFingerprint(item, generation, sample, full);
                    }
                } catch (IOException | RuntimeException ignored) {
                    // Missing grants and short-lived providers leave the existing entry intact.
                } finally {
                    libraryJobs.remove(item.uri);
                }
            }
        });
    }

    boolean processLibraryItem(
            Uri uri,
            boolean buildFullIndex,
            LibraryFolderScanner.Entry sourceEntry,
            boolean manualImport) {
        return processLibraryItem(uri, buildFullIndex, sourceEntry, manualImport, null);
    }

    private boolean processLibraryItem(
            Uri uri, boolean buildFullIndex, LibraryFolderScanner.Entry sourceEntry,
            boolean manualImport, ReadingProgress backfill) {
        String key = uri.toString();
        if (!libraryJobs.add(key)) return false;
        try {
            DocumentInfo document = ComicDocumentFactory.describe(context, uri);
            String sample = manualImport
                    ? sampleContent(uri, document.size) : "";
            String full = manualImport ? fingerprintImport(uri, document.size, sample) : "";
            ReadingProgress item = database.get(key);
            if (backfill != null && !samePendingCover(backfill, item)) return false;
            boolean verifyPreviousContent = manualImport &&
                    !android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(document.mimeType);
            boolean contentChanged = LibraryDatabase.mustRefreshImportedContent(
                    item, document.size, document.modified, sample, full, verifyPreviousContent);
            List<PageInfo> cachedPages = item.indexComplete && !contentChanged
                    ? database.pageIndex(key) : Collections.emptyList();
            if (destroyed || Thread.currentThread().isInterrupted()) return false;
            try (ComicDocument opened = ComicDocumentFactory.open(
                    context, uri, document, item.page, cachedPages,
                    item.documentSize, item.documentModified, null)) {
                boolean buildIndex = buildFullIndex && !opened.isIndexComplete();
                if (buildIndex) {
                    opened.buildPageIndex(context, null, new ComicDocument.IndexCallback() {
                        @Override public boolean isCancelled() { return destroyed; }
                        @Override public void onProgress(int indexedPages, int count) { }
                        @Override public void onPagesUpdated() { }
                        @Override public void onComplete(List<PageInfo> pages) { }
                    });
                }
                if (destroyed || Thread.currentThread().isInterrupted()) return false;
                boolean needsCover = contentChanged || !CoverStore.exists(item.coverPath) ||
                        opened.metadata().coverPage(opened.count()) != 0;
                try (CoverStore.Candidate cover = needsCover ? CoverStore.prepare(context, opened) : null) {
                    boolean imageFolder = opened instanceof ImageFolderDocument;
                    var db = database.getWritableDatabase();
                    String oldCover;
                    boolean detached;
                    db.beginTransaction();
                    try {
                        if (destroyed || Thread.currentThread().isInterrupted()) return false;
                        ReadingProgress current = database.get(key);
                        if (backfill != null && !samePendingCover(backfill, current)) return false;
                        oldCover = current.coverPath;
                        ReadingProgress imported = database.ensureImported(key, opened.title(),
                                document.size, document.modified, sample, full, verifyPreviousContent);
                        detached = !oldCover.equals(imported.coverPath);
                        if (manualImport) {
                            database.markManualSource(key);
                            if (opened instanceof ImageFolderDocument folder) {
                                database.reconcileImageFolder(folder);
                            }
                        }
                        applySeriesMetadata(opened, sourceEntry);
                        if (cover != null) database.setCover(key, cover.path(), LibraryDatabase.COVER_READY);
                        if (!imageFolder) {
                            if (buildIndex) database.replacePageIndex(key, opened.snapshotPages());
                            database.updateArchiveState(key, opened.count(), opened.indexedPages(),
                                    opened.isIndexComplete(), opened.documentSize(), opened.documentModified());
                        }
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                    if (cover != null) cover.committedReplacing(oldCover);
                    else if (detached) CoverStore.delete(context, oldCover);
                }
            }
            mainHandler.post(() -> {
                if (destroyed || listener == null) return;
                if (backfill == null) listener.onItemImported();
                else listener.onLibraryChanged();
            });
            return true;
        } catch (IOException | RuntimeException error) {
            if (backfill != null && !destroyed && !Thread.currentThread().isInterrupted()) {
                var db = database.getWritableDatabase();
                db.beginTransaction();
                try {
                    if (samePendingCover(backfill, database.get(key))) database.markPendingCoverFailed(key);
                    db.setTransactionSuccessful();
                } finally { db.endTransaction(); }
            }
            return false;
        } finally {
            libraryJobs.remove(key);
        }
    }

    /** A queued backfill owns neither a new import nor a newer incarnation of this URI. */
    private static boolean samePendingCover(ReadingProgress expected, ReadingProgress current) {
        return !current.uri.isEmpty() && expected.uri.equals(current.uri) &&
                current.coverState == LibraryDatabase.COVER_PENDING &&
                expected.coverPath.equals(current.coverPath) && expected.addedAt == current.addedAt &&
                expected.documentSize == current.documentSize && expected.documentModified == current.documentModified &&
                expected.sampleSignature.equals(current.sampleSignature) &&
                expected.contentFingerprint.equals(current.contentFingerprint);
    }

    /** Bound manual import fingerprinting on the caller's document worker. */
    public String fingerprintImport(Uri uri, long size, String sample) {
        if (sample.isEmpty() || size < 0 || size > MAX_MANUAL_FINGERPRINT_BYTES ||
                destroyed || Thread.currentThread().isInterrupted()) return "";
        try {
            String full = ContentFingerprint.full(context, uri, MAX_MANUAL_FINGERPRINT_BYTES);
            return sample.equals(ContentFingerprint.sample(context, uri, size)) ? full : "";
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    public void applySeriesMetadata(
            ComicDocument opened, LibraryFolderScanner.Entry sourceEntry) {
        database.storePublicationMetadata(opened.key(), opened.metadata());
        SeriesMetadata metadata = opened.seriesMetadata();
        String folderKey = sourceEntry == null ? "" : sourceEntry.seriesFolderKey;
        String folderName = sourceEntry == null ? "" : sourceEntry.seriesFolderName;
        if (sourceEntry == null && !metadata.hasSeries()) {
            ReadingProgress current = database.get(opened.key());
            if (current.detectedSeriesKey.startsWith("folder:")) {
                folderKey = current.detectedSeriesKey.substring("folder:".length());
                folderName = current.detectedSeriesName;
            }
        }
        database.applyDetectedSeries(
                opened.key(), metadata.name, metadata.number, folderKey, folderName);
    }

    /** Publish a refresh only after taking the database write lock and rechecking its exact job. */
    boolean refreshImageFolder(ImageFolderDocument opened, java.util.function.BooleanSupplier current) {
        var db = database.getWritableDatabase();
        db.beginTransaction();
        try {
            if (!current.getAsBoolean() || !database.isImageFolder(opened.key()) ||
                    database.get(opened.key()).uri.isEmpty()) return false;
            database.reconcileImageFolder(opened);
            database.updateTitle(opened.key(), opened.title());
            applySeriesMetadata(opened, null);
            database.setSourceAvailability(opened.key(), true);
            database.setManualSourceAvailable(opened.key(), opened.key(), true);
            db.setTransactionSuccessful();
            return true;
        } finally { db.endTransaction(); }
    }

    public String sampleContent(Uri uri, long documentSize) {
        try {
            return ContentFingerprint.sample(context, uri, documentSize);
        } catch (IOException | RuntimeException ignored) {
            // Opening remains the authoritative readability and format validation step.
            return "";
        }
    }
}
