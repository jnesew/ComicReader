package io.github.jnesew.comicviewer.data;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Bookmark;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackupJson;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Position;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.ReadStatus;
import io.github.jnesew.comicviewer.data.backup.ReadingStateBackup.Title;
import io.github.jnesew.comicviewer.document.DocumentInfo;

/** Snapshot portable reader state and restore only exact, currently verified file identities. */
public final class ReadingStateBackupStore {
    private static final long MAX_FILE_BYTES = 512L * 1024 * 1024;
    private static final long MAX_VERIFY_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int MAX_VERIFY_FILES = 256;
    private static final String STATEFUL = "(p.favorite<>0 OR p.last_opened<>0 OR p.read_status<>0 " +
            "OR p.read_status_changed_at<>0 OR EXISTS (SELECT 1 FROM bookmarks b WHERE b.uri=p.uri))";
    private static final String SELECT = "SELECT p.uri,p.added_at,p.document_size," +
            "p.document_modified,p.content_fingerprint,p.sample_signature,p.page,p.page_count," +
            "p.scroll_ratio,p.last_opened,p.read_status,p.read_status_changed_at,p.favorite " +
            "FROM progress p WHERE NOT EXISTS (SELECT 1 FROM image_folders f WHERE f.uri=p.uri) ";

    private static final String ALL_CANDIDATES = SELECT + " ORDER BY p.uri";

    private final LibraryDatabase database;
    private final Verifier verifier;

    public ReadingStateBackupStore(Context context, LibraryDatabase database) {
        this(database, (id, cancellation) -> {
            Uri uri = Uri.parse(id.uri());
            if (!"content".equals(uri.getScheme())) return "";
            var resolver = context.getContentResolver();
            DocumentInfo before = DocumentInfo.describe(resolver, uri);
            if (!sameSource(id, before)) return "";
            var calculated = ContentFingerprint.verifyBackupFile(
                    resolver, uri, id.size(), cancellation);
            DocumentInfo after = DocumentInfo.describe(resolver, uri);
            if (!sameSource(id, after) || before.modified != after.modified) return "";
            if (ReadingStateBackup.isFullDigest(id.full())) {
                return id.full().equals(calculated.full()) ? calculated.full() : "";
            }
            return ReadingStateBackup.isFullDigest(id.sample()) &&
                    id.sample().equals(calculated.sample()) ? calculated.full() : "";
        });
    }

    /** Test seam for the live file reader; the production transaction is the same. */
    ReadingStateBackupStore(LibraryDatabase database, Verifier verifier) {
        this.database = database;
        this.verifier = verifier;
    }

    interface Verifier {
        String digest(Identity identity, CancellationSignal cancellation) throws IOException;
    }

    record Identity(String uri, long addedAt, long size, long modified, String full, String sample) {}

    private record Book(Identity id, int page, int pageCount, float scrollRatio,
                        long lastOpened, boolean read, long statusAt, boolean favorite) {
        Title title(String digest, List<Bookmark> bookmarks) {
            return new Title(digest, new Position(page, scrollRatio, lastOpened),
                    new ReadStatus(read, statusAt), favorite, bookmarks);
        }
    }

