package io.github.jnesew.comicviewer.bench;

import android.content.Context;
import io.github.jnesew.comicviewer.originrender.*;
import io.github.jnesew.comicviewer.render.BenchTrace;

/** The pinned renderer has its own reader defaults and predates event tracing. */
final class OriginBinding {
    static RenderTuning tuning(BenchPolicy policy) {
        if (!policy.id.equals("origin_reader")) throw new IllegalArgumentException("Expected current renderer");
        return RenderTuning.READER;
    }

    static RenderMetrics metrics(BenchTrace trace) {
        if (trace != null) throw new UnsupportedOperationException("Origin has no trace");
        return new RenderMetrics();
    }

    static RenderCoordinator coordinator(Context host, RenderTuning tuning, RenderMetrics metrics, BenchTrace trace) {
        return new RenderCoordinator(host, Runtime.getRuntime().maxMemory(), BufferingPolicy.HIGH, tuning, metrics);
    }

    static void probe(BenchTrace trace, RenderCoordinator shared, boolean simulate) {
        throw new UnsupportedOperationException("Origin has no probe");
    }
}
