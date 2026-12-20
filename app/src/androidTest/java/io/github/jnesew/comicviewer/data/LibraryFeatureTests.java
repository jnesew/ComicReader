package io.github.jnesew.comicviewer.data;

import android.app.Instrumentation;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.view.ContextThemeWrapper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;
import io.github.jnesew.comicviewer.R;
import io.github.jnesew.comicviewer.library.FolderScanCoordinator;
import io.github.jnesew.comicviewer.library.ImportRefresh;
import io.github.jnesew.comicviewer.library.LibraryImportCoordinator;
import io.github.jnesew.comicviewer.library.LibraryQueryController;
import io.github.jnesew.comicviewer.model.LibraryFolder;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.reader.ReaderController;
import io.github.jnesew.comicviewer.reader.ReaderSession;
import io.github.jnesew.comicviewer.render.BufferingPolicy;
import io.github.jnesew.comicviewer.ui.ReaderScreen;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Production SQLite, document-provider traversal and worker publication, without runtime libraries. */
final class LibraryFeatureTests {
    private static final String PREFS = "multiple-folder-instrumentation";
    private final Instrumentation instrumentation;
    private final Context context;
    private final LibraryDatabase db;
    private final String authority;

    LibraryFeatureTests(Instrumentation instrumentation, LibraryDatabase db) {
        this.instrumentation = instrumentation; this.context = instrumentation.getTargetContext(); this.db = db;
        this.authority = FixtureDocumentsProvider.authority(context.getPackageName());
    }
    private Uri tree(String id) {
        return DocumentsContract.buildTreeDocumentUri(authority, id);
    }
    private Uri manual() {
        return DocumentsContract.buildDocumentUri(authority, "m-book");
    }
    private ReaderPreferences preferences() { return new ReaderPreferences(context, PREFS, BufferingPolicy.STANDARD); }
    private void main(Runnable action) { instrumentation.runOnMainSync(action); }
    private Bundle fixture(String method, Bundle options) {
        return context.getContentResolver().call(Uri.parse("content://" + authority),
                "fixture-" + method, null, options);
    }
    private void options(String... enabled) {
        Bundle options = new Bundle(); for (String key : enabled) options.putBoolean(key, true);
        fixture("options", options);
    }

    static void importRefreshWindows(Instrumentation instrumentation) {
        var main = new android.os.Handler(android.os.Looper.getMainLooper());
        var displayed = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        AtomicInteger imported = new AtomicInteger();
        ImportRefresh updates = new ImportRefresh(main, () -> displayed.add(imported.get()));
        Runnable add = () -> {
            imported.incrementAndGet();
            updates.itemImported();
        };
        AtomicBoolean settled = new AtomicBoolean();
        try {
            instrumentation.runOnMainSync(() -> {
                for (int i = 0; i < 10; i++) add.run();
            });
            await(() -> displayed.size() >= 2, "Sustained import never refreshed");
            equal(List.of(1, 10), displayed);
            instrumentation.runOnMainSync(() -> {
                add.run();
                add.run();
                updates.refreshNow();
                add.run();
                add.run();
                updates.close();
                main.postDelayed(() -> settled.set(true), 300);
            });
            await(settled::get, "Import refresh window did not finish");
            equal(List.of(1, 10, 12, 13), displayed);
        } finally {
            instrumentation.runOnMainSync(updates::close);
        }
    }

    void imageFolderAvailability(Uri imageTree) {
        try (Scanning flow = new Scanning()) {
            main(() -> flow.scans.selectFolder(imageTree)); flow.waitIdle();
            check(db.get(imageTree.toString()).available);
            main(() -> flow.scans.removeFolder(imageTree.toString())); flow.waitIdle();
            check(db.get(imageTree.toString()).available);
            check(context.getContentResolver().getPersistedUriPermissions().stream().anyMatch(
                    grant -> grant.isReadPermission() && grant.getUri().equals(imageTree)));
            equal("My title", db.get(imageTree.toString()).title);
        }
    }

    void preferencesMigration() {
        context.deleteSharedPreferences(PREFS);
        try {
            var old = context.getSharedPreferences(PREFS, 0);
            old.edit().putString("library_folder_uri", tree("a").toString())
                    .putString("library_folder_label", "Existing library").commit();
            ReaderPreferences prefs = preferences();
            equal(1, prefs.libraryFolders().size());
            equal("Existing library", prefs.libraryFolders().get(0).label);
            check(!old.contains("library_folder_uri"));
            prefs.addLibraryFolder(new LibraryFolder(tree("a").buildUpon().appendQueryParameter("alias", "1")
                    .build().toString(), "Renamed", "Provider"));
            equal(1, prefs.libraryFolders().size()); equal(tree("a").toString(), prefs.libraryFolders().get(0).uri);
            prefs.addLibraryFolder(new LibraryFolder(tree("b").toString(), "Other", "Provider"));
            equal(2, preferences().libraryFolders().size());
            prefs.removeLibraryFolder(tree("a").toString());
            equal(List.of(tree("b").toString()), preferences().libraryFolderUris());
            check(preferences().pendingFolderReleases().contains(tree("a").toString()));
            prefs.removeLibraryFolder(tree("b").toString());
            equal(0, preferences().libraryFolders().size());
            // An explicitly empty collection must never resurrect stale legacy preferences.
            old.edit().putString("library_folder_uri", tree("a").toString()).commit();
            equal(0, preferences().libraryFolders().size());
            context.deleteSharedPreferences(PREFS);
            equal(0, preferences().libraryFolders().size());
        } finally { context.deleteSharedPreferences(PREFS); }
    }

    void seriesFavorites() {
        db.ensureImported("one", "Issue One", 1, 1); db.ensureImported("two", "Issue Two", 1, 1);
        db.ensureImported("standalone", "Standalone", 1, 1);
        db.applyDetectedSeries("one", "", "", "folder-key", "Original");
        db.applyDetectedSeries("two", "", "", "folder-key", "Original");
        long series = db.get("one").seriesId;
        db.toggleFavorite("two"); db.toggleFavorite("standalone");
        LibraryQueryController queries = new LibraryQueryController(db);
        equal(1, queries.query("", LibraryDatabase.SORT_TITLE_ASC, LibraryDatabase.FILTER_FAVORITES, 0, true)
                .seriesRows().size()); // A favorite issue never implicitly stars its series.
        check(db.toggleSeriesFavorite(series));
        equal(2, queries.query("", LibraryDatabase.SORT_TITLE_ASC, LibraryDatabase.FILTER_FAVORITES, 0, true)
                .seriesRows().size());
        equal(2, queries.query("", LibraryDatabase.SORT_TITLE_ASC, LibraryDatabase.FILTER_ALL, series, true)
                .rows().size());
        equal(1, queries.query("", LibraryDatabase.SORT_TITLE_ASC, LibraryDatabase.FILTER_FAVORITES, series, true)
                .rows().size()); // An explicitly chosen issue filter is still honored inside the series.
        equal(2, queries.query("", LibraryDatabase.SORT_TITLE_ASC, LibraryDatabase.FILTER_FAVORITES, 0, false)
                .rows().size());
        db.applyDetectedSeries("one", "", "", "folder-key", "Renamed");
        db.ensureImported("three", "New issue", 1, 1);
        db.applyDetectedSeries("three", "", "", "folder-key", "Renamed");
        equal(series, db.get("three").seriesId); check(db.get("three").seriesFavorite);
        equal(3, queries.query("", LibraryDatabase.SORT_TITLE_ASC, LibraryDatabase.FILTER_ALL, series, true)
                .rows().size());
        check(!db.get("one").favorite && db.get("two").favorite && !db.get("three").favorite);
        check(!db.toggleSeriesFavorite(series)); check(db.get("two").favorite);
    }

