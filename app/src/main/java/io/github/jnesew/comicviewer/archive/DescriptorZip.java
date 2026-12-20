package io.github.jnesew.comicviewer.archive;

import io.github.jnesew.comicviewer.util.InputLimits;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;

/**
 * Single-disk ZIP over a borrowed, positioned read handle. All offsets are absolute
 * longs. Only directory metadata is retained. Local headers are checked on demand
 * so opening does not require one provider round trip per page.
 */
final class DescriptorZip implements ArchiveEntries {
    interface Reader {
        int read(long position, byte[] buffer, int offset, int count) throws IOException;
        default void verifyUnchanged() throws IOException { }
    }

    private static final long UINT = 0xffffffffL;
    private static final int MAX_TINY_READS = 64;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Reader reader;
    private volatile boolean closed;
    private volatile IOException invalid;

    private static final class Entry extends ZipEntry {
        final long offset;
        final int flags;
        long end;

        Entry(String name, long offset, int flags) {
            super(name);
            this.offset = offset;
            this.flags = flags;
        }
    }

    private record Directory(long start, long length, int count) { }

    DescriptorZip(Reader reader, long size) throws IOException {
        this.reader = reader;
        InputLimits.validateDocumentSize(size);
        Directory directory = directory(size);
        readDirectory(directory);
        verifySource();
        List<Entry> physical = new ArrayList<>(entries.values());
        physical.sort(Comparator.comparingLong(e -> e.offset));
        long next = directory.start;
        for (int i = physical.size() - 1; i >= 0; i--) {
            Entry entry = physical.get(i);
            entry.end = next;
            require(entry.offset >= 0 && entry.offset <= next - 30 - entry.getCompressedSize());
            next = entry.offset;
        }
    }

    private Directory directory(long size) throws IOException {
        require(size >= 22);
        byte[] tail = bytes(size - 22, 22);
        int i = 0;
        if (u32(tail, 0) != 0x06054b50 || u16(tail, 20) != 0) {
            int length = (int) Math.min(size, 65535 + 22);
            tail = bytes(size - length, length);
            for (i = length - 22; i >= 0; i--) {
                if (u32(tail, i) == 0x06054b50 && i + 22 + u16(tail, i + 20) == length) break;
            }
            require(i >= 0);
        }
        long end = size - tail.length + i;
        require(u32(tail, i + 4) == 0 && u16(tail, i + 8) == u16(tail, i + 10));
        long count = u16(tail, i + 10);
        long length = u32(tail, i + 12);
        long start = u32(tail, i + 16);
        // A ZIP64 end record can also occur in small archives without sentinel fields.
        if (start + length != end || count == 65535 || start == UINT || length == UINT) {
            require(end >= 76);
            byte[] locator = bytes(end - 20, 20);
            require(u32(locator, 0) == 0x07064b50 && u32(locator, 4) == 0 && u32(locator, 16) == 1);
            long record = u64(locator, 8);
            require(record <= end - 76);
            byte[] zip64 = bytes(record, 56);
            require(u32(zip64, 0) == 0x06064b50 && u64(zip64, 4) == end - record - 32);
            require(u64(zip64, 16) == 0 && u64(zip64, 24) == u64(zip64, 32));
            require(count == 65535 || count == u64(zip64, 32));
            require(length == UINT || length == u64(zip64, 40));
            require(start == UINT || start == u64(zip64, 48));
            count = u64(zip64, 32);
            length = u64(zip64, 40);
            start = u64(zip64, 48);
            end = record;
        }
        require(count <= Integer.MAX_VALUE);
        InputLimits.validateArchiveEntryCount((int) count);
        require(start <= end && length == end - start && count * 46 <= length);
        if (length > InputLimits.MAX_CBZ_DIRECTORY_BYTES) {
            throw new InputLimits.LimitExceededException(InputLimits.Reason.METADATA_BYTES,
                    "The ZIP directory exceeds the safety limit.");
        }
        return new Directory(start, length, (int) count);
    }

