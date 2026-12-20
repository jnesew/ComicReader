package io.github.jnesew.comicviewer.importbench;

import java.util.ArrayList;
import java.util.List;

import io.github.jnesew.comicviewer.util.InputLimits;

final class ImportPlan {
    enum Content { UNIQUE, COPIES, COMMON_PREFIX, UNIQUE_PREFIX, UNKNOWN_SIZE, PIPE, BROKEN, PADDED }
    interface Scenario {
        String id();
        default boolean coalesce() { return false; }
    }

    record Work(String id, int books, int pages, int entries, long bytes, Content content,
                boolean folder, boolean series, boolean coalesce) implements Scenario {
        Work(String id, int books, int pages, Content content, boolean folder) {
            this(id, books, pages, pages + (hasPadding(content) ? 2 : 1),
                    0, content, folder, false, true);
        }

        static boolean hasPadding(Content content) {
            return content == Content.COMMON_PREFIX || content == Content.UNIQUE_PREFIX ||
                    content == Content.PADDED;
        }

        int expected() {
            if (content == Content.BROKEN || pages > InputLimits.MAX_PAGES ||
                    entries > InputLimits.MAX_ARCHIVE_ENTRIES) return 0;
            return content == Content.COPIES && folder ? 1 : books;
        }

        Work trial(boolean series, boolean coalesce) {
            return new Work(id, books, pages, entries, bytes, content, folder, series, coalesce);
        }
    }

    static List<Work> cases(int suite) {
        List<Work> plan = new ArrayList<>();
        if (suite == 0 || suite == 1) {
            plan.add(new Work("batch", 8, 12, Content.UNIQUE, false));
            plan.add(new Work("tree", 8, 12, Content.UNIQUE, true));
            plan.add(new Work("copies", 6, 4, Content.COPIES, true));
            if (suite == 1) plan.add(new Work("distinct-prefix", 20, 4, Content.UNIQUE_PREFIX, true));
            plan.add(new Work("shared-prefix", suite == 0 ? 4 : 20, 4, Content.COMMON_PREFIX, true));
            plan.add(new Work("pipe", 2, 8, Content.PIPE, false));
            plan.add(new Work("bad-last-page", 1, 4, Content.BROKEN, false));
            if (suite == 0) return plan;
            plan.add(new Work("unknown-size", 8, 12, Content.UNKNOWN_SIZE, false));
            plan.add(new Work("long-batch", 2, 1000, Content.UNIQUE, false));
            plan.add(new Work("long-tree", 2, 1000, Content.UNIQUE, true));
        }
        if (suite == 1 || suite == 2) {
            for (boolean folder : new boolean[]{false, true}) {
                Work grid = new Work(folder ? "tree-grid" : "batch-grid", 100, 8, Content.UNIQUE, folder);
                for (boolean series : new boolean[]{false, true}) {
                    for (boolean trial : new boolean[]{false, true, true, false}) {
                        plan.add(grid.trial(series, trial));
                    }
                }
            }
        }
        if (suite == 3) {
            for (int delta : new int[]{0, 1}) {
                int pages = InputLimits.MAX_PAGES + delta;
                plan.add(new Work("pages-" + pages, 1, pages, Content.UNIQUE, false));
                int entries = InputLimits.MAX_ARCHIVE_ENTRIES + delta;
                plan.add(new Work("entries-" + entries, 1, 2, entries, 0, Content.UNIQUE, false, false, false));
            }
            for (long bytes : new long[]{127L << 20, 128L << 20, (128L << 20) + 1}) {
                plan.add(new Work("bytes-" + bytes, 1, 4, 6, bytes, Content.PADDED, false, false, false));
            }
        }
        if (suite == 4) {
            Work scale = new Work("large-tree", 500, 4, Content.UNIQUE, true);
            for (boolean trial : new boolean[]{false, true, true, false}) plan.add(scale.trial(false, trial));
        }
        return plan;
    }
}
