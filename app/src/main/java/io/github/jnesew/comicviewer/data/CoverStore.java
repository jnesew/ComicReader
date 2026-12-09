package io.github.jnesew.comicviewer.data;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;

import io.github.jnesew.comicviewer.document.ComicDocument;
import io.github.jnesew.comicviewer.util.CacheKey;
import io.github.jnesew.comicviewer.util.InputLimits;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** Creates bounded private cover thumbnails, using region decoding where available. */
public final class CoverStore {
    private static final int MAX_WIDTH = 720;
    private static final int MAX_HEIGHT = 1080;

    private CoverStore() {
    }

    /** A complete private thumbnail. Until committed it is owned only by the generating task. */
    public static final class Candidate implements AutoCloseable {
        private final Context context;
        private final String path;
        private boolean committed;
        private Candidate(Context context, String path) { this.context = context; this.path = path; }
        public String path() { return path; }

        /** Call only after SQLite has successfully committed the new path. */
        public void committedReplacing(String oldPath) {
            committed = true;
            if (!path.equals(oldPath)) delete(context, oldPath);
        }
        @Override public void close() {
            if (!committed) delete(context, path);
        }
    }

    public static Candidate prepare(Context context, ComicDocument archive) throws IOException {
        File directory = directory(context);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create the cover cache.");
        }

        File sourceDirectory = new File(context.getCacheDir(), "cover_sources");
        if (!sourceDirectory.isDirectory() && !sourceDirectory.mkdirs() && !sourceDirectory.isDirectory()) {
            throw new IOException("Could not prepare a cover.");
        }
        String prefix = CacheKey.digest(archive.key()) + "-";
        File source = null;
        File outputFile = null;
        boolean complete = false;
        Bitmap decoded = null;
        Bitmap scaled = null;
        BitmapRegionDecoder regionDecoder = null;
        try {
            if (archive.supportsRenderedTiles()) {
                decoded = archive.renderCover(MAX_WIDTH, MAX_HEIGHT);
            } else {
                source = File.createTempFile(prefix, ".image", sourceDirectory);
                archive.extractCover(source);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(source.getAbsolutePath(), bounds);
                int width = bounds.outWidth;
                int height = bounds.outHeight;
                InputLimits.validateImageDimensions(width, height);
                Rect region = coverRegion(width, height);
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = sampleFor(region.width(), region.height());
                options.inPreferredConfig = Bitmap.Config.RGB_565;
                try {
                    regionDecoder = BitmapRegionDecoder.newInstance(source.getAbsolutePath(), false);
                } catch (IOException | RuntimeException ignored) {
                    // GIF and some other supported encodings only have a full-image decoder.
                }
                if (regionDecoder != null) {
                    decoded = regionDecoder.decodeRegion(region, options);
                } else {
                    decoded = decodeFallback(source, width, height, region, options);
                }
            }
            if (decoded == null) throw new IOException("Android could not decode the cover page.");

            float scale = Math.min(1f, Math.min(
                    (float) MAX_WIDTH / decoded.getWidth(),
                    (float) MAX_HEIGHT / decoded.getHeight()));
            if (scale < 0.999f) {
                scaled = Bitmap.createScaledBitmap(decoded,
                        Math.max(1, Math.round(decoded.getWidth() * scale)),
                        Math.max(1, Math.round(decoded.getHeight() * scale)), true);
            } else {
                scaled = decoded;
            }

            // Never replace a path already referenced by a library row.
            outputFile = File.createTempFile(prefix, ".jpg", directory);
            try (BufferedOutputStream output = new BufferedOutputStream(
                    new FileOutputStream(outputFile), 64 * 1024)) {
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 86, output)) {
                    throw new IOException("Could not encode the cover.");
                }
            }
            Candidate candidate = new Candidate(context, outputFile.getAbsolutePath());
            complete = true;
            return candidate;
        } finally {
            if (regionDecoder != null && !regionDecoder.isRecycled()) regionDecoder.recycle();
            if (source != null) source.delete();
            if (!complete && outputFile != null) outputFile.delete();
            if (scaled != null && scaled != decoded && !scaled.isRecycled()) scaled.recycle();
            if (decoded != null && !decoded.isRecycled()) decoded.recycle();
        }
    }

    public static void delete(Context context, String path) {
        if (path == null || path.isEmpty()) return;
        try {
            File expectedDirectory = directory(context).getCanonicalFile();
            File target = new File(path).getCanonicalFile();
            if (expectedDirectory.equals(target.getParentFile())) target.delete();
        } catch (IOException ignored) {
        }
    }

    public static boolean exists(String path) {
        return path != null && !path.isEmpty() && new File(path).isFile();
    }

    private static File directory(Context context) {
        return new File(context.getFilesDir(), "covers");
    }

    private static Rect coverRegion(int width, int height) {
        if (height > width * 2) {
            return new Rect(0, 0, width, Math.min(height, Math.round(width * 1.5f)));
        }
        return new Rect(0, 0, width, height);
    }

    private static Bitmap decodeFallback(File source, int width, int height,
            Rect region, BitmapFactory.Options options) throws IOException {
        // Bound the whole backing image, including pixels below the top-cover crop.
        options.inSampleSize = InputLimits.boundedBitmapSample(width, height,
                options.inSampleSize, (long) MAX_WIDTH * MAX_HEIGHT);
        Bitmap full = BitmapFactory.decodeFile(source.getAbsolutePath(), options);
        if (full == null) return null;
        try {
            int cropHeight = Math.max(1, Math.min(full.getHeight(),
                    (int) ((region.height() * (long) full.getHeight() + height - 1L) / height)));
            Bitmap cover = Bitmap.createBitmap(full, 0, 0, full.getWidth(), cropHeight);
            if (cover == full) full = null; // Transfer ownership to the caller.
            return cover;
        } finally {
            if (full != null && !full.isRecycled()) full.recycle();
        }
    }

    private static int sampleFor(int width, int height) {
        int sample = 1;
        while (sample < 64 && (width / (sample * 2) >= MAX_WIDTH ||
                height / (sample * 2) >= MAX_HEIGHT)) sample *= 2;
        return sample;
    }
}