    // Older Android SQLite versions cannot DROP COLUMN.
    static void restoreLegacySeries(SQLiteDatabase sql, boolean hasFavorite) {
        sql.execSQL("ALTER TABLE series RENAME TO series_current");
        sql.execSQL("CREATE TABLE series (id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "stable_key TEXT NOT NULL UNIQUE,name TEXT NOT NULL,origin TEXT NOT NULL," +
                (hasFavorite ? "favorite INTEGER NOT NULL DEFAULT 0," : "") +
                "updated_at INTEGER NOT NULL DEFAULT 0)");
        sql.execSQL("INSERT INTO series SELECT id,stable_key,name,origin," +
                (hasFavorite ? "favorite," : "") + "updated_at FROM series_current");
        sql.execSQL("DROP TABLE series_current");
    }

    void seriesLayout() {
        String name = "series-layout-instrumentation.sqlite3";
        context.deleteDatabase(name);
        try {
            long series;
            try (LibraryDatabase seed = new LibraryDatabase(context, name)) {
                for (String key : List.of("one", "two", "three")) {
                    seed.ensureImported(key, key, 100, 200);
                    seed.applyDetectedSeries(key, "Atlas", key, "", "");
                }
                series = seed.get("one").seriesId;
                seed.toggleSeriesFavorite(series);
                seed.setReadingMode("one", "single", true);
                seed.setReadingMode("two", "spread", true);
                seed.toggleBookmark("two", 3);
                restoreLegacySeries(seed.getWritableDatabase(), true);
                seed.getWritableDatabase().setVersion(13);
            }
            try (LibraryDatabase upgraded = new LibraryDatabase(context, name)) {
                ReadingProgress stale = upgraded.get("one");
                equal(15, upgraded.getReadableDatabase().getVersion());
                check(stale.seriesFavorite && stale.readingModeOverride && stale.seriesLayout.isEmpty());
                equal("", stale.seriesZoom);
                check(upgraded.setSeriesLayout("one", series, "continuous"));
                check(upgraded.setSeriesZoom("one", series, "fit_page"));
                check(!upgraded.setSeriesZoom("one", series, "manual"));
                upgraded.saveReadingProgress(stale);
                check(!upgraded.get("one").readingModeOverride);
                check(upgraded.isBookmarked("two", 3));
                check(upgraded.get("two").readingModeOverride);
                equal("spread", upgraded.get("two").readingMode);
                equal("continuous", upgraded.get("three").seriesLayout);
                equal(0L, upgraded.get("three").lastOpened);
            }
            try (LibraryDatabase reopened = new LibraryDatabase(context, name)) {
                reopened.ensureImported("four", "New", 100, 200);
                reopened.applyDetectedSeries("four", "Atlas", "4", "", "");
                equal("continuous", reopened.get("four").seriesLayout);
                equal("fit_page", reopened.get("four").seriesZoom);
                reopened.setComicMetadata("four", "Moved", LibraryDatabase.SERIES_MANUAL, "Other", "1");
                check(!reopened.setSeriesLayout("four", series, "single"));
                check(!reopened.setSeriesZoom("four", series, "fit_width"));
                equal("", reopened.get("four").seriesZoom);
                equal("fit_page", reopened.get("one").seriesZoom);
                check(reopened.setSeriesZoom("one", series, ""));
                equal("", reopened.get("three").seriesZoom);
                equal("", reopened.get("four").seriesLayout);
                equal("continuous", reopened.get("one").seriesLayout);
                check(reopened.setSeriesLayout("one", series, ""));
                equal("", reopened.get("three").seriesLayout);
                check(reopened.get("two").readingModeOverride);
            }
        } finally { context.deleteDatabase(name); }
    }

    void seriesZoomUpgrade() {
        String name = "series-zoom-instrumentation.sqlite3";
        context.deleteDatabase(name);
        try {
            try (LibraryDatabase seed = new LibraryDatabase(context, name)) {
                seed.ensureImported("issue", "Issue", 100, 200);
                seed.applyDetectedSeries("issue", "Atlas", "1", "", "");
                SQLiteDatabase sql = seed.getWritableDatabase();
                restoreLegacySeries(sql, true);
                sql.execSQL("ALTER TABLE series ADD COLUMN default_layout TEXT NOT NULL DEFAULT ''");
                sql.execSQL("UPDATE series SET default_layout='spread'");
                sql.setVersion(14);
            }
            try (LibraryDatabase upgraded = new LibraryDatabase(context, name)) {
                ReadingProgress issue = upgraded.get("issue");
                equal("spread", issue.seriesLayout);
                equal("", issue.seriesZoom);
                check(upgraded.setSeriesZoom("issue", issue.seriesId, "fit_page"));
                equal("fit_page", upgraded.get("issue").seriesZoom);
                equal("spread", upgraded.get("issue").seriesLayout);
            }
        } finally { context.deleteDatabase(name); }
    }

    void upgradeTen() {
        String name = "version-ten-instrumentation.sqlite3";
        context.deleteDatabase(name);
        try {
            try (LibraryDatabase seed = new LibraryDatabase(context, name)) {
                seed.ensureImported("legacy", "Original", 50, 100); seed.markManualSource("legacy");
                seed.setComicMetadata("legacy", "Edited", LibraryDatabase.SERIES_MANUAL, "Series", "2");
                seed.toggleFavorite("legacy"); seed.toggleBookmark("legacy", 1); seed.setReadStatus("legacy", true);
                ReadingProgress progress = seed.get("legacy"); progress.page = 1; progress.pageCount = 3;
                progress.lastOpened = 123; seed.saveReadingProgress(progress);
                SQLiteDatabase sql = seed.getWritableDatabase();
                sql.execSQL("DROP TABLE manual_sources");
                restoreLegacySeries(sql, false);
                sql.setVersion(10);
            }
            try (LibraryDatabase upgraded = new LibraryDatabase(context, name)) {
                ReadingProgress progress = upgraded.get("legacy");
                equal(15, upgraded.getReadableDatabase().getVersion());
                equal("Edited", progress.title); equal("Series", progress.seriesTitle);
                equal(1, progress.page); equal(123L, progress.lastOpened);
                check(progress.favorite && progress.read && !progress.seriesFavorite);
                check(upgraded.isBookmarked("legacy", 1)); equal(List.of("legacy"), upgraded.manualSources("legacy"));
                check(upgraded.toggleSeriesFavorite(progress.seriesId));
            }
        } finally { context.deleteDatabase(name); }
    }

    void sourceAvailability() {
        db.ensureImported("canonical", "Comic", 1, 1);
        LibraryDatabase.ScannedFile a = source("a", "a-doc", "canonical", 100);
        LibraryDatabase.ScannedFile b = source("b", "b-doc", "canonical", 5);
        db.upsertScannedFile(a); db.upsertScannedFile(b);
        db.finishFolderScan("a", 100);
        check(db.get("canonical").available); equal("canonical", db.scannedFile(b.sourceIdentity).canonicalUri);
        db.markFolderUnavailable("a"); check(db.get("canonical").available);
        equal(0, db.confirmedMissingItems(List.of("a", "b")).size());
        db.finishFolderScan("b", 20); check(!db.get("canonical").available);
        // A lost grant is uncertainty even after the other root completes a negative scan.
        equal(0, db.confirmedMissingItems(List.of("a", "b")).size());
        db.finishFolderScan("a", 200);
        equal(1, db.confirmedMissingItems(List.of("a", "b")).size());
        db.markManualSource("canonical"); equal(0, db.confirmedMissingItems(List.of("a", "b")).size());
    }
    private static LibraryDatabase.ScannedFile source(String tree, String uri, String canonical, long seen) {
        LibraryDatabase.ScannedFile source = new LibraryDatabase.ScannedFile();
        source.treeUri = tree; source.documentId = uri; source.documentUri = uri;
        source.sourceIdentity = tree + "\n" + uri; source.canonicalUri = canonical; source.lastSeen = seen;
        return source;
    }

