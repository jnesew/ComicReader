package io.github.jnesew.comicviewer.importbench;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.jnesew.comicviewer.BuildConfig;
import io.github.jnesew.comicviewer.importbench.ImportPlan.Content;

/** In-process, non-exported provider. Paths are resolved only through the current fixture list. */
public final class FixtureProvider extends ContentProvider {
    static final Uri TREE = DocumentsContract.buildTreeDocumentUri(BuildConfig.APPLICATION_ID + ".fixtures", "root");
    static final class Batch {
        final List<File> files;
        final Content content;
        final AtomicInteger opens = new AtomicInteger();
        final AtomicInteger queries = new AtomicInteger();

        Batch(List<File> files, Content content) {
            this.files = files;
            this.content = content;
        }
    }
    static volatile Batch active;

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        return "root".equals(DocumentsContract.getDocumentId(uri)) ?
                Document.MIME_TYPE_DIR : "application/vnd.comicbook+zip";
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        Batch batch = active;
        if (batch == null || projection == null) return null;
        batch.queries.incrementAndGet();
        MatrixCursor cursor = new MatrixCursor(projection);
        if ("children".equals(uri.getLastPathSegment())) {
            for (int i = 0; i < batch.files.size(); i++) row(batch, cursor, projection, Integer.toString(i));
        } else row(batch, cursor, projection, DocumentsContract.getDocumentId(uri));
        return cursor;
    }

    private static void row(Batch batch, MatrixCursor cursor, String[] projection, String id) {
        boolean root = "root".equals(id);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : projection) {
            row.add(switch (column) {
                case Document.COLUMN_DOCUMENT_ID -> id;
                case Document.COLUMN_DISPLAY_NAME -> root ? "Fixtures" : "Issue " + id + ".cbz";
                case Document.COLUMN_MIME_TYPE -> root ? Document.MIME_TYPE_DIR : "application/vnd.comicbook+zip";
                case Document.COLUMN_LAST_MODIFIED -> 1700000000000L;
                case Document.COLUMN_SIZE -> root || batch.content == Content.UNKNOWN_SIZE ?
                        null : batch.files.get(Integer.parseInt(id)).length();
                default -> null;
            });
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Batch batch = active;
        if (batch == null || !"r".equals(mode)) throw new FileNotFoundException();
        File file;
        try { file = batch.files.get(Integer.parseInt(DocumentsContract.getDocumentId(uri))); }
        catch (RuntimeException invalid) { throw new FileNotFoundException(); }
        batch.opens.incrementAndGet();
        if (batch.content == Content.PIPE) {
            return openPipeHelper(uri, getType(uri), null, file, (output, ignored, mime, options, source) -> {
                try (var stream = new ParcelFileDescriptor.AutoCloseOutputStream(output)) {
                    Files.copy(source.toPath(), stream);
                } catch (IOException closed) {
                    // A header or sample reader can close the pipe early.
                }
            });
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
        throw new UnsupportedOperationException();
    }
}
