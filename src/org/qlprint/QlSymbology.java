package org.qlprint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.qlprint.BrotherRaster.*;

/** Pure-Java 1D barcode and 2D QR/PDF417/MaxiCode symbology detection, quiet-zone healing, and aspect-ratio estimation. */
public final class QlSymbology {
    private QlSymbology() {}

    private static boolean matchFinder11311(int r0, int r1, int r2, int r3, int r4) {
        int tot = r0 + r1 + r2 + r3 + r4;
        if (tot < 14) return false;
        float u = tot / 7.0f;
        return r0 >= 0.45f * u && r0 <= 1.65f * u
                && r1 >= 0.45f * u && r1 <= 1.65f * u
                && r2 >= 2.10f * u && r2 <= 4.10f * u
                && r3 >= 0.45f * u && r3 <= 1.65f * u
                && r4 >= 0.45f * u && r4 <= 1.65f * u;
    }

    private static boolean hasHorizFinderAt(int[] lum, int w, int h, int cx, int y, int expW, int thr) {
        if (y < 0 || y >= h || cx < 2 || cx >= w - 2) return false;
        int row = y * w;
        if (lum[row + cx] >= thr) return false;
        int xL = cx;
        while (xL > 0 && lum[row + xL - 1] < thr) xL--;
        int xR = cx;
        while (xR + 1 < w && lum[row + xR + 1] < thr) xR++;
        int r2 = xR - xL + 1;
        int l1End = xL - 1, l1Start = l1End;
        while (l1Start >= 0 && lum[row + l1Start] >= thr) l1Start--;
        int r1 = l1End - l1Start;
        int d0End = l1Start, d0Start = d0End;
        while (d0Start >= 0 && lum[row + d0Start] < thr) d0Start--;
        int r0 = d0End - d0Start;
        int l3Start = xR + 1, l3End = l3Start;
        while (l3End < w && lum[row + l3End] >= thr) l3End++;
        int r3 = l3End - l3Start;
        int d4Start = l3End, d4End = d4Start;
        while (d4End < w && lum[row + d4End] < thr) d4End++;
        int r4 = d4End - d4Start;
        int tot = r0 + r1 + r2 + r3 + r4;
        return matchFinder11311(r0, r1, r2, r3, r4) && Math.abs(tot - expW) <= Math.max(4, expW / 4);
    }

    private static int findVertFinderSpan(int[] lum, int w, int h, int cx, int y, int maxSpan, int thr) {
        if (cx < 0 || cx >= w || y < 2 || y >= h - 2) return -1;
        if (lum[y * w + cx] >= thr) return -1;
        int yT = y;
        while (yT > 0 && lum[(yT - 1) * w + cx] < thr) yT--;
        int yB = y;
        while (yB + 1 < h && lum[(yB + 1) * w + cx] < thr) yB++;
        int r2 = yB - yT + 1;
        int l1End = yT - 1, l1Start = l1End;
        while (l1Start >= 0 && lum[l1Start * w + cx] >= thr) l1Start--;
        int r1 = l1End - l1Start;
        int d0End = l1Start, d0Start = d0End;
        while (d0Start >= 0 && lum[d0Start * w + cx] < thr) d0Start--;
        int r0 = d0End - d0Start;
        int l3Start = yB + 1, l3End = l3Start;
        while (l3End < h && lum[l3End * w + cx] >= thr) l3End++;
        int r3 = l3End - l3Start;
        int d4Start = l3End, d4End = d4Start;
        while (d4End < h && lum[d4End * w + cx] < thr) d4End++;
        int r4 = d4End - d4Start;
        int tot = r0 + r1 + r2 + r3 + r4;
        if (tot > maxSpan || !matchFinder11311(r0, r1, r2, r3, r4)) return -1;
        int cy = (yT + yB) / 2;
        if (Math.abs(cy - y) > Math.max(4, tot / 4)) return -1;
        return tot;
    }

    /**
     * Measures exact physical aspect-ratio distortion from 1:1 geometric invariants inside a label:
     *   1. Squeezed-invariant QR 1:1:3:1:1 finder patterns (works up to 2.3x squeeze, zero text needed)
     *   2. Concentric multi-ring bullseyes / ellipses (e.g. UPS MaxiCode)
     *
     * Returns the raw-frame vertical multiplier {@code fw / fh} needed to restore 1:1 square/circle
     * proportions (e.g. > 1.0 when horizontally wide / vertically squashed), or 1.0f if none found.
     */
    public static float estimateGeometricAspectFix(int[] lum, int w, int h) {
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) return 1.0f;
        int[] hist = new int[256];
        int total = w * h;
        int hStep = Math.max(1, total / 4096);
        long hCnt = 0;
        int minV = 255;
        for (int i = 0; i < total; i += hStep) {
            int v = lum[i];
            if (v < 0) v = 0;
            else if (v > 255) v = 255;
            if (v < minV) minV = v;
            hist[v]++;
            hCnt++;
        }
        int p92 = percentileFromHist(hist, hCnt, 92);
        if (p92 - minV < 55) return 1.0f;
        int thr = Math.max(85, Math.min(200, (minV + p92) / 2));

        int maxSym = Math.max(48, Math.min(w, h) / 2);
        float[] qrRatios = new float[64];
        int qrCnt = 0;
        int[] runs = new int[5];