    private final class Scanning implements AutoCloseable {
        final ReaderPreferences prefs;
        final AtomicBoolean busy = new AtomicBoolean();
        final AtomicInteger imported = new AtomicInteger(-1);
        LibraryImportCoordinator imports;
        FolderScanCoordinator scans;
        final java.util.ArrayList<ScanNotice> notices = new java.util.ArrayList<>();
        Scanning() {
            context.deleteSharedPreferences(PREFS); prefs = preferences();
            android.content.Intent grant = new android.content.Intent();
            grant.setClassName(instrumentation.getContext().getPackageName(), FixtureGrantActivity.class.getName());
            grant.putExtra("targetPackage", context.getPackageName());
            grant.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(grant);
            long end = System.currentTimeMillis() + 5_000;
            while (true) {
                try {
                    for (String id : new String[]{"a", "b", "a-series"}) {
                        context.getContentResolver().takePersistableUriPermission(tree(id),
                                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    }
                    context.getContentResolver().takePersistableUriPermission(manual(),
                            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    break;
                } catch (SecurityException pendingGrant) {
                    if (System.currentTimeMillis() >= end) throw pendingGrant;
                    try { Thread.sleep(30); } catch (InterruptedException error) { throw new AssertionError(error); }
                }
            }
            fixture("reset", null);
            main(() -> {
                imports = new LibraryImportCoordinator(context, db, new LibraryImportCoordinator.Listener() {
                    @Override public void onLibraryChanged() { }
                    @Override public void onImportFinished(int count) { imported.set(count); }
                });
                scans = new FolderScanCoordinator(context, db, prefs, imports, busy::get,
                        new FolderScanCoordinator.Listener() {
                            @Override public void onLibraryChanged() { }
                            @Override public void onScanStatus(String detail, boolean scanning, boolean incomplete) {
                                notices.add(new ScanNotice(detail, incomplete));
                            }
                        });
            });
        }
        void add(String id) { main(() -> scans.selectFolder(tree(id))); waitIdle(); }
        void remove(String id) { main(() -> scans.removeFolder(tree(id).toString())); waitIdle(); }
        void rescan() { main(() -> scans.maybeScanLibraryFolder(true)); waitIdle(); }
        int importComics(Uri... uris) {
            imported.set(-1);
            main(() -> imports.importComics(List.of(uris)));
            await(() -> imported.get() >= 0, "Import did not finish");
            return imported.get();
        }
        void waitIdle() {
            long end = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < end) {
                AtomicBoolean running = new AtomicBoolean(); main(() -> running.set(scans.isRunning()));
                if (!running.get()) return;
                try { Thread.sleep(30); } catch (InterruptedException error) { throw new AssertionError(error); }
            }
            throw new AssertionError("Folder worker did not become idle");
        }
        @Override public void close() {
            main(() -> { scans.close(); imports.close(); });
            try { scans.awaitStopped(); imports.awaitStopped(); }
            catch (InterruptedException error) { throw new AssertionError(error); }
            for (String id : new String[]{"a", "b", "a-series"}) {
                try { context.getContentResolver().releasePersistableUriPermission(tree(id),
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (SecurityException alreadyReleased) { }
            }
            context.getContentResolver().releasePersistableUriPermission(manual(),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            context.deleteSharedPreferences(PREFS);
        }
    }
    private record ScanNotice(String detail, boolean incomplete) { }

    void incompleteScanNotices() {
        try (Scanning flow = new Scanning()) {
            flow.add("a"); flow.add("b");
            main(() -> check(flow.notices.stream().noneMatch(ScanNotice::incomplete)));

            options("partialA"); flow.rescan();
            main(() -> {
                ScanNotice notice = flow.notices.get(flow.notices.size() - 1);
                check(notice.incomplete());
                check(notice.detail().contains(context.getString(
                        io.github.jnesew.comicviewer.R.string.library_scan_incomplete_short)));
                check(flow.scans.folderState(tree("b").toString()).incompleteDetail().isEmpty());
                flow.notices.clear();
            });
            // Retrying and finishing a healthy sibling must preserve the failed tree's notice.
            flow.rescan();
            main(() -> check(flow.notices.stream().allMatch(ScanNotice::incomplete)));

            options(); flow.rescan();
            main(() -> check(!flow.notices.get(flow.notices.size() - 1).incomplete()));

            options("denyA"); flow.rescan();
            main(() -> {
                ScanNotice notice = flow.notices.get(flow.notices.size() - 1);
                check(notice.incomplete());
                equal(context.getString(io.github.jnesew.comicviewer.R.string.library_folder_access_unavailable),
                        notice.detail());
            });
            flow.remove("a");
            main(() -> check(!flow.notices.get(flow.notices.size() - 1).incomplete()));
        }
    }

    private List<ReadingProgress> all() { return db.library("", LibraryDatabase.SORT_TITLE_ASC, LibraryDatabase.FILTER_ALL); }

    void sharedCopies(boolean reverse) {
        try (Scanning flow = new Scanning()) {
            String first = reverse ? "b" : "a", second = reverse ? "a" : "b";
            flow.add(first); equal(1, all().size());
            String old = all().get(0).uri;
            db.setComicMetadata(old, "My title", LibraryDatabase.SERIES_MANUAL, "My series", "7");
            db.toggleFavorite(old); db.toggleBookmark(old, 1); db.setReadStatus(old, true);
            db.setReadingMode(old, "continuous", true); db.setReadingDirection(old, "rtl", true);
            db.replacePageIndex(old, List.of(
                    new io.github.jnesew.comicviewer.model.PageInfo("page0.png", 80, 120),
                    new io.github.jnesew.comicviewer.model.PageInfo("page1.png", 80, 120),
                    new io.github.jnesew.comicviewer.model.PageInfo("page2.png", 80, 120)));
            ReadingProgress progress = db.get(old); progress.page = 1; progress.lastOpened = 123;
            db.saveReadingProgress(progress); db.toggleSeriesFavorite(progress.seriesId);
            flow.prefs.setSplitWidePages(old, true);
            flow.add(second); flow.rescan(); equal(1, all().size());
            equal(2, db.sourceCopies(old).size()); equal(old, all().get(0).uri);
            check(flow.prefs.splitWidePages(old));
            flow.remove(first); equal(1, all().size());
            progress = all().get(0); check(progress.available && !progress.uri.equals(old));
            check(flow.prefs.splitWidePages(progress.uri));
            check(!flow.prefs.splitWidePages(old));
            equal("My title", progress.title); equal("My series", progress.seriesTitle);
            equal(1, progress.page); equal(123L, progress.lastOpened);
            check(progress.favorite && progress.read && progress.seriesFavorite);
            check(progress.readingModeOverride && progress.readingDirectionOverride);
            check(db.isBookmarked(progress.uri, 1)); check(!db.pageIndex(progress.uri).isEmpty());
            try (var stream = context.getContentResolver().openInputStream(Uri.parse(progress.uri))) {
                check(stream != null && stream.read() >= 0);
            } catch (java.io.IOException error) { throw new AssertionError("Retained copy did not open", error); }
            flow.remove(second); check(!all().get(0).available); check(all().get(0).favorite);
            equal(0, db.confirmedMissingItems(flow.prefs.libraryFolderUris()).size());
            check(flow.prefs.splitWidePages(progress.uri));
            flow.prefs.forgetSplitWidePages(List.of(progress.uri));
            check(!flow.prefs.splitWidePages(progress.uri));
        }
    }

    void failuresAndBusyRemoval() {
        try (Scanning flow = new Scanning()) {
            flow.add("a"); flow.add("b"); String first = all().get(0).uri;
            options("denyA"); flow.rescan();
            check(all().get(0).available && !all().get(0).uri.equals(first));
            equal(0, db.confirmedMissingItems(flow.prefs.libraryFolderUris()).size());
            options(); flow.rescan();
            flow.busy.set(true); String current = all().get(0).uri;
            flow.remove("b"); equal(current, all().get(0).uri);
            check(flow.prefs.pendingFolderReleases().contains(tree("b").toString()));
            flow.busy.set(false); flow.rescan();
            check(all().get(0).available); check(!all().get(0).uri.equals(current));
            check(flow.prefs.pendingFolderReleases().isEmpty());
        }
    }

    void conservativeAndPartial() {
        try (Scanning flow = new Scanning()) {
            options("distinct"); flow.add("a"); flow.add("b"); equal(2, all().size());
            check(all().get(0).seriesId != all().get(1).seriesId);
            options("distinct", "partialA"); flow.rescan();
            check(all().stream().allMatch(item -> item.available));
            equal(0, db.confirmedMissingItems(flow.prefs.libraryFolderUris()).size());
            options("distinct", "hideA"); flow.rescan();
            equal(1, db.confirmedMissingItems(flow.prefs.libraryFolderUris()).size());
            check(all().stream().anyMatch(item -> item.available));
        }
    }

    void incompleteCursorExtras() {
        try (Scanning flow = new Scanning()) {
            flow.add("a");
            String key = all().get(0).uri;
            for (String extra : List.of("loadingA", "listingErrorA")) {
                options(extra);
                flow.rescan();
                check(db.get(key).available);
                check(db.confirmedMissingItems(flow.prefs.libraryFolderUris()).isEmpty());
                LibraryFolderScanner.DirectoryCache cache = new LibraryFolderScanner.DirectoryCache();
                try {
                    var partial = LibraryFolderScanner.scan(context, tree("a"), () -> false, entry -> { }, cache);
                    check(!partial.complete());
                    options();
                    var overlap = LibraryFolderScanner.scan(
                            context, tree("a-series"), () -> false, entry -> { }, cache);
                    check(overlap.complete());
                    equal(0, overlap.cachedDirectories);
                    equal(1, overlap.supportedFiles);
                } catch (IOException error) { throw new AssertionError(error); }
            }
            options("hideA");
            flow.rescan();
            equal(key, db.confirmedMissingItems(flow.prefs.libraryFolderUris()).get(0).uri);
        }
    }

    void failedReplacementsPreserveSavedState() {
        try (Scanning flow = new Scanning()) {
            flow.add("a");
            String scanned = all().get(0).uri;
            ReadingProgress beforeScan = seedSavedState(scanned);
            options("changedA", "failOpenA");
            flow.rescan();
            assertSavedState(beforeScan);
            check(db.confirmedMissingItems(flow.prefs.libraryFolderUris()).isEmpty());
            options("changedA");
            flow.rescan();
            equal(2, db.get(scanned).pageCount);
            equal("Replacement", db.get(scanned).originalTitle);
            assertUserState(scanned);

            equal(1, flow.importComics(manual()));
            ReadingProgress beforeImport = seedSavedState(manual().toString());
            Uri missing = Uri.fromFile(new File(context.getCacheDir(), "missing-fixture-comic.cbz"));
            options("changedManual", "modifiedManual", "failManual");
            equal(0, flow.importComics(manual(), missing));
            assertSavedState(beforeImport);
            check(db.get(missing.toString()).uri.isEmpty());

            options("modifiedManual", "brokenManual");
            equal(0, flow.importComics(manual()));
            assertSavedState(beforeImport);

            options("changedManual");
            equal(1, flow.importComics(manual()));
            ReadingProgress replacement = db.get(manual().toString());
            equal(beforeImport.documentSize, replacement.documentSize);
            equal(beforeImport.documentModified, replacement.documentModified);
            equal(2, replacement.pageCount);
            equal(2, db.pageIndex(replacement.uri).size());
            check(!replacement.sampleSignature.equals(beforeImport.sampleSignature));
            check(!replacement.contentFingerprint.isEmpty() &&
                    !replacement.contentFingerprint.equals(beforeImport.contentFingerprint));
            assertUserState(replacement.uri);

            options("prefixManual");
            equal(1, flow.importComics(manual()));
            ReadingProgress samePrefix = db.get(replacement.uri);
            equal(3, samePrefix.pageCount);
            options("prefixManual", "changedManual");
            equal(1, flow.importComics(manual()));
            ReadingProgress changedTail = db.get(replacement.uri);
            equal(samePrefix.sampleSignature, changedTail.sampleSignature);
            equal(samePrefix.documentSize, changedTail.documentSize);
            equal(samePrefix.documentModified, changedTail.documentModified);
            equal(2, changedTail.pageCount);
            check(!changedTail.contentFingerprint.isEmpty() &&
                    !changedTail.contentFingerprint.equals(samePrefix.contentFingerprint));
        }
    }

    void coverRollbackPreservesBytes() {
        try (Scanning flow = new Scanning()) {
            equal(1, flow.importComics(manual()));
            ReadingProgress original = db.get(manual().toString());
            byte[] originalBytes = coverBytes(original.coverPath);
            String[] originalFiles = testCoverFiles(original.uri);
            options("changedManual");
            // Fail on publication, after the new image was actually generated.
            db.getWritableDatabase().execSQL("CREATE TRIGGER reject_test_thumbnail BEFORE UPDATE OF cover_path " +
                    "ON progress WHEN NEW.cover_path != '' BEGIN SELECT RAISE(ABORT, 'fixture'); END");
            try {
                equal(0, flow.importComics(manual()));
                equal(original.coverPath, db.get(original.uri).coverPath);
                check(java.util.Arrays.equals(originalBytes, coverBytes(original.coverPath)));
                check(java.util.Arrays.equals(originalFiles, testCoverFiles(original.uri)));
            } finally { db.getWritableDatabase().execSQL("DROP TRIGGER reject_test_thumbnail"); }
            equal(1, flow.importComics(manual()));
            String replacement = db.get(original.uri).coverPath;
            check(!java.util.Arrays.equals(originalBytes, coverBytes(replacement)));
            check(!CoverStore.exists(original.coverPath));
            CoverStore.delete(context, db.forget(original.uri));
        }
    }

    void coverBackfillDoesNotUndoForget() {
        try (Scanning flow = new Scanning()) {
            equal(1, flow.importComics(manual()));
            String key = manual().toString();
            String old = db.get(key).coverPath;
            db.setCover(key, "", LibraryDatabase.COVER_PENDING);
            CoverStore.delete(context, old);
            String[] originalFiles = testCoverFiles(key);
            int nextOpen = fixture("stats", null).getInt("manualOpens") + 1;
            Bundle block = new Bundle();
            block.putInt("blockManualOpen", nextOpen);
            fixture("options", block);
            flow.imports.startCoverBackfill();
            try {
                await(() -> fixture("stats", null).getInt("manualOpens") == nextOpen,
                        "Cover backfill did not reach provider");
                CoverStore.delete(context, db.forget(key));
            } finally { fixture("release-open", null); }
            await(() -> !flow.imports.isProcessing(key), "Backfill did not finish");
            check(db.get(key).uri.isEmpty());
            check(db.pageIndex(key).isEmpty());
            check(java.util.Arrays.equals(originalFiles, testCoverFiles(key)));
        }
    }

    private static byte[] coverBytes(String path) {
        try { return java.nio.file.Files.readAllBytes(new File(path).toPath()); }
        catch (java.io.IOException error) { throw new AssertionError(error); }
    }

    private String[] testCoverFiles(String key) {
        String prefix = io.github.jnesew.comicviewer.util.CacheKey.digest(key);
        String[] result = new File(context.getFilesDir(), "covers").list((dir, name) -> name.startsWith(prefix));
        check(result != null);
        java.util.Arrays.sort(result);
        return result;
    }

    private ReadingProgress seedSavedState(String key) {
        db.setComicMetadata(key, "My title", LibraryDatabase.SERIES_AUTOMATIC, "", "");
        db.applyDetectedSeries(key, "Old grouping", "7", "", "");
        db.replacePageIndex(key, List.of(new PageInfo("page0.png", 80, 120),
                new PageInfo("page1.png", 80, 120), new PageInfo("page2.png", 80, 120)));
        ReadingProgress progress = db.get(key);
        progress.page = 1;
        progress.lastOpened = 123;
        db.saveReadingProgress(progress);
        db.toggleBookmark(key, 1);
        db.setReadStatus(key, true);
        return db.get(key);
    }

    private void assertSavedState(ReadingProgress before) {
        ReadingProgress after = db.get(before.uri);
        assertUserState(after.uri);
        equal(before.originalTitle, after.originalTitle);
        equal(before.documentSize, after.documentSize);
        equal(before.documentModified, after.documentModified);
        equal(before.sampleSignature, after.sampleSignature);
        equal(before.contentFingerprint, after.contentFingerprint);
        equal(3, after.pageCount);
        check(after.indexComplete);
        equal(List.of("page0.png", "page1.png", "page2.png"),
                db.pageIndex(after.uri).stream().map(page -> page.name).toList());
        equal("Old grouping", after.seriesTitle);
        equal("7", after.seriesNumber);
        equal(before.coverPath, after.coverPath);
        equal(LibraryDatabase.COVER_READY, after.coverState);
        check(CoverStore.exists(after.coverPath));
    }

    private void assertUserState(String key) {
        ReadingProgress progress = db.get(key);
        equal("My title", progress.title);
        equal(1, progress.page);
        equal(123L, progress.lastOpened);
        check(progress.read && db.isBookmarked(key, 1));
    }

    void duplicateSeriesChoice(boolean standalone) {
        try (Scanning flow = new Scanning()) {
            flow.add("a");
            String scanned = all().get(0).uri;
            db.setManualSeries(scanned, standalone ? "" : "Selected series", standalone ? "" : "7B");
            ReadingProgress edited = db.get(scanned);
            equal(1, flow.importComics(manual()));
            flow.rescan();
            equal(1, all().size());
            db.close();
            flow.rescan();
            ReadingProgress remaining = db.get(manual().toString());
            equal(edited.seriesOverride, remaining.seriesOverride);
            equal(edited.seriesId, remaining.seriesId);
            equal(edited.seriesNumber, remaining.seriesNumber);
            equal(edited.seriesTitle, remaining.seriesTitle);
        }
    }

    void singleImportReplacesFingerprint() {
        try (Scanning flow = new Scanning()) {
            equal(1, flow.importComics(manual()));
            ReadingProgress original = db.get(manual().toString());
            check(!original.contentFingerprint.isEmpty() && CoverStore.exists(original.coverPath));
            try (OpeningReader reader = new OpeningReader(flow)) {
                main(() -> reader.session.openComic(manual(), true));
                reader.awaitOpen(1);
                equal(original.contentFingerprint, db.get(original.uri).contentFingerprint);
                options("changedManual");
                main(() -> reader.session.openComic(manual(), true));
                reader.awaitOpen(2);
                ReadingProgress latest = db.get(original.uri);
                equal(original.documentSize, latest.documentSize);
                equal(original.documentModified, latest.documentModified);
                check(!original.sampleSignature.equals(latest.sampleSignature));
                check(!latest.contentFingerprint.isEmpty() &&
                        !original.contentFingerprint.equals(latest.contentFingerprint));
                equal(2, latest.pageCount);
                check(!CoverStore.exists(original.coverPath));
            }
            options("failManual");
            flow.add("a");
            equal(2, all().size());
            check(db.get(original.uri).manualSource);
        }
    }

    void singleImportDetectsChangedTail() {
        try (Scanning flow = new Scanning(); OpeningReader reader = new OpeningReader(flow)) {
            options("prefixManual");
            main(() -> reader.session.openComic(manual(), true));
            reader.awaitOpen(1);
            ReadingProgress original = db.get(manual().toString());
            check(!original.sampleSignature.isEmpty() && !original.contentFingerprint.isEmpty());
            equal(3, original.pageCount);
            db.toggleFavorite(original.uri);
            db.toggleBookmark(original.uri, 1);

            options("prefixManual", "changedManual");
            main(() -> reader.session.openComic(manual(), true));
            reader.awaitOpen(2);
            ReadingProgress replacement = db.get(original.uri);
            equal(original.documentSize, replacement.documentSize);
            equal(original.documentModified, replacement.documentModified);
            equal(original.sampleSignature, replacement.sampleSignature);
            check(!replacement.contentFingerprint.isEmpty() &&
                    !original.contentFingerprint.equals(replacement.contentFingerprint));
            equal(2, replacement.pageCount);
            check(replacement.favorite && db.isBookmarked(original.uri, 1));
        }
    }

    void unverifiedManualReimportReindexes(boolean overBudget) {
        try (Scanning flow = new Scanning()) {
            if (overBudget) options("prefixManual", "largeManual");
            else options("prefixManual");
            equal(1, flow.importComics(manual()));
            ReadingProgress original = db.get(manual().toString());
            if (overBudget) {
                // A scan with a different budget may already have verified this source.
                check(original.contentFingerprint.isEmpty());
                try {
                    db.setLibraryFingerprint(original.uri, original.documentSize,
                            original.sampleSignature, ContentFingerprint.full(context, manual()));
                } catch (IOException error) { throw new AssertionError(error); }
                original = db.get(original.uri);
            }
            check(!original.sampleSignature.isEmpty() && !original.contentFingerprint.isEmpty());
            check(db.pageIndex(original.uri).stream().allMatch(page -> page.width == 80 && page.height == 120));
            equal(3, db.pageIndex(original.uri).size());
            db.toggleFavorite(original.uri);
            db.toggleBookmark(original.uri, 1);

            LibraryDatabase.ScannedFile proof = source("fixture-scan", original.uri, original.uri, 10);
            proof.documentSize = original.documentSize;
            proof.documentModified = original.documentModified;
            proof.sampleSignature = original.sampleSignature;
            proof.contentFingerprint = original.contentFingerprint;
            db.upsertScannedFile(proof);

            Bundle replacementOptions = new Bundle();
            replacementOptions.putBoolean("prefixManual", true);
            replacementOptions.putBoolean("resizedManual", true);
            replacementOptions.putBoolean("largeManual", overBudget);
            if (!overBudget) {
                // The prefix read succeeds; just the following full stream open fails.
                replacementOptions.putInt("failManualOpen", fixture("stats", null).getInt("manualOpens") + 2);
            }
            fixture("options", replacementOptions);
            if (overBudget) {
                equal(1, flow.importComics(manual()));
            } else {
                try (OpeningReader reader = new OpeningReader(flow)) {
                    main(() -> reader.session.openComic(manual(), true));
                    reader.awaitOpen(1);
                    await(() -> hasReplacementPageGeometry(manual().toString()), "Reader reused old page geometry");
                }
            }

            ReadingProgress after = db.get(original.uri);
            equal(original.documentSize, after.documentSize);
            equal(original.documentModified, after.documentModified);
            equal(original.sampleSignature, after.sampleSignature);
            check(after.contentFingerprint.isEmpty());
            check(db.scannedFile(proof.sourceIdentity).contentFingerprint.isEmpty());
            check(after.favorite && db.isBookmarked(original.uri, 1));
            check(hasReplacementPageGeometry(original.uri));
        }
    }

    private boolean hasReplacementPageGeometry(String uri) {
        List<PageInfo> pages = db.pageIndex(uri);
        return pages.size() == 3 && pages.stream().allMatch(page -> page.width == 128 && page.height == 80);
    }

    void replacementDetachesOldCopies() {
        try (Scanning flow = new Scanning()) {
            String canonical = manual().toString();
            equal(1, flow.importComics(manual()));
            ReadingProgress original = db.get(canonical);
            check(!original.contentFingerprint.isEmpty());
            db.toggleFavorite(canonical);
            db.toggleBookmark(canonical, 1);
            flow.add("a");
            equal(1, all().size());
            equal(1, db.sourceCopies(canonical).size());
            LibraryDatabase.ScannedFile oldCopy = db.sourceCopies(canonical).get(0);
            equal(original.contentFingerprint, oldCopy.contentFingerprint);

            // Reimporting the very same bytes keeps the existing association.
            equal(1, flow.importComics(manual()));
            equal(canonical, db.scannedFile(oldCopy.sourceIdentity).canonicalUri);

            long oldGeneration = db.captureVerificationGeneration();
            options("changedManual");
            equal(1, flow.importComics(manual()));
            ReadingProgress replacement = db.get(canonical);
            check(!replacement.contentFingerprint.isEmpty() &&
                    !original.contentFingerprint.equals(replacement.contentFingerprint));
            check(replacement.favorite && db.isBookmarked(canonical, 1));
            LibraryDatabase.ScannedFile detached = db.scannedFile(oldCopy.sourceIdentity);
            equal(detached.documentUri, detached.canonicalUri);
            check(detached.sampleSignature.isEmpty() && detached.contentFingerprint.isEmpty());
            // A scan that hashed the old canonical before the import cannot relink it.
            check(!db.linkScannedDuplicate(oldCopy, original, oldGeneration, true));

            flow.add("b");
            flow.rescan();
            equal(2, all().size());
            ReadingProgress oldTitle = all().stream().filter(item -> !item.uri.equals(canonical))
                    .findFirst().orElseThrow();
            equal(original.contentFingerprint, oldTitle.contentFingerprint);
            equal(2, db.sourceCopies(oldTitle.uri).size());
            check(db.sourceCopies(canonical).isEmpty());
            equal(replacement.contentFingerprint, db.get(canonical).contentFingerprint);

            // Once the bytes match again, the ordinary scan can merge verified copies.
            options();
            equal(1, flow.importComics(manual()));
            flow.rescan();
            equal(1, all().size());
            equal(2, db.sourceCopies(canonical).size());
        }
    }

    void replacedScannedComicDoesNotMerge() {
        try (Scanning flow = new Scanning()) {
            flow.add("a");
            String scanned = all().get(0).uri;
            flow.add("b");
            equal(2, db.sourceCopies(scanned).size());
            ReadingProgress original = db.get(scanned);
            check(!original.contentFingerprint.isEmpty());
            original.page = 1;
            original.lastOpened = 123;
            db.saveReadingProgress(original);
            db.toggleFavorite(scanned);
            db.toggleBookmark(scanned, 1);

            options("changedA", "changedManual", "modifiedManual");
            equal(1, flow.importComics(manual()));
            ReadingProgress manualTitle = db.get(manual().toString());
            check(!manualTitle.contentFingerprint.isEmpty() &&
                    !original.contentFingerprint.equals(manualTitle.contentFingerprint));

            // Check the production DB merge guard as well as repeated real folder scans.
            check(!db.mergeExactDuplicate(manualTitle, db.get(scanned),
                    db.captureVerificationGeneration(), manualTitle.sampleSignature,
                    manualTitle.contentFingerprint, null).merged);
            flow.rescan();
            flow.rescan();
            equal(2, all().size());
            ReadingProgress kept = db.get(scanned);
            check(kept.available && kept.favorite && db.isBookmarked(scanned, 1));
            equal(123L, kept.lastOpened);
            equal(original.contentFingerprint, kept.contentFingerprint);
            equal(2, db.sourceCopies(scanned).size());
            ReadingProgress unchanged = db.get(manualTitle.uri);
            check(!unchanged.favorite && db.bookmarks(manualTitle.uri).isEmpty());
            equal(0L, unchanged.lastOpened);
            check(db.sourceCopies(manualTitle.uri).isEmpty());
        }
    }

    void unverifiedReimportInvalidatesProof() {
        String canonical = "manual";
        db.ensureImported(canonical, "Manual", 100, 200, "same-prefix", "", true);
        db.markManualSource(canonical);
        ReadingProgress old = db.get(canonical);
        LibraryDatabase.ScannedFile verified = source("tree", "copy", canonical, 10);
        verified.documentSize = 100;
        verified.documentModified = 200;
        verified.sampleSignature = "same-prefix";
        verified.contentFingerprint = "old-full";

        long generation = db.captureVerificationGeneration();
        // An accepting picker read could not hash the new bytes. Even the saved prefix is identical.
        db.ensureImported(canonical, "Manual", 100, 200, "same-prefix", "", true);
        ReadingProgress latest = db.get(canonical);
        equal(old.addedAt, latest.addedAt);
        equal(old.sampleSignature, latest.sampleSignature);
        equal(old.contentFingerprint, latest.contentFingerprint);
        check(!db.linkScannedDuplicate(verified, old, generation, true));
        check(!db.retainManualFingerprint(old, generation, "same-prefix", "old-full"));
        check(db.sourceCopies(canonical).isEmpty());
        check(db.get(canonical).contentFingerprint.isEmpty());

        long nextGeneration = db.captureVerificationGeneration();
        db.setLibraryFingerprint(canonical, 100, "new-prefix", "");
        check(!db.linkScannedDuplicate(verified, latest, nextGeneration, true));
        check(!db.linkScannedDuplicate(verified, db.get(canonical), nextGeneration, true));
        check(db.sourceCopies(canonical).isEmpty());
        verified.sampleSignature = "new-prefix";
        verified.contentFingerprint = "new-full";
        check(db.linkScannedDuplicate(verified, db.get(canonical), nextGeneration, true));
        equal("new-full", db.get(canonical).contentFingerprint);
        equal(1, db.sourceCopies(canonical).size());
    }

    void unrelatedScanPreservesManualFingerprint() {
        try (Scanning flow = new Scanning()) {
            // The provider reports the original size for both sources despite different bytes.
            options("changedManual");
            equal(1, flow.importComics(manual()));
            ReadingProgress original = db.get(manual().toString());
            check(!original.sampleSignature.isEmpty() && !original.contentFingerprint.isEmpty());

            flow.add("a");
            equal(2, all().size());
            ReadingProgress independent = all().stream().filter(item -> !item.uri.equals(original.uri))
                    .findFirst().orElseThrow();
            equal(original.documentSize, independent.documentSize);
            ReadingProgress retained = db.get(original.uri);
            equal(original.sampleSignature, retained.sampleSignature);
            equal(original.contentFingerprint, retained.contentFingerprint);
        }
    }

    void cancelledOpenCanRetrySameUri() {
        try (Scanning flow = new Scanning(); OpeningReader reader = new OpeningReader(flow)) {
            Bundle block = new Bundle();
            // Sample, full hash, repeat sample and header reads precede the archive descriptor.
            block.putInt("blockManualOpen", 5);
            fixture("options", block);
            main(() -> reader.session.openComic(manual(), true));
            try {
                await(() -> fixture("stats", null).getInt("manualOpens") == 5,
                        "First reader open did not reach the provider");
                Bundle retry = new Bundle();
                retry.putBoolean("changedManual", true);
                retry.putBoolean("modifiedManual", true);
                retry.putInt("blockManualRetry", 6);
                fixture("options", retry);
                main(() -> {
                    reader.session.cancelOpening();
                    reader.session.openComic(manual(), true);
                    check(reader.session.isOpening());
                });
                fixture("release-open", null);
                await(() -> fixture("stats", null).getInt("manualOpens") >= 6,
                        "Cancelled reader open did not release the worker for the retry");
                check(db.get(manual().toString()).uri.isEmpty());
                main(() -> {
                    check(reader.session.isOpening());
                    equal(1, reader.loadingFinished.get());
                });
            } finally {
                fixture("release-open", null);
                fixture("release-retry", null);
            }
            reader.awaitOpen(1);
            main(() -> {
                check(!reader.session.isOpening() && reader.session.isActive());
                equal(2, reader.loadingFinished.get());
            });
            ReadingProgress reopened = db.get(manual().toString());
            equal("Replacement", reopened.title);
            equal(2, reopened.pageCount);
            check(reopened.manualSource);
        }
    }

    void pagePickerGestures() {
        try (Scanning flow = new Scanning(); OpeningReader reader = new OpeningReader(flow)) {
            flow.prefs.setDefaultReadingLayout("single");
            main(() -> reader.session.openComic(manual(), true));
            reader.awaitOpen(1);
            main(() -> {
                ReaderScreen screen = reader.screen;
                int width = io.github.jnesew.comicviewer.util.Ui.dp(context, 320);
                screen.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(width * 2, View.MeasureSpec.EXACTLY));
                screen.layout(0, 0, width, width * 2);
                SeekBar slider = (SeekBar) described(screen, context.getString(R.string.reader_page_slider));
                check(slider != null && slider.getMax() > 0);
                int last = slider.getMax();
                gesture(slider, 1, 1, MotionEvent.ACTION_UP);
                check(screen.navigating());
                equal(last, slider.getProgress());
                equal(0, screen.canvas.page());
                equal(0, reader.session.progress().page);
                check(hasOpenHint(screen));
                gesture(slider, 1, 0, MotionEvent.ACTION_UP);
                check(hasOpenHint(screen));
                check(screen.navigating());
                equal(0, slider.getProgress());
                check(screen.dismissPageNavigation());
                gesture(slider, 0, 1, MotionEvent.ACTION_CANCEL);
                check(!screen.navigating());
                equal(0, slider.getProgress());
                equal(0, screen.canvas.page());
                gesture(slider, 0, 1, MotionEvent.ACTION_UP, () -> {
                    check(screen.navigating());
                    check(!hasOpenHint(screen));
                });
                check(!screen.navigating());
                equal(last, screen.canvas.page());
                gesture(slider, 0, 0, MotionEvent.ACTION_UP);
                check(screen.navigating());
                equal(last, reader.session.progress().page);
                reader.session.trimMemory();
                check(!screen.navigating());
                equal(last, slider.getProgress());
                gesture(slider, 0, 0, MotionEvent.ACTION_UP);
                View selected = described(screen, context.getString(R.string.reader_open_page, 1));
                check(selected != null && selected.performClick());
                check(!screen.navigating());
                equal(0, screen.canvas.page());
            });
        }
    }

    private static View described(View view, String description) {
        if (description.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = described(group.getChildAt(i), description);
                if (found != null) return found;
            }
        }
        return null;
    }

    private boolean hasOpenHint(ReaderScreen screen) {
        java.util.ArrayList<View> hints = new java.util.ArrayList<>();
        screen.findViewsWithText(hints, context.getString(R.string.reader_preview_open), View.FIND_VIEWS_WITH_TEXT);
        return !hints.isEmpty();
    }

    private static void gesture(SeekBar bar, int from, int to, int end) {
        gesture(bar, from, to, end, () -> {});
    }

    private static void gesture(SeekBar bar, int from, int to, int end, Runnable duringMove) {
        long time = android.os.SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, end}) {
            float x = (action == MotionEvent.ACTION_DOWN ? from : to) * (bar.getWidth() - 1);
            MotionEvent event = MotionEvent.obtain(time, android.os.SystemClock.uptimeMillis(),
                    action, x, bar.getHeight() / 2f, 0);
            try { bar.dispatchTouchEvent(event); }
            finally { event.recycle(); }
            if (action == MotionEvent.ACTION_MOVE) duringMove.run();
        }
    }

