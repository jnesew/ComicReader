package io.github.jnesew.comicviewer.render;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.SystemClock;

import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises actual bitmap accounting, replacement and cancellation without timing rankings. */
public final class PriorityBufferingTests {
    private static final long MIB = 1024L * 1024L;
    private PriorityBufferingTests() { }

    public static void replacementAndReservations() {
        RenderMetrics metrics = new RenderMetrics(); metrics.start(1);
        // A deliberately small deterministic test allowance, independent of the emulator heap.
        RenderCoordinator cache = new RenderCoordinator(16 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.reader(64), metrics);
        Object owner = new Object();
        List<Bitmap> bitmaps = new ArrayList<>();
        try {
            cache.plan(owner, Map.of(key(0), 0, key(1), 1, key(2), 1, key(3), 1));
            for (int i = 0; i < 4; i++) {
                Bitmap bitmap = tile(); bitmaps.add(bitmap);
                check(cache.reserve(owner, key(i), MIB), "Initial reservation refused");
                check(cache.publishReserved(owner, key(i), bitmap, MIB), "Initial publication refused");
            }
            cache.plan(owner, Map.of(key(0), 0, key(1), 2, key(2), 2, key(3), 2, key(4), 0));
            check(cache.reserve(owner, key(4), MIB), "Near frame could not replace farther content");
            check(cache.contains(owner, key(0)), "Replacement discarded equally near content");
            check(!cache.contains(owner, key(1)), "LRU farther content was not replaced");
            check(cache.committedBytes() <= cache.limitBytes(), "Reservation exceeded the shared ceiling");
            Bitmap next = tile(); bitmaps.add(next);
            check(cache.publishReserved(owner, key(4), next, MIB), "Reserved output did not publish");
            Bitmap history = tile(); bitmaps.add(history);
            check(!cache.offer(owner, key(8), history, true), "History displaced the prepared frame");
            cache.plan(owner, Map.of(key(0), 0, key(2), 0, key(3), 0, key(4), 0, key(5), 0));
            check(!cache.reserve(owner, key(5), MIB), "Equal-priority content churned at full capacity");
            check(cache.reservedBytes() == 0, "Denied reservation leaked pending bytes");
            check(metrics.finish(2).get("priority_replaced_bytes").longValue() == MIB,
                    "Replacement accounting did not identify displaced content");
        } finally {
            cache.clear(); for (Bitmap bitmap : bitmaps) bitmap.recycle();
        }
    }

