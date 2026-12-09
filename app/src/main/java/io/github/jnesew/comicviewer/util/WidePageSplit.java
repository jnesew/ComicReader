package io.github.jnesew.comicviewer.util;

import io.github.jnesew.comicviewer.model.PageInfo;

/** Geometry and reading-order steps for one wide image, not a pairing of two source pages. */
public final class WidePageSplit {
    private WidePageSplit() { }

    public record Position(int page, boolean secondHalf) { }

    /** Source pixels; right is exclusive. */
    public record Crop(int left, int right) {
        public int width() { return right - left; }
    }

    public static boolean canSplit(PageInfo page) {
        return page.dimensionsKnown && page.width >= 2 && page.width * 10L >= page.height * 13L;
    }

    public static Crop crop(int width, boolean rightToLeft, boolean secondHalf) {
        int middle = width / 2;
        return rightToLeft != secondHalf ? new Crop(middle, width) : new Crop(0, middle);
    }

    public static Position adjacent(int page, boolean secondHalf, boolean split, int pageCount, int direction) {
        if (direction > 0) {
            if (split && !secondHalf) return new Position(page, true);
            if (page + 1 < pageCount) return new Position(page + 1, false);
        } else if (direction < 0) {
            if (split && secondHalf) return new Position(page, false);
            if (page > 0) return new Position(page - 1, true);
        }
        return new Position(page, secondHalf);
    }
}
