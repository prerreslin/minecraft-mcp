package dev.mcpbridge;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Plain picture work: png, contact sheet, difference of two frames. No game classes. */
final class Sheet {
    static final int MAX_SIDE = 1536, TILE = 8;
    /** A pixel differs above this channel difference; a tile differs with at least TILE_PIXELS such pixels. */
    static final int TOLERANCE = 24, TILE_PIXELS = 12;

    static byte[] png(BufferedImage image) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    static BufferedImage read(byte[] png) {
        try {
            return ImageIO.read(new ByteArrayInputStream(png));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** All pictures in a grid with captions, longest side at most MAX_SIDE. */
    static BufferedImage contact(List<BufferedImage> pictures, List<String> captions) {
        int n = pictures.size(), cols = (int) Math.ceil(Math.sqrt(n)), rows = (n + cols - 1) / cols, bar = 16;
        int w = pictures.stream().mapToInt(BufferedImage::getWidth).max().orElse(1);
        int h = pictures.stream().mapToInt(BufferedImage::getHeight).max().orElse(1);
        double scale = Math.min(1, Math.min(MAX_SIDE / (double) (w * cols), (MAX_SIDE - bar * rows) / (double) (h * rows)));
        int cw = (int) (w * scale), ch = (int) (h * scale);
        BufferedImage out = new BufferedImage(cw * cols, (ch + bar) * rows, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        for (int i = 0; i < n; i++) {
            BufferedImage p = pictures.get(i);
            int x = i % cols * cw, y = i / cols * (ch + bar);
            double s = Math.min(1, Math.min(cw / (double) p.getWidth(), ch / (double) p.getHeight()));
            g.drawImage(p, x, y + bar, (int) (p.getWidth() * s), (int) (p.getHeight() * s), null);
            g.setColor(Color.WHITE);
            g.drawString(captions.get(i), x + 3, y + 12);
        }
        g.dispose();
        return out;
    }

    private static int columns(BufferedImage a) {
        return (a.getWidth() + TILE - 1) / TILE;
    }

    private static boolean differs(int p, int q) {
        return Math.abs((p >> 16 & 255) - (q >> 16 & 255)) > TOLERANCE || Math.abs((p >> 8 & 255) - (q >> 8 & 255)) > TOLERANCE
                || Math.abs((p & 255) - (q & 255)) > TOLERANCE;
    }

    /** Numbers of the TILE x TILE squares that differ. Both pictures have the same size. */
    static Set<Integer> tiles(BufferedImage a, BufferedImage b) {
        int[] count = new int[columns(a) * ((a.getHeight() + TILE - 1) / TILE)];
        for (int y = 0; y < a.getHeight(); y++)
            for (int x = 0; x < a.getWidth(); x++)
                if (differs(a.getRGB(x, y), b.getRGB(x, y))) count[y / TILE * columns(a) + x / TILE]++;
        Set<Integer> out = new TreeSet<>();
        for (int i = 0; i < count.length; i++) if (count[i] >= TILE_PIXELS) out.add(i);
        return out;
    }

    /** Box around the tiles: x, y, width, height. */
    static Rectangle bounds(BufferedImage a, Set<Integer> tiles) {
        Rectangle r = null;
        for (int t : tiles) {
            Rectangle one = new Rectangle(t % columns(a) * TILE, t / columns(a) * TILE, TILE, TILE);
            r = r == null ? one : r.union(one);
        }
        return r.intersection(new Rectangle(a.getWidth(), a.getHeight()));
    }

    /** Percent of all pixels that differ inside the tiles. */
    static double percent(BufferedImage a, BufferedImage b, Set<Integer> tiles) {
        int n = 0;
        for (int t : tiles)
            for (int y = t / columns(a) * TILE; y < Math.min(a.getHeight(), t / columns(a) * TILE + TILE); y++)
                for (int x = t % columns(a) * TILE; x < Math.min(a.getWidth(), t % columns(a) * TILE + TILE); x++)
                    if (differs(a.getRGB(x, y), b.getRGB(x, y))) n++;
        return 100.0 * n / (a.getWidth() * a.getHeight());
    }

    /** The same part of both pictures, old on the left, new on the right. */
    static BufferedImage pair(BufferedImage old, BufferedImage now, Rectangle box) {
        Rectangle r = new Rectangle(box);
        r.grow(Math.max(16, (64 - r.width) / 2), Math.max(16, (64 - r.height) / 2));
        r = r.intersection(new Rectangle(now.getWidth(), now.getHeight()));
        BufferedImage out = new BufferedImage(r.width * 2 + 4, r.height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(Color.MAGENTA);
        g.fillRect(r.width, 0, 4, r.height);
        g.drawImage(old.getSubimage(r.x, r.y, r.width, r.height), 0, 0, null);
        g.drawImage(now.getSubimage(r.x, r.y, r.width, r.height), r.width + 4, 0, null);
        g.dispose();
        return out.getWidth() <= MAX_SIDE ? out : contact(List.of(out), List.of("old | new"));
    }
}
