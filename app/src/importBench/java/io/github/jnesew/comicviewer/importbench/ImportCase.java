package io.github.jnesew.comicviewer.importbench;

import android.database.DatabaseUtils;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.Choreographer;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.GridView;
import android.widget.ImageView;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import io.github.jnesew.comicviewer.data.CoverStore;
import io.github.jnesew.comicviewer.data.LibraryDatabase;
import io.github.jnesew.comicviewer.data.ReaderPreferences;
import io.github.jnesew.comicviewer.importbench.ImportPlan.Work;
import io.github.jnesew.comicviewer.library.FolderScanCoordinator;
import io.github.jnesew.comicviewer.library.ImportRefresh;
import io.github.jnesew.comicviewer.library.LibraryImportCoordinator;
import io.github.jnesew.comicviewer.library.LibraryQueryController;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.ui.HomeView;

/** One fresh app-private library. The suite worker waits for the UI, never the reverse. */
final class ImportCase implements Choreographer.FrameCallback {
    private final ImportBenchActivity activity;
    private final Work work;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CountDownLatch finished = new CountDownLatch(1);
    private final CountDownLatch drawn = new CountDownLatch(1);
    private final LibraryDatabase db;
    private final List<Uri> uris = new ArrayList<>();
    private final ImportRefresh updates = new ImportRefresh(main, this::refresh);
    private LibraryImportCoordinator imports;
    private FolderScanCoordinator scans;
    private HomeView home;
    private GridView grid;
    private long start, cpuStart, elapsed, cpu, refreshNanos, worstRefresh, previousFrame, maxGap;
    private long firstRefresh = -1, firstCover = -1, treeDone = -1, peakHeap;
    private final ViewTreeObserver.OnPreDrawListener coverProbe = this::observeCovers;
    private int gridDraws, blankDrawsBeforeCover, blankDrawsAfterCover;
    private int refreshes, notifications, slowGaps, frames, imported = -1;
    private boolean incomplete, closed;

    ImportCase(ImportBenchActivity activity, Work work) {
        this.activity = activity;
        this.work = work;
        db = new LibraryDatabase(activity);
    }

    JSONObject run(BooleanSupplier cancelled) throws Exception {
        File directory = new File(activity.getFilesDir(), "fixtures");
        try {
            clean(directory);
            clean(new File(activity.getFilesDir(), "covers"));
            activity.deleteDatabase(db.getDatabaseName());
            // Finish preference I/O on this worker before starting the timer.
            if (!activity.getSharedPreferences("reader_preferences", 0).edit().clear().commit() ||
                    !activity.getSharedPreferences("library_view", 0).edit().clear()
                            .putString("mode", work.series() ? "series" : "titles").commit()) {
                throw new IOException("Unable to reset preferences");
            }
            var batch = new FixtureProvider.Batch(Fixtures.prepare(directory, work, cancelled), work.content());
            FixtureProvider.active = batch;
            for (int i = 0; i < work.books(); i++) {
                uris.add(DocumentsContract.buildDocumentUri(FixtureProvider.TREE.getAuthority(), Integer.toString(i)));
            }
            db.getWritableDatabase();
            if (!db.library("", LibraryDatabase.SORT_RECENT, LibraryDatabase.FILTER_ALL).isEmpty())
                throw new IOException("Library was not reset");
            onMain(() -> { if (!cancelled.getAsBoolean()) begin(); });
            long deadline = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(10);
            while (!finished.await(50, TimeUnit.MILLISECONDS)) {
                if (cancelled.getAsBoolean()) throw new InterruptedIOException();
                if (SystemClock.elapsedRealtime() > deadline) throw new TimeoutException();
            }
            if (work.expected() > 0) drawn.await(2, TimeUnit.SECONDS);
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            return report(batch);
        } finally {
            onMain(this::stop);
            if (scans != null) scans.awaitStopped();
            if (imports != null) imports.awaitStopped();
            FixtureProvider.active = null;
            db.close();
            activity.deleteDatabase(db.getDatabaseName());
            clean(directory);
            clean(new File(activity.getFilesDir(), "covers"));
        }
    }

    private void onMain(Runnable operation) throws Exception {
        FutureTask<Void> task = new FutureTask<>(operation, null);
        main.post(task);
        task.get();
    }

