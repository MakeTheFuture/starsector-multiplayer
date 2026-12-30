package com.makethefuture.multiplayer;

/** Pure-Java, top-to-bottom ARGB portrait compositing. Input arrays are never modified. */
public final class PortraitBadgeCompositor {
    public enum Role {
        HOST("host"), RIDER("ride_along"), SHIP("ship"), FLEET("fleet"), SPECTATOR("spectator");

        public final String assetName;
        Role(String assetName) { this.assetName = assetName; }

        public String badgePath() {
            return "graphics/ui/mp_role_" + assetName + "_badge.png";
        }
    }

    /** Independent players with one ship use the single-ship icon. */
    public static Role independentRole(int ships) {
        return ships == 1 ? Role.SHIP : Role.FLEET;
    }

    /** Composites a full-color approved badge, preserving its colors and transparent corners. */
    public static int[] composeChip(int[] src, int w, int h, Role role, int[] chip, int chipW, int chipH) {
        if (role == null) throw new IllegalArgumentException("Missing portrait role");
        int[] out = resize(src, w, h);
        int size = 42;
        int start = CENTER - size / 2;
        int[] badge = resizeTo(checked(chip, chipW, chipH), chipW, chipH, size);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int p = badge[y * size + x];
                int alpha = (p >>> 24) & 255;
                if (alpha == 0) continue;
                int i = (start + y) * SIZE + start + x;
                out[i] = over(out[i], p, alpha / 255.0);
            }
        }
        return out;
    }

    public static final int SIZE = 128;
    public static final int GOLD = 0xFFFFD35A;
    public static final int CYAN = 0xFF46D8FF;
    private static final int DARK = 0xFF0A1016;
    private static final int CENTER = 103;
    private static final double RADIUS = 21.0;

    private PortraitBadgeCompositor() {}

    private static void validate(int[] src, int w, int h) {
        if (src == null || w <= 0 || h <= 0 || w > 4096 || h > 4096 || (long) w * h != src.length) {
            throw new IllegalArgumentException("Invalid portrait pixel buffer");
        }
    }

    public static int[] resize(int[] src, int w, int h) {
        validate(src, w, h);
        return resizeTo(src, w, h, SIZE);
    }

    private static int[] resizeTo(int[] src, int w, int h, int size) {
        if (w == size && h == size) return src.clone();
        int[] out = new int[size * size];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (w > size || h > size) {
                    double x0 = (double) x * w / size, x1 = (double) (x + 1) * w / size;
                    double y0 = (double) y * h / size, y1 = (double) (y + 1) * h / size;
                    // Area filtering when shrinking; use at least the covered source pixels.
                    if (w >= size && h >= size) {
                        double a = 0, r = 0, g = 0, b = 0, total = 0;
                        for (int sy = (int) y0; sy < Math.min(h, (int) Math.ceil(y1)); sy++) {
                            double wy = Math.min(y1, sy + 1) - Math.max(y0, sy);
                            for (int sx = (int) x0; sx < Math.min(w, (int) Math.ceil(x1)); sx++) {
                                double wx = Math.min(x1, sx + 1) - Math.max(x0, sx);
                                double weight = Math.max(0, wx) * Math.max(0, wy);
                                int p = src[sy * w + sx];
                                double alpha = ((p >>> 24) & 255) * weight;
                                a += alpha;
                                r += ((p >> 16) & 255) * alpha;
                                g += ((p >> 8) & 255) * alpha;
                                b += (p & 255) * alpha;
                                total += weight;
                            }
                        }
                        out[y * size + x] = pack(a, r, g, b, total);
                        continue;
                    }
                }
                double fx = Math.max(0, Math.min(w - 1, (x + 0.5) * w / size - 0.5));
                double fy = Math.max(0, Math.min(h - 1, (y + 0.5) * h / size - 0.5));
                int xa = (int) fx, ya = (int) fy;
                int xb = Math.min(w - 1, xa + 1), yb = Math.min(h - 1, ya + 1);
                double tx = fx - xa, ty = fy - ya;
                int[] ps = {src[ya * w + xa], src[ya * w + xb], src[yb * w + xa], src[yb * w + xb]};
                double[] ws = {(1 - tx) * (1 - ty), tx * (1 - ty), (1 - tx) * ty, tx * ty};
                double a = 0, r = 0, g = 0, b = 0;
                for (int i = 0; i < 4; i++) {
                    double alpha = ((ps[i] >>> 24) & 255) * ws[i];
                    a += alpha;
                    r += ((ps[i] >> 16) & 255) * alpha;
                    g += ((ps[i] >> 8) & 255) * alpha;
                    b += (ps[i] & 255) * alpha;
                }
                out[y * size + x] = pack(a, r, g, b, 1.0);
            }
        }
        return out;
    }

    private static int pack(double a, double r, double g, double b, double total) {
        if (a <= 0 || total <= 0) return 0;
        return (clamp(a / total) << 24) | (clamp(r / a) << 16) | (clamp(g / a) << 8) | clamp(b / a);
    }

    private static int clamp(double v) {
        return (int) Math.max(0, Math.min(255, Math.round(v)));
    }

    /**
     * Bottom-right corner: vanilla Fleet ship cards draw the flagship star on the left,
     * and officer cards anchor their labels along the top.
     */
    public static int[] compose(int[] src, int w, int h, Role role, int[] star, int starW, int starH) {
        if (role == null) throw new IllegalArgumentException("Missing portrait role");
        int[] out = resize(src, w, h);
        int color = role == Role.HOST ? GOLD : CYAN;
        for (int y = CENTER - 22; y <= CENTER + 22; y++) {
            for (int x = CENTER - 22; x <= CENTER + 22; x++) {
                double d = Math.hypot(x - CENTER, y - CENTER);
                double coverage = Math.max(0, Math.min(1, RADIUS + 0.5 - d));
                if (coverage > 0) {
                    int i = y * SIZE + x;
                    out[i] = over(out[i], DARK, 0.92 * coverage);
                    if (role == Role.RIDER && d >= RADIUS - 3.0) {
                        out[i] = over(out[i], CYAN, coverage);
                    }
                }
            }
        }
        if (role != Role.HOST) {
            if (!drawRiderIcon(out, star, starW, starH)) {
                // Fallback only when the Ride-Along sprite is unavailable.
                for (int y = CENTER - 12; y <= CENTER + 12; y++) {
                    for (int x = CENTER - 12; x <= CENTER + 12; x++) {
                        double d = Math.hypot(x - CENTER, y - CENTER);
                        double coverage = Math.max(0, Math.min(1, 11.5 - d));
                        if (coverage > 0) out[y * SIZE + x] = over(out[y * SIZE + x], CYAN, coverage);
                    }
                }
            }
        } else {
            int n = 32;
            int start = CENTER - n / 2;
            int[] icon = null;
            if (star != null) {
                try { icon = resizeTo(checked(star, starW, starH), starW, starH, n); }
                catch (IllegalArgumentException ignored) { icon = null; }
            }
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    double alpha;
                    if (icon != null) {
                        alpha = ((icon[y * n + x] >>> 24) & 255) / 255.0;
                    } else {
                        int hits = 0;
                        for (int sy = 0; sy < 3; sy++) for (int sx = 0; sx < 3; sx++) {
                            if (insideStar(x + (sx + 0.5) / 3.0 - n / 2.0, y + (sy + 0.5) / 3.0 - n / 2.0)) hits++;
                        }
                        alpha = hits / 9.0;
                    }
                    if (alpha > 0) {
                        int i = (start + y) * SIZE + start + x;
                        out[i] = over(out[i], color, alpha);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Centers the visible part of the Ride-Along sprite inside the badge ring. The vanilla
     * crew sprite has wide transparent side margins, so fitting its visible bounds keeps the
     * figure legible on small Fleet cards without changing its aspect ratio.
     */
    private static boolean drawRiderIcon(int[] out, int[] icon, int w, int h) {
        if (icon == null || w <= 0 || h <= 0 || w > 4096 || h > 4096 || (long) w * h != icon.length) {
            return false;
        }
        int minX = w, minY = h, maxX = -1, maxY = -1;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if ((icon[y * w + x] >>> 24) != 0) {
                    minX = Math.min(minX, x);
                    minY = Math.min(minY, y);
                    maxX = Math.max(maxX, x);
                    maxY = Math.max(maxY, y);
                }
            }
        }
        if (maxX < 0) return false;
        double cx = (minX + maxX + 1) / 2.0;
        double cy = (minY + maxY + 1) / 2.0;
        double extent = 0;
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                if ((icon[y * w + x] >>> 24) != 0) {
                    double dx = Math.max(Math.abs(x - cx), Math.abs(x + 1 - cx));
                    double dy = Math.max(Math.abs(y - cy), Math.abs(y + 1 - cy));
                    extent = Math.max(extent, dx * dx + dy * dy);
                }
            }
        }
        double inner = RADIUS - 4.0;
        double scale = inner / Math.sqrt(extent);
        int samples = (int) Math.max(3, Math.min(8, Math.ceil(1.0 / scale)));
        for (int y = CENTER - 18; y <= CENTER + 18; y++) {
            for (int x = CENTER - 18; x <= CENTER + 18; x++) {
                double alpha = 0;
                for (int sy = 0; sy < samples; sy++) {
                    for (int sx = 0; sx < samples; sx++) {
                        double px = x - 0.5 + (sx + 0.5) / samples;
                        double py = y - 0.5 + (sy + 0.5) / samples;
                        alpha += sampleAlpha(icon, w, h,
                                cx + (px - CENTER) / scale, cy + (py - CENTER) / scale);
                    }
                }
                alpha /= samples * samples;
                double d = Math.hypot(x - CENTER, y - CENTER);
                alpha *= Math.max(0, Math.min(1, RADIUS - 3.0 - d));
                if (alpha > 0) {
                    int i = y * SIZE + x;
                    out[i] = over(out[i], CYAN, alpha);
                }
            }
        }
        return true;
    }

    private static double alphaAt(int[] icon, int w, int h, int x, int y) {
        if (x < 0 || y < 0 || x >= w || y >= h) return 0;
        return (icon[y * w + x] >>> 24) / 255.0;
    }

    private static double sampleAlpha(int[] icon, int w, int h, double u, double v) {
        double fx = u - 0.5, fy = v - 0.5;
        int x = (int) Math.floor(fx), y = (int) Math.floor(fy);
        double tx = fx - x, ty = fy - y;
        double top = alphaAt(icon, w, h, x, y) * (1 - tx) + alphaAt(icon, w, h, x + 1, y) * tx;
        double bottom = alphaAt(icon, w, h, x, y + 1) * (1 - tx) + alphaAt(icon, w, h, x + 1, y + 1) * tx;
        return top * (1 - ty) + bottom * ty;
    }

    private static int[] checked(int[] src, int w, int h) {
        validate(src, w, h);
        return src;
    }

    private static boolean insideStar(double x, double y) {
        boolean inside = false;
        for (int i = 0, j = 9; i < 10; j = i++) {
            double ri = i % 2 == 0 ? 16.0 : 7.0;
            double rj = j % 2 == 0 ? 16.0 : 7.0;
            double ai = -Math.PI / 2 + i * Math.PI / 5;
            double aj = -Math.PI / 2 + j * Math.PI / 5;
            double xi = Math.cos(ai) * ri, yi = Math.sin(ai) * ri;
            double xj = Math.cos(aj) * rj, yj = Math.sin(aj) * rj;
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside;
        }
        return inside;
    }

    private static int over(int dst, int src, double alpha) {
        double da = ((dst >>> 24) & 255) / 255.0;
        double oa = alpha + da * (1 - alpha);
        if (oa <= 0) return 0;
        int r = clamp((((src >> 16) & 255) * alpha + ((dst >> 16) & 255) * da * (1 - alpha)) / oa);
        int g = clamp((((src >> 8) & 255) * alpha + ((dst >> 8) & 255) * da * (1 - alpha)) / oa);
        int b = clamp(((src & 255) * alpha + (dst & 255) * da * (1 - alpha)) / oa);
        return (clamp(oa * 255) << 24) | (r << 16) | (g << 8) | b;
    }
}
