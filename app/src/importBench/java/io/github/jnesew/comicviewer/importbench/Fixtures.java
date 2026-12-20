package io.github.jnesew.comicviewer.importbench;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import io.github.jnesew.comicviewer.model.PageInfo;
import io.github.jnesew.comicviewer.util.InputLimits;

import static io.github.jnesew.comicviewer.importbench.ImportPlan.Content;
import static io.github.jnesew.comicviewer.importbench.ImportPlan.Work;

/** Stored entries keep the lengths and the collision prefix independent of the issue number. */
final class Fixtures {
    private static final byte[] BLOCK = new byte[64 * 1024];

    // Benchmark files must fit without requesting eviction of the device's other caches.
    static boolean hasSpace(File directory, long bytes) {
        return directory.getUsableSpace() >= bytes;
    }

    static List<File> prepare(File directory, Work work, BooleanSupplier cancelled) throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Fixture directory");
        if (!hasSpace(directory, work.bytes() + (128L << 20))) throw new IOException("Low storage");
        List<File> files = new ArrayList<>();
        byte[] cover = page(540, 810);
        byte[] portrait = page(180, 280);
        byte[] strip = page(128, 990);
        for (int i = 0; i < work.books(); i++) {
            check(cancelled);
            File file = new File(directory, i + ".cbz");
            int issue = work.content() == Content.COPIES ? 0 : i;
            write(file, work, issue, cover, portrait, strip, 0, cancelled);
            if (work.bytes() > 0) {
                write(file, work, issue, cover, portrait, strip, work.bytes() - file.length(), cancelled);
                if (file.length() != work.bytes()) throw new IOException("Wrong archive length");
            }
            files.add(file);
        }
        return files;
    }

    static void write(File file, Work work, int issue, byte[] cover, byte[] portrait,
                      byte[] strip, long padding, BooleanSupplier cancelled) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(file)))) {
            if (work.content() == Content.COMMON_PREFIX) zeros(zip, 256 * 1024, cancelled);
            String xml = String.format(Locale.ROOT,
                    "<ComicInfo><Series>Set %03d</Series><Number>%03d</Number></ComicInfo>", issue / 5, issue);
            entry(zip, "ComicInfo.xml", xml.getBytes(StandardCharsets.UTF_8));
            if (work.content() == Content.UNIQUE_PREFIX) zeros(zip, 256 * 1024, cancelled);
            for (int i = 0; i < work.pages(); i++) {
                check(cancelled);
                byte[] image = i == 0 ? cover : i % 3 == 0 ? strip : portrait;
                if (work.content() == Content.BROKEN && i == work.pages() - 1) image = new byte[]{1, 2, 3};
                entry(zip, i + ".jpg", image);
            }
            if (work.bytes() > 0) zeros(zip, padding, cancelled);
            int written = work.pages() + (Work.hasPadding(work.content()) ? 2 : 1);
            for (int i = written; i < work.entries(); i++) {
                check(cancelled);
                entry(zip, i + ".txt", new byte[0]);
            }
        }
    }

    private static void check(BooleanSupplier cancelled) throws InterruptedIOException {
        if (cancelled.getAsBoolean()) throw new InterruptedIOException();
    }

    private static void zeros(ZipOutputStream zip, long count, BooleanSupplier cancelled) throws IOException {
        CRC32 crc = new CRC32();
        for (int pass = 0; pass < 2; pass++) {
            if (pass == 1) start(zip, "padding.bin", count, crc.getValue());
            for (long left = count; left > 0; left -= BLOCK.length) {
                check(cancelled);
                int n = (int) Math.min(left, BLOCK.length);
                if (pass == 0) crc.update(BLOCK, 0, n);
                else zip.write(BLOCK, 0, n);
            }
        }
        zip.closeEntry();
    }

    static void entry(ZipOutputStream zip, String name, byte[] data) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(data);
        start(zip, name, data.length, crc.getValue());
        zip.write(data);
        zip.closeEntry();
    }

    private static void start(ZipOutputStream zip, String name, long size, long crc) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(1700000000000L);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(size);
        entry.setCrc(crc);
        zip.putNextEntry(entry);
    }

    static final String LIMIT_BOOK = "limit.cbz";
    static final long REQUIRED_FREE = (8L << 30) + (512L << 20);

    /** One actual 4 GiB file. Spread padding across the JPEGs so the last two
     * pages exercise offsets above 2 GiB and normal extraction and decoding. */
    static void limitBook(File file, List<PageInfo> pages,
                          byte[] jpeg, BooleanSupplier cancelled) throws IOException {
        if (!hasSpace(file.getParentFile(), REQUIRED_FREE)) throw new IOException("Low storage");
        // Stored entries, ASCII fixture names, two headers per page, no ZIP comment.
        long payload = InputLimits.MAX_DOCUMENT_BYTES - 22;
        for (var page : pages) payload -= 76 + 2L * page.name.length();
        int length = (int) (payload / pages.size());
        byte[] small = paddedJpeg(jpeg, length);
        byte[] large = paddedJpeg(jpeg, length + 1);
        try (ZipOutputStream zip = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(file), 256 * 1024))) {
            for (int i = 0; i < pages.size(); i++) {
                check(cancelled);
                entry(zip, pages.get(i).name, i < payload % pages.size() ? large : small);
            }
        }
    }

    private static byte[] paddedJpeg(byte[] jpeg, int length) throws IOException {
        byte[] result = new byte[length];
        result[0] = jpeg[0];
        result[1] = jpeg[1];
        int pos = 2;
        // Four legal JPEG comment segments. Keep the original compressed raster intact.
        for (int left = 4; left > 0; left--) {
            int segment = (length - jpeg.length - (pos - 2)) / left;
            if (segment < 4 || segment > 65537) throw new IOException("Invalid fixture size");
            result[pos] = (byte) 0xff;
            result[pos + 1] = (byte) 0xfe;
            result[pos + 2] = (byte) ((segment - 2) >>> 8);
            result[pos + 3] = (byte) (segment - 2);
            pos += segment;
        }
        System.arraycopy(jpeg, 2, result, pos, jpeg.length - 2);
        return result;
    }

    static byte[] page(int width, int height) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(0xff143650);
            Paint paint = new Paint();
            paint.setColor(0xff8adac4);
            canvas.drawCircle(width * .55f, height * .38f, width * .32f, paint);
            paint.setColor(0xffffb16d);
            canvas.drawRect(0, height * .7f, width * .8f, height * .74f, paint);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) throw new IOException("JPEG");
            return out.toByteArray();
        } finally { bitmap.recycle(); }
    }
}
