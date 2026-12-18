package io.github.jnesew.comicviewer.bench;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.os.Build;
import android.os.SystemClock;

import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.render.BufferingPolicy;
import io.github.jnesew.comicviewer.render.HardwareFrame;
import io.github.jnesew.comicviewer.render.RenderCoordinator;
import io.github.jnesew.comicviewer.render.RenderMetrics;
import io.github.jnesew.comicviewer.render.RenderTuning;
import io.github.jnesew.comicviewer.render.TileRenderer;

import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Untimed first draws over known flat colors across both 768-pixel tile boundaries. */
final class SeamProbe {
    private SeamProbe() { }

    static JSONObject run(RenderBenchActivity host, ComicDocument strip, AtomicBoolean stopped) throws Exception {
        if (strip.page(1).width != 1200 || strip.page(1).height != 4000)
            throw new IllegalStateException("Unexpected strip geometry");
        RenderMetrics metrics = new RenderMetrics();
        RenderCoordinator shared = new RenderCoordinator(host, Runtime.getRuntime().maxMemory(),
                BufferingPolicy.STANDARD, RenderTuning.READER, metrics);
        AtomicReference<String> error = new AtomicReference<>();
        JSONObject result = new JSONObject();
        Bitmap output = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888);
        host.activeCache(new RenderBenchActivity.Cache(() -> shared.setForeground(false), shared::onMemoryPressure));
        boolean warning = false;
        try (TileRenderer renderer = new TileRenderer(host, strip, () -> { }, error::set, shared)) {
            metrics.start(SystemClock.elapsedRealtimeNanos());
            long until = SystemClock.elapsedRealtime() + 15000;
            do {
                if (stopped.get()) throw new InterruptedException();
                if (SystemClock.elapsedRealtime() >= until) throw new IllegalStateException("Strip did not settle");
                host.ui(() -> { draw(renderer, metrics, output, null, 0); return null; });
                if (error.get() != null) throw new IllegalStateException(error.get());
                if (metrics.missingFraction() == 0) break;
                Thread.sleep(16);
            } while (true);

            for (int path = 0; path < (Build.VERSION.SDK_INT >= 29 ? 2 : 1); path++) {
                int incomplete = 0, mismatches = 0, frames = 0;
                try (HardwareFrame hardware = path == 0 ? null : new HardwareFrame()) {
                    for (float offset : new float[]{.125f, .5f, .75f, .25f, .5f, .125f}) {
                        if (stopped.get()) throw new InterruptedException();
                        host.ui(() -> { draw(renderer, metrics, output, hardware, offset); return null; });
                        if (error.get() != null) throw new IllegalStateException(error.get());
                        frames++;
                        if (metrics.missingFraction() != 0) incomplete++;
                        else mismatches += mismatches(output);
                    }
                }
                warning |= incomplete != 0 || mismatches != 0;
                result.put(path == 0 ? "software" : "hardware", new JSONObject().put("frames", frames)
                        .put("incomplete_frames", incomplete).put("unexpected_pixels", mismatches));
            }
        } finally {
            host.activeCache(null);
            output.recycle();
        }
        return result.put("warning", warning);
    }

    private static void draw(TileRenderer renderer, RenderMetrics metrics, Bitmap output,
            HardwareFrame hardware, float offset) {
        float left = -400 + offset, top = -400 - offset;
        List<TileRenderer.PageRequest> pages = List.of(new TileRenderer.PageRequest(1,
                new RectF(left, top, left + 1200, top + 4000), new RectF(0, 0, 800, 600)));
        Consumer<Canvas> paint = canvas -> {
            canvas.drawColor(Color.BLACK);
            renderer.drawPages(canvas, pages);
        };
        metrics.beginFrame(SystemClock.elapsedRealtimeNanos());
        if (hardware == null) paint.accept(new Canvas(output));
        else hardware.draw(paint, output);
        metrics.endFrame();
    }

    // The PNG's blue right rail crosses the horizontal join. Its pale band at
    // source row 824 crosses the vertical join, beyond the synthetic text.
    private static int mismatches(Bitmap output) {
        int failed = 0;
        for (int y = 0; y < 600; y++) if (Color.blue(output.getPixel(788, y)) < 225) failed++;
        for (int x = 4; x < 760; x++) {
            int pixel = output.getPixel(x, 424);
            if (Color.red(pixel) < 205 || Color.green(pixel) < 210 || Color.blue(pixel) < 215) failed++;
        }
        return failed;
    }
}
