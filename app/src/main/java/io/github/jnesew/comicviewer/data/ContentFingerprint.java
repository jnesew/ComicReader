package io.github.jnesew.comicviewer.data;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.CancellationSignal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

import io.github.jnesew.comicviewer.util.InputLimits;

/** Two-stage duplicate check: cheap prefix sampling, then full hashing only on a collision. */
public final class ContentFingerprint {
    private static final int SAMPLE_BYTES = 256 * 1024;

    private ContentFingerprint() {
    }

    public static String sample(Context context, Uri uri, long size) throws IOException {
        InputLimits.validateDocumentSize(size);
        MessageDigest digest = sha256();
        digest.update(Long.toString(size).getBytes(StandardCharsets.US_ASCII));
        digest.update((byte) 0);
        try (InputStream raw = context.getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("The document cannot be sampled.");
            digest.update(InputLimits.readPrefix(raw, SAMPLE_BYTES));
            return hex(digest.digest());
        } catch (SecurityException exception) {
            throw new IOException("The document cannot be sampled.", exception);
        }
    }

    public static String full(Context context, Uri uri) throws IOException {
        return full(context, uri, InputLimits.MAX_DOCUMENT_BYTES);
    }

    public static String full(Context context, Uri uri, long maxBytes) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream raw = context.getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("The document cannot be fingerprinted.");
            OutputStream digestSink = new OutputStream() {
                @Override
                public void write(int value) {
                    digest.update((byte) value);
                }

                @Override
                public void write(byte[] buffer, int offset, int length) {
                    digest.update(buffer, offset, length);
                }
            };
            InputLimits.copy(raw, digestSink, Math.min(maxBytes, InputLimits.MAX_DOCUMENT_BYTES),
                    InputLimits.Reason.DOCUMENT_BYTES);
            return hex(digest.digest());
        } catch (SecurityException exception) {
            throw new IOException("The document cannot be fingerprinted.", exception);
        }
    }

    record BackupDigest(String full, String sample) {}

    /** Calculate both identity digests in one bounded, cancellable pass. */
    static BackupDigest verifyBackupFile(ContentResolver resolver, Uri uri, long expectedBytes,
                                        CancellationSignal cancellation) throws IOException {
        InputLimits.validateDocumentSize(expectedBytes);
        MessageDigest full = sha256();
        MessageDigest sample = sha256();
        sample.update(Long.toString(expectedBytes).getBytes(StandardCharsets.US_ASCII));
        sample.update((byte) 0);
        try (var descriptor = resolver.openAssetFileDescriptor(uri, "r", cancellation)) {
            if (descriptor == null) throw new IOException("The document cannot be fingerprinted.");
            try (InputStream raw = descriptor.createInputStream()) {
                OutputStream digestSink = new OutputStream() {
                    private int remaining = SAMPLE_BYTES;

                    @Override public void write(int value) {
                        cancellation.throwIfCanceled();
                        full.update((byte) value);
                        if (remaining > 0) {
                            sample.update((byte) value);
                            remaining--;
                        }
                    }

                    @Override public void write(byte[] buffer, int offset, int length) {
                        cancellation.throwIfCanceled();
                        full.update(buffer, offset, length);
                        int prefix = Math.min(remaining, length);
                        if (prefix != 0) {
                            sample.update(buffer, offset, prefix);
                            remaining -= prefix;
                        }
                    }
                };
                long copied = InputLimits.copy(raw, digestSink, expectedBytes,
                        InputLimits.Reason.DOCUMENT_BYTES);
                cancellation.throwIfCanceled();
                if (copied != expectedBytes) throw new IOException("The document changed.");
                return new BackupDigest(hex(full.digest()), hex(sample.digest()));
            }
        } catch (SecurityException exception) {
            throw new IOException("The document cannot be fingerprinted.", exception);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }
}