    private void readDirectory(Directory directory) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(
                new Range(directory.start, directory.length), 64 * 1024));
        byte[] header = new byte[46];
        byte[] scratch = new byte[65535];
        int remaining = InputLimits.MAX_CBZ_NAME_BYTES;
        for (int index = 0; index < directory.count; index++) {
            checkOpen();
            in.readFully(header);
            require(u32(header, 0) == 0x02014b50 && u16(header, 34) == 0);
            int flags = u16(header, 8);
            int method = u16(header, 10);
            require((flags & ~0x080e) == 0 && (method == ZipEntry.STORED || method == ZipEntry.DEFLATED));
            int nameLength = u16(header, 28);
            int extraLength = u16(header, 30);
            remaining -= nameLength;
            require(remaining >= 0 && nameLength > 0);
            in.readFully(scratch, 0, nameLength);
            // Android's UTF-8 String constructor handles common names without a
            // per-entry CharBuffer. Disambiguate real U+FFFD from malformed input.
            String name = new String(scratch, 0, nameLength, StandardCharsets.UTF_8);
            if (name.indexOf('\ufffd') >= 0) {
                StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(scratch, 0, nameLength));
            }
            InputLimits.validateEntryName(name);
            require(!name.startsWith("/") && !name.equals("..") && !name.startsWith("../")
                    && !name.contains("/../") && !name.endsWith("/.."));
            long size = u32(header, 24);
            long compressed = u32(header, 20);
            long offset = u32(header, 42);
            if (extraLength > 0) in.readFully(scratch, 0, extraLength);
            if (size == UINT || compressed == UINT || offset == UINT) {
                int pos = zip64(scratch, extraLength, size, compressed, offset);
                if (size == UINT) { size = u64(scratch, pos); pos += 8; }
                if (compressed == UINT) { compressed = u64(scratch, pos); pos += 8; }
                if (offset == UINT) offset = u64(scratch, pos);
            }
            require(compressed <= directory.start && (method != ZipEntry.STORED || compressed == size));
            Entry entry = new Entry(name, offset, flags);
            entry.setMethod(method);
            entry.setSize(size);
            entry.setCompressedSize(compressed);
            entry.setCrc(u32(header, 16));
            require(entries.put(name, entry) == null);
            int comment = u16(header, 32);
            if (comment > 0) in.readFully(scratch, 0, comment);
        }
        require(in.read() == -1);
    }

    private static int zip64(byte[] extra, int length, long size, long compressed, long offset)
            throws ZipException {
        int required = (size == UINT ? 8 : 0) + (compressed == UINT ? 8 : 0) + (offset == UINT ? 8 : 0);
        for (int i = 0; i + 4 <= length; ) {
            int n = u16(extra, i + 2);
            require(i + 4 + n <= length);
            if (u16(extra, i) == 1) {
                require(n >= required);
                return i + 4;
            }
            i += 4 + n;
        }
        throw new ZipException("Missing ZIP64 field");
    }

    @Override public Enumeration<? extends ZipEntry> entries() {
        return Collections.enumeration(entries.values());
    }

    @Override public ZipEntry getEntry(String name) { return entries.get(name); }

    @Override public InputStream getInputStream(ZipEntry request) throws IOException {
        verifySource();
        Entry entry = entries.get(request.getName());
        require(entry != null && request == entry);
        // Empty DEFLATE blocks can consume arbitrary input for very little output.
        // Allow ordinary compression overhead, including for tiny metadata entries.
        require(entry.getCompressedSize() - entry.getSize() <= (entry.getSize() >>> 4) + (1L << 20));
        byte[] name = entry.getName().getBytes(StandardCharsets.UTF_8);
        require(30L + name.length <= entry.end - entry.offset);
        byte[] header = bytes(entry.offset, 30 + name.length);
        require(u32(header, 0) == 0x04034b50 && u16(header, 6) == entry.flags
                && u16(header, 8) == entry.getMethod());
        int nameLength = u16(header, 26);
        int extraLength = u16(header, 28);
        long data = entry.offset + 30 + nameLength + extraLength;
        long end = data + entry.getCompressedSize();
        require(end <= entry.end);
        require(nameLength == name.length);
        for (int i = 0; i < nameLength; i++) require(name[i] == header[30 + i]);
        long size = u32(header, 22);
        long compressed = u32(header, 18);
        boolean wide = size == UINT || compressed == UINT;
        if (wide) {
            byte[] extra = bytes(data - extraLength, extraLength);
            int pos = zip64(extra, extraLength, size, compressed, 0);
            if (size == UINT) { size = u64(extra, pos); pos += 8; }
            if (compressed == UINT) compressed = u64(extra, pos);
        }
        boolean descriptor = (entry.flags & 8) != 0;
        require(size == entry.getSize() || (descriptor && size == 0));
        require(compressed == entry.getCompressedSize() || (descriptor && compressed == 0));
        require(u32(header, 14) == entry.getCrc() || (descriptor && u32(header, 14) == 0));
        if (descriptor) checkDescriptor(entry, end, wide);
        return new CheckedEntryStream(this, new Range(data, entry.getCompressedSize()), entry);
    }

    private void checkDescriptor(Entry entry, long offset, boolean wide) throws IOException {
        int length = wide ? 20 : 12;
        require(entry.end - offset >= length);
        byte[] d = bytes(offset, (int) Math.min(length + 4, entry.end - offset));
        if (matches(d, 0, wide, entry)) return;
        require(d.length == length + 4 && u32(d, 0) == 0x08074b50 && matches(d, 4, wide, entry));
    }

    private static boolean matches(byte[] d, int i, boolean wide, Entry entry) throws ZipException {
        return u32(d, i) == entry.getCrc()
                && (wide ? u64(d, i + 4) : u32(d, i + 4)) == entry.getCompressedSize()
                && (wide ? u64(d, i + 12) : u32(d, i + 8)) == entry.getSize();
    }

    private byte[] bytes(long offset, int length) throws IOException {
        byte[] buffer = new byte[length];
        new DataInputStream(new Range(offset, length)).readFully(buffer);
        return buffer;
    }

    private static int u16(byte[] b, int i) {
        return (b[i] & 255) | ((b[i + 1] & 255) << 8);
    }

    private static long u32(byte[] b, int i) {
        return u16(b, i) | ((long) u16(b, i + 2) << 16);
    }

    private static long u64(byte[] b, int i) throws ZipException {
        long value = u32(b, i) | (u32(b, i + 4) << 32);
        require(value >= 0);
        return value;
    }

    private static void require(boolean valid) throws ZipException {
        if (!valid) throw new ZipException("Invalid or unsupported ZIP structure");
    }

    @Override public void close() { closed = true; }

    void finishPartialRead() throws IOException {
        if (!closed) verifySource();
    }

    void verifySource() throws IOException {
        checkOpen();
        try {
            reader.verifyUnchanged();
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException changed) {
            invalid = changed;
            throw changed;
        }
        checkOpen();
    }

    void checkOpen() throws IOException {
        if (closed) throw new IOException("Archive closed");
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        IOException failure = invalid;
        if (failure != null) throw new IOException(failure.getMessage(), failure);
    }

    /** Independent cursors for concurrent indexing, preview and visible reads. */
    private final class Range extends InputStream {
        private long position;
        private long remaining;
        private int tinyReads;

        Range(long position, long length) {
            this.position = position;
            remaining = length;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            checkOpen();
            if (len == 0) return 0;
            if (remaining == 0) return -1;
            int request = (int) Math.min(remaining, len);
            int n = reader.read(position, b, off, request);
            checkOpen();
            if (n <= 0 || n > request) throw new ZipException("Short archive read");
            // Count only provider-shortened reads, never small requests by the caller.
            if (n < request && n < 128 && ++tinyReads > MAX_TINY_READS) {
                invalid = new IOException("Too little progress reading the archive.");
                throw invalid;
            }
            position += n;
            remaining -= n;
            return n;
        }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            return read(b, 0, 1) < 0 ? -1 : b[0] & 255;
        }
    }
}
