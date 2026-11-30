package org.tvshell.iptvnator.desktop;

import org.tvshell.iptvnator.backend.ImageCache;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * Shrinks a poster to card size before it is cached (the desktop twin of the Android one). A format
 * the JDK cannot read (WebP, for example) is kept as it is: the browser shows it anyway.
 */
final class DesktopImageTranscoder implements ImageCache.Transcoder {

    private static final long MAX_SOURCE_PIXELS = 40_000_000L;
    private static final float JPEG_QUALITY = 0.82f;

    @Override
    public byte[] downscale(byte[] original, int maxWidth) throws IOException {
        BufferedImage source;
        try {
            source = ImageIO.read(new ByteArrayInputStream(original));
        } catch (IOException | RuntimeException e) {
            return original;
        }
        if (source == null) return original;
        int width = source.getWidth();
        int height = source.getHeight();
        if ((long) width * height > MAX_SOURCE_PIXELS) throw new IOException("Image has too many pixels");
        if (width <= maxWidth) return original;

        int targetHeight = Math.max(1, Math.round((float) height * maxWidth / width));
        boolean alpha = source.getColorModel().hasAlpha();
        BufferedImage scaled = new BufferedImage(maxWidth, targetHeight, alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source, 0, 0, maxWidth, targetHeight, null);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(48 * 1024);
        if (alpha) {
            if (!ImageIO.write(scaled, "png", out)) throw new IOException("Image could not be encoded");
        } else {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            try {
                ImageWriteParam param = writer.getDefaultWriteParam();
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(JPEG_QUALITY);
                writer.setOutput(new MemoryCacheImageOutputStream(out));
                writer.write(null, new IIOImage(scaled, null, null), param);
            } finally {
                writer.dispose();
            }
        }
        return out.toByteArray();
    }
}
