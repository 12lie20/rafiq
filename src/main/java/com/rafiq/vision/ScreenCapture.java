package com.rafiq.vision;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Iterator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Captures the actual game framebuffer (what the player sees, HUD included)
 * from inside Minecraft - no OBS, no external program.
 *
 * Capture happens on the render thread (queued via MinecraftClient.execute),
 * pixels are sampled down to the target width there, and JPEG encoding runs
 * on a background thread. Only the latest frame is ever kept.
 */
public final class ScreenCapture {
    private static final ExecutorService ENCODER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rafiq-vision-encode");
        t.setDaemon(true);
        return t;
    });

    public record Frame(byte[] jpeg, int width, int height, long capturedAtMs, double[] luminanceGrid) {}

    private ScreenCapture() {}

    /**
     * Request a fresh frame. The future completes on the encoder thread.
     * @param targetWidth downscale width (height keeps aspect)
     * @param quality JPEG quality 0..1
     */
    public static CompletableFuture<Frame> capture(int targetWidth, float quality) {
        CompletableFuture<Frame> future = new CompletableFuture<>();
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) {
            future.completeExceptionally(new IllegalStateException("no client"));
            return future;
        }
        client.execute(() -> {
            try {
                long started = System.currentTimeMillis();
                NativeImage image = ScreenshotRecorder.takeScreenshot(client.getFramebuffer());
                try {
                    int srcW = image.getWidth();
                    int srcH = image.getHeight();
                    int dstW = Math.min(targetWidth, srcW);
                    int dstH = Math.max(1, (int) Math.round(srcH * (dstW / (double) srcW)));
                    int[] pixels = new int[dstW * dstH];
                    double[] grid = new double[16 * 9];
                    int[] gridCounts = new int[16 * 9];
                    for (int y = 0; y < dstH; y++) {
                        int srcY = y * srcH / dstH;
                        for (int x = 0; x < dstW; x++) {
                            int srcX = x * srcW / dstW;
                            int r = image.getRed(srcX, srcY) & 0xFF;
                            int g = image.getGreen(srcX, srcY) & 0xFF;
                            int b = image.getBlue(srcX, srcY) & 0xFF;
                            pixels[y * dstW + x] = (r << 16) | (g << 8) | b;
                            int cell = (y * 9 / dstH) * 16 + (x * 16 / dstW);
                            grid[cell] += 0.2126 * r + 0.7152 * g + 0.0722 * b;
                            gridCounts[cell]++;
                        }
                    }
                    for (int i = 0; i < grid.length; i++) {
                        if (gridCounts[i] > 0) grid[i] /= gridCounts[i];
                    }
                    ENCODER.execute(() -> {
                        try {
                            byte[] jpeg = encodeJpeg(pixels, dstW, dstH, quality);
                            future.complete(new Frame(jpeg, dstW, dstH, started, grid));
                        } catch (Exception e) {
                            future.completeExceptionally(e);
                        }
                    });
                } finally {
                    image.close();
                }
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        });
        return future;
    }

    /** Mean absolute luminance difference between two frames' grids (0..255). */
    public static double sceneDifference(Frame a, Frame b) {
        if (a == null || b == null) return Double.MAX_VALUE;
        double[] ga = a.luminanceGrid();
        double[] gb = b.luminanceGrid();
        if (ga.length != gb.length) return Double.MAX_VALUE;
        double sum = 0;
        for (int i = 0; i < ga.length; i++) sum += Math.abs(ga[i] - gb[i]);
        return sum / ga.length;
    }

    private static void gammaLiftIfDark(int[] pixels) {
        long sum = 0;
        int step = Math.max(1, pixels.length / 4096);
        int count = 0;
        for (int i = 0; i < pixels.length; i += step) {
            int rgb = pixels[i];
            sum += (int) (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF)
                    + 0.114 * (rgb & 0xFF));
            count++;
        }
        if (count == 0 || sum / count >= 55) return;
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) lut[i] = (int) Math.min(255, Math.pow(i / 255.0, 0.55) * 255);
        for (int i = 0; i < pixels.length; i++) {
            int rgb = pixels[i];
            pixels[i] = (lut[(rgb >> 16) & 0xFF] << 16) | (lut[(rgb >> 8) & 0xFF] << 8)
                    | lut[rgb & 0xFF];
        }
    }

    private static byte[] encodeJpeg(int[] pixels, int width, int height, float quality) throws Exception {
        gammaLiftIfDark(pixels);
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, width, height, pixels, 0, width);
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) throw new IllegalStateException("no jpeg writer");
        ImageWriter writer = writers.next();
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(Math.max(0.1f, Math.min(1.0f, quality)));
            writer.write(null, new IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }
}
