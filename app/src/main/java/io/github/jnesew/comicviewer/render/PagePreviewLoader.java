package io.github.jnesew.comicviewer.render;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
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
 * Shares one byte budget for thumbnails and selected-page previews. Rapid scrub events are coalesced so the single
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
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "comic-page-preview");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private final LruCache<Key, Bitmap> cache;
    private final Object requestLock = new Object();

    private boolean workerRunning;
    private record Key(int page, boolean enlarged) {}
    private record Request(Key key, long version, Callback callback) {}
    private Request pending;
    private long requestVersion;
    private long cacheGeneration;
    private int activePage = -1;
    private volatile boolean closed;

    public PagePreviewLoader(
            ComicDocument document,
            File cacheDirectory,
            int maxWidth,
            int maxHeight) {
        if (maxWidth <= 0 || maxHeight <= 0) {
            throw new IllegalArgumentException("Preview bounds must be positive.");
        }
        this.document = document;
        this.cacheDirectory = cacheDirectory;
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;

        int cacheKb = (int) (BufferingPolicy.previewBytes(Runtime.getRuntime().maxMemory()) / 1024L);
        cache = new LruCache<>(cacheKb) {
            @Override
            protected int sizeOf(Key key, Bitmap bitmap) {
                return Math.max(1, bitmap.getAllocationByteCount() / 1024);
            }
        };
    }

    public Bitmap cached(int page, boolean enlarged) {
        return cache.get(new Key(page, enlarged));
    }

    public void request(int requestedPage, boolean enlarged, Callback recipient) {
        int page = Math.max(0, Math.min(requestedPage, document.count() - 1));
        synchronized (requestLock) {
            if (closed) return;
            Key key = new Key(page, enlarged);
            Request request = new Request(key, ++requestVersion, recipient);
            activePage = page;
            Bitmap cached = cache.get(key);
            if (cached != null && !cached.isRecycled()) {
                pending = null;
                postReady(request, cached);
            } else {
                pending = request;
                startWorkerLocked();
            }
        }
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

            Key key = request.key();
            Bitmap bitmap = cache.get(key);
            boolean available = bitmap != null && !bitmap.isRecycled();
            if (!available) {
                try {
                    bitmap = decode(key);
                    Bitmap thumbnail = null;
                    if (bitmap != null && key.enlarged() && cached(key.page(), false) == null) {
                        PreviewSizing.Size size = PreviewSizing.fitInside(bitmap.getWidth(), bitmap.getHeight(),
                                maxWidth, maxHeight, false);
                        thumbnail = Bitmap.createScaledBitmap(bitmap, size.width, size.height, true);
                    }
                    available = bitmap != null;
                    synchronized (requestLock) {
                        if (available && !closed && cacheGeneration == generation) {
                            if (thumbnail != null) cache.put(new Key(key.page(), false), thumbnail);
                            cache.put(key, bitmap);
                        } else if (available) {
                            if (thumbnail != null && thumbnail != bitmap) thumbnail.recycle();
                            bitmap.recycle();
                            available = false;
                        }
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

    private Bitmap decode(Key key) throws IOException {
        int page = key.page();
        // Keep the larger decode bounded even on very dense displays.
        int maxWidth = key.enlarged() ? Math.min(672, this.maxWidth * 3) : this.maxWidth;
        int maxHeight = key.enlarged() ? Math.min(864, this.maxHeight * 3) : this.maxHeight;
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
            return decodeSnapshot(file, maxWidth, maxHeight);
        } finally {
            if (!unlinked) Files.deleteIfExists(snapshot.toPath());
        }
    }

    private Bitmap decodeSnapshot(RandomAccessFile file, int maxWidth, int maxHeight) throws IOException {
        FileDescriptor snapshot = file.getFD();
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

        int width = bounds.outWidth, height = bounds.outHeight;
        Bitmap decoded = null;
        if (height > 3L * width) {
            // Sampling the complete strip first would leave only a few pixels across.
            int topHeight = width * 2;
            BitmapFactory.Options options = sample(width, topHeight, maxWidth, maxHeight);
            BitmapRegionDecoder decoder = null;
            try {
                decoder = BitmapRegionDecoder.newInstance(snapshot, false);
                if (decoder != null) decoded = decoder.decodeRegion(new Rect(0, 0, width, topHeight), options);
            } catch (IOException | RuntimeException ignored) {
                // Some raster formats support only a full-image decode.
            } finally {
                if (decoder != null) decoder.recycle();
            }
        }
        if (decoded == null) {
            if (closed || Thread.currentThread().isInterrupted()) throw new IOException("Preview cancelled.");
            file.seek(0);
            decoded = BitmapFactory.decodeFileDescriptor(snapshot, null, sample(width, height, maxWidth, maxHeight));
        }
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

    private static BitmapFactory.Options sample(int width, int height, int maxWidth, int maxHeight)
            throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = InputLimits.boundedBitmapSample(width, height,
                PreviewSizing.decodeSample(width, height, maxWidth, maxHeight));
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return options;
    }

    private void postReady(Request request, Bitmap bitmap) {
        mainHandler.post(() -> {
            if (isCurrent(request.key().page(), request.version()) && bitmap != null && !bitmap.isRecycled()) {
                request.callback().onPreviewReady(request.key().page(), bitmap);
            }
        });
    }

    private void postUnavailable(Request request) {
        mainHandler.post(() -> {
            if (isCurrent(request.key().page(), request.version())) {
                request.callback().onPreviewUnavailable(request.key().page());
            }
        });
    }

    private boolean isCurrent(int page, long version) {
        synchronized (requestLock) {
            return !closed && requestVersion == version && activePage == page;
        }
    }
}