    void mixedSeriesNavigation() {
        try (Scanning flow = new Scanning(); OpeningReader reader = new OpeningReader(flow)) {
            Uri first = DocumentsContract.buildDocumentUriUsingTree(tree("a"), "a-book");
            Uri second = manual();
            Uri third = DocumentsContract.buildDocumentUriUsingTree(tree("b"), "b-book");
            int number = 0;
            for (Uri uri : List.of(first, second, third)) {
                db.ensureImported(uri.toString(), "Issue", 100, 200);
                db.setComicMetadata(uri.toString(), "Issue", LibraryDatabase.SERIES_MANUAL,
                        "Mixed series", Integer.toString(++number));
            }
            long series = db.get(second.toString()).seriesId;
            flow.prefs.setDefaultReadingLayout("spread");
            check(db.setSeriesLayout(second.toString(), series, "continuous"));
            check(db.setSeriesZoom(second.toString(), series, "fit_page"));
            flow.prefs.setRememberZoom(true);
            ReadingProgress remembered = db.get(third.toString());
            remembered.lastOpened = 1L;
            remembered.zoomMode = "manual";
            remembered.zoom = 1.75f;
            db.saveReadingProgress(remembered);
            db.setReadingMode(first.toString(), "single", true);
            db.setReadingMode(third.toString(), "spread", true);
            main(() -> {
                // A tall viewport shows several pages of the previous issue at once.
                reader.screen.canvas.layout(0, 0, 320, 1100);
                reader.session.openComic(second, false);
            });
            reader.awaitOpen(1);
            AtomicBoolean moved = new AtomicBoolean();
            await(() -> {
                main(() -> moved.set(reader.screen.canvas.moveContinuousPage(-1)));
                return moved.get();
            }, "Could not move back into the buffered issue");
            reader.checkPosition(first, "single", 2);
            main(() -> equal("fit_page", reader.screen.canvas.zoomMode()));
            main(() -> reader.controller.onNavigateRequested(1));
            reader.awaitOpen(2);
            reader.checkPosition(second, "continuous", 0);
            main(() -> reader.screen.canvas.showPage(2, 1f));
            moved.set(false);
            await(() -> {
                main(() -> moved.set(reader.screen.canvas.moveContinuousPage(1)));
                return moved.get();
            }, "Could not move forward into the buffered issue");
            reader.checkPosition(third, "spread", 0);
            main(() -> {
                equal("manual", reader.screen.canvas.zoomMode());
                check(Math.abs(reader.screen.canvas.zoom() - 1.75f) < 0.001f);
            });
            check(db.get(first.toString()).readingModeOverride);
            check(!db.get(second.toString()).readingModeOverride);
        }
    }

