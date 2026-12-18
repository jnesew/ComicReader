package io.github.jnesew.comicviewer.render;

import android.graphics.Bitmap;
import android.graphics.Canvas;

/** Exercise Android's real GPU Canvas rather than treating bitmap Canvas output as GPU evidence. */
@android.annotation.TargetApi(29)
public final class HardwareFrame implements AutoCloseable {
    final android.media.ImageReader images = android.media.ImageReader.newInstance(
            800, 600, android.graphics.PixelFormat.RGBA_8888, 2,
            android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE |
                    android.hardware.HardwareBuffer.USAGE_GPU_COLOR_OUTPUT);
    final android.graphics.RenderNode node = new android.graphics.RenderNode("strip-regression");
    final android.graphics.HardwareRenderer renderer = new android.graphics.HardwareRenderer();

    public HardwareFrame() {
        node.setPosition(0, 0, 800, 600);
        renderer.setSurface(images.getSurface());
        renderer.setContentRoot(node);
    }

    public void draw(java.util.function.Consumer<Canvas> draw, Bitmap output) {
        Canvas canvas = node.beginRecording();
        try {
            check(canvas.isHardwareAccelerated(), "GPU diagnostic used software Canvas");
            draw.accept(canvas);
        } finally { node.endRecording(); }
        renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw();
        try (android.media.Image image = images.acquireNextImage()) {
            check(image != null, "GPU diagnostic produced no image");
            try (android.hardware.HardwareBuffer buffer = image.getHardwareBuffer()) {
                check(buffer != null, "GPU diagnostic produced no buffer");
                Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, null);
                check(hardware != null, "GPU diagnostic produced no bitmap");
                try {
                    Bitmap readable = hardware.copy(Bitmap.Config.ARGB_8888, false);
                    check(readable != null, "GPU diagnostic could not read pixels");
                    try { new Canvas(output).drawBitmap(readable, 0, 0, null); }
                    finally { readable.recycle(); }
                } finally { hardware.recycle(); }
            }
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }

    @Override public void close() {
        node.discardDisplayList();
        renderer.destroy();
        images.close();
    }
}
