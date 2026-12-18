package io.github.jnesew.comicviewer.render;

import java.io.File;
import java.io.DataInputStream;
import java.io.FileInputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class BenchTraceTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();

    @Test public void captureIsBoundedAndStoppedCallbacksCannotOverwriteTheNextCase() throws Exception {
        long[] storage = BenchTrace.buffer();
        BenchTrace first = new BenchTrace(storage);
        for (int i = 0; i < BenchTrace.CAPACITY + 4; i++) first.frame(40, 1, .5);
        first.stop();
        assertEquals(BenchTrace.CAPACITY, first.count());
        assertEquals(4, first.dropped());
        BenchTrace second = new BenchTrace(storage);
        second.frame(300, .5, .25);
        first.frame(0, 0, 0);
        second.stop();
        assertEquals(4, first.dropped());
        File file = root.newFile();
        second.write(file);
        assertEquals(18 * Long.BYTES, file.length());
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readLong();
            assertEquals(RenderTrace.FRAME, in.readLong());
            assertEquals(300, in.readLong());
            assertEquals(500000000, in.readLong());
            assertEquals(250000000, in.readLong());
        }
    }

    @Test public void firstDrawSurvivesRepublicationAndMatchingAddressesAcrossDocuments() {
        Object a = new Object(), b = new Object();
        BenchTrace trace = new BenchTrace(BenchTrace.buffer());
        trace.register(0, a);
        trace.register(1, b);
        TileKey key = new TileKey(0, 1, 1f, 0, 0, 512, 512);
        trace.tile(RenderTrace.HIT, a, key, 0, 0);
        trace.tile(RenderTrace.HIT, a, key, 0, 0);
        trace.tile(RenderTrace.HIT, b, key, 0, 0);
        trace.tile(RenderTrace.VISIBLE, b, key, 0, 4);
        trace.tile(RenderTrace.HIT, b, key, 0, 0);
        assertEquals(4, trace.count());
    }
}
