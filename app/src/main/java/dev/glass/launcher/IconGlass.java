package dev.glass.launcher;

import java.util.ArrayDeque;
import java.util.HashMap;

/** Splits a flat icon into its symbol and shades it as glass. Plain Java, no AI, testable off-device. */
public final class IconGlass {
    private static float smooth(float a, float b, float v) {
        float t = Math.max(0, Math.min(1, (v - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }
    private static float lin(int c) {
        float v = c / 255f;
        return v <= .04045f ? v / 12.92f : (float) Math.pow((v + .055f) / 1.055f, 2.4);
    }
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
        despeckle(out, n);
        if (sum(out) < .012f * n * n) out = otsu(lab[0], solid);
        return out;
    }

    private static float[] segment(float[][] lab, boolean[] region, int n, int depth) {
        boolean[] core = erode(region, n, 3);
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
        ArrayDeque<Integer> q = new ArrayDeque<>();
        for (int i = 0; i < n * n; i++)
            if (region[i] && !core[i] && dist(lab, i, seed) < 14) { from[i] = i; q.add(i); }
        int bg = q.size();
        int[] step = {-1, 1, -n, n};
        while (!q.isEmpty()) {
            int p = q.poll();
            for (int s : step) {
                int k = p + s;
                if (k < 0 || k >= n * n || !region[k] || from[k] >= 0) continue;
                if (dist(lab, k, p) < 2.8f && dist(lab, k, seed) < 45) { from[k] = k; q.add(k); bg++; }
            }
        }
        if (bg < .12f * area) return otsu(lab[0], region);
        // fit a flat gradient to the background, so shading behind the symbol doesn't count as symbol
        double[][] plane = fit3(lab, from, n);
        float[] d = new float[n * n];
        float max = 24;
        for (int i = 0; i < n * n; i++) {
            if (!region[i] || from[i] == i) continue;
            double x = (i % n) / (double) n, y = (i / n) / (double) n, t = 0;
            for (int c = 0; c < 3; c++) {
                double e = lab[c][i] - (plane[c][0] + plane[c][1] * x + plane[c][2] * y);
                t += e * e;
            }
            d[i] = (float) Math.sqrt(t);
            max = Math.max(max, d[i]);
        }
        float[] out = new float[n * n];
        for (int i = 0; i < n * n; i++)
            out[i] = smooth(8, 22, d[i]) * (.6f + .4f * Math.min(1, d[i] / (.85f * max)));
        // a plate drawn inside the icon (box within a box): look inside it for the real symbol
        boolean[] mark = new boolean[n * n];
        for (int i = 0; i < n * n; i++) mark[i] = out[i] > .35f;
        boolean[] solid = largest(fill(mark, n), n);
        int[] box = box(solid, n);
        if (depth < 2 && box[0] > .87f * box[1] * box[2] && Math.abs(box[1] - box[2]) < .12f * box[1] && box[1] > .38f * n && box[2] > .38f * n) {
            float[] in = segment(lab, erode(solid, n, 3), n, depth + 1);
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
    private static double[][] fit3(float[][] lab, int[] from, int n) {
        double[][] a = new double[3][3], b = new double[3][3], out = new double[3][3];
        for (int i = 0; i < n * n; i++) {
            if (from[i] != i) continue;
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
        ArrayDeque<Integer> q = new ArrayDeque<>();
        for (int i = 0; i < n * n; i++)
            if (!mask[i] && (i < n || i >= n * (n - 1) || i % n == 0 || i % n == n - 1)) { open[i] = true; q.add(i); }
        while (!q.isEmpty()) {
            int p = q.poll();
            for (int k : new int[]{p % n > 0 ? p - 1 : -1, p % n < n - 1 ? p + 1 : -1, p - n, p + n})
                if (k >= 0 && k < n * n && !mask[k] && !open[k]) { open[k] = true; q.add(k); }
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
    /** Drop specks, and ragged texture (sparkles, noise) when a clean shape is also there. */
    private static void despeckle(float[] m, int n) {
        boolean[] on = new boolean[n * n];
        for (int i = 0; i < n * n; i++) on[i] = m[i] > .3f;
        java.util.List<int[]> list = parts(on, n);
        boolean[] ragged = new boolean[list.size()];
        int clean = 0;
        for (int c = 0; c < list.size(); c++) {
            int edge = 0;
            boolean off = false;
            for (int p : list.get(c)) {
                off |= p % n < 8 || p % n > n - 9 || p / n < 8 || p / n > n - 9;
                if (p < n || p >= n * (n - 1) || !on[p - 1] || !on[(p + 1) % (n * n)] || !on[p - n] || !on[p + n]) edge++;
            }
            ragged[c] = edge > (off ? .07f : .42f) * list.get(c).length && list.get(c).length > n * n * .006f;
            if (!ragged[c] && !off) clean = Math.max(clean, list.get(c).length);
        }
        for (int c = 0; c < list.size(); c++) {
            int size = list.get(c).length;
            if (size < n * n * .0006f || (ragged[c] && size < 1.5f * clean))
                for (int p : list.get(c)) m[p] = 0;
        }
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

    /** Bevel the symbol: estimate its surface from a blur of the mask and light it from above and below. */
    public static int[] shade(float[] m, int n) {
        float[] h = m.clone();
        int r = Math.max(2, n / 70);
        for (int pass = 0; pass < 2; pass++) {
            float[] src = h.clone();
            boolean across = pass == 0;
            for (int y = 0; y < n; y++)
                for (int x = 0; x < n; x++) {
                    float t = 0;
                    for (int k = -r; k <= r; k++)
                        t += src[across ? y * n + Math.max(0, Math.min(n - 1, x + k)) : Math.max(0, Math.min(n - 1, y + k)) * n + x];
                    h[y * n + x] = t / (2 * r + 1);
                }
        }
        int[] out = new int[n * n];
        for (int y = 1; y < n - 1; y++)
            for (int x = 1; x < n - 1; x++) {
                int i = y * n + x;
                if (m[i] < .02f) continue;
                float gx = h[i + 1] - h[i - 1], gy = h[i + n] - h[i - n], g = (float) Math.sqrt(gx * gx + gy * gy);
                float edge = Math.min(1, g * r * 1.9f), ny = g > 0 ? -gy / g : 0, nx = g > 0 ? -gx / g : 0;
                float facing = -.45f * nx - .89f * ny;
                float lit = facing > 0 ? facing * facing : .6f * facing * facing;
                float rim = Math.min(1, edge * edge * (.15f + 1.05f * lit));
                float t = Math.max(0, Math.min(1, (y / (float) n - .18f) / .64f));
                float shade = 1 - .14f * edge * Math.max(0, ny);
                int cr = (int) ((212 - 42 * t) * shade * (1 - rim) + 255 * rim);
                int cg = (int) ((168 - 44 * t) * shade * (1 - rim) + 234 * rim);
                int cb = (int) ((137 - 42 * t) * shade * (1 - rim) + 214 * rim);
                int a = (int) (255 * Math.min(1, m[i] * (.95f + .5f * rim)));
                out[i] = a << 24 | cr << 16 | cg << 8 | cb;
            }
        return out;
    }
}
