package io.github.jnesew.comicviewer.data;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** A real, test-APK-only provider with opaque IDs and controllable source failures. */
public final class FixtureDocumentsProvider extends DocumentsProvider {
    static String authority(String targetPackage) { return targetPackage + ".test.documents"; }
    private static final String[] COLUMNS = { Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS };
    private volatile boolean denyA, partialA, hideA, distinct, blockA;
    private volatile boolean loadingA, listingErrorA, changedA, failOpenA;
    private volatile boolean changedManual, modifiedManual, failManual, brokenManual, prefixManual;
    private volatile boolean largeManual, resizedManual;
    private volatile int blockManualOpen, blockManualRetry, failManualOpen;
    private CountDownLatch manualRelease, retryRelease;
    private int aListings;
    private int manualOpens;

    @Override public boolean onCreate() { return true; }

    @Override public synchronized Bundle call(String method, String arg, Bundle options) {
        if ("fixture-reset".equals(method)) {
            denyA = partialA = hideA = distinct = blockA = false;
            loadingA = listingErrorA = changedA = failOpenA = false;
            changedManual = modifiedManual = failManual = brokenManual = prefixManual = false;
            largeManual = resizedManual = false;
            aListings = manualOpens = blockManualOpen = blockManualRetry = failManualOpen = 0;
            manualRelease = new CountDownLatch(1);
            retryRelease = new CountDownLatch(1);
            try {
                java.nio.file.Files.write(file("backup.json").toPath(), new byte[0]);
                archive("same.cbz", Color.RED, 3, false, false);
                archive("different.cbz", Color.BLUE, 3, false, false);
                archive("replacement.cbz", Color.BLUE, 2, false, false);
                archive("bad-page.cbz", Color.BLUE, 3, false, true);
                archive("same-prefix-old.cbz", Color.RED, 3, true, false);
                archive("same-prefix-new.cbz", Color.BLUE, 2, true, false);
                archive("same-prefix-resized.cbz", Color.BLUE, 3, true, false, 128, 80);
            }
            catch (IOException error) { throw new IllegalStateException(error); }
        } else if ("fixture-options".equals(method)) {
            denyA = options.getBoolean("denyA"); partialA = options.getBoolean("partialA");
            hideA = options.getBoolean("hideA"); distinct = options.getBoolean("distinct");
            blockA = options.getBoolean("blockA");
            loadingA = options.getBoolean("loadingA"); listingErrorA = options.getBoolean("listingErrorA");
            changedA = options.getBoolean("changedA"); failOpenA = options.getBoolean("failOpenA");
            changedManual = options.getBoolean("changedManual");
            modifiedManual = options.getBoolean("modifiedManual"); failManual = options.getBoolean("failManual");
            brokenManual = options.getBoolean("brokenManual"); prefixManual = options.getBoolean("prefixManual");
            largeManual = options.getBoolean("largeManual");
            resizedManual = options.getBoolean("resizedManual");
            failManualOpen = options.getInt("failManualOpen");
            blockManualOpen = options.getInt("blockManualOpen");
            blockManualRetry = options.getInt("blockManualRetry");
        } else if ("fixture-release-open".equals(method)) {
            manualRelease.countDown();
        } else if ("fixture-release-retry".equals(method)) {
            retryRelease.countDown();
        } else if (!"fixture-stats".equals(method)) {
            return super.call(method, arg, options);
        }
        Bundle result = new Bundle();
        result.putInt("aListings", aListings); result.putInt("manualOpens", manualOpens);
        return result;
    }

    private void archive(String name, int color, int count, boolean padPrefix, boolean badLastPage)
            throws IOException {
        archive(name, color, count, padPrefix, badLastPage, 80, 120);
    }