        // Cue A: QR 1:1:3:1:1 finder pattern cross-scanner (scale-invariant per axis)
        for (int y = 4; y < h - 4 && qrCnt < qrRatios.length; y += 2) {
            int row = y * w;
            int x = 0;
            while (x < w && lum[row + x] >= thr) x++;
            while (x < w) {
                int start = x;
                int state = 0;
                boolean ok = true;
                for (int s = 0; s < 5; s++) {
                    boolean wantDark = (s % 2 == 0);
                    int s0 = x;
                    while (x < w && ((lum[row + x] < thr) == wantDark)) x++;
                    runs[s] = x - s0;
                    if (runs[s] <= 0) { ok = false; break; }
                    state++;
                }
                if (ok && state == 5) {
                    int fw = runs[0] + runs[1] + runs[2] + runs[3] + runs[4];
                    if (fw >= 14 && fw <= maxSym
                            && matchFinder11311(runs[0], runs[1], runs[2], runs[3], runs[4])) {
                        int cx = start + runs[0] + runs[1] + runs[2] / 2;
                        int fh = findVertFinderSpan(lum, w, h, cx, y, maxSym, thr);
                        if (fh >= 14) {
                            float ratio = fw / (float) fh;
                            if (ratio >= 0.42f && ratio <= 2.35f) {
                                int offY = Math.max(2, fh / 10);
                                int offX = Math.max(2, fw / 10);
                                boolean hOk = hasHorizFinderAt(lum, w, h, cx, y - offY, fw, thr)
                                        && hasHorizFinderAt(lum, w, h, cx, y + offY, fw, thr);
                                int fhL = findVertFinderSpan(lum, w, h, cx - offX, y, maxSym, thr);
                                int fhR = findVertFinderSpan(lum, w, h, cx + offX, y, maxSym, thr);
                                if (hOk && fhL >= 14 && fhR >= 14
                                        && Math.abs(fhL - fh) <= Math.max(4, fh / 5)
                                        && Math.abs(fhR - fh) <= Math.max(4, fh / 5)) {
                                    qrRatios[qrCnt++] = ratio;
                                }
                            }
                        }
                    }
                    // Advance by sliding 2 runs so overlapping finder candidates aren't missed
                    x = start + runs[0] + runs[1];
                } else {
                    while (x < w && lum[row + x] >= thr) x++;
                }
            }
        }
        if (qrCnt >= 2) {
            java.util.Arrays.sort(qrRatios, 0, qrCnt);
            float med = qrRatios[qrCnt / 2];
            int inliers = 0;
            for (int i = 0; i < qrCnt; i++) {
                if (Math.abs(qrRatios[i] - med) <= Math.max(0.10f, med * 0.10f)) inliers++;
            }
            if (inliers >= 2) {
                return Math.abs(med - 1.0f) >= 0.08f ? med : 1.0f;
            }
        }

