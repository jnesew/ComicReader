package io.github.jnesew.comicviewer.reader;

import io.github.jnesew.comicviewer.data.CoverStore;
import io.github.jnesew.comicviewer.data.LibraryDatabase;
import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Indexes borrowed resources; only the session may dispose them. */
final class DocumentIndexCoordinator {
    private final ReaderSession session;
    private final java.util.Set<DocumentResources> refreshPending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "comic-index-worker");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });

    DocumentIndexCoordinator(ReaderSession session) { this.session = session; }
    void close() { worker.shutdownNow(); }
    void awaitStopped() throws InterruptedException {
        worker.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
    }

    void startBackgroundIndex(DocumentResources resource, int generation) {
        // Let the first traversal submit visible tile requests before indexing competes
        // for the source. Never wait for a successful decode to start the index.
        android.view.Choreographer.getInstance().postFrameCallback(frameTime ->
                session.mainHandler.post(() -> {
                    if (current(resource, generation)) start(resource, generation, true);
                }));
    }

    void startContinuousBackgroundIndex(DocumentResources resource, int generation) {
        start(resource, generation, false);
    }

    private boolean current(DocumentResources resource, int generation) {
        return !session.destroyed && generation == session.openGeneration && !resource.isClosed()
                && (session.active == resource ||
                    session.continuous.continuousResources.get(resource.document.key()) == resource);
    }

    private void start(DocumentResources resource, int generation, boolean ensureCover) {
        if (resource.document.isUnavailable()) return;
        worker.execute(() -> {
            ComicDocument document = resource.document;
            try {
                if (!current(resource, generation)) return;
                if (ensureCover) ensureCover(resource, generation);
                if (document.isIndexComplete() || !current(resource, generation)) return;
                document.buildPageIndex(session.context, null, new ComicDocument.IndexCallback() {
                    @Override public boolean isCancelled() {
                        return Thread.currentThread().isInterrupted() || !current(resource, generation);
                    }
                    private long nextProgressWrite;

                    @Override public void onProgress(int indexedPages, int pageCount) {
                        long now = android.os.SystemClock.uptimeMillis();
                        if (now < nextProgressWrite && indexedPages < pageCount) return;
                        nextProgressWrite = now + 250L;
                        synchronized (resource) {
                            if (isCancelled()) return;
                            session.database.updateArchiveState(document.key(), pageCount, indexedPages,
                                    false, document.documentSize(), document.documentModified());
                        }
                    }
                    @Override public void onPagesUpdated() {
                        queueRefresh(resource, generation);
                    }
                    @Override public void onComplete(List<PageInfo> pages) {
                        synchronized (resource) {
                            if (isCancelled()) return;
                            session.database.replacePageIndex(document.key(), pages);
                        }
                        int count = pages.size();
                        session.mainHandler.post(() -> {
                            if (!current(resource, generation)) return;
                            resource.progress.indexedPages = count;
                            resource.progress.indexComplete = true;
                            queueRefresh(resource, generation);
                            session.host.onLibraryChanged();
                        });
                    }
                });
            } catch (IOException | RuntimeException ignored) {
                // Closing/evicting a resource cancels its borrowed index work.
            }
        });
    }

    private void queueRefresh(DocumentResources resource, int generation) {
        if (!refreshPending.add(resource)) return;
        // A trailing refresh also publishes the final dimensions of a partial index.
        session.mainHandler.postDelayed(() -> {
            refreshPending.remove(resource);
            refresh(resource, generation);
        }, 32L);
    }

    private void refresh(DocumentResources resource, int generation) {
        if (!current(resource, generation) || !session.readerActive) return;
        if (session.reader.canvas.isContinuous()) {
            session.reader.canvas.refreshContinuousPageInfo(resource.renderer);
        } else if (session.active == resource) {
            session.reader.canvas.onPageInfoChanged();
        }
    }

    private void ensureCover(DocumentResources resource, int generation) {
        String key = resource.document.key();
        if (!session.imports.claimJob(key)) return;
        try {
            ReadingProgress item = session.database.get(key);
            if (!current(resource, generation)) return;
            // An older reader may have cached page zero before interpreting FrontCover metadata.
            if (CoverStore.exists(item.coverPath) && resource.document.metadata().coverPage(resource.document.count()) == 0) return;
            try (CoverStore.Candidate cover = CoverStore.prepare(session.context, resource.document)) {
                String path = cover.path();
                synchronized (resource) {
                    var db = session.database.getWritableDatabase();
                    db.beginTransaction();
                    String oldCover;
                    try {
                        ReadingProgress latest = session.database.get(key);
                        if (!current(resource, generation) || latest.uri.isEmpty() ||
                                latest.addedAt != item.addedAt) return;
                        oldCover = latest.coverPath;
                        session.database.setCover(key, path, LibraryDatabase.COVER_READY);
                        db.setTransactionSuccessful();
                    } finally { db.endTransaction(); }
                    cover.committedReplacing(oldCover);
                }
                session.mainHandler.post(() -> {
                    if (!current(resource, generation)) return;
                    resource.progress.coverPath = path;
                    resource.progress.coverState = LibraryDatabase.COVER_READY;
                    session.host.onLibraryChanged();
                });
            }
        } catch (IOException | RuntimeException error) {
            synchronized (resource) {
                if (current(resource, generation)) {
                    session.database.markPendingCoverFailed(key);
                }
            }
        } finally {
            session.imports.releaseJob(key);
        }
    }
}
