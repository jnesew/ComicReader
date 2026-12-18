package io.github.jnesew.comicviewer.data;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import io.github.jnesew.comicviewer.util.ImageFolderPageMap;
import io.github.jnesew.comicviewer.document.ImageFolderDocument;
import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.model.ComicMetadata;
import io.github.jnesew.comicviewer.model.OpeningZoomPolicy;
import io.github.jnesew.comicviewer.model.ReaderDefaults;
import io.github.jnesew.comicviewer.model.ReadingDirection;
import io.github.jnesew.comicviewer.model.ReadingProgress;
import io.github.jnesew.comicviewer.util.InputLimits;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.text.Normalizer;

/** Durable library, reading progress, cover metadata, and archive page index. */
public final class LibraryDatabase extends SQLiteOpenHelper {
    public static final String SORT_RECENT = "recent";
    public static final String SORT_ADDED = "added";
    public static final String SORT_TITLE_ASC = "title_asc";
    public static final String SORT_TITLE_DESC = "title_desc";
    public static final String SORT_PROGRESS = "progress";

    public static final String FILTER_ALL = "all";
    public static final String FILTER_NEW = "new";
    public static final String FILTER_READING = "reading";
    public static final String FILTER_COMPLETED = "completed";
    public static final String FILTER_FAVORITES = "favorites";

    public static final int COVER_PENDING = 0;
    public static final int COVER_READY = 1;
    public static final int COVER_FAILED = -1;

    public static final int SERIES_AUTOMATIC = 0;
    public static final int SERIES_MANUAL = 1;
    public static final int SERIES_STANDALONE = 2;

    public static final int METADATA_PENDING = 0;
    public static final int METADATA_READY = 1;
    public static final int METADATA_FAILED = -1;

    private static final String NAME = "comicviewer.sqlite3";
    private static final int VERSION = 15;
    private static final int MAX_PUBLICATION_JSON_CHARS = 128 * 1024;
    private static final String PROGRESS_WITH_SERIES =
            "SELECT p.*, COALESCE(s.name, '') AS series_title, " +
                    "COALESCE(s.favorite, 0) AS series_favorite, " +
                    "COALESCE(s.default_layout, '') AS series_layout, " +
                    "COALESCE(s.default_zoom, '') AS series_zoom FROM progress p " +
                    "LEFT JOIN series s ON s.id = p.series_id";

    // Only accessed while holding a database write transaction. This in-memory generation
    // invalidates I/O in flight even when a reimport leaves identical database columns.
    private long verificationGeneration;

