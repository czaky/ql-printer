package org.qlprint;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates print data streams in Brother Raster format (ESC/P) for QL label printers.
 *
 * Protocol logic is ported from brother_ql (GPLv3, github.com/pklaus/brother_ql)
 * and thoroughly tested against it. This class is intentionally pure Java
 * (no Android dependencies) so it can be tested on the JVM against the reference.
 */
public final class BrotherRaster {

    private BrotherRaster() {
    }

    /** Supported printer models (for the settings UI). */
    public static final String[] MODELS = {
            "QL-500", "QL-550", "QL-560", "QL-570", "QL-580N", "QL-600", "QL-650TD",
            "QL-700", "QL-710W", "QL-720NW", "QL-800", "QL-810W", "QL-820NWB",
            "QL-1050", "QL-1060N", "QL-1100", "QL-1110NWB", "QL-1115NWB"
    };

    /**
     * Model parameters:
     * [0] bytes per raster line, [1] right device offset (dots),
     * [2] invalidate bytes, [3] mode-switch command, [4] expanded mode, [5] auto-cut.
     */
    public static int[] modelParams(String model) {
        if (model == null) model = "";
        switch (model) {
            case "QL-500":
                return new int[]{90, 0, 200, 0, 0, 0}; // QL-500 has no cutter
            case "QL-550":
            case "QL-560":
            case "QL-570":
            case "QL-700":
                return new int[]{90, 0, 200, 0, 1, 1};
            case "QL-600":
                return new int[]{90, 0, 200, 1, 1, 0}; // Manual tear bar (no auto-cutter)
            case "QL-580N":
            case "QL-650TD":
            case "QL-710W":
            case "QL-720NW":
                return new int[]{90, 0, 200, 1, 1, 1};
            case "QL-800":
            case "QL-810W":
            case "QL-820NWB":
                return new int[]{90, 0, 400, 1, 1, 1};
            case "QL-1050":
            case "QL-1060N":
            case "QL-1100":
            case "QL-1110NWB":
            case "QL-1115NWB":
                return new int[]{162, 44, 200, 1, 1, 1};
            default:
                if (model.startsWith("QL-10") || model.startsWith("QL-11")) {
                    return new int[]{162, 44, 200, 1, 1, 1};
                }
                if (model.startsWith("QL-8")) {
                    return new int[]{90, 0, 400, 1, 1, 1};
                }
                return new int[]{90, 0, 200, 1, 1, 1};
        }
    }

    /** Hardware minimum continuous-roll length in 300-dpi dots for the given QL model. */
    public static int modelMinRows(String model) {
        if (model == null) return 301;
        switch (model) {
            case "QL-570":
            case "QL-580N":
            case "QL-600":
            case "QL-700":
            case "QL-710W":
            case "QL-720NW":
            case "QL-800":
            case "QL-810W":
            case "QL-820NWB":
                return 150;
            case "QL-500":
            case "QL-550":
            case "QL-560":
            case "QL-650TD":
            case "QL-1050":
            case "QL-1060N":
                return 295;
            default:
                return 301;
        }
    }

    /** Hardware maximum continuous-roll length in 300-dpi dots (3 m on 102mm models, 1 m on 62mm models). */
    public static int modelMaxRows(String model) {
        return modelParams(model)[0] == 162 ? 35433 : 11811;
    }

    /** Maximum supported physical media width in mm (104 mm on wide models, 62 mm on narrow models). */
    public static int maxMediaWidthMm(String model) {
        return modelParams(model)[0] == 162 ? 104 : 62;
    }

    /** Returns true if the selected roll or die-cut media physically fits the given Brother QL model. */
    public static boolean isMediaCompatibleWithModel(String model, boolean dieCut,
                                                     DieCutSpec spec, int rollMm) {
        int maxW = maxMediaWidthMm(model);
        int widthMm = dieCut ? (spec != null ? spec.tapeMm : 62) : rollMm;
        return widthMm <= maxW;
    }

    /**
     * Chooses the page orientation that fills the printable area best:
     * rotates only when rotation increases the achievable scale factor.
     * (Continuous rolls are portrait -> landscape documents are rotated;
     * wide die-cut labels such as 102x51 stay landscape.)
     */
    public static boolean shouldRotateToFill(float pageW, float pageH,
                                             float areaW, float areaH) {
        if (pageW <= 0 || pageH <= 0 || areaW <= 0 || areaH <= 0) return false;
        float asIs = Math.min(areaW / pageW, areaH / pageH);
        float rotated = Math.min(areaW / pageH, areaH / pageW);
        return rotated > asIs;
    }

    /** Result of automatic content-aware rotation and continuous aspect-restoration analysis. */
    public static final class AutoLayoutTransform {
        public final int rotDeg;
        public final boolean autoStretch;
        public final boolean detectedRotatedStretch;
        public final float aspectFix;

        public AutoLayoutTransform(int rotDeg, boolean autoStretch, boolean detectedRotatedStretch) {
            this(rotDeg, autoStretch, detectedRotatedStretch, 1.0f);
        }

        public AutoLayoutTransform(int rotDeg, boolean autoStretch,
                                   boolean detectedRotatedStretch, float aspectFix) {
            this.rotDeg = rotDeg;
            this.autoStretch = autoStretch;
            this.detectedRotatedStretch = detectedRotatedStretch;
            this.aspectFix = aspectFix;
        }
    }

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

        // Cue B: Concentric multi-ring bullseye / ellipse scanner (e.g. UPS MaxiCode)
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
                                // Diagonal ellipse check: outer ring at 45 deg hits dark & inner gap hits light
                                float rx = (fw - runs[0]) * 0.5f;
                                float ry = (fh - v0) * 0.5f;
                                float irx = (runs[2] + runs[1]) * 0.5f;
                                float iry = (v2 + v1) * 0.5f;
                                int diagRingDark = 0;
                                int diagGapLight = 0;
                                final float c45 = 0.7071f;
                                for (int sgnX = -1; sgnX <= 1; sgnX += 2) {
                                    for (int sgnY = -1; sgnY <= 1; sgnY += 2) {
                                        int ox = Math.round(cx + sgnX * rx * c45);
                                        int oy = Math.round(cy + sgnY * ry * c45);
                                        int ix = Math.round(cx + sgnX * irx * c45);
                                        int iy = Math.round(cy + sgnY * iry * c45);
                                        if (ox >= 0 && ox < w && oy >= 0 && oy < h && lum[oy * w + ox] < thr) {
                                            diagRingDark++;
                                        }
                                        if (ix >= 0 && ix < w && iy >= 0 && iy < h && lum[iy * w + ix] >= thr) {
                                            diagGapLight++;
                                        }
                                    }
                                }
                                if (diagRingDark >= 3 && diagGapLight >= 3) {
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

    /**
     * Detects when a shipping/return label (e.g. from Amazon) was rotated 90 degrees and/or
     * anisotropically squeezed into the wrong aspect ratio, defeating pure dimension-based
     * {@link #shouldRotateToFill}.
     */
    public static AutoLayoutTransform detectRotatedStretchedLabel(int[] lum, int w, int h,
                                                                  int printablePx, int targetRows,
                                                                  boolean dieCut) {
        return detectDistortedLabelTransform(lum, w, h, printablePx, targetRows, dieCut, -1f, -1f, 1.0f);
    }

    /**
     * Unified geometric + neural distortion detector: fuses 1:1 QR/bullseye invariants,
     * 2D text-line & glyph aspect analysis, and QLN4 orientation/aspect predictions to recover
     * exact 4-way rotation (0/90/180/270) and continuous intrinsic {@code aspectFix}.
     */
    public static AutoLayoutTransform detectDistortedLabelTransform(int[] lum, int w, int h,
                                                                    int printablePx, int targetRows,
                                                                    boolean dieCut,
                                                                    float neuralRot90Prob,
                                                                    float neuralRot180Prob,
                                                                    float neuralAspectFix) {
        int stdRot = shouldRotateToFill(w, h, printablePx, targetRows) ? 90 : 0;
        if (lum == null || w < 64 || h < 64 || lum.length < w * h
                || printablePx <= 0 || targetRows <= 0) {
            return new AutoLayoutTransform(stdRot, false, false, 1.0f);
        }

        // Subsample to maxDim <= 900 so runtime stays < 4 ms on any PDF/image
        int maxDim = Math.max(w, h);
        int step = maxDim > 900 ? (maxDim + 899) / 900 : 1;
        int sw = Math.max(1, w / step);
        int sh = Math.max(1, h / step);
        int[] work;
        if (step == 1) {
            work = lum;
        } else {
            work = new int[sw * sh];
            for (int y = 0; y < sh; y++) {
                int sy = Math.min(h - 1, y * step);
                int srcRow = sy * w;
                int dstRow = y * sw;
                for (int x = 0; x < sw; x++) {
                    work[dstRow + x] = lum[srcRow + Math.min(w - 1, x * step)];
                }
            }
        }

        final int thr = 185;
        final int cellSize = 24;
        int cxCount = sw / cellSize;
        int cyCount = sh / cellSize;
        if (cxCount < 2 || cyCount < 2) {
            return new AutoLayoutTransform(stdRot, false, false);
        }

        // 0 = empty/other, 1 = 1D barcode/rule, 2 = 2D text
        byte[] cellType = new byte[cxCount * cyCount];
        for (int cy = 0; cy < cyCount; cy++) {
            int y0 = cy * cellSize;
            int y1 = y0 + cellSize;
            for (int cx = 0; cx < cxCount; cx++) {
                int x0 = cx * cellSize;
                int x1 = x0 + cellSize;
                int dark = 0;
                long gx = 0;
                long gy = 0;
                for (int y = y0; y < y1; y++) {
                    int row = y * sw;
                    int nextRow = (y + 1 < y1) ? (row + sw) : -1;
                    for (int x = x0; x < x1; x++) {
                        int v = work[row + x];
                        if (v < thr) dark++;
                        if (x + 1 < x1) {
                            int d = v - work[row + x + 1];
                            gx += d >= 0 ? d : -d;
                        }
                        if (nextRow >= 0) {
                            int d = v - work[nextRow + x];
                            gy += d >= 0 ? d : -d;
                        }
                    }
                }
                if (dark < 8 || dark > 440 || (gx + gy) < 600) {
                    cellType[cy * cxCount + cx] = 0;
                } else if (gx > 5L * gy || gy > 5L * gx) {
                    cellType[cy * cxCount + cx] = 1; // 1D barcode or straight divider rule
                } else if (dark > 275) {
                    cellType[cy * cxCount + cx] = 0; // dense 2D matrix/QR or solid graphic block (not text)
                } else {
                    cellType[cy * cxCount + cx] = 2; // 2D text / glyph structure
                }
            }
        }

        // Step 1: 48x48 text-window projection variance (row vs column) + normalized directional consensus
        double sumVarRows = 0.0;
        double sumVarCols = 0.0;
        double normRows = 0.0;
        double normCols = 0.0;
        int textWinCount = 0;
        int[] rowCnt = new int[cellSize * 2];
        int[] colCnt = new int[cellSize * 2];
        for (int wy = 0; wy + 1 < cyCount; wy += 2) {
            for (int wx = 0; wx + 1 < cxCount; wx += 2) {
                int c00 = cellType[wy * cxCount + wx];
                int c01 = cellType[wy * cxCount + wx + 1];
                int c10 = cellType[(wy + 1) * cxCount + wx];
                int c11 = cellType[(wy + 1) * cxCount + wx + 1];
                int nText = (c00 == 2 ? 1 : 0) + (c01 == 2 ? 1 : 0)
                        + (c10 == 2 ? 1 : 0) + (c11 == 2 ? 1 : 0);
                int n1D = (c00 == 1 ? 1 : 0) + (c01 == 1 ? 1 : 0)
                        + (c10 == 1 ? 1 : 0) + (c11 == 1 ? 1 : 0);
                if (nText < 2 || n1D > 0) continue;

                int x0 = wx * cellSize;
                int y0 = wy * cellSize;
                int win = cellSize * 2;
                java.util.Arrays.fill(rowCnt, 0);
                java.util.Arrays.fill(colCnt, 0);
                int totalDark = 0;
                for (int dy = 0; dy < win; dy++) {
                    int row = (y0 + dy) * sw + x0;
                    for (int dx = 0; dx < win; dx++) {
                        if (work[row + dx] < thr) {
                            rowCnt[dy]++;
                            colCnt[dx]++;
                            totalDark++;
                        }
                    }
                }
                if (totalDark < 30 || totalDark > 820) continue;
                double mean = totalDark / (double) win;
                double vr = 0.0;
                double vc = 0.0;
                for (int k = 0; k < win; k++) {
                    double dr = rowCnt[k] - mean;
                    double dc = colCnt[k] - mean;
                    vr += dr * dr;
                    vc += dc * dc;
                }
                double vrMean = vr / win;
                double vcMean = vc / win;
                sumVarRows += vrMean;
                sumVarCols += vcMean;
                double vSum = vrMean + vcMean;
                if (vSum > 1.0) {
                    normRows += vrMean / vSum;
                    normCols += vcMean / vSum;
                }
                textWinCount++;
            }
        }

        final float rawGeomFix = estimateGeometricAspectFix(work, sw, sh);
        final boolean hasGeomDistort = Math.abs(rawGeomFix - 1.0f) >= 0.12f;
        final boolean hasNeuralDistort = (neuralAspectFix >= 1.18f || neuralAspectFix <= 0.84f)
                && neuralAspectFix >= 0.45f && neuralAspectFix <= 2.30f;
        final float whRatio = w / (float) Math.max(1, h);
        final boolean nearSquare = whRatio >= 0.85f && whRatio <= 1.18f;
        final boolean leansHorizontal = textWinCount >= 1
                && (sumVarRows > sumVarCols * 1.10 || normRows > normCols * 1.10);
        final boolean allowNeuralRot90 = !leansHorizontal && (
                (neuralRot90Prob >= 0.65f && (hasGeomDistort || hasNeuralDistort))
                || (neuralRot90Prob >= 0.75f && nearSquare && targetRows > printablePx * 1.15f));

        if (textWinCount < 3) {
            int rot = allowNeuralRot90 ? 90 : stdRot;
            if (neuralRot180Prob >= 0.68f) rot = (rot + 180) % 360;
            float geomFix = (rot == 90 || rot == 270) ? (1.0f / rawGeomFix) : rawGeomFix;
            if (hasGeomDistort && geomFix >= 0.42f && geomFix <= 2.35f) {
                return new AutoLayoutTransform(rot, true, true, geomFix);
            }
            if (hasNeuralDistort) {
                return new AutoLayoutTransform(rot, true, true, neuralAspectFix);
            }
            return new AutoLayoutTransform(rot, false, false, 1.0f);
        }
        boolean textVertical = (sumVarCols >= sumVarRows * 1.45)
                || (normCols >= normRows * 1.45 && sumVarCols > sumVarRows * 1.12);
        boolean textHorizontal = !textVertical && ((sumVarRows >= sumVarCols * 1.45)
                || (normRows >= normCols * 1.45 && sumVarRows > sumVarCols * 1.12));
        if (!textVertical && !textHorizontal) {
            int rot = allowNeuralRot90 ? 90 : stdRot;
            if (neuralRot180Prob >= 0.68f) rot = (rot + 180) % 360;
            float geomFix = (rot == 90 || rot == 270) ? (1.0f / rawGeomFix) : rawGeomFix;
            if (hasGeomDistort && geomFix >= 0.42f && geomFix <= 2.35f) {
                return new AutoLayoutTransform(rot, true, true, geomFix);
            }
            if (hasNeuralDistort) {
                return new AutoLayoutTransform(rot, true, true, neuralAspectFix);
            }
            return new AutoLayoutTransform(rot, false, false, 1.0f);
        }

        // Step 2: 8-connected 2D glyph aspect ratio (perp / para) inside 2D text cells
        int gridW = cxCount * cellSize;
        int gridH = cyCount * cellSize;
        boolean[] visited = new boolean[sw * sh];
        int[] stack = new int[4096];
        float[] ratios = new float[256];
        int ratioCount = 0;
        int maxGlyphW = Math.max(12, sw / 6);
        int maxGlyphH = Math.max(12, sh / 6);

        for (int y = 0; y < gridH && ratioCount < 2048; y++) {
            int cy = y / cellSize;
            int rowOff = y * sw;
            for (int x = 0; x < gridW; x++) {
                int idx = rowOff + x;
                if (visited[idx] || work[idx] >= thr) continue;
                int cx = x / cellSize;
                if (cellType[cy * cxCount + cx] != 2) continue;

                // Iterative 8-connected flood fill
                int sp = 0;
                stack[sp++] = idx;
                visited[idx] = true;
                int minX = x, maxX = x, minY = y, maxY = y;
                int area = 0;
                boolean touches1D = false;

                while (sp > 0) {
                    int cur = stack[--sp];
                    int px = cur % sw;
                    int py = cur / sw;
                    area++;
                    if (px < minX) minX = px;
                    if (px > maxX) maxX = px;
                    if (py < minY) minY = py;
                    if (py > maxY) maxY = py;

                    for (int dy = -1; dy <= 1; dy++) {
                        int ny = py + dy;
                        if (ny < 0 || ny >= gridH) continue;
                        int ncy = ny / cellSize;
                        int nRow = ny * sw;
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dy == 0) continue;
                            int nx = px + dx;
                            if (nx < 0 || nx >= gridW) continue;
                            int nIdx = nRow + nx;
                            if (visited[nIdx] || work[nIdx] >= thr) continue;
                            byte ct = cellType[ncy * cxCount + (nx / cellSize)];
                            if (ct == 1) {
                                touches1D = true;
                                continue;
                            }
                            visited[nIdx] = true;
                            if (sp == stack.length) {
                                stack = java.util.Arrays.copyOf(stack, stack.length * 2);
                            }
                            stack[sp++] = nIdx;
                        }
                    }
                }

                if (touches1D) continue;
                int bw = maxX - minX + 1;
                int bh = maxY - minY + 1;
                if (bw < 4 || bh < 4 || bw > maxGlyphW || bh > maxGlyphH || area < 10) continue;
                if (Math.max(bw, bh) > 4 * Math.min(bw, bh)) continue;
                float fill = area / (float) (bw * bh);
                if (fill < 0.18f || fill > 0.72f) continue;

                float perpOverPara = textVertical ? (bw / (float) bh) : (bh / (float) bw);
                if (ratioCount == ratios.length) {
                    ratios = java.util.Arrays.copyOf(ratios, ratios.length * 2);
                }
                ratios[ratioCount++] = perpOverPara;
            }
        }

        if (ratioCount < 10) {
            int rot = (textVertical && hasGeomDistort) ? 90
                    : ((textHorizontal && hasGeomDistort) ? 0 : stdRot);
            if (neuralRot180Prob >= 0.68f) rot = (rot + 180) % 360;
            float geomFix = (rot == 90 || rot == 270) ? (1.0f / rawGeomFix) : rawGeomFix;
            if (hasGeomDistort && geomFix >= 0.42f && geomFix <= 2.35f) {
                return new AutoLayoutTransform(rot, true, true, geomFix);
            }
            if ((neuralAspectFix >= 1.18f || neuralAspectFix <= 0.84f)
                    && neuralAspectFix >= 0.45f && neuralAspectFix <= 2.30f) {
                return new AutoLayoutTransform(rot, true, true, neuralAspectFix);
            }
            return new AutoLayoutTransform(rot, false, false, 1.0f);
        }
        java.util.Arrays.sort(ratios, 0, ratioCount);
        float p60 = ratios[(ratioCount * 60) / 100];

        // Step 3: Content-aligned rotation + exact geometric / glyph / neural continuous aspect fix
        int alignedRot = textVertical ? 90 : 0;
        int alignedRot4 = (neuralRot180Prob >= 0.68f) ? ((alignedRot + 180) % 360) : alignedRot;
        int wAfter = (alignedRot == 90) ? h : w;
        int hAfter = (alignedRot == 90) ? w : h;
        int effRows = dieCut
                ? targetRows
                : Math.round(printablePx * ((float) Math.max(w, h) / Math.max(1, Math.min(w, h))));
        float sx = printablePx / (float) Math.max(1, wAfter);
        float sy = effRows / (float) Math.max(1, hAfter);
        float corr = sy / Math.max(1e-5f, sx);
        float restored = p60 * corr;

        // Priority 1: Exact 1:1 geometric invariant (QR finder / MaxiCode bullseye)
        float alignedGeomFix = (alignedRot == 90) ? (1.0f / rawGeomFix) : rawGeomFix;
        if (hasGeomDistort && alignedGeomFix >= 0.42f && alignedGeomFix <= 2.35f) {
            return new AutoLayoutTransform(alignedRot4, true, true, alignedGeomFix);
        }

        // Priority 2: 2D glyph aspect distortion (both rotated+stretched AND 0-deg landscape-squeezed!)
        float glyphFix = Math.max(0.45f, Math.min(2.30f, 1.38f / Math.max(0.25f, p60)));
        boolean classicStretch = (p60 < 0.92f && corr > 1.22f && restored >= 1.02f && restored <= 2.10f)
                || (p60 > 2.05f && corr < 0.82f && restored >= 1.02f && restored <= 1.95f);
        boolean landscapeSquash = textHorizontal && p60 < 0.90f && glyphFix >= 1.25f;
        boolean neuralCorroborated = (p60 < 1.08f && neuralAspectFix >= 1.18f)
                || (p60 > 1.80f && neuralAspectFix <= 0.84f);
        if (classicStretch || landscapeSquash || neuralCorroborated) {
            float fusedFix = glyphFix;
            if ((glyphFix > 1.0f && neuralAspectFix > 1.08f)
                    || (glyphFix < 1.0f && neuralAspectFix < 0.92f)) {
                fusedFix = Math.max(0.45f, Math.min(2.30f, 0.72f * glyphFix + 0.28f * neuralAspectFix));
            }
            return new AutoLayoutTransform(alignedRot4, true, true, fusedFix);
        }

