package io.github.jnesew.comicviewer.render;

/** Forward actual canvas coverage at the end of each draw. Zero-area frames are not pages. */
public abstract class OpeningFrames implements RenderTrace {
    public final RenderMetrics metrics = new RenderMetrics(this);

    @Override public void tile(int event, Object owner, TileKey key, long task, long value) { }
    @Override public void draw(Object owner, TileKey key, double area, double uncovered, float centerY) { }
    @Override public void memory(long javaFree, long nativeBytes, long available, long threshold, int flags) { }
    @Override public void refusal(long room, long request, long retained, long growth, long visible,
            long backing, long decoding, long optional, long trimmed) { }
}
