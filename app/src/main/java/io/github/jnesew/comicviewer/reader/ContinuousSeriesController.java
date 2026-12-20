package io.github.jnesew.comicviewer.reader;

import android.net.Uri;
import io.github.jnesew.comicviewer.data.LibraryDatabase;
import android.widget.Toast;
import io.github.jnesew.comicviewer.document.ImageFolderDocument;
import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.document.ComicDocumentFactory;
import io.github.jnesew.comicviewer.document.DocumentInfo;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingDirection;
import io.github.jnesew.comicviewer.model.ReaderDefaults;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.render.ComicCanvasView;
import io.github.jnesew.comicviewer.render.TileRenderer;
import io.github.jnesew.comicviewer.util.SeriesNavigator;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import io.github.jnesew.comicviewer.R;

/** Session-scoped series buffering and adjacent request ownership. */
final class ContinuousSeriesController {
    private final ReaderSession session;
    ContinuousSeriesController(ReaderSession session) { this.session = session; }
    final Map<String, DocumentResources> continuousResources =
            new java.util.concurrent.ConcurrentHashMap<>();
    final Map<String, String> continuousErrors = new java.util.HashMap<>();
    private final PendingRequests pending = new PendingRequests();
    private final ExecutorService adjacentLoader = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "comic-adjacent-loader");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    void close() { adjacentLoader.shutdownNow(); }
    void awaitStopped() throws InterruptedException {
        adjacentLoader.awaitTermination(Long.MAX_VALUE, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    void beginContinuousSession() {
        beginContinuousSession(false);
    }

    void beginContinuousSession(boolean installedByOpen) {
        if (session.document() == null || session.renderer() == null || session.progress() == null ||
                !session.reader.canvas.isContinuous()) return;
        session.progress().readingMode = ComicCanvasView.CONTINUOUS;
        continuousResources.putIfAbsent(session.document().key(),
                session.active);
        // setDocument already installed the sole active issue when opening a reader.
        // Mode switches and metadata edits still need to rebuild the document map.
        List<ReadingProgress> issues = session.database.seriesIssues(session.progress().seriesId);
        if (installedByOpen) updateContinuousBoundaries(issues);
        else refreshContinuousDocuments(session.document().key(), session.reader.canvas.page(),
                session.reader.canvas.pageRatio(), issues);
        requestContinuousAdjacent(-1, false, issues);
        requestContinuousAdjacent(1, false, issues);
    }

    void leaveContinuousSession(String readingMode, ReaderSession.OpenPosition entry) {
        if (session.document() == null || session.renderer() == null || session.progress() == null) return;
        // The top of a tall continuous viewport may be several pages before its end.
        session.progress().page = switch (entry) {
            case END -> session.document().count() - 1;
            case BEGINNING -> 0;
            case REMEMBERED -> session.reader.canvas.page();
        };
        session.progress().scrollRatio = entry == ReaderSession.OpenPosition.REMEMBERED
                ? session.reader.canvas.pageRatio() : 0f;
        if (!session.document().isUnavailable()) {
            session.progress().lastOpened = System.currentTimeMillis();
            session.saves.persistSnapshot(session.active);
        }
        cancelContinuousPrefetch();
        for (DocumentResources resource : new ArrayList<>(continuousResources.values())) {
            if (resource.document != session.document()) resource.close();
        }
        continuousResources.clear();
        continuousErrors.clear();
        session.progress().readingMode = readingMode;
        if (entry == ReaderSession.OpenPosition.REMEMBERED) {
            // A manual layout switch keeps the current page and drops continuous magnification.
            session.progress().zoomMode = ComicCanvasView.FIT_PAGE.equals(session.progress().seriesZoom)
                    ? ComicCanvasView.FIT_PAGE : ComicCanvasView.FIT_WIDTH;
            session.progress().zoom = 1f;
        }
        session.reader.canvas.setDocument(session.renderer(), session.document().pages(), session.progress(),
                session.preferences.splitWidePages(session.document().key()), entry == ReaderSession.OpenPosition.END);
        session.reader.updateBookmark(session.database.isBookmarked(session.document().key(), session.reader.canvas.page()));
        session.reader.updatePosition(session.reader.canvas.page(), session.reader.canvas.pageEnd(), session.document().count());
        session.reader.updateZoom(session.reader.canvas.zoomMode(), session.reader.canvas.zoom(),
                session.reader.canvas.zoomGesturesLocked());
    }

    boolean switchContinuousIssue(String key) {
        DocumentResources next = continuousResources.get(key);
        if (next == null) return false;
        if (session.progress() != null && session.document() != null && !session.document().isUnavailable()) {
            session.progress().lastOpened = System.currentTimeMillis();
            session.saves.persistSnapshot(session.active);
        }
        boolean backward = session.document() != null &&
                session.reader.canvas.crossedBackwardFrom(session.document().key());
        cancelContinuousPrefetch();
        session.active = next;
        session.reader.setUnavailable(session.document().isUnavailable());
        session.progress().readingMode = ComicCanvasView.CONTINUOUS;
        session.progress().lastOpened = System.currentTimeMillis();
        session.replacePagePreview(session.document());
        session.reader.setTitle(session.progress().title);
        session.reader.setIssueDetailsAvailable(io.github.jnesew.comicviewer.ui.PublicationDetails.hasFields(
                session.document().isUnavailable() ? session.database.publicationMetadata(key) : session.document().metadata()));
        session.reader.updatePosition(session.reader.canvas.page(), session.reader.canvas.pageEnd(), session.document().count());
        session.reader.updateBookmark(session.database.isBookmarked(session.document().key(), session.reader.canvas.page()));
        ReadingProgress saved = session.database.get(key);
        session.progress().favorite = saved.favorite;
        session.progress().seriesLayout = saved.seriesLayout;
        session.progress().seriesZoom = saved.seriesZoom;
        session.reader.updateFavorite(saved.favorite);
        session.reader.setRightToLeft(ReadingDirection.isRightToLeft(
                ReaderDefaults.direction(session.progress().readingDirection,
                        session.progress().readingDirectionOverride,
                        session.preferences.defaultReadingDirection()),
                session.document().suggestedRightToLeft()));
        if (!next.document.isUnavailable() &&
                !ComicCanvasView.CONTINUOUS.equals(ReaderDefaults.layout(saved, session.preferences.defaultReadingLayout()))) {
            // Finish the scroll callback (including read status) before replacing the page map.
            int generation = session.openGeneration;
            session.mainHandler.post(() -> {
                if (session.destroyed || generation != session.openGeneration || session.active != next ||
                        !session.reader.canvas.isContinuous()) return;
                // A buffered issue can predate a changed series default or an issue exception.
                ReadingProgress current = session.database.get(key);
                if (current.uri.isEmpty()) return;
                next.progress.seriesLayout = current.seriesLayout;
                next.progress.seriesZoom = current.seriesZoom;
                session.applyOpeningZoom(current);
                next.progress.readingMode = current.readingMode;
                next.progress.readingModeOverride = current.readingModeOverride;
                session.applyLayout(backward ? ReaderSession.OpenPosition.END : ReaderSession.OpenPosition.BEGINNING);
            });
            return true;
        }
        List<ReadingProgress> issues = session.database.seriesIssues(session.progress().seriesId);
        trimContinuousResources(issues);
        refreshContinuousDocuments(key, session.reader.canvas.page(), session.reader.canvas.pageRatio(), issues);
        requestContinuousAdjacent(-1, false, issues);
        requestContinuousAdjacent(1, false, issues);
        return true;
    }

    void refreshContinuousDocuments(
            String anchorKey, int anchorPage, float anchorRatio) {
        if (!session.reader.canvas.isContinuous() || session.progress() == null) return;
        refreshContinuousDocuments(anchorKey, anchorPage, anchorRatio,
                session.database.seriesIssues(session.progress().seriesId));
    }

    private void refreshContinuousDocuments(String anchorKey, int anchorPage, float anchorRatio,
            List<ReadingProgress> issues) {
        ArrayList<ComicCanvasView.ContinuousDocument> documents = new ArrayList<>();
        if (issues.isEmpty()) {
            DocumentResources only = continuousResources.get(anchorKey);
            if (only != null) documents.add(asContinuousDocument(only));
        } else {
            for (ReadingProgress issue : issues) {
                DocumentResources resource = continuousResources.get(issue.uri);
                if (resource != null) documents.add(asContinuousDocument(resource));
            }
        }
        if (!documents.isEmpty()) {
            session.reader.canvas.setContinuousDocuments(documents, anchorKey, anchorPage, anchorRatio);
        }
        updateContinuousBoundaries(issues);
    }

    static ComicCanvasView.ContinuousDocument asContinuousDocument(
            DocumentResources resource) {
        return new ComicCanvasView.ContinuousDocument(
                resource.document.key(), resource.progress.title,
                resource.renderer, resource.document.pages());
    }

    private void trimContinuousResources(List<ReadingProgress> issues) {
        int active = indexOfIssue(issues, session.progress().uri);
        if (active < 0) return;
        Set<String> keep = new java.util.HashSet<>();
        for (int index = Math.max(0, active - 1);
                index <= Math.min(issues.size() - 1, active + 1); index++) {
            keep.add(issues.get(index).uri);
        }
        for (Map.Entry<String, DocumentResources> entry :
                new ArrayList<>(continuousResources.entrySet())) {
            if (keep.contains(entry.getKey())) continue;
            if (continuousResources.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().close();
            }
        }
    }

    void requestContinuousAdjacent(int direction, boolean retry) {
        if (!session.reader.canvas.isContinuous() || session.progress() == null || session.progress().seriesId <= 0L ||
                session.destroyed) return;
        requestContinuousAdjacent(direction, retry, session.database.seriesIssues(session.progress().seriesId));
    }

    private void requestContinuousAdjacent(int direction, boolean retry, List<ReadingProgress> issues) {
        if (session.destroyed || session.progress() == null || session.progress().seriesId <= 0L ||
                !session.reader.canvas.isContinuous()) return;
        if (issues.size() <= 1) {
            updateContinuousBoundaries(issues);
            return;
        }
        ReadingProgress edge = loadedEdge(issues, direction);
        ReadingProgress adjacent = edge == null ? null : direction > 0
                ? SeriesNavigator.nextIssue(issues, edge.uri)
                : SeriesNavigator.previousIssue(issues, edge.uri);
        if (adjacent == null) {
            updateContinuousBoundaries(issues);
            return;
        }
        int activeIndex = indexOfIssue(issues, session.progress().uri);
        int adjacentIndex = indexOfIssue(issues, adjacent.uri);
        if (activeIndex < 0 || adjacentIndex < 0 ||
                Math.abs(adjacentIndex - activeIndex) > 1) return;
        if (continuousResources.containsKey(adjacent.uri) ||
                pending.contains(adjacent.uri)) return;
        if (!adjacent.available) {
            installContinuousNotice(adjacent.uri, session.openGeneration, session.progress().seriesId);
            return;
        }
        if (retry) continuousErrors.remove(adjacent.uri);
        if (continuousErrors.containsKey(adjacent.uri)) {
            updateContinuousBoundaries(issues);
            return;
        }

        PendingRequests.Request request = pending.begin(adjacent.uri);
        updateContinuousBoundaries(issues);
        int generation = session.openGeneration;
        String uriKey = adjacent.uri;
        long seriesId = session.progress().seriesId;
        Future<?> task = adjacentLoader.submit(() ->
                openContinuousAdjacent(uriKey, direction, generation, seriesId, request));
        request.attach(task);
    }

    void openContinuousAdjacent(
            String uriKey, int direction, int generation, long seriesId, PendingRequests.Request request) {
        ComicDocument opened = null;
        TileRenderer openedRenderer = null;
        try {
            if (!isAdjacentCurrent(uriKey, generation, request)) return;
            Uri uri = Uri.parse(uriKey);
            ReadingProgress saved = session.database.get(uriKey);
            if (saved.uri.isEmpty()) throw new IOException("Library item is no longer available.");
            DocumentInfo document = ComicDocumentFactory.describe(session.context, uri);
            List<PageInfo> cachedPages = saved.indexComplete
                    ? session.database.pageIndex(saved.uri) : Collections.emptyList();
            opened = ComicDocumentFactory.open(
                    session.context, uri, document, direction > 0 ? 0 : Integer.MAX_VALUE,
                    cachedPages, saved.documentSize, saved.documentModified, null);
            if (!isAdjacentCurrent(uriKey, generation, request)) return;
            ComicDocument readyDocument = opened;
            openedRenderer = new TileRenderer(
                    session.context,
                    readyDocument,
                    session.reader.canvas::postInvalidateOnAnimation,
                    message -> Toast.makeText(session.context, message, Toast.LENGTH_LONG).show(),
                    session.renderCoordinator);
            ReadingProgress activated = publishAdjacent(session.database, opened, uriKey, seriesId,
                    pending, request, () -> isAdjacentGenerationCurrent(generation));
            if (activated == null) {
                session.mainHandler.post(() -> {
                    if (pending.complete(uriKey, request)) updateContinuousBoundaries();
                });
                return;
            }
            activated.pageCount = opened.count();
            activated.indexedPages = opened.indexedPages();
            activated.indexComplete = opened.isIndexComplete();
            activated.documentSize = opened.documentSize();
            activated.documentModified = opened.documentModified();
            activated.readingMode = ComicCanvasView.CONTINUOUS;
            DocumentResources resource = new DocumentResources(
                    readyDocument, openedRenderer, activated);
            if (session.mainHandler.post(() -> {
                boolean currentRequest = pending.complete(uriKey, request);
                if (!currentRequest || generation != session.openGeneration || session.destroyed || !session.reader.canvas.isContinuous() ||
                        session.progress() == null || session.progress().seriesId != seriesId) {
                    resource.close();
                    return;
                }
                continuousResources.put(uriKey, resource);
                continuousErrors.remove(uriKey);
                refreshContinuousDocuments(
                        session.document().key(), session.reader.canvas.page(), session.reader.canvas.pageRatio());
                session.indexing.startContinuousBackgroundIndex(resource, generation);
            })) {
                opened = null;
                openedRenderer = null;
            }
        } catch (IOException | RuntimeException error) {
            String message = session.safeMessage(error);
            session.mainHandler.post(() -> {
                if (!pending.complete(uriKey, request)) return;
                if (generation != session.openGeneration || session.destroyed) return;
                continuousErrors.put(uriKey, message);
                installContinuousNotice(uriKey, generation, seriesId);
            });
        } finally {
            if (openedRenderer != null) {
                ComicDocument rejected = opened;
                openedRenderer.closeAfter(rejected::close);
            } else if (opened != null) {
                opened.close();
            }
        }
    }

    private boolean isAdjacentCurrent(String uriKey, int generation, PendingRequests.Request request) {
        return isAdjacentGenerationCurrent(generation) && pending.isCurrent(uriKey, request);
    }

    private boolean isAdjacentGenerationCurrent(int generation) {
        return !Thread.currentThread().isInterrupted() && !session.destroyed &&
                generation == session.openGeneration;
    }

    static ReadingProgress publishAdjacent(LibraryDatabase database, ComicDocument opened,
            String uriKey, long seriesId, PendingRequests pending, PendingRequests.Request request,
            BooleanSupplier generationIsCurrent) {
        var db = database.getWritableDatabase();
        db.beginTransaction();
        try {
            if (!generationIsCurrent.getAsBoolean() || !pending.isCurrent(uriKey, request) ||
                    !uriKey.equals(opened.key())) return null;
            ReadingProgress current = database.get(uriKey);
            if (current.uri.isEmpty() || !current.available || current.seriesId != seriesId) return null;
            if (opened instanceof ImageFolderDocument folder) {
                database.reconcileImageFolder(folder);
            }
            database.storePublicationMetadata(uriKey, opened.metadata());
            database.updateTitle(uriKey, opened.title());
            ReadingProgress activated = database.get(uriKey);
            // Manifest reconciliation can be slow. Hold the request lock only to
            // authorize the commit, so cancellation before publication rolls back all writes.
            boolean published = pending.runIfCurrent(uriKey, request, () -> {
                if (!generationIsCurrent.getAsBoolean()) return false;
                db.setTransactionSuccessful();
                return true;
            });
            return published ? activated : null;
        } finally {
            db.endTransaction();
        }
    }

    void installContinuousNotice(String uriKey, int generation, long seriesId) {
        if (session.destroyed || generation != session.openGeneration || !session.reader.canvas.isContinuous() ||
                session.progress() == null || session.progress().seriesId != seriesId) return;
        ReadingProgress item = session.database.get(uriKey);
        if (item.uri.isEmpty() || continuousResources.containsKey(uriKey)) return;
        item.readingMode = ComicCanvasView.CONTINUOUS;
        ComicDocument notice = new io.github.jnesew.comicviewer.document.UnavailableComicDocument(item);
        TileRenderer renderer = new TileRenderer(session.context, notice,
                session.reader.canvas::postInvalidateOnAnimation, message -> { },
                session.renderCoordinator);
        continuousResources.put(uriKey, new DocumentResources(notice, renderer, item));
        refreshContinuousDocuments(session.document().key(), session.reader.canvas.page(), session.reader.canvas.pageRatio());
    }

    void cancelContinuousPrefetch() {
        pending.cancelAll();
    }

    void updateContinuousBoundaries() {
        if (!session.reader.canvas.isContinuous() || session.progress() == null) return;
        updateContinuousBoundaries(session.database.seriesIssues(session.progress().seriesId));
    }

    private void updateContinuousBoundaries(List<ReadingProgress> issues) {
        updateContinuousBoundary(issues, -1);
        updateContinuousBoundary(issues, 1);
    }

    void updateContinuousBoundary(List<ReadingProgress> issues, int direction) {
        ReadingProgress edge = loadedEdge(issues, direction);
        ReadingProgress adjacent = edge == null ? null : direction > 0
                ? SeriesNavigator.nextIssue(issues, edge.uri)
                : SeriesNavigator.previousIssue(issues, edge.uri);
        String text;
        boolean retry = false;
        if (adjacent == null) {
            text = session.context.getString(direction > 0
                    ? R.string.reader_end_of_series : R.string.reader_start_of_series);
        } else if (!adjacent.available) {
            text = session.context.getString(direction > 0
                    ? R.string.reader_next_issue_unavailable
                    : R.string.reader_previous_issue_unavailable);
        } else if (pending.contains(adjacent.uri)) {
            text = session.context.getString(direction > 0
                    ? R.string.reader_loading_next_issue
                    : R.string.reader_loading_previous_issue);
        } else if (continuousErrors.containsKey(adjacent.uri)) {
            text = session.context.getString(direction > 0
                    ? R.string.reader_next_issue_retry
                    : R.string.reader_previous_issue_retry);
            retry = true;
        } else {
            text = "";
        }
        session.reader.canvas.setContinuousBoundary(direction, text, retry);
    }

    ReadingProgress loadedEdge(List<ReadingProgress> issues, int direction) {
        ReadingProgress edge = null;
        for (ReadingProgress issue : issues) {
            if (!continuousResources.containsKey(issue.uri)) continue;
            edge = issue;
            if (direction < 0) break;
        }
        return edge;
    }

    static int indexOfIssue(List<ReadingProgress> issues, String uri) {
        for (int index = 0; index < issues.size(); index++) {
            if (issues.get(index).uri.equals(uri)) return index;
        }
        return -1;
    }
}
