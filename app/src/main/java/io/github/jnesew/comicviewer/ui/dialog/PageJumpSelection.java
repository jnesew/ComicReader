package io.github.jnesew.comicviewer.ui.dialog;

/** Local, physical-page selection for one sheet. Only its explicit Go action reads the result. */
final class PageJumpSelection {
    static final int MAX_THUMBNAILS = 5;

    final int pageCount;
    final int visibleCount;
    private int selected;

    PageJumpSelection(int pageCount, int initialPage, int visibleCount) {
        if (pageCount <= 0) throw new IllegalArgumentException("The document must have pages.");
        this.pageCount = pageCount;
        this.visibleCount = Math.min(pageCount, Math.max(1, Math.min(visibleCount, MAX_THUMBNAILS)));
        select(initialPage);
    }

    int selected() { return selected; }

    void select(int page) {
        selected = Math.max(0, Math.min(page, pageCount - 1));
    }

    int firstVisible() {
        return Math.max(0, Math.min(selected - visibleCount / 2, pageCount - visibleCount));
    }

    int[] previewOrder() {
        int first = firstVisible();
        int last = first + visibleCount - 1;
        int[] result = new int[visibleCount];
        int used = 0;
        result[used++] = selected;
        for (int delta = 1; used < result.length; delta++) {
            if (selected - delta >= first) result[used++] = selected - delta;
            if (selected + delta <= last) result[used++] = selected + delta;
        }
        return result;
    }
}
