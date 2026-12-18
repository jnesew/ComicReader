package io.github.jnesew.comicviewer.document;

import io.github.jnesew.comicviewer.model.PageInfo;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

import static org.junit.Assert.*;

public class DocumentPageIndexTest {
    @Test public void provisionalDimensionsUpdateLivePagesWithoutChangingSnapshots() {
        PageInfo known = new PageInfo("cover", 400, 600);
        DocumentPageIndex index = DocumentPageIndex.provisional(3, 1, known,
                i -> new PageInfo("estimate-" + i, 400, 600, false));
        var live = index.view();
        var before = index.snapshot();
        assertSame(known, live.get(1));
        assertEquals(1, index.indexedCount());
        assertFalse(index.indexed(0));
        PageInfo actual = new PageInfo("spread", 1200, 600);
        index.publish(0, actual);
        assertSame(actual, live.get(0));
        assertFalse(before.get(0).dimensionsKnown);
        assertEquals(2, index.indexedCount());
        assertThrows(UnsupportedOperationException.class, () -> live.set(0, known));
    }

    @Test public void cachedPagesAreIndependentOfTheInputList() {
        var original = new ArrayList<>(List.of(new PageInfo("only", 300, 600)));
        var index = DocumentPageIndex.cached(original);
        original.clear();
        assertEquals(1, index.size());
        assertTrue(index.indexed(0));
        assertEquals(1, index.indexedCount());
        assertEquals("only", index.get(0).name);
    }
}
