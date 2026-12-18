package io.github.jnesew.comicviewer.render;

/** Optional observer for the synthetic bench. Implementations must never call back into the renderer. */
interface RenderTrace {
    // Stable identifiers for trace format 1. See scripts/analyze-render-bench.py.
    int QUEUE = 1, START = 2, DECODED = 3, FINISH = 4, FAILED = 5, PROMOTE = 6,
            VISIBLE = 7, OPTIONAL = 8, HISTORY = 9, EVICT = 10, DENIED = 11,
            HIT = 12, MISS = 13, FRAME = 14, GUARD = 15, DISPATCH = 16, STALE = 17;
    int OWNER_LIMIT = 1, VISIBLE_LIMIT = 2, SESSION_LIMIT = 3, OPTIONAL_LIMIT = 4,
            PRIORITY = 5, PRESSURE = 6, DEFICIT = 7, CLEAR = 8, RELEASE = 9,
            DECODER = 10, ADMISSION = 11, PUBLICATION = 12;

    void tile(int event, Object owner, TileKey key, long task, long value);
    void draw(Object owner, TileKey key, double area, double uncovered, float centerY);
    void frame(double area, double missing, double uncovered);
    void memory(long javaFree, long nativeBytes, long available, long threshold, int flags);
    void refusal(long room, long request, long reserved, long growth, long visible,
            long backing, long decoding, long optional, long trimmed);
}
