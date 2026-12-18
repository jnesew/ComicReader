package io.github.jnesew.comicviewer.bench;

import android.content.Context;
import io.github.jnesew.comicviewer.render.*;

/** The only APIs that differ between the current and historical case runners. */
final class BenchBinding {
    static RenderTuning tuning(BenchPolicy policy) {
        if (policy.id.equals("origin_reader")) throw new IllegalArgumentException("Expected historical renderer");
        return policy.tuning;
    }

    static RenderMetrics metrics(BenchTrace trace) {
        return trace == null ? new RenderMetrics() : trace.metrics();
    }

    static RenderCoordinator coordinator(Context host, RenderTuning tuning, RenderMetrics metrics, BenchTrace trace) {
        return trace == null
                ? new RenderCoordinator(host, Runtime.getRuntime().maxMemory(), BufferingPolicy.HIGH, tuning, metrics)
                : trace.coordinator(host, tuning, metrics);
    }

    static void probe(BenchTrace trace, RenderCoordinator shared, boolean simulate) {
        trace.probe(shared, simulate);
    }
}
