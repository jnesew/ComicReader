package io.github.jnesew.comicviewer.render;

import android.content.Context;
import android.os.SystemClock;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;

/** Case-local events in a reusable fixed buffer. Only the bench variant can record or inject a deficit. */
public final class BenchTrace implements RenderTrace {
    public static final int CAPACITY = 16384;
    private static final int STRIDE = 18;
    private static final long DEFICIT_BYTES = 4L << 20;
    private final long[] data;
    private final Object[] owners = new Object[3];
    // Suppress repeated exact draws until the address is published again. Collisions
    // can only add redundant hits, never hide the first hit after publication.
    private final TileKey[] hits = new TileKey[256];
    private final Object[] hitOwners = new Object[256];
    private int count, dropped;
    private boolean stopped, inject;
    private long realRoom, javaFree, nativeBytes, available, threshold;
    private int flags;

    public static long[] buffer() { return new long[CAPACITY * STRIDE]; }

    public BenchTrace(long[] data) {
        this.data = data;
        Arrays.fill(data, 0);
    }

    public RenderMetrics metrics() { return new RenderMetrics(this); }
    public synchronized void register(int index, Object renderer) { owners[index] = renderer; }

    public RenderCoordinator coordinator(Context context, RenderTuning tuning, RenderMetrics metrics) {
        long heap = Runtime.getRuntime().maxMemory();
        AndroidBufferingMemory monitor = new AndroidBufferingMemory(context, heap);
        return new RenderCoordinator(heap, BufferingPolicy.HIGH, SystemClock::elapsedRealtime, tuning, metrics, () -> {
            realRoom = monitor.headroomBytes(this);
            return inject ? Math.min(realRoom, -DEFICIT_BYTES) : realRoom;
        });
    }

    /** Exercise the real refusal path once, without allocating pressure or relaxing a real limit. */
    public void probe(RenderCoordinator coordinator, boolean simulate) {
        synchronized (coordinator) {
            inject = simulate;
            try {
                if (coordinator.beginSpeculativeDecode()) coordinator.endSpeculativeDecode();
            } finally { inject = false; }
        }
    }

    private int next(int event) {
        if (stopped) return -1;
        if (count == CAPACITY) { dropped++; return -1; }
        int i = count++ * STRIDE;
        data[i] = System.nanoTime();
        data[i + 1] = event;
        return i;
    }

    private int address(int event, Object owner, TileKey key) {
        int i = next(event);
        if (i < 0) return i;
        int slot = 0;
        while (slot < owners.length && owners[slot] != owner) slot++;
        data[i + 2] = slot;
        data[i + 3] = key.page();
        data[i + 4] = key.sample();
        data[i + 5] = Float.floatToIntBits(key.renderScale());
        data[i + 6] = key.x();
        data[i + 7] = key.y();
        data[i + 8] = key.width();
        data[i + 9] = key.height();
        return i;
    }

    @Override public synchronized void tile(int event, Object owner, TileKey key, long task, long value) {
        if (stopped) return;
        if (event == HIT || event == VISIBLE) {
            int index = (key.page() * 37 + key.x() + 11 * key.y()) & 255;
            if (event == HIT && hitOwners[index] == owner && key.equals(hits[index])) return;
            hits[index] = event == HIT ? key : null;
            hitOwners[index] = owner;
        }
        int i = address(event, owner, key);
        if (i < 0) return;
        data[i + 10] = task;
        data[i + 11] = value;
    }

    @Override public synchronized void draw(Object owner, TileKey key, double area, double uncovered, float centerY) {
        int i = address(MISS, owner, key);
        if (i < 0) return;
        data[i + 11] = Math.round(area * 1000);
        data[i + 12] = Math.round(uncovered * 1000);
        data[i + 13] = Math.round(centerY);
    }

    @Override public synchronized void frame(double area, double missing, double uncovered) {
        int i = next(FRAME);
        if (i < 0) return;
        data[i + 2] = Math.round(area);
        data[i + 3] = Math.round(missing * 1e9);
        data[i + 4] = Math.round(uncovered * 1e9);
    }

    // The coordinator serializes the monitor sample and the resulting decision under its own lock.
    @Override public void memory(long javaFree, long nativeBytes, long available, long threshold, int flags) {
        this.javaFree = javaFree;
        this.nativeBytes = nativeBytes;
        this.available = available;
        this.threshold = threshold;
        this.flags = flags;
    }

    @Override public synchronized void refusal(long room, long request, long reserved, long growth,
            long visible, long backing, long decoding, long optional, long trimmed) {
        int i = next(GUARD);
        if (i < 0) return;
        data[i + 2] = realRoom;
        data[i + 3] = room;
        data[i + 4] = request;
        data[i + 5] = reserved;
        data[i + 6] = growth;
        data[i + 7] = visible;
        data[i + 8] = backing;
        data[i + 9] = decoding;
        data[i + 10] = optional;
        data[i + 11] = trimmed;
        data[i + 12] = javaFree;
        data[i + 13] = nativeBytes;
        data[i + 14] = available;
        data[i + 15] = threshold;
        data[i + 16] = flags;
        data[i + 17] = inject ? 1 : 0;
    }

    public synchronized void stop() { stopped = true; }
    public int count() { return count; }
    public int dropped() { return dropped; }

    public void write(File file) throws IOException {
        if (!stopped) throw new IllegalStateException("Still recording");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file)))) {
            for (int i = 0; i < count * STRIDE; i++) out.writeLong(data[i]);
        }
    }
}
