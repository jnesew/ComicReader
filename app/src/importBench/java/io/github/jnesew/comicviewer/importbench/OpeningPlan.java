package io.github.jnesew.comicviewer.importbench;

import java.util.ArrayList;
import java.util.List;

import static io.github.jnesew.comicviewer.model.ReaderDefaults.CONTINUOUS;
import static io.github.jnesew.comicviewer.model.ReaderDefaults.SINGLE;
import static io.github.jnesew.comicviewer.model.ReaderDefaults.SPREAD;

record OpeningPlan(String id, int pages, String mode, boolean indexed, int percent,
                   boolean shuffled, boolean mixed, boolean pipe, boolean busy,
                   Access access, boolean maxBytes) implements ImportPlan.Scenario {
    enum Access { AUTO, DIRECT, COPY }

    private OpeningPlan(String id, int pages, String mode, boolean indexed, int percent,
                        boolean shuffled, boolean mixed, boolean pipe, boolean busy) {
        this(id, pages, mode, indexed, percent, shuffled, mixed, pipe, busy, Access.AUTO, false);
    }

    boolean deflated() { return mixed && access != Access.AUTO; }

    int target() { return maxBytes ? pages - 2 : pages * percent / 100; }

    static List<OpeningPlan> comparison(boolean stress) {
        List<OpeningPlan> cases = new ArrayList<>();
        if (!stress) {
            for (Access access : new Access[]{Access.DIRECT, Access.COPY}) {
                cases.add(new OpeningPlan("warmup", 50, SINGLE, true, 0,
                        false, false, false, false, access, false));
            }
        }
        for (int count : stress ? new int[]{20000} : new int[]{500, 5000, 20000}) {
            boolean mixed = count == 5000;
            boolean resume = mixed || stress;
            String name = stress ? "4GiB" : mixed ? "mixed-resume" : "first-" + count;
            for (Access access : new Access[]{Access.DIRECT, Access.COPY, Access.COPY, Access.DIRECT}) {
                cases.add(new OpeningPlan(name, count, SINGLE, resume, resume ? 95 : 0,
                        mixed, mixed, false, false, access, stress));
            }
        }
        return cases;
    }

    static List<OpeningPlan> cases() {
        List<OpeningPlan> cases = new ArrayList<>();
        cases.add(new OpeningPlan("warmup", 50, SINGLE, true, 0, false, false, false, false));
        for (int count : new int[]{50, 500, 2000, 5000, 20000}) {
            cases.add(new OpeningPlan("first-" + count, count, SINGLE, false, 0, false, false, false, false));
            cases.add(new OpeningPlan("indexed-" + count, count, SINGLE, true, 0, false, false, false, false));
        }
        for (String mode : new String[]{SINGLE, SPREAD, CONTINUOUS}) {
            cases.add(new OpeningPlan(mode + "-first", 5000, mode, false, 0, true, true, false, false));
            cases.add(new OpeningPlan(mode + "-middle", 5000, mode, true, 50, true, true, false, false));
            cases.add(new OpeningPlan(mode + "-late", 5000, mode, true, 95, true, true, false, false));
        }
        cases.add(new OpeningPlan("pipe", 2000, SINGLE, true, 0, false, false, true, false));
        cases.add(new OpeningPlan("during-import", 2000, SINGLE, true, 0, false, false, false, true));
        return cases;
    }
}