        // Cue B1: ISO/IEC 16023 3-ring white-center bullseye scanner (real UPS MaxiCode:
        // 11 alternating runs D0 L1 D2 L3 D4 [L5 white center] D6 L7 D8 L9 D10).
        // Runs BEFORE the generic 5-run Cue B so surrounding MaxiCode hexagonal dots never hijack it.
        float[] mcRatios = new float[32];
        int mcCnt = 0;
        int[] r11 = new int[11];
        int[] v11 = new int[11];
        for (int y = 8; y < h - 8 && mcCnt < mcRatios.length; y += 2) {
            int row = y * w;
            int x = 0;
            while (x < w && lum[row + x] >= thr) x++;
            while (x < w && mcCnt < mcRatios.length) {
                int start = x;
                boolean ok = true;
                int fw = 0;
                int minHDark = Integer.MAX_VALUE, maxHDark = 0;
                int minHGap = Integer.MAX_VALUE, maxHGap = 0;
                for (int s = 0; s < 11; s++) {
                    boolean wantDark = (s % 2 == 0);
                    int s0 = x;
                    while (x < w && ((lum[row + x] < thr) == wantDark)) x++;
                    int len = x - s0;
                    if (len <= 0) { ok = false; break; }
                    r11[s] = len;
                    fw += len;
                    if (wantDark) {
                        if (len < minHDark) minHDark = len;
                        if (len > maxHDark) maxHDark = len;
                    } else if (s != 5) {
                        if (len < minHGap) minHGap = len;
                        if (len > maxHGap) maxHGap = len;
                    }
                }
                if (ok) {
                    boolean hSym = (fw >= 18 && fw <= maxSym
                            && r11[5] >= 2 && r11[5] <= (fw * 3) / 10
                            && maxHDark <= minHDark * 2 + 2 && maxHGap <= minHGap * 2 + 2
                            && maxHDark <= minHGap * 3 + 2 && maxHGap <= minHDark * 3 + 2
                            && maxHDark <= fw / 4 && maxHGap <= fw / 4);
                    for (int m = 0; m < 5 && hSym; m++) {
                        if (Math.abs(r11[m] - r11[10 - m]) > Math.max(2, (r11[m] + r11[10 - m]) / 2)) {
                            hSym = false;
                        }
                    }
                    if (hSym) {
                        int cx = start + r11[0] + r11[1] + r11[2] + r11[3] + r11[4] + r11[5] / 2;
                        if (cx >= 0 && cx < w && lum[y * w + cx] >= thr) {
                            int yT = y;
                            while (yT > 0 && lum[(yT - 1) * w + cx] >= thr) yT--;
                            int yB = y;
                            while (yB + 1 < h && lum[(yB + 1) * w + cx] >= thr) yB++;
                            v11[5] = yB - yT + 1;
                            int cy = (yT + yB) / 2;
                            boolean vOk = (v11[5] >= 2 && Math.abs(cy - y) <= Math.max(2, v11[5] / 2));
                            int py = yT - 1;
                            for (int s = 4; s >= 0 && vOk; s--) {
                                boolean wantDark = (s % 2 == 0);
                                int p0 = py;
                                while (py >= 0 && ((lum[py * w + cx] < thr) == wantDark)) py--;
                                v11[s] = p0 - py;
                                if (v11[s] <= 0) vOk = false;
                            }
                            py = yB + 1;
                            for (int s = 6; s <= 10 && vOk; s++) {
                                boolean wantDark = (s % 2 == 0);
                                int p0 = py;
                                while (py < h && ((lum[py * w + cx] < thr) == wantDark)) py++;
                                v11[s] = py - p0;
                                if (v11[s] <= 0) vOk = false;
                            }
                            if (vOk) {
                                int fh = 0;
                                int minVDark = Integer.MAX_VALUE, maxVDark = 0;
                                int minVGap = Integer.MAX_VALUE, maxVGap = 0;
                                for (int s = 0; s < 11; s++) {
                                    int len = v11[s];
                                    fh += len;
                                    if (s % 2 == 0) {
                                        if (len < minVDark) minVDark = len;
                                        if (len > maxVDark) maxVDark = len;
                                    } else if (s != 5) {
                                        if (len < minVGap) minVGap = len;
                                        if (len > maxVGap) maxVGap = len;
                                    }
                                }
                                boolean vSym = (fh >= 18 && fh <= maxSym
                                        && v11[5] <= (fh * 3) / 10
                                        && maxVDark <= minVDark * 2 + 2 && maxVGap <= minVGap * 2 + 2
                                        && maxVDark <= minVGap * 3 + 2 && maxVGap <= minVDark * 3 + 2
                                        && maxVDark <= fh / 4 && maxVGap <= fh / 4);
                                for (int m = 0; m < 5 && vSym; m++) {
                                    if (Math.abs(v11[m] - v11[10 - m]) > Math.max(2, (v11[m] + v11[10 - m]) / 2)) {
                                        vSym = false;
                                    }
                                }
                                if (vSym) {
                                    float ratio = fw / (float) fh;
                                    if (ratio >= 0.42f && ratio <= 2.35f) {
                                        final float c45 = 0.7071f;
                                        int accH = 0;
                                        int accV = 0;
                                        int ringsOk = 0;
                                        for (int k = 0; k < 5; k++) {
                                            boolean wd = (k % 2 == 0);
                                            float radX = fw * 0.5f - (accH + r11[k] * 0.5f);
                                            float radY = fh * 0.5f - (accV + v11[k] * 0.5f);
                                            accH += r11[k];
                                            accV += v11[k];
                                            int hit = 0;
                                            for (int sgnX = -1; sgnX <= 1; sgnX += 2) {
                                                for (int sgnY = -1; sgnY <= 1; sgnY += 2) {
                                                    int px = Math.round(cx + sgnX * radX * c45);
                                                    int py2 = Math.round(cy + sgnY * radY * c45);
                                                    if (hasPixelIn3x3(lum, w, h, px, py2, thr, wd)) hit++;
                                                }
                                            }
                                            if (hit >= 3) ringsOk++;
                                        }
                                        if (ringsOk == 5) {
                                            mcRatios[mcCnt++] = ratio;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    x = start + r11[0] + r11[1];
                } else {
                    while (x < w && lum[row + x] >= thr) x++;
                }
            }
        }
        if (mcCnt >= 2) {
            java.util.Arrays.sort(mcRatios, 0, mcCnt);
            float med = mcRatios[mcCnt / 2];
            int inliers = 0;
            for (int i = 0; i < mcCnt; i++) {
                if (Math.abs(mcRatios[i] - med) <= Math.max(0.10f, med * 0.10f)) inliers++;
            }
            if (inliers >= 2) {
                return Math.abs(med - 1.0f) >= 0.08f ? med : 1.0f;
            }
        }

        // Cue B2: Generic concentric 5-run black-center bullseye / ellipse scanner
        float[] ringRatios = new float[32];
        int ringCnt = 0;
        for (int y = 8; y < h - 8 && ringCnt < ringRatios.length; y += 3) {
            int row = y * w;
            int x = 0;
            while (x < w && lum[row + x] >= thr) x++;
            while (x < w) {
                int start = x;
                boolean ok = true;
                for (int s = 0; s < 5; s++) {
                    boolean wantDark = (s % 2 == 0);
                    int s0 = x;
                    while (x < w && ((lum[row + x] < thr) == wantDark)) x++;
                    runs[s] = x - s0;
                    if (runs[s] <= 0) { ok = false; break; }
                }
                if (ok) {
                    int fw = runs[0] + runs[1] + runs[2] + runs[3] + runs[4];
                    if (fw >= 22 && fw <= maxSym
                            && runs[0] >= 2 && runs[1] >= 2 && runs[2] >= 3 && runs[3] >= 2 && runs[4] >= 2
                            && Math.abs(runs[0] - runs[4]) <= Math.max(3, (runs[0] + runs[4]) / 3)
                            && Math.abs(runs[1] - runs[3]) <= Math.max(3, (runs[1] + runs[3]) / 3)) {
                        int cx = start + runs[0] + runs[1] + runs[2] / 2;
                        // Trace vertical 5-run concentric pattern through (cx, y)
                        int yT = y;
                        while (yT > 0 && lum[(yT - 1) * w + cx] < thr) yT--;
                        int yB = y;
                        while (yB + 1 < h && lum[(yB + 1) * w + cx] < thr) yB++;
                        int v2 = yB - yT + 1;
                        int l1e = yT - 1, l1s = l1e;
                        while (l1s >= 0 && lum[l1s * w + cx] >= thr) l1s--;
                        int v1 = l1e - l1s;
                        int d0e = l1s, d0s = d0e;
                        while (d0s >= 0 && lum[d0s * w + cx] < thr) d0s--;
                        int v0 = d0e - d0s;
                        int l3s = yB + 1, l3e = l3s;
                        while (l3e < h && lum[l3e * w + cx] >= thr) l3e++;
                        int v3 = l3e - l3s;
                        int d4s = l3e, d4e = d4s;
                        while (d4e < h && lum[d4e * w + cx] < thr) d4e++;
                        int v4 = d4e - d4s;
                        int fh = v0 + v1 + v2 + v3 + v4;
                        int cy = (yT + yB) / 2;
                        if (fh >= 22 && fh <= maxSym && Math.abs(cy - y) <= Math.max(3, fh / 6)
                                && v0 >= 2 && v1 >= 2 && v2 >= 3 && v3 >= 2 && v4 >= 2
                                && Math.abs(v0 - v4) <= Math.max(3, (v0 + v4) / 3)
                                && Math.abs(v1 - v3) <= Math.max(3, (v1 + v3) / 3)) {
                            float ratio = fw / (float) fh;
                            if (ratio >= 0.42f && ratio <= 2.35f) {
                                // 8-point octant ellipse check (30 deg & 60 deg in all 4 quadrants)
                                float rx = (fw - runs[0]) * 0.5f;
                                float ry = (fh - v0) * 0.5f;
                                float irx = (runs[2] + runs[1]) * 0.5f;
                                float iry = (v2 + v1) * 0.5f;
                                int diagRingDark = 0;
                                int diagGapLight = 0;
                                final float c30 = 0.8660f;
                                final float s30 = 0.5000f;
                                for (int sgnX = -1; sgnX <= 1; sgnX += 2) {
                                    for (int sgnY = -1; sgnY <= 1; sgnY += 2) {
                                        int ox1 = Math.round(cx + sgnX * rx * c30);
                                        int oy1 = Math.round(cy + sgnY * ry * s30);
                                        int ox2 = Math.round(cx + sgnX * rx * s30);
                                        int oy2 = Math.round(cy + sgnY * ry * c30);
                                        int ix1 = Math.round(cx + sgnX * irx * c30);
                                        int iy1 = Math.round(cy + sgnY * iry * s30);
                                        int ix2 = Math.round(cx + sgnX * irx * s30);
                                        int iy2 = Math.round(cy + sgnY * iry * c30);
                                        if (ox1 >= 0 && ox1 < w && oy1 >= 0 && oy1 < h && lum[oy1 * w + ox1] < thr) diagRingDark++;
                                        if (ox2 >= 0 && ox2 < w && oy2 >= 0 && oy2 < h && lum[oy2 * w + ox2] < thr) diagRingDark++;
                                        if (ix1 >= 0 && ix1 < w && iy1 >= 0 && iy1 < h && lum[iy1 * w + ix1] >= thr) diagGapLight++;
                                        if (ix2 >= 0 && ix2 < w && iy2 >= 0 && iy2 < h && lum[iy2 * w + ix2] >= thr) diagGapLight++;
                                    }
                                }
                                if (diagRingDark >= 7 && diagGapLight >= 7) {
                                    ringRatios[ringCnt++] = ratio;
                                }
                            }
                        }
                    }
                    x = start + runs[0] + runs[1];
                } else {
                    while (x < w && lum[row + x] >= thr) x++;
                }
            }
        }
        if (ringCnt >= 2) {
            java.util.Arrays.sort(ringRatios, 0, ringCnt);
            float med = ringRatios[ringCnt / 2];
            int inliers = 0;
            for (int i = 0; i < ringCnt; i++) {
                if (Math.abs(ringRatios[i] - med) <= Math.max(0.10f, med * 0.10f)) inliers++;
            }
            if (inliers >= 2) {
                return Math.abs(med - 1.0f) >= 0.08f ? med : 1.0f;
            }
        }
        return 1.0f;
    }

    private static boolean hasPixelIn3x3(int[] lum, int w, int h, int px, int py, int thr, boolean wantDark) {
        int x0 = Math.max(0, px - 1);
        int x1 = Math.min(w - 1, px + 1);
        int y0 = Math.max(0, py - 1);
        int y1 = Math.min(h - 1, py + 1);
        for (int y = y0; y <= y1; y++) {
            int off = y * w;
            for (int x = x0; x <= x1; x++) {
                if ((lum[off + x] < thr) == wantDark) return true;
            }
        }
        return false;
    }

    /**
     * Returns true when rectangle {@code [x0..x1, y0..y1]} contains a genuine 1D barcode grating
     * (either vertical bars scanned horizontally, or horizontal bars scanned vertically).
     * Immune to plain text paragraphs and thin 1-3 px dotted cut lines.
     */
    public static boolean hasBarcode1D(int[] lum, int w, int h, int x0, int y0, int x1, int y1) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) return false;
        int rx0 = Math.max(0, x0);
        int ry0 = Math.max(0, y0);
        int rx1 = Math.min(w - 1, x1);
        int ry1 = Math.min(h - 1, y1);
        int rw = rx1 - rx0 + 1;
        int rh = ry1 - ry0 + 1;
        if (Math.max(rw, rh) < 40 || Math.min(rw, rh) < 20) return false;

        final int thr = 185;
        int minBand = Math.max(14, Math.min(rw, rh) / 16);

        // 1. Horizontal scan for vertical-bar 1D barcodes (e.g. RMA / Code128 / UPC / Tracking)
        int maxBarGapH = Math.max(24, w / 25);
        int runH = 0;
        int missH = 0;
        for (int y = ry0; y < ry1; y++) {
            int row = y * w;
            int nextRow = row + w;
            int bestTrans = 0;
            int bestStart = rx0;
            int bestEnd = rx0;
            int curTrans = 0;
            int curStart = rx0;
            int lastEdgeX = -1;
            boolean prevD = lum[row + rx0] < thr;
            for (int x = rx0 + 1; x <= rx1; x++) {
                boolean d = lum[row + x] < thr;
                if (d != prevD) {
                    if (lastEdgeX >= 0 && (x - lastEdgeX) <= maxBarGapH) {
                        curTrans++;
                    } else {
                        curTrans = 1;
                        curStart = x;
                    }
                    lastEdgeX = x;
                    if (curTrans > bestTrans) {
                        bestTrans = curTrans;
                        bestStart = curStart;
                        bestEnd = x;
                    }
                    prevD = d;
                }
            }
            boolean isBarRow = false;
            if (bestTrans >= 18 && bestEnd > bestStart + 20) {
                long gx = 0;
                long gy = 0;
                for (int x = bestStart; x < bestEnd; x++) {
                    int v = lum[row + x];
                    int dx = v - lum[row + x + 1];
                    int dy = v - lum[nextRow + x];
                    gx += dx >= 0 ? dx : -dx;
                    gy += dy >= 0 ? dy : -dy;
                }
                if (gx >= 4L * Math.max(1L, gy)) isBarRow = true;
            }
            if (isBarRow) {
                runH++;
                missH = 0;
                if (runH >= minBand) return true;
            } else if (runH > 0 && ++missH > 1) {
                runH = 0;
                missH = 0;
            }
        }

        // 2. Vertical scan for horizontal-bar 1D barcodes (rotated 90 deg)
        int maxBarGapV = Math.max(24, h / 25);
        int runV = 0;
        int missV = 0;
        for (int x = rx0; x < rx1; x++) {
            int bestTrans = 0;
            int bestStart = ry0;
            int bestEnd = ry0;
            int curTrans = 0;
            int curStart = ry0;
            int lastEdgeY = -1;
            boolean prevD = lum[ry0 * w + x] < thr;
            for (int y = ry0 + 1; y <= ry1; y++) {
                boolean d = lum[y * w + x] < thr;
                if (d != prevD) {
                    if (lastEdgeY >= 0 && (y - lastEdgeY) <= maxBarGapV) {
                        curTrans++;
                    } else {
                        curTrans = 1;
                        curStart = y;
                    }
                    lastEdgeY = y;
                    if (curTrans > bestTrans) {
                        bestTrans = curTrans;
                        bestStart = curStart;
                        bestEnd = y;
                    }
                    prevD = d;
                }
            }
            boolean isBarCol = false;
            if (bestTrans >= 18 && bestEnd > bestStart + 20) {
                long gx = 0;
                long gy = 0;
                for (int y = bestStart; y < bestEnd; y++) {
                    int off = y * w + x;
                    int v = lum[off];
                    int dx = v - lum[off + 1];
                    int dy = v - lum[off + w];
                    gx += dx >= 0 ? dx : -dx;
                    gy += dy >= 0 ? dy : -dy;
                }
                if (gy >= 4L * Math.max(1L, gx)) isBarCol = true;
            }
            if (isBarCol) {
                runV++;
                missV = 0;
                if (runV >= minBand) return true;
            } else if (runV > 0 && ++missV > 1) {
                runV = 0;
                missV = 0;
            }
        }
        return false;
    }

    /**
     * Returns true when rectangle {@code [x0..x1, y0..y1]} contains a genuine 2D matrix code
     * (QR Code, UPS MaxiCode, DataMatrix, or Aztec) — verified via compact isotropic bimodal
     * checkerboard clusters whose interior rows AND columns both maintain >= 6 transitions
     * across >= 80% of lines (immune to plain text, 1D barcodes, and smooth photos).
     */
    public static boolean hasMatrixCode2D(int[] lum, int w, int h, int x0, int y0, int x1, int y1) {
        return !findMatrixCodes2D(lum, w, h, x0, y0, x1, y1).isEmpty();
    }

    /** Finds bounding boxes {@code [x0, y0, x1, y1]} of 2D matrix codes inside {@code [x0..x1, y0..y1]}. */
    public static List<int[]> findMatrixCodes2D(int[] lum, int w, int h, int x0, int y0, int x1, int y1) {
        java.util.ArrayList<int[]> out = new java.util.ArrayList<>();
        if (lum == null || w < 48 || h < 48 || lum.length < w * h) return out;
        int rx0 = Math.max(0, x0);
        int ry0 = Math.max(0, y0);
        int rx1 = Math.min(w - 1, x1);
        int ry1 = Math.min(h - 1, y1);
        int rw = rx1 - rx0 + 1;
        int rh = ry1 - ry0 + 1;
        if (rw < 36 || rh < 36) return out;

        final int thr = 185;
        final int[] cellSizes = new int[]{12, 24};
        int maxSymDim = Math.max(120, Math.min(w, h) * 3 / 5);

        for (int cell : cellSizes) {
            int gw = rw / cell;
            int gh = rh / cell;
            if (gw < 3 || gh < 3) continue;

            boolean[] mark = new boolean[gw * gh];
            long minGradSum = cell * 36L;
            for (int gy = 0; gy < gh; gy++) {
                int cy0 = ry0 + gy * cell;
                for (int gx = 0; gx < gw; gx++) {
                    int cx0 = rx0 + gx * cell;
                    int minV = 255, maxV = 0, dark = 0;
                    long gxSum = 0, gySum = 0;
                    for (int y = cy0; y < cy0 + cell; y++) {
                        int row = y * w;
                        int nextRow = row + w;
                        for (int x = cx0; x < cx0 + cell; x++) {
                            int v = lum[row + x];
                            if (v < minV) minV = v;
                            if (v > maxV) maxV = v;
                            if (v < thr) dark++;
                            if (x + 1 < cx0 + cell) {
                                int d = v - lum[row + x + 1];
                                gxSum += d >= 0 ? d : -d;
                            }
                            if (y + 1 < cy0 + cell) {
                                int d = v - lum[nextRow + x];
                                gySum += d >= 0 ? d : -d;
                            }
                        }
                    }
                    int area = cell * cell;
                    long minG = Math.min(gxSum, gySum);
                    long maxG = Math.max(gxSum, gySum);
                    if (minV <= 85 && maxV >= 210
                            && dark * 100 >= area * 18 && dark * 100 <= area * 82
                            && (gxSum + gySum) >= minGradSum && maxG > 0 && minG * 100 >= maxG * 35) {
                        mark[gy * gw + gx] = true;
                    }
                }
            }

            boolean[] vis = new boolean[gw * gh];
            int[] stack = new int[gw * gh];
            for (int gy = 0; gy < gh; gy++) {
                for (int gx = 0; gx < gw; gx++) {
                    int idx = gy * gw + gx;
                    if (!mark[idx] || vis[idx]) continue;
                    int sp = 0;
                    stack[sp++] = idx;
                    vis[idx] = true;
                    int minGx = gx, maxGx = gx, minGy = gy, maxGy = gy, cnt = 0;
                    while (sp > 0) {
                        int cur = stack[--sp];
                        int cx = cur % gw;
                        int cy = cur / gw;
                        cnt++;
                        if (cx < minGx) minGx = cx;
                        if (cx > maxGx) maxGx = cx;
                        if (cy < minGy) minGy = cy;
                        if (cy > maxGy) maxGy = cy;
                        for (int dy = -1; dy <= 1; dy++) {
                            int ny = cy + dy;
                            if (ny < 0 || ny >= gh) continue;
                            for (int dx = -1; dx <= 1; dx++) {
                                if (dx == 0 && dy == 0) continue;
                                int nx = cx + dx;
                                if (nx < 0 || nx >= gw) continue;
                                int nIdx = ny * gw + nx;
                                if (mark[nIdx] && !vis[nIdx]) {
                                    vis[nIdx] = true;
                                    stack[sp++] = nIdx;
                                }
                            }
                        }
                    }
                    int bwCells = maxGx - minGx + 1;
                    int bhCells = maxGy - minGy + 1;
                    if (bwCells < 3 || bhCells < 3 || cnt * 100 < bwCells * bhCells * 45) continue;
                    int bx0 = rx0 + minGx * cell;
                    int by0 = ry0 + minGy * cell;
                    int bx1 = Math.min(rx1, rx0 + (maxGx + 1) * cell - 1);
                    int by1 = Math.min(ry1, ry0 + (maxGy + 1) * cell - 1);
                    int bw = bx1 - bx0 + 1;
                    int bh = by1 - by0 + 1;
                    int maxLongDim = Math.max(maxSymDim, Math.max(w, h) * 3 / 4);
                    if (Math.min(bw, bh) > maxSymDim || Math.max(bw, bh) > maxLongDim) continue;
                    float asp = Math.max(bw, bh) / (float) Math.max(1, Math.min(bw, bh));
                    if (asp > 4.8f) continue;

                    // Interior 2D matrix continuity invariant:
                    //   - Square 2D (QR/MaxiCode/DataMatrix/Aztec, asp <= 1.55): >= 80% rows & cols have >= 6 transitions
                    //   - Stacked 2D (FedEx PDF417, 1.55 < asp <= 4.8): short side >= 28, dark 30%..70%,
                    //     >= 80% lines along long axis have >= 14 transitions & >= 70% along short axis have >= 4
                    int ix0 = bx0 + 4, ix1 = bx1 - 4;
                    int iy0 = by0 + 4, iy1 = by1 - 4;
                    if (ix1 - ix0 < 20 || iy1 - iy0 < 20) continue;
                    boolean valid2D;
                    if (asp <= 1.55f) {
                        if (ix1 - ix0 < 24 || iy1 - iy0 < 24) continue;
                        int goodRows = 0, totalRows = iy1 - iy0 + 1;
                        for (int y = iy0; y <= iy1; y++) {
                            int row = y * w;
                            int tr = 0;
                            boolean prev = lum[row + ix0] < thr;
                            for (int x = ix0 + 1; x <= ix1; x++) {
                                boolean d = lum[row + x] < thr;
                                if (d != prev) { tr++; prev = d; }
                            }
                            if (tr >= 6) goodRows++;
                        }
                        if (goodRows * 100 < totalRows * 80) continue;

                        int goodCols = 0, totalCols = ix1 - ix0 + 1;
                        for (int x = ix0; x <= ix1; x++) {
                            int tr = 0;
                            boolean prev = lum[iy0 * w + x] < thr;
                            for (int y = iy0 + 1; y <= iy1; y++) {
                                boolean d = lum[y * w + x] < thr;
                                if (d != prev) { tr++; prev = d; }
                            }
                            if (tr >= 6) goodCols++;
                        }
                        valid2D = (goodCols * 100 >= totalCols * 80);
                    } else {
                        if (Math.min(bw, bh) < 28) continue;
                        long darkPix = 0, totPix = (long) (ix1 - ix0 + 1) * (iy1 - iy0 + 1);
                        for (int y = iy0; y <= iy1; y++) {
                            int row = y * w;
                            for (int x = ix0; x <= ix1; x++) {
                                if (lum[row + x] < thr) darkPix++;
                            }
                        }
                        if (totPix == 0 || darkPix * 100L < totPix * 30L || darkPix * 100L > totPix * 70L) {
                            continue;
                        }
                        boolean horiz = (bw >= bh);
                        int rowNeed = horiz ? 14 : 4;
                        int colNeed = horiz ? 4 : 14;
                        int rowPct = horiz ? 80 : 70;
                        int colPct = horiz ? 70 : 80;
                        int goodRows = 0, totalRows = iy1 - iy0 + 1;
                        for (int y = iy0; y <= iy1; y++) {
                            int row = y * w;
                            int tr = 0;
                            boolean prev = lum[row + ix0] < thr;
                            for (int x = ix0 + 1; x <= ix1; x++) {
                                boolean d = lum[row + x] < thr;
                                if (d != prev) { tr++; prev = d; }
                            }
                            if (tr >= rowNeed) goodRows++;
                        }
                        if (goodRows * 100 < totalRows * rowPct) continue;
                        int goodCols = 0, totalCols = ix1 - ix0 + 1;
                        for (int x = ix0; x <= ix1; x++) {
                            int tr = 0;
                            boolean prev = lum[iy0 * w + x] < thr;
                            for (int y = iy0 + 1; y <= iy1; y++) {
                                boolean d = lum[y * w + x] < thr;
                                if (d != prev) { tr++; prev = d; }
                            }
                            if (tr >= colNeed) goodCols++;
                        }
                        valid2D = (goodCols * 100 >= totalCols * colPct);
                    }
                    if (valid2D) {
                        boolean merged = false;
                        for (int[] e : out) {
                            if (boxIou(bx0, by0, bx1, by1, e[0], e[1], e[2], e[3]) >= 0.30f) {
                                e[0] = Math.min(e[0], bx0);
                                e[1] = Math.min(e[1], by0);
                                e[2] = Math.max(e[2], bx1);
                                e[3] = Math.max(e[3], by1);
                                merged = true;
                                break;
                            }
                        }
                        if (!merged) out.add(new int[]{bx0, by0, bx1, by1});
                    }
                }
            }
        }
        return out;
    }

    /**
     * Finds bounding boxes {@code [x0, y0, x1, y1]} of all 1D barcode bands and 2D matrix symbols
     * (QR / MaxiCode / DataMatrix / Aztec) on the page to serve as interior label seed anchors.
     */
    public static List<int[]> findSymbologyAnchors(int[] lum, int w, int h) {
        java.util.ArrayList<int[]> seeds = new java.util.ArrayList<>();
        if (lum == null || w < 80 || h < 80 || lum.length < w * h) return seeds;

        // 1. 2D Matrix anchors (QR / MaxiCode / DataMatrix / Aztec)
        seeds.addAll(findMatrixCodes2D(lum, w, h, 0, 0, w - 1, h - 1));

        // 2. 1D Horizontal barcode bands (vertical bars)
        final int thr = 185;
        int maxBarGapH = Math.max(24, w / 25);
        int runStart = -1, bx0 = w, bx1 = -1, runLen = 0, miss = 0;
        for (int y = 0; y < h - 1; y++) {
            int row = y * w;
            int nextRow = row + w;
            int bestTrans = 0, bestS = 0, bestE = 0, curTrans = 0, curS = 0, lastX = -1;
            boolean prevD = lum[row] < thr;
            for (int x = 1; x < w; x++) {
                boolean d = lum[row + x] < thr;
                if (d != prevD) {
                    if (lastX >= 0 && (x - lastX) <= maxBarGapH) curTrans++;
                    else { curTrans = 1; curS = x; }
                    lastX = x;
                    if (curTrans > bestTrans) { bestTrans = curTrans; bestS = curS; bestE = x; }
                    prevD = d;
                }
            }
            boolean isBar = false;
            if (bestTrans >= 18 && bestE > bestS + 20) {
                long gx = 0, gy = 0;
                for (int x = bestS; x < bestE; x++) {
                    int v = lum[row + x];
                    int dx = v - lum[row + x + 1];
                    int dy = v - lum[nextRow + x];
                    gx += dx >= 0 ? dx : -dx;
                    gy += dy >= 0 ? dy : -dy;
                }
                if (gx >= 4L * Math.max(1L, gy)) isBar = true;
            }
            if (isBar) {
                if (runStart < 0) { runStart = y; bx0 = bestS; bx1 = bestE; runLen = 1; miss = 0; }
                else {
                    runLen++;
                    miss = 0;
                    if (bestS < bx0) bx0 = bestS;
                    if (bestE > bx1) bx1 = bestE;
                }
            } else if (runStart >= 0 && ++miss > 2) {
                if (runLen >= 16) seeds.add(new int[]{bx0, runStart, bx1, y - miss});
                runStart = -1;
                runLen = 0;
                miss = 0;
            }
        }
        if (runStart >= 0 && runLen >= 16) seeds.add(new int[]{bx0, runStart, bx1, h - 2});

        // 3. 1D Vertical barcode bands (horizontal bars, rotated 90 deg)
        int maxBarGapV = Math.max(24, h / 25);
        int cStart = -1, by0 = h, by1 = -1, cLen = 0, cMiss = 0;
        for (int x = 0; x < w - 1; x++) {
            int bestTrans = 0, bestS = 0, bestE = 0, curTrans = 0, curS = 0, lastY = -1;
            boolean prevD = lum[x] < thr;
            for (int y = 1; y < h; y++) {
                boolean d = lum[y * w + x] < thr;
                if (d != prevD) {
                    if (lastY >= 0 && (y - lastY) <= maxBarGapV) curTrans++;
                    else { curTrans = 1; curS = y; }
                    lastY = y;
                    if (curTrans > bestTrans) { bestTrans = curTrans; bestS = curS; bestE = y; }
                    prevD = d;
                }
            }
            boolean isBar = false;
            if (bestTrans >= 18 && bestE > bestS + 20) {
                long gx = 0, gy = 0;
                for (int y = bestS; y < bestE; y++) {
                    int off = y * w + x;
                    int v = lum[off];
                    int dx = v - lum[off + 1];
                    int dy = v - lum[off + w];
                    gx += dx >= 0 ? dx : -dx;
                    gy += dy >= 0 ? dy : -dy;
                }
                if (gy >= 4L * Math.max(1L, gx)) isBar = true;
            }
            if (isBar) {
                if (cStart < 0) { cStart = x; by0 = bestS; by1 = bestE; cLen = 1; cMiss = 0; }
                else {
                    cLen++;
                    cMiss = 0;
                    if (bestS < by0) by0 = bestS;
                    if (bestE > by1) by1 = bestE;
                }
            } else if (cStart >= 0 && ++cMiss > 2) {
                if (cLen >= 16) seeds.add(new int[]{cStart, by0, x - cMiss, by1});
                cStart = -1;
                cLen = 0;
                cMiss = 0;
            }
        }
        if (cStart >= 0 && cLen >= 16) seeds.add(new int[]{cStart, by0, w - 2, by1});

        return seeds;
    }

    /**
     * Mandatory Barcode & Quiet-Zone Union ("Never Silently Clip a Barcode"):
     * ensures every 1D/2D symbology overlapping {@code box} (>= 30% of symbol area) without
     * crossing an isolated cut line is preserved whole along with its mandatory quiet zone
     * (>= 8% lateral width on 1D/PDF417, >= 10% on 2D QR/MaxiCode/DataMatrix).
     */
    public static int[] enforceBarcodeQuietZoneUnion(int[] lum, int w, int h, int[] box) {
        if (lum == null || box == null || box.length < 4 || w < 64 || h < 64 || lum.length < w * h) {
            return box;
        }
        int bx0 = Math.max(0, Math.min(w - 2, box[0]));
        int by0 = Math.max(0, Math.min(h - 2, box[1]));
        int bx1 = Math.max(bx0 + 1, Math.min(w - 1, box[2]));
        int by1 = Math.max(by0 + 1, Math.min(h - 1, box[3]));

        List<int[]> anchors = findSymbologyAnchors(lum, w, h);
        if (anchors.isEmpty()) return new int[]{bx0, by0, bx1, by1};

        int[] cuts = findIsolatedHorizontalCutLines(lum, w, h);
        int minYAllowed = 0;
        int maxYAllowed = h - 1;
        for (int c = 0; 2 * c + 1 < cuts.length; c++) {
            int cy0 = cuts[2 * c];
            int cy1 = cuts[2 * c + 1];
            if (cy1 <= by0 + 6) minYAllowed = Math.max(minYAllowed, Math.min(h - 1, cy1 + 4));
            if (cy0 >= by1 - 6) maxYAllowed = Math.min(maxYAllowed, Math.max(0, cy0 - 4));
        }

        int ex0 = Math.max(0, bx0 - 6);
        int ey0 = Math.max(0, by0 - 6);
        int ex1 = Math.min(w - 1, bx1 + 6);
        int ey1 = Math.min(h - 1, by1 + 6);
        for (int[] a : anchors) {
            int ax0 = a[0], ay0 = a[1], ax1 = a[2], ay1 = a[3];
            if (ay1 < minYAllowed || ay0 > maxYAllowed) continue;
            int ix0 = Math.max(ex0, ax0);
            int iy0 = Math.max(ey0, ay0);
            int ix1 = Math.min(ex1, ax1);
            int iy1 = Math.min(ey1, ay1);
            if (ix1 < ix0 || iy1 < iy0) continue;
            long inter = (long) (ix1 - ix0 + 1) * (iy1 - iy0 + 1);
            int aw = ax1 - ax0 + 1;
            int ah = ay1 - ay0 + 1;
            long aArea = (long) aw * ah;
            if (aArea <= 0 || inter * 100L < aArea * 30L) continue;

            int qx, qy;
            if (aw * 10 >= ah * 14) {
                qx = Math.max(8, (aw * 8) / 100);
                qy = Math.max(4, ah / 14);
            } else if (ah * 10 >= aw * 14) {
                qx = Math.max(4, aw / 14);
                qy = Math.max(8, (ah * 8) / 100);
            } else {
                qx = Math.max(6, aw / 10);
                qy = Math.max(6, ah / 10);
            }
            bx0 = Math.min(bx0, Math.max(0, ax0 - qx));
            by0 = Math.min(by0, Math.max(minYAllowed, ay0 - qy));
            bx1 = Math.max(bx1, Math.min(w - 1, ax1 + qx));
            by1 = Math.max(by1, Math.min(maxYAllowed, ay1 + qy));
        }
        return new int[]{bx0, by0, bx1, by1};
    }

    /**
     * Extracts a tight bounding box around the primary 2D QR/Matrix code or 1D barcode on the page
     * (with a clean 12.5% quiet-zone margin for reliable thermal scanning), or null if none found.
     */
    public static int[] detectSymbologyOnlyCrop(int[] lum, int w, int h, boolean prefer2D) {
        if (lum == null || w < 48 || h < 48 || lum.length < w * h) return null;
        List<int[]> qrs = findMatrixCodes2D(lum, w, h, 0, 0, w - 1, h - 1);
        List<int[]> syms = findSymbologyAnchors(lum, w, h);

        int[] bestQr = null;
        long bestQrArea = 0;
        for (int[] q : qrs) {
            long a = (long) (q[2] - q[0] + 1) * (q[3] - q[1] + 1);
            if (a > bestQrArea) { bestQrArea = a; bestQr = q; }
        }
        int[] bestAny = null;
        long bestAnyArea = 0;
        for (int[] s : syms) {
            long a = (long) (s[2] - s[0] + 1) * (s[3] - s[1] + 1);
            if (a > bestAnyArea) { bestAnyArea = a; bestAny = s; }
        }

        int[] pick;
        if (prefer2D && bestQr != null) {
            pick = bestQr;
        } else if (bestQr != null && bestQrArea * 3L >= bestAnyArea) {
            pick = bestQr;
        } else {
            pick = bestAny;
        }
        if (pick == null) return null;

        int bw = pick[2] - pick[0] + 1;
        int bh = pick[3] - pick[1] + 1;
        int pad = Math.max(10, Math.max(bw, bh) / 8);
        return new int[]{
                Math.max(0, pick[0] - pad),
                Math.max(0, pick[1] - pad),
                Math.min(w - 1, pick[2] + pad),
                Math.min(h - 1, pick[3] + pad)
        };
    }
}