    private final class OpeningReader implements AutoCloseable, ReaderSession.Host {
        final AtomicInteger activations = new AtomicInteger();
        final AtomicInteger loadingFinished = new AtomicInteger();
        final AtomicReference<String> error = new AtomicReference<>();
        ReaderSession session;
        ReaderController controller;
        ReaderScreen screen;

        OpeningReader(Scanning flow) {
            main(() -> {
                Context themed = new ContextThemeWrapper(context, R.style.Theme_ComicViewer);
                session = new ReaderSession(themed, db, flow.prefs, flow.imports, this);
                controller = new ReaderController(session, new ReaderController.Host() {
                    public void onHome() { }
                    public void onComicEditRequested(ReadingProgress issue) { }
                    public void onChromeVisibilityChanged(boolean visible) { }
                    public void onKeepScreenOnChanged() { }
                });
                screen = new ReaderScreen(themed, flow.prefs, controller);
                session.attach(screen);
                screen.canvas.setListener(controller);
            });
        }
        void checkPosition(Uri issue, String layout, int page) {
            instrumentation.waitForIdleSync();
            main(() -> {
                equal(issue.toString(), session.progress().uri);
                equal(layout, screen.canvas.readingMode());
                equal(page, screen.canvas.page());
            });
        }
        void awaitOpen(int count) {
            await(() -> activations.get() >= count || error.get() != null, "Reader did not open");
            main(() -> {
                equal(null, error.get());
                equal(count, activations.get());
            });
        }
        public boolean isFinishing() { return false; }
        public void onReaderActivated() { activations.incrementAndGet(); }
        public void onLibraryChanged() { }
        public void onKeepScreenOnChanged() { }
        public void onOpening(String message) { }
        public void onOpeningMessage(String message) { }
        public void onLoadingFinished() { loadingFinished.incrementAndGet(); }
        public void onError(String title, String message) { error.set(message); }
        public void close() {
            main(session::close);
            try { session.awaitStopped(); }
            catch (InterruptedException error) { throw new AssertionError(error); }
        }
    }

