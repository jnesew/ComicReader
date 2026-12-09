package io.github.jnesew.comicviewer.ui.dialog;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class PageJumpSelectionTest {
    @Test public void prioritizesSelectedThenNearbyPhysicalPages() {
        PageJumpSelection selection = new PageJumpSelection(12, 4, 5);
        assertEquals(2, selection.firstVisible());
        assertArrayEquals(new int[]{4, 3, 5, 2, 6}, selection.previewOrder());
    }

    @Test public void keepsACompleteWindowAtEitherEdgeWithoutWrapping() {
        PageJumpSelection selection = new PageJumpSelection(20_000, 0, 50);
        assertEquals(5, selection.visibleCount);
        assertArrayEquals(new int[]{0, 1, 2, 3, 4}, selection.previewOrder());
        selection.select(Integer.MAX_VALUE);
        assertEquals(19_999, selection.selected());
        assertEquals(19_995, selection.firstVisible());
        assertArrayEquals(new int[]{19_999, 19_998, 19_997, 19_996, 19_995},
                selection.previewOrder());
    }

    @Test public void shortIssuesAndNarrowWindowsDoNotRequestExtraPages() {
        PageJumpSelection single = new PageJumpSelection(1, 2, 5);
        assertArrayEquals(new int[]{0}, single.previewOrder());
        PageJumpSelection narrow = new PageJumpSelection(8, 3, 2);
        assertArrayEquals(new int[]{3, 2}, narrow.previewOrder());
        narrow.select(Integer.MIN_VALUE);
        assertArrayEquals(new int[]{0, 1}, narrow.previewOrder());
    }
}
