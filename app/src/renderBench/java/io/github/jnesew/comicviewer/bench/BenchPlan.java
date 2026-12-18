package io.github.jnesew.comicviewer.bench;

import io.github.jnesew.comicviewer.render.RenderTuning;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Versioned workload definitions; no device-name policy branches. */
final class BenchPlan {
    static final String PROTOCOL = "render-bench-2";
    static final String[] SUITES = {"round3", "comprehensive", "experiments", "scrolling", "candidate", "candidate_sustained", "focused", "sustained", "quick", "individual", "soak", "diagnostics"};
    final String suite;
    BenchPlan(String suite) { this.suite = suite; }
    static List<String> stages(String selection) {
        String prefix = selection.startsWith("smoke_") ? "smoke_" : "";
        String name = selection.substring(prefix.length());
        boolean full = name.equals("comprehensive");
        if (!full && !name.equals("round3")) return List.of(selection);
        List<String> stages = new ArrayList<>();
        if (full) stages.addAll(prefix.isEmpty()
                ? List.of("scrolling", "modes", "sessions", "turns", "diagnostics")
                : List.of("smoke_drags", "smoke_modes", "smoke_sessions", "smoke_turns", "smoke_diagnostics"));
        if (!OriginRunner.REVISION.isEmpty()) stages.add(prefix + "comparison");
        for (String stage : List.of("crossings", "nav_return", "nav_forward")) stages.add(prefix + stage);
        return stages;
    }
    private boolean stage(String name) { return suite.equals(name) || suite.equals("smoke_" + name); }
    boolean comparison() { return stage("comparison"); }
    boolean crossings() { return stage("crossings"); }
    boolean navForward() { return stage("nav_forward"); }
    boolean navigation() { return navForward() || stage("nav_return"); }
    boolean experiments() { return stage("experiments") || crossings() || navigation(); }
    boolean instrumented() { return experiments() || diagnostics(); }
    boolean diagnostics() { return suite.equals("diagnostics") || suite.equals("smoke_diagnostics"); }
    private boolean turns() { return suite.equals("turns") || suite.equals("smoke_turns"); }
    private boolean combinedModes() { return suite.equals("modes") || suite.equals("smoke_modes"); }
    private boolean combinedSessions() { return suite.equals("sessions") || suite.equals("smoke_sessions"); }
    boolean shortRun() { return suite.startsWith("smoke"); }
    boolean candidate() { return suite.equals("candidate") || suite.equals("candidate_sustained") || suite.startsWith("smoke_candidate"); }
    boolean scrolling() { return suite.equals("smoke_drags") || suite.equals("scrolling") || suite.equals("smoke_scrolling"); }
    boolean roundTwo() { return comparison() || instrumented() || turns() || combinedModes() || combinedSessions() || scrolling() || candidate() || suite.equals("focused") || suite.equals("sustained") || suite.startsWith("smoke_v2"); }
    boolean sustained() { return combinedSessions() || suite.equals("candidate_sustained") || suite.equals("smoke_candidate_session") || suite.equals("sustained") || suite.equals("smoke_v2_session"); }
    int repeats() { return shortRun() || sustained() ? 1 : suite.equals("soak") ? 8 : 2; }
    int cycles() { return sustained() ? (shortRun() ? 2 : 5) : 1; }
    int[] speeds(int repeat) {
        int[] speeds = !scrolling() ? new int[]{0} : shortRun() ? new int[]{2, 8} : new int[]{1, 2, 4, 8};
        if ((repeat & 1) != 0) for (int i = 0; i < speeds.length / 2; i++) {
            int swap = speeds[i]; speeds[i] = speeds[speeds.length - 1 - i]; speeds[speeds.length - 1 - i] = swap;
        }
        return speeds;
    }