    private static void await(BooleanSupplier condition, String failure) {
        long end = android.os.SystemClock.elapsedRealtime() + 10_000;
        while (!condition.getAsBoolean()) {
            if (android.os.SystemClock.elapsedRealtime() >= end) throw new AssertionError(failure);
            android.os.SystemClock.sleep(20);
        }
    }

    void overlapAndCancellation() {
        try (Scanning flow = new Scanning()) {
            LibraryFolderScanner.DirectoryCache cache = new LibraryFolderScanner.DirectoryCache();
            try {
                var parent = LibraryFolderScanner.scan(context, tree("a"), () -> false, entry -> { }, cache);
                var child = LibraryFolderScanner.scan(context, tree("a-series"), () -> false, entry -> { }, cache);
                check(parent.complete() && child.complete()); equal(1, child.cachedDirectories);
                equal(1, fixture("stats", null).getInt("aListings"));
            } catch (java.io.IOException error) { throw new AssertionError(error); }
            flow.add("a-series");
            flow.add("a"); equal(1, all().size());
            // Selecting a parent can enrich a standalone entry, then repeated scans keep that series.
            check(all().get(0).seriesId > 0); long enriched = all().get(0).seriesId;
            flow.rescan(); equal(enriched, all().get(0).seriesId);
            options("blockA");
            main(() -> scansStart(flow));
            flow.remove("a"); flow.add("b");
            equal(1, all().size()); check(all().get(0).available);
            check(flow.prefs.libraryFolderUris().contains(tree("b").toString()));
            check(!flow.prefs.libraryFolderUris().contains(tree("a").toString()));
        }
    }

