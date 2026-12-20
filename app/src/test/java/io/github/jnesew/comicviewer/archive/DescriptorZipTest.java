package io.github.jnesew.comicviewer.archive;

import io.github.jnesew.comicviewer.util.InputLimits;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class DescriptorZipTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private static DescriptorZip direct(byte[] data) throws IOException {
        return new DescriptorZip((pos, b, off, len) -> {
            assertTrue(pos >= 0 && pos + len <= data.length);
            int n = Math.min(len, 137); // providers can short-read every request
            System.arraycopy(data, (int) pos, b, off, n);
            return n;
        }, data.length);
    }

    private static void add(ZipOutputStream zip, String name, byte[] bytes, boolean stored)
            throws IOException {
        ZipEntry entry = new ZipEntry(name);
        if (stored) {
            CRC32 crc = new CRC32();
            crc.update(bytes);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(bytes.length);
            entry.setCrc(crc.getValue());
        }
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }

    private static byte[] book(boolean stored, String... names) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String name : names) add(zip, name, new byte[]{1, 2, 3}, stored);
        }
        return out.toByteArray();
    }

    private void compare(byte[] data) throws Exception {
        File file = folder.newFile();
        Files.write(file.toPath(), data);
        try (ArchiveEntries platform = new ArchiveEntries.Platform(new ZipFile(file));
             DescriptorZip direct = direct(data)) {
            var a = ComicArchive.scanCbz(platform, null);
            var b = ComicArchive.scanCbz(direct, null);
            assertEquals(a.pages(), b.pages());
            assertEquals(ComicInfoParser.parseEntry(platform, a.metadata()).title,
                    ComicInfoParser.parseEntry(direct, b.metadata()).title);
            var entries = Collections.list(platform.entries());
            Collections.reverse(entries);
            for (ZipEntry expected : entries) {
                ZipEntry actual = direct.getEntry(expected.getName());
                assertEquals(expected.getSize(), actual.getSize());
                assertEquals(expected.getCompressedSize(), actual.getCompressedSize());
                assertEquals(expected.getCrc(), actual.getCrc());
                try (InputStream p = platform.getInputStream(expected);
                     InputStream d = direct.getInputStream(actual)) {
                    assertArrayEquals(p.readAllBytes(), d.readAllBytes());
                }
            }
        }
    }

    @Test public void mixedEntriesMatchPlatformIncludingMetadataCommentsAndDescriptors() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] image = new byte[150123];
        new Random(7).nextBytes(image);
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.setComment("a".repeat(65535));
            add(zip, "Å 漫画 🦊/10.jpg", image, false);
            add(zip, "Å 漫画 🦊/2.jpg", image, true);
            add(zip, "notes/", new byte[0], false);
            add(zip, "__MACOSX/._test.png", new byte[0], true);
            add(zip, "notes/ComicInfo.xml",
                    "<ComicInfo><Title>Ääni</Title></ComicInfo>".getBytes(StandardCharsets.UTF_8), false);
        }
        compare(out.toByteArray());
    }

    private static ByteBuffer little(byte[] data) {
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int directory(byte[] data) { return little(data).getInt(data.length - 6); }

    @Test public void directoryLimitIncludesCommentsAndRejectsExcessBeforeReading() throws Exception {
        int length = InputLimits.MAX_CBZ_DIRECTORY_BYTES;
        int start = 512 * 34;
        ByteBuffer end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0x06054b50).putInt(0).putShort((short) 512).putShort((short) 512)
                .putInt(length).putInt(start).putShort((short) 0);
        // Generate the directory a record at a time without allocating a 32 MiB fixture.
        byte[] record = new byte[65536];
        little(record).putInt(0x02014b50).putShort(28, (short) 4).putShort(32, (short) (65536 - 50));
        DescriptorZip.Reader reader = (pos, b, off, len) -> {
            if (pos == start + end.getInt(12)) {
                System.arraycopy(end.array(), 0, b, off, len);
                return len;
            }
            assertEquals(length, end.getInt(12));
            int index = (int) (pos - start) / record.length;
            int offset = (int) (pos - start) % record.length;
            little(record).putInt(42, index * 34);
            byte[] name = Integer.toString(1000 + index).getBytes(StandardCharsets.UTF_8);
            System.arraycopy(name, 0, record, 46, name.length);
            int count = Math.min(len, record.length - offset);
            System.arraycopy(record, offset, b, off, count);
            return count;
        };
        try (DescriptorZip zip = new DescriptorZip(reader, start + length + end.capacity())) {
            assertEquals(512, Collections.list(zip.entries()).size());
        }
        end.putInt(12, length + 1);
        assertEquals(InputLimits.Reason.METADATA_BYTES, assertThrows(InputLimits.LimitExceededException.class,
                () -> new DescriptorZip(reader, start + length + 1 + end.capacity())).reason);
    }

    @Test public void limitsCompressedWorkEvenForTinyOptionalMetadata() throws Exception {
        byte[] original = book(false, "ComicInfo.xml");
        int dir = directory(original);
        int padding = 2 << 20;
        byte[] data = new byte[original.length + padding];
        System.arraycopy(original, 0, data, 0, dir - 16);
        System.arraycopy(original, dir - 16, data, dir - 16 + padding, original.length - dir + 16);
        dir += padding;
        int compressed = little(data).getInt(dir + 20) + padding;
        little(data).putInt(data.length - 6, dir).putInt(dir + 20, compressed).putInt(dir - 8, compressed);
        try (DescriptorZip zip = direct(data)) {
            ZipEntry metadata = ComicArchive.scanCbz(zip, null).metadata();
            assertThrows(IOException.class, () -> zip.getInputStream(metadata));
            assertSame(io.github.jnesew.comicviewer.model.ComicMetadata.EMPTY,
                    ComicInfoParser.parseEntry(zip, metadata));
        }
    }

    @Test public void tinyProviderReadsAreBoundedButSingleByteConsumersStillWork() throws Exception {
        byte[] data = book(true, "a".repeat(4096) + ".jpg");
        int[] calls = {0};
        assertThrows(IOException.class, () -> new DescriptorZip((pos, b, off, len) -> {
            assertTrue(++calls[0] < 128);
            b[off] = data[(int) pos];
            return 1;
        }, data.length));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            add(zip, "1.jpg", new byte[1024], true);
        }
        try (DescriptorZip zip = direct(out.toByteArray());
             InputStream in = zip.getInputStream(zip.getEntry("1.jpg"))) {
            for (int i = 0; i < 1024; i++) assertEquals(0, in.read());
            assertEquals(-1, in.read());
        }
    }

    private static final class ChangingReader implements DescriptorZip.Reader {
        final byte[] data;
        boolean changed;
        ChangingReader(byte[] data) { this.data = data; }
        @Override public int read(long pos, byte[] b, int off, int len) {
            System.arraycopy(data, (int) pos, b, off, len);
            return len;
        }
        @Override public void verifyUnchanged() throws IOException {
            if (changed) throw new IOException("Source changed");
        }
    }

    @Test public void changedSourceInvalidatesProbesAndPreventsAtomicPageReplacement() throws Exception {
        File page = folder.newFile();
        byte[] previous = {42};
        Files.write(page.toPath(), previous);
        for (boolean probe : new boolean[]{true, false}) {
            ChangingReader reader = new ChangingReader(book(false, "1.jpg", "2.jpg"));
            try (DescriptorZip zip = new DescriptorZip(reader, reader.data.length)) {
                assertThrows(IOException.class, () -> {
                    try (InputStream in = zip.getInputStream(zip.getEntry("1.jpg"))) {
                        assertEquals(1, in.read());
                        reader.changed = true;
                        if (!probe) InputLimits.copyAtomically(in, page, InputLimits.MAX_PAGE_BYTES,
                                InputLimits.Reason.PAGE_BYTES, "replace", "finish");
                    }
                });
                assertArrayEquals(previous, Files.readAllBytes(page.toPath()));
                assertFalse(new File(page.getPath() + ".partial").exists());
                reader.changed = false;
                assertThrows(IOException.class, () -> zip.getInputStream(zip.getEntry("2.jpg")));
            }
        }
    }

    @Test public void zip64EndAndEntryOffsetsMatchPlatform() throws Exception {
        byte[] data = book(true, "1.jpg");
        int start = directory(data);
        int end = data.length - 22;
        byte[] wide = new byte[data.length + 28 + 56 + 20];
        ByteBuffer b = little(wide);
        b.put(data, 0, end);
        b.putInt(start + 24, -1).putInt(start + 20, -1).putInt(start + 42, -1);
        b.putShort(start + 30, (short) 28);
        b.putShort((short) 1).putShort((short) 24).putLong(3).putLong(3).putLong(0);
        int record = b.position();
        b.putInt(0x06064b50).putLong(44).putShort((short) 45).putShort((short) 45)
                .putLong(0).putLong(1).putLong(1).putLong(record - start).putLong(start);
        b.putInt(0x07064b50).putInt(0).putLong(record).putInt(1);
        b.putInt(0x06054b50).putInt(0).putInt(-1).putInt(-1).putInt(-1).putShort((short) 0);
        compare(wide);
        b.putLong(record + 48, Long.MAX_VALUE);
        assertThrows(IOException.class, () -> direct(wide));
    }

    @Test public void lastEntryAtDocumentLimitUsesUnsignedOffsets() throws Exception {
        byte[] data = book(true, "1.png");
        long prefix = InputLimits.MAX_DOCUMENT_BYTES - data.length;
        int dir = directory(data);
        little(data).putInt(data.length - 6, (int) (dir + prefix)).putInt(dir + 42, (int) prefix);
        DescriptorZip.Reader reader = (pos, b, off, len) -> {
            assertTrue(pos >= prefix);
            System.arraycopy(data, (int) (pos - prefix), b, off, len);
            return len;
        };
        try (DescriptorZip zip = new DescriptorZip(reader, InputLimits.MAX_DOCUMENT_BYTES);
             InputStream in = zip.getInputStream(zip.getEntry("1.png"))) {
            assertArrayEquals(new byte[]{1, 2, 3}, in.readAllBytes());
        }
        assertThrows(InputLimits.LimitExceededException.class,
                () -> new DescriptorZip(reader, InputLimits.MAX_DOCUMENT_BYTES + 1));
    }

    private static void readAll(byte[] data) throws IOException {
        try (DescriptorZip zip = direct(data)) {
            ComicArchive.scanCbz(zip, null);
            for (var entry : Collections.list(zip.entries())) {
                try (InputStream in = zip.getInputStream(entry)) { in.readAllBytes(); }
            }
        }
    }

    @Test public void invalidUtf8DoesNotAliasAnActualReplacementCharacter() throws Exception {
        compare(book(true, "a\ufffd.jpg"));
        byte[] malformed = book(true, "a.jpg");
        malformed[30] = (byte) 0xff;
        malformed[directory(malformed) + 46] = (byte) 0xff;
        assertThrows(IOException.class, () -> direct(malformed));
    }

    @Test public void rejectsTruncationAmbiguityOverlapsAndUnsupportedFlags() throws Exception {
        byte[] good = book(true, "1.jpg", "2.jpg");
        int start = directory(good);
        int second = start + 46 + 5;
        for (int length : new int[]{0, 20, start, good.length - 1}) {
            assertThrows(IOException.class, () -> readAll(Arrays.copyOf(good, length)));
        }
        for (int field : new int[]{start + 8, start + 10, start + 34, start + 42,
                start + 46, second + 46, 6, 8, 14, 18, 22, 26, 28, 30, 35, good.length - 18}) {
            byte[] copy = good.clone();
            copy[field] ^= 1;
            assertThrows("offset " + field, IOException.class, () -> readAll(copy));
        }
        byte[] overlap = good.clone();
        little(overlap).putInt(second + 42, 0);
        assertThrows(IOException.class, () -> direct(overlap));
        byte[] duplicate = good.clone();
        duplicate[second + 46] = '1';
        assertThrows(IOException.class, () -> direct(duplicate));
        for (String name : new String[]{"/pic.png", "a/../pic.png", "../bad", "x\0.png"}) {
            assertThrows(IOException.class, () -> readAll(book(true, name)));
        }
    }

    @Test public void verifiesDeflateLimitsDescriptorsAndCrcOnFullRead() throws Exception {
        byte[] good = book(false, "1.jpg");
        int dir = directory(good);
        for (int field : new int[]{35, dir - 12, dir - 8, dir - 4}) {
            byte[] copy = good.clone();
            copy[field] ^= 2;
            assertThrows(IOException.class, () -> readAll(copy));
        }
        for (int length : new int[]{1, 4}) {
            byte[] wrong = good.clone();
            little(wrong).putInt(dir - 4, length).putInt(dir + 24, length);
            assertThrows(IOException.class, () -> readAll(wrong));
        }
        byte[] corrupt = good.clone();
        little(corrupt).putInt(dir - 12, 0).putInt(dir + 16, 0);
        assertThrows(IOException.class, () -> readAll(corrupt));
        byte[] unsigned = new byte[good.length - 4];
        System.arraycopy(good, 0, unsigned, 0, dir - 16);
        System.arraycopy(good, dir - 12, unsigned, dir - 16, good.length - dir + 12);
        little(unsigned).putInt(unsigned.length - 6, dir - 4);
        compare(unsigned);
    }

    private void bothReject(byte[] data, InputLimits.Reason reason) throws Exception {
        File file = folder.newFile();
        Files.write(file.toPath(), data);
        try (ArchiveEntries platform = new ArchiveEntries.Platform(new ZipFile(file))) {
            assertEquals(reason, assertThrows(InputLimits.LimitExceededException.class,
                    () -> ComicArchive.scanCbz(platform, null)).reason);
        }
        assertEquals(reason, assertThrows(InputLimits.LimitExceededException.class,
                () -> readAll(data)).reason);
    }

    @Test public void limitsApplyToIgnoredEntriesAndPageCountsOnBothPaths() throws Exception {
        bothReject(book(false, "1.jpg", "a".repeat(8193)), InputLimits.Reason.METADATA_TEXT);
        byte[] ratio = book(false, "notes.txt");
        little(ratio).putInt(directory(ratio) + 24, 16 << 20);
        bothReject(ratio, InputLimits.Reason.ARCHIVE_EXPANSION);
        for (boolean pages : new boolean[]{true, false}) {
            String[] names = new String[(pages ? InputLimits.MAX_PAGES : InputLimits.MAX_ARCHIVE_ENTRIES) + 1];
            Arrays.setAll(names, i -> i + (pages ? ".jpg" : ".txt"));
            bothReject(book(true, names), pages ? InputLimits.Reason.PAGE_COUNT : InputLimits.Reason.ENTRY_COUNT);
        }
    }

    @Test public void independentStreamsAndCancellationDoNotDisturbOtherReads() throws Exception {
        try (DescriptorZip zip = direct(book(true, "1.jpg", "2.jpg"));
             InputStream a = zip.getInputStream(zip.getEntry("1.jpg"));
             InputStream b = zip.getInputStream(zip.getEntry("2.jpg"))) {
            assertEquals(1, a.read());
            assertEquals(1, b.read());
            try {
                Thread.currentThread().interrupt();
                assertThrows(InterruptedIOException.class, a::read);
            } finally { Thread.interrupted(); }
            assertEquals(2, b.read());
            assertEquals(2, a.read());
            zip.close();
            assertThrows(IOException.class, b::read);
        }
        assertThrows(IOException.class, () -> new DescriptorZip((p, b, o, l) -> 0, 1000));
    }

    @Test public void cancellationDuringProviderReadDiscardsTheReturnedBytes() throws Exception {
        byte[] data = book(true, "1.jpg");
        try {
            assertThrows(InterruptedIOException.class, () -> new DescriptorZip((pos, b, off, len) -> {
                System.arraycopy(data, (int) pos, b, off, len);
                if (pos == directory(data)) Thread.currentThread().interrupt();
                return len;
            }, data.length));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
    }
}
