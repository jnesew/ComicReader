package io.github.jnesew.comicviewer.data;

import android.app.Instrumentation;
import android.content.Intent;
import android.database.sqlite.SQLiteException;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.provider.DocumentsContract;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Bookmark;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Position;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.ReadStatus;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Title;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackupJson;
import io.github.jnesew.comicviewer.document.DocumentInfo;
import io.github.jnesew.comicviewer.library.LibraryImportCoordinator;

/** Uses the production SQLite merge; one case also verifies exact bytes through a SAF provider. */
final class ReadingStateBackupStoreTests {
    private static final String A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String C = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";
    private static final String SAMPLE = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";
    private static final String FIRST = "content://fixture/new-one";
    private static final String SECOND = "content://fixture/new-two";

    static void exportAndMerge(LibraryDatabase db) {
        seed(db, FIRST, A, 100);
        db.toggleBookmark(FIRST, 1);
        db.applyDetectedSeries(FIRST, "", "", "folder-key", "Local series");
        long series = db.get(FIRST).seriesId;
        db.toggleSeriesFavorite(series);
        seed(db, SECOND, "", 200);
        db.toggleFavorite(SECOND);
        seed(db, "content://fixture/unsupported-folder", A, 300);
        db.getWritableDatabase().execSQL(
                "INSERT INTO image_folders(uri) VALUES(?)",
                new Object[]{"content://fixture/unsupported-folder"});

        var store = new ReadingStateBackupStore(db, (id, cancellation) -> id.full());
        var before = store.snapshot(new CancellationSignal());
        equal(1, before.backup().titles().size());
        equal(1L, before.skippedTitles());
        equal(1L, before.skippedImageFolders());
        equal(1L, before.skippedSeries());
        equal(A, before.backup().titles().get(0).sha256());
        try {
            var bytes = new ByteArrayOutputStream();
            ReadingStateBackupJson.write(bytes, before.backup());
            String json = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            check(!json.contains("content://") && !json.contains("Local series"));
            equal(before.backup(), ReadingStateBackupJson.read(new ByteArrayInputStream(bytes.toByteArray())));

            var incoming = new ReadingStateBackup(List.of(title(A, 4), title(C, 4)));
            var preview = store.preview(incoming, new CancellationSignal());
            equal(1, preview.matched());
            equal(1, preview.unmatched());
            equal(0, preview.ambiguous());
            equal(1, db.get(FIRST).page);
            check(!db.get(FIRST).favorite);
            equal(new ReadingStateBackupStore.Restore(1, 1, 1),
                    store.restore(preview, new CancellationSignal()));
            var actual = db.get(FIRST);
            equal(4, actual.page); equal(.5f, actual.scrollRatio); equal(50L, actual.lastOpened);
            equal("Local title", actual.title); equal("rtl", actual.readingDirection);
            equal(series, actual.seriesId);
            check(actual.favorite && actual.read);
            equal(List.of(1, 2), db.bookmarks(FIRST));
            equal(1, db.get(SECOND).page);
            check(store.isLibraryDocument(FIRST) && !store.isLibraryDocument("content://fixture/backup.json"));

            var alreadyRestored = store.preview(incoming, new CancellationSignal());
            equal(new ReadingStateBackupStore.Restore(1, 0, 0),
                    store.restore(alreadyRestored, new CancellationSignal()));
            equal(List.of(1, 2), db.bookmarks(FIRST));
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    static void ambiguityAndRollback(LibraryDatabase db) {
        seed(db, FIRST, A, 100);
        seed(db, SECOND, "", 100);
        var store = new ReadingStateBackupStore(db,
                (id, cancellation) -> FIRST.equals(id.uri()) ? A : "");
        var wanted = new ReadingStateBackup(List.of(title(A, 4)));
        // A plausible same-size candidate whose bytes were not verified blocks a would-be match.
        var unverified = store.preview(wanted, new CancellationSignal());
        equal(0, unverified.matched());
        equal(1, unverified.unmatched());
        // Definitive duplicate is distinguished from a missing/unverified source.
        db.setLibraryFingerprint(SECOND, 100, SAMPLE, A);
        var ambiguous = store.preview(wanted, new CancellationSignal());
        equal(0, ambiguous.matched());
        equal(1, ambiguous.ambiguous());

        db.setLibraryFingerprint(SECOND, 100, SAMPLE, B);
        var both = new ReadingStateBackupStore(db, (id, cancellation) -> id.full());
        var incoming = new ReadingStateBackup(List.of(title(A, 4), title(B, 3)));
        var preview = both.preview(incoming, new CancellationSignal());
        equal(2, preview.matched());
        // Failure after the first row and its bookmarks were updated must roll back both.
        db.getWritableDatabase().execSQL("CREATE TRIGGER reject_second_backup_update " +
                "BEFORE UPDATE ON progress WHEN OLD.uri='" + SECOND + "' " +
                "BEGIN SELECT RAISE(ABORT,'test rollback'); END");
        try {
            both.restore(preview, new CancellationSignal());
            throw new AssertionError("Expected rollback");
        } catch (SQLiteException expected) {
            equal(1, db.get(FIRST).page);
            check(!db.get(FIRST).favorite);
            equal(List.of(), db.bookmarks(FIRST));
            equal(1, db.get(SECOND).page);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
        var cancelled = new CancellationSignal();
        cancelled.cancel();
        try {
            both.preview(incoming, cancelled);
            throw new AssertionError("Expected cancellation");
        } catch (OperationCanceledException expected) {
            equal(1, db.get(FIRST).page);
        }
    }

    static void rejectsNewUnverifiedCandidate(LibraryDatabase db) throws IOException {
        seed(db, FIRST, A, 100);
        AtomicBoolean insertDuringVerification = new AtomicBoolean();
        var store = new ReadingStateBackupStore(db, (id, cancellation) -> {
            if (insertDuringVerification.compareAndSet(true, false)) seed(db, SECOND, "", 100);
            return id.full();
        });
        var wanted = new ReadingStateBackup(List.of(title(A, 4)));
        var preview = store.preview(wanted, new CancellationSignal());
        equal(1, preview.matched());
        insertDuringVerification.set(true);
        try {
            store.restore(preview, new CancellationSignal());
            throw new AssertionError("A new unverified candidate must invalidate the match");
        } catch (ReadingStateBackupStore.LibraryChangedException expected) {
            equal(1, db.get(FIRST).page);
            equal(List.of(), db.bookmarks(FIRST));
            equal(0, store.preview(wanted, new CancellationSignal()).matched());
        }
    }

    static void protectsExportAliases(Instrumentation test, LibraryDatabase db) throws IOException {
        String authority = "fixture";
        Uri tree = DocumentsContract.buildTreeDocumentUri(authority, "root");
        Uri scanned = DocumentsContract.buildDocumentUriUsingTree(tree, "root/issue.cbz");
        Uri page = DocumentsContract.buildDocumentUriUsingTree(tree, "root/pages/01.jpg");
        String folder = "content://fixture/folder";
        db.getWritableDatabase().execSQL(
                "INSERT INTO scanned_files(source_identity,tree_uri,document_id,document_uri,canonical_uri) "
                        + "VALUES(?,?,?,?,?)",
                new Object[]{"scan", tree.toString(), "root/issue.cbz", scanned.toString(), FIRST});
        db.getWritableDatabase().execSQL("INSERT INTO image_folders(uri) VALUES(?)",
                new Object[]{folder});
        db.getWritableDatabase().execSQL(
                "INSERT INTO archive_pages(uri,position,entry_name,width,height) VALUES(?,0,?,100,100)",
                new Object[]{folder, page.toString()});
        var store = new ReadingStateBackupStore(db, (id, cancellation) -> id.full());
        var export = store.snapshot(new CancellationSignal());
        for (String id : List.of("root/issue.cbz", "root/pages/01.jpg")) {
            Uri alias = DocumentsContract.buildDocumentUri(authority, id);
            try {
                store.writeExport(test.getTargetContext(), alias, export, new CancellationSignal());
                throw new AssertionError("Library source alias was accepted");
            } catch (IOException expected) {
                equal("Backup destination is a registered comic.", expected.getMessage());
            }
        }
        check(!store.isLibraryDocument(DocumentsContract.buildDocumentUri(
                "other", "root/issue.cbz").toString()));

        var context = test.getTargetContext();
        Uri comic = grantedComic(test);
        var resolver = context.getContentResolver();
        Uri provider = Uri.parse("content://" + comic.getAuthority());
        Uri output = DocumentsContract.buildDocumentUri(comic.getAuthority(), "backup-output");
        resolver.call(provider, "fixture-reset", null, null);
        try {
            var sample = new ReadingStateBackup(List.of(title(A, 4)));
            store.writeExport(context, output, new ReadingStateBackupStore.Export(sample, 0, 0, 0),
                    new CancellationSignal());
            try {
                store.writeExport(context, output, export, new CancellationSignal());
                throw new AssertionError("Existing nonempty file was accepted");
            } catch (IOException expected) {
                equal("Choose a new, empty backup file.", expected.getMessage());
            }
            try (var input = resolver.openInputStream(output)) {
                equal(sample, ReadingStateBackupJson.read(input));
            }
        } finally {
            resolver.call(provider, "fixture-reset", null, null);
        }
    }

    static void importWithoutOpeningAllowsPositionRestore(Instrumentation test, LibraryDatabase db)
            throws IOException, InterruptedException {
        var context = test.getTargetContext();
        Uri comic = grantedComic(test);
        var resolver = context.getContentResolver();
        Uri provider = Uri.parse("content://" + comic.getAuthority());
        resolver.call(provider, "fixture-reset", null, null);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicInteger imported = new AtomicInteger();
        var imports = new LibraryImportCoordinator(context, db, new LibraryImportCoordinator.Listener() {
            @Override public void onLibraryChanged() { }
            @Override public void onImportFinished(int count) {
                imported.set(count);
                finished.countDown();
            }
        });
        try {
            test.runOnMainSync(() -> imports.importComics(List.of(comic)));
            if (!finished.await(45, TimeUnit.SECONDS)) {
                throw new AssertionError("Single-comic import did not finish in 45 seconds");
            }
            equal(1, imported.get());
            var fresh = db.get(comic.toString());
            equal(0L, fresh.lastOpened);
            check(fresh.pageCount > 1);
            String digest = ContentFingerprint.full(context, comic);
            var incoming = new ReadingStateBackup(List.of(new Title(digest,
                    new Position(1, .5f, 50), new ReadStatus(false, 0), false, List.of())));
            var store = new ReadingStateBackupStore(context, db);
            var preview = store.preview(incoming, new CancellationSignal());
            equal(1, preview.matched());
            equal(new ReadingStateBackupStore.Restore(1, 1, 1),
                    store.restore(preview, new CancellationSignal()));
            equal(1, db.get(comic.toString()).page);
        } finally {
            test.runOnMainSync(imports::close);
            imports.awaitStopped();
            resolver.call(provider, "fixture-reset", null, null);
        }
    }

    static void freshBytesFromGrantedDocument(Instrumentation test, LibraryDatabase db) {
        Uri comic = grantedComic(test);
        var context = test.getTargetContext();
        var resolver = context.getContentResolver();
        Uri provider = Uri.parse("content://" + comic.getAuthority());
        resolver.call(provider, "fixture-reset", null, null);
        Bundle options = new Bundle();
        options.putBoolean("prefixManual", true);
        resolver.call(provider, "fixture-options", null, options);
        try {
            var first = DocumentInfo.describe(resolver, comic);
            String full = ContentFingerprint.full(context, comic);
            String sample = ContentFingerprint.sample(context, comic, first.size);
            db.ensureImported(comic.toString(), "Fixture", first.size, first.modified, sample, full);
            db.updateArchiveState(comic.toString(), 3, 0, false, first.size, first.modified);
            db.toggleFavorite(comic.toString());
            var store = new ReadingStateBackupStore(context, db);
            var exported = store.snapshot(new CancellationSignal());
            equal(1, exported.backup().titles().size());
            equal(full, exported.backup().titles().get(0).sha256());
            var preview = store.preview(exported.backup(), new CancellationSignal());
            equal(1, preview.matched());

            options.putBoolean("changedManual", true);
            resolver.call(provider, "fixture-options", null, options);
            var replaced = DocumentInfo.describe(resolver, comic);
            equal(first.size, replaced.size); equal(first.modified, replaced.modified);
            equal(sample, ContentFingerprint.sample(context, comic, replaced.size));
            check(!full.equals(ContentFingerprint.full(context, comic)));
            equal(0, store.snapshot(new CancellationSignal()).backup().titles().size());
            equal(0, store.preview(exported.backup(), new CancellationSignal()).matched());
            try {
                store.restore(preview, new CancellationSignal());
                throw new AssertionError("Stale content was restored");
            } catch (ReadingStateBackupStore.LibraryChangedException expected) {
                equal(full, db.get(comic.toString()).contentFingerprint);
                check(db.get(comic.toString()).favorite);
            }
        } catch (IOException failure) {
            throw new AssertionError(failure);
        } finally {
            resolver.call(provider, "fixture-reset", null, null);
        }
    }

    private static Uri grantedComic(Instrumentation test) {
        var context = test.getTargetContext();
        String authority = FixtureDocumentsProvider.authority(context.getPackageName());
        Uri comic = DocumentsContract.buildDocumentUri(authority, "m-book");
        var grant = new Intent().setClassName(test.getContext().getPackageName(),
                FixtureGrantActivity.class.getName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("targetPackage", context.getPackageName());
        context.startActivity(grant);
        long deadline = android.os.SystemClock.elapsedRealtime() + 5000L;
        while (context.checkUriPermission(comic, android.os.Process.myPid(), android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (android.os.SystemClock.elapsedRealtime() >= deadline) {
                throw new AssertionError("Fixture document grant did not arrive");
            }
            android.os.SystemClock.sleep(30L);
        }
        return comic;
    }

    private static Title title(String digest, int page) {
        return new Title(digest, new Position(page, .5f, 50), new ReadStatus(true, 60), true,
                List.of(new Bookmark(2, 20)));
    }

    private static void seed(LibraryDatabase db, String key, String digest, long size) {
        db.ensureImported(key, "Local title", size, 1, SAMPLE, digest);
        var progress = db.get(key);
        progress.page = 1;
        progress.pageCount = 6;
        progress.lastOpened = 10;
        db.saveReadingProgress(progress);
        db.setReadingDirection(key, "rtl");
    }

    private static void equal(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static void check(boolean result) {
        if (!result) throw new AssertionError("Expected condition to hold");
    }
}