    public long captureVerificationGeneration() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            long generation = verificationGeneration;
            db.setTransactionSuccessful();
            return generation;
        } finally {
            db.endTransaction();
        }
    }

    public LibraryDatabase(Context context) {
        this(context, NAME);
    }

    /** Named databases keep instrumentation fixtures separate from the user library. */
    LibraryDatabase(Context context, String name) {
        super(context, name, null, VERSION);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE progress (" +
                "uri TEXT PRIMARY KEY," +
                "title TEXT NOT NULL," +
                "original_title TEXT NOT NULL DEFAULT ''," +
                "title_override INTEGER NOT NULL DEFAULT 0," +
                "page INTEGER NOT NULL DEFAULT 0," +
                "page_count INTEGER NOT NULL DEFAULT 0," +
                "scroll_ratio REAL NOT NULL DEFAULT 0," +
                "zoom_mode TEXT NOT NULL DEFAULT 'fit_width'," +
                "zoom REAL NOT NULL DEFAULT 1," +
                "zoom_gestures_locked INTEGER NOT NULL DEFAULT 0," +
                "reading_mode TEXT NOT NULL DEFAULT 'single'," +
                "reading_mode_override INTEGER NOT NULL DEFAULT 0," +
                "last_opened INTEGER NOT NULL DEFAULT 0," +
                "read_status INTEGER NOT NULL DEFAULT 0," +
                "read_status_changed_at INTEGER NOT NULL DEFAULT 0," +
                "added_at INTEGER NOT NULL DEFAULT 0," +
                "cover_path TEXT NOT NULL DEFAULT ''," +
                "cover_state INTEGER NOT NULL DEFAULT 0," +
                "indexed_pages INTEGER NOT NULL DEFAULT 0," +
                "index_complete INTEGER NOT NULL DEFAULT 0," +
                "document_size INTEGER NOT NULL DEFAULT -1," +
                "document_modified INTEGER NOT NULL DEFAULT -1," +
                "manual_source INTEGER NOT NULL DEFAULT 0," +
                "sample_signature TEXT NOT NULL DEFAULT ''," +
                "content_fingerprint TEXT NOT NULL DEFAULT ''," +
                "favorite INTEGER NOT NULL DEFAULT 0," +
                "reading_direction TEXT NOT NULL DEFAULT 'auto'," +
                "reading_direction_override INTEGER NOT NULL DEFAULT 0," +
                "available INTEGER NOT NULL DEFAULT 1," +
                "series_id INTEGER NOT NULL DEFAULT 0," +
                "series_number TEXT NOT NULL DEFAULT ''," +
                "series_override INTEGER NOT NULL DEFAULT 0," +
                "detected_series_key TEXT NOT NULL DEFAULT ''," +
                "detected_series_name TEXT NOT NULL DEFAULT ''," +
                "detected_series_number TEXT NOT NULL DEFAULT ''," +
                "metadata_state INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE bookmarks (" +
                "uri TEXT NOT NULL," +
                "page INTEGER NOT NULL," +
                "created INTEGER NOT NULL," +
                "PRIMARY KEY(uri, page))");
        createPageTable(db);
        createSeriesTables(db);
        createManualSourceTable(db);
        createImageFolderTables(db);
        createPublicationTable(db);
        createIndexes(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE progress ADD COLUMN added_at INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN cover_path TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE progress ADD COLUMN cover_state INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN indexed_pages INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN index_complete INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN document_size INTEGER NOT NULL DEFAULT -1");
            db.execSQL("ALTER TABLE progress ADD COLUMN document_modified INTEGER NOT NULL DEFAULT -1");
            db.execSQL("UPDATE progress SET added_at = CASE " +
                    "WHEN last_opened > 0 THEN last_opened ELSE ? END WHERE added_at = 0",
                    new Object[]{System.currentTimeMillis()});
            createPageTable(db);
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE progress ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN reading_direction TEXT NOT NULL DEFAULT 'auto'");
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE progress ADD COLUMN available INTEGER NOT NULL DEFAULT 1");
            db.execSQL("ALTER TABLE progress ADD COLUMN series_id INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN series_number TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE progress ADD COLUMN series_override INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN detected_series_key TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE progress ADD COLUMN detected_series_name TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE progress ADD COLUMN detected_series_number TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE progress ADD COLUMN metadata_state INTEGER NOT NULL DEFAULT 0");
            createSeriesTables(db);
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE progress ADD COLUMN manual_source " +
                    "INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN sample_signature " +
                    "TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE progress ADD COLUMN content_fingerprint " +
                    "TEXT NOT NULL DEFAULT ''");
            db.execSQL("UPDATE progress SET manual_source=1 WHERE uri NOT IN (" +
                    "SELECT DISTINCT canonical_uri FROM scanned_files)");
        }
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE progress ADD COLUMN zoom_gestures_locked " +
                    "INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion >= 4 && oldVersion < 7) {
            db.execSQL("ALTER TABLE scanned_files ADD COLUMN missing_confirmed " +
                    "INTEGER NOT NULL DEFAULT 0");
        }
        if (oldVersion < 8) {
            db.execSQL("ALTER TABLE progress ADD COLUMN original_title " +
                    "TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE progress ADD COLUMN title_override " +
                    "INTEGER NOT NULL DEFAULT 0");
            db.execSQL("UPDATE progress SET original_title=title " +
                    "WHERE original_title=''");
        }
        if (oldVersion < 9) {
            db.execSQL("ALTER TABLE progress ADD COLUMN reading_mode_override " +
                    "INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN reading_direction_override " +
                    "INTEGER NOT NULL DEFAULT 0");
            // A visited title's saved layout may reflect a user's old choice. An unvisited
            // title has only the old built-in default and should inherit the new setting.
            db.execSQL("UPDATE progress SET reading_mode_override=1 WHERE last_opened>0");
            db.execSQL("UPDATE progress SET reading_direction_override=1 " +
                    "WHERE reading_direction IN ('ltr','rtl')");
        }
        if (oldVersion < 10) {
            db.execSQL("ALTER TABLE progress ADD COLUMN read_status " +
                    "INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE progress ADD COLUMN read_status_changed_at " +
                    "INTEGER NOT NULL DEFAULT 0");
            // Preserve the previous Completed filter, but never mark an unopened single
            // page title read solely because its default page index is zero.
            db.execSQL("UPDATE progress SET read_status=1 WHERE last_opened>0 " +
                    "AND page_count>0 AND page>=page_count-1");
        }
        if (oldVersion < 11) {
            if (oldVersion >= 4) db.execSQL(
                    "ALTER TABLE series ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0");
            createManualSourceTable(db);
            db.execSQL("INSERT OR IGNORE INTO manual_sources(document_uri,canonical_uri,available) " +
                    "SELECT uri,uri,available FROM progress WHERE manual_source=1");
        }
        if (oldVersion < 12) createImageFolderTables(db);
        if (oldVersion < 13) {
            createPublicationTable(db);
            // Refresh legacy publication hints on the existing bounded library worker.
            db.execSQL("UPDATE progress SET metadata_state=0");
        }
        // Earlier schemas create the current series table during this upgrade.
        if (oldVersion >= 4 && oldVersion < 14) {
            db.execSQL("ALTER TABLE series ADD COLUMN default_layout TEXT NOT NULL DEFAULT ''");
        }
        if (oldVersion >= 4 && oldVersion < 15) {
            db.execSQL("ALTER TABLE series ADD COLUMN default_zoom TEXT NOT NULL DEFAULT ''");
        }
        createIndexes(db);
    }

    public ReadingProgress get(String uri) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + " WHERE p.uri=? LIMIT 1", new String[]{uri})) {
            if (!cursor.moveToFirst()) return new ReadingProgress();
            return fromCursor(cursor);
        }
    }

    public ReadingProgress ensureImported(
            String uri, String title, long documentSize, long documentModified) {
        return ensureImported(uri, title, documentSize, documentModified, "", "");
    }

    /** Accept a successfully opened document and record any evidence of replacement together. */
    public ReadingProgress ensureImported(
            String uri, String title, long documentSize, long documentModified,
            String sample, String full) {
        return ensureImported(uri, title, documentSize, documentModified, sample, full, false);
    }

    /** Explicit file imports may retain derived state only after verifying the previous content. */
    public ReadingProgress ensureImported(
            String uri, String title, long documentSize, long documentModified,
            String sample, String full, boolean verifyPreviousContent) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress result = ensureImported(db, uri, title, documentSize,
                    documentModified, sample, full, verifyPreviousContent);
            db.setTransactionSuccessful();
            return result;
        } finally {
            db.endTransaction();
        }
    }

    private ReadingProgress ensureImported(SQLiteDatabase db, String uri, String title,
            long documentSize, long documentModified, String sample, String full,
            boolean verifyPreviousContent) {
        String safeTitle = InputLimits.normalizeText(title, InputLimits.MAX_TITLE_CODE_POINTS);
        if (safeTitle.isEmpty()) safeTitle = "Comic";
        ReadingProgress existing = get(uri);
        long now = System.currentTimeMillis();
        if (existing.uri.isEmpty()) {
            verificationGeneration++;
            ReadingProgress created = new ReadingProgress();
            created.uri = uri;
            created.title = safeTitle;
            created.originalTitle = safeTitle;
            created.addedAt = now;
            created.documentSize = documentSize;
            created.documentModified = documentModified;
            created.sampleSignature = sample;
            created.contentFingerprint = full;
            save(created);
            return created;
        }

        boolean changed = mustRefreshImportedContent(
                existing, documentSize, documentModified, sample, full, verifyPreviousContent);
        ContentValues update = new ContentValues();
        update.put("original_title", safeTitle);
        if (!existing.titleOverride) update.put("title", safeTitle);
        update.put("document_size", documentSize);
        update.put("document_modified", documentModified);
        update.put("available", 1);
        if (changed) {
            if (full.isEmpty() || !full.equals(existing.contentFingerprint)) {
                verificationGeneration++;
                // The old equality proof no longer applies. Keep the sources registered, but
                // make the next scan rediscover them independently before linking any duplicates.
                db.execSQL("UPDATE scanned_files SET canonical_uri=document_uri, " +
                                "sample_signature='', content_fingerprint='' WHERE canonical_uri=?",
                        new Object[]{uri});
            }
            db.delete("archive_pages", "uri=?", new String[]{uri});
            update.put("indexed_pages", 0);
            update.put("index_complete", 0);
            update.put("cover_path", "");
            update.put("cover_state", COVER_PENDING);
            update.put("page_count", 0);
            update.put("metadata_state", METADATA_PENDING);
            update.put("detected_series_key", "");
            update.put("detected_series_name", "");
            update.put("detected_series_number", "");
            update.put("sample_signature", "");
            update.put("content_fingerprint", "");
            if (existing.seriesOverride == SERIES_AUTOMATIC) {
                update.put("series_id", 0);
                update.put("series_number", "");
                existing.seriesId = 0L;
                existing.seriesTitle = "";
                existing.seriesNumber = "";
            }
            existing.indexedPages = 0;
            existing.indexComplete = false;
            existing.coverPath = "";
            existing.coverState = COVER_PENDING;
            existing.pageCount = 0;
            existing.metadataState = METADATA_PENDING;
            existing.detectedSeriesKey = "";
            existing.detectedSeriesName = "";
            existing.detectedSeriesNumber = "";
            existing.sampleSignature = "";
            existing.contentFingerprint = "";
        }
        if (!sample.isEmpty()) {
            update.put("sample_signature", sample);
            existing.sampleSignature = sample;
        }
        if (!full.isEmpty()) {
            update.put("content_fingerprint", full);
            existing.contentFingerprint = full;
        }
        db.update("progress", update, "uri=?", new String[]{uri});
        existing.originalTitle = safeTitle;
        if (!existing.titleOverride) existing.title = safeTitle;
        existing.documentSize = documentSize;
        existing.documentModified = documentModified;
        existing.available = true;
        return existing;
    }

    public List<ReadingProgress> library(String query, String sort, String filter) {
        ArrayList<String> clauses = new ArrayList<>();
        ArrayList<String> arguments = new ArrayList<>();
        String trimmed = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (!trimmed.isEmpty()) {
            clauses.add("(LOWER(p.title) LIKE ? OR LOWER(COALESCE(s.name, '')) LIKE ?)");
            arguments.add("%" + trimmed + "%");
            arguments.add("%" + trimmed + "%");
        }
        switch (filter == null ? FILTER_ALL : filter) {
            case FILTER_NEW -> clauses.add("p.last_opened <= 0 AND p.read_status=0");
            case FILTER_READING -> clauses.add(
                    "p.last_opened > 0 AND p.read_status=0");
            case FILTER_COMPLETED -> clauses.add("p.read_status=1");
            case FILTER_FAVORITES -> clauses.add("p.favorite = 1");
            default -> {
            }
        }

        String order = switch (sort == null ? SORT_RECENT : sort) {
            case SORT_ADDED -> "p.added_at DESC, p.title COLLATE NOCASE ASC";
            case SORT_TITLE_ASC -> "p.title COLLATE NOCASE ASC, p.added_at DESC";
            case SORT_TITLE_DESC -> "p.title COLLATE NOCASE DESC, p.added_at DESC";
            case SORT_PROGRESS -> "CASE WHEN p.page_count > 1 THEN " +
                    "CAST(p.page AS REAL) / (p.page_count - 1) ELSE 0 END DESC, p.last_opened DESC";
            default -> "CASE WHEN p.last_opened <= 0 THEN 1 ELSE 0 END, " +
                    "p.last_opened DESC, p.added_at DESC, p.title COLLATE NOCASE ASC";
        };
        String selection = clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
        String[] args = arguments.toArray(new String[0]);
        ArrayList<ReadingProgress> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + selection + " ORDER BY " + order, args)) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    public List<ReadingProgress> seriesIssues(long seriesId) {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        if (seriesId <= 0L) return result;
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + " WHERE p.series_id=?",
                new String[]{Long.toString(seriesId)})) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    /**
     * Titles that every known source-folder copy was proven absent from by a complete scan.
     * Entries made unavailable because folder access was stopped or lost are deliberately excluded.
     */
    public List<ReadingProgress> confirmedMissingItems(String activeTreeUri) {
        return confirmedMissingItems(Collections.singletonList(clean(activeTreeUri)));
    }

    public List<ReadingProgress> confirmedMissingItems(List<String> activeTreeUris) {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        ArrayList<String> trees = new ArrayList<>();
        for (String tree : activeTreeUris) if (!clean(tree).isEmpty()) trees.add(tree);
        if (trees.isEmpty()) return result;
        String placeholders = String.join(",", Collections.nCopies(trees.size(), "?"));
        String selection = " WHERE p.available=0 AND p.manual_source=0 " +
                "AND NOT EXISTS (SELECT 1 FROM manual_sources manual WHERE manual.canonical_uri=p.uri) " +
                "AND EXISTS (SELECT 1 FROM scanned_files known " +
                "WHERE known.canonical_uri=p.uri AND known.tree_uri IN (" + placeholders + ")) " +
                "AND NOT EXISTS (SELECT 1 FROM scanned_files uncertain " +
                "WHERE uncertain.canonical_uri=p.uri AND uncertain.missing_confirmed=0)";
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + selection +
                        " ORDER BY p.title COLLATE NOCASE ASC, p.uri ASC",
                trees.toArray(new String[0]))) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    public List<ReadingProgress> coversNeedingBackfill(int limit) {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + " WHERE p.cover_state=? ORDER BY p.added_at ASC LIMIT ?",
                new String[]{Integer.toString(COVER_PENDING), Integer.toString(Math.max(1, limit))})) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    /** Cache only bounded publication fields after a successful open; never recreate a forgotten title. */
    public void storePublicationMetadata(String uri, ComicMetadata metadata) {
        String payload = new org.json.JSONObject(metadata.publicationFields()).toString();
        if (payload == null || payload.length() > MAX_PUBLICATION_JSON_CHARS) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (get(uri).uri.isEmpty()) return;
            ContentValues values = new ContentValues();
            values.put("uri", uri); values.put("payload", payload);
            db.insertWithOnConflict("publication_metadata", null, values, SQLiteDatabase.CONFLICT_IGNORE);
            ContentValues update = new ContentValues(); update.put("payload", payload);
            db.update("publication_metadata", update, "uri=?", new String[]{uri});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    public ComicMetadata publicationMetadata(String uri) {
        try (Cursor cursor = getReadableDatabase().query("publication_metadata", new String[]{"payload"},
                "uri=?", new String[]{uri}, null, null, null, "1")) {
            if (!cursor.moveToFirst()) return ComicMetadata.EMPTY;
            String payload = cursor.getString(0);
            if (payload == null || payload.length() > MAX_PUBLICATION_JSON_CHARS) return ComicMetadata.EMPTY;
            try {
                org.json.JSONObject json = new org.json.JSONObject(payload);
                java.util.Map<String, String> fields = new java.util.HashMap<>();
                java.util.Iterator<String> names = json.keys();
                while (names.hasNext()) {
                    String name = names.next(); fields.put(name, json.optString(name, ""));
                }
                return new ComicMetadata(fields, Collections.emptyList());
            } catch (org.json.JSONException invalid) { return ComicMetadata.EMPTY; }
        }
    }

    public List<ReadingProgress> metadataNeedingBackfill(int limit) {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + " WHERE p.metadata_state=? ORDER BY p.added_at ASC LIMIT ?",
                new String[]{Integer.toString(METADATA_PENDING),
                        Integer.toString(Math.max(1, limit))})) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    public void save(ReadingProgress progress) {
        if (progress.addedAt <= 0L) progress.addedAt = System.currentTimeMillis();
        ContentValues values = new ContentValues();
        values.put("uri", progress.uri);
        String safeTitle = InputLimits.normalizeText(
                progress.title, InputLimits.MAX_TITLE_CODE_POINTS);
        String safeOriginalTitle = InputLimits.normalizeText(
                progress.originalTitle, InputLimits.MAX_TITLE_CODE_POINTS);
        if (safeOriginalTitle.isEmpty()) safeOriginalTitle = safeTitle;
        values.put("title", safeTitle);
        values.put("original_title", safeOriginalTitle);
        values.put("title_override", progress.titleOverride ? 1 : 0);
        values.put("page", progress.page);
        values.put("page_count", progress.pageCount);
        values.put("scroll_ratio", progress.scrollRatio);
        values.put("zoom_mode", progress.zoomMode);
        values.put("zoom", progress.zoom);
        values.put("zoom_gestures_locked", progress.zoomGesturesLocked ? 1 : 0);
        values.put("reading_mode", progress.readingMode);
        values.put("reading_mode_override", progress.readingModeOverride ? 1 : 0);
        values.put("last_opened", progress.lastOpened);
        values.put("read_status", progress.read ? 1 : 0);
        values.put("read_status_changed_at", progress.readStatusChangedAt);
        values.put("added_at", progress.addedAt);
        values.put("cover_path", progress.coverPath);
        values.put("cover_state", progress.coverState);
        values.put("indexed_pages", progress.indexedPages);
        values.put("index_complete", progress.indexComplete ? 1 : 0);
        values.put("document_size", progress.documentSize);
        values.put("document_modified", progress.documentModified);
        values.put("manual_source", progress.manualSource ? 1 : 0);
        values.put("sample_signature", progress.sampleSignature);
        values.put("content_fingerprint", progress.contentFingerprint);
        values.put("favorite", progress.favorite ? 1 : 0);
        values.put("reading_direction", ReadingDirection.normalize(progress.readingDirection));
        values.put("reading_direction_override", progress.readingDirectionOverride ? 1 : 0);
        values.put("available", progress.available ? 1 : 0);
        values.put("series_id", progress.seriesId);
        values.put("series_number", InputLimits.normalizeText(
                progress.seriesNumber, InputLimits.MAX_ISSUE_CODE_POINTS));
        values.put("series_override", progress.seriesOverride);
        values.put("detected_series_key", progress.detectedSeriesKey);
        values.put("detected_series_name", InputLimits.normalizeText(
                progress.detectedSeriesName, InputLimits.MAX_SERIES_CODE_POINTS));
        values.put("detected_series_number", InputLimits.normalizeText(
                progress.detectedSeriesNumber, InputLimits.MAX_ISSUE_CODE_POINTS));
        values.put("metadata_state", progress.metadataState);
        getWritableDatabase().insertWithOnConflict(
                "progress", null, values, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Update reader state without overwriting cover/index metadata written by background work. */
    public void saveReadingProgress(ReadingProgress progress) {
        ContentValues values = new ContentValues();
        values.put("title", InputLimits.normalizeText(
                progress.title, InputLimits.MAX_TITLE_CODE_POINTS));
        values.put("page", progress.page);
        values.put("page_count", progress.pageCount);
        values.put("scroll_ratio", progress.scrollRatio);
        values.put("zoom_mode", progress.zoomMode);
        values.put("zoom", progress.zoom);
        values.put("zoom_gestures_locked", progress.zoomGesturesLocked ? 1 : 0);
        // Layout choices have their own mutation. Continuous traversal and old in-memory
        // snapshots must not turn an inherited choice into a per-title setting.
        values.put("last_opened", progress.lastOpened);
        // A title is imported before reading begins. Do not resurrect a forgotten title
        // or overwrite its newer independent state from a delayed save.
        getWritableDatabase().update("progress", values, "uri=?", new String[]{progress.uri});
    }

    public void updateArchiveState(
            String uri, int pageCount, int indexedPages, boolean complete,
            long documentSize, long documentModified) {
        ContentValues values = new ContentValues();
        values.put("page_count", Math.max(0, pageCount));
        values.put("indexed_pages", Math.max(0, indexedPages));
        values.put("index_complete", complete ? 1 : 0);
        values.put("document_size", documentSize);
        values.put("document_modified", documentModified);
        getWritableDatabase().update("progress", values, "uri=?", new String[]{uri});
    }

    public List<ReadingProgress> imageFolderComics() {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(PROGRESS_WITH_SERIES +
                " WHERE p.uri IN (SELECT uri FROM image_folders) ORDER BY p.title COLLATE NOCASE", null)) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    public boolean isImageFolder(String uri) {
        try (Cursor cursor = getReadableDatabase().query("image_folders", new String[]{"uri"},
                "uri=?", new String[]{uri}, null, null, null, "1")) {
            return cursor.moveToFirst();
        }
    }

    /** A successfully opened folder supplies a complete identity manifest, even before dimensions finish. */
    public void reconcileImageFolder(ImageFolderDocument document) {
        SQLiteDatabase db = getWritableDatabase();
        String uri = document.key();
        db.beginTransaction();
        try {
            ReadingProgress saved = get(uri);
            if (saved.uri.isEmpty()) return;
            List<PageInfo> oldPages = pageIndex(uri);
            List<PageInfo> pages = document.snapshotPages();
            var map = new ImageFolderPageMap(oldPages, pages);
            if (!oldPages.isEmpty()) {
                int restored = map.remap(saved.page);
                ContentValues position = new ContentValues();
                position.put("page", restored >= 0 ? restored : Math.min(saved.page, pages.size() - 1));
                if (restored < 0) position.put("scroll_ratio", 0f);
                db.update("progress", position, "uri=?", new String[]{uri});
            }
            ContentValues folder = new ContentValues();
            folder.put("uri", uri);
            db.insertWithOnConflict("image_folders", null, folder, SQLiteDatabase.CONFLICT_IGNORE);
            // Keep identities for absent images so their bookmarks return if the files return.
            db.execSQL("INSERT OR IGNORE INTO image_folder_bookmarks(uri,page_identity,created) " +
                    "SELECT b.uri,a.entry_name,b.created FROM bookmarks b JOIN archive_pages a " +
                    "ON a.uri=b.uri AND a.position=b.page WHERE b.uri=?", new Object[]{uri});
            db.delete("bookmarks", "uri=?", new String[]{uri});
            replacePageIndex(uri, pages);
            db.execSQL("INSERT INTO bookmarks(uri,page,created) " +
                    "SELECT b.uri,a.position,b.created FROM image_folder_bookmarks b JOIN archive_pages a " +
                    "ON a.uri=b.uri AND a.entry_name=b.page_identity WHERE b.uri=?", new Object[]{uri});
            updateArchiveState(uri, pages.size(), document.indexedPages(), document.isIndexComplete(), -1L, -1L);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    /** Resolve a still-open folder snapshot against the latest persisted manifest before a delayed save. */
    public void saveImageFolderProgress(ReadingProgress progress, String pageIdentity) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        int originalPage = progress.page;
        int originalCount = progress.pageCount;
        float originalRatio = progress.scrollRatio;
        try {
            int mapped = -1;
            try (Cursor cursor = db.query("archive_pages", new String[]{"position"},
                    "uri=? AND entry_name=?", new String[]{progress.uri, pageIdentity}, null, null, null, "1")) {
                if (cursor.moveToFirst()) mapped = cursor.getInt(0);
            }
            progress.page = mapped >= 0 ? mapped : 0;
            try (Cursor cursor = db.rawQuery("SELECT COUNT(*) FROM archive_pages WHERE uri=?",
                    new String[]{progress.uri})) {
                progress.pageCount = cursor.moveToFirst() ? cursor.getInt(0) : 0;
            }
            if (mapped < 0) progress.scrollRatio = 0f;
            saveReadingProgress(progress);
            db.setTransactionSuccessful();
        } finally {
            progress.page = originalPage; progress.pageCount = originalCount; progress.scrollRatio = originalRatio;
            db.endTransaction();
        }
    }

    public void replacePageIndex(String uri, List<PageInfo> pages) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("archive_pages", "uri=?", new String[]{uri});
            for (int index = 0; index < pages.size(); index++) {
                PageInfo page = pages.get(index);
                ContentValues values = new ContentValues();
                values.put("uri", uri);
                values.put("position", index);
                values.put("entry_name", page.name);
                values.put("width", page.width);
                values.put("height", page.height);
                db.insertOrThrow("archive_pages", null, values);
            }
            ContentValues progress = new ContentValues();
            progress.put("page_count", pages.size());
            progress.put("indexed_pages", pages.size());
            progress.put("index_complete", 1);
            db.update("progress", progress, "uri=?", new String[]{uri});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public List<PageInfo> pageIndex(String uri) {
        ArrayList<PageInfo> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "archive_pages", new String[]{"entry_name", "width", "height"},
                "uri=?", new String[]{uri}, null, null, "position ASC")) {
            while (cursor.moveToNext()) {
                result.add(new PageInfo(cursor.getString(0), cursor.getInt(1), cursor.getInt(2)));
            }
        }
        return result;
    }

    public void setCover(String uri, String path, int state) {
        ContentValues values = new ContentValues();
        values.put("cover_path", path == null ? "" : path);
        values.put("cover_state", state);
        getWritableDatabase().update("progress", values, "uri=?", new String[]{uri});
    }

    public void markPendingCoverFailed(String uri) {
        ContentValues values = new ContentValues();
        values.put("cover_state", COVER_FAILED);
        getWritableDatabase().update("progress", values, "uri=? AND cover_state=?",
                new String[]{uri, Integer.toString(COVER_PENDING)});
    }

    public void updateTitle(String uri, String title) {
        String safeTitle = InputLimits.normalizeText(
                title, InputLimits.MAX_TITLE_CODE_POINTS);
        if (safeTitle.isEmpty()) return;
        ReadingProgress current = get(uri);
        if (current.uri.isEmpty()) return;
        ContentValues values = new ContentValues();
        values.put("original_title", safeTitle);
        if (!current.titleOverride) values.put("title", safeTitle);
        getWritableDatabase().update("progress", values, "uri=?", new String[]{uri});
    }

    /** Apply embedded metadata first, then the containing source folder when metadata is absent. */
    public void applyDetectedSeries(
            String uri,
            String embeddedName,
            String embeddedNumber,
            String folderKey,
            String folderName) {
        String metadataName = InputLimits.normalizeText(
                embeddedName, InputLimits.MAX_SERIES_CODE_POINTS);
        String metadataNumber = InputLimits.normalizeText(
                embeddedNumber, InputLimits.MAX_ISSUE_CODE_POINTS);
        String detectedKey;
        String detectedName;
        String detectedNumber;
        String origin;
        if (!metadataName.isEmpty()) {
            detectedKey = "metadata:" + normalizeSeriesName(metadataName);
            detectedName = metadataName;
            detectedNumber = metadataNumber;
            origin = "metadata";
        } else if (!safeStableKey(folderKey).isEmpty() &&
                !InputLimits.normalizeText(
                        folderName, InputLimits.MAX_SERIES_CODE_POINTS).isEmpty()) {
            detectedKey = "folder:" + safeStableKey(folderKey);
            detectedName = InputLimits.normalizeText(
                    folderName, InputLimits.MAX_SERIES_CODE_POINTS);
            detectedNumber = "";
            origin = "folder";
        } else {
            detectedKey = "";
            detectedName = "";
            detectedNumber = "";
            origin = "";
        }

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress current = get(uri);
            if (current.uri.isEmpty()) return;
            ContentValues values = new ContentValues();
            values.put("detected_series_key", detectedKey);
            values.put("detected_series_name", detectedName);
            values.put("detected_series_number", detectedNumber);
            values.put("metadata_state", METADATA_READY);
            if (current.seriesOverride == SERIES_AUTOMATIC) {
                long seriesId = detectedKey.isEmpty()
                        ? 0L : ensureSeries(db, detectedKey, detectedName, origin);
                values.put("series_id", seriesId);
                values.put("series_number", detectedNumber);
            }
            db.update("progress", values, "uri=?", new String[]{uri});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public void setManualSeries(String uri, String name, String number) {
        String seriesName = InputLimits.normalizeText(
                name, InputLimits.MAX_SERIES_CODE_POINTS);
        SQLiteDatabase db = getWritableDatabase();
        ContentValues values = new ContentValues();
        if (seriesName.isEmpty()) {
            values.put("series_id", 0);
            values.put("series_number", "");
            values.put("series_override", SERIES_STANDALONE);
        } else {
            long seriesId = findSeriesByName(db, seriesName);
            if (seriesId <= 0L) {
                seriesId = ensureSeries(
                        db, "manual:" + normalizeSeriesName(seriesName), seriesName, "manual");
            }
            values.put("series_id", seriesId);
            values.put("series_number", InputLimits.normalizeText(
                    number, InputLimits.MAX_ISSUE_CODE_POINTS));
            values.put("series_override", SERIES_MANUAL);
        }
        db.update("progress", values, "uri=?", new String[]{uri});
    }

    /** Save title and series choices as one metadata edit. */
    public void setComicMetadata(
            String uri,
            String title,
            int seriesMode,
            String seriesName,
            String seriesNumber) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress current = get(uri);
            if (current.uri.isEmpty()) return;
            String original = InputLimits.normalizeText(
                    current.originalTitle, InputLimits.MAX_TITLE_CODE_POINTS);
            if (original.isEmpty()) original = InputLimits.normalizeText(
                    current.title, InputLimits.MAX_TITLE_CODE_POINTS);
            String editedTitle = InputLimits.normalizeText(
                    title, InputLimits.MAX_TITLE_CODE_POINTS);
            if (editedTitle.isEmpty()) editedTitle = original;

            ContentValues values = new ContentValues();
            values.put("title", editedTitle);
            values.put("original_title", original);
            values.put("title_override", editedTitle.equals(original) ? 0 : 1);

            if (seriesMode == SERIES_AUTOMATIC) {
                long seriesId = current.detectedSeriesKey.isEmpty() ? 0L : ensureSeries(
                        db, current.detectedSeriesKey, current.detectedSeriesName,
                        current.detectedSeriesKey.startsWith("folder:") ? "folder" : "metadata");
                values.put("series_id", seriesId);
                values.put("series_number", current.detectedSeriesNumber);
                values.put("series_override", SERIES_AUTOMATIC);
            } else {
                String safeSeriesName = InputLimits.normalizeText(
                        seriesName, InputLimits.MAX_SERIES_CODE_POINTS);
                if (seriesMode == SERIES_STANDALONE || safeSeriesName.isEmpty()) {
                    values.put("series_id", 0);
                    values.put("series_number", "");
                    values.put("series_override", SERIES_STANDALONE);
                } else {
                    long seriesId = findSeriesByName(db, safeSeriesName);
                    if (seriesId <= 0L) {
                        seriesId = ensureSeries(db,
                                "manual:" + normalizeSeriesName(safeSeriesName),
                                safeSeriesName, "manual");
                    }
                    values.put("series_id", seriesId);
                    values.put("series_number", InputLimits.normalizeText(
                            seriesNumber, InputLimits.MAX_ISSUE_CODE_POINTS));
                    values.put("series_override", SERIES_MANUAL);
                }
            }
            db.update("progress", values, "uri=?", new String[]{uri});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public List<String> seriesNames() {
        ArrayList<String> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "series", new String[]{"name"}, null, null,
                "name COLLATE NOCASE", null, "name COLLATE NOCASE ASC")) {
            while (cursor.moveToNext()) result.add(cursor.getString(0));
        }
        return result;
    }

    public void useAutomaticSeries(String uri) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress current = get(uri);
            if (current.uri.isEmpty()) return;
            long seriesId = current.detectedSeriesKey.isEmpty() ? 0L : ensureSeries(
                    db, current.detectedSeriesKey, current.detectedSeriesName,
                    current.detectedSeriesKey.startsWith("folder:") ? "folder" : "metadata");
            ContentValues values = new ContentValues();
            values.put("series_id", seriesId);
            values.put("series_number", current.detectedSeriesNumber);
            values.put("series_override", SERIES_AUTOMATIC);
            db.update("progress", values, "uri=?", new String[]{uri});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public void markMetadataFailed(String uri) {
        ContentValues values = new ContentValues();
        values.put("metadata_state", METADATA_FAILED);
        getWritableDatabase().update("progress", values, "uri=?", new String[]{uri});
    }

    public boolean toggleFavorite(String uri) {
        SQLiteDatabase db = getWritableDatabase();
        boolean favorite;
        try (Cursor cursor = db.query(
                "progress", new String[]{"favorite"}, "uri=?", new String[]{uri},
                null, null, null, "1")) {
            if (!cursor.moveToFirst()) return false;
            favorite = cursor.getInt(0) == 0;
        }
        ContentValues values = new ContentValues();
        values.put("favorite", favorite ? 1 : 0);
        db.update("progress", values, "uri=?", new String[]{uri});
        return favorite;
    }

    public boolean toggleSeriesFavorite(long seriesId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            boolean favorite;
            String[] args = {Long.toString(seriesId)};
            try (Cursor cursor = db.query("series", new String[]{"favorite"}, "id=?", args,
                    null, null, null, "1")) {
                if (!cursor.moveToFirst()) return false;
                favorite = cursor.getInt(0) == 0;
            }
            ContentValues values = new ContentValues();
            values.put("favorite", favorite ? 1 : 0);
            db.update("series", values, "id=?", args);
            db.setTransactionSuccessful();
            return favorite;
        } finally { db.endTransaction(); }
    }

    public void setReadingDirection(String uri, String direction) {
        setReadingDirection(uri, direction, true);
    }

    public void setReadingDirection(String uri, String direction, boolean overridden) {
        ContentValues values = new ContentValues();
        values.put("reading_direction", ReadingDirection.normalize(direction));
        values.put("reading_direction_override", overridden ? 1 : 0);
        getWritableDatabase().update("progress", values, "uri=?", new String[]{uri});
    }

    public void setReadingMode(String uri, String mode, boolean overridden) {
        ContentValues values = new ContentValues();
        values.put("reading_mode", ReaderDefaults.normalizeLayout(mode));
        values.put("reading_mode_override", overridden ? 1 : 0);
        getWritableDatabase().update("progress", values, "uri=?", new String[]{uri});
    }

    /** A stale menu must not change the default of a series the issue has since left. */
    public boolean setSeriesZoom(String uri, long seriesId, String zoom) {
        if (seriesId <= 0L || !OpeningZoomPolicy.normalizeGlobalDefault(zoom).equals(zoom)) return false;
        ContentValues values = new ContentValues();
        values.put("default_zoom", zoom);
        return getWritableDatabase().update("series", values,
                "id=? AND id=(SELECT series_id FROM progress WHERE uri=?)",
                new String[]{Long.toString(seriesId), uri}) == 1;
    }

    /** Apply the series choice to the current issue without touching other issue overrides. */
    public boolean setSeriesLayout(String uri, long seriesId, String layout) {
        if (seriesId <= 0L) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String id = Long.toString(seriesId);
            ContentValues series = new ContentValues();
            series.put("default_layout", layout.isEmpty() ? "" : ReaderDefaults.normalizeLayout(layout));
            if (db.update("series", series, "id=?", new String[]{id}) != 1) return false;
            ContentValues issue = new ContentValues();
            issue.put("reading_mode_override", 0);
            if (db.update("progress", issue, "uri=? AND series_id=?", new String[]{uri, id}) != 1) return false;
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    /** Independent of page saves: a stale reader snapshot cannot undo a read decision. */
    public boolean setReadStatus(String uri, boolean read) {
        ContentValues values = new ContentValues();
        values.put("read_status", read ? 1 : 0);
        values.put("read_status_changed_at", System.currentTimeMillis());
        return getWritableDatabase().update("progress", values, "uri=?",
                new String[]{uri}) == 1;
    }

    /** Operates on all current members, regardless of search/filter state. */
    public int setSeriesReadStatus(long seriesId, boolean read) {
        if (seriesId <= 0L) return 0;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues values = new ContentValues();
            values.put("read_status", read ? 1 : 0);
            values.put("read_status_changed_at", System.currentTimeMillis());
            int changed = db.update("progress", values, "series_id=?",
                    new String[]{Long.toString(seriesId)});
            db.setTransactionSuccessful();
            return changed;
        } finally {
            db.endTransaction();
        }
    }

    public void migrateLegacyRightToLeftTitles() {
        ContentValues values = new ContentValues();
        values.put("reading_direction", ReadingDirection.RIGHT_TO_LEFT);
        values.put("reading_direction_override", 1);
        getWritableDatabase().update(
                "progress", values, "reading_direction=?",
                new String[]{ReadingDirection.AUTO});
    }

    public boolean toggleBookmark(String uri, int page) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            boolean existing = isBookmarked(uri, page);
            String identity = null;
            try (Cursor cursor = db.rawQuery("SELECT a.entry_name FROM archive_pages a " +
                    "JOIN image_folders f ON f.uri=a.uri WHERE a.uri=? AND a.position=?",
                    new String[]{uri, Integer.toString(page)})) {
                if (cursor.moveToFirst()) identity = cursor.getString(0);
            }
            if (existing) {
                db.delete("bookmarks", "uri=? AND page=?", new String[]{uri, Integer.toString(page)});
                if (identity != null) db.delete("image_folder_bookmarks", "uri=? AND page_identity=?",
                        new String[]{uri, identity});
            } else {
                long created = System.currentTimeMillis();
                ContentValues values = new ContentValues();
                values.put("uri", uri); values.put("page", page); values.put("created", created);
                db.insertOrThrow("bookmarks", null, values);
                if (identity != null) {
                    ContentValues bookmark = new ContentValues();
                    bookmark.put("uri", uri); bookmark.put("page_identity", identity); bookmark.put("created", created);
                    db.insertOrThrow("image_folder_bookmarks", null, bookmark);
                }
            }
            db.setTransactionSuccessful();
            return !existing;
        } finally { db.endTransaction(); }
    }

    public boolean isBookmarked(String uri, int page) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT 1 FROM bookmarks WHERE uri=? AND page=?",
                new String[]{uri, Integer.toString(page)})) {
            return cursor.moveToFirst();
        }
    }

    public List<Integer> bookmarks(String uri) {
        ArrayList<Integer> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(
                "bookmarks", new String[]{"page"}, "uri=?", new String[]{uri},
                null, null, "page ASC")) {
            while (cursor.moveToNext()) result.add(cursor.getInt(0));
        }
        return result;
    }

    /** Record that this canonical URI was explicitly granted through the document picker. */
    public void markManualSource(String uri) {
        ContentValues values = new ContentValues();
        values.put("manual_source", 1);
        values.put("available", 1);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.update("progress", values, "uri=?", new String[]{uri});
            ContentValues source = new ContentValues();
            source.put("document_uri", uri);
            source.put("canonical_uri", uri);
            source.put("available", 1);
            db.insertWithOnConflict("manual_sources", null, source, SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    public List<String> manualSources(String canonicalUri) {
        ArrayList<String> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query("manual_sources",
                new String[]{"document_uri"}, "canonical_uri=?", new String[]{canonicalUri},
                null, null, "document_uri ASC")) {
            while (cursor.moveToNext()) result.add(cursor.getString(0));
        }
        return result;
    }

    public void setManualSourceAvailable(String canonicalUri, String uri, boolean available) {
        ContentValues values = new ContentValues();
        values.put("available", available ? 1 : 0);
        getWritableDatabase().update("manual_sources", values, "canonical_uri=? AND document_uri=?",
                new String[]{canonicalUri, uri});
    }

    public void setSourceAvailability(String canonicalUri, boolean available) {
        ContentValues values = new ContentValues();
        values.put("available", available ? 1 : 0);
        getWritableDatabase().update("progress", values, "uri=?", new String[]{canonicalUri});
    }

    public List<ReadingProgress> sourceItems() {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(PROGRESS_WITH_SERIES +
                " WHERE EXISTS (SELECT 1 FROM scanned_files sf WHERE sf.canonical_uri=p.uri) " +
                "OR EXISTS (SELECT 1 FROM manual_sources ms WHERE ms.canonical_uri=p.uri)", null)) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    public List<ScannedFile> sourceCopies(String canonicalUri) {
        ArrayList<ScannedFile> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query("scanned_files", null,
                "canonical_uri=?", new String[]{canonicalUri}, null, null,
                "tree_uri ASC, document_uri ASC")) {
            while (cursor.moveToNext()) result.add(scannedFileFromCursor(cursor));
        }
        return result;
    }

    public void setLibraryFingerprint(
            String uri, long documentSize, String sampleSignature, String contentFingerprint) {
        ContentValues values = new ContentValues();
        values.put("document_size", documentSize);
        values.put("sample_signature", clean(sampleSignature));
        values.put("content_fingerprint", clean(contentFingerprint));
        getWritableDatabase().update("progress", values, "uri=?", new String[]{uri});
    }

    /** A forgotten/replaced import cannot receive the result of an earlier hash job. */
    public boolean retainManualFingerprint(ReadingProgress expected, long generation,
            String sample, String full) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress current = get(expected.uri);
            if (generation != verificationGeneration || !sameVerificationEntry(current, expected) ||
                    !current.manualSource || !current.contentFingerprint.isEmpty() ||
                    (!current.sampleSignature.isEmpty() && !current.sampleSignature.equals(sample))) return false;
            setLibraryFingerprint(current.uri, current.documentSize, sample, full);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    public List<ReadingProgress> manualFingerprintBackfill(int limit) {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + " WHERE p.manual_source=1 " +
                        "AND p.content_fingerprint='' AND p.document_size>=0 " +
                        "AND p.document_size<=? ORDER BY RANDOM() LIMIT ?",
                new String[]{Long.toString(128L * 1024L * 1024L),
                        Integer.toString(Math.max(0, limit))})) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    /**
     * Return independently imported titles with the same reported size. Prefix and full hashes are
     * intentionally checked by the caller because reading provider content does not belong in SQL.
     */
    public List<ReadingProgress> manualDuplicateCandidates(
            long documentSize, String excludedCanonicalUri) {
        ArrayList<ReadingProgress> result = new ArrayList<>();
        if (documentSize < 0L) return result;
        String excluded = clean(excludedCanonicalUri);
        String selection = "p.manual_source=1 AND p.document_size=?";
        ArrayList<String> arguments = new ArrayList<>();
        arguments.add(Long.toString(documentSize));
        if (!excluded.isEmpty()) {
            selection += " AND p.uri<>?";
            arguments.add(excluded);
        }
        try (Cursor cursor = getReadableDatabase().rawQuery(
                PROGRESS_WITH_SERIES + " WHERE " + selection +
                        " ORDER BY p.favorite DESC, p.last_opened DESC, p.added_at ASC",
                arguments.toArray(new String[0]))) {
            while (cursor.moveToNext()) result.add(fromCursor(cursor));
        }
        return result;
    }

    public ScannedFile scannedFile(String sourceIdentity) {
        try (Cursor cursor = getReadableDatabase().query(
                "scanned_files", null, "source_identity=?", new String[]{sourceIdentity},
                null, null, null, "1")) {
            return cursor.moveToFirst() ? scannedFileFromCursor(cursor) : null;
        }
    }

    public List<ScannedFile> duplicateCandidates(
            String sourceIdentity, long documentSize, String sampleSignature) {
        ArrayList<ScannedFile> result = new ArrayList<>();
        if (documentSize < 0L || clean(sampleSignature).isEmpty()) return result;
        try (Cursor cursor = getReadableDatabase().query(
                "scanned_files", null,
                "source_identity<>? AND document_size=? AND sample_signature=?",
                new String[]{sourceIdentity, Long.toString(documentSize), sampleSignature},
                null, null, "last_seen DESC")) {
            while (cursor.moveToNext()) result.add(scannedFileFromCursor(cursor));
        }
        return result;
    }

    public void upsertScannedFile(ScannedFile source) {
        getWritableDatabase().insertWithOnConflict(
                "scanned_files", null, scannedFileValues(source), SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Publish freshly verified equality only if the canonical entry has not changed. */
    public boolean linkScannedDuplicate(ScannedFile source, ReadingProgress expected,
            long generation, boolean recordCanonicalHash) {
        if (source.contentFingerprint.isEmpty() || !source.canonicalUri.equals(expected.uri)) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress current = get(expected.uri);
            if (generation != verificationGeneration || !sameVerificationEntry(current, expected) ||
                    conflictsWithProof(current, source.sampleSignature, source.contentFingerprint)) return false;
            upsertScannedFile(source);
            if (recordCanonicalHash) setLibraryFingerprint(current.uri, source.documentSize,
                    source.sampleSignature, source.contentFingerprint);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    private static ContentValues scannedFileValues(ScannedFile source) {
        ContentValues values = new ContentValues();
        values.put("source_identity", source.sourceIdentity);
        values.put("tree_uri", source.treeUri);
        values.put("document_id", source.documentId);
        values.put("document_uri", source.documentUri);
        values.put("relative_path", source.relativePath);
        values.put("canonical_uri", source.canonicalUri);
        values.put("document_size", source.documentSize);
        values.put("document_modified", source.documentModified);
        values.put("sample_signature", source.sampleSignature);
        values.put("content_fingerprint", source.contentFingerprint);
        values.put("last_seen", source.lastSeen);
        values.put("available", source.available ? 1 : 0);
        values.put("missing_confirmed", source.missingConfirmed ? 1 : 0);
        return values;
    }

    private static boolean sameVerificationEntry(ReadingProgress current, ReadingProgress expected) {
        return !current.uri.isEmpty() && current.uri.equals(expected.uri) &&
                current.addedAt == expected.addedAt && current.manualSource == expected.manualSource &&
                current.documentSize == expected.documentSize &&
                current.documentModified == expected.documentModified &&
                current.sampleSignature.equals(expected.sampleSignature) &&
                current.contentFingerprint.equals(expected.contentFingerprint);
    }

    private static boolean conflictsWithProof(ReadingProgress current, String sample, String full) {
        return !current.contentFingerprint.isEmpty()
                ? !current.contentFingerprint.equals(full)
                : !current.sampleSignature.isEmpty() && !current.sampleSignature.equals(sample);
    }

    /** Publish a background hash only while the same source version still exists. */
    public boolean retainScannedFingerprint(ScannedFile source, long generation, String sample, String full) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ScannedFile current = null;
            try (Cursor cursor = db.query("scanned_files", null, "source_identity=?",
                    new String[]{source.sourceIdentity}, null, null, null, "1")) {
                if (cursor.moveToFirst()) current = scannedFileFromCursor(cursor);
            }
            if (generation != verificationGeneration || current == null ||
                    !current.documentUri.equals(source.documentUri) ||
                    !current.canonicalUri.equals(source.canonicalUri) ||
                    current.lastSeen != source.lastSeen ||
                    current.documentSize != source.documentSize ||
                    current.documentModified != source.documentModified ||
                    (!current.sampleSignature.isEmpty() &&
                            !current.sampleSignature.equals(sample)) ||
                    (!current.contentFingerprint.isEmpty() &&
                            !current.contentFingerprint.equals(full))) return false;
            ContentValues values = new ContentValues();
            values.put("sample_signature", sample);
            values.put("content_fingerprint", full);
            db.update("scanned_files", values, "source_identity=?",
                    new String[]{source.sourceIdentity});
            if (source.canonicalUri.equals(source.documentUri)) {
                values.put("document_size", source.documentSize);
                db.update("progress", values, "uri=? AND document_size=? AND " +
                        "(content_fingerprint='' OR content_fingerprint=?)",
                        new String[]{source.canonicalUri,
                                Long.toString(source.documentSize), full});
            }
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    public void touchScannedFile(
            String sourceIdentity,
            String documentUri,
            String relativePath,
            long documentSize,
            long documentModified,
            long seenAt) {
        ContentValues values = new ContentValues();
        values.put("document_uri", documentUri);
        values.put("relative_path", relativePath);
        values.put("document_size", documentSize);
        values.put("document_modified", documentModified);
        values.put("last_seen", seenAt);
        values.put("available", 1);
        values.put("missing_confirmed", 0);
        getWritableDatabase().update(
                "scanned_files", values, "source_identity=?", new String[]{sourceIdentity});
    }

    /** The scanner saw this URI, but its saved identity conflicts with the match it just found. */
    public void markConflictingSourceSeen(ScannedFile source, long seenAt) {
        ContentValues values = new ContentValues();
        values.put("last_seen", seenAt);
        values.put("available", 1);
        values.put("missing_confirmed", 0);
        getWritableDatabase().update("scanned_files", values,
                "source_identity=? AND canonical_uri=? AND document_uri=? AND last_seen=?",
                new String[]{source.sourceIdentity, source.canonicalUri, source.documentUri,
                        Long.toString(source.lastSeen)});
    }

    /**
     * Fold a scanner-created title into an independently imported canonical title after the caller
     * has confirmed byte identity. The canonical title's explicit settings win; bookmarks and
     * favorites are combined, the newest reading position wins, and the best cached cover/index is
     * retained.
     */
    public DuplicateMergeResult mergeExactDuplicate(
            ReadingProgress expectedCanonical, ReadingProgress expectedDuplicate,
            long generation, String sampleSignature, String contentFingerprint, ScannedFile source) {
        DuplicateMergeResult result = new DuplicateMergeResult();
        String canonicalKey = expectedCanonical.uri;
        String duplicateKey = expectedDuplicate.uri;
        if (contentFingerprint.isEmpty() || canonicalKey.equals(duplicateKey) ||
                (source != null && (!source.canonicalUri.equals(canonicalKey) ||
                        !source.contentFingerprint.equals(contentFingerprint)))) return result;

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress canonical = get(canonicalKey);
            ReadingProgress duplicate = get(duplicateKey);
            if (generation != verificationGeneration || !canonical.manualSource ||
                    !sameVerificationEntry(canonical, expectedCanonical) ||
                    !sameVerificationEntry(duplicate, expectedDuplicate) ||
                    conflictsWithProof(canonical, sampleSignature, contentFingerprint) ||
                    !contentFingerprint.equals(duplicate.contentFingerprint)) return result;

            ContentValues merged = new ContentValues();
            if (!canonical.titleOverride && duplicate.titleOverride) {
                merged.put("title", duplicate.title);
                merged.put("title_override", 1);
            }
            if (clean(canonical.originalTitle).isEmpty() &&
                    !clean(duplicate.originalTitle).isEmpty()) {
                merged.put("original_title", duplicate.originalTitle);
            }
            boolean useDuplicateReading = duplicate.lastOpened > canonical.lastOpened;
            if (useDuplicateReading) {
                merged.put("page", duplicate.page);
                merged.put("scroll_ratio", duplicate.scrollRatio);
                merged.put("zoom_mode", duplicate.zoomMode);
                merged.put("zoom", duplicate.zoom);
                if (!canonical.readingModeOverride) merged.put("reading_mode", duplicate.readingMode);
                merged.put("last_opened", duplicate.lastOpened);
            }
            // A later explicit decision wins, including Mark unread. Without one,
            // retain legacy completion from either exact copy.
            if (duplicate.readStatusChangedAt > canonical.readStatusChangedAt ||
                    (canonical.readStatusChangedAt == 0L &&
                            duplicate.readStatusChangedAt == 0L && duplicate.read)) {
                merged.put("read_status", duplicate.read ? 1 : 0);
                merged.put("read_status_changed_at", duplicate.readStatusChangedAt);
            }
            if (!canonical.readingModeOverride && duplicate.readingModeOverride) {
                merged.put("reading_mode", duplicate.readingMode);
                merged.put("reading_mode_override", 1);
            }
            if (canonical.seriesOverride == SERIES_AUTOMATIC &&
                    duplicate.seriesOverride != SERIES_AUTOMATIC) {
                merged.put("series_id", duplicate.seriesId);
                merged.put("series_number", duplicate.seriesNumber);
                merged.put("series_override", duplicate.seriesOverride);
            }
            merged.put("page_count", Math.max(canonical.pageCount, duplicate.pageCount));
            merged.put("favorite", canonical.favorite || duplicate.favorite ? 1 : 0);
            merged.put("added_at", earliestPositive(canonical.addedAt, duplicate.addedAt));
            merged.put("available", 1);
            merged.put("manual_source", 1);
            merged.put("sample_signature", clean(sampleSignature));
            merged.put("content_fingerprint", clean(contentFingerprint));
            if (canonical.documentSize < 0L && duplicate.documentSize >= 0L) {
                merged.put("document_size", duplicate.documentSize);
            }
            if (!canonical.readingDirectionOverride && duplicate.readingDirectionOverride) {
                merged.put("reading_direction",
                        ReadingDirection.normalize(duplicate.readingDirection));
                merged.put("reading_direction_override", 1);
            }

            boolean canonicalCover = canonical.coverState == COVER_READY &&
                    !clean(canonical.coverPath).isEmpty();
            boolean duplicateCover = duplicate.coverState == COVER_READY &&
                    !clean(duplicate.coverPath).isEmpty();
            if (!canonicalCover && duplicateCover) {
                merged.put("cover_path", duplicate.coverPath);
                merged.put("cover_state", COVER_READY);
                result.addObsoleteCover(canonical.coverPath, duplicate.coverPath);
            } else {
                result.addObsoleteCover(duplicate.coverPath, canonical.coverPath);
            }

            boolean useDuplicateIndex =
                    (!canonical.indexComplete && duplicate.indexComplete) ||
                            duplicate.indexedPages > canonical.indexedPages;
            if (useDuplicateIndex) {
                db.delete("archive_pages", "uri=?", new String[]{canonicalKey});
                ContentValues pages = new ContentValues();
                pages.put("uri", canonicalKey);
                db.update("archive_pages", pages, "uri=?", new String[]{duplicateKey});
                merged.put("indexed_pages", duplicate.indexedPages);
                merged.put("index_complete", duplicate.indexComplete ? 1 : 0);
                merged.put("page_count", duplicate.pageCount);
            } else {
                db.delete("archive_pages", "uri=?", new String[]{duplicateKey});
            }

            db.execSQL("INSERT OR IGNORE INTO bookmarks(uri, page, created) " +
                            "SELECT ?, page, created FROM bookmarks WHERE uri=?",
                    new Object[]{canonicalKey, duplicateKey});
            db.delete("bookmarks", "uri=?", new String[]{duplicateKey});

            db.update("progress", merged, "uri=?", new String[]{canonicalKey});
            ContentValues sources = new ContentValues();
            sources.put("canonical_uri", canonicalKey);
            db.update("scanned_files", sources, "canonical_uri=?", new String[]{duplicateKey});
            db.update("manual_sources", sources, "canonical_uri=?", new String[]{duplicateKey});
            db.execSQL("INSERT OR IGNORE INTO publication_metadata(uri,payload) " +
                    "SELECT ?,payload FROM publication_metadata WHERE uri=?", new Object[]{canonicalKey, duplicateKey});
            db.delete("publication_metadata", "uri=?", new String[]{duplicateKey});
            db.delete("progress", "uri=?", new String[]{duplicateKey});
            if (source != null) upsertScannedFile(source);
            db.setTransactionSuccessful();
            verificationGeneration++;
            result.merged = true;
        } finally {
            db.endTransaction();
        }
        return result;
    }

    /** Transfer all state only while the saved full hash and source identity remain unchanged. */
    public boolean reconnectByFingerprint(String oldUri, ScannedFile oldSource,
            ScannedFile replacement) {
        if (oldUri.equals(replacement.documentUri) ||
                replacement.contentFingerprint.isEmpty() ||
                (oldSource != null &&
                        !oldSource.contentFingerprint.equals(replacement.contentFingerprint))) {
            return false;
        }
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String savedHash;
            try (Cursor cursor = db.query("progress", new String[]{"content_fingerprint"},
                    "uri=?", new String[]{oldUri}, null, null, null, "1")) {
                if (!cursor.moveToFirst()) return false;
                savedHash = cursor.getString(0);
            }
            if (oldSource != null) {
                ScannedFile current = null;
                try (Cursor cursor = db.query("scanned_files", null, "source_identity=?",
                        new String[]{oldSource.sourceIdentity}, null, null, null, "1")) {
                    if (cursor.moveToFirst()) current = scannedFileFromCursor(cursor);
                }
                if (current == null || !current.canonicalUri.equals(oldUri) ||
                        !current.documentUri.equals(oldSource.documentUri) ||
                        current.documentSize != oldSource.documentSize ||
                        current.documentModified != oldSource.documentModified ||
                        !current.sampleSignature.equals(oldSource.sampleSignature) ||
                        !current.contentFingerprint.equals(replacement.contentFingerprint) ||
                        (savedHash.isEmpty() ? !current.documentUri.equals(oldUri)
                                : !savedHash.equals(replacement.contentFingerprint))) {
                    return false;
                }
            } else if (!savedHash.equals(replacement.contentFingerprint)) return false;
            if (!migrateUri(db, oldUri, replacement.documentUri)) return false;
            ContentValues values = new ContentValues();
            values.put("available", 1);
            values.put("manual_source", 0);
            values.put("document_size", replacement.documentSize);
            values.put("document_modified", replacement.documentModified);
            values.put("sample_signature", replacement.sampleSignature);
            values.put("content_fingerprint", replacement.contentFingerprint);
            db.update("progress", values, "uri=?", new String[]{replacement.documentUri});
            ContentValues inaccessibleManual = new ContentValues();
            inaccessibleManual.put("available", 0);
            db.update("manual_sources", inaccessibleManual, "document_uri=?", new String[]{oldUri});
            db.insertWithOnConflict("scanned_files", null, scannedFileValues(replacement),
                    SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    public boolean relinkCanonicalUri(String oldUri, String newUri) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            boolean changed = migrateUri(db, oldUri, newUri);
            db.setTransactionSuccessful();
            return changed;
        } finally {
            db.endTransaction();
        }
    }

    /** The caller freshly read the independently granted manual copy and its complete hash. */
    public boolean reconnectManualSource(String oldUri, String manualUri, String full) {
        if (full.isEmpty() || oldUri.equals(manualUri)) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ReadingProgress current = get(oldUri);
            boolean matching = full.equals(current.contentFingerprint);
            if (!matching) {
                try (Cursor cursor = db.rawQuery("SELECT 1 FROM scanned_files WHERE " +
                        "canonical_uri=? AND document_uri=? AND content_fingerprint=? LIMIT 1",
                        new String[]{oldUri, oldUri, full})) {
                    matching = cursor.moveToFirst();
                }
            }
            if (!matching || (!current.contentFingerprint.isEmpty() &&
                    !full.equals(current.contentFingerprint))) return false;
            try (Cursor cursor = db.query("manual_sources", new String[]{"document_uri"},
                    "canonical_uri=? AND document_uri=? AND available=1",
                    new String[]{oldUri, manualUri}, null, null, null, "1")) {
                if (!cursor.moveToFirst()) return false;
            }
            if (!migrateUri(db, oldUri, manualUri)) return false;
            ContentValues values = new ContentValues();
            values.put("manual_source", 1);
            values.put("available", 1);
            values.put("content_fingerprint", full);
            db.update("progress", values, "uri=?", new String[]{manualUri});
            db.setTransactionSuccessful();
            return true;
        } finally { db.endTransaction(); }
    }

    /** Only this tree's completed traversal can confirm its copies missing. */
    public void finishFolderScan(String treeUri, long scanStarted) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues missing = new ContentValues();
            missing.put("available", 0);
            missing.put("missing_confirmed", 1);
            db.update("scanned_files", missing, "tree_uri=? AND last_seen<?",
                    new String[]{treeUri, Long.toString(scanStarted)});
            ContentValues present = new ContentValues();
            present.put("available", 1);
            present.put("missing_confirmed", 0);
            db.update("scanned_files", present, "tree_uri=? AND last_seen>=?",
                    new String[]{treeUri, Long.toString(scanStarted)});

            refreshSourceAvailability(db, treeUri);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public void markFolderUnavailable(String treeUri) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            ContentValues missing = new ContentValues();
            missing.put("available", 0);
            missing.put("missing_confirmed", 0);
            db.update("scanned_files", missing, "tree_uri=?", new String[]{treeUri});
            refreshSourceAvailability(db, treeUri);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static void refreshSourceAvailability(SQLiteDatabase db, String treeUri) {
        // Timestamps from other trees are unrelated scan generations. Their own availability
        // remains valid until their scan or grant check changes it.
        db.execSQL("UPDATE progress SET available=CASE WHEN EXISTS (SELECT 1 FROM " +
                "scanned_files sf WHERE sf.canonical_uri=progress.uri AND sf.available=1) " +
                "OR EXISTS (SELECT 1 FROM manual_sources ms WHERE " +
                "ms.canonical_uri=progress.uri AND ms.available=1) THEN 1 ELSE 0 END " +
                "WHERE uri IN (SELECT canonical_uri FROM scanned_files WHERE tree_uri=?)",
                new Object[]{treeUri});
    }

    public String forget(String uri) {
        List<String> covers = forgetAll(Collections.singletonList(uri));
        return covers.isEmpty() ? "" : covers.get(0);
    }

    /** Atomically forget multiple library entries and return their cached cover paths. */
    public List<String> forgetAll(List<String> uris) {
        ArrayList<String> keys = new ArrayList<>();
        ArrayList<String> covers = new ArrayList<>();
        if (uris == null) return covers;
        for (String candidate : uris) {
            String key = clean(candidate);
            if (key.isEmpty() || keys.contains(key)) continue;
            keys.add(key);
        }

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String uri : keys) {
                ReadingProgress current = get(uri);
                if (current.uri.isEmpty()) continue;
                verificationGeneration++;
                if (!clean(current.coverPath).isEmpty()) covers.add(current.coverPath);
                db.delete("bookmarks", "uri=?", new String[]{uri});
                db.delete("archive_pages", "uri=?", new String[]{uri});
                db.delete("image_folder_bookmarks", "uri=?", new String[]{uri});
                db.delete("image_folders", "uri=?", new String[]{uri});
                db.delete("publication_metadata", "uri=?", new String[]{uri});
                db.delete("scanned_files", "canonical_uri=? OR document_uri=?",
                        new String[]{uri, uri});
                db.delete("manual_sources", "canonical_uri=? OR document_uri=?",
                        new String[]{uri, uri});
                db.delete("progress", "uri=?", new String[]{uri});
            }
            db.execSQL("DELETE FROM series WHERE NOT EXISTS (" +
                    "SELECT 1 FROM progress p WHERE p.series_id=series.id)");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return covers;
    }

    public static final class ScannedFile {
        public String sourceIdentity = "";
        public String treeUri = "";
        public String documentId = "";
        public String documentUri = "";
        public String relativePath = "";
        public String canonicalUri = "";
        public long documentSize = -1L;
        public long documentModified = -1L;
        public String sampleSignature = "";
        public String contentFingerprint = "";
        public long lastSeen = 0L;
        public boolean available = true;
        public boolean missingConfirmed = false;
    }

    public static final class DuplicateMergeResult {
        public boolean merged;
        public final List<String> obsoleteCoverPaths = new ArrayList<>();

        private void addObsoleteCover(String candidate, String retained) {
            String path = clean(candidate);
            if (path.isEmpty() || path.equals(clean(retained)) ||
                    obsoleteCoverPaths.contains(path)) return;
            obsoleteCoverPaths.add(path);
        }
    }

    private static void createPublicationTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS publication_metadata (" +
                "uri TEXT PRIMARY KEY,payload TEXT NOT NULL)");
    }

    private static void createImageFolderTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS image_folders (uri TEXT PRIMARY KEY)");
        db.execSQL("CREATE TABLE IF NOT EXISTS image_folder_bookmarks (" +
                "uri TEXT NOT NULL,page_identity TEXT NOT NULL,created INTEGER NOT NULL," +
                "PRIMARY KEY(uri,page_identity))");
    }

    private static void createPageTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS archive_pages (" +
                "uri TEXT NOT NULL," +
                "position INTEGER NOT NULL," +
                "entry_name TEXT NOT NULL," +
                "width INTEGER NOT NULL," +
                "height INTEGER NOT NULL," +
                "PRIMARY KEY(uri, position))");
    }

    private static void createSeriesTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS series (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "stable_key TEXT NOT NULL UNIQUE," +
                "name TEXT NOT NULL," +
                "origin TEXT NOT NULL," +
                "default_layout TEXT NOT NULL DEFAULT ''," +
                "default_zoom TEXT NOT NULL DEFAULT ''," +
                "favorite INTEGER NOT NULL DEFAULT 0," +
                "updated_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE IF NOT EXISTS scanned_files (" +
                "source_identity TEXT PRIMARY KEY," +
                "tree_uri TEXT NOT NULL," +
                "document_id TEXT NOT NULL," +
                "document_uri TEXT NOT NULL," +
                "relative_path TEXT NOT NULL DEFAULT ''," +
                "canonical_uri TEXT NOT NULL," +
                "document_size INTEGER NOT NULL DEFAULT -1," +
                "document_modified INTEGER NOT NULL DEFAULT -1," +
                "sample_signature TEXT NOT NULL DEFAULT ''," +
                "content_fingerprint TEXT NOT NULL DEFAULT ''," +
                "last_seen INTEGER NOT NULL DEFAULT 0," +
                "available INTEGER NOT NULL DEFAULT 1," +
                "missing_confirmed INTEGER NOT NULL DEFAULT 0," +
                "UNIQUE(tree_uri, document_id))");
    }

    private static void createManualSourceTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS manual_sources (" +
                "document_uri TEXT PRIMARY KEY,canonical_uri TEXT NOT NULL," +
                "available INTEGER NOT NULL DEFAULT 1)");
        db.execSQL("CREATE INDEX IF NOT EXISTS manual_sources_canonical " +
                "ON manual_sources(canonical_uri,available)");
    }

    private static void createIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX IF NOT EXISTS progress_last_opened " +
                "ON progress(last_opened DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS progress_added_at " +
                "ON progress(added_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS progress_title " +
                "ON progress(title COLLATE NOCASE)");
        db.execSQL("CREATE INDEX IF NOT EXISTS progress_favorite " +
                "ON progress(favorite DESC, last_opened DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS progress_series " +
                "ON progress(series_id, series_number COLLATE NOCASE, title COLLATE NOCASE)");
        db.execSQL("CREATE INDEX IF NOT EXISTS progress_metadata " +
                "ON progress(metadata_state, added_at)");
        db.execSQL("CREATE INDEX IF NOT EXISTS progress_manual_signature " +
                "ON progress(manual_source, document_size, sample_signature)");
        db.execSQL("CREATE INDEX IF NOT EXISTS archive_pages_uri " +
                "ON archive_pages(uri, position)");
        db.execSQL("CREATE INDEX IF NOT EXISTS scanned_files_tree_seen " +
                "ON scanned_files(tree_uri, last_seen, available)");
        db.execSQL("CREATE INDEX IF NOT EXISTS scanned_files_signature " +
                "ON scanned_files(document_size, sample_signature)");
        db.execSQL("CREATE INDEX IF NOT EXISTS scanned_files_canonical " +
                "ON scanned_files(canonical_uri, available)");
        db.execSQL("CREATE INDEX IF NOT EXISTS scanned_files_confirmed_missing " +
                "ON scanned_files(canonical_uri, missing_confirmed)");
    }

    private static long ensureSeries(
            SQLiteDatabase db, String stableKey, String name, String origin) {
        String key = safeStableKey(stableKey);
        String title = InputLimits.normalizeText(name, InputLimits.MAX_SERIES_CODE_POINTS);
        if (key.isEmpty() || title.isEmpty()) return 0L;
        try (Cursor cursor = db.query(
                "series", new String[]{"id", "name"}, "stable_key=?", new String[]{key},
                null, null, null, "1")) {
            if (cursor.moveToFirst()) {
                long id = cursor.getLong(0);
                if (!title.equals(cursor.getString(1))) {
                    ContentValues update = new ContentValues();
                    update.put("name", title);
                    update.put("origin", clean(origin));
                    update.put("updated_at", System.currentTimeMillis());
                    db.update("series", update, "id=?", new String[]{Long.toString(id)});
                }
                return id;
            }
        }
        ContentValues values = new ContentValues();
        values.put("stable_key", key);
        values.put("name", title);
        values.put("origin", clean(origin));
        values.put("updated_at", System.currentTimeMillis());
        return db.insertOrThrow("series", null, values);
    }

    private static long findSeriesByName(SQLiteDatabase db, String name) {
        String wanted = normalizeSeriesName(name);
        try (Cursor cursor = db.query(
                "series", new String[]{"id", "name"}, null, null, null, null,
                "updated_at DESC")) {
            while (cursor.moveToNext()) {
                if (wanted.equals(normalizeSeriesName(cursor.getString(1)))) {
                    return cursor.getLong(0);
                }
            }
        }
        return 0L;
    }

    private boolean migrateUri(SQLiteDatabase db, String oldUri, String newUri) {
        if (clean(oldUri).isEmpty() || clean(newUri).isEmpty() || oldUri.equals(newUri)) return false;
        try (Cursor cursor = db.rawQuery(
                "SELECT 1 FROM progress WHERE uri=?", new String[]{newUri})) {
            if (cursor.moveToFirst()) return false;
        }
        ContentValues progress = new ContentValues();
        progress.put("uri", newUri);
        db.update("progress", progress, "uri=?", new String[]{oldUri});
        ContentValues bookmarks = new ContentValues();
        bookmarks.put("uri", newUri);
        db.update("bookmarks", bookmarks, "uri=?", new String[]{oldUri});
        ContentValues pages = new ContentValues();
        pages.put("uri", newUri);
        db.update("archive_pages", pages, "uri=?", new String[]{oldUri});
        db.update("image_folders", pages, "uri=?", new String[]{oldUri});
        db.update("publication_metadata", pages, "uri=?", new String[]{oldUri});
        db.update("image_folder_bookmarks", pages, "uri=?", new String[]{oldUri});
        ContentValues sources = new ContentValues();
        sources.put("canonical_uri", newUri);
        db.update("scanned_files", sources, "canonical_uri=?", new String[]{oldUri});
        db.update("manual_sources", sources, "canonical_uri=?", new String[]{oldUri});
        verificationGeneration++;
        return true;
    }

    private static ScannedFile scannedFileFromCursor(Cursor cursor) {
        ScannedFile result = new ScannedFile();
        result.sourceIdentity = string(cursor, "source_identity");
        result.treeUri = string(cursor, "tree_uri");
        result.documentId = string(cursor, "document_id");
        result.documentUri = string(cursor, "document_uri");
        result.relativePath = string(cursor, "relative_path");
        result.canonicalUri = string(cursor, "canonical_uri");
        result.documentSize = longValue(cursor, "document_size");
        result.documentModified = longValue(cursor, "document_modified");
        result.sampleSignature = string(cursor, "sample_signature");
        result.contentFingerprint = string(cursor, "content_fingerprint");
        result.lastSeen = longValue(cursor, "last_seen");
        result.available = integer(cursor, "available") != 0;
        result.missingConfirmed = integer(cursor, "missing_confirmed") != 0;
        return result;
    }

    private static String normalizeSeriesName(String value) {
        String normalized = Normalizer.normalize(InputLimits.normalizeText(
                        value, InputLimits.MAX_SERIES_CODE_POINTS), Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        return normalized.replaceAll("\\s+", " ");
    }

    private static String safeStableKey(String value) {
        String key = clean(value);
        if (key.codePointCount(0, key.length()) > InputLimits.MAX_STABLE_KEY_CODE_POINTS ||
                key.indexOf('\0') >= 0) return "";
        return key;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    public static boolean mustRefreshImportedContent(
            ReadingProgress current, long documentSize, long documentModified,
            String sample, String full, boolean verifyPreviousContent) {
        return contentChanged(current, documentSize, documentModified, sample, full) ||
                (verifyPreviousContent && (full.isEmpty() || current.contentFingerprint.isEmpty()));
    }

    public static boolean contentChanged(
            ReadingProgress current, long documentSize, long documentModified,
            String sample, String full) {
        boolean sizeChanged = current.documentSize >= 0L && documentSize >= 0L &&
                current.documentSize != documentSize;
        boolean modifiedChanged = current.documentModified >= 0L && documentModified >= 0L &&
                current.documentModified != documentModified;
        boolean sampleChanged = !sample.isEmpty() && !current.sampleSignature.isEmpty() &&
                !sample.equals(current.sampleSignature);
        boolean fullChanged = !full.isEmpty() && !current.contentFingerprint.isEmpty() &&
                !full.equals(current.contentFingerprint);
        return sizeChanged || modifiedChanged || sampleChanged || fullChanged;
    }

    private static long earliestPositive(long first, long second) {
        if (first <= 0L) return Math.max(0L, second);
        if (second <= 0L) return first;
        return Math.min(first, second);
    }

    private static ReadingProgress fromCursor(Cursor cursor) {
        ReadingProgress result = new ReadingProgress();
        result.uri = string(cursor, "uri");
        result.title = string(cursor, "title");
        result.originalTitle = string(cursor, "original_title");
        result.titleOverride = integer(cursor, "title_override") != 0;
        result.page = integer(cursor, "page");
        result.pageCount = integer(cursor, "page_count");
        result.scrollRatio = real(cursor, "scroll_ratio");
        result.zoomMode = string(cursor, "zoom_mode");
        result.zoom = real(cursor, "zoom");
        result.zoomGesturesLocked = integer(cursor, "zoom_gestures_locked") != 0;
        result.readingMode = string(cursor, "reading_mode");
        result.readingModeOverride = integer(cursor, "reading_mode_override") != 0;
        result.lastOpened = longValue(cursor, "last_opened");
        result.read = integer(cursor, "read_status") != 0;
        result.readStatusChangedAt = longValue(cursor, "read_status_changed_at");
        result.addedAt = longValue(cursor, "added_at");
        result.coverPath = string(cursor, "cover_path");
        result.coverState = integer(cursor, "cover_state");
        result.indexedPages = integer(cursor, "indexed_pages");
        result.indexComplete = integer(cursor, "index_complete") != 0;
        result.documentSize = longValue(cursor, "document_size");
        result.documentModified = longValue(cursor, "document_modified");
        result.manualSource = integer(cursor, "manual_source") != 0;
        result.sampleSignature = string(cursor, "sample_signature");
        result.contentFingerprint = string(cursor, "content_fingerprint");
        result.favorite = integer(cursor, "favorite") != 0;
        result.readingDirection = ReadingDirection.normalize(string(cursor, "reading_direction"));
        result.readingDirectionOverride = integer(cursor, "reading_direction_override") != 0;
        result.available = integer(cursor, "available") != 0;
        result.seriesId = longValue(cursor, "series_id");
        result.seriesTitle = string(cursor, "series_title");
        result.seriesLayout = string(cursor, "series_layout");
        result.seriesZoom = string(cursor, "series_zoom");
        result.seriesFavorite = integer(cursor, "series_favorite") != 0;
        result.seriesNumber = string(cursor, "series_number");
        result.seriesOverride = integer(cursor, "series_override");
        result.detectedSeriesKey = string(cursor, "detected_series_key");
        result.detectedSeriesName = string(cursor, "detected_series_name");
        result.detectedSeriesNumber = string(cursor, "detected_series_number");
        result.metadataState = integer(cursor, "metadata_state");
        return result;
    }

    private static String string(Cursor cursor, String column) {
        return cursor.getString(cursor.getColumnIndexOrThrow(column));
    }

    private static int integer(Cursor cursor, String column) {
        return cursor.getInt(cursor.getColumnIndexOrThrow(column));
    }

    private static long longValue(Cursor cursor, String column) {
        return cursor.getLong(cursor.getColumnIndexOrThrow(column));
    }

    private static float real(Cursor cursor, String column) {
        return cursor.getFloat(cursor.getColumnIndexOrThrow(column));
    }
}
