package io.github.jnesew.comicviewer.document;

import android.content.Context;

import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.model.PageInfo;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntFunction;

/** One indexing worker publishes immutable dimensions into a fixed, live page list. */
public final class DocumentPageIndex {
    private final AtomicReferenceArray<PageInfo> pages;
    private final boolean[] indexed;
    private final List<PageInfo> view;
    private volatile int indexedCount;

    private DocumentPageIndex(int size, IntFunction<PageInfo> initial) {
        pages = new AtomicReferenceArray<>(size);
        indexed = new boolean[size];
        for (int i = 0; i < size; i++) pages.set(i, initial.apply(i));
        view = Collections.unmodifiableList(new AbstractList<>() {
            @Override public PageInfo get(int index) { return pages.get(index); }
            @Override public int size() { return pages.length(); }
        });
    }

    public static DocumentPageIndex cached(List<PageInfo> cached) {
        DocumentPageIndex result = new DocumentPageIndex(cached.size(), cached::get);
        Arrays.fill(result.indexed, true);
        result.indexedCount = cached.size();
        return result;
    }

    public static DocumentPageIndex provisional(int count, int target, PageInfo known,
            IntFunction<PageInfo> estimate) {
        DocumentPageIndex result = new DocumentPageIndex(count, i -> i == target ? known : estimate.apply(i));
        result.indexed[target] = true;
        result.indexedCount = 1;
        return result;
    }

    public int size() { return pages.length(); }
    public int indexedCount() { return indexedCount; }
    public PageInfo get(int index) { return pages.get(index); }
    public List<PageInfo> view() { return view; }
    public List<PageInfo> snapshot() {
        List<PageInfo> result = new ArrayList<>(size());
        for (int i = 0; i < size(); i++) result.add(pages.get(i));
        return result;
    }

    /** Only the document's indexing worker reads or changes the per-page flags. */
    public boolean indexed(int index) { return indexed[index]; }

    public void publish(int index, PageInfo page) {
        pages.set(index, page);
        if (!indexed[index]) {
            indexed[index] = true;
            indexedCount++;
        }
    }

    public void reportProgress(int index, Context context, ComicDocument.ProgressCallback progress,
            ComicDocument.IndexCallback callback) {
        if (index % 12 != 0 && index != size() - 1) return;
        if (progress != null) progress.update(context.getString(
                R.string.reader_reading_page_information, index + 1, size()));
        callback.onProgress(indexedCount, size());
        callback.onPagesUpdated();
    }
}
