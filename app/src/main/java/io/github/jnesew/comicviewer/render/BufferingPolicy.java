package io.github.jnesew.comicviewer.render;

/** Session-wide limits for speculative decoding. Visible tile limits stay unchanged. */
public final class BufferingPolicy {
    public static final String DEVICE_DEFAULT = "device_default";
    public static final String STANDARD = "standard";
    public static final String INCREASED = "increased";
    public static final String HIGH = "high";
    private static final long MIB = 1024L * 1024L;

    private BufferingPolicy() { }

    /** RAM classes allow kernel reservations; runtime guards separately limit actual work. */
    public static String deviceDefault(long totalMemoryBytes) {
        if (totalMemoryBytes >= 6800L * MIB) return HIGH;
        if (totalMemoryBytes >= 3400L * MIB) return INCREASED;
        return STANDARD;
    }

    public static String preferenceChoice(String saved) {
        return STANDARD.equals(saved) || INCREASED.equals(saved) || HIGH.equals(saved)
                ? saved : DEVICE_DEFAULT;
    }

    public static String resolvePreference(String saved, String deviceDefault) {
        String choice = preferenceChoice(saved);
        return DEVICE_DEFAULT.equals(choice) ? normalize(deviceDefault) : choice;
    }

    /** Native bitmap buffers are outside the Java heap on every supported Android version. */
    public static boolean hasMemoryRoom(long heapBytes, long availableHeapBytes,
            long nativeAllocatedBytes, long totalMemoryBytes, long availableMemoryBytes,
            long systemThresholdBytes, boolean lowMemory, boolean lowRam) {
        return headroomBytes(heapBytes, availableHeapBytes, nativeAllocatedBytes, totalMemoryBytes,
                availableMemoryBytes, systemThresholdBytes, lowMemory, lowRam) >= 0;
    }

    static final long PRESSURE = Long.MIN_VALUE;

    /** Bytes available to optional work. A negative balance measures the native deficit.
     * System pressure, missing samples and exhausted Java headroom require a full trim. */
    static long headroomBytes(long heapBytes, long availableHeapBytes,
            long nativeAllocatedBytes, long totalMemoryBytes, long availableMemoryBytes,
            long systemThresholdBytes, boolean lowMemory, boolean lowRam) {
        if (nativeAllocatedBytes < 0 || lowMemory || lowRam || heapBytes <= 0L || totalMemoryBytes <= 0L ||
                availableHeapBytes < Math.max(16L * MIB, heapBytes / 10L)) return PRESSURE;
        long systemReserve = Math.max(0L, systemThresholdBytes) +
                Math.max(256L * MIB, totalMemoryBytes / 20L);
        if (availableMemoryBytes < systemReserve) return PRESSURE;
        long javaUsed = Math.max(0L, heapBytes - availableHeapBytes);
        // Pixel reservations cover backing/output allocations. Keep additional codec headroom
        // proportional to the largest backing allowed by this session, including on small heaps.
        long allocationCeiling = Math.min(512L * MIB,
                Math.min(heapBytes, totalMemoryBytes / 8L));
        long decodeReserve = backingBytesPerDocument(heapBytes) + 8L * MIB;
        long nativeLimit = allocationCeiling - decodeReserve - javaUsed;
        if (nativeLimit < 0) return PRESSURE;
        return Math.min(availableMemoryBytes - systemReserve, nativeLimit - nativeAllocatedBytes);
    }

    public static String normalize(String value) {
        return INCREASED.equals(value) || HIGH.equals(value) ? value : STANDARD;
    }

    public static int lookaheadViewports(String value) {
        return switch (normalize(value)) {
            case INCREASED -> 1;
            case HIGH -> 3;
            default -> 0;
        };
    }

    public static float behindViewports(String value) {
        return HIGH.equals(normalize(value)) ? .5f : 0f;
    }

    public static int queuedTiles(String value) {
        return switch (normalize(value)) {
            case INCREASED -> 8;
            case HIGH -> 16;
            default -> 0;
        };
    }

    public static long backingBytesPerDocument(long heapBytes) {
        return Math.min(64L * MIB, Math.max(24L * MIB, heapBytes / 8L));
    }

    /** Retained tiles, sampled backing images and admitted output share this session ceiling. */
    public static long sessionBytes(long heapBytes) {
        return Math.min(192L * MIB, Math.max(48L * MIB, heapBytes / 2L));
    }

    public static long previewBytes(long heapBytes) {
        return Math.min(12L * MIB, Math.max(4L * MIB, heapBytes / 32L));
    }

    /** Leave room for previews, one backing image and three in-flight raster tiles. */
    public static long visibleSessionBytes(long heapBytes) {
        return Math.max(8L * MIB, sessionBytes(heapBytes) - previewBytes(heapBytes) -
                backingBytesPerDocument(heapBytes) - 8L * MIB);
    }

    /** Three open renderers plus speculative tiles must leave substantial Java heap free. */
    public static long speculativeBytes(String value, long heapBytes) {
        if (STANDARD.equals(normalize(value))) return 0L;
        long visible = 3L * backingBytesPerDocument(heapBytes);
        long room = Math.max(0L, heapBytes * 3L / 5L - visible -
                Math.max(16L * MIB, heapBytes / 10L));
        long target = HIGH.equals(normalize(value)) ? 48L * MIB : 24L * MIB;
        return Math.max(0L, Math.min(target, room));
    }
}