    void independentManualCopy() {
        try (Scanning flow = new Scanning()) {
            main(() -> flow.imports.importComics(List.of(manual())));
            long end = System.currentTimeMillis() + 10_000;
            while (db.get(manual().toString()).contentFingerprint.isEmpty() ||
                    flow.imports.isProcessing(manual().toString())) {
                if (System.currentTimeMillis() >= end) throw new AssertionError("Manual import timed out");
                try { Thread.sleep(30); } catch (InterruptedException error) { throw new AssertionError(error); }
            }
            db.toggleFavorite(manual().toString()); db.toggleBookmark(manual().toString(), 1);
            flow.add("a"); equal(1, all().size()); equal(manual().toString(), all().get(0).uri);
            flow.remove("a"); check(all().get(0).available);
            equal(manual().toString(), all().get(0).uri); check(all().get(0).favorite);
            check(db.isBookmarked(manual().toString(), 1));
        }
    }

    void rescanReaddsForgottenComics() {
        try (Scanning flow = new Scanning()) {
            options("distinct"); flow.add("a"); flow.add("b"); equal(2, all().size());
            String forgotten = all().stream().filter(item -> item.uri.contains("a-book")).findFirst().orElseThrow().uri;
            String retained = all().stream().filter(item -> item.uri.contains("b-book")).findFirst().orElseThrow().uri;
            for (String uri : List.of(forgotten, retained)) {
                db.toggleFavorite(uri); db.toggleBookmark(uri, 1);
                db.setComicMetadata(uri, "My edited title", LibraryDatabase.SERIES_MANUAL, "My series", "7");
                ReadingProgress progress = db.get(uri); progress.page = 1; progress.lastOpened = 123;
                db.saveReadingProgress(progress); db.setReadStatus(uri, true);
            }
            db.forget(forgotten); equal(1, all().size());
            flow.rescan();
            equal(2, all().size());
            ReadingProgress restored = db.get(forgotten);
            check(restored.available && !restored.favorite && !restored.read);
            equal(0L, restored.lastOpened); check(!db.isBookmarked(forgotten, 1));
            check(!restored.titleOverride); equal(LibraryDatabase.SERIES_AUTOMATIC, restored.seriesOverride);
            ReadingProgress existing = db.get(retained);
            check(existing.favorite && existing.read && db.isBookmarked(retained, 1));
            equal("My edited title", existing.title); equal("My series", existing.seriesTitle);
            equal(1, existing.page); equal(123L, existing.lastOpened);
            flow.rescan(); equal(2, all().size());
        }
    }