        // Near-square unstretched orientation disambiguation on portrait QL targets
        if (p60 >= 1.05f && p60 <= 1.90f && textWinCount >= 3 && targetRows > printablePx * 1.15f) {
            if (whRatio >= 0.85f && whRatio <= 1.0f
                    && (sumVarCols >= sumVarRows * 1.85
                    || (normCols >= normRows * 1.75 && sumVarCols >= sumVarRows * 1.35))) {
                int r90 = (neuralRot180Prob >= 0.68f) ? 270 : 90;
                return new AutoLayoutTransform(r90, false, false, 1.0f);
            }
            if (whRatio > 1.0f && whRatio <= 1.18f
                    && (sumVarRows >= sumVarCols * 1.75
                    || (normRows >= normCols * 1.65 && sumVarRows >= sumVarCols * 1.30))) {
                int r0 = (neuralRot180Prob >= 0.68f) ? 180 : 0;
                return new AutoLayoutTransform(r0, false, false, 1.0f);
            }
        }
        int finalStdRot = (neuralRot180Prob >= 0.68f) ? ((stdRot + 180) % 360) : stdRot;
        return new AutoLayoutTransform(finalStdRot, false, false, 1.0f);
    }

    /**
     * Detects content blocks from the per-row ink profile. A gap larger than
     * {@code gapPx} pixels ends the current block.
     *
     * @return [start0, end0, start1, end1, ...]
     */
    public static int[] computeBlocks(long[] rowInk, int gapPx) {
        java.util.ArrayList<int[]> blocks = new java.util.ArrayList<>();
        int h = rowInk.length;
        int start = -1;
        int gap = 0;
        for (int y = 0; y < h; y++) {
            if (rowInk[y] > 0) {
                if (start < 0) start = y;
                gap = 0;
            } else if (start >= 0) {
                if (++gap > gapPx) {
                    blocks.add(new int[]{start, y - gap});
                    start = -1;
                    gap = 0;
                }
            }
        }
        if (start >= 0) blocks.add(new int[]{start, h - 1});
        int[] out = new int[blocks.size() * 2];
        for (int i = 0; i < blocks.size(); i++) {
            out[2 * i] = blocks.get(i)[0];
            out[2 * i + 1] = blocks.get(i)[1];
        }
        return out;
    }

    /** Index of the densest block (highest total ink), or -1 if none. */
    public static int densestBlock(long[] rowInk, int[] blocks) {
        int best = -1;
        long bestInk = -1;
        for (int i = 0; 2 * i + 1 < blocks.length; i++) {
            long ink = 0;
            for (int y = blocks[2 * i]; y <= blocks[2 * i + 1]; y++) ink += rowInk[y];
            if (ink > bestInk) {
                bestInk = ink;
                best = i;
            }
        }
        return best;
    }

    /**
     * Returns all content blocks that represent substantial labels (height >= {@code minHeightPx}
     * and total ink >= {@code minInkRatio} of the densest block), in top-to-bottom order.
     * Used to split multi-label A4/Letter sheets (e.g. 2-up shipping or FBA labels).
     */
    public static int[] significantBlocks(long[] rowInk, int[] blocks,
                                          int minHeightPx, double minInkRatio) {
        if (rowInk == null || blocks == null || blocks.length < 2) return new int[0];
        int count = blocks.length / 2;
        long[] inks = new long[count];
        long maxInk = 0;
        for (int i = 0; i < count; i++) {
            int y0 = Math.max(0, blocks[2 * i]);
            int y1 = Math.min(rowInk.length - 1, blocks[2 * i + 1]);
            long sum = 0;
            for (int y = y0; y <= y1; y++) sum += rowInk[y];
            inks[i] = sum;
            if (sum > maxInk) maxInk = sum;
        }
        if (maxInk <= 0) return new int[0];
        double threshold = maxInk * minInkRatio;
        java.util.ArrayList<Integer> kept = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            int y0 = blocks[2 * i];
            int y1 = blocks[2 * i + 1];
            int h = y1 - y0 + 1;
            if (h >= minHeightPx && inks[i] >= threshold) {
                kept.add(y0);
                kept.add(y1);
            }
        }
        int[] out = new int[kept.size()];
        for (int i = 0; i < kept.size(); i++) out[i] = kept.get(i);
        return out;
    }

    /**
     * Clears thin single-line browser running headers/footers (e.g. URL at top 6% or
     * "2 of 2 / timestamp" at bottom 6%) from a per-row ink profile BEFORE coarse
     * block merging ({@link #computeBlocks}), preventing a close URL header (~55-110 px gap)
     * from fusing onto a Return Authorization Slip or label below it.
     */
    public static long[] clearRunningHeadersFooters(long[] rowInk) {
        if (rowInk == null) return null;
        long[] cleaned = rowInk.clone();
        int h = cleaned.length;
        if (h < 200) return cleaned;

        int fineGap = Math.max(8, h / 140);
        int[] fine = computeBlocks(cleaned, fineGap);
        if (fine.length < 4) return cleaned;

        int maxLineH = Math.max(32, h / 40);
        int minSep = Math.max(16, h / 80);
        int topZone = (h * 60) / 1000;
        int botZone = (h * 940) / 1000;

        boolean hasSubstantialBody = false;
        for (int i = 0; 2 * i + 1 < fine.length; i++) {
            if (fine[2 * i + 1] - fine[2 * i] + 1 > maxLineH) {
                hasSubstantialBody = true;
                break;
            }
        }
        if (!hasSubstantialBody) return cleaned;

        // Top running header
        int ty0 = fine[0], ty1 = fine[1];
        if (ty0 <= topZone && (ty1 - ty0 + 1) <= maxLineH && (fine[2] - ty1) > minSep) {
            for (int y = ty0; y <= ty1; y++) cleaned[y] = 0;
        }
        // Bottom running footer
        int last = fine.length / 2 - 1;
        int fy0 = fine[2 * last], fy1 = fine[2 * last + 1];
        if (fy1 >= botZone && (fy1 - fy0 + 1) <= maxLineH && (fy0 - fine[2 * last - 1]) > minSep) {
            for (int y = fy0; y <= fy1; y++) cleaned[y] = 0;
        }
        return cleaned;
    }

    /**
     * Strips thin single-line browser running headers/footers (e.g. URL at top 4.5% or
     * "1 of 2 / timestamp" at bottom 4.5%) when substantial content blocks exist in between.
     */
    public static int[] stripRunningHeadersFooters(long[] rowInk, int[] blocks, int pageH) {
        if (blocks == null || blocks.length < 4 || pageH <= 0) return blocks;
        int maxThinH = Math.max(48, pageH / 40);
        int topLimit = (pageH * 45) / 1000;
        int botLimit = (pageH * 955) / 1000;
        java.util.ArrayList<Integer> kept = new java.util.ArrayList<>();
        for (int i = 0; 2 * i + 1 < blocks.length; i++) {
            int y0 = blocks[2 * i];
            int y1 = blocks[2 * i + 1];
            int bh = y1 - y0 + 1;
            boolean isTopHdr = (y0 <= topLimit && bh <= maxThinH);
            boolean isBotFtr = (y1 >= botLimit && bh <= maxThinH);
            if (!isTopHdr && !isBotFtr) {
                kept.add(y0);
                kept.add(y1);
            }
        }
        if (kept.isEmpty()) return blocks;
        int[] out = new int[kept.size()];
        for (int i = 0; i < kept.size(); i++) out[i] = kept.get(i);
        return out;
    }

    /**
     * Detects solid-bordered, dashed, or dotted cut-line shipping labels embedded inside full-page
     * A4/Letter instruction sheets (e.g. Amazon "Print Label & instructions", UPS, USPS, FedEx,
     * eBay, Pirate Ship, PayPal, DHL) — including portrait 4x6 and landscape side-by-side 2-up sheets.
     *
     * Returns non-overlapping label boxes {@code [x0, y0, x1, y1]} in reading order
     * (top-to-bottom, left-to-right within the same row band), or an empty list when none is present.
     */
    public static List<int[]> detectFramedLabels(int[] lum, int w, int h) {
        java.util.ArrayList<int[]> result = new java.util.ArrayList<>();
        if (lum == null || w < 120 || h < 120 || lum.length < w * h) return result;

        final int thrBorder = 215;
        final int thrInterior = 195;
        int xMin = 4;
        int xMax = w - 5;
        int yMin = 4;
        int yMax = h - 5;
        int minSpan = (w * 30) / 100;

        // 1. Detect horizontal solid, dashed, or dotted border/cut-line segments
        java.util.ArrayList<int[]> rawLines = new java.util.ArrayList<>();
        for (int y = yMin; y <= yMax; y++) {
            int row0 = y * w;
            int row1 = (y + 1 < h) ? (row0 + w) : row0;
            // Scan for distinct horizontal line segments separated by large gaps (> 6% of w)
            // so side-by-side 2-up framed labels on landscape sheets are both detected cleanly.
            int segGapMax = Math.max(42, w / 16);
            int x = xMin;
            while (x <= xMax) {
                while (x <= xMax && Math.min(lum[row0 + x], lum[row1 + x]) >= thrBorder) x++;
                if (x > xMax) break;
                int fx = x;
                int lx = x;
                int dark = 0;
                int runs = 0;
                int curWhite = 0;
                int maxWhite = 0;
                boolean inDark = false;
                while (x <= xMax) {
                    boolean isD = Math.min(lum[row0 + x], lum[row1 + x]) < thrBorder;
                    if (isD) {
                        if (!inDark) {
                            if (runs > 0 && curWhite > segGapMax) break;
                            runs++;
                            inDark = true;
                            if (curWhite > maxWhite) maxWhite = curWhite;
                            curWhite = 0;
                        }
                        dark++;
                        lx = x;
                    } else {
                        inDark = false;
                        curWhite++;
                        if (curWhite > segGapMax) {
                            x++;
                            break;
                        }
                    }
                    x++;
                }
                int span = lx - fx + 1;
                if (span < minSpan) continue;
                boolean isSolid = (dark * 100 >= span * 75 && maxWhite <= Math.max(14, span / 25));
                boolean isDashed = (dark * 100 >= span * 14 && dark * 100 < span * 75
                        && runs >= 8 && maxWhite <= Math.max(32, span / 12));
                if (isSolid || isDashed) {
                    // Verify uniform coverage across all 6 horizontal slices of [fx..lx]
                    boolean uniformH = true;
                    for (int s = 0; s < 6; s++) {
                        int sx0 = fx + (s * span) / 6;
                        int sx1 = fx + ((s + 1) * span) / 6 - 1;
                        int sLen = Math.max(1, sx1 - sx0 + 1);
                        int sDark = 0;
                        for (int sx = sx0; sx <= sx1; sx++) {
                            if (Math.min(lum[row0 + sx], lum[row1 + sx]) < thrBorder) sDark++;
                        }
                        if (sDark * 100 < sLen * 10) {
                            uniformH = false;
                            break;
                        }
                    }
                    if (uniformH) {
                        rawLines.add(new int[]{y, fx, lx});
                    }
                }
            }
        }
        if (rawLines.size() < 2) return result;

        // Cluster adjacent candidate rows within <= 5 px and aligned X span into single horizontal lines
        java.util.ArrayList<int[]> hLines = new java.util.ArrayList<>();
        boolean[] used = new boolean[rawLines.size()];
        for (int i = 0; i < rawLines.size(); i++) {
            if (used[i]) continue;
            used[i] = true;
            int[] first = rawLines.get(i);
            int gStart = first[0];
            int gEnd = gStart;
            int gX0 = first[1];
            int gX1 = first[2];
            for (int j = i + 1; j < rawLines.size(); j++) {
                if (used[j]) continue;
                int[] cur = rawLines.get(j);
                if (cur[0] - gEnd > 5) break;
                if (Math.abs(cur[1] - gX0) <= 24 && Math.abs(cur[2] - gX1) <= 24) {
                    used[j] = true;
                    gEnd = cur[0];
                    if (cur[1] < gX0) gX0 = cur[1];
                    if (cur[2] > gX1) gX1 = cur[2];
                }
            }
            hLines.add(new int[]{(gStart + gEnd) / 2, gX0, gX1});
        }
        if (hLines.size() < 2) return result;

        // 2. Pair top/bottom horizontal lines and verify vertical solid/dashed/dotted walls & interior
        int xTol = Math.max(16, w / 40);
        long pageArea = (long) w * h;
        java.util.ArrayList<int[]> candidates = new java.util.ArrayList<>();
        for (int i = 0; i < hLines.size(); i++) {
            int[] top = hLines.get(i);
            for (int j = i + 1; j < hLines.size(); j++) {
                int[] bot = hLines.get(j);
                if (Math.abs(top[1] - bot[1]) > xTol || Math.abs(top[2] - bot[2]) > xTol) continue;
                int bx0 = Math.min(top[1], bot[1]);
                int bx1 = Math.max(top[2], bot[2]);
                int by0 = top[0];
                int by1 = bot[0];
                int bw = bx1 - bx0 + 1;
                int bh = by1 - by0 + 1;
                if (bh < h / 6 || bw < minSpan) continue;
                long area = (long) bw * bh;
                if (area * 100 < pageArea * 11 || area * 100 > pageArea * 90) continue;
                float aspect = Math.max(bw, bh) / (float) Math.max(1, Math.min(bw, bh));
                if (aspect < 1.05f || aspect > 2.85f) continue;

                int leftWallX = findVerticalBorderWall(lum, w, h, bx0 - 4, bx0 + 6, by0, by1, thrBorder);
                if (leftWallX < 0) continue;
                int rightWallX = findVerticalBorderWall(lum, w, h, bx1 - 6, bx1 + 4, by0, by1, thrBorder);
                if (rightWallX < 0) continue;

                // Reject boxes that overshoot past a real bottom/top border into a wall-free overhang
                // (e.g. a dotted horizontal scissors tear-line below a shipping label).
                boolean overhang = false;
                for (int k = i + 1; k < j; k++) {
                    int[] mid = hLines.get(k);
                    if (mid[0] <= by0 + 24 || mid[0] >= by1 - 24) continue;
                    if (Math.abs(mid[1] - bx0) <= xTol && Math.abs(mid[2] - bx1) <= xTol) {
                        if (verticalWallDensityPct(lum, w, leftWallX, by0, mid[0], thrBorder) < 12
                                || verticalWallDensityPct(lum, w, rightWallX, by0, mid[0], thrBorder) < 12
                                || verticalWallDensityPct(lum, w, leftWallX, mid[0], by1, thrBorder) < 12
                                || verticalWallDensityPct(lum, w, rightWallX, mid[0], by1, thrBorder) < 12) {
                            overhang = true;
                            break;
                        }
                    }
                }
                if (overhang) continue;

                // Verify non-empty label interior (3%..72% ink)
                int ix0 = Math.min(rightWallX - 1, leftWallX + 12);
                int ix1 = Math.max(ix0 + 1, rightWallX - 12);
                int iy0 = Math.min(by1 - 1, by0 + 12);
                int iy1 = Math.max(iy0 + 1, by1 - 12);
                long sampleTotal = 0;
                long sampleDark = 0;
                for (int y = iy0; y <= iy1; y += 2) {
                    int rowOff = y * w;
                    for (int x = ix0; x <= ix1; x += 2) {
                        sampleTotal++;
                        if (lum[rowOff + x] < thrInterior) sampleDark++;
                    }
                }
                if (sampleTotal == 0 || sampleDark * 100 < sampleTotal * 3
                        || sampleDark * 100 > sampleTotal * 72) {
                    continue;
                }
                candidates.add(new int[]{leftWallX, by0, rightWallX, by1});
            }
        }
        if (candidates.isEmpty()) return result;

        // Deduplicate overlapping boxes (keep largest area first), then sort in reading order
        java.util.Collections.sort(candidates, new java.util.Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                long aa = (long) (a[2] - a[0] + 1) * (a[3] - a[1] + 1);
                long bb = (long) (b[2] - b[0] + 1) * (b[3] - b[1] + 1);
                return Long.compare(bb, aa);
            }
        });
        for (int[] c : candidates) {
            boolean overlaps = false;
            for (int[] k : result) {
                int ox = Math.min(c[2], k[2]) - Math.max(c[0], k[0]);
                int oy = Math.min(c[3], k[3]) - Math.max(c[1], k[1]);
                if (ox > 0 && oy > 0) {
                    overlaps = true;
                    break;
                }
            }
            if (!overlaps) result.add(c);
        }
        final int rowBandTol = Math.max(16, h / 8);
        java.util.Collections.sort(result, new java.util.Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                if (Math.abs(a[1] - b[1]) <= rowBandTol) {
                    return Integer.compare(a[0], b[0]);
                }
                return Integer.compare(a[1], b[1]);
            }
        });
        return result;
    }

    private static int verticalWallDensityPct(int[] lum, int w, int cx, int y0, int y1, int thr) {
        int len = y1 - y0 + 1;
        if (len <= 0) return 0;
        int dark = 0;
        for (int y = y0; y <= y1; y++) {
            int off = y * w + cx;
            if (lum[off - 1] < thr || lum[off] < thr || lum[off + 1] < thr) dark++;
        }
        return (dark * 100) / len;
    }

    private static int findVerticalBorderWall(int[] lum, int w, int h,
                                              int xFrom, int xTo, int y0, int y1, int thr) {
        int bh = y1 - y0 + 1;
        if (bh < 20) return -1;
        int xs = Math.max(1, xFrom);
        int xe = Math.min(w - 2, xTo);
        int maxCornerGap = Math.max(16, bh / 28);
        int bestX = -1;
        int bestDark = -1;
        int[] segDark = new int[6];
        for (int cx = xs; cx <= xe; cx++) {
            int vDark = 0;
            int vRuns = 0;
            int curW = 0;
            int maxW = 0;
            int firstDarkY = -1;
            int lastDarkY = -1;
            boolean inD = false;
            java.util.Arrays.fill(segDark, 0);
            for (int y = y0; y <= y1; y++) {
                int off = y * w + cx;
                boolean isD = lum[off - 1] < thr || lum[off] < thr || lum[off + 1] < thr;
                if (isD) {
                    vDark++;
                    if (firstDarkY < 0) firstDarkY = y;
                    lastDarkY = y;
                    int seg = ((y - y0) * 6) / bh;
                    if (seg >= 6) seg = 5;
                    segDark[seg]++;
                    if (!inD) {
                        vRuns++;
                        inD = true;
                        if (curW > maxW) maxW = curW;
                        curW = 0;
                    }
                } else {
                    inD = false;
                    curW++;
                }
            }
            if (curW > maxW) maxW = curW;
            if (firstDarkY < 0 || (firstDarkY - y0) > maxCornerGap || (y1 - lastDarkY) > maxCornerGap) {
                continue;
            }
            boolean isSolid = vDark * 100 >= bh * 75 && maxW <= Math.max(14, bh / 25);
            boolean isDashed = vDark * 100 >= bh * 14 && vRuns >= 6
                    && maxW <= Math.max(32, bh / 14);
            if (!isSolid && !isDashed) continue;

            // Verify wall is present in every 1/6th vertical slice of [y0..y1]
            int sliceLen = Math.max(1, bh / 6);
            boolean uniformV = true;
            for (int s = 0; s < 6; s++) {
                if (segDark[s] * 100 < sliceLen * 10) {
                    uniformV = false;
                    break;
                }
            }
            if (uniformV && vDark > bestDark) {
                bestDark = vDark;
                bestX = cx;
            }
        }
        return bestX;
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
     * Detects isolated full-width horizontal dashed/dotted tear/cut/fold lines (e.g. "---✂---")
     * with blank whitespace both above and below (never matches solid divider bars or box borders).
     *
     * @return [cy0_a, cy1_a, cy0_b, cy1_b, ...]
     */
    public static int[] findIsolatedHorizontalCutLines(int[] lum, int w, int h) {
        if (lum == null || w < 100 || h < 100 || lum.length < w * h) return new int[0];
        final int thr = 210;
        long[] rowInk = new long[h];
        for (int y = 0; y < h; y++) {
            int base = y * w;
            long c = 0;
            for (int x = 0; x < w; x++) {
                if (lum[base + x] < thr) c++;
            }
            rowInk[y] = (c >= 5) ? c : 0;
        }
        int maxBandH = Math.max(6, h / 200);
        int minBlank = Math.max(8, h / 180);
        int minSpan = (w * 50) / 100;
        java.util.ArrayList<Integer> cuts = new java.util.ArrayList<>();

        int y = 0;
        while (y < h) {
            if (rowInk[y] == 0) {
                y++;
                continue;
            }
            int cy0 = y;
            while (y < h && rowInk[y] > 0) y++;
            int cy1 = y - 1;
            int bh = cy1 - cy0 + 1;
            if (bh > maxBandH) continue;
            if (cy0 < minBlank || cy1 + minBlank >= h) continue;

            boolean clearAbove = true;
            for (int k = cy0 - minBlank; k < cy0; k++) {
                if (rowInk[k] > 0) {
                    clearAbove = false;
                    break;
                }
            }
            if (!clearAbove) continue;
            boolean clearBelow = true;
            for (int k = cy1 + 1; k <= cy1 + minBlank; k++) {
                if (rowInk[k] > 0) {
                    clearBelow = false;
                    break;
                }
            }
            if (!clearBelow) continue;

            // Combine dark pixels across [cy0..cy1] per column and verify dashed/dotted pattern
            int fx = -1, lx = -1;
            int dark = 0;
            int runs = 0;
            boolean inDark = false;
            for (int x = 0; x < w; x++) {
                boolean isD = false;
                for (int r = cy0; r <= cy1; r++) {
                    if (lum[r * w + x] < thr) {
                        isD = true;
                        break;
                    }
                }
                if (isD) {
                    if (fx < 0) fx = x;
                    lx = x;
                    dark++;
                    if (!inDark) {
                        runs++;
                        inDark = true;
                    }
                } else {
                    inDark = false;
                }
            }
            if (fx < 0) continue;
            int span = lx - fx + 1;
            boolean isDashedCut = (span >= minSpan && runs >= 10 && dark * 100 < span * 75);
            // Also detect FedEx / UPS.com thin isolated mid-page solid horizontal fold lines
            boolean isMidSolidFold = false;
            if (!isDashedCut && bh <= Math.max(4, h / 300)
                    && cy0 >= (h * 36) / 100 && cy1 <= (h * 66) / 100
                    && span >= (w * 78) / 100 && dark * 100 >= span * 75) {
                int minSolidBlank = Math.max(20, h / 55);
                if (cy0 >= minSolidBlank && cy1 + minSolidBlank < h) {
                    boolean okA = true, okB = true;
                    for (int k = cy0 - minSolidBlank; k < cy0; k++) {
                        if (rowInk[k] > 0) { okA = false; break; }
                    }
                    for (int k = cy1 + 1; k <= cy1 + minSolidBlank; k++) {
                        if (rowInk[k] > 0) { okB = false; break; }
                    }
                    isMidSolidFold = okA && okB;
                }
            }
            if (isDashedCut || isMidSolidFold) {
                cuts.add(cy0);
                cuts.add(cy1);
            }
        }
        int[] out = new int[cuts.size()];
        for (int i = 0; i < cuts.size(); i++) out[i] = cuts.get(i);
        return out;
    }

    /**
     * Splits content blocks from {@link #computeBlocks} wherever an explicit cut-line range
     * {@code [cy0, cy1]} falls inside a block, trimming resulting sub-blocks to non-zero {@code rowInk}.
     */
    public static int[] splitBlocksAtCuts(int[] blocks, long[] rowInk, int[] cutYs) {
        if (blocks == null || blocks.length < 2 || rowInk == null || cutYs == null || cutYs.length < 2) {
            return blocks;
        }
        java.util.ArrayList<int[]> cur = new java.util.ArrayList<>();
        for (int i = 0; 2 * i + 1 < blocks.length; i++) {
            cur.add(new int[]{blocks[2 * i], blocks[2 * i + 1]});
        }
        for (int c = 0; 2 * c + 1 < cutYs.length; c++) {
            int cy0 = cutYs[2 * c];
            int cy1 = cutYs[2 * c + 1];
            java.util.ArrayList<int[]> next = new java.util.ArrayList<>();
            for (int[] b : cur) {
                if (cy1 < b[0] || cy0 > b[1]) {
                    next.add(b);
                    continue;
                }
                int a0 = b[0], a1 = Math.min(b[1], cy0 - 1);
                while (a0 <= a1 && rowInk[a0] == 0) a0++;
                while (a1 >= a0 && rowInk[a1] == 0) a1--;
                if (a0 <= a1) next.add(new int[]{a0, a1});

                int d0 = Math.max(b[0], cy1 + 1), d1 = b[1];
                while (d0 <= d1 && rowInk[d0] == 0) d0++;
                while (d1 >= d0 && rowInk[d1] == 0) d1--;
                if (d0 <= d1) next.add(new int[]{d0, d1});
            }
            cur = next;
        }
        int[] out = new int[cur.size() * 2];
        for (int i = 0; i < cur.size(); i++) {
            out[2 * i] = cur.get(i)[0];
            out[2 * i + 1] = cur.get(i)[1];
        }
        return out;
    }

    /**
     * Scans below a framed shipping label ({@code y > afterY}) for a trailing barcode slip
     * (e.g. Amazon's Return Authorization Slip with its RMA 1D barcode on a 1-page return PDF).
     * Returns {@code [x0, y0, x1, y1]} or null if only plain text / cut-lines appear below.
     */
    public static int[] findTrailingBarcodeSlip(int[] lum, int w, int h, int afterY) {
        if (lum == null || w < 100 || h < 100 || lum.length < w * h) return null;
        int startY = Math.max(0, afterY + Math.max(10, h / 110));
        if (startY >= h - 40) return null;

        final int thr = 195;
        long[] subInk = new long[h];
        for (int y = startY; y < h; y++) {
            int base = y * w;
            long c = 0;
            for (int x = 0; x < w; x++) {
                if (lum[base + x] < thr) c++;
            }
            subInk[y] = (c >= 5) ? c : 0;
        }

        // Clear any thin bottom browser running footer ("1 of 2 / timestamp")
        int[] fine = computeBlocks(subInk, Math.max(8, h / 140));
        if (fine.length >= 2) {
            int last = fine.length / 2 - 1;
            int fy0 = fine[2 * last], fy1 = fine[2 * last + 1];
            int maxLineH = Math.max(32, h / 40);
            if (fy1 >= (h * 940) / 1000 && (fy1 - fy0 + 1) <= maxLineH) {
                for (int y = fy0; y <= fy1; y++) subInk[y] = 0;
            }
        }

        // Zero any isolated horizontal dashed/dotted scissors cut-lines
        int[] cuts = findIsolatedHorizontalCutLines(lum, w, h);
        for (int c = 0; 2 * c + 1 < cuts.length; c++) {
            int cy0 = Math.max(startY, cuts[2 * c]);
            int cy1 = Math.min(h - 1, cuts[2 * c + 1]);
            for (int y = cy0; y <= cy1; y++) subInk[y] = 0;
        }

        int[] blocks = computeBlocks(subInk, Math.max(32, h / 20));
        int minSlipH = Math.max(48, h / 22);
        for (int i = 0; 2 * i + 1 < blocks.length; i++) {
            int by0 = blocks[2 * i];
            int by1 = blocks[2 * i + 1];
            if (by1 - by0 + 1 < minSlipH) continue;
            int bx0 = w, bx1 = -1;
            for (int y = by0; y <= by1; y++) {
                int base = y * w;
                for (int x = 0; x < w; x++) {
                    if (lum[base + x] < thr) {
                        if (x < bx0) bx0 = x;
                        if (x > bx1) bx1 = x;
                    }
                }
            }
            if (bx1 > bx0 + 40 && (hasBarcode1D(lum, w, h, bx0, by0, bx1, by1)
                    || hasMatrixCode2D(lum, w, h, bx0, by0, bx1, by1))) {
                return new int[]{bx0, by0, bx1, by1};
            }
        }
        return null;
    }

    /**
     * Detects 2 side-by-side label/receipt columns on a landscape page ({@code w > 1.12 * h}),
     * e.g. PayPal / eBay / Pirate Ship / USPS 11"x8.5" half-sheets separated by a vertical
     * center gutter or vertical dashed fold line.
     *
     * @return list of 2 {@code [x0, y0, x1, y1]} rectangles (left, right), or empty list
     */
    public static List<int[]> detectSideBySideColumns(int[] lum, int w, int h, int y0, int y1) {
        java.util.ArrayList<int[]> cols = new java.util.ArrayList<>();
        if (lum == null || w < 200 || h < 120 || lum.length < w * h) return cols;
        if (w <= (h * 112) / 100) return cols;
        int ry0 = Math.max(0, y0);
        int ry1 = Math.min(h - 1, y1);
        int rh = ry1 - ry0 + 1;
        if (rh < h / 4) return cols;

        final int thr = 195;
        long[] colInk = new long[w];
        for (int x = 0; x < w; x++) {
            long c = 0;
            for (int y = ry0; y <= ry1; y++) {
                if (lum[y * w + x] < thr) c++;
            }
            colInk[x] = (c >= 4) ? c : 0;
        }

        // Erase any isolated thin vertical dashed/dotted center fold line in [35%..65%] of w
        int maxFoldW = Math.max(6, w / 200);
        int minBlankCols = Math.max(8, w / 180);
        int cxLo = (w * 35) / 100;
        int cxHi = (w * 65) / 100;
        int x = cxLo;
        while (x <= cxHi) {
            if (colInk[x] == 0) {
                x++;
                continue;
            }
            int fx0 = x;
            while (x <= cxHi && colInk[x] > 0) x++;
            int fx1 = x - 1;
            if (fx1 - fx0 + 1 > maxFoldW) continue;
            if (fx0 < minBlankCols || fx1 + minBlankCols >= w) continue;
            boolean clearL = true, clearR = true;
            for (int k = fx0 - minBlankCols; k < fx0; k++) {
                if (colInk[k] > 0) { clearL = false; break; }
            }
            for (int k = fx1 + 1; k <= fx1 + minBlankCols; k++) {
                if (colInk[k] > 0) { clearR = false; break; }
            }
            if (!clearL || !clearR) continue;
            int vDark = 0, vRuns = 0;
            boolean inD = false;
            for (int y = ry0; y <= ry1; y++) {
                boolean d = false;
                for (int c = fx0; c <= fx1; c++) {
                    if (lum[y * w + c] < 210) { d = true; break; }
                }
                if (d) {
                    vDark++;
                    if (!inD) { vRuns++; inD = true; }
                } else {
                    inD = false;
                }
            }
            if (vRuns >= 10 && vDark * 100 < rh * 75) {
                for (int c = fx0; c <= fx1; c++) colInk[c] = 0;
            }
        }

        int[] colBlocks = computeBlocks(colInk, Math.max(32, w / 28));
        if (colBlocks.length != 4) return cols;
        int lw = colBlocks[1] - colBlocks[0] + 1;
        int rw = colBlocks[3] - colBlocks[2] + 1;
        int gapCenter = (colBlocks[1] + colBlocks[2]) / 2;
        if (lw < w / 5 || rw < w / 5 || gapCenter < (w * 28) / 100 || gapCenter > (w * 72) / 100) {
            return cols;
        }

        for (int i = 0; i < 2; i++) {
            int cx0 = colBlocks[2 * i];
            int cx1 = colBlocks[2 * i + 1];
            int ty0 = ry1, ty1 = ry0;
            for (int y = ry0; y <= ry1; y++) {
                int base = y * w;
                for (int col = cx0; col <= cx1; col++) {
                    if (lum[base + col] < thr) {
                        if (y < ty0) ty0 = y;
                        if (y > ty1) ty1 = y;
                        break;
                    }
                }
            }
            if (ty1 > ty0 + 20) {
                cols.add(new int[]{cx0, ty0, cx1, ty1});
            }
        }
        return cols.size() == 2 ? cols : new java.util.ArrayList<int[]>();
    }

    /** Auto-crop detection modes (zero-setup, 100% offline). */
    public static final int CROP_HYBRID = 0;  // Smart Hybrid: Framed + 1D/2D Anchors + On-Device AI
    public static final int CROP_NEURAL = 1;  // Embedded On-Device INT8 Mini Neural Detector + Edge Snap
    public static final int CROP_CLASSIC = 2; // Fast Deterministic Rules + 1D/2D Anchors (no neural net)

    /** Print content scope modes ("What to print"). */
    public static final int SCOPE_SMART_AUTO = 0;      // Smart: Labels on docs/waybills, Full Photo on photos
    public static final int SCOPE_LABELS_ONLY = 1;     // Extract shipping labels & RMA slips only
    public static final int SCOPE_BARCODE_QR_ONLY = 2; // Extract tight QR code or 1D barcode only
    public static final int SCOPE_FULL_PAGE = 3;       // Print full uncropped page or photo

    /**
     * Returns true when the target print medium is a small tape or compact die-cut/fixed-length
     * sticker (narrow rolls <= 54 mm / ~2.1" with printablePx < 650, or die-cut / fixed-length
     * media with short side < 650 dots [~2.17"] or long side <= 780 dots [~2.60"], such as
     * 58x58 mm ~2.3"x2.3" round, 23x23, 24x24, 29x42, 39x48, 52x29, 62x29, 29x90, 38x90, 102x51).
     *
     * Full-label media (62 mm & 102/103 mm continuous rolls with auto-length, and 60x86,
     * 62x100, 102x152, 103x164 mm die-cut labels) return false.
     */
    public static boolean isSmallPrintMedium(int printablePx, int areaRows,
                                             boolean dieCut, boolean autoLength) {
        if (printablePx <= 0) return false;
        if (printablePx < 650) return true;
        if (dieCut || !autoLength) {
            if (areaRows <= 0) return false;
            int minSide = Math.min(printablePx, areaRows);
            int maxSide = Math.max(printablePx, areaRows);
            if (minSide < 650 || maxSide <= 780) return true;
        }
        return false;
    }

    /**
     * Recommends the default print scope for Smart (Auto) mode:
     * - Natural non-label photos (keepPhoto == true) -> SCOPE_FULL_PAGE
     * - Small tape / compact medium with a 2D QR/matrix code -> SCOPE_BARCODE_QR_ONLY
     * - Detected shipping/return label -> SCOPE_LABELS_ONLY
     * - Otherwise -> SCOPE_FULL_PAGE
     */
    public static int recommendSmartScope(boolean keepPhoto, boolean hasLabel,
                                          boolean hasQr, boolean smallMedium) {
        if (keepPhoto) return SCOPE_FULL_PAGE;
        if (smallMedium && hasQr) return SCOPE_BARCODE_QR_ONLY;
        return hasLabel ? SCOPE_LABELS_ONLY : SCOPE_FULL_PAGE;
    }

    /** Bitmask constants for interactive corner/edge crop handles. */
    public static final int CROP_HANDLE_NONE = 0;
    public static final int CROP_HANDLE_LEFT = 1;
    public static final int CROP_HANDLE_TOP = 2;
    public static final int CROP_HANDLE_RIGHT = 4;
    public static final int CROP_HANDLE_BOTTOM = 8;

    /** Converts pixel crop [x0,y0,x1,y1] (or null for full frame) to normalized [0..1] floats. */
    public static float[] cropToNormalized(int[] crop, int srcW, int srcH) {
        if (crop == null || crop.length < 4 || srcW <= 1 || srcH <= 1) {
            return new float[]{0f, 0f, 1f, 1f};
        }
        float nx0 = Math.max(0f, Math.min(1f, crop[0] / (float) srcW));
        float ny0 = Math.max(0f, Math.min(1f, crop[1] / (float) srcH));
        float nx1 = Math.max(0f, Math.min(1f, (crop[2] + 1) / (float) srcW));
        float ny1 = Math.max(0f, Math.min(1f, (crop[3] + 1) / (float) srcH));
        if (nx1 <= nx0 + 0.01f) {
            nx0 = 0f;
            nx1 = 1f;
        }
        if (ny1 <= ny0 + 0.01f) {
            ny0 = 0f;
            ny1 = 1f;
        }
        return new float[]{nx0, ny0, nx1, ny1};
    }

    /** Converts normalized [nx0,ny0,nx1,ny1] in [0..1] to valid pixel crop [x0,y0,x1,y1]. */
    public static int[] normalizedToCrop(float[] norm, int srcW, int srcH) {
        int w = Math.max(2, srcW);
        int h = Math.max(2, srcH);
        if (norm == null || norm.length < 4) {
            return new int[]{0, 0, w - 1, h - 1};
        }
        int minSpanX = Math.min(w - 1, Math.max(1, Math.min(16, w / 4)));
        int minSpanY = Math.min(h - 1, Math.max(1, Math.min(16, h / 4)));
        int x0 = Math.max(0, Math.min(w - 1 - minSpanX, Math.round(norm[0] * w)));
        int y0 = Math.max(0, Math.min(h - 1 - minSpanY, Math.round(norm[1] * h)));
        int x1 = Math.max(x0 + minSpanX, Math.min(w - 1, Math.round(norm[2] * w) - 1));
        int y1 = Math.max(y0 + minSpanY, Math.min(h - 1, Math.round(norm[3] * h) - 1));
        return new int[]{x0, y0, x1, y1};
    }

    /** Forward-maps unrotated normalized crop [nx0,ny0,nx1,ny1] into rotDeg (0/90/180/270 CW) frame. */
    public static float[] rotateNormalizedCrop(float[] norm, int rotDeg) {
        float nx0 = (norm != null && norm.length >= 4) ? norm[0] : 0f;
        float ny0 = (norm != null && norm.length >= 4) ? norm[1] : 0f;
        float nx1 = (norm != null && norm.length >= 4) ? norm[2] : 1f;
        float ny1 = (norm != null && norm.length >= 4) ? norm[3] : 1f;
        int r = ((rotDeg % 360) + 360) % 360;
        if (r >= 45 && r < 135) {
            return new float[]{1f - ny1, nx0, 1f - ny0, nx1};
        } else if (r >= 135 && r < 225) {
            return new float[]{1f - nx1, 1f - ny1, 1f - nx0, 1f - ny0};
        } else if (r >= 225 && r < 315) {
            return new float[]{ny0, 1f - nx1, ny1, 1f - nx0};
        }
        return new float[]{nx0, ny0, nx1, ny1};
    }

    /** Inverse-maps rotDeg (0/90/180/270 CW) normalized crop [ru0,rv0,ru1,rv1] back to unrotated frame. */
    public static float[] unrotateNormalizedCrop(float[] rotNorm, int rotDeg) {
        float ru0 = (rotNorm != null && rotNorm.length >= 4) ? rotNorm[0] : 0f;
        float rv0 = (rotNorm != null && rotNorm.length >= 4) ? rotNorm[1] : 0f;
        float ru1 = (rotNorm != null && rotNorm.length >= 4) ? rotNorm[2] : 1f;
        float rv1 = (rotNorm != null && rotNorm.length >= 4) ? rotNorm[3] : 1f;
        int r = ((rotDeg % 360) + 360) % 360;
        if (r >= 45 && r < 135) {
            return new float[]{rv0, 1f - ru1, rv1, 1f - ru0};
        } else if (r >= 135 && r < 225) {
            return new float[]{1f - ru1, 1f - rv1, 1f - ru0, 1f - rv0};
        } else if (r >= 225 && r < 315) {
            return new float[]{1f - rv1, ru0, 1f - rv0, ru1};
        }
        return new float[]{ru0, rv0, ru1, rv1};
    }

    /**
     * Applies screen-space rotated normalized deltas (duRot, dvRot) to the grabbed corner/edge
     * handle bitmask (CROP_HANDLE_LEFT | TOP | RIGHT | BOTTOM), enforcing [0..1] bounds and minSpan,
     * and returns the updated unrotated normalized crop [nx0, ny0, nx1, ny1].
     */
    public static float[] applyCropHandleDelta(float[] startNorm, int rotDeg, int handleMask,
                                               float duRot, float dvRot, float minSpan) {
        float minS = Math.max(0.03f, Math.min(0.45f, minSpan));
        float[] rc = rotateNormalizedCrop(startNorm, rotDeg);
        float u0 = rc[0], v0 = rc[1], u1 = rc[2], v1 = rc[3];
        if ((handleMask & CROP_HANDLE_LEFT) != 0) {
            u0 = Math.max(0f, Math.min(u1 - minS, u0 + duRot));
        }
        if ((handleMask & CROP_HANDLE_RIGHT) != 0) {
            u1 = Math.min(1f, Math.max(u0 + minS, u1 + duRot));
        }
        if ((handleMask & CROP_HANDLE_TOP) != 0) {
            v0 = Math.max(0f, Math.min(v1 - minS, v0 + dvRot));
        }
        if ((handleMask & CROP_HANDLE_BOTTOM) != 0) {
            v1 = Math.min(1f, Math.max(v0 + minS, v1 + dvRot));
        }
        float[] unrot = unrotateNormalizedCrop(new float[]{u0, v0, u1, v1}, rotDeg);
        unrot[0] = Math.max(0f, Math.min(1f - minS, unrot[0]));
        unrot[1] = Math.max(0f, Math.min(1f - minS, unrot[1]));
        unrot[2] = Math.max(unrot[0] + minS, Math.min(1f, unrot[2]));
        unrot[3] = Math.max(unrot[1] + minS, Math.min(1f, unrot[3]));
        return unrot;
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
     * Barcode & 2D-matrix-anchored 2D whitespace-moat expansion: starts from detected 1D/2D
     * symbology anchors and expands outward to span-local whitespace moats, cut lines, or page
     * headers/footers. Solves borderless labels inside 2D L-shaped quadrant packing-slip sheets
     * and QR return cards where 1D row/column projections alone fail.
     */
    public static List<int[]> detectAnchoredLabels(int[] lum, int w, int h) {
        java.util.ArrayList<int[]> results = new java.util.ArrayList<>();
        if (lum == null || w < 120 || h < 120 || lum.length < w * h) return results;

        List<int[]> seeds = findSymbologyAnchors(lum, w, h);
        if (seeds.isEmpty()) return results;

        // Build clean working luminance mask with top/bottom running headers & isolated cut-lines erased
        int[] work = lum.clone();
        long[] rowInk = new long[h];
        for (int y = 0; y < h; y++) {
            int base = y * w;
            long c = 0;
            for (int x = 0; x < w; x++) if (work[base + x] < 195) c++;
            rowInk[y] = c >= 5 ? c : 0;
        }
        long[] cleanRow = clearRunningHeadersFooters(rowInk);
        for (int y = 0; y < h; y++) {
            if (rowInk[y] > 0 && cleanRow[y] == 0) {
                java.util.Arrays.fill(work, y * w, (y + 1) * w, 255);
            }
        }
        int[] cuts = findIsolatedHorizontalCutLines(work, w, h);
        boolean[] isCutRow = new boolean[h];
        for (int c = 0; 2 * c + 1 < cuts.length; c++) {
            int cy0 = Math.max(0, cuts[2 * c] - 2);
            int cy1 = Math.min(h - 1, cuts[2 * c + 1] + 2);
            for (int y = cy0; y <= cy1; y++) {
                isCutRow[y] = true;
                java.util.Arrays.fill(work, y * w, (y + 1) * w, 255);
            }
        }

        final int thr = 195;
        int moatX = Math.max(36, w / 20);
        int moatY = Math.max(36, h / 21);
        java.util.ArrayList<int[]> expanded = new java.util.ArrayList<>();

        for (int[] s : seeds) {
            int x0 = s[0], y0 = s[1], x1 = s[2], y1 = s[3];
            boolean changed = true;
            int iter = 0;
            while (changed && iter++ < 6) {
                changed = false;
                // Expand UP within [x0..x1] across gaps <= moatY
                int gap = 0, ny0 = y0;
                for (int y = y0 - 1; y >= 0; y--) {
                    if (isCutRow[y]) break;
                    int dark = 0;
                    int base = y * w;
                    for (int x = x0; x <= x1; x++) if (work[base + x] < thr) dark++;
                    if (dark >= 3) { ny0 = y; gap = 0; }
                    else if (++gap > moatY) break;
                }
                if (ny0 < y0) { y0 = ny0; changed = true; }

                // Expand DOWN within [x0..x1] across gaps <= moatY
                gap = 0;
                int ny1 = y1;
                for (int y = y1 + 1; y < h; y++) {
                    if (isCutRow[y]) break;
                    int dark = 0;
                    int base = y * w;
                    for (int x = x0; x <= x1; x++) if (work[base + x] < thr) dark++;
                    if (dark >= 3) { ny1 = y; gap = 0; }
                    else if (++gap > moatY) break;
                }
                if (ny1 > y1) { y1 = ny1; changed = true; }

                // Expand LEFT within [y0..y1] across gaps <= moatX
                gap = 0;
                int nx0 = x0;
                for (int x = x0 - 1; x >= 0; x--) {
                    int dark = 0;
                    for (int y = y0; y <= y1; y++) if (work[y * w + x] < thr) dark++;
                    if (dark >= 3) { nx0 = x; gap = 0; }
                    else if (++gap > moatX) break;
                }
                if (nx0 < x0) { x0 = nx0; changed = true; }

                // Expand RIGHT within [y0..y1] across gaps <= moatX
                gap = 0;
                int nx1 = x1;
                for (int x = x1 + 1; x < w; x++) {
                    int dark = 0;
                    for (int y = y0; y <= y1; y++) if (work[y * w + x] < thr) dark++;
                    if (dark >= 3) { nx1 = x; gap = 0; }
                    else if (++gap > moatX) break;
                }
                if (nx1 > x1) { x1 = nx1; changed = true; }
            }
            long area = (long) (x1 - x0 + 1) * (y1 - y0 + 1);
            if (area * 35 >= (long) w * h) {
                expanded.add(new int[]{x0, y0, x1, y1});
            }
        }
        if (expanded.isEmpty()) return results;

        // Merge overlapping expanded boxes (e.g. multiple barcodes inside the same shipping label)
        boolean mergedAny = true;
        while (mergedAny) {
            mergedAny = false;
            for (int i = 0; i < expanded.size() && !mergedAny; i++) {
                int[] a = expanded.get(i);
                for (int j = i + 1; j < expanded.size(); j++) {
                    int[] b = expanded.get(j);
                    int ox = Math.min(a[2], b[2]) - Math.max(a[0], b[0]);
                    int oy = Math.min(a[3], b[3]) - Math.max(a[1], b[1]);
                    if (ox > -8 && oy > -8) {
                        a[0] = Math.min(a[0], b[0]);
                        a[1] = Math.min(a[1], b[1]);
                        a[2] = Math.max(a[2], b[2]);
                        a[3] = Math.max(a[3], b[3]);
                        expanded.remove(j);
                        mergedAny = true;
                        break;
                    }
                }
            }
        }

        final int rowBandTol = Math.max(16, h / 8);
        java.util.Collections.sort(expanded, new java.util.Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                if (Math.abs(a[1] - b[1]) <= rowBandTol) return Integer.compare(a[0], b[0]);
                return Integer.compare(a[1], b[1]);
            }
        });
        results.addAll(expanded);
        return results;
    }

    /**
     * Snaps a coarse neural bounding box {@code [px0, py0, px1, py1]} to crisp pixel boundaries:
     *   1. If an exact 4-wall framed label overlaps with IoU >= 0.45, snaps pixel-tight to it.
     *   2. Otherwise clears running headers/footers and isolated cut-lines near the box and trims
     *      to exact dark-ink boundaries within a +/- 4% search margin.
     */
    public static int[] refinePredictedLabelBox(int[] lum, int w, int h,
                                                int px0, int py0, int px1, int py1) {
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) {
            return new int[]{Math.max(0, px0), Math.max(0, py0),
                    Math.min(w - 1, px1), Math.min(h - 1, py1)};
        }
        int cx0 = Math.max(0, Math.min(w - 2, px0));
        int cy0 = Math.max(0, Math.min(h - 2, py0));
        int cx1 = Math.max(cx0 + 1, Math.min(w - 1, px1));
        int cy1 = Math.max(cy0 + 1, Math.min(h - 1, py1));

        // 1a. Snap to pixel-exact 4-wall framed label if IoU >= 0.68 and frame doesn't shrink box < 70%
        List<int[]> framed = detectFramedLabels(lum, w, h);
        int[] bestFrame = null;
        float bestIou = 0.68f;
        long pageArea = (long) w * h;
        long cArea = (long) (cx1 - cx0 + 1) * (cy1 - cy0 + 1);
        for (int[] f : framed) {
            long fArea = (long) (f[2] - f[0] + 1) * (f[3] - f[1] + 1);
            if (fArea * 100L >= pageArea * 82L) continue;
            if (fArea * 100L < cArea * 70L) continue;
            float iou = boxIou(cx0, cy0, cx1, cy1, f[0], f[1], f[2], f[3]);
            if (iou >= bestIou) {
                bestIou = iou;
                bestFrame = f;
            }
        }
        if (bestFrame != null) return bestFrame;

        // 1a2. Digital phone/webpage screenshot card snapping: stay strictly inside white modal/viewport
        //      sheet (never bleeding into dimmed modal scrims or bottom nav bars), exclude floating
        //      OS edge overlays (e.g. Android volume slider), include full card width & center cleanly.
        if (isAxisAlignedDigitalScreen(lum, w, h)) {
            int[] cardSnap = refineDigitalCardCrop(lum, w, h, cx0, cy0, cx1, cy1);
            if (cardSnap != null) return cardSnap;
        }

        // 1b. White-sticker-on-dark-background snap (e.g. cardboard parcel / dark packaging photo):
        //     when the page perimeter is darker than paper (median < 185) and the predicted box
        //     contains bright sticker paper (p85 >= 190, contrast >= 40), snap to the bright card!
        int[] borderSample = new int[256];
        int bCnt = 0;
        int bxStep = Math.max(1, w / 64);
        int byStep = Math.max(1, h / 64);
        for (int x = 0; x < w && bCnt < 128; x += bxStep) {
            borderSample[bCnt++] = lum[x];
            if (bCnt < 128) borderSample[bCnt++] = lum[(h - 1) * w + x];
        }
        for (int y = 0; y < h && bCnt < 256; y += byStep) {
            borderSample[bCnt++] = lum[y * w];
            if (bCnt < 256) borderSample[bCnt++] = lum[y * w + (w - 1)];
        }
        int borderMed = 255;
        if (bCnt >= 16) {
            java.util.Arrays.sort(borderSample, 0, bCnt);
            borderMed = borderSample[bCnt / 2];
            int borderP85 = borderSample[(bCnt * 85) / 100];
            if (borderMed < 185 && borderP85 < 208) {
                int[] inHist = new int[256];
                int inTot = 0;
                int ixStep = Math.max(1, (cx1 - cx0) / 32);
                int iyStep = Math.max(1, (cy1 - cy0) / 32);
                for (int y = cy0; y <= cy1; y += iyStep) {
                    int rOff = y * w;
                    for (int x = cx0; x <= cx1; x += ixStep) {
                        int v = lum[rOff + x];
                        if (v >= 0 && v < 256) { inHist[v]++; inTot++; }
                    }
                }
                int p92 = 0, acc = 0, tgt92 = Math.max(1, inTot * 92 / 100);
                for (int i = 0; i < 256; i++) {
                    acc += inHist[i];
                    if (acc >= tgt92) { p92 = i; break; }
                }
                if (p92 >= 182 && p92 - borderMed >= 38) {
                    int paperThr = borderMed + (p92 - borderMed) * 58 / 100;
                    int padX = Math.max(10, (cx1 - cx0) / 16);
                    int padY = Math.max(10, (cy1 - cy0) / 16);
                    int sx0 = Math.max(0, cx0 - padX);
                    int sy0 = Math.max(0, cy0 - padY);
                    int sx1 = Math.min(w - 1, cx1 + padX);
                    int sy1 = Math.min(h - 1, cy1 + padY);
                    int minRowBright = Math.max(8, (sx1 - sx0 + 1) / 12);
                    int minColBright = Math.max(8, (sy1 - sy0 + 1) / 12);
                    int bt0 = sy1, bt1 = sy0, bl0 = sx1, bl1 = sx0;
                    for (int y = sy0; y <= sy1; y++) {
                        int rOff = y * w, cnt = 0;
                        for (int x = sx0; x <= sx1; x++) if (lum[rOff + x] >= paperThr) cnt++;
                        if (cnt >= minRowBright) {
                            if (y < bt0) bt0 = y;
                            if (y > bt1) bt1 = y;
                        }
                    }
                    if (bt1 > bt0 + 24) {
                        for (int x = sx0; x <= sx1; x++) {
                            int cnt = 0;
                            for (int y = bt0; y <= bt1; y++) if (lum[y * w + x] >= paperThr) cnt++;
                            if (cnt >= minColBright) {
                                if (x < bl0) bl0 = x;
                                if (x > bl1) bl1 = x;
                            }
                        }
                        if (bl1 > bl0 + 24
                                && (bl1 - bl0 + 1) * 100 >= (cx1 - cx0 + 1) * 75
                                && (bt1 - bt0 + 1) * 100 >= (cy1 - cy0 + 1) * 75) {
                            return new int[]{bl0, bt0, bl1, bt1};
                        }
                    }
                }
            }
        }

        // 2. Otherwise snap tightly to actual dark ink inside +/- 4% margin (excluding headers/cut-lines)
        int padX = Math.max(8, (cx1 - cx0) / 25);
        int padY = Math.max(8, (cy1 - cy0) / 25);
        int sx0 = Math.max(0, cx0 - padX);
        int sy0 = Math.max(0, cy0 - padY);
        int sx1 = Math.min(w - 1, cx1 + padX);
        int sy1 = Math.min(h - 1, cy1 + padY);

        int[] cuts = findIsolatedHorizontalCutLines(lum, w, h);
        boolean[] skipRow = new boolean[h];
        for (int c = 0; 2 * c + 1 < cuts.length; c++) {
            for (int y = Math.max(0, cuts[2 * c] - 4); y <= Math.min(h - 1, cuts[2 * c + 1] + 4); y++) {
                skipRow[y] = true;
            }
        }
        long[] rowInkAll = new long[h];
        for (int y = 0; y < h; y++) {
            int base = y * w;
            long c = 0;
            for (int x = 0; x < w; x++) if (lum[base + x] < 195) c++;
            rowInkAll[y] = c >= 5 ? c : 0;
        }
        long[] cleanRow = clearRunningHeadersFooters(rowInkAll);
        for (int y = 0; y < h; y++) {
            if (rowInkAll[y] > 0 && cleanRow[y] == 0) skipRow[y] = true;
        }

        final int thr = 200;
        int tx0 = sx1, ty0 = sy1, tx1 = sx0, ty1 = sy0;
        for (int y = sy0; y <= sy1; y++) {
            if (skipRow[y]) continue;
            int base = y * w;
            int rowDark = 0;
            int rMin = sx1, rMax = sx0;
            for (int x = sx0; x <= sx1; x++) {
                if (lum[base + x] < thr) {
                    rowDark++;
                    if (x < rMin) rMin = x;
                    if (x > rMax) rMax = x;
                }
            }
            if (rowDark >= 3) {
                if (y < ty0) ty0 = y;
                if (y > ty1) ty1 = y;
                if (rMin < tx0) tx0 = rMin;
                if (rMax > tx1) tx1 = rMax;
            }
        }
        int[] outBox = (tx1 > tx0 + 20 && ty1 > ty0 + 20)
                ? new int[]{tx0, ty0, tx1, ty1}
                : new int[]{cx0, cy0, cx1, cy1};

        // 2b. Outward borderless ink-moat expansion (bright paper only): recover slightly-clipped
        //     address/header lines up to +maxOut until hitting a contiguous 6-line whitespace moat or cut line.
        if (borderMed >= 185) {
            int maxOutX = Math.max(16, w / 28);
            int maxOutY = Math.max(16, h / 28);
            final int moatLines = 6;
            int bx0 = outBox[0], by0 = outBox[1], bx1 = outBox[2], by1 = outBox[3];

            int gap = 0, ny0 = by0;
            for (int y = by0 - 1; y >= Math.max(0, by0 - maxOutY); y--) {
                if (skipRow[y]) break;
                int dark = 0, scrim = 0, base = y * w;
                for (int x = bx0; x <= bx1; x++) {
                    int v = lum[base + x];
                    if (v < thr) dark++;
                    if (v >= 40 && v <= 195) scrim++;
                }
                if (scrim * 100 > (bx1 - bx0 + 1) * 55) break;
                if (dark >= 3) { ny0 = y; gap = 0; }
                else if (++gap >= moatLines) break;
            }
            by0 = ny0;

            gap = 0;
            int ny1 = by1;
            for (int y = by1 + 1; y <= Math.min(h - 1, by1 + maxOutY); y++) {
                if (skipRow[y]) break;
                int dark = 0, scrim = 0, base = y * w;
                for (int x = bx0; x <= bx1; x++) {
                    int v = lum[base + x];
                    if (v < thr) dark++;
                    if (v >= 40 && v <= 195) scrim++;
                }
                if (scrim * 100 > (bx1 - bx0 + 1) * 55) break;
                if (dark >= 3) { ny1 = y; gap = 0; }
                else if (++gap >= moatLines) break;
            }
            by1 = ny1;

            gap = 0;
            int nx0 = bx0;
            for (int x = bx0 - 1; x >= Math.max(0, bx0 - maxOutX); x--) {
                int dark = 0;
                for (int y = by0; y <= by1; y++) if (!skipRow[y] && lum[y * w + x] < thr) dark++;
                if (dark >= 3) { nx0 = x; gap = 0; }
                else if (++gap >= moatLines) break;
            }
            bx0 = nx0;

            gap = 0;
            int nx1 = bx1;
            for (int x = bx1 + 1; x <= Math.min(w - 1, bx1 + maxOutX); x++) {
                int dark = 0;
                for (int y = by0; y <= by1; y++) if (!skipRow[y] && lum[y * w + x] < thr) dark++;
                if (dark >= 3) { nx1 = x; gap = 0; }
                else if (++gap >= moatLines) break;
            }
            bx1 = nx1;
            outBox = new int[]{bx0, by0, bx1, by1};
        }

        // 2c. Mandatory barcode & quiet-zone conservation union on paper pages ("never silently clip a barcode")
        return (borderMed >= 185) ? enforceBarcodeQuietZoneUnion(lum, w, h, outBox) : outBox;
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
     * Asymmetric Containment Suppression & Multi-Region Deduplication:
     * suppresses any smaller region B that is >= 75% contained inside a larger label/RMA region A
     * (e.g. an inner QR/DataMatrix inside a shipping label), or overlaps with IoU >= 0.50,
     * returning survivors sorted in top-to-bottom, left-to-right reading order.
     */
    public static List<int[]> suppressContainedBoxes(List<int[]> boxes, int pageH) {
        if (boxes == null || boxes.size() <= 1) return boxes;
        java.util.ArrayList<int[]> sorted = new java.util.ArrayList<>(boxes);
        java.util.Collections.sort(sorted, new java.util.Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                long aa = (long) (a[2] - a[0] + 1) * (a[3] - a[1] + 1);
                long bb = (long) (b[2] - b[0] + 1) * (b[3] - b[1] + 1);
                return Long.compare(bb, aa);
            }
        });
        java.util.ArrayList<int[]> kept = new java.util.ArrayList<>();
        for (int[] cand : sorted) {
            if (cand == null || cand.length < 4) continue;
            long cArea = (long) Math.max(1, cand[2] - cand[0] + 1) * Math.max(1, cand[3] - cand[1] + 1);
            boolean drop = false;
            for (int[] k : kept) {
                int ix0 = Math.max(cand[0], k[0]);
                int iy0 = Math.max(cand[1], k[1]);
                int ix1 = Math.min(cand[2], k[2]);
                int iy1 = Math.min(cand[3], k[3]);
                if (ix1 >= ix0 && iy1 >= iy0) {
                    long inter = (long) (ix1 - ix0 + 1) * (iy1 - iy0 + 1);
                    if (inter * 100L >= cArea * 75L
                            || boxIou(cand[0], cand[1], cand[2], cand[3], k[0], k[1], k[2], k[3]) >= 0.50f) {
                        drop = true;
                        break;
                    }
                }
            }
            if (!drop) kept.add(cand);
        }
        final int rowBandTol = Math.max(16, Math.max(120, pageH) / 8);
        java.util.Collections.sort(kept, new java.util.Comparator<int[]>() {
            @Override
            public int compare(int[] a, int[] b) {
                if (Math.abs(a[1] - b[1]) <= rowBandTol) return Integer.compare(a[0], b[0]);
                return Integer.compare(a[1], b[1]);
            }
        });
        return kept;
    }

    /**
     * Confidence-Tiered Neural Routing:
     *   - Tier 1 (conf >= 0.68): accepted if geometry & interior ink (2%..78%) are valid.
     *   - Tier 2 (0.36 <= conf < 0.68): accepted ONLY if a 1D barcode or 2D matrix/PDF417 symbol
     *     is verified inside {@code refined} (+0.20 symbology score prior).
     *   - Tier 3 (conf < 0.36): rejected (returns -1f).
     */
    public static float scoreNeuralCandidate(int[] lum, int w, int h, int[] refined, float rawConf) {
        if (lum == null || refined == null || refined.length < 4 || rawConf < 0.36f) return -1f;
        int x0 = Math.max(0, Math.min(w - 2, refined[0]));
        int y0 = Math.max(0, Math.min(h - 2, refined[1]));
        int x1 = Math.max(x0 + 1, Math.min(w - 1, refined[2]));
        int y1 = Math.max(y0 + 1, Math.min(h - 1, refined[3]));
        int bw = x1 - x0 + 1;
        int bh = y1 - y0 + 1;
        if (bw < 24 || bh < 24) return -1f;
        float asp = Math.max(bw, bh) / (float) Math.max(1, Math.min(bw, bh));
        if (asp > 3.4f) return -1f;

        int[] pHist = new int[256];
        long tot = 0;
        int sx = Math.max(1, bw / 48);
        int sy = Math.max(1, bh / 48);
        for (int y = y0; y <= y1; y += sy) {
            int off = y * w;
            for (int x = x0; x <= x1; x += sx) {
                int v = lum[off + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                pHist[v]++;
                tot++;
            }
        }
        if (tot == 0) return -1f;
        int p85 = percentileFromHist(pHist, tot, 85);
        int inkThr = p85 < 215 ? Math.max(80, p85 - 35) : 195;
        long dark = 0;
        for (int v = 0; v < inkThr; v++) dark += pHist[v];
        if (dark * 100L < tot * 2L || dark * 100L > tot * 78L) return -1f;

        boolean hasSym = hasBarcode1D(lum, w, h, x0, y0, x1, y1)
                || hasMatrixCode2D(lum, w, h, x0, y0, x1, y1);
        if (isPredominantlyPhoto(lum, w, h)) {
            if (rawConf < 0.74f && !(hasSym && rawConf >= 0.54f)) return -1f;
            int p02 = percentileFromHist(pHist, tot, 2);
            int p90 = percentileFromHist(pHist, tot, 90);
            if (p85 < 130 || (p90 - p02) < 55) return -1f;
        } else if (isAxisAlignedDigitalScreen(lum, w, h) && !hasSym) {
            if (rawConf < 0.88f || detectFramedLabels(lum, w, h).isEmpty()) return -1f;
        }
        if (rawConf >= 0.68f) {
            return rawConf + (hasSym ? 0.18f : 0f);
        }
        return hasSym ? (rawConf + 0.20f) : -1f;
    }

    /**
     * Returns true when an image is a flat, axis-aligned digital screenshot, webpage, or UI graphic
     * (exact zero-delta horizontal runs >= 58%, orthogonal 0/90 deg edge dominance >= 68%, and
     * zero physical tilt). Never triggers on skewed scans, 3D parcel photos, or curved mailers.
     */
    public static boolean isAxisAlignedDigitalScreen(int[] lum, int w, int h) {
        if (lum == null || w < 80 || h < 80 || lum.length < w * h) return false;
        int yStep = Math.max(1, h / 256);
        long flatPx = 0, totPx = 0;
        long darkOrMid = 0;
        for (int y = 0; y < h; y += yStep) {
            int row = y * w;
            int run = 1;
            int prev = lum[row];
            if (prev <= 235) darkOrMid++;
            for (int x = 1; x < w; x++) {
                int v = lum[row + x];
                if (v <= 235) darkOrMid++;
                if (v == prev) {
                    run++;
                } else {
                    if (run >= 8) flatPx += run;
                    run = 1;
                    prev = v;
                }
            }
            if (run >= 8) flatPx += run;
            totPx += w;
        }
        if (totPx == 0 || flatPx * 100L < totPx * 58L) return false;
        if (darkOrMid * 100L < totPx * 2L) return false; // blank / blown-out white

        int gyStep = Math.max(1, h / 220);
        int gxStep = Math.max(1, w / 220);
        long strong = 0, ortho = 0;
        for (int y = 0; y < h - 1; y += gyStep) {
            int row = y * w;
            int nextRow = row + w;
            for (int x = 0; x < w - 1; x += gxStep) {
                int v = lum[row + x];
                int dx = v - lum[row + x + 1];
                int dy = v - lum[nextRow + x];
                if (dx < 0) dx = -dx;
                if (dy < 0) dy = -dy;
                if (dx + dy >= 32) {
                    strong++;
                    int mn = dx < dy ? dx : dy;
                    int mx = dx > dy ? dx : dy;
                    if (mn * 4 <= mx) ortho++;
                }
            }
        }
        if (strong < 60 || ortho * 100L < strong * 68L) return false;
        return estimateFineSkewDeg(lum, w, h, 0, 0, w - 1, h - 1) == 0f;
    }

    /**
     * Detects a floating dark OS edge overlay pill (such as the Android right/left vertical
     * volume slider OSD) spanning >= 14% of screen height inside the outer 18% screen margin,
     * separated from the interior white card by a clean vertical white gap.
     */
    private static int[] detectFloatingEdgeOverlayPill(int[] lum, int w, int h, int yTop, int yBot) {
        int stripW = Math.max(24, (w * 18) / 100);
        int minPillH = Math.max(60, h / 7);
        int minPillW = Math.max(14, w / 22);
        // Check right edge first (standard Android volume OSD), then left edge
        for (int side = 0; side < 2; side++) {
            int sx0 = (side == 0) ? Math.max(0, w - stripW) : 0;
            int sx1 = (side == 0) ? (w - 1) : Math.min(w - 1, stripW - 1);
            // Find inner boundary of dark capsule inside [sx0..sx1]
            int innerGapX = -1;
            int pillX0 = sx0, pillX1 = sx1;
            if (side == 0) {
                // Scan left-to-right from w - stripW toward w - 1 to find a dark vertical capsule border
                int bestCol = -1;
                int bestDarkRows = 0;
                for (int x = sx0; x <= sx1 - minPillW; x++) {
                    int darkRun = 0, maxRun = 0;
                    for (int y = Math.max(0, yTop - h / 5); y <= Math.min(h - 1, yBot); y++) {
                        if (lum[y * w + x] < 95) {
                            darkRun++;
                            if (darkRun > maxRun) maxRun = darkRun;
                        } else {
                            darkRun = 0;
                        }
                    }
                    if (maxRun >= minPillH && maxRun > bestDarkRows) {
                        // Verify clean white gap (>= 6 px wide, >= 70% white >= 238) immediately to its left
                        int whiteGap = 0, totGap = 0;
                        for (int gx = Math.max(0, x - 12); gx < x; gx++) {
                            for (int y = yTop; y <= yBot; y += 2) {
                                totGap++;
                                if (lum[y * w + gx] >= 238) whiteGap++;
                            }
                        }
                        if (totGap > 0 && whiteGap * 100 >= totGap * 70) {
                            bestDarkRows = maxRun;
                            bestCol = x;
                            break; // take leftmost edge of the right-side dark pill
                        }
                    }
                }
                if (bestCol >= 0) {
                    pillX0 = bestCol;
                    innerGapX = bestCol;
                }
            } else {
                int bestCol = -1;
                for (int x = sx1; x >= sx0 + minPillW; x--) {
                    int darkRun = 0, maxRun = 0;
                    for (int y = Math.max(0, yTop - h / 5); y <= Math.min(h - 1, yBot); y++) {
                        if (lum[y * w + x] < 95) {
                            darkRun++;
                            if (darkRun > maxRun) maxRun = darkRun;
                        } else {
                            darkRun = 0;
                        }
                    }
                    if (maxRun >= minPillH) {
                        int whiteGap = 0, totGap = 0;
                        for (int gx = x + 1; gx <= Math.min(w - 1, x + 12); gx++) {
                            for (int y = yTop; y <= yBot; y += 2) {
                                totGap++;
                                if (lum[y * w + gx] >= 238) whiteGap++;
                            }
                        }
                        if (totGap > 0 && whiteGap * 100 >= totGap * 70) {
                            bestCol = x;
                            break;
                        }
                    }
                }
                if (bestCol >= 0) {
                    pillX1 = bestCol;
                    innerGapX = bestCol;
                }
            }
            if (innerGapX >= 0) {
                // Verify interior of pill is predominantly non-white (< 225) over >= minPillH rows
                int oy0 = h, oy1 = -1, nonWhiteRows = 0;
                for (int y = Math.max(0, yTop - h / 5); y <= Math.min(h - 1, yBot); y++) {
                    int rOff = y * w, nw = 0, span = pillX1 - pillX0 + 1;
                    for (int x = pillX0; x <= pillX1; x++) {
                        if (lum[rOff + x] < 225) nw++;
                    }
                    if (nw * 100 >= span * 55) {
                        if (y < oy0) oy0 = y;
                        if (y > oy1) oy1 = y;
                        nonWhiteRows++;
                    }
                }
                if (nonWhiteRows >= minPillH && oy1 > oy0 + minPillH / 2) {
                    return new int[]{pillX0, oy0, pillX1, oy1};
                }
            }
        }
        return null;
    }

    /**
     * Pixel-accurate white-card / modal-sheet snapper for axis-aligned digital phone and webpage
     * screenshots: clamps strictly inside the white card sheet (never bleeding into dimmed modal
     * scrims, top app/browser chrome, or bottom nav bars), excludes floating OS edge overlays
     * (like the Android volume slider), preserves full card-width logos, and centers symmetrically.
     */
    private static int[] refineDigitalCardCrop(int[] lum, int w, int h,
                                               int cx0, int cy0, int cx1, int cy1) {
        // Verify box interior sits on a bright white digital card (p75 >= 235)
        int[] hist = new int[256];
        long tot = 0;
        int ixStep = Math.max(1, (cx1 - cx0) / 32);
        int iyStep = Math.max(1, (cy1 - cy0) / 32);
        for (int y = cy0; y <= cy1; y += iyStep) {
            int off = y * w;
            for (int x = cx0; x <= cx1; x += ixStep) {
                int v = lum[off + x];
                if (v >= 0 && v < 256) { hist[v]++; tot++; }
            }
        }
        if (tot == 0 || percentileFromHist(hist, tot, 75) < 235) return null;

        // Pick a guaranteed-interior seedY (prefer primary 1D/2D symbology anchor inside the box)
        int seedY = (cy0 + cy1) / 2;
        int ancX0 = -1, ancY0 = -1, ancX1 = -1, ancY1 = -1;
        List<int[]> anchors = findSymbologyAnchors(lum, w, h);
        long bestAncArea = 0;
        for (int[] a : anchors) {
            int ix0 = Math.max(cx0, a[0]), iy0 = Math.max(cy0, a[1]);
            int ix1 = Math.min(cx1, a[2]), iy1 = Math.min(cy1, a[3]);
            if (ix1 >= ix0 && iy1 >= iy0) {
                long inter = (long) (ix1 - ix0 + 1) * (iy1 - iy0 + 1);
                long aArea = (long) (a[2] - a[0] + 1) * (a[3] - a[1] + 1);
                if (aArea > bestAncArea && inter * 100L >= aArea * 40L) {
                    bestAncArea = aArea;
                    ancX0 = a[0]; ancY0 = a[1]; ancX1 = a[2]; ancY1 = a[3];
                    seedY = (a[1] + a[3]) / 2;
                }
            }
        }

        // First-pass white-card vertical span [cardTop..cardBot] using center 60% width (immune to edge pills)
        int probeX0 = (w * 20) / 100;
        int probeX1 = (w * 80) / 100;
        int probeW = Math.max(1, probeX1 - probeX0 + 1);

        int cardTop = 0;
        for (int y = seedY; y >= 0; y--) {
            int off = y * w;
            int wht = 0, div = 0, drk = 0;
            for (int x = probeX0; x <= probeX1; x++) {
                int v = lum[off + x];
                if (v >= 238) wht++;
                if (v >= 170 && v <= 244) div++;
                if (v < 120) drk++;
            }
            if (wht * 100 < probeW * 15) {
                int nonWhiteRows = 0;
                for (int yy = Math.max(0, y - 7); yy <= y; yy++) {
                    int o2 = yy * w, w2 = 0;
                    for (int x = probeX0; x <= probeX1; x++) if (lum[o2 + x] >= 238) w2++;
                    if (w2 * 100 < probeW * 25) nonWhiteRows++;
                }
                if (y <= 6 || nonWhiteRows >= 6) {
                    cardTop = Math.min(seedY, y + 1);
                    break;
                }
            }
            // Full-width thin UI divider rule above card (e.g. top browser/app header border)
            if (y < seedY - 24 && div * 100 >= probeW * 82 && drk * 100 <= probeW * 6 && y < (h * 42) / 100) {
                cardTop = y + 1;
                break;
            }
        }
        int cardBot = h - 1;
        for (int y = seedY; y < h; y++) {
            int off = y * w;
            int wht = 0, div = 0, drk = 0;
            for (int x = probeX0; x <= probeX1; x++) {
                int v = lum[off + x];
                if (v >= 238) wht++;
                if (v >= 170 && v <= 244) div++;
                if (v < 120) drk++;
            }
            if (wht * 100 < probeW * 15) {
                int nonWhiteRows = 0;
                for (int yy = y; yy <= Math.min(h - 1, y + 7); yy++) {
                    int o2 = yy * w, w2 = 0;
                    for (int x = probeX0; x <= probeX1; x++) if (lum[o2 + x] >= 238) w2++;
                    if (w2 * 100 < probeW * 25) nonWhiteRows++;
                }
                if (y >= h - 7 || nonWhiteRows >= 6) {
                    cardBot = Math.max(seedY, y - 1);
                    break;
                }
            }
            // Full-width horizontal bottom-nav divider rule (e.g. Amazon Home/You/Cart/Browse bar)
            if (y > seedY + 24 && y >= (h * 72) / 100 && div * 100 >= probeW * 82 && drk * 100 <= probeW * 6) {
                cardBot = y - 1;
                break;
            }
        }
        // Trim Android bottom gesture handle pill in bottom 4% of screen (only when an actual centered pill exists)
        int gestLimit = (h * 96) / 100;
        if (cardBot > gestLimit && seedY < gestLimit - 24) {
            int cxL = (w * 28) / 100, cxR = (w * 72) / 100;
            int lm0 = (w * 8) / 100, lm1 = (w * 22) / 100;
            int rm0 = (w * 78) / 100, rm1 = (w * 92) / 100;
            int marginSpan = Math.max(1, (lm1 - lm0 + 1) + (rm1 - rm0 + 1));
            int pillRows = 0;
            for (int y = gestLimit + 1; y <= cardBot; y++) {
                int off = y * w, cDark = 0, mWht = 0;
                for (int x = cxL; x <= cxR; x++) if (lum[off + x] < 210) cDark++;
                for (int x = lm0; x <= lm1; x++) if (lum[off + x] >= 238) mWht++;
                for (int x = rm0; x <= rm1; x++) if (lum[off + x] >= 238) mWht++;
                if (cDark >= 4 && cDark <= (w * 45) / 100 && mWht * 100 >= marginSpan * 85) {
                    pillRows++;
                }
            }
            if (pillRows >= 2) {
                int blankRun = 0;
                for (int y = gestLimit; y >= Math.max(seedY + 12, (h * 88) / 100); y--) {
                    int off = y * w, ink = 0;
                    for (int x = probeX0; x <= probeX1; x++) if (lum[off + x] < 226) ink++;
                    if (ink < 3) {
                        blankRun++;
                    } else {
                        if (blankRun >= 14) cardBot = y + 4;
                        break;
                    }
                }
            }
        }
        if (cardBot <= cardTop + 40) return null;

        // Detect and exclude any floating OS edge overlay pill (Android volume slider)
        int cardLeft = 0;
        int cardRight = w - 1;
        int[] edgePill = detectFloatingEdgeOverlayPill(lum, w, h, cardTop, cardBot);
        boolean rightClampedByPill = false;
        boolean leftClampedByPill = false;
        if (edgePill != null) {
            if (edgePill[0] > (w * 72) / 100) {
                cardRight = Math.min(cardRight, edgePill[0] - 6);
                rightClampedByPill = true;
            } else if (edgePill[2] < (w * 28) / 100) {
                cardLeft = Math.max(cardLeft, edgePill[2] + 6);
                leftClampedByPill = true;
            }
        }
        // Narrow left/right if dark desktop/webpage sidebars frame a centered white card
        int cardH = cardBot - cardTop + 1;
        int seedX = (ancX0 >= 0) ? (ancX0 + ancX1) / 2 : (cx0 + cx1) / 2;
        seedX = Math.max(cardLeft, Math.min(cardRight, seedX));
        for (int x = seedX; x >= cardLeft; x--) {
            int wht = 0;
            for (int y = cardTop; y <= cardBot; y += 2) if (lum[y * w + x] >= 235) wht++;
            if (wht * 100 < (cardH / 2) * 35) { cardLeft = Math.min(seedX, x + 1); break; }
        }
        for (int x = seedX; x <= cardRight; x++) {
            int wht = 0;
            for (int y = cardTop; y <= cardBot; y += 2) if (lum[y * w + x] >= 235) wht++;
            if (wht * 100 < (cardH / 2) * 35) { cardRight = Math.max(seedX, x - 1); break; }
        }
        if (cardRight <= cardLeft + 40) return null;

        // Only use digital card snapping when the white card is clearly bounded (not a blank full page)
        // OR when the raw box already crossed a scrim/nav/volume-pill boundary!
        boolean clippedCard = (cardTop > 0) || (cardBot < h - 1) || rightClampedByPill || leftClampedByPill
                || (cardLeft > 0) || (cardRight < w - 1);
        if (!clippedCard) return null;

        // Compute row ink across [cardLeft+4 .. cardRight-4] using thr=226 (includes red/gray brand circles!)
        int scanX0 = Math.min(cardRight, cardLeft + 4);
        int scanX1 = Math.max(scanX0, cardRight - 4);
        int[] cuts = findIsolatedHorizontalCutLines(lum, w, h);
        boolean[] isCut = new boolean[h];
        for (int c = 0; 2 * c + 1 < cuts.length; c++) {
            for (int y = Math.max(0, cuts[2 * c] - 3); y <= Math.min(h - 1, cuts[2 * c + 1] + 3); y++) {
                isCut[y] = true;
            }
        }
        long[] rowInkAll = new long[h];
        for (int y = cardTop + 2; y <= cardBot - 2; y++) {
            int base = y * w;
            long c = 0;
            for (int x = scanX0; x <= scanX1; x++) if (lum[base + x] < 226) c++;
            rowInkAll[y] = c >= 3 ? c : 0;
        }
        long[] cleanRow = clearRunningHeadersFooters(rowInkAll);
        for (int y = cardTop + 2; y <= cardBot - 2; y++) {
            if (rowInkAll[y] > 0 && cleanRow[y] == 0) {
                for (int yy = Math.max(0, y - 3); yy <= Math.min(h - 1, y + 3); yy++) {
                    isCut[yy] = true;
                }
            }
        }

        int initY0 = Math.max(cardTop + 3, ancY0 >= 0 ? Math.min(ancY0, Math.max(cardTop + 3, cy0)) : cy0);
        int initY1 = Math.min(cardBot - 3, ancY1 >= 0 ? Math.max(ancY1, Math.min(cardBot - 3, cy1)) : cy1);
        if (initY1 <= initY0 + 16) {
            initY0 = cardTop + 3;
            initY1 = cardBot - 3;
        }
        int moatY = (cardH * 100 >= h * 85)
                ? Math.max(18, h / 50)
                : Math.max(24, Math.min(64, cardH / 10));
        int ty0 = initY0;
        int gap = 0;
        for (int y = initY0; y >= cardTop + 3; y--) {
            if (isCut[y]) break;
            int off = y * w, ink = 0;
            for (int x = scanX0; x <= scanX1; x++) if (lum[off + x] < 226) ink++;
            if (ink >= 3) { ty0 = y; gap = 0; }
            else if (++gap > moatY) break;
        }
        int ty1 = initY1;
        gap = 0;
        for (int y = initY1; y <= cardBot - 3; y++) {
            if (isCut[y]) break;
            int off = y * w, ink = 0;
            for (int x = scanX0; x <= scanX1; x++) if (lum[off + x] < 226) ink++;
            if (ink >= 3) { ty1 = y; gap = 0; }
            else if (++gap > moatY) break;
        }
        // Trim any trailing blank rows inside [ty0..ty1]
        while (ty0 < ty1) {
            if (isCut[ty0]) { ty0++; continue; }
            int off = ty0 * w, ink = 0;
            for (int x = scanX0; x <= scanX1; x++) if (lum[off + x] < 226) ink++;
            if (ink >= 3) break;
            ty0++;
        }
        while (ty1 > ty0) {
            if (isCut[ty1]) { ty1--; continue; }
            int off = ty1 * w, ink = 0;
            for (int x = scanX0; x <= scanX1; x++) if (lum[off + x] < 226) ink++;
            if (ink >= 3) break;
            ty1--;
        }
        if (ty1 <= ty0 + 24) return null;

        // Full horizontal ink span across [ty0..ty1] inside [cardLeft+2..cardRight-2]
        int tx0 = cardRight, tx1 = cardLeft;
        for (int y = ty0; y <= ty1; y++) {
            if (isCut[y]) continue;
            int off = y * w;
            for (int x = Math.min(cardRight, cardLeft + 2); x <= Math.max(cardLeft, cardRight - 2); x++) {
                if (lum[off + x] < 226) {
                    if (x < tx0) tx0 = x;
                    if (x > tx1) tx1 = x;
                }
            }
        }
        if (tx1 <= tx0 + 24) return null;

        int pad = Math.max(8, Math.min(14, w / 48));
        int outX0 = Math.max(cardLeft, tx0 - pad);
        int outX1 = Math.min(cardRight, tx1 + pad);
        int outY0 = Math.max(cardTop, ty0 - pad);
        int outY1 = Math.min(cardBot, ty1 + pad);

        // Symmetric centering QoL for full-width mobile/webpage cards (keeps centered QR/return cards dead-center!)
        if (!rightClampedByPill && !leftClampedByPill && cardLeft <= w / 20 && cardRight >= w - 1 - w / 20) {
            int symMargin = Math.min(outX0, (w - 1) - outX1);
            int symW = (w - 1 - symMargin) - symMargin + 1;
            int rawW = outX1 - outX0 + 1;
            if (symMargin >= 0 && symW <= (rawW * 135) / 100) {
                outX0 = symMargin;
                outX1 = w - 1 - symMargin;
            }
        }

        int[] unioned = enforceBarcodeQuietZoneUnion(lum, w, h, new int[]{outX0, outY0, outX1, outY1});
        unioned[0] = Math.max(cardLeft, unioned[0]);
        unioned[1] = Math.max(cardTop, unioned[1]);
        unioned[2] = Math.min(cardRight, unioned[2]);
        unioned[3] = Math.min(cardBot, unioned[3]);
        return unioned;
    }

    /** Computes Intersection-over-Union (0..1) between two inclusive boxes. */
    public static float boxIou(int ax0, int ay0, int ax1, int ay1,
                               int bx0, int by0, int bx1, int by1) {
        int ix0 = Math.max(ax0, bx0);
        int iy0 = Math.max(ay0, by0);
        int ix1 = Math.min(ax1, bx1);
        int iy1 = Math.min(ay1, by1);
        if (ix1 < ix0 || iy1 < iy0) return 0f;
        long inter = (long) (ix1 - ix0 + 1) * (iy1 - iy0 + 1);
        long areaA = (long) (ax1 - ax0 + 1) * (ay1 - ay0 + 1);
        long areaB = (long) (bx1 - bx0 + 1) * (by1 - by0 + 1);
        long union = areaA + areaB - inter;
        return union > 0 ? (inter / (float) union) : 0f;
    }

    /**
     * Skip-ML fast path: returns true when a PDF page's physical dimensions already match
     * a single thermal label (short side <= 4.5 in, long side <= 6.8 in), dark ink spans
     * >= 68% of both axes, and there is no isolated mid-page horizontal cut line.
     */
    public static boolean isNativeLabelPage(int[] lum, int w, int h,
                                            float pageWidthIn, float pageHeightIn) {
        if (lum == null || w < 40 || h < 40 || lum.length < w * h) return false;
        if (pageWidthIn < 0.7f || pageHeightIn < 0.7f) return false;
        float shortIn = Math.min(pageWidthIn, pageHeightIn);
        float longIn = Math.max(pageWidthIn, pageHeightIn);
        if (shortIn > 4.5f || longIn > 6.8f) return false;

        final int thr = 200;
        int minY = h, maxY = -1;
        for (int y = 0; y < h; y++) {
            int base = y * w;
            int cnt = 0;
            for (int x = 0; x < w; x++) {
                if (lum[base + x] < thr && ++cnt >= 3) break;
            }
            if (cnt >= 3) {
                if (y < minY) minY = y;
                maxY = y;
            }
        }
        if (maxY <= minY) return false;

        int minX = w, maxX = -1;
        for (int x = 0; x < w; x++) {
            int cnt = 0;
            for (int y = minY; y <= maxY; y++) {
                if (lum[y * w + x] < thr && ++cnt >= 3) break;
            }
            if (cnt >= 3) {
                if (x < minX) minX = x;
                maxX = x;
            }
        }
        if (maxX <= minX) return false;
        if ((maxX - minX + 1) * 100L < (long) w * 68L) return false;
        if ((maxY - minY + 1) * 100L < (long) h * 68L) return false;
        if (findIsolatedHorizontalCutLines(lum, w, h).length > 0) return false;
        if (w > (h * 115) / 100 && detectSideBySideColumns(lum, w, h, minY, maxY).size() >= 2) {
            return false;
        }
        return hasBarcode1D(lum, w, h, 0, 0, w - 1, h - 1)
                || hasMatrixCode2D(lum, w, h, 0, 0, w - 1, h - 1)
                || !detectFramedLabels(lum, w, h).isEmpty();
    }

    /**
     * Estimates fine skew angle correction (in degrees, clockwise positive) for a crooked
     * scanned or photographed label using horizontal/vertical edge projection variance across
     * -10..+10 deg (0.5 deg steps). Returns 0f for clean axis-aligned digital pages.
     */
    public static float estimateFineSkewDeg(int[] lum, int w, int h,
                                            int x0, int y0, int x1, int y1) {
        if (lum == null || w < 80 || h < 80 || lum.length < w * h) return 0f;
        int cx0 = Math.max(0, Math.min(w - 2, x0));
        int cy0 = Math.max(0, Math.min(h - 2, y0));
        int cx1 = Math.max(cx0 + 1, Math.min(w - 1, x1));
        int cy1 = Math.max(cy0 + 1, Math.min(h - 1, y1));
        int bw = cx1 - cx0 + 1;
        int bh = cy1 - cy0 + 1;
        if (bw < 80 || bh < 80) return 0f;

        int step = Math.max(1, Math.max(bw, bh) / 180);
        int sw = Math.max(1, bw / step);
        int sh = Math.max(1, bh / step);
        int maxPts = sw * sh;
        int[] px = new int[maxPts];
        int[] py = new int[maxPts];
        int[] pe = new int[maxPts];
        int nPts = 0;
        int halfW = sw / 2;
        int halfH = sh / 2;

        for (int sy = 0; sy < sh - 1; sy++) {
            int y = Math.min(cy1 - 1, cy0 + sy * step);
            int row = y * w;
            int nextRow = row + w;
            for (int sx = 0; sx < sw - 1; sx++) {
                int x = Math.min(cx1 - 1, cx0 + sx * step);
                int v = lum[row + x];
                int dx = v - lum[row + x + 1];
                int dy = v - lum[nextRow + x];
                int e = (dx >= 0 ? dx : -dx) + (dy >= 0 ? dy : -dy);
                if (e > 24) {
                    px[nPts] = sx - halfW;
                    py[nPts] = sy - halfH;
                    pe[nPts] = e;
                    nPts++;
                }
            }
        }
        if (nPts < 120) return 0f;

        int diagHalf = (int) Math.ceil(Math.hypot(halfW, halfH)) + 2;
        int histLen = diagHalf * 2 + 1;
        long[] histY = new long[histLen];
        long[] histX = new long[histLen];

        double bestScore = -1.0;
        double zeroScore = 0.0;
        float bestDeg = 0f;

        for (int k = 0; k <= 72; k++) {
            float deg = -18.0f + k * 0.5f;
            double rad = deg * (Math.PI / 180.0);
            double cos = Math.cos(rad);
            double sin = Math.sin(rad);
            java.util.Arrays.fill(histY, 0L);
            java.util.Arrays.fill(histX, 0L);
            for (int i = 0; i < nPts; i++) {
                int dx = px[i], dy = py[i], e = pe[i];
                int ry = (int) Math.round(-dx * sin + dy * cos) + diagHalf;
                int rx = (int) Math.round(dx * cos + dy * sin) + diagHalf;
                if (ry >= 0 && ry < histLen) histY[ry] += e;
                if (rx >= 0 && rx < histLen) histX[rx] += e;
            }
            double sc = 0.0;
            for (int i = 0; i < histLen; i++) {
                double hy = histY[i];
                double hx = histX[i];
                sc += hy * hy + hx * hx;
            }
            if (k == 36) zeroScore = sc;
            if (sc > bestScore) {
                bestScore = sc;
                bestDeg = deg;
            }
        }

        if (Math.abs(bestDeg) < 1.5f || zeroScore <= 0.0 || bestScore < zeroScore * 1.08) {
            return 0f;
        }
        return -bestDeg;
    }

    /**
     * Smart Auto intent check: returns true when the image is a natural continuous-tone photograph
     * where any detected barcode/QR/label is incidental (< 32% of frame or itself photographic),
     * so Smart Auto preserves the Full Photo instead of cropping to an accidental background QR.
     */
    public static boolean shouldKeepFullPhotoInSmartAuto(int[] lum, int w, int h, int[] candidateLabel) {
        return shouldKeepFullPhotoInSmartAuto(lum, w, h, candidateLabel, -1f);
    }

    public static boolean shouldKeepFullPhotoInSmartAuto(int[] lum, int w, int h,
                                                         int[] candidateLabel, float neuralConf) {
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) return false;
        if (!isPredominantlyPhoto(lum, w, h)) return false;
        if (candidateLabel == null || candidateLabel.length < 4) return true;
        int x0 = Math.max(0, Math.min(w - 2, candidateLabel[0]));
        int y0 = Math.max(0, Math.min(h - 2, candidateLabel[1]));
        int x1 = Math.max(x0 + 1, Math.min(w - 1, candidateLabel[2]));
        int y1 = Math.max(y0 + 1, Math.min(h - 1, candidateLabel[3]));
        int cw = x1 - x0 + 1;
        int ch = y1 - y0 + 1;
        if (neuralConf >= 0.54f && (long) cw * ch * 100L >= (long) w * h * 10L) {
            boolean hasSym = hasBarcode1D(lum, w, h, x0, y0, x1, y1)
                    || hasMatrixCode2D(lum, w, h, x0, y0, x1, y1);
            if (neuralConf >= 0.74f || hasSym) {
                return false;
            }
        }
        if ((long) cw * ch * 100L < (long) w * h * 22L) return true;
        if (cw >= 64 && ch >= 64) {
            int[] sub = new int[cw * ch];
            for (int y = 0; y < ch; y++) {
                System.arraycopy(lum, (y0 + y) * w + x0, sub, y * cw, cw);
            }
            if (isPredominantlyPhoto(autoLevelPaper(sub, cw, ch), cw, ch)) return true;
        }
        return false;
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

    /** Returns true for Brother QL models that support DK-22251 2-color (Black/Red) 62 mm tape. */
    public static boolean supportsTwoColor(String model) {
        if (model == null) return false;
        return "QL-800".equals(model) || "QL-810W".equals(model) || "QL-820NWB".equals(model);
    }

    /** Converts raster rows (@300 dpi) to millimeters (for error messages). */
    public static String dotsToMm(int dots) {
        return String.format(Locale.US, "%.1f", dots / 300.0 * 25.4);
    }

    /** Physical die-cut width & length in mm from spec ID (e.g. "103x164" -> {103, 164}). */
    public static int[] dieCutDimsMm(DieCutSpec spec) {
        if (spec == null) return new int[]{62, 100};
        if (spec.id != null) {
            int x = spec.id.indexOf('x');
            if (x > 0 && x + 1 < spec.id.length()) {
                try {
                    return new int[]{
                            Integer.parseInt(spec.id.substring(0, x)),
                            Integer.parseInt(spec.id.substring(x + 1))
                    };
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new int[]{spec.tapeMm == 104 ? 103 : spec.tapeMm, spec.lenMm};
    }

    /** Physical cut paper length in mm for a continuous roll (includes 35-dot top + bottom feed margins). */
    public static float continuousPaperLengthMm(int rasterRows) {
        return (Math.max(1, rasterRows) + 70) * 25.4f / 300.0f;
    }

    /** Formats millimeters as inches (e.g. 62 -> "2.4", 76.2 -> "3", 12 -> "0.47", 102 -> "4"). */
    public static String formatInches(double mm) {
        double in = Math.max(0.0, mm) / 25.4;
        String s;
        if (in < 0.995) {
            s = String.format(Locale.US, "%.2f", in);
            if (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        } else {
            s = String.format(Locale.US, "%.1f", in);
        }
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** Formats millimeters cleanly (whole number when >= 10 or near-integer, else 1 decimal). */
    public static String formatMetric(double mm) {
        long r = Math.round(mm);
        if (mm >= 10.0 || Math.abs(mm - r) < 0.05) return String.valueOf(r);
        return String.format(Locale.US, "%.1f", mm);
    }

    /** Formats a single dimension in metric (mm) or imperial (inches, optionally with mm in parentheses). */
    public static String formatMeasure(double mm, boolean imperial, boolean dualMetric) {
        if (!imperial) return formatMetric(mm) + " mm";
        String in = formatInches(mm) + "\"";
        return dualMetric ? (in + " (" + formatMetric(mm) + " mm)") : in;
    }

    /** Formats width x height in metric (mm) or imperial (inches, optionally with mm in parentheses). */
    public static String formatAreaMeasure(double wMm, double hMm, boolean imperial, boolean dualMetric) {
        if (!imperial) return formatMetric(wMm) + "\u00d7" + formatMetric(hMm) + " mm";
        String in = formatInches(wMm) + "\"\u00d7" + formatInches(hMm) + "\"";
        return dualMetric
                ? (in + " (" + formatMetric(wMm) + "\u00d7" + formatMetric(hMm) + " mm)")
                : in;
    }

    /** Compact ruler axis label, with or without unit suffix (e.g. "2.4\"" / "62mm" vs "4.2" / "106"). */
    public static String formatAxisLabel(double mm, boolean imperial, boolean withUnit) {
        String num = imperial ? formatInches(mm) : formatMetric(mm);
        if (!withUnit) return num;
        return imperial ? (num + "\"") : (num + "mm");
    }

    /** Roll parameters: [0] width mm, [1] printable dots @300 dpi, [2] right offset. */
    public static int[] rollParams(int mm) {
        switch (mm) {
            case 12:  return new int[]{12, 106, 29};
            case 29:  return new int[]{29, 306, 6};
            case 38:  return new int[]{38, 413, 12};
            case 50:  return new int[]{50, 554, 12};
            case 54:  return new int[]{54, 590, 0};
            case 102: return new int[]{102, 1164, 12};
            case 103:
            case 104: return new int[]{104, 1200, 12};
            case 62:
            default:
                return new int[]{62, 696, 12};
        }
    }

    // ------------------------------------------------------------------ //
    // Die-cut labels. Values match brother_ql (DK catalog).
    // ------------------------------------------------------------------ //

    /** A DK die-cut label specification. */
    public static final class DieCutSpec {
        public final String id;          // Display ID, e.g. "62x100"
        public final int tapeMm;         // Media width (ESC i z, byte mwidth)
        public final int lenMm;          // Label length (ESC i z, byte mlength)
        public final int printablePx;    // Printable width @300 dpi
        public final int rows;           // Printable raster rows @300 dpi
        public final int rightOffset;    // Right offset (dots)
        public final int feedMargin;     // Feed margin (dots: 0 standard die-cut, 35 for 12x12 round)

        DieCutSpec(String id, int tapeMm, int lenMm, int printablePx, int rows, int rightOffset) {
            this(id, tapeMm, lenMm, printablePx, rows, rightOffset, 0);
        }

        DieCutSpec(String id, int tapeMm, int lenMm, int printablePx, int rows,
                   int rightOffset, int feedMargin) {
            this.id = id;
            this.tapeMm = tapeMm;
            this.lenMm = lenMm;
            this.printablePx = printablePx;
            this.rows = rows;
            this.rightOffset = rightOffset;
            this.feedMargin = feedMargin;
        }

        /** Total right margin including the printer model's hardware offset. */
        public int rightMargin(int modelOffset) {
            return rightOffset + modelOffset;
        }
    }

    /** DK die-cut label formats (100% parity with brother_ql DK catalog). */
    public static final DieCutSpec[] DIE_CUTS = {
            new DieCutSpec("17x54",   17,  54,  165,  566,  0),
            new DieCutSpec("17x87",   17,  87,  165,  956,  0),
            new DieCutSpec("23x23",   23,  23,  202,  202, 42),
            new DieCutSpec("29x42",   29,  42,  306,  425,  6),
            new DieCutSpec("29x90",   29,  90,  306,  991,  6),
            new DieCutSpec("38x90",   38,  90,  413,  991, 12),
            new DieCutSpec("39x48",   39,  48,  425,  495,  6),
            new DieCutSpec("52x29",   52,  29,  578,  271,  0),
            new DieCutSpec("60x86",   60,  87,  672,  954, 18),
            new DieCutSpec("62x29",   62,  29,  696,  271, 12),
            new DieCutSpec("62x100",  62, 100,  696, 1109, 12),
            new DieCutSpec("102x51", 102,  51, 1164,  526, 12),
            new DieCutSpec("102x152", 102, 153, 1164, 1660, 12),
            new DieCutSpec("103x164", 104, 164, 1200, 1822, 12),
            new DieCutSpec("12x12",   12,  12,   94,   94, 113, 35),
            new DieCutSpec("24x24",   24,  24,  236,  236, 42),
            new DieCutSpec("58x58",   58,  58,  618,  618, 51),
    };

    /** Finds a die-cut format by ID (fallback: 62x100). */
    public static DieCutSpec lookupDieCut(String id) {
        if (id != null) {
            for (DieCutSpec s : DIE_CUTS) {
                if (s.id.equals(id)) return s;
            }
        }
        for (DieCutSpec s : DIE_CUTS) {
            if (s.id.equals("62x100")) return s;
        }
        return DIE_CUTS[0];
    }

    // ------------------------------------------------------------------ //
    // Sensor status request & response parsing
    // ------------------------------------------------------------------ //

    /** Maps a continuous-roll width reported by the printer sensor to a supported roll size, or -1. */
    public static int matchRollWidth(int sensorWidthMm) {
        switch (sensorWidthMm) {
            case 12:
            case 29:
            case 38:
            case 50:
            case 54:
            case 62:
            case 102:
            case 103:
                return sensorWidthMm;
            case 104:
                return 103;
            default:
                return -1;
        }
    }

    /**
     * Matches a sensor-reported die-cut width/length (mm) to a known {@link DieCutSpec}.
     * Checks exact matches first, then allows +/- 1 mm tolerance (e.g. 102x152 vs 102x153).
     */
    public static DieCutSpec matchDieCut(int widthMm, int lengthMm) {
        if (widthMm <= 0 || lengthMm <= 0) return null;
        for (DieCutSpec s : DIE_CUTS) {
            if (s.tapeMm == widthMm && s.lenMm == lengthMm) return s;
        }
        DieCutSpec best = null;
        int bestDist = Integer.MAX_VALUE;
        for (DieCutSpec s : DIE_CUTS) {
            int dw = Math.abs(s.tapeMm - widthMm);
            int dl = Math.abs(s.lenMm - lengthMm);
            if (dw <= 1 && dl <= 1) {
                int dist = dw + dl;
                if (dist < bestDist) {
                    bestDist = dist;
                    best = s;
                }
            }
        }
        return best;
    }

    /** Matches a die-cut width/length in either orientation (e.g. 51x102 -> 102x51). */
    public static DieCutSpec matchDieCutAnyOrder(int aMm, int bMm) {
        DieCutSpec spec = matchDieCut(aMm, bMm);
        return (spec != null || aMm == bMm) ? spec : matchDieCut(bMm, aMm);
    }

    /** Matches a supported Brother QL model name inside a descriptive string (longest match first). */
    public static String matchModel(String text) {
        if (text == null || text.isEmpty()) return null;
        String upper = text.toUpperCase(Locale.US);
        String best = null;
        for (String m : MODELS) {
            if (upper.contains(m.toUpperCase(Locale.US))) {
                if (best == null || m.length() > best.length()) best = m;
            }
        }
        return best;
    }

    /**
     * Builds a complete ESC i S status request packet for the given printer model,
     * including buffer-clear (invalidate) bytes, ESC @ initialize, and raster mode selection.
     */
    public static byte[] statusRequestPacket(String model) {
        int[] mp = modelParams(model);
        int nInv = mp[2];
        boolean modeSetting = mp[3] == 1;
        ByteArrayOutputStream o = new ByteArrayOutputStream(nInv + 16);
        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01);
        }
        for (int i = 0; i < nInv; i++) o.write(0);
        o.write(0x1b); o.write('@');
        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01);
        }
        o.write(0x1b); o.write('i'); o.write('S');
        return o.toByteArray();
    }

    /** Validates the 32-byte Brother QL status header (0x80, 0x20, 'B'). */
    public static boolean isValidStatus(byte[] st) {
        return st != null && st.length >= 32
                && (st[0] & 0xff) == 0x80
                && (st[1] & 0xff) == 0x20
                && (st[2] & 0xff) == 0x42;
    }

    /** Decodes Brother QL model name from a 32-byte status packet (byte 4 model code), or null. */
    public static String decodeModelFromStatus(byte[] st) {
        if (!isValidStatus(st)) return null;
        int code = st[4] & 0xff;
        switch (code) {
            case 0x4F: return "QL-500";
            case 0x50: return "QL-550";
            case 0x51: return "QL-560";
            case 0x52: return "QL-570";
            case 0x53: return "QL-580N";
            case 0x54: return "QL-650TD";
            case 0x55: return "QL-700";
            case 0x47: return "QL-600";
            case 0x56: return "QL-1050";
            case 0x57:
            case 0x30: return "QL-1060N";
            case 0x35: return "QL-710W";
            case 0x36: return "QL-720NW";
            case 0x38: return "QL-800";
            case 0x39: return "QL-810W";
            case 0x41: return "QL-820NWB";
            case 0x43: return "QL-1100";
            case 0x44: return "QL-1110NWB";
            case 0x45: return "QL-1115NWB";
            default: return null;
        }
    }

    /**
     * Decodes Error Information 1 (byte 8), 2 (byte 9), Status Type (18), and Notification (22)
     * into a human-readable English diagnostic string (for logs/CLI tests), or null.
     * UI code should use {@link #statusIssueCode(byte[])} / {@link DetectedMedia#issueCode}
     * for language-independent classification.
     */
    public static String statusErrors(byte[] st) {
        if (!isValidStatus(st)) return null;
        int e1 = st[8] & 0xff;
        int e2 = st[9] & 0xff;
        int rawMediaType = st[11] & 0xff;
        int statusType = st[18] & 0xff;
        int notif = st[22] & 0xff;
        StringBuilder sb = new StringBuilder();
        if ((e1 & 0x01) != 0) appendErr(sb, "No media loaded");
        if ((e1 & 0x02) != 0) appendErr(sb, "End of media");
        if ((e1 & 0x04) != 0) appendErr(sb, "Tape cutter jam");
        if ((e1 & 0x10) != 0) appendErr(sb, "Printer busy");
        if ((e1 & 0x20) != 0) appendErr(sb, "Printer turned off");
        if ((e1 & 0x40) != 0) appendErr(sb, "High-voltage adapter error");
        if ((e1 & 0x80) != 0) appendErr(sb, "Fan error");

        if ((e2 & 0x01) != 0 || rawMediaType == 0xFF) appendErrUnique(sb, "Wrong media loaded (replace media)");
        if ((e2 & 0x02) != 0 || (e2 & 0x08) != 0) appendErrUnique(sb, "Buffer full");
        if ((e2 & 0x04) != 0) appendErrUnique(sb, "Communication error");
        if ((e2 & 0x10) != 0 || (statusType == 0x05 && notif == 0x01)) appendErrUnique(sb, "Cover open");
        if ((e2 & 0x20) != 0 || (statusType == 0x05 && notif == 0x03)) appendErrUnique(sb, "Cooling down");
        if ((e2 & 0x40) != 0) appendErrUnique(sb, "Media cannot be fed");
        if ((e2 & 0x80) != 0) appendErrUnique(sb, "System / feed error");

        if (sb.length() == 0 && (e1 != 0 || e2 != 0)) {
            appendErr(sb, String.format(Locale.US, "Printer error (0x%02X/0x%02X)", e1, e2));
        } else if (sb.length() == 0 && statusType == 0x02) {
            appendErr(sb, "Printer error");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * Extracts a language-independent {@code ISSUE_*} code directly from a 32-byte Brother QL
     * status frame (bytes 8, 9, 11, 18, 19, 22), avoiding fragile English string re-parsing.
     */
    public static int statusIssueCode(byte[] st) {
        if (!isValidStatus(st)) return ISSUE_NONE;
        int e1 = st[8] & 0xff;
        int e2 = st[9] & 0xff;
        int rawType = st[11] & 0xff;
        int statusType = st[18] & 0xff;
        int phaseType = st[19] & 0xff;
        int notif = st[22] & 0xff;

        if ((e1 & 0x20) != 0) return ISSUE_OFFLINE;
        if ((e1 & 0xC0) != 0) return ISSUE_SYSTEM_FAULT;
        if ((e2 & 0x10) != 0 || (statusType == 0x05 && notif == 0x01)) return ISSUE_COVER_OPEN;
        if ((e2 & 0x20) != 0 || (statusType == 0x05 && notif == 0x03)) return ISSUE_COOLING;
        if ((e1 & 0x04) != 0) return ISSUE_CUTTER_JAM;
        if ((e2 & 0x40) != 0) return ISSUE_FEED_ERROR;
        if ((e1 & 0x02) != 0) return ISSUE_END_OF_MEDIA;
        if ((e1 & 0x01) != 0) return ISSUE_NO_MEDIA;
        if ((e2 & 0x01) != 0 || rawType == 0xFF) return ISSUE_SIZE_MISMATCH;
        if ((e2 & 0x0E) != 0) return ISSUE_COMM_BUFFER;
        if ((e2 & 0x80) != 0 || statusType == 0x02 || ((e1 & ~0x10) != 0) || e2 != 0) {
            return ISSUE_PRINTER_ERROR;
        }
        if ((e1 & 0x10) != 0 || phaseType == 0x01 || statusType == 0x01
                || (statusType == 0x06 && phaseType == 0x01)) {
            return ISSUE_PRINTING;
        }
        if (rawType == 0x00) return ISSUE_NO_MEDIA;
        return ISSUE_NONE;
    }

    private static void appendErr(StringBuilder sb, String msg) {
        if (sb.length() > 0) sb.append(", ");
        sb.append(msg);
    }

    /** Parsed media, model, error, and diagnostic telemetry from printer sensors (IPP / HTTP / TCP-9100). */
    public static final class DetectedMedia {
        public final int mediaType;         // 0x00 none, 0x0A continuous, 0x0B die-cut
        public final boolean dieCut;
        public final int widthMm;
        public final int lengthMm;
        public final int rollMm;            // matched roll width or -1
        public final DieCutSpec dieCutSpec; // matched die-cut spec or null
        public final String error;          // decoded error text or null
        public final String model;          // detected printer model or null
        public final String source;         // "IPP", "HTTP", or "TCP-9100"
        public final int printerState;      // 3=idle, 4=printing, 5=stopped, 0=unknown
        public final String stateReasons;   // raw IPP reasons or HTTP device status
        public final int queuedJobs;        // queued job count or -1
        public final Boolean acceptingJobs; // null if unknown
        public final int upTimeSec;         // printer uptime in seconds or -1
        public final String firmware;       // firmware version string or null
        public final String uuid;           // normalized UUID or null
        public final long latencyMs;        // query round-trip ms or -1
        public final boolean twoColor;      // true if DK-22251 62mm Black/Red roll detected
        public final int issueCode;         // language-independent ISSUE_* code

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    0, null, -1, null, -1, null, null, -1L, false,
                    classifyIssue(true, error, 0, null, false).code);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    printerState, stateReasons, queuedJobs, acceptingJobs, upTimeSec,
                    firmware, uuid, latencyMs, false,
                    classifyIssue(true, error, printerState, stateReasons, false).code);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs, boolean twoColor) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    printerState, stateReasons, queuedJobs, acceptingJobs, upTimeSec,
                    firmware, uuid, latencyMs, twoColor,
                    classifyIssue(true, error, printerState, stateReasons, false).code);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs, boolean twoColor,
                      int issueCode) {
            this.mediaType = mediaType;
            this.dieCut = dieCut;
            this.widthMm = widthMm;
            this.lengthMm = lengthMm;
            this.rollMm = rollMm;
            this.dieCutSpec = dieCutSpec;
            this.error = error;
            this.model = model;
            this.source = source;
            this.printerState = printerState;
            this.stateReasons = stateReasons;
            this.queuedJobs = queuedJobs;
            this.acceptingJobs = acceptingJobs;
            this.upTimeSec = upTimeSec;
            this.firmware = firmware;
            this.uuid = uuid;
            this.latencyMs = latencyMs;
            this.twoColor = twoColor;
            this.issueCode = issueCode;
        }

        public DetectedMedia withLatency(long ms) {
            return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec,
                    error, model, source, printerState, stateReasons, queuedJobs, acceptingJobs,
                    upTimeSec, firmware, uuid, ms, twoColor, issueCode);
        }

        public boolean isUsable() {
            return error == null
                    && ((mediaType == 0x0A && rollMm > 0)
                    || (mediaType == 0x0B && dieCutSpec != null));
        }

        public String stateLabel() {
            if (error != null) return "ATTENTION";
            if (mediaType == 0x00) return "NO MEDIA";
            if (printerState == 4) return "PRINTING";
            if (printerState == 5) return "STOPPED";
            if (printerState == 3) return "READY (Idle)";
            return "ONLINE";
        }

        public static String formatUptime(int sec) {
            if (sec < 0) return "";
            int days = sec / 86400;
            int hours = (sec % 86400) / 3600;
            int mins = (sec % 3600) / 60;
            if (days > 0) return days + "d " + hours + "h " + mins + "m";
            if (hours > 0) return hours + "h " + mins + "m";
            return mins + "m";
        }

        public String describe() {
            if (mediaType == 0x00) {
                return error != null ? error : "No media loaded";
            }
            if (mediaType == 0x0A) {
                if (twoColor && rollMm == 62) return "62 mm Black/Red roll (DK-22251)";
                if (rollMm > 0) return rollMm + " mm continuous roll";
                return "Unsupported continuous roll (" + widthMm + " mm)";
            }
            if (mediaType == 0x0B) {
                if (dieCutSpec != null) return "Die-cut " + dieCutSpec.id + " mm";
                return "Unsupported die-cut (" + widthMm + "x" + lengthMm + " mm)";
            }
            return "Unknown media (type 0x" + Integer.toHexString(mediaType)
                    + ", " + widthMm + "x" + lengthMm + " mm)";
        }
    }

    /** Parses a 32-byte Brother QL status reply (TCP-9100), or returns null if invalid. */
    public static DetectedMedia parseStatus(byte[] st) {
        return parseStatus(st, "TCP-9100");
    }

    /** Parses a 32-byte Brother QL status reply from the given transport source, or null if invalid. */
    public static DetectedMedia parseStatus(byte[] st, String source) {
        if (!isValidStatus(st)) return null;
        int widthMm = st[10] & 0xff;
        int rawType = st[11] & 0xff;
        // Support both modern (0x0A/0x0B) and legacy QL-500/550/650TD (0x4A 'J' / 0x4B 'K') media codes
        int mediaType = (rawType == 0x4A) ? 0x0A : ((rawType == 0x4B) ? 0x0B : rawType);
        int lengthMm = st[17] & 0xff;
        int statusType = st[18] & 0xff;
        int phaseType = st[19] & 0xff;
        String err = statusErrors(st);
        String model = decodeModelFromStatus(st);
        boolean dieCut = mediaType == 0x0B;
        int rollMm = (mediaType == 0x0A) ? matchRollWidth(widthMm) : -1;
        DieCutSpec spec = (mediaType == 0x0B) ? matchDieCut(widthMm, lengthMm) : null;
        boolean twoColor = (mediaType == 0x0A && rollMm == 62 && (st[24] & 0xff) == 0x81);
        int issueCode = statusIssueCode(st);
        if (issueCode == ISSUE_PRINTING && "Printer busy".equals(err)) {
            err = null;
        }
        int printerState;
        if (issueCode == ISSUE_PRINTING) {
            printerState = 4;
        } else if (statusType == 0x02 || err != null) {
            printerState = 5;
        } else if (phaseType == 0x01) {
            printerState = 4;
        } else {
            printerState = 3;
        }
        if (issueCode == ISSUE_NONE && ((mediaType == 0x0A && rollMm <= 0)
                || (mediaType == 0x0B && spec == null))) {
            issueCode = ISSUE_SIZE_MISMATCH;
        }
        return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, spec, err,
                model, source != null ? source : "TCP-9100",
                printerState, null, -1, null, -1, null, null, -1L, twoColor, issueCode);
    }

    /** Brother private SNMP OID for the 32-byte ESC/P hardware status packet: 1.3.6.1.4.1.2435.3.3.9.1.6.1.0 */
    private static final int[] BROTHER_SNMP_STATUS_OID = {1, 3, 6, 1, 4, 1, 2435, 3, 3, 9, 1, 6, 1, 0};

    private static byte[] encodeAsn1Len(int len) {
        if (len < 128) return new byte[]{(byte) len};
        int n = (32 - Integer.numberOfLeadingZeros(len) + 7) >>> 3;
        byte[] out = new byte[1 + n];
        out[0] = (byte) (0x80 | n);
        for (int i = n; i >= 1; i--) {
            out[i] = (byte) (len & 0xff);
            len >>>= 8;
        }
        return out;
    }

    private static byte[] asn1Tlv(int tag, byte[] val) {
        byte[] len = encodeAsn1Len(val.length);
        byte[] out = new byte[1 + len.length + val.length];
        out[0] = (byte) tag;
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(val, 0, out, 1 + len.length, val.length);
        return out;
    }

    private static byte[] encodeOid(int[] oid) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(32);
        o.write(oid[0] * 40 + oid[1]);
        for (int i = 2; i < oid.length; i++) {
            int v = oid[i];
            if (v == 0) {
                o.write(0);
            } else {
                byte[] parts = new byte[5];
                int n = 0;
                while (v > 0) {
                    parts[n++] = (byte) (v & 0x7f);
                    v >>>= 7;
                }
                for (int j = n - 1; j > 0; j--) o.write(parts[j] | 0x80);
                o.write(parts[0]);
            }
        }
        return o.toByteArray();
    }

    private static byte[] concatBytes(byte[]... arrays) {
        int total = 0;
        for (byte[] a : arrays) total += a.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] a : arrays) {
            System.arraycopy(a, 0, out, pos, a.length);
            pos += a.length;
        }
        return out;
    }

    /** Builds a zero-dependency SNMPv1 GetRequest packet for Brother QL 32-byte hardware status. */
    public static byte[] snmpStatusRequestPacket(int requestId) {
        byte[] oidTlv = asn1Tlv(0x06, encodeOid(BROTHER_SNMP_STATUS_OID));
        byte[] varBind = asn1Tlv(0x30, concatBytes(oidTlv, new byte[]{0x05, 0x00}));
        byte[] varBindList = asn1Tlv(0x30, varBind);
        byte[] reqIdBytes = ByteBuffer.allocate(4).putInt(requestId).array();
        byte[] pdu = asn1Tlv(0xA0, concatBytes(
                asn1Tlv(0x02, reqIdBytes),
                new byte[]{0x02, 0x01, 0x00, 0x02, 0x01, 0x00},
                varBindList));
        return asn1Tlv(0x30, concatBytes(
                new byte[]{0x02, 0x01, 0x00},
                asn1Tlv(0x04, "public".getBytes(StandardCharsets.US_ASCII)),
                pdu));
    }

    /** Parses an ASN.1 BER TLV at {@code pos}; returns {tag, valOffset, valLen, nextPos} or null. */
    private static int[] readAsn1Tlv(byte[] buf, int pos, int end) {
        if (buf == null || pos + 2 > end) return null;
        int tag = buf[pos++] & 0xff;
        int lenByte = buf[pos++] & 0xff;
        int len;
        if ((lenByte & 0x80) == 0) {
            len = lenByte;
        } else {
            int nLen = lenByte & 0x7f;
            if (nLen == 0 || nLen > 4 || pos + nLen > end) return null;
            len = 0;
            for (int i = 0; i < nLen; i++) len = (len << 8) | (buf[pos++] & 0xff);
        }
        if (len < 0 || pos + len > end) return null;
        return new int[]{tag, pos, len, pos + len};
    }

    /** Parses an SNMPv1 GetResponse packet containing the 32-byte Brother QL status frame, or null. */
    public static DetectedMedia parseSnmpStatusResponse(byte[] packet) {
        if (packet == null || packet.length < 32) return null;
        int[] msg = readAsn1Tlv(packet, 0, packet.length);
        if (msg == null || msg[0] != 0x30) return null;
        int end = msg[1] + msg[2];
        int[] ver = readAsn1Tlv(packet, msg[1], end);
        if (ver == null || ver[0] != 0x02) return null;
        int[] comm = readAsn1Tlv(packet, ver[3], end);
        if (comm == null || comm[0] != 0x04) return null;
        int[] pdu = readAsn1Tlv(packet, comm[3], end);
        if (pdu == null || pdu[0] != 0xA2) return null;
        int pduEnd = pdu[1] + pdu[2];
        int[] reqId = readAsn1Tlv(packet, pdu[1], pduEnd);
        if (reqId == null) return null;
        int[] errStatus = readAsn1Tlv(packet, reqId[3], pduEnd);
        if (errStatus == null || errStatus[0] != 0x02) return null;
        for (int i = 0; i < errStatus[2]; i++) {
            if (packet[errStatus[1] + i] != 0) return null; // non-zero SNMP error
        }
        int[] errIndex = readAsn1Tlv(packet, errStatus[3], pduEnd);
        if (errIndex == null) return null;
        int[] vbl = readAsn1Tlv(packet, errIndex[3], pduEnd);
        if (vbl == null || vbl[0] != 0x30) return null;
        int[] vb = readAsn1Tlv(packet, vbl[1], vbl[1] + vbl[2]);
        if (vb == null || vb[0] != 0x30) return null;
        int[] oid = readAsn1Tlv(packet, vb[1], vb[1] + vb[2]);
        if (oid == null || oid[0] != 0x06) return null;
        int[] val = readAsn1Tlv(packet, oid[3], vb[1] + vb[2]);
        if (val == null || val[0] != 0x04 || val[2] < 32) return null;
        byte[] st = new byte[val[2]];
        System.arraycopy(packet, val[1], st, 0, val[2]);
        return parseStatus(st, "SNMP");
    }

    /** Specificity rank so specific hardware issues always beat generic fallback errors during fusion. */
    private static int issueSpecificityRank(int code) {
        if (code == ISSUE_NONE) return 0;
        if (code == ISSUE_PRINTING || code == ISSUE_SCANNING) return 1;
        if (code == ISSUE_PRINTER_ERROR) return 2;
        return 3;
    }

    /**
     * Merges IPP metadata ({@code primary}) with authoritative hardware status ({@code hw}, e.g. SNMP/TCP/HTTP)
     * so rich telemetry (firmware, uptime, queue, UUID) and exact 32-byte error/media flags are both preserved.
     * Specific issues (e.g. Cover Open, Feed Error) always outrank generic errors (e.g. IPP other-error / HTTP moniError).
     */
    public static DetectedMedia mergeDetectedMedia(DetectedMedia primary, DetectedMedia hw) {
        if (primary == null) return hw;
        if (hw == null) return primary;

        boolean hwHasMedia = hw.mediaType == 0x0A || hw.mediaType == 0x0B;
        int mediaType = (hw.mediaType == 0x00 || hwHasMedia) ? hw.mediaType : primary.mediaType;
        boolean dieCut = hwHasMedia ? hw.dieCut : (hw.mediaType == 0x00 ? false : primary.dieCut);
        int widthMm = hwHasMedia ? hw.widthMm : (hw.mediaType == 0x00 ? 0 : primary.widthMm);
        int lengthMm = hwHasMedia ? hw.lengthMm : (hw.mediaType == 0x00 ? 0 : primary.lengthMm);
        int rollMm = hwHasMedia ? hw.rollMm : (hw.mediaType == 0x00 ? -1 : primary.rollMm);
        DieCutSpec spec = hwHasMedia ? hw.dieCutSpec : (hw.mediaType == 0x00 ? null : primary.dieCutSpec);
        boolean twoColor = hw.twoColor || primary.twoColor;

        int rankHw = issueSpecificityRank(hw.issueCode);
        int rankPri = issueSpecificityRank(primary.issueCode);
        boolean hwIsRegister = "SNMP".equals(hw.source) || "TCP-9100".equals(hw.source);
        boolean hwClean = hw.issueCode == ISSUE_NONE || hw.issueCode == ISSUE_PRINTING;
        boolean priGenericOrUnconfirmedEmpty = primary.issueCode == ISSUE_PRINTER_ERROR
                || (primary.issueCode == ISSUE_NO_MEDIA && hwHasMedia);

        int issueCode;
        String err;
        if (hwIsRegister && hwClean && priGenericOrUnconfirmedEmpty) {
            // Authoritative 32-byte hardware registers confirm zero errors: ignore generic IPP/HTTP fallback noise
            issueCode = (hw.issueCode == ISSUE_PRINTING || primary.printerState == 4)
                    ? ISSUE_PRINTING : ISSUE_NONE;
            err = null;
        } else {
            boolean hwWinsIssue = (rankHw > rankPri) || (rankHw == rankPri && hwIsRegister && rankHw > 0);
            issueCode = hwWinsIssue ? hw.issueCode : primary.issueCode;
            err = hwWinsIssue
                    ? (hw.error != null && !hw.error.isEmpty() ? hw.error : primary.error)
                    : (primary.error != null && !primary.error.isEmpty() ? primary.error : hw.error);
            if (issueCode == ISSUE_NONE && (hw.issueCode == ISSUE_PRINTING || primary.issueCode == ISSUE_PRINTING
                    || hw.printerState == 4 || primary.printerState == 4)) {
                issueCode = ISSUE_PRINTING;
                err = null;
            }
        }

        if (issueCode == ISSUE_NONE && ((mediaType == 0x0A && rollMm <= 0)
                || (mediaType == 0x0B && spec == null))) {
            issueCode = ISSUE_SIZE_MISMATCH;
        }

        int state;
        if (issueCode != ISSUE_NONE && issueCode != ISSUE_PRINTING) {
            state = 5;
        } else if (hw.printerState == 4 || primary.printerState == 4 || issueCode == ISSUE_PRINTING) {
            state = 4;
        } else if (primary.printerState != 0) {
            state = primary.printerState;
        } else {
            state = hw.printerState;
        }

        String model = primary.model != null ? primary.model : hw.model;
        String src = primary.source != null && hw.source != null && !primary.source.equals(hw.source)
                ? (primary.source + "+" + hw.source)
                : (primary.source != null ? primary.source : hw.source);
        long latency = primary.latencyMs >= 0 ? primary.latencyMs : hw.latencyMs;

        return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, spec, err,
                model, src, state, primary.stateReasons, primary.queuedJobs,
                primary.acceptingJobs, primary.upTimeSec, primary.firmware, primary.uuid,
                latency, twoColor, issueCode);
    }

    private static final Pattern PAT_IPP_MEDIAXFEED = Pattern.compile("mediaxfeed=(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAT_IPP_MEDIAFEED = Pattern.compile("mediafeed=(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAT_FIRST_INT = Pattern.compile("(\\d+)");
    private static final Pattern PAT_DIMS_X = Pattern.compile("(\\d+)\\s*[xX\u00d7]\\s*(\\d+)");
    private static final Pattern PAT_HTML_TITLE = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern PAT_HTML_DT_DD = Pattern.compile("<dt[^>]*>(.*?)</dt>\\s*<dd[^>]*>(.*?)</dd>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern PAT_MM_DIMS = Pattern.compile("(\\d+)\\s*mm\\s*[xX\u00d7]\\s*(\\d+)\\s*mm",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PAT_MM_ROLL = Pattern.compile("(\\d+)\\s*mm", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAT_HTML_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern PAT_WHITESPACE = Pattern.compile("\\s+");

    /** Builds an IPP 1.1 Get-Printer-Attributes request for loaded media and printer state. */
    public static byte[] ippStatusRequest(String printerUri) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(256);
        try (DataOutputStream o = new DataOutputStream(raw)) {
            o.writeShort(0x0101);               // IPP 1.1
            o.writeShort(0x000B);               // Get-Printer-Attributes
            o.writeInt(1);                      // request-id = 1
            o.writeByte(0x01);                  // operation-attributes-tag
            writeIppAttr(o, 0x47, "attributes-charset", "utf-8");
            writeIppAttr(o, 0x48, "attributes-natural-language", "en");
            writeIppAttr(o, 0x45, "printer-uri", printerUri);
            String[] reqAttrs = {
                    "media-ready", "media-col-ready", "printer-input-tray",
                    "printer-state", "printer-state-reasons", "printer-make-and-model",
                    "queued-job-count", "printer-up-time",
                    "printer-firmware-string-version", "printer-is-accepting-jobs",
                    "printer-uuid"
            };
            for (int i = 0; i < reqAttrs.length; i++) {
                writeIppAttr(o, 0x44, i == 0 ? "requested-attributes" : "", reqAttrs[i]);
            }
            o.writeByte(0x03);                  // end-of-attributes-tag
        } catch (IOException impossible) {
            // ByteArrayOutputStream never throws IOException
        }
        return raw.toByteArray();
    }

    private static void writeIppAttr(DataOutputStream o, int tag, String name, String val) throws IOException {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        byte[] vb = val.getBytes(StandardCharsets.UTF_8);
        o.writeByte(tag);
        o.writeShort(nb.length);
        o.write(nb);
        o.writeShort(vb.length);
        o.write(vb);
    }

    private static int beUint16(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 2).getShort() & 0xffff;
    }

    private static int beInt32(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).getInt();
    }

    /** Parses an IPP Get-Printer-Attributes response into {@link DetectedMedia}, or null if invalid. */
    public static DetectedMedia parseIppStatus(byte[] ipp) {
        if (ipp == null || ipp.length < 8) return null;
        int statusCode = beUint16(ipp, 2);
        if (statusCode >= 0x0400) return null;

        String model = null;
        String mediaReady = null;
        String ippMediaType = null;
        String inputTray = null;
        int xDimMm = 0;
        int yDimMm = 0;
        boolean yIsRange = false;
        boolean mediaEmpty = false;
        boolean hasAnyAttr = false;
        int printerState = 0;
        int queuedJobs = -1;
        Boolean acceptingJobs = null;
        int upTimeSec = -1;
        String firmware = null;
        String uuid = null;
        StringBuilder errSb = new StringBuilder();
        StringBuilder reasonsSb = new StringBuilder();

        int pos = 8;
        int groupTag = 0;
        String curAttr = "";
        int colDepth = 0;
        boolean inMediaColReady = false;
        String curMember = "";

        while (pos < ipp.length) {
            int tag = ipp[pos++] & 0xff;
            if (tag == 0x03) break;
            if (tag < 0x10) {
                groupTag = tag;
                curAttr = "";
                colDepth = 0;
                inMediaColReady = false;
                curMember = "";
                continue;
            }
            if (pos + 2 > ipp.length) break;
            int nlen = beUint16(ipp, pos);
            pos += 2;
            if (pos + nlen > ipp.length) break;
            String name = new String(ipp, pos, nlen, StandardCharsets.UTF_8);
            pos += nlen;
            if (!name.isEmpty()) {
                curAttr = name;
                if (colDepth == 0) curMember = "";
            }
            if (pos + 2 > ipp.length) break;
            int vlen = beUint16(ipp, pos);
            pos += 2;
            if (pos + vlen > ipp.length) break;
            int voff = pos;
            pos += vlen;

            // Ignore RFC 8011 unsupported-attributes-tag (0x05)
            if (groupTag == 0x05) continue;
            hasAnyAttr = true;

            if (tag == 0x34) { // begCollection
                colDepth++;
                if (colDepth == 1 && "media-col-ready".equals(curAttr)) {
                    inMediaColReady = true;
                    curMember = "";
                }
                continue;
            }
            if (tag == 0x37) { // endCollection
                if (colDepth == 1) {
                    inMediaColReady = false;
                    curMember = "";
                }
                if (colDepth > 0) colDepth--;
                continue;
            }
            if (tag == 0x4a) { // memberAttrName
                curMember = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                continue;
            }

            if (inMediaColReady) {
                if ("media-type".equals(curMember) && vlen > 0) {
                    ippMediaType = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                } else if ("x-dimension".equals(curMember)) {
                    if (tag == 0x21 && vlen == 4) {
                        xDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                    } else if (tag == 0x33 && vlen >= 4) {
                        xDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                    }
                } else if ("y-dimension".equals(curMember)) {
                    if (tag == 0x21 && vlen == 4) {
                        yDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                    } else if (tag == 0x33 && vlen >= 4) {
                        yDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                        yIsRange = true;
                    }
                }
                continue;
            }

            if ("printer-make-and-model".equals(curAttr) && vlen > 0) {
                String m = matchModel(new String(ipp, voff, vlen, StandardCharsets.UTF_8));
                if (m != null) model = m;
            } else if ("printer-state".equals(curAttr) && tag == 0x23 && vlen == 4) {
                printerState = beInt32(ipp, voff);
            } else if ("queued-job-count".equals(curAttr) && tag == 0x21 && vlen == 4) {
                queuedJobs = beInt32(ipp, voff);
            } else if ("printer-up-time".equals(curAttr) && tag == 0x21 && vlen == 4) {
                upTimeSec = beInt32(ipp, voff);
            } else if ("printer-is-accepting-jobs".equals(curAttr) && tag == 0x22 && vlen >= 1) {
                acceptingJobs = (ipp[voff] != 0);
            } else if ("printer-firmware-string-version".equals(curAttr) && vlen > 0) {
                firmware = new String(ipp, voff, vlen, StandardCharsets.UTF_8).trim();
            } else if ("printer-uuid".equals(curAttr) && vlen > 0) {
                String u = new String(ipp, voff, vlen, StandardCharsets.UTF_8).trim().toLowerCase(Locale.US);
                if (u.startsWith("urn:uuid:")) u = u.substring("urn:uuid:".length());
                if (!u.isEmpty()) uuid = u;
            } else if ("media-ready".equals(curAttr) && (tag == 0x44 || tag == 0x42) && vlen > 0) {
                if (mediaReady == null) {
                    mediaReady = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                }
            } else if ("printer-input-tray".equals(curAttr) && tag == 0x30 && vlen > 0) {
                if (inputTray == null) {
                    inputTray = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                }
            } else if ("printer-state-reasons".equals(curAttr) && tag == 0x44 && vlen > 0) {
                String rawReason = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                appendErrUnique(reasonsSb, rawReason);
                String reason = rawReason.toLowerCase(Locale.US);
                if ("none".equals(reason) || reason.endsWith("-report")
                        || "paused".equals(reason)
                        || "moving-to-paused".equals(reason)
                        || "connecting-to-device".equals(reason)) {
                    continue;
                }
                if (reason.contains("media-empty") || reason.contains("media-needed")
                        || reason.contains("input-tray-missing")) {
                    mediaEmpty = true;
                    appendErrUnique(errSb, "No media loaded");
                } else if (reason.contains("cover-open") || reason.contains("door-open")
                        || reason.contains("interlock-open")) {
                    appendErrUnique(errSb, "Cover open");
                } else if (reason.contains("cutter")) {
                    appendErrUnique(errSb, "Tape cutter jam");
                } else if (reason.contains("jam")) {
                    appendErrUnique(errSb, "Media / cutter jam");
                } else if (reason.contains("wrong-media") || reason.contains("media-type")
                        || reason.contains("media-size") || reason.contains("media-change")) {
                    appendErrUnique(errSb, "Wrong media loaded");
                } else if (reason.contains("cool") || reason.contains("over-temp")
                        || reason.contains("overheat") || reason.contains("thermistor")) {
                    appendErrUnique(errSb, "Cooling down");
                } else if (reason.contains("spool-area-full") || reason.contains("buffer")) {
                    appendErrUnique(errSb, "Buffer full");
                } else if (reason.contains("offline") || reason.contains("shutdown")) {
                    appendErrUnique(errSb, "Printer offline");
                } else if (reason.contains("error")) {
                    appendErrUnique(errSb, "Printer error");
                }
            }
        }

        if (!hasAnyAttr) return null;
        if (xDimMm <= 0 && inputTray != null) {
            Matcher mx = PAT_IPP_MEDIAXFEED.matcher(inputTray);
            if (mx.find()) {
                int rawX = Integer.parseInt(mx.group(1));
                if (rawX > 0) xDimMm = rawX >= 1000 ? Math.round(rawX / 100.0f) : rawX;
            }
            Matcher my = PAT_IPP_MEDIAFEED.matcher(inputTray);
            if (my.find()) {
                int rawY = Integer.parseInt(my.group(1));
                if (rawY > 0) yDimMm = rawY >= 1000 ? Math.round(rawY / 100.0f) : rawY;
            }
        }
        String err = errSb.length() == 0 ? null : errSb.toString();
        String reasons = reasonsSb.length() == 0 ? null : reasonsSb.toString();
        // Brother QL IPP temporarily sets printer-state=5 (stopped) with reasons="none" while
        // Raw TCP :9100 owns the print engine; genuine IPP errors always include an error reason token.
        if (printerState == 5 && err == null) {
            String rl = reasons != null ? reasons.toLowerCase(Locale.US) : "";
            printerState = (rl.isEmpty() || "none".equals(rl) || rl.contains("moving-to-paused")) ? 4 : 3;
        }
        int ippIssue = classifyIssue(true, err, printerState, reasons, false).code;

        if (mediaEmpty || (xDimMm <= 0 && (mediaReady == null || mediaReady.isEmpty()))) {
            int emptyIssue = (printerState == 4 && !mediaEmpty && err == null)
                    ? ISSUE_PRINTING
                    : (ippIssue != ISSUE_NONE ? ippIssue : ISSUE_NO_MEDIA);
            return new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "IPP",
                    printerState, reasons, queuedJobs, acceptingJobs, upTimeSec, firmware, uuid, -1L,
                    false, emptyIssue);
        }

        boolean isContinuous = "roll".equalsIgnoreCase(ippMediaType)
                || (ippMediaType != null && ippMediaType.toLowerCase(Locale.US).contains("continuous"))
                || yIsRange
                || (mediaReady != null && mediaReady.toLowerCase(Locale.US).startsWith("roll_"));

        if (isContinuous) {
            int w = xDimMm;
            if (w <= 0 && mediaReady != null) {
                Matcher m = PAT_FIRST_INT.matcher(mediaReady);
                if (m.find()) w = Integer.parseInt(m.group(1));
            }
            int rollMm = matchRollWidth(w);
            boolean twoColor = rollMm == 62 && (containsRedHint(mediaReady) || containsRedHint(ippMediaType));
            return new DetectedMedia(0x0A, false, w, 0, rollMm, null, err, model, "IPP",
                    printerState, reasons, queuedJobs, acceptingJobs, upTimeSec, firmware, uuid, -1L, twoColor);
        }

        int w = xDimMm;
        int h = yDimMm;
        if ((w <= 0 || h <= 0) && mediaReady != null) {
            Matcher m = PAT_DIMS_X.matcher(mediaReady);
            if (m.find()) {
                w = Integer.parseInt(m.group(1));
                h = Integer.parseInt(m.group(2));
            }
        }
        DieCutSpec spec = matchDieCutAnyOrder(w, h);
        int outW = spec != null ? spec.tapeMm : w;
        int outH = spec != null ? spec.lenMm : h;
        return new DetectedMedia(0x0B, true, outW, outH, -1, spec, err, model, "IPP",
                printerState, reasons, queuedJobs, acceptingJobs, upTimeSec, firmware, uuid, -1L);
    }

    /** Parses the Brother embedded web server root HTML into {@link DetectedMedia}, or null. */
    public static DetectedMedia parseHttpStatus(String html) {
        if (html == null || html.isEmpty()) return null;

        String model = null;
        Matcher tm = PAT_HTML_TITLE.matcher(html);
        if (tm.find()) {
            model = matchModel(cleanHtmlText(tm.group(1)));
        }

        StringBuilder errSb = new StringBuilder();
        boolean mediaEmpty = false;
        boolean httpPrinting = false;
        String mediaTypeText = null;

        Matcher dm = PAT_HTML_DT_DD.matcher(html);
        while (dm.find()) {
            String k = cleanHtmlText(dm.group(1)).toLowerCase(Locale.US);
            String v = cleanHtmlText(dm.group(2));
            String vl = v.toLowerCase(Locale.US);
            if (k.contains("device status") || k.contains("gerätestatus") || k.contains("estado")) {
                if (vl.contains("cover") || vl.contains("abdeckung") || vl.contains("tapa")) {
                    appendErrUnique(errSb, "Cover open");
                } else if (vl.contains("cool") || vl.contains("kühl") || vl.contains("overheat")) {
                    appendErrUnique(errSb, "Cooling down");
                } else if (vl.contains("cutter") || vl.contains("messer")) {
                    appendErrUnique(errSb, "Tape cutter jam");
                } else if (vl.contains("jam") || vl.contains("stau") || vl.contains("atasco")) {
                    appendErrUnique(errSb, "Media / cutter jam");
                } else if (vl.contains("feed")) {
                    appendErrUnique(errSb, "Media cannot be fed");
                } else if (vl.contains("wrong") || vl.contains("replace")) {
                    appendErrUnique(errSb, "Wrong media loaded");
                } else if (vl.contains("error") || vl.contains("fehler") || vl.contains("ошибк")) {
                    appendErrUnique(errSb, "Printer error");
                } else if (vl.contains("printing") || vl.contains("receiving") || vl.contains("busy")
                        || vl.contains("processing") || vl.contains("druckt")
                        || vl.contains("imprimiendo") || vl.contains("drukowanie")
                        || vl.contains("печать")) {
                    httpPrinting = true;
                }
            } else if (k.contains("media status")) {
                if (vl.contains("empty") && !vl.contains("not empty")) {
                    mediaEmpty = true;
                    appendErrUnique(errSb, "No media loaded");
                }
            } else if (k.contains("media type")) {
                mediaTypeText = v;
            }
        }
        // Language-independent Brother EWS CSS status class fallback
        if (errSb.length() == 0 && html.contains("moniError")) {
            appendErrUnique(errSb, "Printer error");
        }

        String err = errSb.length() == 0 ? null : errSb.toString();
        int httpState = err != null ? 5 : (httpPrinting ? 4 : 3);
        if (mediaEmpty) {
            return new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "HTTP",
                    httpState, null, -1, null, -1, null, null, -1L, false);
        }
        if (mediaTypeText != null) {
            Matcher dc = PAT_MM_DIMS.matcher(mediaTypeText);
            if (dc.find()) {
                int w = Integer.parseInt(dc.group(1));
                int h = Integer.parseInt(dc.group(2));
                DieCutSpec spec = matchDieCutAnyOrder(w, h);
                return new DetectedMedia(0x0B, true,
                        spec != null ? spec.tapeMm : w,
                        spec != null ? spec.lenMm : h,
                        -1, spec, err, model, "HTTP",
                        httpState, null, -1, null, -1, null, null, -1L, false);
            }
            Matcher rc = PAT_MM_ROLL.matcher(mediaTypeText);
            if (rc.find()) {
                int w = Integer.parseInt(rc.group(1));
                int rollMm = matchRollWidth(w);
                boolean twoColor = rollMm == 62 && containsRedHint(mediaTypeText);
                return new DetectedMedia(0x0A, false, w, 0, rollMm, null, err, model, "HTTP",
                        httpState, null, -1, null, -1, null, null, -1L, twoColor);
            }
        }
        return err != null ? new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "HTTP",
                httpState, null, -1, null, -1, null, null, -1L, false) : null;
    }

    private static String cleanHtmlText(String s) {
        String noTags = PAT_HTML_TAG.matcher(s).replaceAll("");
        String unescaped = noTags.replace("&#32;", " ").replace("&nbsp;", " ");
        return PAT_WHITESPACE.matcher(unescaped).replaceAll(" ").trim();
    }

    private static void appendErrUnique(StringBuilder sb, String msg) {
        if (sb.indexOf(msg) < 0) appendErr(sb, msg);
    }

    private static boolean containsRedHint(String s) {
        if (s == null || s.isEmpty()) return false;
        String l = s.toLowerCase(Locale.US);
        return l.contains("red") || l.contains("2-color") || l.contains("two-color") || l.contains("dk-22251");
    }

    // ------------------------------------------------------------------ //
    // Canonical Brother QL Hardware LED & Issue Classifier (pure Java)
    // ------------------------------------------------------------------ //

    public static final int LED_GREEN = 0;
    public static final int LED_ORANGE = 1;
    public static final int LED_RED = 2;
    public static final int LED_BLUE = 3;

    public static final int BLINK_STEADY = 0;
    public static final int BLINK_SLOW = 1; // ~1000 ms smooth pulse (size mismatch / feed / cooling / printing)
    public static final int BLINK_FAST = 2; // ~300 ms rapid blink (fan / hardware fault)

    public static final int ISSUE_NONE = 0;
    public static final int ISSUE_PRINTING = 1;
    public static final int ISSUE_SCANNING = 2;
    public static final int ISSUE_COVER_OPEN = 3;
    public static final int ISSUE_COOLING = 4;
    public static final int ISSUE_OFFLINE = 5;
    public static final int ISSUE_SIZE_MISMATCH = 6;
    public static final int ISSUE_NO_MEDIA = 7;
    public static final int ISSUE_END_OF_MEDIA = 8;
    public static final int ISSUE_FEED_ERROR = 9;
    public static final int ISSUE_CUTTER_JAM = 10;
    public static final int ISSUE_PAPER_JAM = 11;
    public static final int ISSUE_COMM_BUFFER = 12;
    public static final int ISSUE_PRINTER_ERROR = 13;
    public static final int ISSUE_SYSTEM_FAULT = 14;

    /** Maps a printer state / error to its physical Brother QL LED color, blink cadence, and issue code. */
    public static final class IssueInfo {
        public final int code;
        public final int ledColor;
        public final int blinkMode;

        public IssueInfo(int code, int ledColor, int blinkMode) {
            this.code = code;
            this.ledColor = ledColor;
            this.blinkMode = blinkMode;
        }

        public boolean isErrorOrWarning() {
            return code != ISSUE_NONE && code != ISSUE_PRINTING && code != ISSUE_SCANNING;
        }
    }

    /** Maps a typed {@code ISSUE_*} code directly to its physical Brother QL LED color and blink cadence. */
    public static IssueInfo issueForCode(int code) {
        switch (code) {
            case ISSUE_PRINTING: return new IssueInfo(ISSUE_PRINTING, LED_GREEN, BLINK_SLOW);
            case ISSUE_SCANNING: return new IssueInfo(ISSUE_SCANNING, LED_BLUE, BLINK_SLOW);
            case ISSUE_COVER_OPEN: return new IssueInfo(ISSUE_COVER_OPEN, LED_ORANGE, BLINK_STEADY);
            case ISSUE_COOLING: return new IssueInfo(ISSUE_COOLING, LED_ORANGE, BLINK_SLOW);
            case ISSUE_OFFLINE: return new IssueInfo(ISSUE_OFFLINE, LED_ORANGE, BLINK_STEADY);
            case ISSUE_SIZE_MISMATCH: return new IssueInfo(ISSUE_SIZE_MISMATCH, LED_RED, BLINK_SLOW);
            case ISSUE_NO_MEDIA: return new IssueInfo(ISSUE_NO_MEDIA, LED_RED, BLINK_SLOW);
            case ISSUE_END_OF_MEDIA: return new IssueInfo(ISSUE_END_OF_MEDIA, LED_RED, BLINK_SLOW);
            case ISSUE_FEED_ERROR: return new IssueInfo(ISSUE_FEED_ERROR, LED_RED, BLINK_SLOW);
            case ISSUE_CUTTER_JAM: return new IssueInfo(ISSUE_CUTTER_JAM, LED_RED, BLINK_SLOW);
            case ISSUE_PAPER_JAM: return new IssueInfo(ISSUE_PAPER_JAM, LED_RED, BLINK_SLOW);
            case ISSUE_COMM_BUFFER: return new IssueInfo(ISSUE_COMM_BUFFER, LED_RED, BLINK_SLOW);
            case ISSUE_SYSTEM_FAULT: return new IssueInfo(ISSUE_SYSTEM_FAULT, LED_RED, BLINK_FAST);
            case ISSUE_PRINTER_ERROR: return new IssueInfo(ISSUE_PRINTER_ERROR, LED_RED, BLINK_SLOW);
            case ISSUE_NONE:
            default: return new IssueInfo(ISSUE_NONE, LED_GREEN, BLINK_STEADY);
        }
    }

    /** Classifies live printer telemetry using typed {@code issueCode} first, with raw string fallback. */
    public static IssueInfo classifyIssue(boolean online, int issueCode, String rawErr,
                                          int printerState, String stateReasons,
                                          boolean mediaMismatch) {
        if (!online) return issueForCode(ISSUE_OFFLINE);
        if (issueCode != ISSUE_NONE && issueCode != ISSUE_PRINTING) {
            return issueForCode(issueCode);
        }
        if (mediaMismatch) return issueForCode(ISSUE_SIZE_MISMATCH);
        if (issueCode == ISSUE_PRINTING) return issueForCode(ISSUE_PRINTING);
        return classifyIssue(true, rawErr, printerState, stateReasons, false);
    }

    /** Classifies live printer telemetry into the matching physical Brother QL LED indicator and issue code. */
    public static IssueInfo classifyIssue(boolean online, String rawErr, int printerState,
                                          String stateReasons, boolean mediaMismatch) {
        String errL = rawErr != null ? rawErr.toLowerCase(Locale.US) : "";
        String rsnL = stateReasons != null ? stateReasons.toLowerCase(Locale.US) : "";

        if (!online || errL.contains("offline") || errL.contains("unreachable")
                || errL.contains("turned off")) {
            return new IssueInfo(ISSUE_OFFLINE, LED_ORANGE, BLINK_STEADY);
        }
        if (errL.contains("cover") || rsnL.contains("cover-open") || rsnL.contains("door-open")) {
            return new IssueInfo(ISSUE_COVER_OPEN, LED_ORANGE, BLINK_STEADY);
        }
        if (errL.contains("cool") || errL.contains("overheat") || errL.contains("too hot")
                || rsnL.contains("cool") || rsnL.contains("over-temp")) {
            return new IssueInfo(ISSUE_COOLING, LED_ORANGE, BLINK_SLOW);
        }
        if (errL.contains("fan error") || errL.contains("high-voltage")) {
            return new IssueInfo(ISSUE_SYSTEM_FAULT, LED_RED, BLINK_FAST);
        }
        if (errL.contains("cutter") || rsnL.contains("cutter")) {
            return new IssueInfo(ISSUE_CUTTER_JAM, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("jam") || rsnL.contains("jam")) {
            return new IssueInfo(ISSUE_PAPER_JAM, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("cannot be fed") || errL.contains("cannot feed") || errL.contains("feed error")) {
            return new IssueInfo(ISSUE_FEED_ERROR, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("end of media")) {
            return new IssueInfo(ISSUE_END_OF_MEDIA, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("no media") || errL.contains("empty")
                || rsnL.contains("media-empty") || rsnL.contains("media-needed")) {
            return new IssueInfo(ISSUE_NO_MEDIA, LED_RED, BLINK_SLOW);
        }
        if (mediaMismatch || errL.contains("wrong media") || errL.contains("replace media")
                || errL.contains("unsupported") || rsnL.contains("wrong-media")) {
            return new IssueInfo(ISSUE_SIZE_MISMATCH, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("buffer") || errL.contains("communication") || errL.contains("transmission")
                || rsnL.contains("spool-area-full")) {
            return new IssueInfo(ISSUE_COMM_BUFFER, LED_RED, BLINK_SLOW);
        }
        if (errL.equals("printer busy") || (errL.isEmpty() && printerState == 4)) {
            return new IssueInfo(ISSUE_PRINTING, LED_GREEN, BLINK_SLOW);
        }
        if (!errL.isEmpty() || printerState == 5 || rsnL.contains("error")) {
            return new IssueInfo(ISSUE_PRINTER_ERROR, LED_RED, BLINK_SLOW);
        }
        return new IssueInfo(ISSUE_NONE, LED_GREEN, BLINK_STEADY);
    }

    /** Resolved 300-dpi print head and printable-area geometry for a model + media combination. */
    public static final class TargetGeometry {
        public final int devicePx;
        public final int printablePx;
        public final int rightMargin;
        public final int fixedRows;
        public final boolean dieCut;
        public final int rollMm;
        public final DieCutSpec spec;

        TargetGeometry(int devicePx, int printablePx, int rightMargin, int fixedRows,
                       boolean dieCut, int rollMm, DieCutSpec spec) {
            this.devicePx = devicePx;
            this.printablePx = printablePx;
            this.rightMargin = rightMargin;
            this.fixedRows = fixedRows;
            this.dieCut = dieCut;
            this.rollMm = rollMm;
            this.spec = spec;
        }
    }

    /** Resolves device width, printable pixels, right margin, and fixed rows in one place. */
    public static TargetGeometry resolveGeometry(String model, boolean dieCut,
                                                 DieCutSpec spec, int rollMm) {
        int[] mp = modelParams(model);
        int devicePx = mp[0] * 8;
        int[] roll = rollParams(rollMm);
        DieCutSpec effSpec = dieCut ? (spec != null ? spec : lookupDieCut(null)) : null;
        int printablePx = dieCut ? effSpec.printablePx : roll[1];
        int rightMargin = dieCut ? effSpec.rightMargin(mp[1]) : (roll[2] + mp[1]);
        printablePx = Math.min(printablePx, Math.max(8, devicePx - rightMargin));
        int fixedRows = dieCut ? effSpec.rows : 0;
        return new TargetGeometry(devicePx, printablePx, rightMargin, fixedRows,
                dieCut, rollMm, effSpec);
    }

    // ------------------------------------------------------------------ //
    // Cut modes, adaptive halftoning, 2-color & WYSIWYG unpack (pure Java)
    // ------------------------------------------------------------------ //

    public static final int CUT_EACH = 0;
    public static final int CUT_END = 1;
    public static final int CUT_NONE = 2;

    public static final int HALFTONE_AUTO = 0;   // Smart region B/W + photo dither
    public static final int HALFTONE_SHARP = 1;  // Crisp binary threshold everywhere
    public static final int HALFTONE_DITHER = 2; // Full photo error-diffusion everywhere

    public static final int FIT_BOTH = 0;    // Fit inside both width & height (keep aspect, no crop)
    public static final int FIT_WIDTH = 1;   // Fill width proportionally (center-crop top/bottom)
    public static final int FIT_HEIGHT = 2;  // Fill height proportionally (center-crop left/right)
    public static final int FIT_STRETCH = 3; // Stretch X & Y independently to fill 100% of width & height

    /** Returns {scaleX, scaleY} in post-rotation label coordinates for a fixed-size target. */
    public static float[] computeFixedFitScales(float wDim, float hDim,
                                                int printablePx, int targetRows, int fitMode) {
        float sx = printablePx / Math.max(1f, wDim);
        float sy = targetRows / Math.max(1f, hDim);
        switch (fitMode) {
            case FIT_WIDTH:
                return new float[]{sx, sx};
            case FIT_HEIGHT:
                return new float[]{sy, sy};
            case FIT_STRETCH:
                return new float[]{sx, sy};
            case FIT_BOTH:
            default:
                float m = Math.min(sx, sy);
                return new float[]{m, m};
        }
    }

    private static final byte TILE_BG = 0;
    private static final byte TILE_SHARP = 1;
    private static final byte TILE_PHOTO = 2;

    /**
     * Automatically stretches dim camera-photo paper backgrounds (gray paper ~150..244)
     * to pure white (255) and dark ink to pure black (0), while leaving clean digital
     * documents and continuous grayscale gradients untouched.
     */
    public static int[] autoLevelPaper(int[] lum, int w, int h) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int total = w * h;
        int[] out = new int[total];
        int[] hist = new int[256];
        int step = total > 4096 ? 2 : 1;
        long samples = 0;
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int v = lum[row + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                hist[v]++;
                samples++;
            }
        }
        if (samples == 0) {
            System.arraycopy(lum, 0, out, 0, total);
            return out;
        }
        int p02 = percentileFromHist(hist, samples, 2);
        int p88 = percentileFromHist(hist, samples, 88);
        int p90 = percentileFromHist(hist, samples, 90);
        int p95 = percentileFromHist(hist, samples, 95);

        if (p90 >= 245) {
            // Already clean digital white: only snap near-white (>= 250) to pure 255
            for (int i = 0; i < total; i++) {
                int v = lum[i];
                if (v >= 250) out[i] = 255;
                else if (v < 0) out[i] = 0;
                else out[i] = v;
            }
            return out;
        }

        // Detect strong uneven camera shadow across a sharp document/barcode label -> Sauvola local normalization
        if (w >= 96 && h >= 96 && p90 < 238 && hasUnevenDocumentShadow(lum, w, h)) {
            return normalizeShadowSauvola(lum, w, h);
        }

        // Verify a strong paper-background mode exists (prevents false-stretching smooth gradients)
        int lo = Math.max(0, p90 - 28);
        int hi = Math.min(255, p95 + 10);
        long paperCluster = 0;
        for (int v = lo; v <= hi; v++) paperCluster += hist[v];

        if (p90 >= 150 && (p90 - p02) >= 65 && p02 <= 110 && paperCluster * 100L >= samples * 35L) {
            int whitePt = Math.max(150, p88 - 6);
            int blackPt = Math.min(45, p02 + 8);
            int span = Math.max(1, whitePt - blackPt);
            for (int i = 0; i < total; i++) {
                int v = lum[i];
                if (v <= blackPt) out[i] = 0;
                else if (v >= whitePt) out[i] = 255;
                else out[i] = ((v - blackPt) * 255) / span;
            }
            return out;
        }

        for (int i = 0; i < total; i++) {
            int v = lum[i];
            out[i] = v < 0 ? 0 : (v > 255 ? 255 : v);
        }
        return out;
    }

    /**
     * Returns true when a document/barcode page exhibits strong uneven camera illumination
     * (e.g. a phone shadow across half of a shipping label: regional paper p85 delta >= 42
     * alongside sharp high-contrast ink edges in >= 4 cells of a 4x4 grid).
     */
    private static boolean hasUnevenDocumentShadow(int[] lum, int w, int h) {
        int minP85 = 255;
        int maxP85 = 0;
        int sharpCells = 0;
        int[] cHist = new int[256];
        for (int gy = 0; gy < 4; gy++) {
            int y0 = (gy * h) / 4;
            int y1 = ((gy + 1) * h) / 4;
            for (int gx = 0; gx < 4; gx++) {
                int x0 = (gx * w) / 4;
                int x1 = ((gx + 1) * w) / 4;
                java.util.Arrays.fill(cHist, 0);
                long cnt = 0;
                int edges = 0;
                int step = Math.max(1, Math.min(x1 - x0, y1 - y0) / 36);
                for (int y = y0; y < y1; y += step) {
                    int row = y * w;
                    for (int x = x0; x < x1; x += step) {
                        int v = lum[row + x];
                        if (v < 0) v = 0;
                        else if (v > 255) v = 255;
                        cHist[v]++;
                        cnt++;
                        if (x + 1 < x1) {
                            int d = v - lum[row + x + 1];
                            if (d >= 48 || d <= -48) edges++;
                        }
                    }
                }
                if (cnt == 0) continue;
                int cp85 = percentileFromHist(cHist, cnt, 85);
                if (cp85 < minP85) minP85 = cp85;
                if (cp85 > maxP85) maxP85 = cp85;
                if (edges >= 20) sharpCells++;
            }
        }
        return (maxP85 - minP85) >= 42 && minP85 <= 165 && maxP85 >= 175 && sharpCells >= 4;
    }

    /**
     * O(w*h) 64-bit Integral-Image Sauvola local adaptive illumination normalizer (31x31+ window,
     * k=0.20, R=128): lifts deep camera shadows on photographed labels to pure 255 white while
     * keeping narrow 1D/2D barcode bars crisp dark ink.
     */
    public static int[] normalizeShadowSauvola(int[] lum, int w, int h) {
        int total = w * h;
        int[] out = new int[total];
        if (lum == null || w <= 0 || h <= 0 || lum.length < total) return out;
        int r = Math.max(15, Math.min(48, Math.min(w, h) / 24));
        int ringRows = 2 * r + 3;
        long[][] sumRing = new long[ringRows][w + 1];
        long[][] sqRing = new long[ringRows][w + 1];
        int built = 0;
        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - r);
            int y1 = Math.min(h - 1, y + r);
            while (built <= y1) {
                long[] prevS = sumRing[built % ringRows];
                long[] curS = sumRing[(built + 1) % ringRows];
                long[] prevSq = sqRing[built % ringRows];
                long[] curSq = sqRing[(built + 1) % ringRows];
                curS[0] = 0L;
                curSq[0] = 0L;
                long rowS = 0L;
                long rowSq = 0L;
                int bOff = built * w;
                for (int x = 0; x < w; x++) {
                    int v = lum[bOff + x];
                    if (v < 0) v = 0;
                    else if (v > 255) v = 255;
                    rowS += v;
                    rowSq += (long) v * v;
                    curS[x + 1] = prevS[x + 1] + rowS;
                    curSq[x + 1] = prevSq[x + 1] + rowSq;
                }
                built++;
            }
            long[] topS = sumRing[y0 % ringRows];
            long[] botS = sumRing[(y1 + 1) % ringRows];
            long[] topSq = sqRing[y0 % ringRows];
            long[] botSq = sqRing[(y1 + 1) % ringRows];
            int srcRow = y * w;
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - r);
                int x1 = Math.min(w - 1, x + r);
                int cnt = (x1 - x0 + 1) * (y1 - y0 + 1);
                long bSum = botS[x1 + 1] - topS[x1 + 1] - botS[x0] + topS[x0];
                long bSq = botSq[x1 + 1] - topSq[x1 + 1] - botSq[x0] + topSq[x0];
                double mean = bSum / (double) cnt;
                double var = (bSq / (double) cnt) - mean * mean;
                double std = var > 0.0 ? Math.sqrt(var) : 0.0;
                double thr = mean * (1.0 + 0.20 * (std / 128.0 - 1.0));
                int v = lum[srcRow + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                if (v > thr + 6.0) {
                    out[srcRow + x] = 255;
                } else {
                    int mapped = (int) Math.round((v / Math.max(1.0, thr)) * 90.0);
                    out[srcRow + x] = mapped < 0 ? 0 : (mapped > 135 ? 135 : mapped);
                }
            }
        }
        return out;
    }

    /**
     * Neural-guided label restoration pipeline:
     *   1. Illumination recovery: runs local Sauvola shadow/glare normalization when QLN4 flags
     *      uneven camera lighting ({@code illuminationNeed >= 0.55}) on non-white paper, else
     *      standard {@link #autoLevelPaper}.
     *   2. Halo-free morphological-clamped unsharp mask: when QLN4 flags optical/upscale blur
     *      ({@code sharpenNeed >= 0.42}) on non-photo labels, crispens barcode bars & text strokes
     *      while clamping strictly to the local 3x3 [min, max] so white quiet zones stay 255.
     */
    public static int[] restoreLabelLuminance(int[] lum, int w, int h,
                                              float illuminationNeed, float sharpenNeed) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) return lum;
        int total = w * h;
        int rawP90 = 255;
        boolean crispDigitalPdf = false;
        if (illuminationNeed >= 0.55f || sharpenNeed >= 0.42f) {
            int[] hist = new int[256];
            int step = Math.max(1, total / 4096);
            long cnt = 0;
            long bimodalCnt = 0;
            long inkCnt = 0;
            long midGrayCnt = 0;
            for (int i = 0; i < total; i += step) {
                int v = lum[i];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                hist[v]++;
                cnt++;
                if (v <= 28 || v >= 245) bimodalCnt++;
                if (v < 245) {
                    inkCnt++;
                    if (v >= 35 && v <= 220) midGrayCnt++;
                }
            }
            rawP90 = percentileFromHist(hist, cnt, 90);
            crispDigitalPdf = (rawP90 >= 248)
                    && (bimodalCnt * 100L >= cnt * 82L)
                    && (inkCnt == 0 || midGrayCnt * 100L < inkCnt * 22L);
        }
        if (crispDigitalPdf) {
            return autoLevelPaper(lum, w, h);
        }

        int[] work;
        if (w >= 96 && h >= 96 && illuminationNeed >= 0.50f) {
            work = normalizeShadowSauvola(lum, w, h);
        } else {
            work = autoLevelPaper(lum, w, h);
        }

        if (sharpenNeed >= 0.42f && w >= 64 && h >= 64 && !isPredominantlyPhoto(work, w, h)) {
            int gain = Math.round(Math.min(1.0f, sharpenNeed) * 140f);
            int[] sharp = new int[total];
            System.arraycopy(work, 0, sharp, 0, w);
            System.arraycopy(work, (h - 1) * w, sharp, (h - 1) * w, w);
            for (int y = 1; y < h - 1; y++) {
                int r = y * w;
                sharp[r] = work[r];
                sharp[r + w - 1] = work[r + w - 1];
                for (int x = 1; x < w - 1; x++) {
                    int idx = r + x;
                    int v = work[idx];
                    int vL = work[idx - 1], vR = work[idx + 1];
                    int vU = work[idx - w], vD = work[idx + w];
                    int mn = v, mx = v;
                    if (vL < mn) mn = vL; else if (vL > mx) mx = vL;
                    if (vR < mn) mn = vR; else if (vR > mx) mx = vR;
                    if (vU < mn) mn = vU; else if (vU > mx) mx = vU;
                    if (vD < mn) mn = vD; else if (vD > mx) mx = vD;
                    int s = v + ((4 * v - vL - vR - vU - vD) * gain) / 128;
                    if (s < mn) s = mn;
                    else if (s > mx) s = mx;
                    sharp[idx] = s;
                }
            }
            return sharp;
        }
        return work;
    }

    private static int percentileFromHist(int[] hist, long total, int pct) {
        long target = (total * pct + 99L) / 100L;
        if (target < 1) target = 1;
        long acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= target) return i;
        }
        return 255;
    }

    private static byte[] classifyAdaptiveTiles(int[] work, int w, int h) {
        int tw = (w + 15) >> 4;
        int th = (h + 15) >> 4;
        byte[] rawClass = new byte[tw * th];
        short[] edgeCount = new short[tw * th];
        short[] shadedCount = new short[tw * th];

        for (int ty = 0; ty < th; ty++) {
            int y0 = ty << 4;
            int y1 = Math.min(h, y0 + 16);
            for (int tx = 0; tx < tw; tx++) {
                int x0 = tx << 4;
                int x1 = Math.min(w, x0 + 16);
                int tileCount = (y1 - y0) * (x1 - x0);
                int minV = 255;
                int maxV = 0;
                int nonWhite = 0;
                int mid = 0;
                int shaded = 0;
                int wht = 0;
                int sharpEdges = 0;
                int smoothSteps = 0;

                for (int y = y0; y < y1; y++) {
                    int row = y * w;
                    int nextRow = (y + 1 < y1) ? (row + w) : -1;
                    for (int x = x0; x < x1; x++) {
                        int v = work[row + x];
                        if (v < minV) minV = v;
                        if (v > maxV) maxV = v;
                        if (v >= 236) wht++;
                        if (v >= 13 && v <= 224) shaded++;
                        if (v < 242) {
                            nonWhite++;
                            if (v >= 24 && v <= 232) mid++;
                        }
                        if (x + 1 < x1) {
                            int vr = work[row + x + 1];
                            int d = v >= vr ? (v - vr) : (vr - v);
                            if (d >= 55) sharpEdges++;
                            else if (d >= 1 && d <= 32 && (v < 242 || vr < 242)) smoothSteps++;
                        }
                        if (nextRow >= 0) {
                            int vd = work[nextRow + x];
                            int d = v >= vd ? (v - vd) : (vd - v);
                            if (d >= 55) sharpEdges++;
                            else if (d >= 1 && d <= 32 && (v < 242 || vd < 242)) smoothSteps++;
                        }
                    }
                }

                int idx = ty * tw + tx;
                edgeCount[idx] = (short) Math.min(Short.MAX_VALUE, sharpEdges);
                shadedCount[idx] = (short) shaded;
                boolean hasShadedBg = (nonWhite >= 32 && mid * 100 >= nonWhite * 45)
                        || (shaded * 100 >= tileCount * 35 && wht * 100 < tileCount * 55);
                if (nonWhite == 0 || ((maxV - minV) < 18 && minV >= 235)) {
                    rawClass[idx] = TILE_BG;
                } else if (hasShadedBg) {
                    rawClass[idx] = TILE_PHOTO;
                } else if (sharpEdges >= 6 && mid * 100 <= nonWhite * 42) {
                    rawClass[idx] = TILE_SHARP;
                } else if ((smoothSteps >= 20 && sharpEdges * 2 <= smoothSteps)
                        || (nonWhite >= 16 && (maxV - minV) <= 45 && maxV > 12 && sharpEdges <= 3)) {
                    rawClass[idx] = TILE_PHOTO;
                } else {
                    rawClass[idx] = TILE_SHARP;
                }
            }
        }

        // Spatial neighborhood cleanup: remove isolated speckles & protect dense barcode/text halos
        byte[] tileClass = new byte[tw * th];
        for (int ty = 0; ty < th; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                int idx = ty * tw + tx;
                byte raw = rawClass[idx];
                if (raw == TILE_BG) {
                    tileClass[idx] = TILE_BG;
                    continue;
                }
                int pNbr = 0;
                int maxSharpNbr = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = ty + dy;
                    if (ny < 0 || ny >= th) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = tx + dx;
                        if (nx < 0 || nx >= tw) continue;
                        int nIdx = ny * tw + nx;
                        if (rawClass[nIdx] == TILE_PHOTO) pNbr++;
                        if (rawClass[nIdx] == TILE_SHARP && edgeCount[nIdx] > maxSharpNbr) {
                            maxSharpNbr = edgeCount[nIdx];
                        }
                    }
                }
                if (raw == TILE_PHOTO) {
                    if ((pNbr == 0 && tw * th > 4)
                            || (shadedCount[idx] < 48 && maxSharpNbr >= 36 && pNbr <= 3)) {
                        tileClass[idx] = TILE_SHARP;
                    } else {
                        tileClass[idx] = TILE_PHOTO;
                    }
                } else {
                    if ((pNbr >= 5 && edgeCount[idx] < 12) || (pNbr >= 3 && shadedCount[idx] >= 48)) {
                        tileClass[idx] = TILE_PHOTO;
                    } else {
                        tileClass[idx] = TILE_SHARP;
                    }
                }
            }
        }
        return tileClass;
    }

    /**
     * Unified symmetric 3-way halftone mode detector:
     *   - {@link #HALFTONE_DITHER}: predominantly photographic (>= 92% photo tiles with <= 1 bimodal
     *     text tile, or a full-frame continuous-tone photo with rich histogram & <= 3% bimodal text).
     *   - {@link #HALFTONE_SHARP}: predominantly crisp B/W (after paper auto-leveling: >= 93% sharp
     *     tiles with <= 1 clustered photo tile, or a document/barcode page with >= 85% sharp tiles,
     *     zero photo clusters, and bimodal ink distribution).
     *   - {@link #HALFTONE_AUTO}: genuinely mixed content (sharp text/barcodes + embedded photo/logo).
     */
    public static int detectOptimalHalftone(int[] lum, int w, int h) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h || (long) w * h < 256) {
            return HALFTONE_SHARP;
        }
        int tw = (w + 15) >> 4;
        int th = (h + 15) >> 4;

        // 1. Photo check on raw luminance (avoids clipping bright outdoor photo highlights)
        byte[] rawTiles = classifyAdaptiveTiles(lum, w, h);
        int totalTiles = rawTiles.length;
        int rawPhoto = 0, rawSharp = 0, rawBg = 0;
        for (byte t : rawTiles) {
            if (t == TILE_PHOTO) rawPhoto++;
            else if (t == TILE_SHARP) rawSharp++;
            else rawBg++;
        }
        int rawActive = rawPhoto + rawSharp;
        if (rawActive >= 4) {
            boolean[] seenBin = new boolean[256];
            int distinctBins = 0;
            int bimodalTextTiles = 0;
            int highContrastTextTiles = 0;
            for (int ty = 0; ty < th; ty++) {
                int y0 = ty << 4;
                int y1 = Math.min(h, y0 + 16);
                for (int tx = 0; tx < tw; tx++) {
                    int x0 = tx << 4;
                    int x1 = Math.min(w, x0 + 16);
                    int minV = 255, maxV = 0, extreme = 0, count = 0, sharpEdges = 0;
                    for (int y = y0; y < y1; y++) {
                        int row = y * w;
                        int nextRow = (y + 1 < y1) ? (row + w) : -1;
                        for (int x = x0; x < x1; x++) {
                            int v = lum[row + x];
                            if (v < 0) v = 0;
                            else if (v > 255) v = 255;
                            if (!seenBin[v]) {
                                seenBin[v] = true;
                                distinctBins++;
                            }
                            if (v < minV) minV = v;
                            if (v > maxV) maxV = v;
                            if (v <= 35 || v >= 225) extreme++;
                            count++;
                            if (x + 1 < x1) {
                                int vr = lum[row + x + 1];
                                int d = v >= vr ? (v - vr) : (vr - v);
                                if (d >= 55) sharpEdges++;
                            }
                            if (nextRow >= 0) {
                                int vd = lum[nextRow + x];
                                int d = v >= vd ? (v - vd) : (vd - v);
                                if (d >= 55) sharpEdges++;
                            }
                        }
                    }
                    if (count > 0 && minV <= 45 && maxV >= 220 && sharpEdges >= 10
                            && extreme * 100 >= count * 70) {
                        bimodalTextTiles++;
                    }
                    if (count > 0 && (minV <= 55 || maxV >= 230)
                            && (maxV - minV) >= 105 && sharpEdges >= 16) {
                        highContrastTextTiles++;
                    }
                }
            }
            if (rawPhoto * 100 >= rawActive * 92 && bimodalTextTiles <= 1
                    && highContrastTextTiles * 100 <= totalTiles * 5
                    && distinctBins >= 24) {
                return HALFTONE_DITHER;
            }
            if (totalTiles >= 9
                    && rawBg * 100 <= totalTiles * 25
                    && rawActive >= 6
                    && rawPhoto * 100 >= rawActive * 72
                    && bimodalTextTiles * 100 <= totalTiles * 3
                    && highContrastTextTiles * 100 <= totalTiles * 5
                    && distinctBins >= 48) {
                return HALFTONE_DITHER;
            }
        }

        // 2. Symmetric Sharp B/W check on paper-leveled luminance
        int[] leveled = autoLevelPaper(lum, w, h);
        byte[] tiles = classifyAdaptiveTiles(leveled, w, h);
        int photoTiles = 0, sharpTiles = 0, bgTiles = 0;
        for (byte t : tiles) {
            if (t == TILE_PHOTO) photoTiles++;
            else if (t == TILE_SHARP) sharpTiles++;
            else bgTiles++;
        }
        int activeTiles = photoTiles + sharpTiles;
        if (activeTiles == 0) return HALFTONE_SHARP;

        int photoClusterTiles = 0;
        for (int ty = 0; ty < th; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                if (tiles[ty * tw + tx] != TILE_PHOTO) continue;
                int pNbr = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = ty + dy;
                    if (ny < 0 || ny >= th) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = tx + dx;
                        if (nx >= 0 && nx < tw && tiles[ny * tw + nx] == TILE_PHOTO) pNbr++;
                    }
                }
                if (pNbr >= 3) photoClusterTiles++;
            }
        }

        if (sharpTiles * 100 >= activeTiles * 93 && photoClusterTiles <= 1) {
            return HALFTONE_SHARP;
        }
        if (bgTiles * 100 >= totalTiles * 25 && sharpTiles * 100 >= activeTiles * 85
                && photoClusterTiles == 0) {
            long nonWhite = 0, bimodalInk = 0;
            int total = w * h;
            for (int i = 0; i < total; i++) {
                int v = leveled[i];
                if (v < 242) {
                    nonWhite++;
                    if (v <= 55 || v >= 210) bimodalInk++;
                }
            }
            if (nonWhite > 0 && bimodalInk * 100L >= nonWhite * 78L) {
                return HALFTONE_SHARP;
            }
        }

        return HALFTONE_AUTO;
    }

    /** Returns true when {@link #detectOptimalHalftone} selects full {@link #HALFTONE_DITHER}. */
    public static boolean isPredominantlyPhoto(int[] lum, int w, int h) {
        return detectOptimalHalftone(lum, w, h) == HALFTONE_DITHER;
    }

    /** Returns true when {@link #detectOptimalHalftone} selects full {@link #HALFTONE_SHARP}. */
    public static boolean isPredominantlySharp(int[] lum, int w, int h) {
        return detectOptimalHalftone(lum, w, h) == HALFTONE_SHARP;
    }

    /** Immutable, thread-safe photo dithering tuning parameters (gamma, sharpening, auto-contrast). */
    public static final class HalftoneTuning {
        public static final double DEFAULT_GAMMA = 1.55;
        public static final int DEFAULT_SHARPEN_PCT = 25;
        public static final boolean DEFAULT_AUTO_CONTRAST = true;
        public static final HalftoneTuning DEFAULT =
                new HalftoneTuning(DEFAULT_GAMMA, DEFAULT_SHARPEN_PCT, DEFAULT_AUTO_CONTRAST);

        public final double gamma;
        public final int sharpenPct;
        public final boolean autoContrast;
        final int[] gammaLut;

        public HalftoneTuning(double gamma, int sharpenPct, boolean autoContrast) {
            this.gamma = Math.max(0.80, Math.min(2.40, gamma));
            this.sharpenPct = Math.max(0, Math.min(100, sharpenPct));
            this.autoContrast = autoContrast;
            this.gammaLut = new int[256];
            double inv = 1.0 / this.gamma;
            for (int i = 0; i < 256; i++) {
                this.gammaLut[i] = Math.min(255, Math.max(0,
                        (int) Math.round(255.0 * Math.pow(i / 255.0, inv))));
            }
        }
    }

    /**
     * Enhances photo dynamic range for direct thermal printing:
     *   1. Optional percentile auto-contrast stretch (p01..p99 -> 0..255) on low-contrast / dim photos
     *   2. Configurable 4-neighbor unsharp micro-contrast so 300-dpi details stay crisp
     *   3. Configurable thermal dot-gain gamma lift (default 1.55) + gentle user darkness adjustment
     * Only touches photo pixels (all pixels when tileClass == null, else TILE_PHOTO tiles).
     */
    private static void enhancePhotoTone(int[] work, byte[] tileClass, int w, int h,
                                         int thresholdByte, HalftoneTuning tuning) {
        HalftoneTuning cfg = tuning != null ? tuning : HalftoneTuning.DEFAULT;
        int tw = (w + 15) >> 4;
        int[] hist = new int[256];
        int[] fullHist = (tileClass != null) ? new int[256] : null;
        long photoCount = 0;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                int v = work[rowOff + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                if (fullHist != null) fullHist[v]++;
                if (tileClass != null && tileClass[tyRow + (x >> 4)] != TILE_PHOTO) continue;
                hist[v]++;
                photoCount++;
            }
        }
        if (photoCount == 0) return;

        int p01 = percentileFromHist(hist, photoCount, 1);
        int p02 = percentileFromHist(hist, photoCount, 2);
        int p98 = percentileFromHist(hist, photoCount, 98);
        int p99 = percentileFromHist(hist, photoCount, 99);
        boolean fullAlreadyWide = false;
        if (fullHist != null) {
            long totalPx = (long) w * h;
            int fullP02 = percentileFromHist(fullHist, totalPx, 2);
            int fullP98 = percentileFromHist(fullHist, totalPx, 98);
            fullAlreadyWide = (fullP02 <= 25 && fullP98 >= 230);
        }
        boolean doStretch = cfg.autoContrast && !fullAlreadyWide
                && (p98 - p02) >= 24 && (p02 > 10 || p98 < 245);
        int blackPt = doStretch ? Math.max(0, p01) : 0;
        int whitePt = doStretch ? Math.min(255, p99) : 255;
        int span = Math.max(1, whitePt - blackPt);

        // Step 1: linear contrast stretch into a scratch copy for clean 4-neighbor sharpening
        int[] stretched = new int[w * h];
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                int v = work[rowOff + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                if (doStretch && (tileClass == null || tileClass[tyRow + (x >> 4)] == TILE_PHOTO)) {
                    if (v <= blackPt) v = 0;
                    else if (v >= whitePt) v = 255;
                    else v = ((v - blackPt) * 255) / span;
                }
                stretched[rowOff + x] = v;
            }
        }

        // Step 2 & 3: configurable micro-contrast + thermal dot-gain gamma LUT + gentle user darkness offset
        // Default threshold=70% -> thresholdByte=76 -> darknessBias=0
        int darknessBias = (thresholdByte - 76) / 4;
        if (darknessBias < -16) darknessBias = -16;
        else if (darknessBias > 16) darknessBias = 16;

        int sharpPct = cfg.sharpenPct;
        int[] lut = cfg.gammaLut;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                if (tileClass != null && tileClass[tyRow + (x >> 4)] != TILE_PHOTO) continue;
                int v = stretched[rowOff + x];
                if (sharpPct > 0 && x > 0 && x + 1 < w && y > 0 && y + 1 < h) {
                    boolean allPhoto = tileClass == null
                            || (tileClass[tyRow + ((x - 1) >> 4)] == TILE_PHOTO
                            && tileClass[tyRow + ((x + 1) >> 4)] == TILE_PHOTO
                            && tileClass[((y - 1) >> 4) * tw + (x >> 4)] == TILE_PHOTO
                            && tileClass[((y + 1) >> 4) * tw + (x >> 4)] == TILE_PHOTO);
                    if (allPhoto) {
                        int avg4 = (stretched[rowOff + x - 1] + stretched[rowOff + x + 1]
                                + stretched[rowOff - w + x] + stretched[rowOff + w + x]) >> 2;
                        v = v + ((v - avg4) * sharpPct) / 100;
                        if (v < 0) v = 0;
                        else if (v > 255) v = 255;
                    }
                }
                int mapped = lut[v];
                if (mapped > 0 && mapped < 255 && darknessBias != 0) {
                    mapped += darknessBias;
                    if (mapped < 1) mapped = 1;
                    else if (mapped > 254) mapped = 254;
                }
                work[rowOff + x] = mapped;
            }
        }
    }

    /**
     * Computes an O(1)-per-pixel 7x7 local-mean glyph protection mask for TILE_PHOTO pixels:
     *   +1 = crisp pure-white foreground text/icon on dark/colored bubble (or pure-white card paper
     *        bordering an embedded avatar/logo so dither error never bleeds onto white paper)
     *   -1 = crisp pure-black foreground text/icon on light/pastel colored bubble
     *    0 = normal halftoned photo / shaded UI background
     */
    private static byte[] computePhotoGlyphPins(int[] work, byte[] tileClass, int w, int h) {
        byte[] pin = new byte[w * h];
        if (tileClass == null || w <= 0 || h <= 0) return pin;
        final int ringRows = 9;
        long[][] iiRing = new long[ringRows][w + 1];
        int built = 0;
        int tw = (w + 15) >> 4;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int tyRow = (y >> 4) * tw;
            int y0 = Math.max(0, y - 3);
            int y1 = Math.min(h - 1, y + 3);
            while (built <= y1) {
                long[] prev = iiRing[built % ringRows];
                long[] cur = iiRing[(built + 1) % ringRows];
                cur[0] = 0L;
                long rowSum = 0L;
                int bOff = built * w;
                for (int x = 0; x < w; x++) {
                    int v = work[bOff + x];
                    if (v < 0) v = 0;
                    else if (v > 255) v = 255;
                    rowSum += v;
                    cur[x + 1] = prev[x + 1] + rowSum;
                }
                built++;
            }
            int yCount = y1 - y0 + 1;
            long[] top = iiRing[y0 % ringRows];
            long[] bot = iiRing[(y1 + 1) % ringRows];
            for (int x = 0; x < w; x++) {
                if (tileClass[tyRow + (x >> 4)] != TILE_PHOTO) continue;
                int v = work[rowOff + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                int x0 = Math.max(0, x - 3);
                int x1 = Math.min(w - 1, x + 3);
                long sum = bot[x1 + 1] - top[x1 + 1] - bot[x0] + top[x0];
                int avg7 = (int) (sum / (yCount * (x1 - x0 + 1)));
                if ((v >= 170 && (v - avg7) >= 42 && avg7 <= 175) || (v >= 248 && avg7 >= 244)) {
                    pin[rowOff + x] = 1;
                } else if (v <= 72 && (avg7 - v) >= 48 && avg7 >= 115) {
                    pin[rowOff + x] = -1;
                }
            }
        }
        return pin;
    }

    /**
     * 100% error-conserving serpentine Floyd-Steinberg diffusion on a luminance buffer.
     * When tileClass != null, diffuses ONLY into TILE_PHOTO pixels (zero bleed into sharp text/barcodes).
     */
    private static void ditherPhotoSerpentine(int[] work, byte[] tileClass, int w, int h, byte[] out) {
        ditherPhotoSerpentine(work, tileClass, null, w, h, out);
    }

    private static void ditherPhotoSerpentine(int[] work, byte[] tileClass, byte[] glyphPin,
                                              int w, int h, byte[] out) {
        int bpr = w / 8;
        int tw = (w + 15) >> 4;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            int tyRow = (y >> 4) * tw;
            int tyNext = ((y + 1) >> 4) * tw;
            boolean ltr = (y & 1) == 0;
            int xStart = ltr ? 0 : (w - 1);
            int xEnd = ltr ? w : -1;
            int dx = ltr ? 1 : -1;

            for (int x = xStart; x != xEnd; x += dx) {
                if (tileClass != null && tileClass[tyRow + (x >> 4)] != TILE_PHOTO) continue;
                if (glyphPin != null) {
                    byte p = glyphPin[rowOff + x];
                    if (p == 1) continue;
                    if (p == -1) {
                        int fx = w - 1 - x;
                        out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                        continue;
                    }
                }
                int oldVal = work[rowOff + x];
                if (oldVal < 0) oldVal = 0;
                else if (oldVal > 255) oldVal = 255;
                int newVal;
                if (oldVal < 128) {
                    newVal = 0;
                    int fx = w - 1 - x;
                    out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                } else {
                    newVal = 255;
                }
                int err = oldVal - newVal;
                if (err == 0) continue;

                int xFwd = x + dx;
                int xBack = x - dx;
                boolean canFwd = xFwd >= 0 && xFwd < w
                        && (tileClass == null || tileClass[tyRow + (xFwd >> 4)] == TILE_PHOTO)
                        && (glyphPin == null || glyphPin[rowOff + xFwd] == 0);
                boolean hasNext = y + 1 < h;
                boolean canBelowBack = hasNext && xBack >= 0 && xBack < w
                        && (tileClass == null || tileClass[tyNext + (xBack >> 4)] == TILE_PHOTO)
                        && (glyphPin == null || glyphPin[rowOff + w + xBack] == 0);
                boolean canBelow = hasNext
                        && (tileClass == null || tileClass[tyNext + (x >> 4)] == TILE_PHOTO)
                        && (glyphPin == null || glyphPin[rowOff + w + x] == 0);
                boolean canBelowFwd = hasNext && xFwd >= 0 && xFwd < w
                        && (tileClass == null || tileClass[tyNext + (xFwd >> 4)] == TILE_PHOTO)
                        && (glyphPin == null || glyphPin[rowOff + w + xFwd] == 0);

                int wSum = (canFwd ? 7 : 0) + (canBelowBack ? 3 : 0)
                        + (canBelow ? 5 : 0) + (canBelowFwd ? 1 : 0);
                if (wSum == 0) continue;

                if (canFwd) work[rowOff + xFwd] += (err * 7) / wSum;
                if (canBelowBack) work[rowOff + w + xBack] += (err * 3) / wSum;
                if (canBelow) work[rowOff + w + x] += (err * 5) / wSum;
                if (canBelowFwd) work[rowOff + w + xFwd] += err / wSum;
            }
        }
    }

    /** Full-image high-dynamic-range thermal photo dithering with default tuning (gamma 1.55). */
    public static byte[] packPhotoDither(int[] lum, int w, int h, int thresholdByte) {
        return packPhotoDither(lum, w, h, thresholdByte, HalftoneTuning.DEFAULT);
    }

    /** Full-image high-dynamic-range thermal photo dithering with custom {@link HalftoneTuning}. */
    public static byte[] packPhotoDither(int[] lum, int w, int h, int thresholdByte,
                                         HalftoneTuning tuning) {
        if (lum == null || w <= 0 || h <= 0 || (w & 7) != 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int[] work = new int[w * h];
        System.arraycopy(lum, 0, work, 0, w * h);
        enhancePhotoTone(work, null, w, h, thresholdByte, tuning);
        byte[] out = new byte[h * (w / 8)];
        ditherPhotoSerpentine(work, null, w, h, out);
        return out;
    }

    /** Region-adaptive mixed-content thermal halftoning with default tuning. */
    public static byte[] packAdaptive(int[] lum, int w, int h, int thresholdByte) {
        return packAdaptive(lum, w, h, thresholdByte, HalftoneTuning.DEFAULT);
    }

    /**
     * Region-adaptive mixed-content thermal halftoning:
     *   - Auto-levels dim gray-paper camera photos to clean white
     *   - Classifies 16x16 tiles into Background, Sharp (text/barcodes), and Photo/Gradient
     *   - Quantizes Sharp tiles with crisp binary threshold (zero stray dither dots)
     *   - Enhances Photo tiles (auto-contrast + thermal dot-gain gamma) and quantizes with
     *     masked serpentine Floyd-Steinberg error diffusion (full dynamic range, zero cross-bleed)
     */
    public static byte[] packAdaptive(int[] lum, int w, int h, int thresholdByte,
                                      HalftoneTuning tuning) {
        if (lum == null || w <= 0 || h <= 0 || (w & 7) != 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int detected = detectOptimalHalftone(lum, w, h);
        if (detected == HALFTONE_DITHER) {
            return packPhotoDither(lum, w, h, thresholdByte, tuning);
        }
        int[] work = autoLevelPaper(lum, w, h);
        if (detected == HALFTONE_SHARP) {
            return packLuminance(work, w, h, thresholdByte, false);
        }
        int tw = (w + 15) >> 4;
        byte[] tileClass = classifyAdaptiveTiles(work, w, h);

        int bpr = w / 8;
        byte[] out = new byte[h * bpr];
        int sharpCutoff = 255 - thresholdByte;

        // Pass 1: crisp binary threshold on TILE_SHARP tiles
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                if (tileClass[tyRow + (x >> 4)] == TILE_SHARP && work[rowOff + x] <= sharpCutoff) {
                    int fx = w - 1 - x;
                    out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                }
            }
        }

        // Pass 2: high-dynamic-range tone enhancement + crisp glyph pinning + masked serpentine Floyd-Steinberg
        byte[] glyphPin = computePhotoGlyphPins(work, tileClass, w, h);
        enhancePhotoTone(work, tileClass, w, h, thresholdByte, tuning);
        for (int i = 0, n = w * h; i < n; i++) {
            if (glyphPin[i] == 1) work[i] = 255;
            else if (glyphPin[i] == -1) work[i] = 0;
        }
        ditherPhotoSerpentine(work, tileClass, glyphPin, w, h, out);
        return out;
    }

    /** Packs grayscale luminance using {@link #HALFTONE_AUTO}, {@link #HALFTONE_SHARP}, or {@link #HALFTONE_DITHER}. */
    public static byte[] packHalftone(int[] lum, int w, int h, int thresholdByte, int halftoneMode) {
        return packHalftone(lum, w, h, thresholdByte, halftoneMode, HalftoneTuning.DEFAULT);
    }

    /** Packs grayscale luminance with custom {@link HalftoneTuning}. */
    public static byte[] packHalftone(int[] lum, int w, int h, int thresholdByte,
                                      int halftoneMode, HalftoneTuning tuning) {
        if (halftoneMode == HALFTONE_SHARP) {
            return packLuminance(autoLevelPaper(lum, w, h), w, h, thresholdByte, false);
        }
        if (halftoneMode == HALFTONE_DITHER) return packPhotoDither(lum, w, h, thresholdByte, tuning);
        return packAdaptive(lum, w, h, thresholdByte, tuning);
    }

    /** Describes the detected regions for user feedback in preview/logs. */
    public static String describeHalftoneRegions(int[] lum, int w, int h) {
        int mode = detectOptimalHalftone(lum, w, h);
        if (mode == HALFTONE_DITHER) return "photo dither";
        if (mode == HALFTONE_SHARP) return "sharp B/W";
        return "mixed sharp text/barcode + photo dither";
    }

    /** Returns true if an RGB pixel should print in Red on DK-22251 2-color tape. */
    public static boolean isRedPixel(int r, int g, int b) {
        return r >= 110 && (r - Math.max(g, b)) >= 45 && g <= 165 && b <= 165;
    }

    /**
     * Separates an ARGB image (w*h) into horizontally-mirrored MSB-first [blackPacked, redPacked]
     * layers for QL-800/810W/820NWB DK-22251 2-color tape. Red pixels are excluded from the black
     * layer so black does not overprint red.
     */
    public static byte[][] packTwoColor(int[] argb, int w, int h,
                                        int thresholdByte, int halftoneMode) {
        return packTwoColor(argb, w, h, thresholdByte, halftoneMode, HalftoneTuning.DEFAULT);
    }

    public static byte[][] packTwoColor(int[] argb, int w, int h,
                                        int thresholdByte, int halftoneMode,
                                        HalftoneTuning tuning) {
        if (argb == null || w <= 0 || h <= 0 || (w & 7) != 0 || argb.length < w * h) {
            throw new IllegalArgumentException("Invalid ARGB buffer dimensions");
        }
        int bpr = w / 8;
        byte[] redOut = new byte[h * bpr];
        int[] blackLum = new int[w * h];
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            for (int x = 0; x < w; x++) {
                int p = argb[rowOff + x];
                int r = (p >> 16) & 0xff;
                int g = (p >> 8) & 0xff;
                int b = p & 0xff;
                if (isRedPixel(r, g, b)) {
                    int fx = w - 1 - x;
                    redOut[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                    blackLum[rowOff + x] = 255; // exclude from black layer
                } else {
                    blackLum[rowOff + x] = (r * 30 + g * 59 + b * 11) / 100;
                }
            }
        }
        byte[] blackOut = packHalftone(blackLum, w, h, thresholdByte, halftoneMode, tuning);
        return new byte[][]{blackOut, redOut};
    }

    /**
     * Unpacks 2-color [blackPacked, redPacked] raster rows into ARGB pixels
     * (0xFF000000 black, 0xFFD32F2F red, 0xFFFFFFFF white) for WYSIWYG preview.
     */
    public static int[] unpackTwoColorPixels(byte[] blackPacked, byte[] redPacked,
                                             int devicePx, int printablePx,
                                             int rightMargin, int rows) {
        int[] argb = unpackPrintablePixels(blackPacked, devicePx, printablePx, rightMargin, rows);
        if (redPacked == null) return argb;
        int bpr = devicePx / 8;
        if (redPacked.length < rows * bpr) {
            throw new IllegalArgumentException("Red packed raster too short");
        }
        int areaLeft = Math.max(0, devicePx - rightMargin - printablePx);
        for (int y = 0; y < rows; y++) {
            int base = y * bpr;
            int outRow = y * printablePx;
            for (int px = 0; px < printablePx; px++) {
                int x = areaLeft + px;
                if (x >= devicePx) continue;
                int fx = devicePx - 1 - x;
                boolean red = (redPacked[base + (fx >> 3)] & (0x80 >> (fx & 7))) != 0;
                if (red && argb[outRow + px] == 0xFFFFFFFF) {
                    argb[outRow + px] = 0xFFD32F2F;
                }
            }
        }
        return argb;
    }

    /**
     * Packs an array of grayscale luminance values (0=black..255=white, size w*h) into
     * horizontally-mirrored, MSB-first Brother raster rows.
     *
     * @param dither false = sharp threshold (best for text/barcodes);
     *               true  = Atkinson error-diffusion dithering (best for photos/logos).
     */
    public static byte[] packLuminance(int[] lum, int w, int h, int thresholdByte, boolean dither) {
        if (lum == null || w <= 0 || h <= 0 || (w & 7) != 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int bpr = w / 8;
        byte[] out = new byte[h * bpr];
        if (!dither) {
            for (int y = 0; y < h; y++) {
                int rowOff = y * w;
                int base = y * bpr;
                for (int x = 0; x < w; x++) {
                    int g = lum[rowOff + x];
                    if (255 - g >= thresholdByte) {
                        int fx = w - 1 - x;
                        out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                    }
                }
            }
            return out;
        }

        // Atkinson error-diffusion dithering (diffuses 6/8 of quantization error)
        int[] work = new int[w * h];
        System.arraycopy(lum, 0, work, 0, w * h);
        int cutoff = 255 - thresholdByte;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            for (int x = 0; x < w; x++) {
                int oldVal = work[rowOff + x];
                if (oldVal < 0) oldVal = 0;
                else if (oldVal > 255) oldVal = 255;
                int newVal;
                if (oldVal <= cutoff) {
                    newVal = 0;
                    int fx = w - 1 - x;
                    out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                } else {
                    newVal = 255;
                }
                int err = (oldVal - newVal) >> 3; // 1/8
                if (err != 0) {
                    if (x + 1 < w) work[rowOff + x + 1] += err;
                    if (x + 2 < w) work[rowOff + x + 2] += err;
                    if (y + 1 < h) {
                        int r1 = rowOff + w;
                        if (x - 1 >= 0) work[r1 + x - 1] += err;
                        work[r1 + x] += err;
                        if (x + 1 < w) work[r1 + x + 1] += err;
                    }
                    if (y + 2 < h) {
                        work[rowOff + w + w + x] += err;
                    }
                }
            }
        }
        return out;
    }

    /**
     * Unpacks packed Brother raster rows into ARGB pixels (0xFF000000 black, 0xFFFFFFFF white)
     * for the printable area, un-mirroring horizontally for WYSIWYG preview.
     */
    public static int[] unpackPrintablePixels(byte[] packed, int devicePx,
                                              int printablePx, int rightMargin, int rows) {
        if (packed == null || devicePx <= 0 || (devicePx & 7) != 0
                || printablePx <= 0 || rows <= 0) {
            throw new IllegalArgumentException("Invalid unpack dimensions");
        }
        int bpr = devicePx / 8;
        if (packed.length < rows * bpr) {
            throw new IllegalArgumentException("Packed raster too short");
        }
        int areaLeft = Math.max(0, devicePx - rightMargin - printablePx);
        int[] argb = new int[printablePx * rows];
        for (int y = 0; y < rows; y++) {
            int base = y * bpr;
            int outRow = y * printablePx;
            for (int px = 0; px < printablePx; px++) {
                int x = areaLeft + px;
                if (x >= devicePx) {
                    argb[outRow + px] = 0xFFFFFFFF;
                    continue;
                }
                int fx = devicePx - 1 - x;
                boolean black = (packed[base + (fx >> 3)] & (0x80 >> (fx & 7))) != 0;
                argb[outRow + px] = black ? 0xFF000000 : 0xFFFFFFFF;
            }
        }
        return argb;
    }

    /** Returns the shrunk percentage (1..64) when wide content is heavily shrunk on a narrow roll, or 0. */
    public static int computeShrinkPercent(float contentW, float contentH, float scale,
                                           int rollMm, boolean dieCut) {
        if (!dieCut && rollMm <= 62 && Math.min(contentW, contentH) >= 900f && scale < 0.65f) {
            return Math.max(1, Math.round(scale * 100f));
        }
        return 0;
    }

    /** Warns when wide content (e.g. 4x6 shipping label) is heavily shrunk onto a narrow roll. */
    public static String checkShrinkWarning(float contentW, float contentH, float scale,
                                            int rollMm, boolean dieCut) {
        int pct = computeShrinkPercent(contentW, contentH, scale, rollMm, dieCut);
        if (pct > 0) {
            return "Scaled to " + pct + "% on " + rollMm
                    + " mm roll \u2014 small barcodes may be hard to scan";
        }
        return null;
    }

    /**
     * Heuristic photo vs. barcode/text detector: returns true when >= 18% of non-white
     * pixels fall in the mid-tone grayscale band (48..208), indicating a photo or shaded
     * graphic that benefits from Atkinson dithering rather than hard thresholding.
     */
    public static boolean recommendDither(int[] lum, int w, int h) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) return false;
        long nonWhite = 0;
        long midTone = 0;
        for (int y = 0; y < h; y += 2) {
            int row = y * w;
            for (int x = 0; x < w; x += 2) {
                int v = lum[row + x];
                if (v < 240) {
                    nonWhite++;
                    if (v >= 48 && v <= 208) midTone++;
                }
            }
        }
        return nonWhite >= 100 && (midTone * 100L / nonWhite) >= 18L;
    }

    /**
     * Generates the complete print data stream for a list of pages.
     * QL series upper protocol limit: 35433 raster rows (approx. 3 m).
     */
    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, boolean cut, boolean hq) {
        return encode(pages, rows, model, rollMm, cut, hq, Integer.MAX_VALUE);
    }

    /**
     * Same as {@link #encode(List, int[], String, int, boolean, boolean)}, but with a
     * hard length cap: if ANY page exceeds {@code maxRows}, an exception is thrown
     * and NO data is sent to the printer (failsafe against runaway printing).
     *
     * @param maxRows maximum allowed raster rows per label
     *                (e.g. configured limit; protocol max: 35433)
     */
    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, boolean cut, boolean hq, int maxRows) {
        return encode(pages, rows, model, rollMm, cut ? CUT_EACH : CUT_NONE, hq, maxRows);
    }

    /** Encodes continuous-roll pages with explicit cut mode ({@link #CUT_EACH}, {@link #CUT_END}, {@link #CUT_NONE}). */
    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, int cutMode, boolean hq, int maxRows) {
        return encodeCore(pages, null, rows, model, 0x0A, rollParams(rollMm)[0], 0,
                35, cutMode, hq, maxRows);
    }

    /**
     * Generates print data for DK die-cut labels. The size is fixed:
     * all pages must have exactly {@code spec.rows} raster rows
     * (content must be fitted beforehand via {@code Rasterizer.renderFixed}).
     *
     * @param spec selected die-cut label format (e.g. 62x100)
     */
    public static byte[] encodeDieCut(List<byte[]> pages, int[] rows, String model,
                                      DieCutSpec spec, boolean cut, boolean hq) {
        return encodeDieCut(pages, rows, model, spec, cut ? CUT_EACH : CUT_NONE, hq);
    }

    /** Encodes die-cut pages with explicit cut mode ({@link #CUT_EACH}, {@link #CUT_END}, {@link #CUT_NONE}). */
    public static byte[] encodeDieCut(List<byte[]> pages, int[] rows, String model,
                                      DieCutSpec spec, int cutMode, boolean hq) {
        if (spec == null) throw new IllegalArgumentException("No die-cut format selected");
        if (rows != null) {
            for (int r : rows) {
                if (r != spec.rows) {
                    throw new IllegalArgumentException("Die-cut label " + spec.id
                            + " requires exactly " + spec.rows + " rows, got: " + r);
                }
            }
        }
        return encodeCore(pages, null, rows, model, 0x0B, spec.tapeMm, spec.lenMm,
                spec.feedMargin, cutMode, hq, spec.rows);
    }

    /**
     * Encodes 2-color (Black + Red) continuous 62 mm (DK-22251) pages for QL-800/810W/820NWB.
     * Sets ESC i K bit 0 (0x01) and transmits 0x77 0x01 (black) + 0x77 0x02 (red) raster rows.
     */
    public static byte[] encodeTwoColor(List<byte[]> blackPages, List<byte[]> redPages,
                                        int[] rows, String model, int cutMode,
                                        boolean hq, int maxRows) {
        if (!supportsTwoColor(model)) {
            throw new IllegalArgumentException("Model " + model + " does not support 2-color DK-22251 tape");
        }
        if (blackPages == null || redPages == null || blackPages.size() != redPages.size()) {
            throw new IllegalArgumentException("Invalid 2-color page lists");
        }
        return encodeCore(blackPages, redPages, rows, model, 0x0A, 62, 0,
                35, cutMode, hq, maxRows);
    }

    /**
     * Core encoder. mediaType: 0x0A = continuous roll (mLengthMm = 0),
     * 0x0B = die-cut label (mLengthMm = label length in mm).
     * feedMargin: feed margin in dots (continuous: 35, die-cut: 0).
     * When {@code redPages != null}, encodes 2-color DK-22251 raster lines (0x77 0x01 / 0x77 0x02).
     */
    private static byte[] encodeCore(List<byte[]> pages, List<byte[]> redPages, int[] rows,
                                     String model, int mediaType, int mWidthMm, int mLengthMm,
                                     int feedMargin, int cutMode, boolean hq, int maxRows) {
        if (pages == null || pages.isEmpty()) {
            throw new IllegalArgumentException("No pages provided");
        }
        if (rows == null || rows.length != pages.size()) {
            throw new IllegalArgumentException("rows length does not match pages");
        }
        for (int r : rows) {
            if (r < 1) {
                throw new IllegalArgumentException("Invalid row count: " + r);
            }
            if (r > maxRows) {
                throw new IllegalArgumentException(
                        "Label length (" + dotsToMm(r) + " mm) exceeds limit ("
                                + dotsToMm(maxRows) + " mm) – print aborted");
            }
        }
        int[] mp = modelParams(model);
        int bpr = mp[0], nInv = mp[2];
        boolean modeSetting = mp[3] == 1, expanded = mp[4] == 1, cutting = mp[5] == 1;
        boolean twoColor = redPages != null;
        int n = pages.size();

        ByteArrayOutputStream o = new ByteArrayOutputStream(96 * 200 * n + 256);

        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01); // Raster mode
        }
        for (int i = 0; i < nInv; i++) o.write(0);                    // Clear buffer
        o.write(0x1b); o.write('@');                                   // Initialize
        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01);
        }

        byte[] emptyRow = twoColor ? new byte[bpr] : null;
        for (int p = 0; p < n; p++) {
            byte[] raw = pages.get(p);
            int r = rows[p];
            if (raw == null || raw.length < r * bpr) {
                throw new IllegalArgumentException("Page " + (p + 1) + ": raster data too short");
            }
            byte[] redRaw = twoColor ? redPages.get(p) : null;
            if (twoColor && redRaw != null && redRaw.length < r * bpr) {
                throw new IllegalArgumentException("Page " + (p + 1) + ": red raster data too short");
            }

            o.write(0x1b); o.write('i'); o.write('S');                 // Request status

            int flags = 0x80 | 0x02 | 0x04 | 0x08 | (hq ? 0x40 : 0);
            o.write(0x1b); o.write('i'); o.write('z');                 // Media + quality
            o.write(flags);
            o.write(mediaType);                                        // 0x0A continuous / 0x0B die-cut
            o.write(mWidthMm);                                         // Media width in mm
            o.write(mLengthMm);                                        // 0 = variable, else fixed length
            o.write(r & 0xff);                                         // Row count (LE)
            o.write((r >> 8) & 0xff);
            o.write((r >> 16) & 0xff);
            o.write((r >>> 24) & 0xff);
            o.write(0);                                                // Flag 0 (same as brother_ql)
            o.write(0);

            if (cutting) {
                if (cutMode == CUT_EACH) {
                    o.write(0x1b); o.write('i'); o.write('M'); o.write(0x40); // Auto-cut on
                    o.write(0x1b); o.write('i'); o.write('A'); o.write(0x01); // Cut every page
                } else if (cutMode == CUT_END) {
                    if (expanded) {
                        o.write(0x1b); o.write('i'); o.write('M'); o.write(0x40);
                        o.write(0x1b); o.write('i'); o.write('A'); o.write(Math.min(99, n));
                    } else if (p == n - 1) {
                        o.write(0x1b); o.write('i'); o.write('M'); o.write(0x40);
                        o.write(0x1b); o.write('i'); o.write('A'); o.write(0x01);
                    }
                }
            }
            if (expanded) {
                o.write(0x1b); o.write('i'); o.write('K');
                boolean cutEndBit = (cutMode == CUT_EACH) || (cutMode == CUT_END && p == n - 1);
                o.write((cutEndBit ? 0x08 : 0x00) | (twoColor ? 0x01 : 0x00));
            }
            o.write(0x1b); o.write('i'); o.write('d');                 // Feed margin
            o.write(feedMargin & 0xff); o.write((feedMargin >> 8) & 0xff); // Continuous: 35, die-cut: 0

            if (twoColor) {
                for (int rowIdx = 0; rowIdx < r; rowIdx++) {
                    int off = rowIdx * bpr;
                    o.write(0x77); o.write(0x01); o.write(bpr);        // Black raster line
                    o.write(raw, off, bpr);
                    o.write(0x77); o.write(0x02); o.write(bpr);        // Red raster line
                    o.write(redRaw != null ? redRaw : emptyRow, redRaw != null ? off : 0, bpr);
                }
            } else {
                for (int rowIdx = 0; rowIdx < r; rowIdx++) {
                    int off = rowIdx * bpr;
                    o.write('g'); o.write(0x00); o.write(bpr);         // Raster line
                    o.write(raw, off, bpr);
                }
            }

            o.write(0x1a);                                             // Print page (same as brother_ql)
        }
        return o.toByteArray();
    }

    // ---- Pure-Java 3D Perspective Homography (QLN6 4-Corner Quad Rectification) ----

    /**
     * Solves the 3x3 inverse homography matrix mapping destination rectangle corners
     * {@code (0,0), (dstW-1,0), (dstW-1,dstH-1), (0,dstH-1)} to source quad corners
     * {@code srcQuad8 = [x0,y0, x1,y1, x2,y2, x3,y3]} (page-TL, page-TR, page-BR, page-BL)
     * via 8x8 Gaussian elimination with partial pivoting. Returns {@code double[9]} or null if singular.
     */
    public static double[] solveHomography3x3(float[] srcQuad8, float dstW, float dstH) {
        if (srcQuad8 == null || srcQuad8.length < 8 || dstW < 2f || dstH < 2f) return null;
        double dw = dstW - 1.0;
        double dh = dstH - 1.0;
        double[] ux = {0.0, dw, dw, 0.0};
        double[] uy = {0.0, 0.0, dh, dh};
        double[][] a = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double u = ux[i];
            double v = uy[i];
            double sx = srcQuad8[i * 2];
            double sy = srcQuad8[i * 2 + 1];
            int r0 = i * 2;
            int r1 = r0 + 1;
            a[r0][0] = u;  a[r0][1] = v;  a[r0][2] = 1.0;
            a[r0][3] = 0;  a[r0][4] = 0;  a[r0][5] = 0;
            a[r0][6] = -sx * u; a[r0][7] = -sx * v; a[r0][8] = sx;

            a[r1][0] = 0;  a[r1][1] = 0;  a[r1][2] = 0;
            a[r1][3] = u;  a[r1][4] = v;  a[r1][5] = 1.0;
            a[r1][6] = -sy * u; a[r1][7] = -sy * v; a[r1][8] = sy;
        }
        for (int col = 0; col < 8; col++) {
            int piv = col;
            double maxAbs = Math.abs(a[col][col]);
            for (int r = col + 1; r < 8; r++) {
                double v = Math.abs(a[r][col]);
                if (v > maxAbs) {
                    maxAbs = v;
                    piv = r;
                }
            }
            if (maxAbs < 1e-12) return null;
            if (piv != col) {
                double[] tmp = a[col];
                a[col] = a[piv];
                a[piv] = tmp;
            }
            double diag = a[col][col];
            for (int c = col; c < 9; c++) a[col][c] /= diag;
            for (int r = 0; r < 8; r++) {
                if (r == col) continue;
                double f = a[r][col];
                if (f == 0.0) continue;
                for (int c = col; c < 9; c++) a[r][c] -= f * a[col][c];
            }
        }
        return new double[]{
                a[0][8], a[1][8], a[2][8],
                a[3][8], a[4][8], a[5][8],
                a[6][8], a[7][8], 1.0
        };
    }

    /**
     * Returns true when {@code quad8} (TL, TR, BR, BL) is strictly convex and deviates from the
     * axis-aligned rectangle {@code [x0, y0, x1, y1]} by at least 2.5% of the box span.
     */
    public static boolean isPerspectiveQuadNeeded(float[] quad8, int x0, int y0, int x1, int y1) {
        if (quad8 == null || quad8.length < 8) return false;
        int sign = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) & 3;
            int k = (i + 2) & 3;
            double dx1 = quad8[j * 2] - quad8[i * 2];
            double dy1 = quad8[j * 2 + 1] - quad8[i * 2 + 1];
            double dx2 = quad8[k * 2] - quad8[j * 2];
            double dy2 = quad8[k * 2 + 1] - quad8[j * 2 + 1];
            double cross = dx1 * dy2 - dy1 * dx2;
            if (Math.abs(cross) < 1e-2) return false;
            int s = cross > 0 ? 1 : -1;
            if (sign == 0) sign = s;
            else if (sign != s) return false;
        }
        float qx0 = Math.min(Math.min(quad8[0], quad8[2]), Math.min(quad8[4], quad8[6]));
        float qy0 = Math.min(Math.min(quad8[1], quad8[3]), Math.min(quad8[5], quad8[7]));
        float qx1 = Math.max(Math.max(quad8[0], quad8[2]), Math.max(quad8[4], quad8[6]));
        float qy1 = Math.max(Math.max(quad8[1], quad8[3]), Math.max(quad8[5], quad8[7]));
        if (boxIou(Math.round(qx0), Math.round(qy0), Math.round(qx1), Math.round(qy1),
                x0, y0, x1, y1) < 0.65f) {
            return false;
        }
        double topLen = Math.hypot(quad8[2] - quad8[0], quad8[3] - quad8[1]);
        double botLen = Math.hypot(quad8[4] - quad8[6], quad8[5] - quad8[7]);
        double leftLen = Math.hypot(quad8[6] - quad8[0], quad8[7] - quad8[1]);
        double rightLen = Math.hypot(quad8[4] - quad8[2], quad8[5] - quad8[3]);
        double hDiff = Math.abs(topLen - botLen) / Math.max(1.0, Math.max(topLen, botLen));
        double vDiff = Math.abs(leftLen - rightLen) / Math.max(1.0, Math.max(leftLen, rightLen));
        double topTilt = Math.abs(quad8[3] - quad8[1]) / Math.max(1.0, topLen);
        double leftTilt = Math.abs(quad8[6] - quad8[0]) / Math.max(1.0, leftLen);
        return hDiff >= 0.055 || vDiff >= 0.055 || topTilt >= 0.045 || leftTilt >= 0.045;
    }

    /**
     * Bilinear inverse-homography rectification of a grayscale luminance image from {@code quad8}
     * (TL, TR, BR, BL) into a flat {@code outW x outH} luminance array.
     */
    public static int[] warpPerspectiveLuminance(int[] lum, int w, int h,
                                                 float[] quad8, int outW, int outH) {
        int[] out = new int[Math.max(1, outW) * Math.max(1, outH)];
        if (lum == null || w <= 0 || h <= 0 || outW <= 0 || outH <= 0) return out;
        double[] H = solveHomography3x3(quad8, outW, outH);
        if (H == null) {
            for (int i = 0; i < out.length; i++) out[i] = 255;
            return out;
        }
        final double h0 = H[0], h1 = H[1], h2 = H[2];
        final double h3 = H[3], h4 = H[4], h5 = H[5];
        final double h6 = H[6], h7 = H[7], h8 = H[8];
        final int maxX = w - 1;
        final int maxY = h - 1;
        for (int dy = 0; dy < outH; dy++) {
            int rowBase = dy * outW;
            double nxBase = h1 * dy + h2;
            double nyBase = h4 * dy + h5;
            double dnBase = h7 * dy + h8;
            for (int dx = 0; dx < outW; dx++) {
                double dn = h6 * dx + dnBase;
                if (Math.abs(dn) < 1e-9) {
                    out[rowBase + dx] = 255;
                    continue;
                }
                double invDn = 1.0 / dn;
                double sx = (h0 * dx + nxBase) * invDn;
                double sy = (h3 * dx + nyBase) * invDn;
                if (sx < 0.0 || sy < 0.0 || sx > maxX || sy > maxY) {
                    out[rowBase + dx] = 255;
                    continue;
                }
                int x0 = (int) sx;
                int y0 = (int) sy;
                int x1 = Math.min(maxX, x0 + 1);
                int y1 = Math.min(maxY, y0 + 1);
                double fx = sx - x0;
                double fy = sy - y0;
                double v00 = lum[y0 * w + x0];
                double v10 = lum[y0 * w + x1];
                double v01 = lum[y1 * w + x0];
                double v11 = lum[y1 * w + x1];
                double v0 = v00 + (v10 - v00) * fx;
                double v1 = v01 + (v11 - v01) * fx;
                int v = (int) Math.round(v0 + (v1 - v0) * fy);
                out[rowBase + dx] = v < 0 ? 0 : (v > 255 ? 255 : v);
            }
        }
        return out;
    }

    // ---- Pure-Java 16.16 Fixed-Point Scanline 9x9 Backward Mesh Dewarper (QLN7 UVDoc) ----

    /**
     * Dewarps a grayscale luminance image using a 9x9 backward surface mesh {@code meshXY162}
     * (162 floats: row-major 9x9 source {@code (x, y)} coordinates) into a flat {@code outW x outH}
     * luminance array using 16.16 fixed-point horizontal span stepping + bilinear sampling.
     */
    public static int[] warpMeshLuminance(int[] lum, int w, int h,
                                          float[] meshXY162, int outW, int outH) {
        int ow = Math.max(1, outW);
        int oh = Math.max(1, outH);
        int[] out = new int[ow * oh];
        if (lum == null || w <= 0 || h <= 0 || meshXY162 == null || meshXY162.length < 162) {
            for (int i = 0; i < out.length; i++) out[i] = 255;
            return out;
        }
        final int maxX = w - 1;
        final int maxY = h - 1;
        final double invOutW = 8.0 / Math.max(1, ow - 1);
        final double invOutH = 8.0 / Math.max(1, oh - 1);
        final double[] rowX = new double[9];
        final double[] rowY = new double[9];

        // Precompute output column boundaries [colStart[cx], colEnd[cx]) for each of the 8 grid cells
        final int[] colStart = new int[8];
        final int[] colEnd = new int[8];
        for (int cx = 0; cx < 8; cx++) {
            colStart[cx] = (cx == 0) ? 0 : (int) Math.ceil(cx * (ow - 1) / 8.0);
            colEnd[cx] = (cx == 7) ? ow : (int) Math.ceil((cx + 1) * (ow - 1) / 8.0);
            if (colStart[cx] > ow) colStart[cx] = ow;
            if (colEnd[cx] > ow) colEnd[cx] = ow;
        }

        for (int dy = 0; dy < oh; dy++) {
            double gv = dy * invOutH;
            int cy = (int) gv;
            if (cy > 7) cy = 7;
            double ty = gv - cy;
            int r0Base = cy * 18;
            int r1Base = r0Base + 18;
            for (int gx = 0; gx < 9; gx++) {
                int off = gx * 2;
                double x0 = meshXY162[r0Base + off];
                double y0 = meshXY162[r0Base + off + 1];
                double x1 = meshXY162[r1Base + off];
                double y1 = meshXY162[r1Base + off + 1];
                rowX[gx] = x0 + (x1 - x0) * ty;
                rowY[gx] = y0 + (y1 - y0) * ty;
            }
            int outRow = dy * ow;
            for (int cx = 0; cx < 8; cx++) {
                int xStart = colStart[cx];
                int xEnd = colEnd[cx];
                if (xStart >= xEnd) continue;
                double dxSpan = rowX[cx + 1] - rowX[cx];
                double dySpan = rowY[cx + 1] - rowY[cx];
                double tx0 = xStart * invOutW - cx;
                int uFix = (int) Math.round((rowX[cx] + dxSpan * tx0) * 65536.0);
                int vFix = (int) Math.round((rowY[cx] + dySpan * tx0) * 65536.0);
                int duFix = (int) Math.round(dxSpan * invOutW * 65536.0);
                int dvFix = (int) Math.round(dySpan * invOutW * 65536.0);

                for (int dx = xStart; dx < xEnd; dx++) {
                    int ix = uFix >> 16;
                    int iy = vFix >> 16;
                    if (ix < 0 || iy < 0 || ix > maxX || iy > maxY) {
                        out[outRow + dx] = 255;
                    } else {
                        int ix1 = (ix < maxX) ? (ix + 1) : maxX;
                        int iy1 = (iy < maxY) ? (iy + 1) : maxY;
                        int fx = (uFix >> 8) & 0xFF;
                        int fy = (vFix >> 8) & 0xFF;
                        int ifx = 256 - fx;
                        int ify = 256 - fy;
                        int yOff0 = iy * w;
                        int yOff1 = iy1 * w;
                        int top = (lum[yOff0 + ix] * ifx + lum[yOff0 + ix1] * fx) >> 8;
                        int bot = (lum[yOff1 + ix] * ifx + lum[yOff1 + ix1] * fx) >> 8;
                        int v = (top * ify + bot * fy + 128) >> 8;
                        out[outRow + dx] = v < 0 ? 0 : (v > 255 ? 255 : v);
                    }
                    uFix += duFix;
                    vFix += dvFix;
                }
            }
        }
        return out;
    }

    /**
     * Dewarps an ARGB_8888 pixel array using a 9x9 backward surface mesh {@code meshXY162}
     * (162 floats: row-major 9x9 source {@code (x, y)} coordinates) into a flat {@code outW x outH}
     * ARGB_8888 array using 16.16 fixed-point horizontal span stepping + bilinear sampling.
     */
    public static int[] warpMeshArgb(int[] argb, int w, int h,
                                     float[] meshXY162, int outW, int outH) {
        int ow = Math.max(1, outW);
        int oh = Math.max(1, outH);
        int[] out = new int[ow * oh];
        if (argb == null || w <= 0 || h <= 0 || meshXY162 == null || meshXY162.length < 162) {
            for (int i = 0; i < out.length; i++) out[i] = 0xFFFFFFFF;
            return out;
        }
        final int maxX = w - 1;
        final int maxY = h - 1;
        final double invOutW = 8.0 / Math.max(1, ow - 1);
        final double invOutH = 8.0 / Math.max(1, oh - 1);
        final double[] rowX = new double[9];
        final double[] rowY = new double[9];

        final int[] colStart = new int[8];
        final int[] colEnd = new int[8];
        for (int cx = 0; cx < 8; cx++) {
            colStart[cx] = (cx == 0) ? 0 : (int) Math.ceil(cx * (ow - 1) / 8.0);
            colEnd[cx] = (cx == 7) ? ow : (int) Math.ceil((cx + 1) * (ow - 1) / 8.0);
            if (colStart[cx] > ow) colStart[cx] = ow;
            if (colEnd[cx] > ow) colEnd[cx] = ow;
        }

        for (int dy = 0; dy < oh; dy++) {
            double gv = dy * invOutH;
            int cy = (int) gv;
            if (cy > 7) cy = 7;
            double ty = gv - cy;
            int r0Base = cy * 18;
            int r1Base = r0Base + 18;
            for (int gx = 0; gx < 9; gx++) {
                int off = gx * 2;
                double x0 = meshXY162[r0Base + off];
                double y0 = meshXY162[r0Base + off + 1];
                double x1 = meshXY162[r1Base + off];
                double y1 = meshXY162[r1Base + off + 1];
                rowX[gx] = x0 + (x1 - x0) * ty;
                rowY[gx] = y0 + (y1 - y0) * ty;
            }
            int outRow = dy * ow;
            for (int cx = 0; cx < 8; cx++) {
                int xStart = colStart[cx];
                int xEnd = colEnd[cx];
                if (xStart >= xEnd) continue;
                double dxSpan = rowX[cx + 1] - rowX[cx];
                double dySpan = rowY[cx + 1] - rowY[cx];
                double tx0 = xStart * invOutW - cx;
                int uFix = (int) Math.round((rowX[cx] + dxSpan * tx0) * 65536.0);
                int vFix = (int) Math.round((rowY[cx] + dySpan * tx0) * 65536.0);
                int duFix = (int) Math.round(dxSpan * invOutW * 65536.0);
                int dvFix = (int) Math.round(dySpan * invOutW * 65536.0);

                for (int dx = xStart; dx < xEnd; dx++) {
                    int ix = uFix >> 16;
                    int iy = vFix >> 16;
                    if (ix < 0 || iy < 0 || ix > maxX || iy > maxY) {
                        out[outRow + dx] = 0xFFFFFFFF;
                    } else {
                        int ix1 = (ix < maxX) ? (ix + 1) : maxX;
                        int iy1 = (iy < maxY) ? (iy + 1) : maxY;
                        int fx = (uFix >> 8) & 0xFF;
                        int fy = (vFix >> 8) & 0xFF;
                        int ifx = 256 - fx;
                        int ify = 256 - fy;
                        int yOff0 = iy * w;
                        int yOff1 = iy1 * w;
                        int p00 = argb[yOff0 + ix];
                        int p10 = argb[yOff0 + ix1];
                        int p01 = argb[yOff1 + ix];
                        int p11 = argb[yOff1 + ix1];

                        int rTop = (((p00 >> 16) & 0xFF) * ifx + ((p10 >> 16) & 0xFF) * fx) >> 8;
                        int rBot = (((p01 >> 16) & 0xFF) * ifx + ((p11 >> 16) & 0xFF) * fx) >> 8;
                        int r = (rTop * ify + rBot * fy + 128) >> 8;

                        int gTop = (((p00 >> 8) & 0xFF) * ifx + ((p10 >> 8) & 0xFF) * fx) >> 8;
                        int gBot = (((p01 >> 8) & 0xFF) * ifx + ((p11 >> 8) & 0xFF) * fx) >> 8;
                        int g = (gTop * ify + gBot * fy + 128) >> 8;

                        int bTop = ((p00 & 0xFF) * ifx + (p10 & 0xFF) * fx) >> 8;
                        int bBot = ((p01 & 0xFF) * ifx + (p11 & 0xFF) * fx) >> 8;
                        int b = (bTop * ify + bBot * fy + 128) >> 8;

                        out[outRow + dx] = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                    uFix += duFix;
                    vFix += dvFix;
                }
            }
        }
        return out;
    }

    /** Returns intrinsic [avgHorizEdgeLen, avgVertEdgeLen] of a 4-corner quad (TL, TR, BR, BL). */
    public static float[] intrinsicQuadDims(float[] quad8) {
        if (quad8 == null || quad8.length < 8) return new float[]{1f, 1f};
        double topLen = Math.hypot(quad8[2] - quad8[0], quad8[3] - quad8[1]);
        double botLen = Math.hypot(quad8[4] - quad8[6], quad8[5] - quad8[7]);
        double leftLen = Math.hypot(quad8[6] - quad8[0], quad8[7] - quad8[1]);
        double rightLen = Math.hypot(quad8[4] - quad8[2], quad8[5] - quad8[3]);
        return new float[]{(float) ((topLen + botLen) * 0.5), (float) ((leftLen + rightLen) * 0.5)};
    }

    private static boolean hasDarkBackdropAroundQuad(int[] lum, int w, int h, float[] pts, int numPts) {
        if (lum == null || w < 32 || h < 32 || lum.length < w * h || pts == null || pts.length < numPts * 2) {
            return false;
        }
        int[] borderSample = new int[256];
        int bCnt = 0;
        int bxStep = Math.max(1, w / 64);
        int byStep = Math.max(1, h / 64);
        for (int x = 0; x < w && bCnt < 128; x += bxStep) {
            borderSample[bCnt++] = lum[x];
            if (bCnt < 128) borderSample[bCnt++] = lum[(h - 1) * w + x];
        }
        for (int y = 0; y < h && bCnt < 256; y += byStep) {
            borderSample[bCnt++] = lum[y * w];
            if (bCnt < 256) borderSample[bCnt++] = lum[y * w + (w - 1)];
        }
        if (bCnt < 16) return false;
        java.util.Arrays.sort(borderSample, 0, bCnt);
        int borderMed = borderSample[bCnt / 2];

        float minX = w - 1f, minY = h - 1f, maxX = 0f, maxY = 0f;
        for (int i = 0; i < numPts; i++) {
            float x = pts[i * 2], y = pts[i * 2 + 1];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
        }
        int ix0 = Math.max(0, Math.round(minX + (maxX - minX) * 0.2f));
        int ix1 = Math.min(w - 1, Math.round(maxX - (maxX - minX) * 0.2f));
        int iy0 = Math.max(0, Math.round(minY + (maxY - minY) * 0.2f));
        int iy1 = Math.min(h - 1, Math.round(maxY - (maxY - minY) * 0.2f));
        if (ix1 <= ix0 || iy1 <= iy0) return false;
        int[] hist = new int[256];
        long tot = 0;
        int sx = Math.max(1, (ix1 - ix0) / 32);
        int sy = Math.max(1, (iy1 - iy0) / 32);
        for (int y = iy0; y <= iy1; y += sy) {
            int off = y * w;
            for (int x = ix0; x <= ix1; x += sx) {
                int v = lum[off + x];
                if (v >= 0 && v < 256) { hist[v]++; tot++; }
            }
        }
        if (tot == 0) return false;
        int paperP80 = percentileFromHist(hist, tot, 80);
        return paperP80 >= 125 && borderMed < paperP80 - 35;
    }

    /** Expands a 4-corner quad outward from its centroid by {@code factor} when on a dark desk/cardboard backdrop. */
    public static float[] expandQuadIfDarkBackdrop(int[] lum, int w, int h, float[] quad8, float factor) {
        if (quad8 == null || quad8.length < 8) return quad8;
        float[] out = new float[8];
        System.arraycopy(quad8, 0, out, 0, 8);
        if (factor <= 1.0f || !hasDarkBackdropAroundQuad(lum, w, h, quad8, 4)) return out;
        float cx = 0.25f * (quad8[0] + quad8[2] + quad8[4] + quad8[6]);
        float cy = 0.25f * (quad8[1] + quad8[3] + quad8[5] + quad8[7]);
        for (int i = 0; i < 4; i++) {
            out[i * 2] = Math.max(0f, Math.min(w - 1f, cx + (quad8[i * 2] - cx) * factor));
            out[i * 2 + 1] = Math.max(0f, Math.min(h - 1f, cy + (quad8[i * 2 + 1] - cy) * factor));
        }
        return out;
    }

    /** Expands a 9x9 mesh outward from its centroid by {@code factor} when on a dark desk/cardboard backdrop. */
    public static float[] expandMeshIfDarkBackdrop(int[] lum, int w, int h, float[] mesh162, float factor) {
        if (mesh162 == null || mesh162.length < 162) return mesh162;
        float[] out = new float[162];
        System.arraycopy(mesh162, 0, out, 0, 162);
        if (factor <= 1.0f || !hasDarkBackdropAroundQuad(lum, w, h, mesh162, 81)) return out;
        double sx = 0, sy = 0;
        for (int i = 0; i < 81; i++) { sx += mesh162[i * 2]; sy += mesh162[i * 2 + 1]; }
        float cx = (float) (sx / 81.0);
        float cy = (float) (sy / 81.0);
        for (int i = 0; i < 81; i++) {
            out[i * 2] = Math.max(0f, Math.min(w - 1f, cx + (mesh162[i * 2] - cx) * factor));
            out[i * 2 + 1] = Math.max(0f, Math.min(h - 1f, cy + (mesh162[i * 2 + 1] - cy) * factor));
        }
        return out;
    }

    /**
     * Rotation-invariant circular-aperture projection-derivative residual fine skew estimator (-22..+22 deg
     * in 0.5 deg steps) for post-homography/mesh camera stickers (immune to rectangular-frame 0-deg bias).
     */
    public static float estimateResidualStickerSkewDeg(int[] lum, int w, int h) {
        if (lum == null || w < 96 || h < 96 || lum.length < w * h) return 0f;
        int[] lev = autoLevelPaper(lum, w, h);
        int cx = w / 2, cy = h / 2;
        int rx = (w * 34) / 100, ry = (h * 34) / 100;
        if (rx < 32 || ry < 32) return 0f;
        int step = Math.max(1, Math.max(rx, ry) / 110);
        int maxPts = ((2 * rx) / step + 4) * ((2 * ry) / step + 4);
        int[] px = new int[maxPts], py = new int[maxPts], pe = new int[maxPts];
        int nPts = 0;
        for (int y = cy - ry; y <= cy + ry - step; y += step) {
            double ny = (y - cy) / (double) ry;
            int row = y * w;
            int nextRow = (y + step) * w;
            for (int x = cx - rx; x <= cx + rx - step; x += step) {
                double nx = (x - cx) / (double) rx;
                if (nx * nx + ny * ny > 1.0) continue;
                int v = lev[row + x];
                int dx = v - lev[row + x + step];
                int dy = v - lev[nextRow + x];
                if (dx < 0) dx = -dx;
                if (dy < 0) dy = -dy;
                int e = dy * 2 + dx;
                if (e >= 40 && nPts < maxPts) {
                    px[nPts] = (x - cx) / step;
                    py[nPts] = (y - cy) / step;
                    pe[nPts] = e;
                    nPts++;
                }
            }
        }
        if (nPts < 80) return 0f;
        int diag = (int) Math.ceil(Math.hypot(rx / (double) step, ry / (double) step)) + 4;
        int hLen = diag * 2 + 1;
        long[] hy = new long[hLen];
        long[] hx = new long[hLen];
        double bestSc = -1.0, zeroSc = 0.0;
        float bestDeg = 0f;
        for (int k = 0; k <= 88; k++) {
            float deg = -22.0f + k * 0.5f;
            double rad = deg * (Math.PI / 180.0);
            double c = Math.cos(rad), s = Math.sin(rad);
            java.util.Arrays.fill(hy, 0L);
            java.util.Arrays.fill(hx, 0L);
            for (int i = 0; i < nPts; i++) {
                int prY = (int) Math.round(-px[i] * s + py[i] * c) + diag;
                int prX = (int) Math.round(px[i] * c + py[i] * s) + diag;
                if (prY >= 0 && prY < hLen) hy[prY] += pe[i];
                if (prX >= 0 && prX < hLen) hx[prX] += pe[i];
            }
            double sc = 0.0;
            for (int i = 1; i < hLen; i++) {
                double dY = hy[i] - hy[i - 1];
                double dX = hx[i] - hx[i - 1];
                sc += dY * dY + 0.35 * dX * dX;
            }
            if (k == 44) zeroSc = sc;
            if (sc > bestSc) {
                bestSc = sc;
                bestDeg = deg;
            }
        }
        if (Math.abs(bestDeg) < 1.0f || zeroSc <= 0.0 || bestSc < zeroSc * 1.06) return 0f;
        return -bestDeg;
    }

    /**
     * Removes dark exterior desk/cardboard backdrop pixels (and disconnected outer bright corner islands)
     * around a rectified white paper sticker in-place on {@code argb} (setting exterior pixels to white),
     * and returns the tight inclusive bounding box {@code [x0, y0, x1, y1]} of the connected sticker.
     */
    public static int[] cleanExteriorBackdropOnArgb(int[] argb, int w, int h) {
        if (argb == null || w < 48 || h < 48 || argb.length < w * h) {
            return new int[]{0, 0, Math.max(0, w - 1), Math.max(0, h - 1)};
        }
        int n = w * h;
        int[] lum = new int[n];
        for (int i = 0; i < n; i++) {
            int p = argb[i];
            lum[i] = (((p >> 16) & 0xff) * 77 + ((p >> 8) & 0xff) * 150 + (p & 0xff) * 29) >> 8;
        }
        int ix0 = w / 5, ix1 = w - 1 - w / 5;
        int iy0 = h / 5, iy1 = h - 1 - h / 5;
        int[] hist = new int[256];
        long tot = 0;
        for (int y = iy0; y <= iy1; y += 2) {
            int off = y * w;
            for (int x = ix0; x <= ix1; x += 2) {
                hist[lum[off + x]]++;
                tot++;
            }
        }
        if (tot == 0) return new int[]{0, 0, w - 1, h - 1};
        int paperP80 = percentileFromHist(hist, tot, 80);
        if (paperP80 < 120) return new int[]{0, 0, w - 1, h - 1};
        int darkCut = paperP80 - 42;

        int perimTot = 0, perimDark = 0;
        for (int x = 0; x < w; x += 2) {
            perimTot += 2;
            if (lum[x] < darkCut) perimDark++;
            if (lum[(h - 1) * w + x] < darkCut) perimDark++;
        }
        for (int y = 0; y < h; y += 2) {
            perimTot += 2;
            if (lum[y * w] < darkCut) perimDark++;
            if (lum[y * w + (w - 1)] < darkCut) perimDark++;
        }
        if (perimTot == 0 || perimDark * 100 < perimTot * 10) {
            return new int[]{0, 0, w - 1, h - 1};
        }

        boolean[] extDark = new boolean[n];
        int[] queue = new int[n];
        int qh = 0, qt = 0;
        for (int x = 0; x < w; x++) {
            int t = x, b = (h - 1) * w + x;
            if (lum[t] < darkCut && !extDark[t]) { extDark[t] = true; queue[qt++] = t; }
            if (lum[b] < darkCut && !extDark[b]) { extDark[b] = true; queue[qt++] = b; }
        }
        for (int y = 1; y < h - 1; y++) {
            int l = y * w, r = y * w + (w - 1);
            if (lum[l] < darkCut && !extDark[l]) { extDark[l] = true; queue[qt++] = l; }
            if (lum[r] < darkCut && !extDark[r]) { extDark[r] = true; queue[qt++] = r; }
        }
        while (qh < qt) {
            int cur = queue[qh++];
            int cy = cur / w, cx = cur - cy * w;
            if (cx > 0) { int nb = cur - 1; if (!extDark[nb] && lum[nb] < darkCut) { extDark[nb] = true; queue[qt++] = nb; } }
            if (cx + 1 < w) { int nb = cur + 1; if (!extDark[nb] && lum[nb] < darkCut) { extDark[nb] = true; queue[qt++] = nb; } }
            if (cy > 0) { int nb = cur - w; if (!extDark[nb] && lum[nb] < darkCut) { extDark[nb] = true; queue[qt++] = nb; } }
            if (cy + 1 < h) { int nb = cur + w; if (!extDark[nb] && lum[nb] < darkCut) { extDark[nb] = true; queue[qt++] = nb; } }
        }

        boolean[] mainPaper = new boolean[n];
        qh = 0; qt = 0;
        for (int y = (h * 35) / 100; y <= (h * 65) / 100; y += 4) {
            int off = y * w;
            for (int x = (w * 35) / 100; x <= (w * 65) / 100; x += 4) {
                int idx = off + x;
                if (!extDark[idx] && !mainPaper[idx]) {
                    mainPaper[idx] = true;
                    queue[qt++] = idx;
                }
            }
        }
        while (qh < qt) {
            int cur = queue[qh++];
            int cy = cur / w, cx = cur - cy * w;
            if (cx > 0) { int nb = cur - 1; if (!extDark[nb] && !mainPaper[nb]) { mainPaper[nb] = true; queue[qt++] = nb; } }
            if (cx + 1 < w) { int nb = cur + 1; if (!extDark[nb] && !mainPaper[nb]) { mainPaper[nb] = true; queue[qt++] = nb; } }
            if (cy > 0) { int nb = cur - w; if (!extDark[nb] && !mainPaper[nb]) { mainPaper[nb] = true; queue[qt++] = nb; } }
            if (cy + 1 < h) { int nb = cur + w; if (!extDark[nb] && !mainPaper[nb]) { mainPaper[nb] = true; queue[qt++] = nb; } }
        }

        int bx0 = w - 1, by0 = h - 1, bx1 = 0, by1 = 0;
        int[] colPaper = new int[w];
        for (int y = 0; y < h; y++) {
            int off = y * w;
            int rowPaper = 0;
            for (int x = 0; x < w; x++) {
                if (mainPaper[off + x]) {
                    rowPaper++;
                    colPaper[x]++;
                } else {
                    argb[off + x] = 0xFFFFFFFF;
                }
            }
            if (rowPaper >= w / 12) {
                if (y < by0) by0 = y;
                if (y > by1) by1 = y;
            }
        }
        for (int x = 0; x < w; x++) {
            if (colPaper[x] >= h / 12) {
                if (x < bx0) bx0 = x;
                if (x > bx1) bx1 = x;
            }
        }
        if (bx1 <= bx0 + w / 3 || by1 <= by0 + h / 3) return new int[]{0, 0, w - 1, h - 1};
        return new int[]{bx0, by0, bx1, by1};
    }
}
