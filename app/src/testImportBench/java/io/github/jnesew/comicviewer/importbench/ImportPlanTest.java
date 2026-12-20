package io.github.jnesew.comicviewer.importbench;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipFile;

import static io.github.jnesew.comicviewer.importbench.ImportPlan.Content;
import static io.github.jnesew.comicviewer.importbench.ImportPlan.Work;
import static org.junit.Assert.*;

public class ImportPlanTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void pairedTrialsChangeOnlyRefreshAndBalanceOrder() {
        for (Work quick : ImportPlan.cases(0)) assertTrue(quick.coalesce());
        for (int suite : new int[]{2, 4}) {
            List<Work> cases = ImportPlan.cases(suite);
            assertEquals(suite == 2 ? 16 : 4, cases.size());
            for (int i = 0; i < cases.size(); i += 4) {
                Work a = cases.get(i);
                assertFalse(a.coalesce());
                Work b = a.trial(a.series(), true);
                assertEquals(Arrays.asList(a, b, b, a), cases.subList(i, i + 4));
            }
        }
        assertTrue(ImportPlan.cases(1).containsAll(ImportPlan.cases(2)));
    }

    @Test public void stressCasesCheckAcceptanceAndRejection() {
        List<Work> limits = ImportPlan.cases(3);
        assertEquals(7, limits.size());
        assertEquals(1, limits.get(0).expected());
        assertEquals(1, limits.get(1).expected());
        assertEquals(0, limits.get(2).expected());
        assertEquals(0, limits.get(3).expected());
        assertEquals(128L << 20, limits.get(5).bytes());
        assertEquals(1, limits.get(6).bytes() - limits.get(5).bytes());
    }

    @Test public void sameSizeControlAndCollisionHaveDifferentSampleBehavior() throws Exception {
        byte[] first = archive(Content.COMMON_PREFIX, 0);
        byte[] second = archive(Content.COMMON_PREFIX, 1);
        byte[] control = archive(Content.UNIQUE_PREFIX, 0);
        byte[] other = archive(Content.UNIQUE_PREFIX, 1);
        assertEquals(first.length, second.length);
        assertEquals(first.length, control.length);
        assertEquals(first.length, other.length);
        assertTrue(first.length > 262144);
        assertArrayEquals(Arrays.copyOf(first, 262144), Arrays.copyOf(second, 262144));
        assertFalse(Arrays.equals(first, second));
        assertFalse(Arrays.equals(Arrays.copyOf(control, 262144), Arrays.copyOf(other, 262144)));
        assertArrayEquals(first, archive(Content.COMMON_PREFIX, 0));
    }

    private byte[] archive(Content content, int issue) throws Exception {
        File file = folder.newFile();
        Work work = new Work("sample", 2, 4, content, true);
        Fixtures.write(file, work, issue, new byte[8], new byte[3], new byte[5], 0, () -> false);
        try (ZipFile zip = new ZipFile(file)) { assertEquals(work.entries(), zip.size()); }
        return Files.readAllBytes(file.toPath());
    }

    @Test public void openingTrialsPairIndexStatesAndLeaveRoomToTurn() {
        List<OpeningPlan> trials = OpeningPlan.cases();
        for (int count : new int[]{50, 500, 2000, 5000, 20000}) {
            for (boolean indexed : new boolean[]{true, false}) {
                assertTrue(trials.stream().anyMatch(t -> t.pages() == count && t.indexed() == indexed &&
                        t.target() == 0 && !t.shuffled() && !t.mixed() && !t.busy() && !t.pipe()));
            }
        }
        for (OpeningPlan trial : trials) {
            assertTrue(trial.target() >= 0 && trial.target() + 2 < trial.pages());
        }
    }

    @Test public void archiveComparisonsBalanceAccessAndRetainTheSameTarget() {
        for (boolean stress : new boolean[]{false, true}) {
            List<OpeningPlan> trials = OpeningPlan.comparison(stress);
            assertEquals(stress ? 4 : 14, trials.size());
            for (int i = stress ? 0 : 2; i < trials.size(); i += 4) {
                OpeningPlan a = trials.get(i);
                OpeningPlan b = trials.get(i + 1);
                assertEquals(OpeningPlan.Access.DIRECT, a.access());
                assertEquals(OpeningPlan.Access.COPY, b.access());
                assertEquals(b, trials.get(i + 2));
                assertEquals(a, trials.get(i + 3));
                assertEquals(a.id(), b.id());
                assertEquals(a.pages(), b.pages());
                assertEquals(a.target(), b.target());
                assertEquals(a.indexed(), b.indexed());
                assertEquals(stress, a.maxBytes());
                assertEquals(stress, b.maxBytes());
                if (stress) assertEquals(19998, a.target());
            }
        }
        for (OpeningPlan normal : OpeningPlan.cases()) assertFalse(normal.maxBytes());
    }

    @Test public void interruptionStopsFixtureCreation() throws Exception {
        File file = folder.newFile();
        Work work = new Work("sample", 1, 20000, Content.UNIQUE, false);
        assertThrows(InterruptedIOException.class, () -> Fixtures.write(file, work, 0,
                new byte[1], new byte[1], new byte[1], 0, () -> true));
    }
}
