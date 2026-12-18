package io.github.jnesew.comicviewer.render;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.net.Uri;
import android.os.SystemClock;

import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Real Android decoder/canvas coverage for the reported 1988 x 3056 raster-page shape. */
public final class RasterRenderingTests {
    public static void stationaryRefill(android.app.Instrumentation instrumentation) {
        try (Fixture fixture = new Fixture(instrumentation,
                RenderTuning.reader(64))) {
            java.util.List<TileRenderer.PageRequest> requests = java.util.List.of(
                    new TileRenderer.PageRequest(0, new RectF(0, 0, WIDTH, HEIGHT), new RectF(0, 0, WIDTH, HEIGHT), 0),
                    new TileRenderer.PageRequest(1, new RectF(0, 0, WIDTH, HEIGHT), new RectF(0, 0, WIDTH, HEIGHT), 1));
            instrumentation.runOnMainSync(() -> fixture.renderer.prefetchPages(requests, 991L, 4));
            long deadline = android.os.SystemClock.elapsedRealtime() + 10000;
            while (fixture.shared.snapshot(fixture.renderer).size() < 24 && android.os.SystemClock.elapsedRealtime() < deadline) {
                check(fixture.shared.usedBytes() + fixture.shared.reservedBytes() <= fixture.shared.limitBytes(),
                        "Retained plus pending output exceeded cap");
                android.os.SystemClock.sleep(20);
            }
            check(fixture.shared.snapshot(fixture.renderer).size() == 24,
                    "Stationary prefetch did not fill beyond the first four-tile batch");
        }
    }
    private static final int WIDTH = 1988;
    private static final int HEIGHT = 3056;
    private static final float SCALE = 1080f / WIDTH;
    private static final float DISPLAY_HEIGHT = HEIGHT * SCALE;
    private static final RectF FIRST = new RectF(2, 2, 1078, DISPLAY_HEIGHT - 2);
    private static final RectF SECOND = new RectF(2, DISPLAY_HEIGHT + 14, 1078, 2098);

    private RasterRenderingTests() { }

