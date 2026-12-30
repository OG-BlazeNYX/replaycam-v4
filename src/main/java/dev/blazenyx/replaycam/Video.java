package dev.blazenyx.replaycam;

import com.mojang.blaze3d.platform.NativeImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.jcodec.api.SequenceEncoder;
import org.jcodec.common.io.NIOUtils;
import org.jcodec.common.io.SeekableByteChannel;
import org.jcodec.common.model.ColorSpace;
import org.jcodec.common.model.Picture;
import org.jcodec.common.model.Rational;

/** Writes frames straight into an MP4. No PNG files, no java.awt, no external programs. */
public final class Video {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Path file;
    private final int fps, height;
    private SeekableByteChannel channel;
    private SequenceEncoder encoder;
    private int written;

    public Video(Path file, int fps, int height) {
        this.file = file;
        this.fps = fps;
        this.height = height;
    }

    /** Copies the pixels, closes the image, then encodes on the worker thread. */
    public void add(NativeImage image, Runnable done, Consumer<Throwable> failed) {
        // A frame that arrives after Cancel is dropped.
        if (worker.isShutdown()) {
            image.close();
            return;
        }
        Picture picture;
        try (image) {
            picture = scaled(image);
        } catch (Throwable t) {
            failed.accept(t);
            return;
        }
        worker.execute(() -> {
            try {
                if (encoder == null) {
                    channel = NIOUtils.writableChannel(new File(file.toString()));
                    encoder = SequenceEncoder.createWithFps(channel, Rational.R(fps, 1));
                }
                encoder.encodeNativeFrame(picture);
                written++;
                done.run();
            } catch (Throwable t) {
                failed.accept(t);
            }
        });
    }

    /** Bilinear resize into the encoder's pixel format. H.264 needs even dimensions. */
    private Picture scaled(NativeImage image) {
        int sw = image.getWidth(), sh = image.getHeight();
        int h = (height == 0 ? sh : height) & ~1;
        int w = (height == 0 ? sw : (int) Math.round(sw * (double) h / sh)) & ~1;
        Picture picture = Picture.create(w, h, ColorSpace.RGB);
        byte[] data = picture.getPlaneData(0);
        // At the same size (or one pixel less, to make it even) pixels are copied as they are.
        boolean same = height == 0;
        for (int y = 0, i = 0; y < h; y++) {
            double fy = same ? y : Math.max(0, (y + 0.5) * sh / h - 0.5);
            int y0 = (int) fy, y1 = Math.min(sh - 1, y0 + 1);
            for (int x = 0; x < w; x++) {
                double fx = same ? x : Math.max(0, (x + 0.5) * sw / w - 0.5);
                int x0 = (int) fx, x1 = Math.min(sw - 1, x0 + 1);
                double tx = fx - x0, ty = fy - y0;
                int a = image.getPixel(x0, y0), b = a, c = a, d = a;
                if (tx != 0 || ty != 0) {
                    b = image.getPixel(x1, y0);
                    c = image.getPixel(x0, y1);
                    d = image.getPixel(x1, y1);
                }
                for (int shift = 16; shift >= 0; shift -= 8) {
                    double top = ((a >> shift) & 255) * (1 - tx) + ((b >> shift) & 255) * tx;
                    double bottom = ((c >> shift) & 255) * (1 - tx) + ((d >> shift) & 255) * tx;
                    data[i++] = (byte) ((int) (top * (1 - ty) + bottom * ty + 0.5) - 128);
                }
            }
        }
        return picture;
    }

    public void finish(Consumer<String> report) {
        worker.execute(() -> {
            String result;
            try {
                if (written == 0) {
                    result = "No frames were recorded, so no video was made.";
                } else {
                    encoder.finish();
                    result = "Video saved: " + file;
                }
            } catch (IOException | RuntimeException e) {
                e.printStackTrace();
                result = "The video could not be finished: " + e.getMessage();
            } finally {
                if (channel != null) NIOUtils.closeQuietly(channel);
            }
            report.accept(result);
        });
        worker.shutdown();
    }
}
