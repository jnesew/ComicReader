package io.github.jnesew.comicviewer.reader;

import io.github.jnesew.comicviewer.data.LibraryDatabase;
import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.model.ComicMetadata;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

/** An adjacent request cancelled during persistence cannot publish partial library state. */
public final class AdjacentPublicationTests {
    public static void cancelledLoad(LibraryDatabase db) {
        String uri = "content://fixture/adjacent-publication";
        db.ensureImported(uri, "Original", 100, 200);
        db.applyDetectedSeries(uri, "Adjacent Test Series", "2", "", "");
        long seriesId = db.get(uri).seriesId;
        check(seriesId > 0, "Test fixture did not join the series");
        ComicMetadata original = new ComicMetadata(Map.of("Summary", "Before"), List.of());
        ComicMetadata replacement = new ComicMetadata(Map.of("Summary", "After"), List.of());
        db.storePublicationMetadata(uri, original);
        PendingRequests pending = new PendingRequests();
        var request = pending.begin(uri);
        ComicDocument cancelled = document(uri, replacement, pending::cancelAll);

        check(ContinuousSeriesController.publishAdjacent(db, cancelled, uri, seriesId, pending,
                request, () -> true) == null, "Cancelled request was published");
        check(db.get(uri).title.equals("Original"), "Cancelled request changed the title");
        check(db.publicationMetadata(uri).summary.equals("Before"),
                "Cancelled request changed the cached metadata");

        var retry = pending.begin(uri);
        check(ContinuousSeriesController.publishAdjacent(db, document(uri, replacement, () -> {}),
                uri, seriesId, pending, retry, () -> true) != null, "Current retry did not publish");
        check(db.get(uri).title.equals("Updated"), "Current request did not update the title");
        check(db.publicationMetadata(uri).summary.equals("After"),
                "Current request did not update the cached metadata");
    }

    private static ComicDocument document(String uri, ComicMetadata metadata, Runnable beforeTitle) {
        return (ComicDocument) Proxy.newProxyInstance(ComicDocument.class.getClassLoader(),
                new Class<?>[] {ComicDocument.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "key" -> uri;
                    case "metadata" -> metadata;
                    case "title" -> { beforeTitle.run(); yield "Updated"; }
                    default -> throw new AssertionError("Unexpected call: " + method.getName());
                });
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private AdjacentPublicationTests() {}
}
