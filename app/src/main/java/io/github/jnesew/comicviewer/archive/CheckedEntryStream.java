package io.github.jnesew.comicviewer.archive;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;

/**
 * Never return more than the declared length. Verify both lengths and CRC on full
 * reads. Bounds-only image probes may close early without inflating the rest.
 */
final class CheckedEntryStream extends InputStream {
    private final DescriptorZip archive;
    private final InputStream source;
    private final ZipEntry entry;
    private final CRC32 crc = new CRC32();
    private final Inflater inflater;
    private final byte[] compressed;
    private final byte[] single = new byte[1];
    private long delivered;
    private boolean closed;
    private boolean finished;
    private boolean padded;

    CheckedEntryStream(DescriptorZip archive, InputStream source, ZipEntry entry) {
        this.archive = archive;
        this.source = source;
        this.entry = entry;
        inflater = entry.getMethod() == ZipEntry.DEFLATED ? new Inflater(true) : null;
        compressed = inflater == null ? null : new byte[16384];
    }

    @Override public int read() throws IOException {
        return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("Entry closed");
        if (off < 0 || len < 0 || off > b.length - len) throw new IndexOutOfBoundsException();
        if (len == 0) return 0;
        if (finished) return -1;
        archive.checkOpen();
        int request = (int) Math.min(len, entry.getSize() - delivered + 1);
        int n = inflater == null ? source.read(b, off, request) : inflate(b, off, request);
        if (n < 0) {
            // Validate before the caller can commit an atomic extraction.
            archive.verifySource();
            if (delivered != entry.getSize() || crc.getValue() != entry.getCrc() ||
                    (inflater != null && inflater.getBytesRead() != entry.getCompressedSize())) {
                throw new ZipException("ZIP entry length or checksum mismatch");
            }
            finished = true;
            return -1;
        }
        delivered += n;
        if (delivered > entry.getSize()) throw new ZipException("ZIP entry exceeds declared size");
        crc.update(b, off, n);
        return n;
    }

    private int inflate(byte[] b, int off, int len) throws IOException {
        while (!inflater.finished()) {
            if (inflater.needsInput()) {
                int n = source.read(compressed);
                if (n < 0) {
                    // Raw Inflater can require a lookahead byte. Never read into
                    // the next entry, or count a consumed pad as valid input.
                    if (padded) throw new ZipException("Truncated DEFLATE data");
                    padded = true;
                    compressed[0] = 0;
                    n = 1;
                }
                inflater.setInput(compressed, 0, n);
            }
            try {
                int n = inflater.inflate(b, off, len);
                if (n > 0) return n;
                if (!inflater.finished() && !inflater.needsInput()) throw new ZipException("Invalid DEFLATE data");
            } catch (DataFormatException badData) {
                throw new ZipException("Invalid DEFLATE data");
            }
        }
        return -1;
    }

    @Override public void close() throws IOException {
        if (closed) return;
        closed = true;
        if (inflater != null) inflater.end();
        source.close();
        if (!finished) archive.finishPartialRead();
    }
}
