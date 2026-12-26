package dev.glass.launcher;

import java.util.HashMap;

/** Splits a flat icon into its symbol and shades it as glass. Plain Java, no AI, testable off-device. */
public final class IconGlass {
    private static float smooth(float a, float b, float v) {
        float t = Math.max(0, Math.min(1, (v - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }
    private static final float[] LIN = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            float v = i / 255f;
            LIN[i] = v <= .04045f ? v / 12.92f : (float) Math.pow((v + .055f) / 1.055f, 2.4);
        }
    }
    private static float lin(int c) { return LIN[c]; }
    private static float f(float t) { return t > .008856f ? (float) Math.cbrt(t) : 7.787f * t + 16f / 116; }
    private static float dist(float[][] c, int i, int j) {
        float l = c[0][i] - c[0][j], a = c[1][i] - c[1][j], b = c[2][i] - c[2][j];
        return (float) Math.sqrt(l * l + a * a + b * b);
    }

    /** Keep only the middle of the art, which drops outer plates and decoration at the edges. */
    public static int[] zoom(int[] px, int n, float part) {
        int[] o = new int[n * n];
        for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++) {
                float u = n * (1 - part) / 2 + x * part, v = n * (1 - part) / 2 + y * part;
                int x0 = (int) u, y0 = (int) v, x1 = Math.min(n - 1, x0 + 1), y1 = Math.min(n - 1, y0 + 1);
                float fx = u - x0, fy = v - y0;
                for (int s = 0; s < 32; s += 8) {
                    float top = (px[y0 * n + x0] >>> s & 255) * (1 - fx) + (px[y0 * n + x1] >>> s & 255) * fx;
                    float low = (px[y1 * n + x0] >>> s & 255) * (1 - fx) + (px[y1 * n + x1] >>> s & 255) * fx;
                    o[y * n + x] |= Math.round(top * (1 - fy) + low * fy) << s;
                }
            }
        return o;
    }

    public static float[] split(int[] px, int n) {
        float[][] lab = new float[3][n * n];
        float[] alpha = new float[n * n];
        boolean[] inside = new boolean[n * n];
        for (int i = 0; i < n * n; i++) {
            float r = lin(px[i] >> 16 & 255), g = lin(px[i] >> 8 & 255), b = lin(px[i] & 255);
            float x = f((.4124f * r + .3576f * g + .1805f * b) / .9505f), y = f(.2126f * r + .7152f * g + .0722f * b);
            float z = f((.0193f * r + .1192f * g + .9505f * b) / 1.089f);
            lab[0][i] = 116 * y - 16; lab[1][i] = 500 * (x - y); lab[2][i] = 200 * (y - z);
            alpha[i] = (px[i] >>> 24) / 255f;
            inside[i] = alpha[i] > .5f;
        }
        boolean[] solid = fill(inside, n);
        int[] box = box(solid, n);
        boolean plate = box[0] >= .72f * box[1] * box[2] && box[0] >= .25f * n * n;
        float[] out = plate ? segment(lab, solid, n, 0) : alpha;   // a free-standing logo is already a symbol
        descatter(out, n);
        denoise(out, n);
        despeckle(out, n);
        thicken(out, n);
        if (sum(out) < .012f * n * n) out = otsu(lab[0], solid);
        return out;
    }

