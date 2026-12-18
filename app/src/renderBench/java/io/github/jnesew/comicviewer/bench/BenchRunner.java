package io.github.jnesew.comicviewer.bench;

import android.graphics.Rect;
import android.net.Uri;
import android.os.SystemClock;
import android.view.MotionEvent;
import io.github.jnesew.comicviewer.document.*;
import io.github.jnesew.comicviewer.model.*;
import io.github.jnesew.comicviewer.render.*;
import io.github.jnesew.comicviewer.render.BenchTrace;
import org.json.*;
import java.io.File;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Foreground comparisons. File I/O and resource disposal stay outside measured actions and off the UI thread. */
class BenchRunner implements BenchBatch.Runner {
    static final String REVISION = io.github.jnesew.comicviewer.BuildConfig.BENCH_SOURCE;
    private final RenderBenchActivity host;
    private final AtomicBoolean stopped;
    private final BenchPlan plan;
    private final BenchFiles files;
    private final BenchBatch batch;
    private final List<Window> windows = new ArrayList<>();
    private final List<Double> readiness = new ArrayList<>();
    private final AtomicReference<String> renderError = new AtomicReference<>();
    private final List<String> documentKeys = new ArrayList<>();
    private RenderMetrics metrics;
    private long[] traceBuffer;
    private ComicCanvasView canvas;
    private TileRenderer singlePageRenderer;
    private RenderCoordinator shared;
    private BenchFrames frames;
    private String caseId, fixture, mode;
    private int cycle, timeouts, targetSpeed;
    private final Map<String, Integer> occurrences = new HashMap<>();

