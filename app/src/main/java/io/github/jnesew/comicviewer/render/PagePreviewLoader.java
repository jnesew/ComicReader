package io.github.jnesew.comicviewer.render;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.util.InputLimits;
import io.github.jnesew.comicviewer.util.PreviewSizing;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Decodes small slider thumbnails on demand. Rapid scrub events are coalesced so the single
 * worker always moves to the newest requested page instead of building an unbounded queue.
 */
public final class PagePreviewLoader implements AutoCloseable {
    public interface Callback {
        void onPreviewReady(int page, Bitmap bitmap);
        void onPreviewUnavailable(int page);
    }

    private final ComicDocument document;
    private final File cacheDirectory;
    private final int maxWidth;
    private final int maxHeight;
    private final Callback callback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "comic-page-preview");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private final LruCache<Integer, Bitmap> cache;
    private final Object requestLock = new Object();

    private boolean workerRunning;
    private record Request(int page, long version, Callback callback) {}
    private Request pending;
    private long requestVersion;
    private long cacheGeneration;
    private int activePage = -1;
    private volatile boolean closed;

    public PagePreviewLoader(
            ComicDocument document,
            File cacheDirectory,
            int maxWidth,
            int maxHeight,
            Callback callback) {
        if (maxWidth <= 0 || maxHeight <= 0) {
            throw new IllegalArgumentException("Preview bounds must be positive.");
        }
        this.document = document;
        this.cacheDirectory = cacheDirectory;
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.callback = callback;

        int cacheKb = (int) (BufferingPolicy.previewBytes(Runtime.getRuntime().maxMemory()) / 1024L);
        cache = new LruCache<>(cacheKb) {
            @Override
            protected int sizeOf(Integer page, Bitmap bitmap) {
                return Math.max(1, bitmap.getAllocationByteCount() / 1024);
            }
        };
    }

    public void request(int requestedPage) {
        request(requestedPage, callback);
    }

    /** The optional caller uses the same bounded cache and latest-only worker. */
    public void request(int requestedPage, Callback recipient) {
        int page = Math.max(0, Math.min(requestedPage, document.count() - 1));
        Bitmap cached;
        long version;
        synchronized (requestLock) {
            if (closed) return;
            cached = cache.get(page);
            version = ++requestVersion;
            activePage = page;
            if (cached != null && !cached.isRecycled()) {
                pending = null;
            } else {
                pending = new Request(page, version, recipient);
                startWorkerLocked();
                return;
            }
        }
        postReady(new Request(page, version, recipient), cached);
    }

    public void cancel() {
        synchronized (requestLock) {
            requestVersion++;
            activePage = -1;
            pending = null;
        }
    }

    public void trimMemory() {
        synchronized (requestLock) {
            cacheGeneration++;
            requestVersion++;
            activePage = -1;
            pending = null;
            cache.evictAll();
        }
    }

    @Override
    public void close() {
        synchronized (requestLock) {
            if (closed) return;
            closed = true;
            requestVersion++;
            activePage = -1;
            pending = null;
        }
        executor.shutdownNow();
        cache.evictAll();
    }

    private void startWorkerLocked() {
        if (workerRunning) return;
        workerRunning = true;
        try {
            executor.execute(this::drainRequests);
        } catch (RejectedExecutionException ignored) {
            workerRunning = false;
        }
    }

    private void drainRequests() {
        while (true) {
            Request request;
            long generation;
            synchronized (requestLock) {
                if (closed || pending == null) {
                    workerRunning = false;
                    return;
                }
                request = pending;
                generation = cacheGeneration;
                pending = null;
            }

            int page = request.page();
            Bitmap bitmap = cache.get(page);
            boolean available = bitmap != null && !bitmap.isRecycled();
            if (!available) {
                try {
                    bitmap = decode(page);
                    available = bitmap != null;
                    synchronized (requestLock) {
                        if (available && !closed && cacheGeneration == generation) cache.put(page, bitmap);
                        else if (available) { bitmap.recycle(); available = false; }
                    }
                } catch (IOException | RuntimeException error) {
                    available = false;
                } catch (OutOfMemoryError error) {
                    cache.evictAll();
                    available = false;
                }
            }
            if (available) postReady(request, bitmap);
            else postUnavailable(request);
        }
    }

    private Bitmap decode(int page) throws IOException {
        if (closed || Thread.currentThread().isInterrupted()) {
            throw new IOException("Preview request was cancelled.");
        }
        if (document.supportsRenderedTiles()) {
            return document.renderPreview(page, maxWidth, maxHeight);
        }

        // A provider URI is not an immutable source. Snapshot it once on disk so both
        // decoder passes see the same bounded bytes without buffering a full page on heap.
        File snapshot = File.createTempFile("page-preview-", ".partial", cacheDirectory);
        boolean unlinked = false;
        try (RandomAccessFile file = new RandomAccessFile(snapshot, "rw")) {
            // Android retains the open descriptor, but no partial file survives process death.
            Files.delete(snapshot.toPath());
            unlinked = true;
            try (InputStream source = document.openPage(page)) {
                InputLimits.copy(source, Channels.newOutputStream(file.getChannel()),
                        InputLimits.MAX_PAGE_BYTES, InputLimits.Reason.PAGE_BYTES);
            }
            file.seek(0);
            return decodeSnapshot(file.getFD());
        } finally {
            if (!unlinked) Files.deleteIfExists(snapshot.toPath());
        }
    }

    private Bitmap decodeSnapshot(FileDescriptor snapshot) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        // decodeFileDescriptor keeps the seekable descriptor positioned at the same offset.
        BitmapFactory.decodeFileDescriptor(snapshot, null, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new IOException("Android could not inspect this preview image.");
        }
        InputLimits.validateImageDimensions(bounds.outWidth, bounds.outHeight);
        if (closed || Thread.currentThread().isInterrupted()) {
            throw new IOException("Preview request was cancelled.");
        }

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = InputLimits.boundedBitmapSample(bounds.outWidth, bounds.outHeight,
                PreviewSizing.decodeSample(bounds.outWidth, bounds.outHeight, maxWidth, maxHeight));
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded = BitmapFactory.decodeFileDescriptor(snapshot, null, options);
        if (decoded == null) throw new IOException("Android could not decode this preview image.");

        PreviewSizing.Size target = PreviewSizing.fitInside(
                decoded.getWidth(), decoded.getHeight(), maxWidth, maxHeight, false);
        if (target.width == decoded.getWidth() && target.height == decoded.getHeight()) {
            return decoded;
        }
        try {
            Bitmap scaled = Bitmap.createScaledBitmap(
                    decoded, target.width, target.height, true);
            decoded.recycle();
            return scaled;
        } catch (RuntimeException | OutOfMemoryError error) {
            decoded.recycle();
            throw error;
        }
    }

    private void postReady(Request request, Bitmap bitmap) {
        mainHandler.post(() -> {
            if (isCurrent(request.page(), request.version()) && bitmap != null && !bitmap.isRecycled()) {
                request.callback().onPreviewReady(request.page(), bitmap);
            }
        });
    }

    private void postUnavailable(Request request) {
        mainHandler.post(() -> {
            if (isCurrent(request.page(), request.version())) {
                request.callback().onPreviewUnavailable(request.page());
            }
        });
    }

    private boolean isCurrent(int page, long version) {
        synchronized (requestLock) {
            return !closed && requestVersion == version && activePage == page;
        }
    }
}