    static void clean(File directory) throws IOException {
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) Files.deleteIfExists(file.toPath());
    }

    private void begin() {
        home = new HomeView(activity, new LibraryQueryController(db), activity);
        activity.showGrid(home);
        grid = findGrid(home);
        if (grid == null) throw new IllegalStateException("Missing library grid");
        home.getViewTreeObserver().addOnPreDrawListener(coverProbe);
        imports = new LibraryImportCoordinator(activity, db, new LibraryImportCoordinator.Listener() {
            @Override public void onItemImported() {
                notifications++;
                if (work.coalesce()) updates.itemImported();
                else refresh();
                if (notifications == 1) firstRefresh = now() - start;
            }
            @Override public void onLibraryChanged() {
                notifications++;
                updates.refreshNow();
                if (notifications == 1) firstRefresh = now() - start;
            }
            @Override public void onImportFinished(int count) {
                imported = count;
                finish();
            }
        });
        if (work.folder()) {
            scans = new FolderScanCoordinator(activity, db, new ReaderPreferences(activity), imports,
                    () -> false, new FolderScanCoordinator.Listener() {
                @Override public void onLibraryChanged() { updates.refreshNow(); }
                @Override public void onScanStatus(String detail, boolean running, boolean warning) {
                    incomplete |= warning;
                    if (!running) {
                        if (treeDone < 0) treeDone = now() - start;
                        // The scan completion callback can enqueue a final reconciliation.
                        main.post(() -> { if (!closed && !scans.isRunning()) finish(); });
                    }
                }
            });
        }
        start = previousFrame = now();
        cpuStart = Process.getElapsedCpuTime();
        Choreographer.getInstance().postFrameCallback(this);
        if (scans != null) scans.selectFolder(FixtureProvider.TREE);
        else imports.importComics(uris);
    }

    private void refresh() {
        long before = now();
        home.refresh();
        db.imageFolderComics();
        long duration = now() - before;
        refreshes++;
        refreshNanos += duration;
        worstRefresh = Math.max(worstRefresh, duration);
    }

    private void finish() {
        if (finished.getCount() == 0) return;
        elapsed = now() - start;
        cpu = Process.getElapsedCpuTime() - cpuStart;
        sample();
        Choreographer.getInstance().removeFrameCallback(this);
        finished.countDown();
    }

    private void stop() {
        closed = true;
        updates.close();
        Choreographer.getInstance().removeFrameCallback(this);
        if (scans != null) scans.close();
        if (imports != null) imports.close();
        if (home != null) {
            home.getViewTreeObserver().removeOnPreDrawListener(coverProbe);
            home.close();
        }
        activity.showGrid(null);
        main.removeCallbacksAndMessages(null);
    }

    private static long now() { return SystemClock.elapsedRealtimeNanos(); }

    @Override public void doFrame(long frameTimeNanos) {
        sample();
        frames++;
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void sample() {
        long time = now();
        long gap = time - previousFrame;
        previousFrame = time;
        maxGap = Math.max(maxGap, gap);
        if (gap > 50_000_000L) slowGaps++;
        Runtime runtime = Runtime.getRuntime();
        peakHeap = Math.max(peakHeap, runtime.totalMemory() - runtime.freeMemory());
    }

    private boolean observeCovers() {
        if (closed || grid.getCount() == 0) return true;
        boolean visible = hasCover(grid);
        if (finished.getCount() > 0) {
            gridDraws++;
            if (!visible) {
                if (firstCover < 0) blankDrawsBeforeCover++;
                else blankDrawsAfterCover++;
            }
        }
        if (visible && firstCover < 0) {
            firstCover = now() - start;
            drawn.countDown();
        }
        return true;
    }

    private static GridView findGrid(View view) {
        if (view instanceof GridView found) return found;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                GridView found = findGrid(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean hasCover(View view) {
        if (view instanceof ImageView image && image.getTag() != null &&
                image.getDrawable() instanceof BitmapDrawable && image.isShown()) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (hasCover(group.getChildAt(i))) return true;
        }
        return false;
    }

    private JSONObject report(FixtureProvider.Batch batch) throws Exception {
        int[] visible = new int[1];
        onMain(() -> visible[0] = grid.getCount());
        List<ReadingProgress> rows = db.library("", LibraryDatabase.SORT_RECENT, LibraryDatabase.FILTER_ALL);
        int ready = 0, indexed = 0, hashed = 0;
        for (ReadingProgress row : rows) {
            if (row.pageCount == work.pages() && row.available && CoverStore.exists(row.coverPath) &&
                    row.lastOpened == 0 && !row.read) ready++;
            if (row.indexComplete) indexed++;
            if (!row.contentFingerprint.isEmpty()) hashed++;
        }
        var sqlite = db.getReadableDatabase();
        long pages = DatabaseUtils.queryNumEntries(sqlite, "archive_pages");
        long sources = DatabaseUtils.queryNumEntries(sqlite, "scanned_files");
        long size = DatabaseUtils.longForQuery(sqlite, "PRAGMA page_count", null) * sqlite.getPageSize();
        int expectedGrid = work.series() ? (work.expected() + 4) / 5 : work.expected();
        boolean fingerprintValid = work.content() != ImportPlan.Content.PADDED ||
                hashed == (work.bytes() <= (128L << 20) ? 1 : 0);
        boolean valid = !incomplete && fingerprintValid && ready == work.expected() && rows.size() == ready &&
                (ready == 0 || firstCover >= 0) &&
                visible[0] == expectedGrid && (work.folder() ? sources == work.books() :
                imported == ready && indexed == ready && pages == (long) ready * work.pages());
        return new JSONObject().put("case", work.id()).put("books", work.books()).put("pages", work.pages())
                .put("series", work.series()).put("coalesced", work.coalesce()).put("folder", work.folder())
                .put("bytes_per_file", batch.files.get(0).length()).put("expected", work.expected())
                .put("valid", valid).put("titles", rows.size()).put("ready", ready).put("grid", visible[0])
                .put("entries", work.entries()).put("incomplete", incomplete).put("imported", imported)
                .put("grid_predraws", gridDraws).put("blank_predraws_before_cover", blankDrawsBeforeCover)
                .put("blank_predraws_after_cover", blankDrawsAfterCover)
                .put("sources", sources).put("indexed", indexed).put("fingerprinted", hashed)
                .put("index_rows", pages).put("sqlite_bytes", size).put("elapsed_ms", ms(elapsed))
                .put("cpu_ms", cpu).put("tree_done_ms", ms(treeDone)).put("first_refresh_ms", ms(firstRefresh))
                .put("first_cover_predraw_ms", ms(firstCover)).put("notifications", notifications)
                .put("refreshes", refreshes).put("refresh_ms", ms(refreshNanos))
                .put("max_refresh_ms", ms(worstRefresh)).put("frames", frames)
                .put("max_gap_ms", ms(maxGap)).put("gaps_over_50_ms", slowGaps)
                .put("sampled_heap_bytes", peakHeap).put("provider_opens", batch.opens.get())
                .put("provider_queries", batch.queries.get());
    }

    private static double ms(long nanos) { return nanos < 0 ? -1 : nanos / 1e6; }
}