    private void archive(String name, int color, int count, boolean padPrefix, boolean badLastPage,
            int width, int height) throws IOException {
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        image.eraseColor(color);
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file(name)))) {
            if (padPrefix) {
                byte[] prefix = new byte[300 * 1024];
                CRC32 crc = new CRC32();
                crc.update(prefix);
                ZipEntry padding = new ZipEntry("padding.dat");
                padding.setTime(1_000_000L);
                padding.setMethod(ZipEntry.STORED);
                padding.setSize(prefix.length);
                padding.setCrc(crc.getValue());
                zip.putNextEntry(padding);
                zip.write(prefix);
                zip.closeEntry();
            }
            for (int page = 0; page < count; page++) {
                ZipEntry entry = new ZipEntry("page" + page + ".png"); entry.setTime(1_000_000L);
                zip.putNextEntry(entry);
                if (badLastPage && page == count - 1) zip.write(0);
                else image.compress(Bitmap.CompressFormat.PNG, 100, zip);
                zip.closeEntry();
            }
        } finally { image.recycle(); }
    }

    private File file(String name) { return new File(getContext().getCacheDir(), name); }
    private File comic(String id) {
        if (id.equals("m-book")) {
            if (brokenManual) return file("bad-page.cbz");
            if (prefixManual) return file(resizedManual ? "same-prefix-resized.cbz"
                    : changedManual ? "same-prefix-new.cbz" : "same-prefix-old.cbz");
            if (changedManual) return file("replacement.cbz");
        }
        if (changedA && id.equals("a-book")) return file("replacement.cbz");
        return file(distinct && id.startsWith("b") ? "different.cbz" : "same.cbz");
    }
    private void accessible(String id) throws FileNotFoundException {
        if (denyA && id.startsWith("a")) throw new FileNotFoundException("Disconnected fixture A");
    }
    private MatrixCursor cursor(String[] projection) {
        return new MatrixCursor(projection == null ? COLUMNS : projection);
    }
    private void add(MatrixCursor cursor, String id) throws FileNotFoundException {
        accessible(id);
        boolean directory = !id.endsWith("book");
        String name = directory ? (id.endsWith("series") ? "Shared series" : "Root " + id)
                : (changedA && id.equals("a-book") || modifiedManual && id.equals("m-book"))
                        ? "Replacement.cbz" : "Same name.cbz";
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : cursor.getColumnNames()) {
            switch (column) {
                case Document.COLUMN_DOCUMENT_ID: row.add(id); break;
                case Document.COLUMN_DISPLAY_NAME: row.add(name); break;
                case Document.COLUMN_MIME_TYPE:
                    row.add(directory ? Document.MIME_TYPE_DIR : "application/vnd.comicbook+zip"); break;
                case Document.COLUMN_SIZE:
                    row.add(directory ? 0 : id.equals("m-book") && largeManual ? 129L * 1024L * 1024L
                            : id.equals("m-book") && !modifiedManual
                                    ? file(prefixManual ? "same-prefix-old.cbz" : "same.cbz").length()
                                    : comic(id).length()); break;
                case Document.COLUMN_LAST_MODIFIED:
                    row.add(!directory && (changedA && id.equals("a-book") ||
                            modifiedManual && id.equals("m-book")) ? 2000L : 1000L); break;
                case Document.COLUMN_FLAGS: row.add(0); break;
                default: row.add(null);
            }
        }
    }

    @Override public Cursor queryRoots(String[] projection) { return new MatrixCursor(new String[]{"root_id"}); }
    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor cursor = cursor(projection); add(cursor, id); return cursor;
    }
    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sort)
            throws FileNotFoundException {
        accessible(parent);
        if (parent.equals("a-series")) {
            synchronized (this) { aListings++; }
            if (blockA) {
                // Bounded delay lets tests remove a source while its provider call is in flight.
                try { Thread.sleep(500); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
            }
            if (partialA) throw new FileNotFoundException("Partial fixture traversal");
        }
        MatrixCursor cursor = cursor(projection);
        if (parent.equals("a") || parent.equals("b")) add(cursor, parent + "-series");
        else if (parent.equals("a-series") && (loadingA || listingErrorA)) {
            Bundle extras = new Bundle();
            if (loadingA) extras.putBoolean(DocumentsContract.EXTRA_LOADING, true);
            if (listingErrorA) extras.putString(DocumentsContract.EXTRA_ERROR, "Partial fixture listing");
            cursor.setExtras(extras);
        }
        else if (parent.equals("a-series") && !hideA) add(cursor, "a-book");
        else if (parent.equals("b-series")) add(cursor, "b-book");
        return cursor;
    }
    @Override public boolean isChildDocument(String parent, String child) {
        return parent.equals(child) || (parent.equals("a") && (child.equals("a-series") || child.equals("a-book")))
                || (parent.equals("b") && (child.equals("b-series") || child.equals("b-book")))
                || (parent.equals("a-series") && child.equals("a-book"))
                || (parent.equals("b-series") && child.equals("b-book"));
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        accessible(id);
        if (signal != null) signal.throwIfCanceled();
        if ("backup-output".equals(id)) {
            return ParcelFileDescriptor.open(file("backup.json"), ParcelFileDescriptor.parseMode(mode));
        }
        if (!id.endsWith("book")) throw new FileNotFoundException(id);
        File selected = comic(id);
        if (failOpenA && id.equals("a-book") || failManual && id.equals("m-book")) {
            throw new FileNotFoundException("Fixture open failed for " + id);
        }
        CountDownLatch release = null;
        if (id.equals("m-book")) {
            synchronized (this) {
                manualOpens++;
                if (manualOpens == failManualOpen) throw new FileNotFoundException("Fixture read failed");
                if (manualOpens == blockManualOpen) release = manualRelease;
                else if (manualOpens == blockManualRetry) release = retryRelease;
            }
        }
        if (release != null) {
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new FileNotFoundException("Open gate timed out");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new FileNotFoundException("Open gate interrupted");
            }
        }
        return ParcelFileDescriptor.open(selected, ParcelFileDescriptor.MODE_READ_ONLY);
    }
}
