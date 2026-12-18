package io.github.jnesew.comicviewer.bench;

import java.util.*;
import java.io.*;
import java.nio.file.Files;
import java.util.zip.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class BenchPlanTest {
    @Test public void comprehensiveCoversBothReaderAndDiagnosticPoliciesOncePerWorkload() {
        List<String> stages = BenchPlan.stages("comprehensive");
        assertEquals(BenchPlan.stages("round3"), stages.subList(5, stages.size()));
        stages = stages.subList(0, 5);
        int[] counts = new int[5];
        for (int i = 0; i < stages.size(); i++) {
            BenchPlan part = new BenchPlan(stages.get(i));
            assertEquals(i == 0, part.scrolling());
            assertEquals(i == 2, part.sustained());
            for (String[] scenario : part.scenarios()) {
                List<String> ids = part.policies(scenario[0]).stream().map(p -> p.id).toList();
                assertEquals(ids.size(), new HashSet<>(ids).size());
                if (part.diagnostics()) {
                    assertEquals(List.of("reader_candidate", "trace_reader", "trace_deficit"), ids);
                    for (BenchPolicy p : part.policies(scenario[0]))
                        assertSame(io.github.jnesew.comicviewer.render.RenderTuning.READER, p.tuning);
                    List<String> first = new ArrayList<>(part.order(scenario[0], 1, 0).stream().map(p -> p.id).toList());
                    Collections.reverse(first);
                    assertEquals(first, part.order(scenario[0], 1, 1).stream().map(p -> p.id).toList());
                } else assertTrue(ids.containsAll(List.of("baseline_high", "reader_candidate")));
                if (i == 3) {
                    assertEquals("single", scenario[1]);
                    assertTrue(ids.containsAll(List.of("turn_retain", "turn_predict")));
                    for (BenchPolicy policy : part.policies(scenario[0])) assertEquals(0, policy.tuning.cacheMiB);
                    var first = new ArrayList<>(part.order(scenario[0], 0, 0).stream().map(x -> x.id).toList());
                    Collections.reverse(first);
                    assertEquals(first, part.order(scenario[0], 0, 1).stream().map(x -> x.id).toList());
                } else if (i > 0 && !part.diagnostics()) {
                    for (String suite : List.of("candidate", i == 1 ? "focused" : "sustained")) {
                        for (BenchPolicy p : new BenchPlan(suite).policies(scenario[0])) assertTrue(ids.contains(p.id));
                    }
                }
                counts[i] += ids.size() * part.repeats() * part.speeds(0).length;
            }
        }
        assertArrayEquals(new int[]{48, 134, 15, 8, 24}, counts);
        assertEquals(List.of("focused"), BenchPlan.stages("focused"));
    }

    @Test public void isolatedExperimentsUseOneControlAndNoCombinedPolicies() {
        BenchPlan plan = new BenchPlan("experiments");
        assertTrue(plan.experiments());
        int count = 0;
        for (int i = 0; i < plan.scenarios().length; i++) {
            String[] scenario = plan.scenarios()[i];
            List<BenchPolicy> first = plan.order(scenario[0], i, 0, 0);
            List<BenchPolicy> second = plan.order(scenario[0], i, 1, 0);
            Collections.reverse(second);
            assertEquals(first.stream().map(p -> p.id).toList(), second.stream().map(p -> p.id).toList());
            Set<String> names = new HashSet<>();
            for (BenchPolicy p : first) {
                String name = p.tuning.experiment.name();
                assertEquals(name.equals("CONTROL") ? "trace_reader" : "trace_" + name.toLowerCase(Locale.ROOT), p.id);
                assertEquals(0, p.tuning.cacheMiB);
                assertTrue(names.add(name));
            }
            assertEquals(scenario[1].equals("single") ? Set.of("CONTROL", "RETENTION") :
                    Set.of("CONTROL", "CONTINUITY", "COVERAGE"), names);
            count += first.size() * plan.repeats();
        }
        assertEquals(22, count);
        assertEquals(1, new BenchPlan("smoke_experiments").repeats());
    }

    @Test public void roundThreeReversesEveryPairAndSeparatesNavigationSessions() {
        List<String> stages = BenchPlan.stages(BenchPlan.SUITES[0]);
        assertEquals(OriginRunner.REVISION.isEmpty() ? List.of("crossings", "nav_return", "nav_forward")
                : List.of("comparison", "crossings", "nav_return", "nav_forward"), stages);
        assertEquals(stages.stream().map(s -> "smoke_" + s).toList(), BenchPlan.stages("smoke_round3"));
        for (String stage : List.of("comparison", "crossings", "nav_return", "nav_forward")) {
            BenchPlan plan = new BenchPlan(stage);
            Set<String> workloads = new HashSet<>();
            int cases = 0;
            for (int i = 0; i < plan.scenarios().length; i++) {
                String[] scenario = plan.scenarios()[i];
                assertTrue(workloads.add(String.join("/", scenario)));
                List<BenchPolicy> first = plan.order(scenario[0], i, 0);
                List<BenchPolicy> second = plan.order(scenario[0], i, 1);
                Collections.reverse(second);
                List<String> ids = first.stream().map(p -> p.id).toList();
                assertEquals(ids, second.stream().map(p -> p.id).toList());
                assertEquals(ids.size(), new HashSet<>(ids).size());
                assertEquals(plan.comparison() ? Set.of("origin_reader", "reader_candidate") :
                        plan.navigation() ? Set.of("trace_reader", "trace_retention") :
                        scenario[1].equals("series") ? Set.of("trace_reader", "trace_coverage", "trace_transition")
                                : Set.of("trace_reader", "trace_continuity", "trace_boundary"), new HashSet<>(ids));
                for (BenchPolicy p : first) assertEquals(0, p.tuning.cacheMiB);
                cases += first.size() * plan.repeats();
            }
            assertEquals(plan.comparison() ? 48 : plan.navigation() ? 8 : 18, cases);
            if (plan.comparison()) assertTrue(workloads.containsAll(List.of("scans.cbz/single", "scans.cbz/spread",
                    "scans.cbz/continuous", "strips.cbz/continuous", "lengths.cbz/continuous", "issue-a.cbz/series")));
            assertTrue(cases + workloads.size() <= 28 || !plan.instrumented());
        }
    }

    @org.junit.Rule public org.junit.rules.TemporaryFolder root = new org.junit.rules.TemporaryFolder();

    @Test public void archivePreservesOlderResultsAndPartialCheckpointsWithoutOtherFiles() throws Exception {
        File old = root.newFolder("bench-runs", "100");
        File recent = root.newFolder("bench-runs", "200");
        Files.write(new File(old, "run.json").toPath(), "old".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(new File(old, "state.json").toPath(), "completed".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(new File(old, "other.txt").toPath(), "ignore".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(new File(recent, "run.json").toPath(), "new".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(new File(recent, "checkpoints.jsonl").toPath(), "checkpoint".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(new File(recent, "trace-28.bin").toPath(), new byte[]{1, 2});
        Files.write(new File(recent, "trace-29.bin").toPath(), new byte[]{3});
        File zipFile = root.newFile("history.zip");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(zipFile))) {
            BenchFiles.exportRuns(BenchFiles.savedRuns(root.getRoot()), zip);
        }
        try (ZipFile zip = new ZipFile(zipFile)) {
            assertEquals(5, zip.size());
            assertNotNull(zip.getEntry("runs/200/trace-28.bin"));
            assertNull(zip.getEntry("runs/200/trace-29.bin"));
            assertNotNull(zip.getEntry("runs/100/state.json"));
            assertNotNull(zip.getEntry("runs/200/checkpoints.jsonl"));
            assertNull(zip.getEntry("runs/100/other.txt"));
            for (File file : new File[]{old, recent}) {
                assertArrayEquals(Files.readAllBytes(new File(file, "run.json").toPath()),
                        zip.getInputStream(zip.getEntry("runs/" + file.getName() + "/run.json")).readAllBytes());
            }
        }
    }

    @Test public void scrollingBatteryPairsOriginalAndCurrentAtUnchangedCapacity() {
        BenchPlan plan = new BenchPlan("scrolling");
        assertTrue(plan.scrolling()); assertTrue(plan.roundTwo()); assertFalse(plan.sustained());
        assertEquals(3, plan.scenarios().length);
        List<BenchPolicy> policies = plan.policies("strips.cbz");
        assertEquals(2, policies.size());
        assertArrayEquals(new int[]{1, 2, 4, 8}, plan.speeds(0));
        assertArrayEquals(new int[]{8, 4, 2, 1}, plan.speeds(1));
        assertEquals(48, plan.scenarios().length * policies.size() * plan.repeats() * plan.speeds(0).length);
        assertFalse(policies.get(0).tuning.prioritized);
        assertTrue(policies.get(1).tuning.prioritized);
        for (BenchPolicy policy : policies) assertEquals(0, policy.tuning.cacheMiB);
        for (int speed : plan.speeds(0)) {
            List<String> first = new ArrayList<>(plan.order("strips.cbz", 1, 0, speed).stream().map(p -> p.id).toList());
            Collections.reverse(first);
            assertEquals(first, plan.order("strips.cbz", 1, 1, speed).stream().map(p -> p.id).toList());
        }
    }
    @Test public void candidateBatteryUsesMatchedBaselineAndTwoBoundedCapacities() {
        BenchPlan plan = new BenchPlan("candidate");
        assertTrue(plan.roundTwo()); assertEquals(8, plan.scenarios().length);
        List<BenchPolicy> policies = plan.policies("raster.cbz");
        assertEquals(3, policies.size());
        assertFalse(policies.get(0).tuning.prioritized);
        assertTrue(policies.get(1).tuning.prioritized);
        assertEquals(0, policies.get(1).tuning.cacheMiB);
        assertEquals(64, policies.get(2).tuning.cacheMiB);
        assertEquals(48, plan.scenarios().length * policies.size() * plan.repeats());
        BenchPlan sustained = new BenchPlan("candidate_sustained");
        assertTrue(sustained.sustained()); assertEquals(5, sustained.cycles());
        assertEquals(3, sustained.scenarios().length);
        assertEquals(2, new BenchPlan("smoke_candidate_session").cycles());
    }
    @Test public void focusedBatteryPairsOneComicAcrossThreeModesAndSeparatesRefill() {
        BenchPlan plan = new BenchPlan("focused"); Set<String> modes = new HashSet<>(); int cases = 0;
        for (String[] scenario : plan.scenarios()) {
            if (scenario[0].equals("raster.cbz")) modes.add(scenario[1]);
            List<BenchPolicy> policies = plan.policies(scenario[0]);
            assertEquals(policies.size(), policies.stream().map(p -> p.id).distinct().count());
            cases += policies.size() * plan.repeats();
        }
        assertEquals(Set.of("single", "spread", "continuous"), modes); assertEquals(102, cases);
        List<BenchPolicy> policies = plan.policies("raster.cbz");
        BenchPolicy admission = policies.stream().filter(p -> p.id.equals("admission_only")).findFirst().orElseThrow();
        assertTrue(admission.tuning.boundedAdmission()); assertFalse(admission.tuning.refill);
        assertEquals(0, admission.tuning.cacheMiB);
        BenchPolicy refill = policies.stream().filter(p -> p.id.equals("refill_64")).findFirst().orElseThrow();
        assertTrue(refill.tuning.refill); assertFalse(refill.tuning.byteLookahead); assertEquals(64, refill.tuning.cacheMiB);
    }
    @Test public void ordersReverseWithinAWorkloadAndRotateAcrossWorkloads() {
        BenchPlan plan = new BenchPlan("focused");
        List<String> first = new ArrayList<>(plan.order("raster.cbz", 2, 0).stream().map(p -> p.id).toList());
        Collections.reverse(first);
        assertEquals(first, plan.order("raster.cbz", 2, 1).stream().map(p -> p.id).toList());
        assertNotEquals(plan.order("raster.cbz", 0, 0).get(0).id, plan.order("raster.cbz", 1, 0).get(0).id);
    }
    @Test public void sustainedRunsUseMultipleCyclesWithoutPretendingToBeFreshRepeats() {
        BenchPlan plan = new BenchPlan("sustained");
        assertTrue(plan.sustained()); assertEquals(1, plan.repeats()); assertEquals(5, plan.cycles());
        assertEquals(3, plan.scenarios().length); assertEquals(3, plan.policies("images.epub").size());
        assertEquals(2, new BenchPlan("smoke_v2_session").cycles());
    }
}