    BenchRunner(BenchBatch batch) {
        this.batch = batch;
        host = batch.host; stopped = batch.stopped; plan = batch.plan; files = batch.files;
        if (plan.instrumented()) traceBuffer = BenchTrace.buffer();
    }
    @Override public void one(BenchPolicy policy, String fixture, String mode, int repeat, int order, int speed) throws Exception {
        RenderTuning tuning = BenchBinding.tuning(policy);
        this.fixture = fixture; this.mode = mode; targetSpeed = speed; cycle = 0; occurrences.clear();
        caseId = policy.id + "/" + fixture + "/" + mode + "/" + repeat + (speed > 0 ? "/speed-" + speed : "");
        int sequence = ++batch.sequence;
        JSONObject result = new JSONObject().put("policy", policy.id).put("fixture", fixture).put("mode", mode)
                .put("repeat", repeat).put("case_id", caseId).put("status", "incomplete")
                .put("policy_order", order).put("protocol", BenchPlan.PROTOCOL).put("session_sequence", sequence)
                .put("session_reuse", plan.sustained()).put("planned_cycles", repeat < 0 ? 0 : plan.cycles());
        if (plan.experiments()) result.put("experiment", policy.tuning.experiment.name())
                .put("reference_policy", "trace_reader");
        if (speed > 0) result.put("target_viewports_per_second", speed);
        files.write("state.json", new JSONObject().put("status", "running").put("case", caseId).toString());
        files.event(new JSONObject().put("event", "case_start").put("case", caseId));
        List<ComicDocument> documents = new ArrayList<>(); List<TileRenderer> renderers = new ArrayList<>();
        BenchTrace trace = plan.instrumented() && policy.id.startsWith("trace_") ? new BenchTrace(traceBuffer) : null;
        metrics = BenchBinding.metrics(trace); canvas = null; shared = null; frames = null;
        windows.clear(); readiness.clear(); renderError.set(null); timeouts = 0;
        documentKeys.clear();
        if (plan.instrumented() || plan.comparison()) result.put("environment_before", BenchFiles.environment(host));
        long started = SystemClock.elapsedRealtimeNanos();
        try {
            long opening = SystemClock.elapsedRealtimeNanos();
            String[] names = mode.equals("series") ? new String[]{"issue-a.cbz", "issue-b.cbz", "issue-c.cbz"} : new String[]{fixture};
            for (String name : names) documents.add(open(batch.prepared.get(name)));
            for (ComicDocument document : documents) documentKeys.add(document.key());
            result.put("document_open_index_ms", (SystemClock.elapsedRealtimeNanos() - opening) / 1e6);
            result.put("document_open_count", documents.size()).put("renderer_creation_count", documents.size());
            JSONArray sizes = new JSONArray();
            for (ComicDocument document : documents) for (PageInfo info : document.pages())
                sizes.put(new JSONArray().put(info.width).put(info.height));
            result.put("page_sizes", sizes);
            if (plan.comparison()) result.put("renderer_source", REVISION);
            shared = BenchBinding.coordinator(host, tuning, metrics, trace);
            RenderCoordinator cache = shared;
            host.activeCache(new RenderBenchActivity.Cache(() -> cache.setForeground(false), cache::onMemoryPressure));
            canvas = host.ui(() -> new ComicCanvasView(host));
            for (ComicDocument document : documents) renderers.add(new TileRenderer(host, document,
                    canvas::postInvalidateOnAnimation, renderError::set, shared));
            if (trace != null) for (int i = 0; i < renderers.size(); i++) trace.register(i, renderers.get(i));
            singlePageRenderer = !plan.comparison() && mode.equals("single") && tuning.prioritized ? renderers.get(0) : null;
            ReadingProgress position = new ReadingProgress(); position.uri = documents.get(0).key(); position.title = "Synthetic";
            position.readingMode = continuous() ? ComicCanvasView.CONTINUOUS : mode;
            position.zoomMode = mode.equals("spread") ? ComicCanvasView.FIT_PAGE : ComicCanvasView.FIT_WIDTH;
            result.put("initial_zoom_mode", position.zoomMode).put("low_level", BufferingPolicy.HIGH)
                    .put("shared_cap_bytes", shared.limitBytes()).put("session_pixel_limit_bytes", shared.pixelLimitBytes()).put("requested_cache_mib", tuning.cacheMiB)
                    .put("bounded_admission", tuning.boundedAdmission()).put("refill", tuning.refill)
                    .put("prioritized", tuning.prioritized)
                    .put("speculative_pipeline", tuning.prioritized ? 1 : 16)
                    .put("tall_lookahead_bands", tuning.prioritized ? 1 : JSONObject.NULL)
                    .put("byte_lookahead", tuning.byteLookahead).put("predicted_frame", tuning.predictedFrame)
                    .put("history_fallback", tuning.historyFallback);
            frames = host.beginFrames(); metrics.start(SystemClock.elapsedRealtimeNanos());
            measure("open", "command_to_exact", () -> {
                long at = SystemClock.elapsedRealtimeNanos();
                long draws = dispatchCommand(() -> {
                    canvas.setRenderExperiment(tuning, metrics); canvas.setBufferingLevel(BufferingPolicy.HIGH);
                    canvas.setDocument(renderers.get(0), documents.get(0).pages(), position);
                    if (documents.size() > 1) {
                        List<ComicCanvasView.ContinuousDocument> adjacent = new ArrayList<>();
                        for (int i = 0; i < documents.size(); i++) adjacent.add(new ComicCanvasView.ContinuousDocument(
                                documents.get(i).key(), "Synthetic " + i, renderers.get(i), documents.get(i).pages()));
                        canvas.setContinuousDocuments(adjacent, documents.get(0).key(), 0, 0);
                    }
                    host.showCanvas(canvas, caseId);
                });
                return awaitReady(draws, at, false);
            }, settle());
            result.put("viewport_width", host.ui(canvas::getWidth)).put("viewport_height", host.ui(canvas::getHeight));
            if (repeat < 0) { result.put("status", timeouts == 0 ? "warmup" : "readiness_timeout"); return; }
            if (plan.instrumented()) {
                diagnostics(trace, policy.id.equals("trace_deficit"));
                assertBudget();
                result.put("completed_cycles", 1).put("status", timeouts == 0 ? "completed" : "readiness_timeout");
                return;
            }
            observe("idle_prefill", plan.shortRun() ? 150 : 1200);
            // Identical source/anchor probes in all three raster layouts, followed by natural input.
            if (plan.roundTwo() && !plan.scrolling() && (fixture.equals("raster.cbz") || fixture.equals("scans.cbz"))) {
                int[] targets = {2, 4, 2, 0};
                for (int index = 0; index < targets.length; index++) {
                    int page = targets[index];
                    command(index < 2 ? "anchor_forward" : "anchor_reverse",
                            () -> canvas.showPage(page, 0), settle());
                }
            }
            for (cycle = 0; cycle < plan.cycles(); cycle++) {
                occurrences.clear();
                if (plan.sustained()) {
                    host.progress(caseId + " · " + (cycle + 1) + "/" + plan.cycles());
                    command("cycle_reset", () -> showTarget(0, false), settle());
                }
                Map<String, Number> before = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
                script(documents.get(0).count() - 1);
                assertBudget();
                if (plan.sustained()) {
                    observe("cycle_idle", plan.shortRun() ? 100 : 1500);
                    Map<String, Number> after = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
                    // This persisted checkpoint is outside action windows; a killed run stays incomplete.
                    files.checkpoint(new JSONObject().put("case_id", caseId).put("cycle", cycle)
                            .put("same_session", true).put("metrics_delta", delta(before, after))
                            .put("shared_bytes", shared.usedBytes()).put("pending_bytes", shared.reservedBytes())
                            .put("memory", BenchFiles.memory(host)));
                    files.write("state.json", new JSONObject().put("status", "running").put("case", caseId)
                            .put("completed_cycles", cycle + 1).toString());
                }
            }
            result.put("completed_cycles", plan.cycles());
            result.put("status", timeouts == 0 ? "completed" : "readiness_timeout");
        } catch (InterruptedException interrupted) {
            result.put("status", "interrupted").put("interruption_reason", host.interruptionReason()); throw interrupted;
        } catch (ReadinessTimeout timeout) {
            result.put("status", "readiness_timeout").put("failure", timeout.getMessage());
        } catch (Exception | AssertionError | OutOfMemoryError failure) {
            result.put("status", "failed").put("failure", failure.toString());
        } finally {
            if (trace != null) trace.stop();
            long ended = System.nanoTime();
            result.put("readiness_timeouts", timeouts).put("readiness_ms", new JSONArray(readiness))
                    .put("ready_p50_ms", percentile(readiness, .50)).put("ready_p95_ms", percentile(readiness, .95))
                    .put("ready_p99_ms", percentile(readiness, .99)).put("metrics", new JSONObject(metrics.finish(SystemClock.elapsedRealtimeNanos())))
                    .put("case_elapsed_ms", (SystemClock.elapsedRealtimeNanos() - started) / 1e6);
            if (frames != null) {
                frames.cutoff(ended);
                try {
                    JSONObject frameResult = host.endFrames(frames); result.put("frames", frameResult);
                    result.put("frame_diagnostics_valid", frameResult.getBoolean("valid") && frameResult.getLong("count") > 0);
                    long attributed = 0;
                    for (Window window : windows) {
                        JSONObject sample = frames.window(window.start, window.end);
                        attributed += sample.getLong("count"); window.value.put("frames", sample);
                    }
                    frameResult.put("unattributed_frames", Math.max(0, frameResult.getLong("count") - attributed));
                } catch (Exception failure) { result.put("frame_error", failure.toString()).put("frame_diagnostics_valid", false); }
            }
            if (plan.instrumented() || plan.comparison()) {
                try { result.put("environment_after", BenchFiles.environment(host)); }
                catch (Exception failure) { fail(result, failure); }
            }
            if (canvas != null) {
                try { host.ui(() -> { canvas.clearDocument(); return null; }); }
                catch (Exception ignored) { /* Destroying the Activity also detaches the View. */ }
            }
            for (TileRenderer renderer : renderers) try { renderer.close(); } catch (Exception failure) { fail(result, failure); }
            singlePageRenderer = null;
            host.activeCache(null);
            for (ComicDocument document : documents) try { document.close(); } catch (Exception failure) { fail(result, failure); }
            if (shared != null && shared.pixelBytes() != 0) fail(result, new IllegalStateException("Pixel ownership leaked after closure"));
            result.put("memory_after", BenchFiles.memory(host)).put("timing_started", frames != null);
            if (trace != null) {
                try {
                    trace.write(new File(files.directory, "trace-" + sequence + ".bin"));
                    result.put("trace_format", 1).put("trace_events", trace.count()).put("trace_dropped", trace.dropped());
                    if (trace.dropped() > 0) fail(result, new IllegalStateException("Trace capacity exceeded"));
                } catch (Exception failure) { fail(result, failure); }
            }
            for (Window window : windows) files.action(window.value);
            files.result(result); batch.results.add(result);
            files.event(new JSONObject().put("event", "case_end").put("case", caseId).put("status", result.getString("status")));
            saveSummary();
        }
    }
    private static void fail(JSONObject result, Exception failure) throws JSONException {
        if (!result.optString("status").equals("interrupted")) result.put("status", "failed");
        result.put("failure", failure.toString());
    }
    private void assertBudget() {
        if (renderError.get() != null) throw new IllegalStateException(renderError.get());
        Map<String, Number> values = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
        if (shared.committedBytes() > shared.limitBytes() ||
                values.get("peak_shared_plus_pending_bytes").longValue() > shared.limitBytes())
            throw new AssertionError("Optional retained + pending ceiling exceeded");
        if (shared.pixelBytes() > shared.pixelLimitBytes() ||
                values.get("peak_session_pixel_bytes").longValue() > shared.pixelLimitBytes())
            throw new AssertionError("Session pixel ceiling exceeded");
    }
    private boolean continuous() { return mode.equals("continuous") || mode.equals("series"); }
    private int settle() { return plan.shortRun() ? 60 : 180; }
    private void diagnostics(BenchTrace trace, boolean simulate) throws Exception {
        observe("idle_prefill", plan.shortRun() ? 150 : 1200);
        if (plan.navigation()) {
            command("skip_neighbor", () -> canvas.showPage(2, 0), settle());
            if (plan.navForward()) {
                command("continue_forward", () -> canvas.showPage(3, 0), settle());
                for (int page = 4; page <= 9; page++) {
                    command("sequential", () -> canvas.showPage(canvas.navigationTarget(1), 0), settle());
                }
            } else {
                for (int page : new int[]{4, 2, 0})
                    command("jump_revisit", () -> canvas.showPage(page, 0), settle());
                command("return_neighbor", () -> canvas.showPage(1, 0), settle());
                command("reverse_neighbor", () -> canvas.showPage(0, 0), settle());
            }
            return;
        }
        if (continuous()) {
            sustainedDrag(8, true, "fresh_forward", false);
            sustainedDrag(8, false, "fresh_reverse", false);
            command("replay_reset", () -> showTarget(0, false), settle());
            sustainedDrag(8, true, "warm_forward", false);
            sustainedDrag(8, false, "warm_reverse", false);
            if (mode.equals("series"))
                command("boundary", () -> canvas.showContinuousAnchor(documentKeys.get(0), 1, .8f), settle());
            sustainedDrag(8, true, "rapid_reversal", true);
            if (plan.crossings()) edgeCrossing();
        } else {
            for (int page : new int[]{2, 4, 2, 0})
                command("jump_revisit", () -> canvas.showPage(page, 0), settle());
            for (int page : new int[]{1, 0, 1, 0})
                command("oscillate", () -> canvas.showPage(page, 0), settle());
        }
        command("probe_reset", () -> showTarget(0, false), settle());
        observe("probe_prefill", plan.shortRun() ? 150 : 900);
        if (!plan.experiments()) measure("guard_probe", "observation_only", () -> {
            if (trace != null) BenchBinding.probe(trace, shared, simulate);
            else if (shared.beginSpeculativeDecode()) shared.endSpeculativeDecode();
            return null;
        }, 0);
        if (continuous()) {
            sustainedDrag(8, true, "recovery_forward", false);
            sustainedDrag(8, false, "recovery_reverse", false);
            command("flick_reset", () -> showTarget(0, false), settle());
            targetSpeed = 8;
            repeatedFlicks();
            // Revisit the original anchor and session actions after the cache has been exercised.
            command("anchor_reset", () -> showTarget(0, false), settle());
            if (fixture.equals("raster.cbz") || fixture.equals("lengths.cbz")) {
                for (int page : new int[]{2, 4, 2, 0})
                    command("anchor_revisit", () -> canvas.showPage(page, 0), settle());
            }
            gesture(true, false);
            gesture(true, true);
            gesture(false, false);
            command("zoom_in", () -> canvas.multiplyZoom(1.25f), settle());
            command("zoom_out", canvas::fitWidth, settle());
        } else {
            for (int page : new int[]{1, 2, 1, 0})
                command("recovery_turn", () -> canvas.showPage(page, 0), settle());
            if (plan.experiments()) {
                // Check the opposite outcome on fresh pages: continue past the jump.
                command("forward_setup", () -> canvas.showPage(5, 0), settle());
                command("forward_origin", () -> canvas.showPage(6, 0), settle());
                observe("forward_prefill", plan.shortRun() ? 150 : 900);
                command("forward_jump", () -> canvas.showPage(8, 0), settle());
                command("continue_forward", () -> canvas.showPage(9, 0), settle());
            }
        }
    }