    String[][] scenarios() {
        if (navigation()) return new String[][]{{"raster.cbz", "single"}, {"scans.cbz", "single"}};
        if (crossings()) return new String[][]{{"strips.cbz", "continuous"}, {"lengths.cbz", "continuous"},
                {"issue-a.cbz", "series"}};
        if (comparison()) {
            List<String[]> scenarios = new ArrayList<>(Arrays.asList(new BenchPlan("modes").scenarios()));
            for (String mode : List.of("single", "spread", "continuous")) scenarios.add(new String[]{"scans.cbz", mode});
            scenarios.add(new String[]{"lengths.cbz", "continuous"});
            return scenarios.toArray(new String[0][]);
        }
        if (instrumented()) return new String[][]{{"raster.cbz", "continuous"}, {"strips.cbz", "continuous"},
                {"issue-a.cbz", "series"}, {"raster.cbz", "single"}};
        if (suite.equals("smoke_drags") || suite.equals("smoke_sessions")) return new String[][]{{"raster.cbz", "continuous"}};
        if (turns() || suite.equals("smoke_modes")) return new String[][]{{"raster.cbz", "single"}};
        if (scrolling()) return new String[][]{{"raster.cbz", "continuous"}, {"strips.cbz", "continuous"}, {"issue-a.cbz", "series"}};
        if (sustained()) return new String[][]{{"raster.cbz", "continuous"}, {"images.epub", "continuous"}, {"issue-a.cbz", "series"}};
        if (roundTwo()) return new String[][]{{"raster.cbz", "single"}, {"raster.cbz", "spread"},
                {"raster.cbz", "continuous"}, {"strips.cbz", "continuous"}, {"vector.pdf", "spread"},
                {"images.epub", "continuous"}, {"fallback.cbz", "single"}, {"issue-a.cbz", "series"}};
        if (shortRun()) return new String[][]{{"raster.cbz", "single"}, {"vector.pdf", "spread"},
                {"strips.cbz", "continuous"}, {"images.epub", "continuous"}, {"fallback.cbz", "single"}, {"issue-a.cbz", "series"}};
        if (suite.equals("individual")) return new String[][]{{"raster.cbz", "single"}, {"raster.cbz", "spread"},
                {"strips.cbz", "continuous"}, {"vector.pdf", "spread"}, {"images.epub", "continuous"},
                {"fallback.cbz", "single"}, {"issue-a.cbz", "series"}};
        return new String[][]{{"raster.cbz", "single"}, {"strips.cbz", "continuous"}, {"vector.pdf", "spread"}};
    }
    List<BenchPolicy> policies(String fixture, String mode) {
        if (!experiments()) return policies(fixture);
        BenchPolicy control = new BenchPolicy("trace_reader", RenderTuning.experiment(RenderTuning.Experiment.CONTROL));
        if (crossings()) {
            boolean series = mode.equals("series");
            return List.of(control,
                    experiment(series ? RenderTuning.Experiment.COVERAGE : RenderTuning.Experiment.CONTINUITY),
                    experiment(series ? RenderTuning.Experiment.TRANSITION : RenderTuning.Experiment.BOUNDARY));
        }
        if (mode.equals("single")) return List.of(control,
                new BenchPolicy("trace_retention", RenderTuning.experiment(RenderTuning.Experiment.RETENTION)));
        return List.of(control,
                new BenchPolicy("trace_continuity", RenderTuning.experiment(RenderTuning.Experiment.CONTINUITY)),
                new BenchPolicy("trace_coverage", RenderTuning.experiment(RenderTuning.Experiment.COVERAGE)));
    }

    private static BenchPolicy experiment(RenderTuning.Experiment variant) {
        return new BenchPolicy("trace_" + variant.name().toLowerCase(java.util.Locale.ROOT), RenderTuning.experiment(variant));
    }

    List<BenchPolicy> policies(String fixture) {
        if (comparison()) return List.of(new BenchPolicy("origin_reader", RenderTuning.READER),
                new BenchPolicy("reader_candidate", RenderTuning.READER));
        if (diagnostics()) return List.of(new BenchPolicy("reader_candidate", RenderTuning.READER),
                new BenchPolicy("trace_reader", RenderTuning.READER), new BenchPolicy("trace_deficit", RenderTuning.READER));
        if (!roundTwo()) return BenchPolicy.policies(suite);
        BenchPolicy baseline = new BenchPolicy("baseline_high", false, false, false, false, 0);
        List<BenchPolicy> result = new ArrayList<>();
        result.add(baseline);
        if (turns()) {
            result.add(new BenchPolicy("reader_candidate", RenderTuning.READER));
            result.add(new BenchPolicy("turn_retain",
                    RenderTuning.turnProbe(RenderTuning.TurnExperiment.KEEP_NEIGHBORS)));
            result.add(new BenchPolicy("turn_predict",
                    RenderTuning.turnProbe(RenderTuning.TurnExperiment.PREDICT_AT_START)));
            return result;
        }
        if (!scrolling() && !candidate()) addControls(result, fixture);
        if (scrolling() || candidate() || combinedModes() || combinedSessions()) {
            result.add(new BenchPolicy("reader_candidate", io.github.jnesew.comicviewer.render.RenderTuning.READER));
            if (!scrolling()) result.add(new BenchPolicy("reader_candidate_64",
                    io.github.jnesew.comicviewer.render.RenderTuning.reader(64)));
        }
        return result;
    }

    private void addControls(List<BenchPolicy> result, String fixture) {
        BenchPolicy capacity = new BenchPolicy("capacity_admission_64", false, false, false, false, 64);
        BenchPolicy refill = new BenchPolicy("refill_64", false, true, false, false, 64);
        if (sustained()) {
            result.add(capacity);
            result.add(refill);
            return;
        }
        result.addAll(List.of(
                new BenchPolicy("admission_only", false, false, false, false, 0, true),
                new BenchPolicy("refill_only", false, true, false, false, 0), capacity, refill,
                new BenchPolicy("combined_96_mib_requested", true, true, true, true, 96)));
        if (fixture.equals("vector.pdf")) {
            result.add(new BenchPolicy("future_frame_only", false, false, true, false, 0));
            result.add(new BenchPolicy("frame_refill", false, true, true, false, 0));
            result.add(new BenchPolicy("lookahead_only", true, false, false, false, 0));
        }
    }
    List<BenchPolicy> order(String fixture, int scenario, int repeat) {
        List<BenchPolicy> result = new ArrayList<>(experiments()
                ? policies(fixture, scenarios()[scenario][1]) : policies(fixture));
        // Rotate by workload and reverse the second repeat; order is exported per case.
        if (roundTwo()) Collections.rotate(result, -(scenario % result.size()));
        if ((repeat & 1) != 0) Collections.reverse(result);
        return result;
    }
    List<BenchPolicy> order(String fixture, int scenario, int repeat, int speed) {
        // The same speed must use the same rotation even when speed traversal is reversed.
        return order(fixture, scenario + (speed > 0 ? Integer.numberOfTrailingZeros(speed) : 0), repeat);
    }
}