    public static void splitSpreadClipsSourceTilesAndKeepsPageIdentity(Instrumentation instrumentation) {
        try (RasterDocument document = new RasterDocument(1301, 1000, true)) {
            Context context = instrumentation.getTargetContext();
            AtomicReference<ComicCanvasView> created = new AtomicReference<>();
            ReaderGeometryTests.onMain(instrumentation, () -> created.set(new ComicCanvasView(context)));
            ComicCanvasView view = created.get();
            AtomicReference<String> error = new AtomicReference<>();
            TileRenderer renderer = new TileRenderer(context, document, () -> { }, error::set, null);
            Bitmap output = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888);
            try {
                ReadingProgress progress = new ReadingProgress();
                progress.uri = document.key();
                progress.zoomMode = ComicCanvasView.FIT_PAGE;
                ReaderGeometryTests.onMain(instrumentation, () -> {
                    view.layout(0, 0, 800, 600);
                    view.setDocument(renderer, document.pages(), progress, true, false);
                    check(view.isAtDocumentStart(), "First half was not the start");
                    check(!view.isAtDocumentEnd(), "First half was prematurely the end");
                });
                awaitSplitPixel(instrumentation, view, output, error, Color.RED);
                ReaderGeometryTests.onMain(instrumentation, () -> {
                    check(view.canMovePaged(1), "Could not navigate to second half");
                    view.movePaged(1);
                    check(view.page() == 0 && view.pageEnd() == 0, "Split changed the physical page");
                    check(!view.isAtDocumentStart() && view.isAtDocumentEnd(), "Wrong second half boundary");
                    check(!view.canMovePaged(1), "Last half wrapped to another page");
                });
                awaitSplitPixel(instrumentation, view, output, error, Color.BLUE);
                ReaderGeometryTests.onMain(instrumentation, () -> {
                    view.setRightToLeft(true);
                    view.showPage(0, 0f);
                    check(view.isAtDocumentStart(), "Physical jump did not restore the reading-first half");
                });
                awaitSplitPixel(instrumentation, view, output, error, Color.BLUE);
                ReaderGeometryTests.onMain(instrumentation, () -> {
                    view.movePaged(1);
                    check(view.canMovePaged(-1), "Second half had no previous step");
                });
                awaitSplitPixel(instrumentation, view, output, error, Color.RED);
                ReaderGeometryTests.onMain(instrumentation, () -> {
                    view.movePaged(-1);
                    check(view.isAtDocumentStart(), "Reverse step did not return to first half");
                    view.setSplitWidePages(false);
                    check(view.isAtDocumentStart() && view.isAtDocumentEnd(),
                            "Disabling split did not restore whole-page traversal");
                    // A header read can fail indefinitely. Its estimate must not block either
                    // direction or manufacture a split. This step tests navigation, not decoding.
                    PageInfo estimated = new PageInfo("estimated.png", 1301, 1000, false);
                    var provisional = new java.util.ArrayList<>(List.of(estimated, estimated, estimated));
                    view.setDocument(renderer, provisional, progress, true, false);
                    check(view.isAtDocumentStart() && view.canMovePaged(1),
                            "Unknown first-page dimensions blocked forward navigation");
                    view.movePaged(1);
                    check(view.page() == 1 && view.canMovePaged(-1) && view.canMovePaged(1),
                            "An unmeasured middle page blocked traversal");
                    view.movePaged(-1);
                    check(view.page() == 0, "Backward navigation from an unmeasured page failed");
                    view.showPage(2, 0f);
                    check(view.isAtDocumentEnd() && view.canMovePaged(-1),
                            "Unknown final-page dimensions blocked the boundary");
                    provisional.set(2, document.page(0));
                    view.onPageInfoChanged();
                    check(!view.isAtDocumentEnd() && view.canMovePaged(1),
                            "Measured wide dimensions did not enable the second half");
                    view.movePaged(1);
                    check(view.page() == 2 && view.isAtDocumentEnd(),
                            "The newly measured half changed the physical page");
                });
            } finally {
                ReaderGeometryTests.onMain(instrumentation, () -> {
                    view.clearDocument();
                    renderer.close();
                });
                output.recycle();
            }
        }
    }

    private static void awaitSplitPixel(Instrumentation instrumentation, ComicCanvasView view,
            Bitmap output, AtomicReference<String> error, int expected) {
        long deadline = SystemClock.elapsedRealtime() + 10_000L;
        do {
            ReaderGeometryTests.onMain(instrumentation, () -> view.draw(new Canvas(output)));
            check(error.get() == null, "Decoder error: " + error.get());
            if (output.getPixel(400, 300) == expected) {
                // Both points are outside the centered crop but inside the tile's projected excess.
                check(output.getPixel(170, 300) == Color.BLACK &&
                        output.getPixel(630, 300) == Color.BLACK,
                        "A source tile leaked beyond the selected half");
                return;
            }
            SystemClock.sleep(20L);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Selected half did not render the expected color");
    }

    public static void backwardTurn(Instrumentation instrumentation) {
        try (Fixture fixture = new Fixture(instrumentation)) {
            fixture.awaitReady(single(0), FIRST);
            fixture.awaitReady(single(1), FIRST);
            fixture.draw(single(0));
            check(fixture.white(FIRST), "Backward turn exposed dark placeholders");
            check(fixture.shared.usedBytes() <= fixture.shared.limitBytes(), "Buffer exceeded cap");
            instrumentation.runOnMainSync(fixture.renderer::trimMemory);
            check(fixture.shared.snapshot(fixture.renderer).isEmpty(), "Trim retained pixels");
        }
    }

    public static void samplingTransitions(Instrumentation instrumentation) {
        // A budget reduction sticks when returning from split to single. An actual change
        // in zoom target, however, must immediately draw the previous level in both directions.
        RenderMetrics metrics = new RenderMetrics();
        metrics.start(SystemClock.elapsedRealtimeNanos());
        try (Fixture fixture = new Fixture(instrumentation, RenderTuning.READER, metrics)) {
            fixture.awaitReady(split(), FIRST, SECOND);
            fixture.draw(single(0));
            check(metrics.missingFraction() == 0 && fixture.white(FIRST),
                    "Removing the second page discarded the retained resolution");
        }
        RectF half = new RectF(0, 0, 540, DISPLAY_HEIGHT / 2);
        RectF interior = new RectF(2, 2, 538, half.bottom - 2);
        List<TileRenderer.PageRequest> smaller = List.of(new TileRenderer.PageRequest(0, half, half));
        checkTransition(instrumentation, smaller, interior, single(0), FIRST);
        checkTransition(instrumentation, single(0), FIRST, smaller, interior);
    }

    private static void checkTransition(Instrumentation instrumentation,
            List<TileRenderer.PageRequest> from, RectF before,
            List<TileRenderer.PageRequest> to, RectF after) {
        RenderMetrics metrics = new RenderMetrics();
        metrics.start(SystemClock.elapsedRealtimeNanos());
        try (Fixture fixture = new Fixture(instrumentation, RenderTuning.READER, metrics)) {
            fixture.awaitReady(from, before);
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            fixture.shared.scheduler().execute(fixture.renderer, new RenderScheduler.Work(0) {
                @Override public void run() {
                    try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
            });
            try {
                fixture.draw(to);
                check(metrics.missingFraction() > .99, "Fixture did not change resolution");
                check(metrics.uncoveredFraction() < .00001 && fixture.white(after),
                        "Cached fallback left exposed pixels during a scale change");
            } finally { release.countDown(); }
            fixture.awaitReady(to, after);
        }
    }

    public static void fallbackCoverageMetrics(Instrumentation instrumentation) {
        RenderMetrics metrics = new RenderMetrics();
        Bitmap coarse = Bitmap.createBitmap(768, 768, Bitmap.Config.ARGB_8888);
        Bitmap fine = Bitmap.createBitmap(768, 768, Bitmap.Config.ARGB_8888);
        coarse.eraseColor(Color.WHITE); fine.eraseColor(Color.WHITE);
        try (Fixture fixture = new Fixture(instrumentation, RenderTuning.READER, metrics)) {
            check(fixture.shared.offer(fixture.renderer, new TileKey(0, 2, .5f, 0, 0, WIDTH, HEIGHT), coarse, true),
                    "Could not seed partial coarse coverage");
            check(fixture.shared.offer(fixture.renderer, new TileKey(0, 1, 1, 0, 0, WIDTH, HEIGHT), fine, true),
                    "Could not seed overlapping fine coverage");
            metrics.start(SystemClock.elapsedRealtimeNanos());
            fixture.draw(List.of(new TileRenderer.PageRequest(0,
                    new RectF(0, 0, WIDTH / 4f, HEIGHT / 4f), new RectF(200, 0, WIDTH / 4f, HEIGHT / 4f))));
            double expected = 1 - (384.0 - 200) * 384 / ((WIDTH / 4.0 - 200) * (HEIGHT / 4.0));
            check(Math.abs(metrics.uncoveredFraction() - expected) < .00001,
                    "Overlapping cached tiles hid uncovered pixels or ignored the viewport clip");
            check(fixture.output.getPixel(250, 100) == Color.WHITE && fixture.output.getPixel(450, 700) != Color.WHITE,
                    "Coverage diagnostics do not match the actual drawn pixels");
        } finally { coarse.recycle(); fine.recycle(); }
    }

    private static List<TileRenderer.PageRequest> single(int page) {
        return List.of(request(page, 0f));
    }

    private static List<TileRenderer.PageRequest> split() {
        return List.of(request(0, 0f), request(1, DISPLAY_HEIGHT + 12f));
    }

    private static TileRenderer.PageRequest request(int page, float top) {
        return new TileRenderer.PageRequest(page,
                new RectF(0, top, 1080, top + DISPLAY_HEIGHT), new RectF(0, 0, 1080, 2100));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Fixture implements AutoCloseable {
        final Instrumentation instrumentation;
        final RenderCoordinator shared;
        final AtomicReference<String> error = new AtomicReference<>();
        final Bitmap output = Bitmap.createBitmap(1080, 2100, Bitmap.Config.ARGB_8888);
        final RasterDocument document = new RasterDocument();
        final TileRenderer renderer;
        final RenderMetrics metrics;

        Fixture(Instrumentation instrumentation) {
            this(instrumentation, RenderTuning.READER);
        }
        Fixture(Instrumentation instrumentation, RenderTuning tuning) {
            this(instrumentation, tuning, null);
        }
        Fixture(Instrumentation instrumentation, RenderTuning tuning, RenderMetrics metrics) {
            this.instrumentation = instrumentation;
            this.metrics = metrics;
            shared = new RenderCoordinator(512L * 1024L * 1024L, BufferingPolicy.HIGH,
                    () -> true, () -> 0L, tuning, metrics);
            renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                    () -> { }, error::set, shared, 32 * 1024);
        }

        void draw(List<TileRenderer.PageRequest> requests) {
            instrumentation.runOnMainSync(() -> {
                output.eraseColor(Color.BLACK);
                if (metrics != null) metrics.beginFrame(SystemClock.elapsedRealtimeNanos());
                renderer.drawPages(new Canvas(output), requests);
                if (metrics != null) metrics.endFrame();
            });
            check(error.get() == null, "Decoder error: " + error.get());
        }

        void awaitReady(List<TileRenderer.PageRequest> requests, RectF... areas) {
            long deadline = SystemClock.elapsedRealtime() + 10_000L;
            do {
                draw(requests);
                boolean ready = metrics == null || metrics.missingFraction() == 0;
                for (RectF area : areas) ready &= white(area);
                if (ready) return;
                SystemClock.sleep(20L);
            } while (SystemClock.elapsedRealtime() < deadline);
            throw new AssertionError("Raster tiles did not become ready");
        }

        boolean white(RectF area) {
            for (int y = (int) area.top; y < area.bottom; y += 19) {
                for (int x = (int) area.left; x < area.right; x += 19) {
                    if (output.getPixel(x, y) != Color.WHITE) return false;
                }
            }
            return true;
        }

        @Override public void close() {
            instrumentation.runOnMainSync(renderer::close);
            check(shared.snapshot(renderer).isEmpty(), "Closed renderer retained pixels");
            document.close();
            output.recycle();
        }
    }

    /** Same image stream surface as a CBZ page, without a private comic fixture. */
    private static final class RasterDocument implements ComicDocument {
        private final List<PageInfo> pages;
        private final byte[] image;

        RasterDocument() {
            this(WIDTH, HEIGHT, false);
        }

        RasterDocument(int width, int height, boolean twoColors) {
            PageInfo first = new PageInfo("page-0.png", width, height);
            pages = twoColors ? List.of(first) : List.of(first, new PageInfo("page-1.png", width, height));
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            try {
                if (twoColors) {
                    bitmap.eraseColor(Color.BLUE);
                    android.graphics.Paint paint = new android.graphics.Paint();
                    paint.setColor(Color.RED);
                    new Canvas(bitmap).drawRect(0, 0, width / 2, height, paint);
                } else bitmap.eraseColor(Color.WHITE);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes), "PNG encode failed");
                image = bytes.toByteArray();
            } finally {
                bitmap.recycle();
            }
        }

        @Override public Uri uri() { return Uri.parse("test:raster-regression"); }
        @Override public String key() { return "test:raster-regression"; }
        @Override public String title() { return "Raster regression"; }
        @Override public long documentSize() { return image.length; }
        @Override public long documentModified() { return 0L; }
        @Override public int count() { return pages.size(); }
        @Override public int indexedPages() { return pages.size(); }
        @Override public boolean isIndexComplete() { return true; }
        @Override public boolean suggestedRightToLeft() { return false; }
        @Override public List<PageInfo> pages() { return pages; }
        @Override public List<PageInfo> snapshotPages() { return pages; }
        @Override public PageInfo page(int index) { return pages.get(index); }
        @Override public void buildPageIndex(Context context, ProgressCallback progress,
                IndexCallback callback) { callback.onComplete(pages); }
        @Override public InputStream openPage(int index) { return new ByteArrayInputStream(image); }
        @Override public void extractPage(int index, File destination) throws IOException {
            Files.write(destination.toPath(), image);
        }
        @Override public void close() { }
    }
}
