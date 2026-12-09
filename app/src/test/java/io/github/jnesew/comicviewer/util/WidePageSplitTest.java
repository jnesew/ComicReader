package io.github.jnesew.comicviewer.util;

import io.github.jnesew.comicviewer.model.PageInfo;
import org.junit.Test;
import static org.junit.Assert.*;

public final class WidePageSplitTest {
    @Test public void wideThresholdUsesOnlyKnownDimensions() {
        assertTrue(WidePageSplit.canSplit(new PageInfo("wide", 1300, 1000)));
        assertFalse(WidePageSplit.canSplit(new PageInfo("near", 1299, 1000)));
        assertFalse(WidePageSplit.canSplit(new PageInfo("portrait", 1000, 1300)));
        assertFalse(WidePageSplit.canSplit(new PageInfo("estimated", 2000, 1000, false)));
    }

    @Test public void readingOrderUsesBothCropsWithoutLosingAnOddColumn() {
        var left = new WidePageSplit.Crop(0, 650);
        var right = new WidePageSplit.Crop(650, 1301);
        assertEquals(left, WidePageSplit.crop(1301, false, false));
        assertEquals(right, WidePageSplit.crop(1301, false, true));
        assertEquals(right, WidePageSplit.crop(1301, true, false));
        assertEquals(left, WidePageSplit.crop(1301, true, true));
        assertEquals(1301, left.width() + right.width());
    }

    @Test public void forwardAndBackwardKeepTheSamePhysicalPageAcrossItsHalves() {
        assertEquals(new WidePageSplit.Position(1, true),
                WidePageSplit.adjacent(1, false, true, 3, 1));
        assertEquals(new WidePageSplit.Position(2, false),
                WidePageSplit.adjacent(1, true, true, 3, 1));
        assertEquals(new WidePageSplit.Position(1, false),
                WidePageSplit.adjacent(1, true, true, 3, -1));
        assertEquals(new WidePageSplit.Position(1, true),
                WidePageSplit.adjacent(2, false, false, 3, -1));
        assertEquals(new WidePageSplit.Position(2, false),
                WidePageSplit.adjacent(1, false, false, 3, 1));
    }

    @Test public void neitherDocumentEdgeWrapsAndFinalPageStillHasASecondHalf() {
        assertEquals(new WidePageSplit.Position(0, false),
                WidePageSplit.adjacent(0, false, true, 1, -1));
        assertEquals(new WidePageSplit.Position(0, true),
                WidePageSplit.adjacent(0, false, true, 1, 1));
        assertEquals(new WidePageSplit.Position(0, true),
                WidePageSplit.adjacent(0, true, true, 1, 1));
    }
}