    /** Write only to an empty regular file, without asking the provider to truncate it. */
    public void writeExport(Context context, Uri uri, Export export, CancellationSignal cancellation)
            throws IOException {
        if (isLibraryDocument(uri.toString())) {
            throw new IOException("Backup destination is a registered comic.");
        }
        try (var descriptor = context.getContentResolver()
                .openFileDescriptor(uri, "rw", cancellation)) {
            if (descriptor == null || descriptor.getStatSize() != 0 ||
                    isLibraryDocument(uri.toString())) {
                throw new IOException("Choose a new, empty backup file.");
            }
            try (var output = new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)) {
                ReadingStateBackupJson.write(output, export.backup());
            }
        }
    }

    public record Export(ReadingStateBackup backup, long skippedTitles,
                         long skippedImageFolders, long skippedSeries) {}

    public record Restore(int matched, int changed, int positionsChanged) {}

    private record Match(Book book, Title imported) {}

    /** Immutable confirmation token: application URIs are never serialized to the backup. */
    public static final class Preview {
        private final List<Match> matches;
        private final int unmatched;
        private final int ambiguous;
        private final int skippedPages;
        private final byte[] candidateStamp;

        private Preview(List<Match> matches, int unmatched, int ambiguous, int skippedPages,
                        byte[] candidateStamp) {
            this.matches = Collections.unmodifiableList(new ArrayList<>(matches));
            this.unmatched = unmatched;
            this.ambiguous = ambiguous;
            this.skippedPages = skippedPages;
            this.candidateStamp = candidateStamp;
        }

        public int matched() { return matches.size(); }
        public int unmatched() { return unmatched; }
        public int ambiguous() { return ambiguous; }
        public int skippedPages() { return skippedPages; }
    }

    public static final class LibraryChangedException extends IOException {
        private static final long serialVersionUID = 1L;
        LibraryChangedException() { super("Reading-state restore needs a fresh library preview."); }
    }

    public Export snapshot(CancellationSignal cancellation) {
        SQLiteDatabase db = database.getReadableDatabase();
        long stateful = count(db, "SELECT COUNT(*) FROM progress p WHERE " + STATEFUL);
        long folders = count(db, "SELECT COUNT(*) FROM progress p JOIN image_folders f " +
                "ON f.uri=p.uri WHERE " + STATEFUL);
        long series = count(db, "SELECT COUNT(*) FROM series WHERE favorite<>0");
        Map<String, Title> included = new LinkedHashMap<>();
        Set<String> verifiedDigests = new HashSet<>();
        Budget budget = new Budget();
        int remainingBookmarks = ReadingStateBackup.MAX_BOOKMARKS;
        // Drop the database cursor before calling a potentially slow document provider.
        List<Book> candidates = new ArrayList<>();
        try (Cursor cursor = db.rawQuery(SELECT + " AND " + STATEFUL +
                " ORDER BY last_opened DESC,p.uri LIMIT " + ReadingStateBackup.MAX_TITLES, null)) {
            while (cursor.moveToNext()) {
                cancellation.throwIfCanceled();
                candidates.add(fromCursor(cursor));
            }
        }
        for (Book book : candidates) {
            cancellation.throwIfCanceled();
            // A prefix alone cannot tie historical reading state to the current comic bytes.
            if (!ReadingStateBackup.isFullDigest(book.id().full())) continue;
            String digest = verified(book.id(), budget, cancellation);
            if (digest.isEmpty()) continue;
            if (!verifiedDigests.add(digest)) {
                Title existing = included.remove(digest);
                if (existing != null) remainingBookmarks += existing.bookmarks().size();
                continue;
            }
            if (hasOtherCanonical(db, digest, book.id().uri())) continue;
            try {
                Book latest = get(db, book.id().uri());
                if (latest == null || !book.id().equals(latest.id())) continue;
                List<Bookmark> bookmarks = bookmarks(db, book.id().uri(), remainingBookmarks);
                if (bookmarks == null) continue;
                included.put(digest, latest.title(digest, bookmarks));
                remainingBookmarks -= bookmarks.size();
            } catch (IllegalArgumentException invalidState) {
                // Out-of-format legacy values are reported in the skipped count.
            }
        }
        return new Export(new ReadingStateBackup(new ArrayList<>(included.values())),
                Math.max(0L, stateful - folders - included.size()), folders, series);
    }

    public Preview preview(ReadingStateBackup backup, CancellationSignal cancellation) {
        SQLiteDatabase db = database.getReadableDatabase();
        Map<String, Title> wanted = new LinkedHashMap<>();
        for (Title title : backup.titles()) wanted.put(title.sha256(), title);
        // Keep only already-recorded requested digests and at most one bounded batch of unknowns.
        // Match known rows first so unrelated books cannot exhaust their verification budget.
        Map<String, Book> known = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        List<Book> unknown = new ArrayList<>();
        Map<Long, Integer> unresolvedSizes = new HashMap<>();
        CandidateStamp stamp = new CandidateStamp();
        if (!wanted.isEmpty()) {
            try (Cursor cursor = db.rawQuery(ALL_CANDIDATES, null)) {
                while (cursor.moveToNext()) {
                    cancellation.throwIfCanceled();
                    Book book = fromCursor(cursor);
                    Identity id = book.id();
                    stamp.add(id);
                    if (wanted.containsKey(id.full())) {
                        if (known.putIfAbsent(id.full(), book) != null) ambiguous.add(id.full());
                    } else if (id.full().isEmpty() && id.size() > 0) {
                        unresolvedSizes.merge(id.size(), 1, Integer::sum);
                        if (canVerify(id) && unknown.size() < MAX_VERIFY_FILES) unknown.add(book);
                    }
                }
            }
        }

        Budget budget = new Budget();
        Map<String, Book> found = new HashMap<>();
        for (String digest : wanted.keySet()) {
            Book book = known.get(digest);
            if (book != null && !ambiguous.contains(digest) &&
                    digest.equals(verified(book.id(), budget, cancellation))) {
                found.put(digest, book);
            }
        }
        for (Book book : unknown) {
            String digest = verified(book.id(), budget, cancellation);
            if (digest.isEmpty()) continue;
            unresolvedSizes.computeIfPresent(book.id().size(), (size, count) -> count - 1);
            if (!wanted.containsKey(digest)) continue;
            // Another recorded canonical identity is ambiguity even if currently unreadable.
            if (known.containsKey(digest) || found.putIfAbsent(digest, book) != null) {
                ambiguous.add(digest);
            }
        }
        List<Match> matches = new ArrayList<>();
        int skippedPages = 0;
        for (Title title : backup.titles()) {
            Book book = found.get(title.sha256());
            if (book == null || ambiguous.contains(title.sha256()) ||
                    unresolvedSizes.getOrDefault(book.id().size(), 0) > 0) continue;
            matches.add(new Match(book, title));
            var merge = merge(title, book);
            skippedPages += merge.skippedPositions() + merge.skippedBookmarks();
        }
        return new Preview(matches, wanted.size() - matches.size() - ambiguous.size(),
                ambiguous.size(), skippedPages, stamp.finish());
    }

    /** Reverify selected files off-main, then merge the immutable preview all-or-nothing. */
    public Restore restore(Preview preview, CancellationSignal cancellation) throws IOException {
        cancellation.throwIfCanceled();
        if (preview.matches.isEmpty()) return new Restore(0, 0, 0);
        List<Title> confirmed = new ArrayList<>();
        for (Match match : preview.matches) confirmed.add(match.imported());
        // Re-run the exact match, including ambiguity checks, after the confirmation dialog.
        // Do not admit titles that were not in the displayed preview.
        Preview rechecked = preview(new ReadingStateBackup(confirmed), cancellation);
        if (!rechecked.matches.equals(preview.matches)) {
            throw new LibraryChangedException();
        }
        SQLiteDatabase db = database.getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            // The verification cursor was read before hashing. Recheck its entire candidate roster
            // under the write lock, including possible matches lacking a recorded full hash.
            CandidateStamp current = new CandidateStamp();
            try (Cursor cursor = db.rawQuery(ALL_CANDIDATES, null)) {
                while (cursor.moveToNext()) {
                    cancellation.throwIfCanceled();
                    current.add(identityFromCursor(cursor));
                }
            }
            if (!Arrays.equals(rechecked.candidateStamp, current.finish())) {
                throw new LibraryChangedException();
            }
            int changed = 0;
            int positions = 0;
            for (Match match : preview.matches) {
                cancellation.throwIfCanceled();
                Book book = get(db, match.book().id().uri());
                if (!match.book().equals(book)) throw new LibraryChangedException();
                int applied = apply(db, match.imported(), book);
                if (applied > 0) changed++;
                if (applied == 2) positions++;
            }
            cancellation.throwIfCanceled();
            db.setTransactionSuccessful();
            return new Restore(preview.matched(), changed, positions);
        } finally {
            db.endTransaction();
        }
    }

    private static boolean hasOtherCanonical(SQLiteDatabase db, String digest, String uri) {
        try (Cursor cursor = db.rawQuery(SELECT +
                " AND p.content_fingerprint=? AND p.uri<>? LIMIT 1", new String[]{digest, uri})) {
            return cursor.moveToFirst();
        }
    }

    /** A provider must not return an existing comic as the destination of Create Document. */
    public boolean isLibraryDocument(String uri) {
        Uri destination = Uri.parse(uri);
        String destinationId = documentId(destination);
        try (Cursor cursor = database.getReadableDatabase().rawQuery(
                "SELECT uri FROM progress UNION ALL SELECT document_uri FROM manual_sources " +
                        "UNION ALL SELECT document_uri FROM scanned_files " +
                        "UNION ALL SELECT a.entry_name FROM archive_pages a " +
                        "JOIN image_folders f ON f.uri=a.uri " +
                        "UNION ALL SELECT page_identity FROM image_folder_bookmarks", null)) {
            while (cursor.moveToNext()) {
                String source = cursor.getString(0);
                if (uri.equals(source)) return true;
                Uri sourceUri = Uri.parse(source);
                if (destinationId != null && destination.getAuthority().equals(sourceUri.getAuthority())
                        && destinationId.equals(documentId(sourceUri))) return true;
            }
            return false;
        }
    }

    private static String documentId(Uri uri) {
        if (!"content".equals(uri.getScheme()) || uri.getAuthority() == null) return null;
        try {
            return DocumentsContract.getDocumentId(uri);
        } catch (IllegalArgumentException notDocument) {
            return null;
        }
    }

    /** 0: unchanged; 1: non-position state changed; 2: position updated. */
    private static int apply(SQLiteDatabase db, Title imported, Book book) {
        var merge = merge(imported, book);
        String uri = book.id().uri();
        ContentValues update = new ContentValues();
        if (merge.position() != null) {
            update.put("page", merge.position().page());
            update.put("scroll_ratio", merge.position().scrollRatio());
            update.put("last_opened", merge.position().lastOpened());
        }
        if (merge.readStatus() != null) {
            update.put("read_status", merge.readStatus().read() ? 1 : 0);
            update.put("read_status_changed_at", merge.readStatus().changedAt());
        }
        if (merge.setFavorite()) update.put("favorite", 1);
        if (update.size() > 0) db.update("progress", update, "uri=?", new String[]{uri});
        boolean changed = update.size() > 0;
        for (Bookmark bookmark : merge.bookmarks()) {
            ContentValues values = new ContentValues();
            values.put("uri", uri);
            values.put("page", bookmark.page());
            values.put("created", bookmark.created());
            if (db.insertWithOnConflict("bookmarks", null, values,
                    SQLiteDatabase.CONFLICT_IGNORE) != -1) changed = true;
        }
        return merge.position() != null ? 2 : changed ? 1 : 0;
    }

    private static ReadingStateBackup.Merge merge(Title imported, Book book) {
        return ReadingStateBackup.merge(imported, book.lastOpened(),
                new ReadStatus(book.read(), book.statusAt()), book.favorite(), book.pageCount());
    }

    private static Book get(SQLiteDatabase db, String uri) {
        try (Cursor cursor = db.rawQuery(SELECT + " AND p.uri=?", new String[]{uri})) {
            return cursor.moveToFirst() ? fromCursor(cursor) : null;
        }
    }

    private static Identity identityFromCursor(Cursor cursor) {
        return new Identity(cursor.getString(0), cursor.getLong(1), cursor.getLong(2),
                cursor.getLong(3), cursor.getString(4), cursor.getString(5));
    }

    private static Book fromCursor(Cursor cursor) {
        return new Book(identityFromCursor(cursor), cursor.getInt(6), cursor.getInt(7), cursor.getFloat(8), cursor.getLong(9),
                cursor.getInt(10) != 0, cursor.getLong(11), cursor.getInt(12) != 0);
    }

    private static List<Bookmark> bookmarks(SQLiteDatabase db, String uri, int maximum) {
        List<Bookmark> bookmarks = new ArrayList<>();
        try (Cursor cursor = db.query("bookmarks", new String[]{"page", "created"},
                "uri=?", new String[]{uri}, null, null, "page ASC", Integer.toString(maximum + 1))) {
            while (cursor.moveToNext()) {
                if (bookmarks.size() == maximum) return null;
                bookmarks.add(new Bookmark(cursor.getInt(0), cursor.getLong(1)));
            }
        }
        return bookmarks;
    }

    private static long count(SQLiteDatabase db, String sql) {
        try (Cursor cursor = db.rawQuery(sql, null)) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0L;
        }
    }

    private static boolean sameSource(Identity id, DocumentInfo info) {
        return id.size() == info.size && (id.modified() <= 0 || id.modified() == info.modified);
    }

    private static boolean canVerify(Identity id) {
        return id.size() > 0 && id.size() <= MAX_FILE_BYTES &&
                (ReadingStateBackup.isFullDigest(id.full()) ||
                        ReadingStateBackup.isFullDigest(id.sample()));
    }

    private String verified(Identity id, Budget budget, CancellationSignal cancellation) {
        cancellation.throwIfCanceled();
        if (!canVerify(id) || !budget.reserve(id.size())) return "";
        try {
            String digest = verifier.digest(id, cancellation);
            cancellation.throwIfCanceled();
            if (!ReadingStateBackup.isFullDigest(digest)) return "";
            return id.full().isEmpty() || id.full().equals(digest) ? digest : "";
        } catch (IOException | SecurityException unavailable) {
            cancellation.throwIfCanceled();
            return "";
        }
    }

    /** Stream length-delimited candidate identities without retaining a second library in memory. */
    private static final class CandidateStamp {
        private final MessageDigest digest;
        private final ByteBuffer number = ByteBuffer.allocate(Long.BYTES);

        CandidateStamp() {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
        }

        void add(Identity id) {
            addText(id.uri());
            addNumber(id.addedAt());
            addNumber(id.size());
            addNumber(id.modified());
            addText(id.full());
            addText(id.sample());
        }

        private void addNumber(long value) {
            number.putLong(0, value);
            digest.update(number.array());
        }

        private void addText(String value) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            addNumber(bytes.length);
            digest.update(bytes);
        }

        byte[] finish() { return digest.digest(); }
    }

    private static final class Budget {
        private long bytes = MAX_VERIFY_BYTES;
        private int files = MAX_VERIFY_FILES;

        boolean reserve(long size) {
            if (files == 0 || size > bytes) return false;
            files--;
            bytes -= size;
            return true;
        }
    }
}