    private static float[] segment(float[][] lab, boolean[] region, int n, int depth) {
        boolean[] core = erode(region, n, Math.max(3, n / 60));
        HashMap<Integer, int[]> bins = new HashMap<>();
        int[] best = {0, 0};
        int area = 0;
        for (int i = 0; i < n * n; i++) {
            if (region[i]) area++;
            if (!region[i] || core[i]) continue;
            int key = ((int) (lab[0][i] / 8) << 16) | ((int) ((lab[1][i] + 128) / 10) << 8) | (int) ((lab[2][i] + 128) / 10);
            int[] v = bins.get(key);
            if (v == null) bins.put(key, v = new int[]{0, i});
            if (++v[0] > best[0]) best = v;
        }
        int seed = best[1];
        // flood the background in from the edge; follows gradients, stops at sharp edges
        int[] from = new int[n * n];
        java.util.Arrays.fill(from, -1);
        int[] q = new int[n * n];
        int head = 0, tail = 0;
        for (int i = 0; i < n * n; i++)
            if (region[i] && !core[i] && dist(lab, i, seed) < 14) { from[i] = i; q[tail++] = i; }
        int[] step = {-1, 1, -n, n};
        while (head < tail) {
            int p = q[head++];
            for (int s : step) {
                int k = p + s;
                if (k < 0 || k >= n * n || !region[k] || from[k] >= 0) continue;
                if (dist(lab, k, p) < 515f / n && dist(lab, k, seed) < 45) { from[k] = k; q[tail++] = k; }
            }
        }
        int bg = tail;
        if (bg < .12f * area) return otsu(lab[0], region);
        // fit a flat gradient to the background, so shading behind the symbol doesn't count as symbol
        boolean[] use = new boolean[n * n];
        for (int i = 0; i < n * n; i++) use[i] = from[i] == i;
        double[][] plane = fit3(lab, use, n);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < n * n; i++) use[i] &= off(lab, plane, i, n) < 7;
            plane = fit3(lab, use, n);
        }
        float[] d = new float[n * n];
        float max = 24;
        for (int i = 0; i < n * n; i++) {
            if (!region[i]) continue;
            float t = off(lab, plane, i, n);
            d[i] = from[i] == i && t < 14 ? 0 : t;
            max = Math.max(max, d[i]);
        }
        int[] hist = new int[256];
        int count = 0, seen = 0, top = 0;
        for (int i = 0; i < n * n; i++) if (region[i] && d[i] > 3) { hist[Math.min(255, (int) d[i])]++; count++; }
        while (top < 255 && seen < .97f * count) seen += hist[top++];
        float lo = Math.max(4, Math.min(8, top * .3f)), hi = Math.max(10, Math.min(22, top * .7f));
        float[] out = new float[n * n];
        for (int i = 0; i < n * n; i++)
            out[i] = smooth(lo, hi, d[i]) * (.5f + .5f * Math.min(1, d[i] / (.85f * max)));
        // a plate drawn inside the icon (box within a box): look inside it for the real symbol
        boolean[] mark = new boolean[n * n];
        for (int i = 0; i < n * n; i++) mark[i] = out[i] > .35f;
        boolean[] solid = largest(fill(mark, n), n);
        int[] box = box(solid, n);
        if (depth < 2 && box[0] > .87f * box[1] * box[2] && Math.abs(box[1] - box[2]) < .12f * box[1] && thick(mark, solid, n) && box[1] > .38f * n && box[2] > .38f * n) {
            float[] in = segment(lab, erode(solid, n, Math.max(3, n / 60)), n, depth + 1);
            if (sum(in) > .025f * box[0]) return in;
        }
        if (sum(out) > .6f * area)
            for (int i = 0; i < n * n; i++) out[i] = region[i] ? 1 - out[i] : 0;
        return out;
    }

    private static double det(double[][] m) {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
                + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    }
    private static float off(float[][] lab, double[][] plane, int i, int n) {
        double x = (i % n) / (double) n, y = (i / n) / (double) n, t = 0;
        for (int c = 0; c < 3; c++) {
            double e = lab[c][i] - (plane[c][0] + plane[c][1] * x + plane[c][2] * y);
            t += e * e;
        }
        return (float) Math.sqrt(t);
    }
    private static double[][] fit3(float[][] lab, boolean[] use, int n) {
        double[][] a = new double[3][3], b = new double[3][3], out = new double[3][3];
        for (int i = 0; i < n * n; i++) {
            if (!use[i]) continue;
            double[] v = {1, (i % n) / (double) n, (i / n) / (double) n};
            for (int r = 0; r < 3; r++) {
                for (int k = 0; k < 3; k++) a[r][k] += v[r] * v[k];
                for (int c = 0; c < 3; c++) b[c][r] += v[r] * lab[c][i];
            }
        }
        double whole = det(a);
        for (int c = 0; c < 3; c++) {
            if (Math.abs(whole) < 1e-6) { out[c][0] = b[c][0] / Math.max(1, a[0][0]); continue; }
            for (int k = 0; k < 3; k++) {
                double[][] m = {a[0].clone(), a[1].clone(), a[2].clone()};
                for (int r = 0; r < 3; r++) m[r][k] = b[c][r];
                out[c][k] = det(m) / whole;
            }
        }
        return out;
    }

    private static boolean thick(boolean[] mark, boolean[] solid, int n) {
        boolean[] a = erode(solid, n, n / 14), b = erode(solid, n, n / 12);
        int band = 0, on = 0;
        for (int i = 0; i < n * n; i++)
            if (a[i] && !b[i]) { band++; if (mark[i]) on++; }
        return on > .6f * band;
    }
    /** Remove dense speckle texture (sparkles, noise) when a clean symbol remains without it. */
    private static void denoise(float[] m, int n) {
        float[] edge = new float[n * n];
        for (int i = n; i < n * n - n; i++)
            if (m[i] > .3f && (m[i - 1] <= .3f || m[i + 1] <= .3f || m[i - n] <= .3f || m[i + n] <= .3f)) edge[i] = 1;
        float[] dense = blur(edge, n, n / 36);
        float all = sum(m), keep = 0;
        for (int i = 0; i < n * n; i++) {
            int edgeGap = Math.min(Math.min(i % n, n - 1 - i % n), Math.min(i / n, n - 1 - i / n));
            if (edgeGap > .24f * n) dense[i] = 0;
            if (dense[i] <= .19f) keep += m[i];
        }
        if (keep > .97f * all || keep < .4f * all) return;
        for (int i = 0; i < n * n; i++) if (dense[i] > .19f) m[i] = 0;
    }

    /** Art scattered with sparkles: a morphological opening removes the dots and keeps the strokes. */
    private static void descatter(float[] m, int n) {
        boolean[] on = new boolean[n * n];
        for (int i = 0; i < n * n; i++) on[i] = m[i] > .3f;
        int tiny = 0;
        for (int[] p : parts(on, n)) if (p.length < n * n * .0006f) tiny++;
        boolean[] gaps = new boolean[n * n];
        for (int i = 0; i < n * n; i++) gaps[i] = !on[i];
        for (int[] p : parts(gaps, n)) if (p.length < n * n * .0006f) tiny++;
        if (tiny < 40) return;
        int r = Math.max(2, n / 48);
        boolean[] core = erode(on, n, r), off = new boolean[n * n];
        for (int i = 0; i < n * n; i++) off[i] = !core[i];
        boolean[] far = erode(off, n, r + 1);
        for (int i = 0; i < n * n; i++) if (far[i]) m[i] = 0;
    }

    /** Refraction mesh: x, y, then how far outward to sample from, for rings from the rim inward. */
    public static float[] lens(int w, int h, float k) {
        float c = .3f * k;
        float[][] q = {{w - k, 0, w - c, 0, w, c, w, k}, {w, h - k, w, h - c, w - c, h, w - k, h},
                {k, h, c, h, 0, h - c, 0, h - k}, {0, k, 0, c, c, 0, k, 0}};
        float[] bx = new float[100], by = new float[100];
        for (int e = 0; e < 4; e++)
            for (int j = 0; j < 25; j++) {
                float t = j / 24f, u = 1 - t;
                bx[e * 25 + j] = u * u * u * q[e][0] + 3 * u * u * t * q[e][2] + 3 * u * t * t * q[e][4] + t * t * t * q[e][6];
                by[e * 25 + j] = u * u * u * q[e][1] + 3 * u * u * t * q[e][3] + 3 * u * t * t * q[e][5] + t * t * t * q[e][7];
            }
        float min = Math.min(260, Math.min(w, h));
        float[] inset = {0, .025f, .055f, .095f, .15f, .22f}, o = new float[601 * 4];
        for (int r = 0; r < 6; r++)
            for (int i = 0; i < 100; i++) {
                float d = inset[r] * min, tx = bx[(i + 1) % 100] - bx[(i + 99) % 100], ty = by[(i + 1) % 100] - by[(i + 99) % 100];
                float len = (float) Math.sqrt(tx * tx + ty * ty) + 1e-6f, fall = Math.max(0, 1 - d / (.22f * min)), push = .44f * min * fall * fall;
                int a = (r * 100 + i) * 4;
                o[a] = w / 2f + (bx[i] - w / 2f) * (w - 2 * d) / w;
                o[a + 1] = h / 2f + (by[i] - h / 2f) * (h - 2 * d) / h;
                o[a + 2] = ty / len * push;
                o[a + 3] = -tx / len * push;
            }
        o[2400] = w / 2f;
        o[2401] = h / 2f;
        return o;
    }
    public static short[] triangles() {
        short[] t = new short[3300];
        int a = 0;
        for (int r = 0; r < 6; r++)
            for (int i = 0; i < 100; i++) {
                int p = r * 100 + i, p1 = r * 100 + (i + 1) % 100;
                if (r == 5) { t[a++] = (short) p; t[a++] = (short) p1; t[a++] = 600; continue; }
                for (int v : new int[]{p, p1, p + 100, p1, p1 + 100, p + 100}) t[a++] = (short) v;
            }
        return t;
    }

    /** Hairline drawings are fattened so they can carry a glass edge. */
    private static void thicken(float[] m, int n) {
        int on = 0, edge = 0;
        for (int i = n; i < n * n - n; i++)
            if (m[i] > .3f) { on++; if (m[i - 1] <= .3f || m[i + 1] <= .3f || m[i - n] <= .3f || m[i + n] <= .3f) edge++; }
        if (on == 0 || edge < .26f * on) return;
        for (int pass = 0; pass < n / 150 + 1; pass++) {
            float[] src = m.clone();
            for (int i = n; i < n * n - n; i++)
                m[i] = Math.max(src[i], Math.max(Math.max(src[i - 1], src[i + 1]), Math.max(src[i - n], src[i + n])));
        }
    }

    /** A night sky with fireworks: fine bright streaks that show the glass bending light. */
    public static int[] fireworks(int w, int h) {
        int[] o = new int[w * h];
        java.util.Arrays.fill(o, 0xff070505);
        java.util.Random r = new java.util.Random(5);
        float[][] bursts = {{.5f, .2f, .62f}, {.72f, .46f, .5f}, {.2f, .55f, .55f}, {.55f, .8f, .6f}, {.1f, .12f, .4f}, {.95f, .93f, .5f}};
        for (float[] b : bursts) {
            boolean cool = r.nextFloat() < .3f;
            for (int ray = 0; ray < 70; ray++) {
                double a = r.nextDouble() * 6.283;
                float len = w * b[2] * (.55f + .45f * r.nextFloat());
                for (float t = .12f; t < 1; t += .9f / len) {
                    int x = (int) (w * b[0] + Math.cos(a) * len * t), y = (int) (h * b[1] + Math.sin(a) * len * t + .22f * len * t * t);
                    if (x < 0 || y < 0 || x >= w - 1 || y >= h - 1) continue;
                    float glow = (1 - .5f * t) * (r.nextFloat() < .25f ? 1 : .55f) * (t > .3f ? 1 : t / .3f);
                    for (int q = 0; q < 4; q++) {
                        int i = (y + q / 2) * w + x + q % 2, p = o[i];
                        float k = glow * (q == 0 ? 1 : .4f);
                        o[i] = 0xff000000 | Math.min(255, (p >> 16 & 255) + (int) ((cool ? 170 : 215) * k)) << 16
                                | Math.min(255, (p >> 8 & 255) + (int) ((cool ? 195 : 160) * k)) << 8
                                | Math.min(255, (p & 255) + (int) ((cool ? 230 : 105) * k));
                    }
                }
            }
        }
        return o;
    }

    private static float[] otsu(float[] l, boolean[] region) {
        int[] h = new int[101];
        int total = 0;
        double all = 0;
        for (int i = 0; i < l.length; i++)
            if (region[i]) { int v = Math.max(0, Math.min(100, (int) l[i])); h[v]++; total++; all += v; }
        double left = 0, score = -1;
        int count = 0, cut = 50, below = 0;
        for (int t = 0; t < 101; t++) {
            count += h[t]; left += (double) t * h[t];
            if (count == 0 || count == total) continue;
            double m = left / count - (all - left) / (total - count), s = m * m * count * (total - count);
            if (s > score) { score = s; cut = t; below = count; }
        }
        float sign = below < total / 2 ? -1 : 1;   // the smaller side is the symbol
        float[] out = new float[l.length];
        for (int i = 0; i < l.length; i++) if (region[i]) out[i] = smooth(-4, 4, sign * (l[i] - cut - .5f));
        return out;
    }

    private static boolean[] fill(boolean[] mask, int n) {
        boolean[] open = new boolean[n * n];
        int[] q = new int[n * n], step = {-1, 1, -n, n};
        int head = 0, tail = 0;
        for (int i = 0; i < n * n; i++)
            if (!mask[i] && (i < n || i >= n * (n - 1) || i % n == 0 || i % n == n - 1)) { open[i] = true; q[tail++] = i; }
        while (head < tail) {
            int p = q[head++];
            for (int s : step) {
                int k = p + s;
                if (k >= 0 && k < n * n && !mask[k] && !open[k]) { open[k] = true; q[tail++] = k; }
            }
        }
        boolean[] solid = new boolean[n * n];
        for (int i = 0; i < n * n; i++) solid[i] = !open[i];
        return solid;
    }
    private static boolean[] erode(boolean[] m, int n, int r) {
        boolean[] o = new boolean[n * n];
        for (int y = r; y < n - r; y++)
            for (int x = r; x < n - r; x++) {
                int i = y * n + x;
                o[i] = m[i] && m[i - r] && m[i + r] && m[i - r * n] && m[i + r * n];
            }
        return o;
    }
    private static int[] box(boolean[] m, int n) {
        int c = 0, x0 = n, y0 = n, x1 = -1, y1 = -1;
        for (int i = 0; i < n * n; i++)
            if (m[i]) {
                c++;
                x0 = Math.min(x0, i % n); x1 = Math.max(x1, i % n); y0 = Math.min(y0, i / n); y1 = Math.max(y1, i / n);
            }
        return new int[]{c, Math.max(0, x1 - x0 + 1), Math.max(0, y1 - y0 + 1), x0, y0};
    }
    private static float sum(float[] a) { float s = 0; for (float v : a) s += v; return s; }

    private static java.util.List<int[]> parts(boolean[] m, int n) {
        boolean[] seen = new boolean[n * n];
        int[] q = new int[n * n];
        java.util.List<int[]> list = new java.util.ArrayList<>();
        for (int i = 0; i < n * n; i++) {
            if (seen[i] || !m[i]) continue;
            int head = 0, tail = 0;
            q[tail++] = i; seen[i] = true;
            while (head < tail) {
                int p = q[head++];
                for (int k : new int[]{p - 1, p + 1, p - n, p + n})
                    if (k >= 0 && k < n * n && !seen[k] && m[k]) { seen[k] = true; q[tail++] = k; }
            }
            list.add(java.util.Arrays.copyOf(q, tail));
        }
        return list;
    }
    private static boolean[] largest(boolean[] m, int n) {
        int[] best = new int[0];
        for (int[] p : parts(m, n)) if (p.length > best.length) best = p;
        boolean[] o = new boolean[n * n];
        for (int i : best) o[i] = true;
        return o;
    }
    /** Drop specks, and decoration that runs off the edge when a centred symbol exists. */
    private static void despeckle(float[] m, int n) {
        boolean[] on = new boolean[n * n];
        for (int i = 0; i < n * n; i++) on[i] = m[i] > .3f;
        java.util.List<int[]> list = parts(on, n);
        boolean[] off = new boolean[list.size()];
        int margin = n / 23;
        float inner = 0, outer = 0;
        for (int c = 0; c < list.size(); c++) {
            for (int p : list.get(c))
                off[c] |= p % n < margin || p % n >= n - margin || p / n < margin || p / n >= n - margin;
            if (off[c]) outer += list.get(c).length; else inner += list.get(c).length;
        }
        boolean drop = inner > .01f * n * n && inner >= .4f * outer;
        for (int c = 0; c < list.size(); c++)
            if (list.get(c).length < n * n * .0004f || (drop && off[c]))
                for (int p : list.get(c)) m[p] = 0;
    }

    /** Centre the symbol and give every icon the same optical size. */
    public static float[] fit(float[] m, int n) {
        boolean[] on = new boolean[n * n];
        for (int i = 0; i < n * n; i++) on[i] = m[i] > .3f;
        int[] b = box(on, n);
        if (b[0] == 0 || (b[1] > .93f * n && b[2] > .93f * n)) return m;
        float s = Math.min(2.2f, .68f * n / Math.max(b[1], b[2])), cx = b[3] + b[1] / 2f, cy = b[4] + b[2] / 2f;
        float[] o = new float[n * n];
        for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++) {
                float u = (x - n / 2f) / s + cx, v = (y - n / 2f) / s + cy;
                int x0 = (int) Math.floor(u), y0 = (int) Math.floor(v);
                if (x0 < 0 || y0 < 0 || x0 >= n - 1 || y0 >= n - 1) continue;
                float fx = u - x0, fy = v - y0;
                int i = y0 * n + x0;
                o[y * n + x] = (m[i] * (1 - fx) + m[i + 1] * fx) * (1 - fy) + (m[i + n] * (1 - fx) + m[i + n + 1] * fx) * fy;
            }
        return o;
    }

    private static float[] blur(float[] a, int n, int r) {
        float[] t = new float[n * n], o = new float[n * n];
        for (int pass = 0; pass < 2; pass++) {
            float[] in = pass == 0 ? a : t, out = pass == 0 ? t : o;
            int step = pass == 0 ? 1 : n, line = pass == 0 ? n : 1;
            for (int l = 0; l < n; l++) {
                float sum = 0;
                for (int k = -r; k <= r; k++) sum += in[l * line + Math.max(0, Math.min(n - 1, k)) * step];
                for (int k = 0; k < n; k++) {
                    out[l * line + k * step] = sum / (2 * r + 1);
                    sum += in[l * line + Math.min(n - 1, k + r + 1) * step] - in[l * line + Math.max(0, k - r) * step];
                }
            }
        }
        return o;
    }

    /** One sheet of glass over the buffers: bevel, hairline highlight and, if raised, its own shadow. */
    private static void paint(float[] mask, int m, float[][] p, boolean raised) {
        float[] d = new float[m * m];
        for (int i = 0; i < m * m; i++) d[i] = mask[i] > .3f ? 1e4f : 0;
        for (int y = 1; y < m - 1; y++)
            for (int x = 1; x < m - 1; x++) {
                int i = y * m + x;
                d[i] = Math.min(d[i], Math.min(Math.min(d[i - 1] + 1, d[i - m] + 1), Math.min(d[i - m - 1] + 1.41f, d[i - m + 1] + 1.41f)));
            }
        for (int y = m - 2; y > 0; y--)
            for (int x = m - 2; x > 0; x--) {
                int i = y * m + x;
                d[i] = Math.min(d[i], Math.min(Math.min(d[i + 1] + 1, d[i + m] + 1), Math.min(d[i + m + 1] + 1.41f, d[i + m - 1] + 1.41f)));
            }
        float[] h = blur(blur(mask, m, m / 80), m, m / 80);
        float[] cast = raised ? blur(mask, m, m / 60) : null;
        int drop = m / 80;
        for (int y = 1; y < m - 1; y++)
            for (int x = 1; x < m - 1; x++) {
                int i = y * m + x;
                float v = mask[i];
                if (raised && y > drop) {
                    float keep = 1 - .34f * cast[i - drop * m] * (1 - v);
                    p[0][i] *= keep; p[1][i] *= keep; p[2][i] *= keep;
                }
                if (v <= .01f) continue;
                float gx = h[i + 1] - h[i - 1], gy = h[i + m] - h[i - m], len = (float) Math.sqrt(gx * gx + gy * gy) + 1e-6f;
                float nx = -gx / len, ny = -gy / len, facing = -.35f * nx - .94f * ny;
                float lit = facing > 0 ? facing * facing : .55f * facing * facing;
                float rim = Math.min(1, (float) Math.exp(-(d[i] - 1) / (m * .0062f)) * (.42f + .75f * lit));
                float t = Math.max(0, Math.min(1, (y / (float) m - .2f) / .6f));
                float dim = 1 - .13f * (float) Math.exp(-d[i] / (m * .022f)) * Math.max(0, ny);
                float cr = (211 - 38 * t) * dim, cg = (167 - 40 * t) * dim, cb = (136 - 39 * t) * dim;
                p[0][i] = (cr + (255 - cr) * rim) * v + p[0][i] * (1 - v);
                p[1][i] = (cg + (233 - cg) * rim) * v + p[1][i] * (1 - v);
                p[2][i] = (cb + (212 - cb) * rim) * v + p[2][i] * (1 - v);
                p[3][i] = v + p[3][i] * (1 - v);
            }
    }

    /** Glass symbol with soft shadow. Takes a mask at size m, returns ARGB at m/2 (smooth edges). */
    public static int[] bevel(float[] mask, int m) {
        float[] shadow = blur(blur(mask, m, m / 45), m, m / 45);
        float[][] p = new float[4][m * m];
        int drop = m / 60;
        for (int i = drop * m; i < m * m; i++) {
            float a = .42f * shadow[i - drop * m];
            p[0][i] = 35 * a; p[1][i] = 10 * a; p[3][i] = a;
        }
        // two sheets only for clearly two-tone art: judge smoothed tones away from the outline
        float[] tone = blur(mask, m, m / 120);
        int all = 0, strong = 0, between = 0, gap = m / 50;
        for (int i = gap * m; i < m * m - gap * m; i++) {
            if (mask[i - gap] <= .3f || mask[i + gap] <= .3f || mask[i - gap * m] <= .3f || mask[i + gap * m] <= .3f) continue;
            all++;
            if (tone[i] > .86f) strong++;
            else if (tone[i] > .76f) between++;
        }
        if (strong > .2f * all && strong < .8f * all && between < .08f * all) {
            float[] back = new float[m * m], front = new float[m * m];
            for (int i = 0; i < m * m; i++) {
                back[i] = Math.min(mask[i], .62f);
                front[i] = smooth(.78f, .84f, tone[i]) * smooth(.3f, .7f, mask[i]);
            }
            paint(back, m, p, false);
            paint(front, m, p, true);
        } else paint(mask, m, p, false);
        float[] pr = p[0], pg = p[1], pb = p[2], pa = p[3];
        int n = m / 2;
        int[] out = new int[n * n];
        for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++) {
                int i = 2 * y * m + 2 * x;
                float a = pa[i] + pa[i + 1] + pa[i + m] + pa[i + m + 1];
                if (a < .01f) continue;
                int r = Math.min(255, (int) ((pr[i] + pr[i + 1] + pr[i + m] + pr[i + m + 1]) / a));
                int g = Math.min(255, (int) ((pg[i] + pg[i + 1] + pg[i + m] + pg[i + m + 1]) / a));
                int b = Math.min(255, (int) ((pb[i] + pb[i + 1] + pb[i + m] + pb[i + m + 1]) / a));
                float u = Math.abs(2f * x + 1 - n) / n, v = Math.abs(2f * y + 1 - n) / n;
                float edge = (float) Math.pow(Math.pow(u, 4.6) + Math.pow(v, 4.6), 1 / 4.6);
                a *= Math.max(0, Math.min(1, (.965f - edge) * n / 2 + .5f));
                out[y * n + x] = Math.min(255, (int) (a * 63.75f)) << 24 | r << 16 | g << 8 | b;
            }
        return out;
    }

    /** The app's one-colour layer as a mask, or null when it is empty or just a filled block. */
    public static float[] mono(int[] px) {
        float[] m = new float[px.length];
        int on = 0;
        for (int i = 0; i < px.length; i++) { m[i] = (px[i] >>> 24) / 255f; if (m[i] > .5f) on++; }
        int w = (int) Math.sqrt(px.length), edge = 0;
        for (int i = w; i < px.length - w; i++)
            if (m[i] > .5f && (m[i - 1] <= .5f || m[i + 1] <= .5f || m[i - w] <= .5f || m[i + w] <= .5f)) edge++;
        // hairline-only layers read as scratches: split the full art instead
        return on > .02f * px.length && on < .6f * px.length && edge < .22f * on ? m : null;
    }

    /** The icon's own foreground layer, when it holds a free symbol; else null. */
    public static float[] foreground(int[] px, int n) {
        int on = 0, edge = n / 40;
        for (int i = 0; i < n * n; i++) {
            if ((px[i] >>> 24) <= 128) continue;
            if (i % n < edge || i % n >= n - edge || i / n < edge || i / n >= n - edge) return null;
            on++;
        }
        return on > .03f * n * n && on < .5f * n * n ? split(px, n) : null;
    }

    /** style 0: split the art; 1: split the middle only; 2: plain shape. */
    public static int[] icon(int[] px, int m, int style) {
        float[] mask;
        if (style == 2) {
            mask = new float[px.length];
            for (int i = 0; i < px.length; i++) mask[i] = (px[i] >>> 24) / 255f;
        } else mask = split(style == 1 ? zoom(px, m, .68f) : px, m);
        return bevel(fit(mask, m), m);
    }

    /** Rim light and edge shading of the glass tile, fitted to pixel readings of the reference. */
    public static int[] frame(int w, int ht, float k, float s) {
        float c = .3f * k;
        float[][] corner = {{w - k, 0, w - c, 0, w, c, w, k}, {w, ht - k, w, ht - c, w - c, ht, w - k, ht},
                {k, ht, c, ht, 0, ht - c, 0, ht - k}, {0, k, 0, c, c, 0, k, 0}};
        float[] px = new float[100], py = new float[100];
        for (int q = 0; q < 4; q++)
            for (int j = 0; j < 25; j++) {
                float t = j / 24f, u = 1 - t;
                float[] p = corner[q];
                px[q * 25 + j] = u * u * u * p[0] + 3 * u * u * t * p[2] + 3 * u * t * t * p[4] + t * t * t * p[6];
                py[q * 25 + j] = u * u * u * p[1] + 3 * u * u * t * p[3] + 3 * u * t * t * p[5] + t * t * t * p[7];
            }
        int[] out = new int[w * ht];
        for (int y = 0; y < ht; y++)
            for (int x = 0; x < w; x++) {
                if (x > k && x < w - k && y > 17 * s && y < ht - 17 * s) continue;
                float X = x + .5f, Y = y + .5f, best = 1e9f, qx = 0, qy = 0;
                boolean in = true;
                for (int i = 0; i < 100; i++) {
                    float ax = px[i], ay = py[i], bx = px[(i + 1) % 100] - ax, by = py[(i + 1) % 100] - ay;
                    float len = bx * bx + by * by;
                    if (len < 1e-6f) continue;
                    if (bx * (Y - ay) - by * (X - ax) < 0) in = false;
                    float t = Math.max(0, Math.min(1, ((X - ax) * bx + (Y - ay) * by) / len));
                    float dx = ax + bx * t - X, dy = ay + by * t - Y, dd = dx * dx + dy * dy;
                    if (dd < best) { best = dd; qx = dx; qy = dy; }
                }
                float d = (float) Math.sqrt(best), cover = Math.max(0, Math.min(1, (in ? d : -d) + .5f));
                if (cover == 0 || d > 16 * s) continue;
                float nx = qx / (d + 1e-6f), ny = qy / (d + 1e-6f);
                float side = nx * nx, top = ny < 0 ? ny * ny : 0, low = ny > 0 ? ny * ny : 0;
                float g1 = Math.max(0, (-nx - ny) * .707f), g2 = Math.max(0, (nx + ny) * .707f);
                float glint = g1 * g1 * g1 * g1 + .8f * g2 * g2 * g2 * g2, band = (d - 3 * s) / s;
                float light = top * .18f * (float) Math.exp(-d / (3.4f * s)) + low * .12f * (float) Math.exp(-d / (3f * s))
                        + side * .07f * (float) Math.exp(-band * band) + glint * .58f * (float) Math.exp(-d / (2f * s)) + .2f * (float) Math.exp(-d / (1.4f * s));
                float dark = side * .3f * (1 - smooth(s, 2.6f * s, d)) + .08f * (1 - smooth(0, 1.6f * s, d));
                light = Math.min(1, light);
                float a = light + dark * (1 - light);
                if (a <= .002f) continue;
                int r = (int) ((28 * dark * (1 - light) + 255 * light) / a);
                int g = (int) ((6 * dark * (1 - light) + 222 * light) / a);
                int b = (int) (198 * light / a);
                out[y * w + x] = (int) (255 * a * cover) << 24 | r << 16 | g << 8 | b;
            }
        return out;
    }

    private static float noise(float x, float y) {
        int X = (int) Math.floor(x), Y = (int) Math.floor(y);
        float fx = x - X, fy = y - Y;
        fx = fx * fx * (3 - 2 * fx); fy = fy * fy * (3 - 2 * fy);
        return (hash(X, Y) * (1 - fx) + hash(X + 1, Y) * fx) * (1 - fy) + (hash(X, Y + 1) * (1 - fx) + hash(X + 1, Y + 1) * fx) * fy;
    }
    private static float hash(int x, int y) {
        int h = x * 374761393 + y * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        return ((h ^ (h >>> 16)) & 0xffff) / 65535f;
    }
    private static void blot(int[] o, int w, int h, float cx, float cy, float rx, float ry, float angle) {
        float ca = (float) Math.cos(angle), sa = (float) Math.sin(angle);
        for (int y = Math.max(0, (int) (cy - rx - 1)); y < Math.min(h, cy + rx + 1); y++)
            for (int x = Math.max(0, (int) (cx - rx - 1)); x < Math.min(w, cx + rx + 1); x++) {
                float u = ((x - cx) * ca + (y - cy) * sa) / rx, v = (-(x - cx) * sa + (y - cy) * ca) / ry;
                float a = Math.min(1, (1 - (float) Math.sqrt(u * u + v * v)) * ry);
                if (a <= 0) continue;
                int p = o[y * w + x];
                o[y * w + x] = 0xff000000 | (int) ((p >> 16 & 255) * (1 - a) + 30 * a) << 16
                        | (int) ((p >> 8 & 255) * (1 - a) + 22 * a) << 8 | (int) ((p & 255) * (1 - a) + 14 * a);
            }
    }
    private static void branch(int[] o, int w, int h, java.util.Random r, float x, float y, float angle, float len, float thick) {
        float x2 = x + (float) Math.cos(angle) * len, y2 = y + (float) Math.sin(angle) * len;
        blot(o, w, h, (x + x2) / 2, (y + y2) / 2, len * .62f, thick, angle);
        if (thick > w * .0035f) {
            branch(o, w, h, r, x2, y2, angle - .25f - r.nextFloat() * .55f, len * .76f, thick * .64f);
            branch(o, w, h, r, x2, y2, angle + .25f + r.nextFloat() * .55f, len * .76f, thick * .64f);
        }
        if (thick < w * .012f)
            for (int i = 0; i < 26; i++)
                blot(o, w, h, x2 + (float) r.nextGaussian() * w * .026f, y2 + (float) r.nextGaussian() * w * .022f,
                        w * (.006f + .008f * r.nextFloat()), w * (.0032f + .003f * r.nextFloat()), r.nextFloat() * 3.1f);
    }

    /** Dusk sky with soft clouds, film grain and a tree, like the reference. */
    public static int[] wallpaper(int w, int h) {
        float[][] sky = {{0, 147, 112, 93}, {.35f, 172, 130, 110}, {.62f, 204, 156, 132}, {.82f, 176, 126, 102}, {1, 104, 70, 52}};
        int[] o = new int[w * h];
        for (int y = 0; y < h; y++) {
            float t = y / (float) h;
            int j = 1;
            while (j < 4 && t > sky[j][0]) j++;
            float f = (t - sky[j - 1][0]) / (sky[j][0] - sky[j - 1][0]);
            for (int x = 0; x < w; x++) {
                float u = x / (float) w * 3, v = y / (float) w * 7;
                float n = noise(u, v) * .5f + noise(u * 2.1f, v * 2.1f) * .27f + noise(u * 4.3f, v * 4.3f) * .15f + noise(u * 9, v * 9) * .08f;
                float cloud = smooth(.46f, .78f, n) * .75f * (1 - smooth(.7f, .95f, t)), grain = (hash(x, y) - .5f) * 8;
                int[] c = new int[3];
                for (int k = 0; k < 3; k++) {
                    float base = sky[j - 1][k + 1] + (sky[j][k + 1] - sky[j - 1][k + 1]) * f;
                    float tone = base + ((k == 0 ? 232 : k == 1 ? 198 : 176) - base) * cloud + grain;
                    c[k] = Math.max(0, Math.min(255, (int) tone));
                }
                o[y * w + x] = 0xff000000 | c[0] << 16 | c[1] << 8 | c[2];
            }
        }
        java.util.Random r = new java.util.Random(11);
        branch(o, w, h, r, w * 1.04f, h * .98f, -2.15f, w * .2f, w * .022f);
        branch(o, w, h, r, w * 1.05f, h * .74f, -2.75f, w * .12f, w * .012f);
        branch(o, w, h, r, -w * .05f, h * 1.02f, -.75f, w * .12f, w * .014f);
        return o;
    }
}
