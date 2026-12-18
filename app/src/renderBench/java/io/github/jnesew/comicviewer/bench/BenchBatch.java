package io.github.jnesew.comicviewer.bench;

import io.github.jnesew.comicviewer.document.ComicDocument;
import org.json.JSONObject;
import java.io.File;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** One schedule, fixture set, export and sequence across both renderer implementations. */
final class BenchBatch {
    interface Runner {
        void one(BenchPolicy policy, String fixture, String mode, int repeat, int order, int speed) throws Exception;
    }
    final RenderBenchActivity host;
    final AtomicBoolean stopped;
    final BenchPlan plan;
    final BenchFiles files;
    final List<JSONObject> results = new ArrayList<>();
    final Map<String, File> prepared = new HashMap<>();
    int sequence;

    BenchBatch(RenderBenchActivity host, AtomicBoolean stopped, String suite, BenchFiles files) {
        this.host = host; this.stopped = stopped; this.plan = new BenchPlan(suite); this.files = files;
    }
    private void check() throws InterruptedException {
        if (stopped.get()) throw new InterruptedException("Stopped or activity interrupted");
    }
    String run(JSONObject state) throws Exception {
        String[][] scenarios = plan.scenarios();
        Set<String> fixtures = new LinkedHashSet<>();
        for (String[] scenario : scenarios) {
            fixtures.add(scenario[0]);
            if (scenario[1].equals("series")) fixtures.addAll(List.of("issue-b.cbz", "issue-c.cbz"));
        }
        if (plan.scrolling()) fixtures.add("strips.cbz");
        for (String name : fixtures) {
            check(); prepared.put(name, BenchFiles.fixture(host, name));
        }
        BenchRunner current = new BenchRunner(this);
        Runner origin = plan.comparison() ? new OriginRunner(this) : null;
        for (int repeat = 0; repeat < plan.repeats(); repeat++) {
            for (int index = 0; index < scenarios.length; index++) {
                String[] scenario = scenarios[index];
                int[] speeds = plan.speeds(repeat);
                for (int speedIndex = 0; speedIndex < speeds.length; speedIndex++) {
                    int speed = speeds[speedIndex];
                    List<BenchPolicy> order = plan.order(scenario[0], index, repeat, speed);
                    if (repeat == 0 && speedIndex == 0) {
                        if (origin == null) {
                            current.one(plan.policies(scenario[0], scenario[1]).get(0), scenario[0], scenario[1], -1, -1, speed);
                        } else {
                            for (BenchPolicy policy : order) {
                                Runner runner = policy.id.equals("origin_reader") ? origin : current;
                                runner.one(policy, scenario[0], scenario[1], -1, -1, speed);
                            }
                        }
                    }
                    for (int slot = 0; slot < order.size(); slot++) {
                        check();
                        BenchPolicy policy = order.get(slot);
                        Runner runner = policy.id.equals("origin_reader") ? Objects.requireNonNull(origin) : current;
                        runner.one(policy, scenario[0], scenario[1], repeat, slot, speed);
                        Thread.sleep(plan.shortRun() ? 100 : 400);
                    }
                }
            }
        }
        if (plan.scrolling()) {
            check();
            try (ComicDocument strip = current.open(prepared.get("strips.cbz"))) {
                JSONObject pixels = SeamProbe.run(host, strip, stopped);
                state.put("seam_probe", pixels);
                check();
                if (pixels.getBoolean("warning")) return "completed_with_case_errors";
            }
        }
        for (JSONObject result : results) {
            String status = result.getString("status");
            if (!status.equals("completed") && !status.equals("warmup")) return "completed_with_case_errors";
        }
        return "completed";
    }
}