    public static void growthRefusalPreservesUsefulTiles() {
        AtomicLong room = new AtomicLong(Long.MAX_VALUE);
        RenderMetrics metrics = new RenderMetrics(); metrics.start(1);
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> 0, RenderTuning.READER, metrics, room::get);
        Object owner = new Object();
        Bitmap near = tile(), far = tile(), middle = tile();
        try {
            cache.plan(owner, Map.of(key(0), 0, key(1), 2, key(2), 1, key(3), 0));
            cache.put(owner, key(0), near);
            cache.put(owner, key(1), far);
            cache.put(owner, key(2), middle);
            long visible = cache.pixelLimitBytes() - 3 * MIB;
            check(cache.reserveDecode(visible), "Failed to fill the session");
            room.set(MIB - 1);
            check(!cache.reserve(owner, key(3), MIB) && cache.usedBytes() == 3 * MIB,
                    "Rejected growth displaced prepared tiles");
            check(cache.reservedBytes() == 0, "Rejected replacement retained a reservation");
            cache.releaseDecode(visible);
            room.set(-1);
            for (int i = 0; i < 10; i++) {
                check(!cache.reserve(owner, key(3), MIB), "Native deficit admitted optional work");
            }
            check(cache.usedBytes() == 2 * MIB && !cache.contains(owner, key(1)),
                    "Small repeated deficit should release only the farthest tile");
            room.set(-MIB - 1);
            check(!cache.beginSpeculativeDecode() && cache.usedBytes() == MIB &&
                    cache.contains(owner, key(0)), "Growing deficit failed to protect the nearest tile");
            room.set(MIB);
            check(cache.reserve(owner, key(3), MIB), "Recovered headroom did not admit a tile");
            cache.release(MIB);
            room.set(BufferingPolicy.PRESSURE);
            check(!cache.beginSpeculativeDecode() && cache.usedBytes() == 0, "Pressure retained tiles");
            Map<String, Number> result = metrics.finish(2);
            check(result.get("growth_refusals").intValue() == 1 &&
                    result.get("native_refusals").intValue() == 11 &&
                    result.get("pressure_refusals").intValue() == 1 &&
                    result.get("guard_trims").intValue() == 3 &&
                    result.get("guard_trimmed_bytes").longValue() == 3 * MIB,
                    "Guard counters did not distinguish refusal from eviction");
        } finally {
            cache.clear(); near.recycle(); far.recycle(); middle.recycle();
        }
    }

    public static void visibleTrimSeparatesOwners() {
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.STANDARD, () -> true, () -> 0);
        Object first = new Object(), second = new Object();
        RenderCoordinator.VisibleTiles a = cache.visibleTiles(first, 2048);
        RenderCoordinator.VisibleTiles b = cache.visibleTiles(second, 2048);
        List<Bitmap> pixels = new ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) pixels.add(tile());
            b.put(key(0), pixels.get(0));
            a.put(key(1), pixels.get(1));
            a.put(key(2), pixels.get(2));
            cache.visibleDemand(first, java.util.Set.of(key(1)));
            a.put(key(3), pixels.get(3));
            check(a.get(key(2)) == null && a.get(key(1)) == pixels.get(1) &&
                    a.get(key(3)) == pixels.get(3), "Trim did not respect visible demand");
            check(b.get(key(0)) == pixels.get(0) && cache.pixelBytes() == 3 * MIB,
                    "Per-owner trim discarded another document or miscounted its bytes");
            cache.removeOwner(first);
            check(cache.pixelBytes() == MIB, "Closing one owner changed another owner's accounting");
        } finally {
            cache.removeOwner(first);
            cache.removeOwner(second);
            for (Bitmap bitmap : pixels) bitmap.recycle();
        }
    }

    public static void neighborRetentionHonorsPressure() {
        for (RenderTuning tuning : List.of(RenderTuning.READER,
                RenderTuning.turnProbe(RenderTuning.TurnExperiment.KEEP_NEIGHBORS))) {
            AtomicLong room = new AtomicLong(Long.MAX_VALUE);
            RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                    () -> 0, tuning, null, room::get);
            Object owner = new Object();
            Bitmap near = tile(), far = tile();
            try {
                cache.visibleDemand(owner, java.util.Set.of(key(0)));
                cache.put(owner, key(1), near);
                cache.put(owner, key(4), far);
                room.set(-MIB);
                check(!cache.beginSpeculativeDecode(), "Native deficit admitted a decode");
                check(cache.usedBytes() == MIB, "Experiment changed the pressure target");
                check(cache.contains(owner, key(1)) == (tuning != RenderTuning.READER),
                        "Neighbor experiment and ordinary LRU did not select the expected survivors");
                room.set(BufferingPolicy.PRESSURE);
                check(!cache.beginSpeculativeDecode() && cache.usedBytes() == 0,
                        "Experiment retained optional pixels under full pressure");
            } finally {
                cache.removeOwner(owner);
                near.recycle();
                far.recycle();
            }
        }
    }

    public static void predictAfterReverseJump(Instrumentation instrumentation) {
        BlockingDocument document = new BlockingDocument(false, 3);
        RenderTuning tuning = RenderTuning.turnProbe(RenderTuning.TurnExperiment.PREDICT_AT_START);
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, tuning, null);
        AtomicReference<String> error = new AtomicReference<>();
        Bitmap output = tile();
        try (TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                () -> { }, error::set, cache)) {
            instrumentation.runOnMainSync(() -> {
                ComicCanvasView view = new ComicCanvasView(instrumentation.getTargetContext());
                view.setRenderExperiment(tuning, null);
                view.setBufferingLevel(BufferingPolicy.HIGH);
                ReadingProgress progress = new ReadingProgress();
                progress.uri = document.key();
                progress.readingMode = ComicCanvasView.SINGLE;
                view.setDocument(renderer, document.pages(), progress);
                view.layout(0, 0, 512, 512);
                view.showPage(2, 0);
                view.showPage(0, 0);
                view.draw(new Canvas(output));
                check(view.page() == 0 && !view.canMovePaged(-1), "Prediction changed navigation");
            });
            long deadline = SystemClock.elapsedRealtime() + 5000;
            while (cache.snapshot(renderer).isEmpty() && SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(20);
            Map<TileKey, Bitmap> prepared = cache.snapshot(renderer);
            check(!prepared.isEmpty() && prepared.keySet().stream().allMatch(tile -> tile.page() == 1),
                    "Returning to the beginning failed to prepare only the next page");
            check(error.get() == null, "Prediction reported a render error");
        } finally {
            document.close();
            output.recycle();
        }
    }

    public static void fullSessionRespectsRank() {
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0);
        Object owner = new Object();
        Bitmap bitmap = tile();
        try {
            check(cache.reserveDecode(cache.pixelLimitBytes() - MIB), "Could not constrain shared room");
            cache.plan(owner, Map.of(key(0), 1, key(1), 2, key(2), 1, key(3), 0));
            check(cache.reserve(owner, key(0), MIB) &&
                    cache.publishReserved(owner, key(0), bitmap, MIB), "First tile refused");
            check(!cache.reserve(owner, key(1), MIB), "Farther tile displaced nearer pixels");
            check(!cache.reserve(owner, key(2), MIB), "Equal rank displaced prepared pixels");
            check(!cache.reserve(owner, key(3), 2 * MIB), "Overcommitted shared pixels");
            check(cache.contains(owner, key(0)) && cache.reservedBytes() == 0,
                    "Refusal discarded useful pixels or leaked a reservation");
            check(cache.reserve(owner, key(3), MIB) && !cache.contains(owner, key(0)),
                    "Nearer request could not displace farther pixels");
            cache.release(MIB);
            cache.releaseDecode(cache.pixelLimitBytes() - MIB);
            check(cache.pixelBytes() == 0, "Session accounting did not drain");
        } finally { cache.clear(); bitmap.recycle(); }
    }

    public static void preparedFrameSkipsCoarseDecode(Instrumentation instrumentation) {
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0);
        BlockingDocument document = new BlockingDocument(false, 1);
        document.pages.set(0, new PageInfo("page", 1536, 1536));
        Bitmap output = tile();
        Bitmap prepared = tile();
        prepared.eraseColor(Color.WHITE);
        try (TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(),
                document, () -> { }, message -> { }, cache)) {
            for (int y = 0; y < 3; y++) for (int x = 0; x < 3; x++) {
                cache.put(renderer, new TileKey(0, 1, 1, x, y, 1536, 1536), prepared);
            }
            RectF page = new RectF(0, 0, 1536, 1536);
            instrumentation.runOnMainSync(() -> renderer.drawPages(new Canvas(output),
                    List.of(new TileRenderer.PageRequest(0, page, page))));
            check(output.getPixel(256, 256) == Color.WHITE && cache.usedBytes() == 0,
                    "Prepared frame was not promoted");
            check(!document.started.await(200, TimeUnit.MILLISECONDS), "Decoded a fully prepared frame");
        } catch (InterruptedException error) { throw new AssertionError(error); }
        finally { prepared.recycle(); output.recycle(); }
    }

    public static void stalePublicationAndPressure() {
        RenderCoordinator cache = new RenderCoordinator(16 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.reader(64), null);
        Object first = new Object(), second = new Object(); Bitmap bitmap = tile();
        try {
            cache.plan(first, Map.of(key(0), 0)); cache.plan(second, Map.of(key(1), 0));
            check(cache.reserve(first, key(0), MIB), "First owner reservation refused");
            check(cache.reserve(second, key(1), MIB), "Second owner reservation refused");
            cache.cancelPlan(first);
            check(!cache.publishReserved(first, key(0), bitmap, MIB), "Cancelled plan published");
            check(cache.reservedBytes() == MIB, "Cancellation released another owner's reservation");
            cache.setForeground(false);
            check(!cache.publishReserved(second, key(1), bitmap, MIB), "Background result published");
            check(cache.committedBytes() == 0, "Background publication retained pending output");
            cache.setForeground(true); cache.onMemoryPressure();
            cache.plan(first, Map.of(key(0), 0));
            check(!cache.reserve(first, key(0), MIB), "Pressure cooldown authorized replacement work");
        } finally { cache.clear(); bitmap.recycle(); }
    }

    public static void visibleGapsFollowCurrentViewport(Instrumentation instrumentation) {
        BlockingDocument document = new BlockingDocument(true, 5);
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0);
        TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                () -> { }, message -> { throw new AssertionError(message); }, cache);
        Bitmap output = tile();
        Bitmap fallback = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        RectF full = new RectF(0, 0, 512, 512);
        RectF edge = new RectF(0, 0, 512, 32);
        TileRenderer.PageRequest first = new TileRenderer.PageRequest(1, full, full);
        TileRenderer.PageRequest covered = new TileRenderer.PageRequest(2, full, full);
        try {
            cache.put(renderer, new TileKey(2, 1, .5f, 0, 0, 512, 512), fallback);
            instrumentation.runOnMainSync(() -> renderer.drawPages(new Canvas(output), List.of(first)));
            check(document.started.await(5, TimeUnit.SECONDS), "Visible decode did not start");
            instrumentation.runOnMainSync(() -> {
                Canvas canvas = new Canvas(output);
                renderer.drawPages(canvas, List.of(first, covered,
                        new TileRenderer.PageRequest(3, full, full), new TileRenderer.PageRequest(4, full, edge)));
                // The same four keys remain visible, but page 4 now has the largest hole.
                renderer.drawPages(canvas, List.of(first, covered,
                        new TileRenderer.PageRequest(3, full, edge), new TileRenderer.PageRequest(4, full, full)));
                renderer.prefetchPages(List.of(new TileRenderer.PageRequest(0, full, full)), 10, 1);
            });
            check(cache.reservedBytes() == 0, "Optional output reserved ahead of visible work");
            document.proceed.countDown();
            awaitBuffered(cache, renderer);
            check(document.decodedPages.equals(List.of(1, 4, 3, 2, 0)),
                    "Expected current gaps before sharpening and prefetch, got " + document.decodedPages);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        } finally {
            document.proceed.countDown();
            instrumentation.runOnMainSync(renderer::close);
            document.close(); output.recycle(); fallback.recycle();
            check(cache.committedBytes() == 0, "Visible work left a reservation");
        }
    }

    public static void consecutivePlansOnly(Instrumentation instrumentation) {
        for (String path : List.of("same", "cancel", "different", "ordinary", "pressure", "absent")) {
            BlockingDocument document = new BlockingDocument(true, 2);
            AtomicLong now = new AtomicLong();
            RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                    () -> true, now::get, RenderTuning.READER, null);
            RectF full = new RectF(0, 0, 512, 512);
            List<TileRenderer.PageRequest> first = List.of(new TileRenderer.PageRequest(0, full, full));
            try (TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                    () -> { }, message -> { throw new AssertionError(message); }, cache)) {
                TileRenderer strip = path.equals("ordinary") ? null : renderer;
                instrumentation.runOnMainSync(() -> TileRenderer.prefetchFrames(Map.of(renderer, first), 1, 1, strip));
                check(document.started.await(5, TimeUnit.SECONDS), "Prefetch did not start");
                instrumentation.runOnMainSync(() -> {
                    if (path.equals("cancel")) renderer.cancelPrefetch();
                    if (path.equals("pressure")) {
                        cache.onMemoryPressure();
                        now.set(31_000);
                    }
                    boolean missing = path.equals("different") || path.equals("absent");
                    var next = missing ? List.of(new TileRenderer.PageRequest(1, full, full)) : first;
                    // Motion within one signature bucket can also drop the exact tile.
                    TileRenderer.prefetchFrames(Map.of(renderer, next), path.equals("absent") ? 1 : 2, 1, strip);
                    TileRenderer.prefetchFrames(Map.of(renderer, first), 3, 1, strip);
                });
                document.proceed.countDown();
                awaitBuffered(cache, renderer);
                check(document.calls.get() == (path.equals("same") ? 1 : 2),
                        "Incorrect prefetch acceptance for " + path + ": " + document.calls);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            } finally {
                document.proceed.countDown();
                document.close();
                check(cache.pixelBytes() == 0, "Surviving task leaked pixels");
            }
        }
    }

    public static void motionDefersOnlyCoveredDetail(Instrumentation instrumentation) {
        BlockingDocument document = new BlockingDocument(false, 2);
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.experiment(RenderTuning.Experiment.COVERAGE), null);
        Bitmap output = tile(), fallback = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        RectF full = new RectF(0, 0, 512, 512);
        CountDownLatch redraw = new CountDownLatch(1);
        try (TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                redraw::countDown, message -> { throw new AssertionError(message); }, cache)) {
            cache.put(renderer, new TileKey(0, 1, .5f, 0, 0, 512, 512), fallback);
            var requests = Map.of(renderer, List.of(new TileRenderer.PageRequest(0, full, full),
                    new TileRenderer.PageRequest(1, full, full)));
            instrumentation.runOnMainSync(() -> TileRenderer.drawFrame(new Canvas(output), requests, true));
            check(redraw.await(5, TimeUnit.SECONDS), "No follow-up draw after deferring detail");
            long deadline = SystemClock.elapsedRealtime() + 5000;
            while (cache.hasVisibleWork() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10);
            check(document.decodedPages.equals(List.of(1)), "Uncovered work was delayed or refinement ran early");
            instrumentation.runOnMainSync(() -> TileRenderer.drawFrame(new Canvas(output), requests, false));
            deadline = SystemClock.elapsedRealtime() + 5000;
            while (cache.hasVisibleWork() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10);
            check(document.decodedPages.equals(List.of(1, 0)), "Detail did not recover when movement stopped");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        } finally {
            output.recycle();
            fallback.recycle();
            document.close();
        }
    }

    public static void boundaryHoldResumes(Instrumentation instrumentation) {
        BlockingDocument document = new BlockingDocument(false, 1);
        RenderMetrics metrics = new RenderMetrics();
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.experiment(RenderTuning.Experiment.BOUNDARY), metrics);
        RectF full = new RectF(0, 0, 512, 512);
        var plan = List.of(new TileRenderer.PageRequest(0, full, full));
        try (TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                () -> { }, message -> { throw new AssertionError(message); }, cache)) {
            metrics.start(SystemClock.elapsedRealtimeNanos());
            instrumentation.runOnMainSync(() -> {
                renderer.holdPrefetch(true);
                renderer.prefetchPages(plan, 1, 1);
                cache.workFinished();
            });
            instrumentation.waitForIdleSync();
            check(cache.committedBytes() == 0 && document.calls.get() == 0, "Held plan started optional work");
            check(metrics.snapshot(SystemClock.elapsedRealtimeNanos()).get("boundary_holds").intValue() > 0,
                    "No eligible work was held");
            instrumentation.runOnMainSync(() -> {
                renderer.holdPrefetch(false);
                renderer.prefetchPages(plan, 1, 1);
            });
            awaitBuffered(cache, renderer);
            check(document.calls.get() == 1, "Held plan did not resume exactly once");
        } finally { document.close(); }
    }

    public static void transitionResumesWithCoverage(Instrumentation instrumentation) {
        BlockingDocument outgoing = new BlockingDocument(false, 1), incoming = new BlockingDocument(false, 1);
        RenderMetrics metrics = new RenderMetrics();
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.experiment(RenderTuning.Experiment.TRANSITION), metrics);
        Bitmap output = tile(), fallback = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        RectF full = new RectF(0, 0, 512, 512);
        try (TileRenderer a = new TileRenderer(instrumentation.getTargetContext(), outgoing,
                     () -> { }, message -> { throw new AssertionError(message); }, cache);
             TileRenderer b = new TileRenderer(instrumentation.getTargetContext(), incoming,
                     () -> { }, message -> { throw new AssertionError(message); }, cache)) {
            cache.put(a, new TileKey(0, 1, .5f, 0, 0, 512, 512), fallback);
            var requests = Map.of(a, List.of(new TileRenderer.PageRequest(0, new RectF(0, -256, 512, 256), full)),
                    b, List.of(new TileRenderer.PageRequest(0, new RectF(0, 256, 512, 768), full)));
            metrics.start(SystemClock.elapsedRealtimeNanos());
            for (int pass = 0; pass < 2; pass++) {
                instrumentation.runOnMainSync(() -> {
                    metrics.beginFrame(SystemClock.elapsedRealtimeNanos());
                    TileRenderer.drawFrame(new Canvas(output), requests, true, b);
                    metrics.endFrame();
                });
                long deadline = SystemClock.elapsedRealtime() + 5000;
                while (cache.hasVisibleWork() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10);
                check(incoming.calls.get() == 1 && outgoing.calls.get() == pass,
                        "Outgoing detail must resume as soon as incoming coverage exists");
            }
        } finally {
            outgoing.close(); incoming.close(); output.recycle(); fallback.recycle();
        }
    }

    public static void jumpRetentionYieldsToPressure() {
        RenderCoordinator cache = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.READER, null);
        Object owner = new Object();
        Bitmap existing = tile();
        try {
            check(cache.reserveDecode(cache.pixelLimitBytes() - MIB), "Could not constrain session");
            cache.put(owner, key(1), existing);
            cache.plan(owner, Map.of(key(3), 0));
            check(!cache.reserve(owner, key(3), MIB, 1) && cache.contains(owner, key(1)),
                    "Optional work displaced the return page");
            check(cache.reserve(owner, key(3), MIB, -1), "Retention persisted after reset");
            cache.release(MIB);
            cache.put(owner, key(1), existing);
            check(cache.reserveDecode(MIB) && !cache.contains(owner, key(1)), "Retention blocked visible work");
            cache.releaseDecode(cache.pixelLimitBytes());
            cache.put(owner, key(1), existing);
            cache.onMemoryPressure();
            check(cache.pixelBytes() == 0, "Pressure left protected pixels");
        } finally { cache.clear(); existing.recycle(); }
    }

    public static void runningPrefetchBecomesVisible(Instrumentation instrumentation) {
        BlockingDocument document = new BlockingDocument();
        RenderCoordinator shared = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.READER, null);
        AtomicReference<String> error = new AtomicReference<>();
        CountDownLatch redraw = new CountDownLatch(1);
        TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                redraw::countDown, error::set, shared);
        Bitmap output = tile();
        List<TileRenderer.PageRequest> request = List.of(new TileRenderer.PageRequest(0,
                new RectF(0, 0, 512, 512), new RectF(0, 0, 512, 512)));
        try {
            instrumentation.runOnMainSync(() -> renderer.prefetchPages(request, 1, 1));
            try { check(document.started.await(5, TimeUnit.SECONDS), "Prefetch did not enter decoder"); }
            catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            instrumentation.runOnMainSync(() -> {
                renderer.cancelPrefetch();
                renderer.drawPages(new Canvas(output), request);
            });
            document.proceed.countDown();
            try { check(redraw.await(5, TimeUnit.SECONDS), "Promotion did not request a visible redraw"); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            instrumentation.runOnMainSync(() -> renderer.drawPages(new Canvas(output), request));
            check(output.getPixel(256, 256) == Color.WHITE, "Visible request never received the running tile");
            check(document.calls.get() == 1, "Navigation decoded the same running tile again");
            check(error.get() == null, "Unexpected render error: " + error.get());
            check(shared.reservedBytes() == 0, "Promotion leaked a reservation");
        } finally {
            document.proceed.countDown();
            instrumentation.runOnMainSync(renderer::close); document.close(); output.recycle();
            check(shared.committedBytes() == 0, "Closing retained output or reservations");
        }
    }

    public static void prefetchRecoversAfterAdmissionOutOfMemory(Instrumentation instrumentation) {
        AtomicInteger samples = new AtomicInteger();
        AtomicLong now = new AtomicLong(1_000L);
        RenderMetrics metrics = new RenderMetrics(); metrics.start(1);
        RenderCoordinator shared = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> {
                    // Reserve checks once, then admission checks before and after taking the permit.
                    if (samples.incrementAndGet() == 3) throw new OutOfMemoryError("Memory sample failed");
                    return true;
                }, now::get, RenderTuning.READER, metrics);
        BlockingDocument document = new BlockingDocument(false, 1);
        AtomicReference<String> error = new AtomicReference<>();
        TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                () -> { }, error::set, shared);
        RectF frame = new RectF(0, 0, 512, 512);
        List<TileRenderer.PageRequest> request = List.of(new TileRenderer.PageRequest(0, frame, frame));
        Bitmap output = tile();
        try {
            instrumentation.runOnMainSync(() -> renderer.prefetchPages(request, 1, 1));
            long deadline = SystemClock.elapsedRealtime() + 5_000;
            while ((shared.enabled() || shared.reservedBytes() != 0) &&
                    SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20);
            check(!shared.enabled(), "Injected OOM did not activate pressure cooldown");
            check(shared.reservedBytes() == 0, "Failed admission leaked its output reservation");
            check(document.calls.get() == 0, "Failed admission reached the decoder");
            check(metrics.snapshot(2).get("render_failures").longValue() == 1,
                    "The renderer did not handle exactly one injected OOM");
            shared.setForeground(false);
            shared.setForeground(true);
            check(!shared.enabled(), "Resume bypassed the pressure cooldown");
            now.addAndGet(30_000);
            instrumentation.runOnMainSync(() -> renderer.prefetchPages(request, 2, 1));
            awaitBuffered(shared, renderer);
            check(document.calls.get() == 1, "Prefetch did not recover without reopening the renderer");
            instrumentation.runOnMainSync(() -> renderer.drawPages(new Canvas(output), request));
            check(output.getPixel(256, 256) == Color.WHITE && document.calls.get() == 1,
                    "Recovered prefetch was not promoted without another decode");
            check(shared.usedBytes() == 0 && shared.pixelBytes() == MIB,
                    "Promotion did not transfer optional pixels into visible storage");
            check(error.get() == null, "Optional work showed a visible render error");
        } finally {
            instrumentation.runOnMainSync(renderer::close);
            document.close();
            output.recycle();
            check(shared.committedBytes() == 0, "Recovered renderer retained output or reservations");
        }
    }

    public static void manualZoomPreparesTheNextVisibleCrop(Instrumentation instrumentation) {
        BlockingDocument document = new BlockingDocument(false, 2);
        RenderMetrics metrics = new RenderMetrics(); metrics.start(SystemClock.elapsedRealtimeNanos());
        RenderCoordinator shared = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.READER, metrics);
        AtomicReference<ComicCanvasView> view = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                () -> { }, error::set, shared);
        Bitmap output = tile();
        try {
            instrumentation.runOnMainSync(() -> {
                ComicCanvasView canvas = new ComicCanvasView(instrumentation.getTargetContext());
                canvas.setRenderExperiment(RenderTuning.READER, metrics);
                canvas.setBufferingLevel(BufferingPolicy.HIGH);
                ReadingProgress progress = new ReadingProgress(); progress.uri = document.key();
                progress.readingMode = ComicCanvasView.SINGLE; progress.zoomMode = ComicCanvasView.MANUAL; progress.zoom = 4;
                canvas.setDocument(renderer, document.pages(), progress); canvas.layout(0, 0, 512, 512);
                view.set(canvas); canvas.draw(new Canvas(output));
            });
            long deadline = SystemClock.elapsedRealtime() + 5_000;
            do {
                if (shared.snapshot(renderer).keySet().stream().filter(key -> key.page() == 1).count() == 2) break;
                SystemClock.sleep(20);
            } while (SystemClock.elapsedRealtime() < deadline);
            check(shared.snapshot(renderer).keySet().stream().filter(key -> key.page() == 1).count() == 2,
                    "Next manual-zoom frame was not prepared");
            instrumentation.runOnMainSync(() -> {
                view.get().showPage(1, 0); view.get().draw(new Canvas(output));
                check(metrics.missingFraction() == 0, "Prefetch prepared a different source crop than the next frame");
            });
            check(error.get() == null, "Unexpected render error: " + error.get());
        } finally {
            instrumentation.runOnMainSync(() -> { if (view.get() != null) view.get().clearDocument(); renderer.close(); });
            document.close(); output.recycle();
            check(shared.committedBytes() == 0, "Closing the zoomed view retained reservations");
        }
    }

    public static void replacedPrefetchWaitsForNearerUseOrNewGeneration(Instrumentation instrumentation) {
        BlockingDocument document = new BlockingDocument(false, 1);
        RenderCoordinator shared = new RenderCoordinator(256 * MIB, BufferingPolicy.HIGH,
                () -> true, () -> 0, RenderTuning.READER, null);
        TileRenderer renderer = new TileRenderer(instrumentation.getTargetContext(), document,
                () -> { }, message -> { throw new AssertionError(message); }, shared);
        RenderCoordinator.VisibleTiles visible = shared.visibleTiles(renderer, 4096);
        RectF frame = new RectF(0, 0, 512, 512);
        List<TileRenderer.PageRequest> farther = List.of(new TileRenderer.PageRequest(0, frame, frame, 1));
        List<TileRenderer.PageRequest> nearer = List.of(new TileRenderer.PageRequest(0, frame, frame, 0));
        try {
            instrumentation.runOnMainSync(() -> renderer.prefetchPages(farther, 7, 1));
            awaitBuffered(shared, renderer);
            instrumentation.runOnMainSync(() -> {
                check(visible.adoptOptional(key(0)) != null, "Prepared tile was missing");
                visible.evictAll();
            });
            SystemClock.sleep(150);
            check(document.calls.get() == 1, "A displaced optional tile was decoded repeatedly in one window");
            instrumentation.runOnMainSync(() -> renderer.prefetchPages(nearer, 7, 1));
            awaitBuffered(shared, renderer);
            check(document.calls.get() == 2, "A strictly nearer frame could not prepare its tile");
            instrumentation.runOnMainSync(() -> {
                check(visible.adoptOptional(key(0)) != null, "Prepared tile was missing");
                visible.evictAll();
            });
            SystemClock.sleep(150);
            check(document.calls.get() == 2, "Near-frame replacement started a refill loop");
            instrumentation.runOnMainSync(() -> renderer.prefetchPages(nearer, 8, 1));
            awaitBuffered(shared, renderer);
            check(document.calls.get() == 3, "A new generation could not retry useful output");
        } finally {
            instrumentation.runOnMainSync(renderer::close); document.close();
            check(shared.committedBytes() == 0, "Closing the generation test leaked pending output");
        }
    }

    private static void awaitBuffered(RenderCoordinator cache, TileRenderer renderer) {
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        while (!cache.contains(renderer, key(0)) && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20);
        check(cache.contains(renderer, key(0)), "Optional tile did not become ready");
    }

    private static Bitmap tile() { return Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888); }
    private static TileKey key(int page) { return new TileKey(page, 1, 1, 0, 0, 512, 512); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }

    private static final class BlockingDocument implements ComicDocument {
        final CountDownLatch started = new CountDownLatch(1), proceed = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final List<Integer> decodedPages = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<PageInfo> pages = new ArrayList<>();
        final boolean blocking;
        BlockingDocument() { this(true, 1); }
        BlockingDocument(boolean blocking, int count) {
            this.blocking = blocking;
            for (int i = 0; i < count; i++) pages.add(new PageInfo("page-" + i, 512, 512));
        }
        @Override public boolean supportsRenderedTiles() { return true; }
        @Override public Bitmap renderTile(int page, Rect source, float scale) throws IOException {
            decodedPages.add(page);
            calls.incrementAndGet(); started.countDown();
            try { if (blocking && !proceed.await(5, TimeUnit.SECONDS)) throw new IOException("Test decoder timed out"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
            Bitmap bitmap = Bitmap.createBitmap((int) Math.ceil(source.width() * scale),
                    (int) Math.ceil(source.height() * scale), Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.WHITE); return bitmap;
        }
        @Override public Uri uri() { return Uri.parse("test:priority"); }
        @Override public String key() { return "test:priority"; }
        @Override public String title() { return "Priority fixture"; }
        @Override public long documentSize() { return 0; }
        @Override public long documentModified() { return 0; }
        @Override public int count() { return pages.size(); }
        @Override public int indexedPages() { return pages.size(); }
        @Override public boolean isIndexComplete() { return true; }
        @Override public boolean suggestedRightToLeft() { return false; }
        @Override public List<PageInfo> pages() { return pages; }
        @Override public List<PageInfo> snapshotPages() { return pages; }
        @Override public PageInfo page(int index) { return pages.get(index); }
        @Override public void buildPageIndex(Context context, ProgressCallback progress, IndexCallback callback) { callback.onComplete(pages); }
        @Override public void close() { }
    }
}