    private void edgeCrossing() throws Exception {
        // Include a repeatable late-page start as well as natural scrolling from the top.
        int page = mode.equals("series") ? 1 : 0;
        float ratio = mode.equals("series") ? .5f : .65f;
        command("edge_anchor", () -> canvas.showContinuousAnchor(documentKeys.get(0), page, ratio), settle());
        sustainedDrag(8, true, "edge_forward", false);
        sustainedDrag(8, false, "edge_reverse", false);
    }

    private void script(int last) throws Exception {
        if (plan.comparison() && continuous()) {
            targetSpeed = 8;
            sustainedDrag(8, true);
            sustainedDrag(8, false);
            command("flick_reset", () -> showTarget(0, false), settle());
            repeatedFlicks();
            edgeCrossing();
            command("motion_reset", () -> showTarget(0, false), settle());
        }
        if (plan.scrolling()) {
            command("speed_reset_" + targetSpeed, () -> showTarget(0, false), settle());
            observe("speed_prefill_" + targetSpeed, plan.shortRun() ? 100 : 400);
            sustainedDrag(targetSpeed, true); sustainedDrag(targetSpeed, false);
            if (targetSpeed == 8) {
                command("flick_reset", () -> showTarget(0, false), settle());
                observe("flick_prefill", plan.shortRun() ? 100 : 400);
                repeatedFlicks();
            }
        } else if (continuous()) {
            int steps = plan.shortRun() ? 2 : plan.roundTwo() ? 4 : 5;
            for (int i = 0; i < steps; i++) gesture(true, plan.roundTwo() && i >= steps / 2);
            for (int i = 0; i < (plan.shortRun() ? 1 : 2); i++) gesture(false, false);
        } else {
            int turns = plan.shortRun() ? 2 : fixture.equals("scans.cbz") && mode.equals("single") ? last : 4;
            for (int i = 0; i < turns; i++) command("next", () -> canvas.showPage(canvas.navigationTarget(1), 0), plan.shortRun() ? 60 : 450);
            for (int i = 0; i < (plan.shortRun() ? 1 : 2); i++) command("reverse", () -> canvas.showPage(canvas.navigationTarget(-1), 0), settle());
        }
        command("zoom_in", () -> canvas.multiplyZoom(1.25f), settle());
        command("zoom_out", () -> { if (continuous()) canvas.fitWidth(); else canvas.fitPage(); }, settle());
        command("jump", () -> showTarget(last, true), settle());
        command("return", () -> showTarget(0, false), settle());
        if (plan.roundTwo()) measure("burst_jump", "last_command_to_exact", () -> {
            host.ui(() -> { showTarget(Math.min(2, last), false); return null; }); dwell(32);
            host.ui(() -> { showTarget(last, true); return null; }); dwell(32);
            long at = SystemClock.elapsedRealtimeNanos();
            long draws = dispatchCommand(() -> showTarget(0, false));
            return awaitReady(draws, at, false);
        }, settle());
    }
    ComicDocument open(File file) throws Exception {
        ComicDocument document = ComicDocumentFactory.open(host, Uri.fromFile(file),
                new DocumentInfo(file.getName(), file.length(), file.lastModified(), ""), 0, List.of(), -1, -1, null);
        try {
            document.buildPageIndex(host, null, new ComicDocument.IndexCallback() {
                @Override public boolean isCancelled() { return stopped.get(); }
                @Override public void onProgress(int done, int total) { }
                @Override public void onPagesUpdated() { }
                @Override public void onComplete(List<PageInfo> pages) { }
            });
            check(); return document;
        } catch (Exception | Error failure) { document.close(); throw failure; }
    }
    private void command(String name, Runnable command, int hold) throws Exception {
        measure(name, "command_to_exact", () -> {
            long at = SystemClock.elapsedRealtimeNanos();
            return awaitReady(dispatchCommand(command), at, false);
        }, hold);
    }
    private long dispatchCommand(Runnable command) throws Exception {
        return host.ui(() -> {
            long before = metrics.draws();
            command.run();
            return before;
        });
    }
    private double awaitReady(long previousDraws, long start, boolean waitForMotion) throws Exception {
        boolean ready = false;
        while (SystemClock.elapsedRealtimeNanos() - start < 8_000_000_000L) {
            check(); if (renderError.get() != null) throw new IllegalStateException(renderError.get());
            if ((!waitForMotion || !host.ui(canvas::isMotionRunning)) &&
                    metrics.hasExactFrameAfter(previousDraws)) { ready = true; break; }
            Thread.sleep(16);
        }
        double elapsed = (SystemClock.elapsedRealtimeNanos() - start) / 1e6;
        if (ready) readiness.add(elapsed); else timeouts++;
        return ready ? elapsed : Double.NaN;
    }
    private void gesture(boolean forward, boolean fast) throws Exception {
        String name = forward ? (fast ? "scroll_fast" : "scroll_forward") : "scroll_reverse";
        measure(name, plan.roundTwo() ? "after_up_to_motion_settled_and_exact" : "after_fixed_500ms_settle", () -> {
            Rect bounds = host.ui(() -> new Rect(0, 0, canvas.getWidth(), canvas.getHeight()));
            long down = SystemClock.uptimeMillis();
            float start = bounds.height() * (forward ? .8f : .2f), end = bounds.height() * (forward ? .2f : .8f);
            touch(down, down, MotionEvent.ACTION_DOWN, bounds.width() / 2f, start);
            long duration = plan.shortRun() || fast ? 180 : 650;
            for (int i = 1; i <= 15; i++) {
                dwell(duration / 15); touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                        bounds.width() / 2f, start + (end - start) * i / 15f);
            }
            long draws = dispatchCommand(() -> {
                dispatchTouch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                        bounds.width() / 2f, end);
                canvas.postInvalidateOnAnimation();
            });
            if (!plan.roundTwo()) dwell(500);
            return awaitReady(draws, SystemClock.elapsedRealtimeNanos(), plan.roundTwo());
        }, settle());
    }
    private void observe(String name, long duration) throws Exception { measure(name, "observation_only", () -> { dwell(duration); return null; }, 0); }
    private void measure(String action, String kind, Timed operation, long hold) throws Exception {
        measure(action, kind, operation, hold, null);
    }
    private void sustainedDrag(int speed, boolean forward) throws Exception {
        sustainedDrag(speed, forward, "speed_" + speed + (forward ? "_forward" : "_reverse"), false);
    }
    private void sustainedDrag(int speed, boolean forward, String action, boolean alternate) throws Exception {
        JSONObject motion = new JSONObject().put("target_viewports_per_second", speed)
                .put("forward", forward).put("gesture_count", plan.shortRun() ? 2 : 4);
        if (alternate) motion.put("alternating", true);
        measure(action, "after_cancel_to_exact", () -> {
            Rect bounds = host.ui(() -> new Rect(0, 0, canvas.getWidth(), canvas.getHeight()));
            float start = bounds.height() * (forward ? .85f : .15f);
            float end = bounds.height() * (forward ? .15f : .85f);
            long duration = Math.max(1, Math.round(700.0 / speed));
            int steps = Math.max(2, (int) Math.ceil(duration / 16.0));
            double distance = 0, previous = host.ui(canvas::continuousScrollPosition);
            Map<String, Number> beforeMotion = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
            long started = SystemClock.elapsedRealtimeNanos();
            for (int gesture = 0; gesture < (plan.shortRun() ? 2 : 4); gesture++) {
                long down = SystemClock.uptimeMillis();
                touch(down, down, MotionEvent.ACTION_DOWN, bounds.width() / 2f, start);
                for (int step = 1; step <= steps; step++) {
                    long target = down + duration * step / steps;
                    dwell(Math.max(0, target - SystemClock.uptimeMillis()));
                    touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, bounds.width() / 2f,
                            start + (end - start) * step / steps);
                    double position = host.ui(canvas::continuousScrollPosition);
                    distance += Math.abs(position - previous); previous = position;
                }
                // Cancel ends each drag without injecting a fling or waiting for pixels between drags.
                touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, bounds.width() / 2f, end);
                if (alternate) { float swap = start; start = end; end = swap; }
            }
            long ended = SystemClock.elapsedRealtimeNanos();
            motion.put("delivered_scroll_viewports", distance / bounds.height())
                    .put("motion_duration_ms", (ended - started) / 1e6)
                    .put("metrics_delta", delta(beforeMotion, metrics.snapshot(ended)))
                    .put("delivered_viewports_per_second", distance / bounds.height() * 1e9 / Math.max(1, ended - started));
            long draws = dispatchCommand(canvas::postInvalidateOnAnimation);
            return awaitReady(draws, SystemClock.elapsedRealtimeNanos(), true);
        }, settle(), motion);
    }
    private void repeatedFlicks() throws Exception {
        JSONObject motion = new JSONObject().put("target_viewports_per_second", targetSpeed)
                .put("profile", "repeated_flicks").put("forward", true)
                .put("gesture_count", plan.shortRun() ? 2 : 4).put("requested_flick_duration_ms", 70);
        measure("flick_train", "after_motion_to_exact", () -> {
            Rect bounds = host.ui(() -> new Rect(0, 0, canvas.getWidth(), canvas.getHeight()));
            double startPosition = host.ui(canvas::continuousScrollPosition);
            Map<String, Number> before = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
            long started = SystemClock.elapsedRealtimeNanos();
            for (int gesture = 0; gesture < (plan.shortRun() ? 2 : 4); gesture++) {
                long down = SystemClock.uptimeMillis();
                float start = bounds.height() * .85f, end = bounds.height() * .15f;
                touch(down, down, MotionEvent.ACTION_DOWN, bounds.width() / 2f, start);
                for (int step = 1; step <= 4; step++) {
                    dwell(Math.max(0, down + 70L * step / 4 - SystemClock.uptimeMillis()));
                    touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, bounds.width() / 2f,
                            start + (end - start) * step / 4f);
                }
                touch(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, bounds.width() / 2f, end);
                dwell(90); // A new flick interrupts the previous fling; no tile-readiness wait.
            }
            long deadline = SystemClock.elapsedRealtime() + 8_000;
            while (host.ui(canvas::isMotionRunning)) {
                check();
                if (SystemClock.elapsedRealtime() >= deadline) {
                    timeouts++; throw new ReadinessTimeout("Repeated flicks did not settle");
                }
                dwell(16);
            }
            long ended = SystemClock.elapsedRealtimeNanos();
            double distance = Math.abs(host.ui(canvas::continuousScrollPosition) - startPosition) / bounds.height();
            motion.put("delivered_scroll_viewports", distance).put("motion_duration_ms", (ended - started) / 1e6)
                    .put("delivered_viewports_per_second", distance * 1e9 / Math.max(1, ended - started))
                    .put("metrics_delta", delta(before, metrics.snapshot(ended)));
            long draws = dispatchCommand(canvas::postInvalidateOnAnimation);
            return awaitReady(draws, SystemClock.elapsedRealtimeNanos(), false);
        }, settle(), motion);
    }
    private void measure(String action, String kind, Timed operation, long hold, JSONObject motion) throws Exception {
        check(); if (windows.size() >= 160) throw new IllegalStateException("Action limit exceeded");
        // Copy immutable addresses before timing. Never refresh cache recency by looking up a tile.
        JSONObject cache = singlePageRenderer == null ? null : BenchTiles.inventory(shared, singlePageRenderer, plan.navigation());
        String occurrenceKey = cycle + "/" + action;
        int occurrence = occurrences.merge(occurrenceKey, 1, Integer::sum) - 1;
        Map<String, Number> before = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
        Window window = new Window(); window.start = System.nanoTime();
        window.value = new JSONObject().put("case_id", caseId).put("action", action).put("cycle", cycle)
                .put("occurrence", occurrence).put("readiness_kind", kind).put("trailing_settle_ms", hold)
                .put("shared_start_bytes", shared.usedBytes()).put("pending_start_bytes", shared.reservedBytes())
                .put("future_growth_start_bytes", shared.futureGrowthBytes())
                .put("start_page", host.ui(canvas::page)).put("start_document_slot", documentSlot());
        if (cache != null) window.value.put("tiles_at_start", cache);
        if (plan.navigation()) window.value.put("protected_at_start", before.get("protected_candidates"));
        if (motion != null) window.value.put("motion", motion);
        windows.add(window);
        try {
            Double ready = operation.run();
            window.value.put("ready_ms", ready == null || ready.isNaN() ? JSONObject.NULL : ready)
                    .put("status", ready != null && ready.isNaN() ? "readiness_timeout" : "completed");
            if (ready != null && ready.isNaN()) throw new ReadinessTimeout("Exact readiness timed out: " + action);
            dwell(hold);
        } catch (Exception | AssertionError | OutOfMemoryError failure) {
            window.value.put("status", failure instanceof InterruptedException ? "interrupted" :
                    failure instanceof ReadinessTimeout ? "readiness_timeout" : "failed"); throw failure;
        } finally {
            window.end = System.nanoTime();
            Map<String, Number> after = metrics.snapshot(SystemClock.elapsedRealtimeNanos());
            window.value.put("start_nanos", window.start).put("end_nanos", window.end)
                    .put("window_ms", (window.end - window.start) / 1e6).put("metrics_delta", delta(before, after))
                    .put("shared_end_bytes", shared.usedBytes()).put("pending_end_bytes", shared.reservedBytes())
                    .put("future_growth_end_bytes", shared.futureGrowthBytes())
                    .put("end_missing_fraction", metrics.missingFraction())
                    .put("end_uncovered_fraction", metrics.uncoveredFraction());
            if (singlePageRenderer != null)
                window.value.put("tiles_at_end", BenchTiles.inventory(shared, singlePageRenderer, plan.navigation()));
            // Activity destruction makes UI state unavailable; preserve the interrupted action anyway.
            try { window.value.put("end_page", host.ui(canvas::page)).put("end_document_slot", documentSlot())
                    .put("motion_running_after", host.ui(canvas::isMotionRunning)); }
            catch (Exception ignored) { window.value.put("position_unavailable", true); }
        }
    }
    private int documentSlot() throws Exception {
        return documentKeys.size() <= 1 ? 0 : documentKeys.indexOf(host.ui(canvas::continuousDocumentKey));
    }
    private void showTarget(int localPage, boolean lastDocument) {
        if (documentKeys.size() > 1) canvas.showContinuousAnchor(documentKeys.get(lastDocument ? documentKeys.size() - 1 : 0), localPage, 0);
        else canvas.showPage(localPage, 0);
    }
    private static JSONObject delta(Map<String, Number> before, Map<String, Number> after) throws JSONException {
        JSONObject out = new JSONObject();
        for (String key : before.keySet()) if (!key.startsWith("peak_"))
            out.put(key, after.get(key).doubleValue() - before.get(key).doubleValue());
        return out;
    }
    private void touch(long down, long at, int action, float x, float y) throws Exception {
        host.ui(() -> {
            dispatchTouch(down, at, action, x, y);
            return null;
        });
    }
    private void dispatchTouch(long down, long at, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(down, at, action, x, y, 0);
        try { canvas.dispatchTouchEvent(event); } finally { event.recycle(); }
    }
    private void dwell(long millis) throws InterruptedException {
        long until = SystemClock.elapsedRealtime() + millis;
        while (SystemClock.elapsedRealtime() < until) { check(); Thread.sleep(Math.min(40, Math.max(1, until - SystemClock.elapsedRealtime()))); }
    }
    private void check() throws InterruptedException { if (stopped.get()) throw new InterruptedException("Stopped or activity interrupted"); }
    private static Object percentile(List<Double> values, double p) {
        if (values.isEmpty()) return JSONObject.NULL;
        List<Double> sorted = new ArrayList<>(values); Collections.sort(sorted);
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(sorted.size() * p) - 1));
    }
    private void saveSummary() throws Exception {
        StringBuilder summary = new StringBuilder("Rendering comparison — protocol 2\nAction/frame breakdowns: actions.jsonl. Sustained checkpoints: checkpoints.jsonl.\n\n");
        StringBuilder csv = new StringBuilder("policy,fixture,mode,repeat,target_viewports_per_second,status,ready_p95_ms,exact_missing_area_ms,decode_ms,frame_misses,frame_count,shared_cap_bytes,peak_shared_bytes\n");
        for (JSONObject result : batch.results) {
            JSONObject m = result.getJSONObject("metrics"), f = result.optJSONObject("frames");
            summary.append(result.getString("case_id")).append(": ").append(result.getString("status"))
                    .append("; ready p95 ").append(result.opt("ready_p95_ms")).append(" ms; exact-gap area ")
                    .append(m.opt("exact_missing_area_ms")).append(" ms\n");
            csv.append(result.getString("policy")).append(',').append(result.getString("fixture")).append(',')
                    .append(result.getString("mode")).append(',').append(result.getInt("repeat")).append(',')
                    .append(result.optInt("target_viewports_per_second", 0)).append(',')
                    .append(result.getString("status")).append(',').append(result.opt("ready_p95_ms")).append(',')
                    .append(m.opt("exact_missing_area_ms")).append(',').append(m.opt("decode_ms")).append(',')
                    .append(f == null ? "null" : f.opt("misses")).append(',').append(f == null ? "null" : f.opt("count")).append(',')
                    .append(result.opt("shared_cap_bytes")).append(',').append(m.opt("peak_shared_bytes")).append('\n');
        }
        files.write("summary.txt", summary.toString()); files.write("results.csv", csv.toString());
    }
    private interface Timed { Double run() throws Exception; }
    private static final class Window { long start, end; JSONObject value; }
    private static final class ReadinessTimeout extends Exception {
        ReadinessTimeout(String message) { super(message); }
    }
}
