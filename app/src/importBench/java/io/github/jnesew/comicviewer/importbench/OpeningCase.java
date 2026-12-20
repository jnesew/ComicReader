package io.github.jnesew.comicviewer.importbench;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.View;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipOutputStream;

import io.github.jnesew.comicviewer.data.LibraryDatabase;
import io.github.jnesew.comicviewer.data.ReaderPreferences;
import io.github.jnesew.comicviewer.library.ImportRefresh;
import io.github.jnesew.comicviewer.library.LibraryImportCoordinator;
import io.github.jnesew.comicviewer.library.LibraryQueryController;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.reader.ReaderController;
import io.github.jnesew.comicviewer.reader.ReaderSession;
import io.github.jnesew.comicviewer.render.OpeningFrames;
import io.github.jnesew.comicviewer.render.RenderTuning;
import io.github.jnesew.comicviewer.ui.HomeView;
import io.github.jnesew.comicviewer.ui.ReaderScreen;
import io.github.jnesew.comicviewer.util.InputLimits;

/** One actual library-open command and a forward turn, without picker or fixture time. */
final class OpeningCase extends OpeningFrames implements ReaderSession.Host, ReaderController.Host,
        LibraryImportCoordinator.Listener {
    private final ImportBenchActivity activity;
    private final OpeningPlan plan;
    private final LibraryDatabase db;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ImportRefresh updates = new ImportRefresh(main, this::refreshLibrary);
    private final CountDownLatch done = new CountDownLatch(1);
    private final Map<String, Double> times = new LinkedHashMap<>();
    private final Uri uri = document(0);
    private HomeView home;
    private ReaderSession session;
    private ReaderScreen reader;
    private ReaderController controller;
    private LibraryImportCoordinator imports;
    private long start;
    private int turnGaps, activePage, firstEnd;
    private boolean turning, exact, turnExact, closed, importActive, overlap, indexed;
    private String failure = "";
    private String access = "";
    private long copiedBytes;
    private Map<String, Number> firstMetrics;

    OpeningCase(ImportBenchActivity activity, OpeningPlan plan) {
        this.activity = activity;
        this.plan = plan;
        db = new LibraryDatabase(activity);
    }

    private static Uri document(int index) {
        return DocumentsContract.buildDocumentUri(FixtureProvider.TREE.getAuthority(), Integer.toString(index));
    }

    JSONObject run(BooleanSupplier cancelled) throws Exception {
        File directory = new File(activity.getFilesDir(), "fixtures");
        File covers = new File(activity.getFilesDir(), "covers");
        try {
            ImportCase.clean(directory);
            ImportCase.clean(covers);
            activity.deleteDatabase(db.getDatabaseName());
            if (!activity.getSharedPreferences("reader_preferences", 0).edit().clear().commit() ||
                    !activity.getSharedPreferences("library_view", 0).edit().clear().commit()) {
                throw new IOException("Cannot reset preferences");
            }
            List<File> files = prepare(directory, covers, cancelled);
            FixtureProvider.Batch batch = new FixtureProvider.Batch(files,
                    plan.pipe() ? ImportPlan.Content.PIPE : ImportPlan.Content.UNIQUE);
            FixtureProvider.active = batch;
            onMain(() -> { if (!cancelled.getAsBoolean()) begin(files.size()); });
            long deadline = SystemClock.elapsedRealtime() + (plan.maxBytes() ? 300_000 : 60_000);
            while (!done.await(50, TimeUnit.MILLISECONDS)) {
                if (cancelled.getAsBoolean()) throw new InterruptedIOException();
                if (SystemClock.elapsedRealtime() > deadline) {
                    onMain(() -> fail("timeout"));
                    break;
                }
            }
            if (cancelled.getAsBoolean()) throw new InterruptedIOException();
            JSONObject result = new JSONObject();
            onMain(() -> capture(result, batch));
            return result;
        } finally {
            onMain(this::close);
            if (session != null) session.awaitStopped();
            if (imports != null) imports.awaitStopped();
            FixtureProvider.active = null;
            db.close();
            activity.deleteDatabase(db.getDatabaseName());
            ImportCase.clean(directory);
            ImportCase.clean(covers);
        }
    }

    private List<File> prepare(File directory, File covers, BooleanSupplier cancelled) throws IOException {
        if ((!directory.isDirectory() && !directory.mkdirs()) || (!covers.isDirectory() && !covers.mkdirs()))
            throw new IOException("Fixture directory");
        List<File> files = new ArrayList<>();
        File book = plan.maxBytes() ? new File(activity.getFilesDir(), Fixtures.LIMIT_BOOK)
                : new File(directory, "collection.cbz");
        files.add(book);
        byte[] portrait = Fixtures.page(240, 360);
        byte[] strip = Fixtures.page(160, 1080);
        byte[] landscape = Fixtures.page(480, 320);
        ArrayList<PageInfo> pages = new ArrayList<>();
        for (int i = 0; i < plan.pages(); i++) {
            boolean wide = plan.mixed() && i % 7 == 4;
            boolean tall = plan.mixed() && !wide && i % 3 == 2;
            pages.add(new PageInfo("Issue " + (i / 25) + "/" + i + ".jpg",
                    wide ? 480 : tall ? 160 : 240, wide ? 320 : tall ? 1080 : 360));
        }
        List<PageInfo> order = new ArrayList<>(pages);
        if (plan.shuffled()) Collections.shuffle(order, new Random(42));
        if (plan.maxBytes()) {
            if (!book.exists()) Fixtures.limitBook(book, order, portrait, cancelled);
            if (book.length() != InputLimits.MAX_DOCUMENT_BYTES)
                throw new IOException("Unexpected limit fixture length");
        } else {
            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(book)))) {
                for (PageInfo page : order) {
                    if (cancelled.getAsBoolean()) throw new InterruptedIOException();
                    byte[] image = page.width == 240 ? portrait : page.width == 160 ? strip : landscape;
                    if (plan.deflated()) {
                        java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry(page.name);
                        entry.setTime(1700000000000L);
                        zip.putNextEntry(entry);
                        zip.write(image);
                        zip.closeEntry();
                    } else Fixtures.entry(zip, page.name, image);
                }
            }
        }
        ReadingProgress saved = db.ensureImported(uri.toString(), "Collection", book.length(), 1700000000000L);
        saved.page = plan.target();
        saved.pageCount = pages.size();
        db.saveReadingProgress(saved);
        db.setReadingMode(saved.uri, plan.mode(), true);
        if (plan.indexed()) db.replacePageIndex(saved.uri, pages);
        File cover = new File(covers, "cover.jpg");
        Files.write(cover.toPath(), portrait);
        db.setCover(saved.uri, cover.getAbsolutePath(), LibraryDatabase.COVER_READY);
        if (plan.busy()) {
            files.addAll(Fixtures.prepare(directory, new ImportPlan.Work("parallel", 32, 12,
                    ImportPlan.Content.UNIQUE, false), cancelled));
        }
        return files;
    }

    private void onMain(Runnable operation) throws Exception {
        FutureTask<Void> task = new FutureTask<>(operation, null);
        main.post(task);
        task.get();
    }

    private void begin(int fileCount) {
        ReaderPreferences preferences = new ReaderPreferences(activity);
        imports = new LibraryImportCoordinator(activity, db, this);
        session = new ReaderSession(activity, db, preferences, imports, this, metrics);
        controller = new ReaderController(session, this);
        reader = new ReaderScreen(activity, preferences, controller);
        reader.canvas.setListener(controller);
        reader.canvas.setRenderExperiment(RenderTuning.READER, metrics);
        session.attach(reader);
        reader.setVisibility(View.GONE);
        home = new HomeView(activity, new LibraryQueryController(db), activity);
        FrameLayout root = new FrameLayout(activity);
        root.addView(home);
        root.addView(reader);
        activity.showGrid(root);
        // Let the initial grid layout and thumbnail finish before dispatching the open.
        main.postDelayed(() -> {
            if (closed) return;
            if (plan.busy()) {
                List<Uri> uris = new ArrayList<>();
                for (int i = 1; i < fileCount; i++) uris.add(document(i));
                importActive = true;
                imports.importComics(uris);
            } else open();
        }, 150);
    }

    private void open() {
        start = SystemClock.elapsedRealtimeNanos();
        metrics.start(start);
        session.openComic(uri, false);
    }

    @Override public boolean copyArchiveForComparison() { return plan.access() == OpeningPlan.Access.COPY; }

    @Override public synchronized void onArchiveAccess(String path, long bytes) {
        access = path;
        copiedBytes = bytes;
    }

    @Override public synchronized void onOpeningStep(String phase) {
        times.put(phase, (SystemClock.elapsedRealtimeNanos() - start) / 1e6);
    }

    @Override public void onReaderActivated() {
        home.setCoverForeground(false);
        home.setVisibility(View.GONE);
        indexed = session.progress().indexComplete;
        overlap = importActive;
    }

    @Override public void onLoadingFinished() { onOpeningStep("activated"); }

    @Override public void frame(double area, double missing, double uncovered) {
        if (closed || area <= 0) return;
        String prefix = turning ? "turn_" : "";
        if (uncovered < 1 && !times.containsKey(prefix + "pixels")) onOpeningStep(prefix + "pixels");
        if (uncovered < .00001 && !times.containsKey(prefix + "covered")) onOpeningStep(prefix + "covered");
        if (turning && uncovered > .00001) turnGaps++;
        if (missing >= .00001) return;
        if (!turning && !exact) {
            exact = true;
            onOpeningStep("exact");
            main.postDelayed(this::turn, 100);
        } else if (turning && !turnExact) {
            turnExact = true;
            onOpeningStep("turn_exact");
            main.postDelayed(done::countDown, 250);
        }
    }

    private void turn() {
        activePage = reader.canvas.page();
        firstEnd = reader.canvas.pageEnd();
        firstMetrics = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
        turning = true;
        onOpeningStep("turn");
        controller.onNext();
    }

    private synchronized void capture(JSONObject result, FixtureProvider.Batch batch) {
        Map<String, Number> counters = metrics.finish(SystemClock.elapsedRealtimeNanos());
        int lastPage = reader.canvas.page();
        String expected = copyArchiveForComparison() || plan.pipe() ? "copy" : "direct";
        long size = batch.files.get(0).length();
        boolean valid = expected.equals(access) && copiedBytes == ("copy".equals(access) ? size : 0L)
                && failure.isEmpty() && turnExact && activePage <= plan.target() && firstEnd >= plan.target()
                && lastPage > activePage && indexed == plan.indexed() && reader.canvas.readingMode().equals(plan.mode())
                && overlap == plan.busy() && counters.get("render_failures").intValue() == 0;
        try {
            result.put("case", plan.id()).put("valid", valid).put("failure", failure)
                    .put("deflated", plan.deflated())
                    .put("expected_access", expected).put("access", access).put("copied_bytes", copiedBytes)
                    .put("pages", plan.pages()).put("mode", plan.mode()).put("shuffled", plan.shuffled())
                    .put("mixed", plan.mixed()).put("pipe", plan.pipe()).put("during_import", overlap)
                    .put("indexed", indexed).put("target", plan.target()).put("start_page", activePage)
                    .put("end_page", lastPage).put("bytes", batch.files.get(0).length())
                    .put("width", reader.canvas.getWidth()).put("height", reader.canvas.getHeight())
                    .put("times_ms", new JSONObject(times)).put("turn_gap_frames", turnGaps)
                    .put("before_turn", firstMetrics == null ? JSONObject.NULL : new JSONObject(firstMetrics))
                    .put("render", new JSONObject(counters)).put("provider_opens", batch.opens.get());
        } catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
    }

    private void close() {
        closed = true;
        updates.close();
        main.removeCallbacksAndMessages(null);
        if (session != null && reader != null) session.close();
        if (imports != null) imports.close();
        if (home != null) home.close();
        activity.showGrid(null);
    }

    private void fail(String reason) { failure = reason; done.countDown(); }
    @Override public void onError(String title, String message) { fail("open"); }
    @Override public boolean isFinishing() { return activity.isFinishing(); }
    @Override public void onItemImported() { updates.itemImported(); }
    @Override public void onLibraryChanged() { updates.refreshNow(); }
    private void refreshLibrary() {
        if (closed) return;
        home.refresh();
        if (start == 0 && importActive) open();
    }
    @Override public void onImportFinished(int count) { importActive = false; }
    @Override public void onKeepScreenOnChanged() { }
    @Override public void onOpening(String message) { }
    @Override public void onOpeningMessage(String message) { }
    @Override public void onHome() { fail("closed"); }
    @Override public void onComicEditRequested(ReadingProgress item) { }
    @Override public void onChromeVisibilityChanged(boolean visible) { }
}