    private void awaitProviderListing() {
        long end = System.currentTimeMillis() + 5_000;
        while (fixture("stats", null).getInt("aListings") == 0) {
            if (System.currentTimeMillis() >= end) throw new AssertionError("Provider scan did not start");
            try { Thread.sleep(10); } catch (InterruptedException error) { throw new AssertionError(error); }
        }
    }

    void removeDuringTraversal() {
        try (Scanning flow = new Scanning()) {
            options("distinct", "blockA"); main(() -> flow.scans.selectFolder(tree("a")));
            awaitProviderListing();
            main(() -> { flow.scans.removeFolder(tree("a").toString()); flow.scans.selectFolder(tree("b")); });
            flow.waitIdle(); equal(1, all().size());
            check(all().get(0).uri.contains("b-book") && all().get(0).available);
            equal(List.of(tree("b").toString()), flow.prefs.libraryFolderUris());
        }
    }

    void restartDuringTraversal() {
        try (Scanning flow = new Scanning()) {
            options("blockA"); main(() -> flow.scans.selectFolder(tree("a")));
            awaitProviderListing(); main(() -> flow.scans.close());
            try { flow.scans.awaitStopped(); } catch (InterruptedException error) { throw new AssertionError(error); }
            options();
            main(() -> {
                flow.scans = new FolderScanCoordinator(context, db, preferences(), flow.imports, flow.busy::get, null);
                flow.scans.maybeScanLibraryFolder(true);
            });
            flow.waitIdle(); equal(1, all().size()); check(all().get(0).available);
            int before = fixture("stats", null).getInt("aListings");
            main(() -> { flow.scans.maybeScanLibraryFolder(true); flow.scans.maybeScanLibraryFolder(true); });
            flow.waitIdle(); equal(before + 1, fixture("stats", null).getInt("aListings"));
            equal(1, all().size()); equal(1, flow.prefs.libraryFolders().size());
        }
    }
    private void scansStart(Scanning flow) { flow.scans.maybeScanLibraryFolder(true); }

    private static void check(boolean value) { if (!value) throw new AssertionError("Condition failed"); }
    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(expected + " != " + actual);
    }
}
