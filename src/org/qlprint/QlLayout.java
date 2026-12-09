package org.qlprint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import static org.qlprint.BrotherRaster.*;

/** Pure-Java document layout, orientation, multi-label splitting, smart scope, crop-handle math, and perspective/mesh rectification. */
public final class QlLayout {
    private QlLayout() {}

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
        int[] work = (step == 1) ? lum : subsampleLuminance(lum, w, h, step, sw, sh);

        final int thr = 185;
        int totalPx = sw * sh;
        int darkPx = 0;
        int midGrayPx = 0;
        int brightPaperPx = 0;
        for (int i = 0; i < totalPx; i++) {
            int v = work[i];
            if (v < thr) darkPx++;
            if (v >= 65 && v <= 195) midGrayPx++;
            if (v >= 205) brightPaperPx++;
        }
        boolean hasAnyBarcode = QlSymbology.hasBarcode1D(work, sw, sh, 0, 0, sw - 1, sh - 1)
                || QlSymbology.hasMatrixCode2D(work, sw, sh, 0, 0, sw - 1, sh - 1);
        // Guard 1: White-paper document precondition (blocks dark-mode screenshots & dark album covers).
        // When a real 1D/2D barcode is present, allow dark app/status chrome up to 65% of the frame.
        int maxDarkPct = hasAnyBarcode ? 65 : 40;
        int minBrightPct = hasAnyBarcode ? 25 : 45;
        if (darkPx * 100L > totalPx * maxDarkPct || brightPaperPx * 100L < totalPx * minBrightPct) {
            return new AutoLayoutTransform(stdRot, false, false, 1.0f);
        }
        // Guard 2: Continuous-tone photo rejection (photos without barcodes must never auto-stretch)
        if (QlHalftone.isPredominantlyPhoto(work, sw, sh)
                || (midGrayPx * 100L > totalPx * 22L && !hasAnyBarcode)) {
            return new AutoLayoutTransform(stdRot, false, false, 1.0f);
        }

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
            int geomRot = hasGeomDistort
                    ? (shouldRotateToFill(w, h * rawGeomFix, printablePx, targetRows) ? 90 : 0)
                    : stdRot;
            int rot = allowNeuralRot90 ? 90 : geomRot;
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
            int geomRot = hasGeomDistort
                    ? (shouldRotateToFill(w, h * rawGeomFix, printablePx, targetRows) ? 90 : 0)
                    : stdRot;
            int rot = allowNeuralRot90 ? 90 : geomRot;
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
        boolean condensedSidewaysStretch = textVertical && hasAnyBarcode
                && textWinCount >= 8 && ratioCount >= 40
                && sumVarCols >= sumVarRows * 1.80 && normCols >= normRows * 1.60
                && p60 <= 1.05f && corr >= 1.35f && restored >= 1.15f && restored <= 2.15f;
        boolean landscapeSquash = textHorizontal && p60 < 0.90f && glyphFix >= 1.25f;
        boolean neuralCorroborated = (p60 < 1.08f && neuralAspectFix >= 1.18f)
                || (p60 > 1.80f && neuralAspectFix <= 0.84f);
        boolean hasStretchEvidence = hasAnyBarcode || neuralCorroborated
                || (textWinCount >= 6 && ratioCount >= 25 && midGrayPx * 100L <= totalPx * 18L);
        if (hasStretchEvidence && (classicStretch || condensedSidewaysStretch || landscapeSquash || neuralCorroborated)) {
            float fusedFix = (condensedSidewaysStretch && !classicStretch && !landscapeSquash && !neuralCorroborated)
                    ? Math.max(1.25f, Math.min(2.10f, corr))
                    : glyphFix;
            if ((fusedFix > 1.0f && neuralAspectFix > 1.08f)
                    || (fusedFix < 1.0f && neuralAspectFix < 0.92f)) {
                fusedFix = Math.max(0.45f, Math.min(2.30f, 0.72f * fusedFix + 0.28f * neuralAspectFix));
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

    private static int[] subsampleLuminance(int[] lum, int w, int h, int step, int sw, int sh) {
        int[] work = new int[sw * sh];
        for (int y = 0; y < sh; y++) {
            int sy = Math.min(h - 1, y * step);
            int srcRow = sy * w;
            int dstRow = y * sw;
            for (int x = 0; x < sw; x++) {
                work[dstRow + x] = lum[srcRow + Math.min(w - 1, x * step)];
            }
        }
        return work;
    }

    /**
     * Evaluates orientation and aspect-distortion recovery for a user-adjusted custom crop.
     * Preserves {@code lockedAutoRotDeg} for ordinary photos, dark UI screenshots, and
     * near-square nudges so crop handles never jitter-flip, while restoring both aspect
     * ratio and auto-rotation whenever the cropped region is a distorted or clearly
     * sideways barcode/shipping label.
     */
    public static AutoLayoutTransform resolveCustomCropTransform(int[] lum, int w, int h,
                                                                 int printablePx, int targetRows,
                                                                 boolean dieCut,
                                                                 int lockedAutoRotDeg) {
        boolean hasValidLock = (lockedAutoRotDeg == 0 || lockedAutoRotDeg == 90
                || lockedAutoRotDeg == 180 || lockedAutoRotDeg == 270);
        int fallbackRot = hasValidLock
                ? lockedAutoRotDeg
                : (shouldRotateToFill(w, h, printablePx, targetRows) ? 90 : 0);
        if (lum == null || w < 64 || h < 64 || lum.length < w * h
                || printablePx <= 0 || targetRows <= 0) {
            return new AutoLayoutTransform(fallbackRot, false, false, 1.0f);
        }
        AutoLayoutTransform tf = detectDistortedLabelTransform(
                lum, w, h, printablePx, targetRows, dieCut, -1f, -1f, 1.0f);
        if (tf.autoStretch) {
            return tf;
        }
        if (!hasValidLock) {
            return tf;
        }
        float aspect = Math.max(w, h) / (float) Math.max(1, Math.min(w, h));
        if (aspect >= 1.22f && (tf.rotDeg % 180) != (lockedAutoRotDeg % 180)) {
            int maxDim = Math.max(w, h);
            int step = maxDim > 900 ? (maxDim + 899) / 900 : 1;
            int sw = Math.max(1, w / step);
            int sh = Math.max(1, h / step);
            int[] work = (step == 1) ? lum : subsampleLuminance(lum, w, h, step, sw, sh);
            int totalPx = sw * sh;
            int darkPx = 0;
            int brightPx = 0;
            for (int i = 0; i < totalPx; i++) {
                int v = work[i];
                if (v < 185) darkPx++;
                if (v >= 205) brightPx++;
            }
            boolean hasBarcode = QlSymbology.hasBarcode1D(work, sw, sh, 0, 0, sw - 1, sh - 1)
                    || QlSymbology.hasMatrixCode2D(work, sw, sh, 0, 0, sw - 1, sh - 1);
            if (hasBarcode && darkPx * 100L <= totalPx * 45L && brightPx * 100L >= totalPx * 40L
                    && !QlHalftone.isPredominantlyPhoto(work, sw, sh)) {
                return new AutoLayoutTransform(tf.rotDeg, false, false, 1.0f);
            }
        }
        return new AutoLayoutTransform(lockedAutoRotDeg, false, false, 1.0f);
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
            // Reject thick dark UI slabs masquerading as horizontal border lines.
            if (gEnd - gStart <= 16) {
                hLines.add(new int[]{(gStart + gEnd) / 2, gX0, gX1});
            }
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
     * Returns true when the inspected page/crop is QR-dominant (a 2D QR/matrix code is the
     * primary scannable subject rather than a small incidental corner QR on a full shipping label):
     *   - At least one 2D matrix/QR code is detected, AND
     *   - Either there is no 1D barcode and the largest QR covers >= 6% of the content box, OR
     *     the largest QR covers >= 20% of the content box even when a 1D barcode is also present.
     */
    public static boolean isQrDominantPrint(int[] lum, int w, int h, int[] candBox) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) return false;
        int x0 = 0;
        int y0 = 0;
        int x1 = w - 1;
        int y1 = h - 1;
        if (candBox != null && candBox.length >= 4) {
            x0 = Math.max(0, Math.min(w - 1, candBox[0]));
            y0 = Math.max(0, Math.min(h - 1, candBox[1]));
            x1 = Math.max(x0, Math.min(w - 1, candBox[2]));
            y1 = Math.max(y0, Math.min(h - 1, candBox[3]));
        }
        long boxArea = (long) Math.max(1, x1 - x0 + 1) * (long) Math.max(1, y1 - y0 + 1);
        List<int[]> qrs = QlSymbology.findMatrixCodes2D(lum, w, h, x0, y0, x1, y1);
        if (qrs.isEmpty()) return false;
        long maxQrArea = 0L;
        for (int[] q : qrs) {
            long qa = (long) Math.max(1, q[2] - q[0] + 1) * (long) Math.max(1, q[3] - q[1] + 1);
            if (qa > maxQrArea) maxQrArea = qa;
        }
        boolean has1D = QlSymbology.hasBarcode1D(lum, w, h, x0, y0, x1, y1);
        return (!has1D && maxQrArea * 100L >= boxArea * 6L)
                || (maxQrArea * 100L >= boxArea * 20L);
    }

    /**
     * Returns true when a wide/large label (>= 900 dots / 3" on its shorter side at 300 dpi)
     * would have to be scaled below 65% to fit onto the loaded medium even in its best orientation.
     * Used solely to guide Smart Auto default scope selection (favoring QR Code over a heavily
     * shrunken full label when a QR is present), never to display a warning banner.
     */
    public static boolean wouldHeavilyShrinkLabel(int contentW300, int contentH300,
                                                  int printablePx, int areaRows,
                                                  boolean dieCut, boolean autoLength) {
        if (contentW300 <= 0 || contentH300 <= 0 || printablePx <= 0) return false;
        int shortSide = Math.min(contentW300, contentH300);
        if (shortSide < 900) return false;
        float bestScale;
        if (!dieCut && autoLength) {
            bestScale = printablePx / (float) shortSide;
        } else {
            if (areaRows <= 0) return false;
            float s0 = Math.min(printablePx / (float) contentW300, areaRows / (float) contentH300);
            float s90 = Math.min(printablePx / (float) contentH300, areaRows / (float) contentW300);
            bestScale = Math.max(s0, s90);
        }
        return bestScale < 0.65f;
    }

    /**
     * Recommends the default print scope for Smart (Auto) mode:
     * - Natural non-label photos (keepPhoto == true) -> SCOPE_FULL_PAGE
     * - Small tape / compact medium with a 2D QR/matrix code -> SCOPE_BARCODE_QR_ONLY
     * - QR-dominant print or wide label that would heavily shrink onto narrow media -> SCOPE_BARCODE_QR_ONLY
     * - Detected shipping/return label -> SCOPE_LABELS_ONLY
     * - Otherwise -> SCOPE_FULL_PAGE
     */
    public static int recommendSmartScope(boolean keepPhoto, boolean hasLabel,
                                          boolean hasQr, boolean smallMedium) {
        return recommendSmartScope(keepPhoto, hasLabel, hasQr, smallMedium, false, false);
    }

    public static int recommendSmartScope(boolean keepPhoto, boolean hasLabel,
                                          boolean hasQr, boolean smallMedium,
                                          boolean qrDominant, boolean heavyShrink) {
        if (keepPhoto) return SCOPE_FULL_PAGE;
        if (hasQr && (smallMedium || qrDominant || heavyShrink || !hasLabel)) {
            return SCOPE_BARCODE_QR_ONLY;
        }
        return hasLabel ? SCOPE_LABELS_ONLY : SCOPE_FULL_PAGE;
    }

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
        if ((handleMask & CROP_HANDLE_MOVE) != 0) {
            float shiftU = Math.max(-u0, Math.min(1f - u1, duRot));
            float shiftV = Math.max(-v0, Math.min(1f - v1, dvRot));
            u0 += shiftU;
            u1 += shiftU;
            v0 += shiftV;
            v1 += shiftV;
        } else {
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
        }
        float[] unrot = unrotateNormalizedCrop(new float[]{u0, v0, u1, v1}, rotDeg);
        unrot[0] = Math.max(0f, Math.min(1f - minS, unrot[0]));
        unrot[1] = Math.max(0f, Math.min(1f - minS, unrot[1]));
        unrot[2] = Math.max(unrot[0] + minS, Math.min(1f, unrot[2]));
        unrot[3] = Math.max(unrot[1] + minS, Math.min(1f, unrot[3]));
        return unrot;
    }

    /**
     * Computes an adaptive context zoom factor [1.0 .. 6.0] for a rotated normalized crop
     * [u0, v0, u1, v1] so small QR codes or fine details (5%-12% of a large page) fill
     * ~38-55% of the preview canvas with surrounding page context rather than shrinking tiny.
     */
    public static float computeAdaptiveCropZoom(float[] rotNorm) {
        if (rotNorm == null || rotNorm.length < 4) return 1.0f;
        float cw = Math.max(0.02f, Math.min(1.0f, rotNorm[2] - rotNorm[0]));
        float ch = Math.max(0.02f, Math.min(1.0f, rotNorm[3] - rotNorm[1]));
        float maxSpan = Math.max(cw, ch);
        float winSpan = Math.min(1.0f, Math.max((float) Math.pow(maxSpan, 0.62), maxSpan * 1.80f));
        float zoom = 1.0f / Math.max(0.165f, winSpan);
        return Math.max(1.0f, Math.min(6.0f, zoom));
    }

    /**
     * Computes a preview-preserving isotropic crop zoom factor [1.0 .. 32.0] so that:
     *  1) Clicking a crop handle makes the cropped QR/detail only slightly smaller (~82% of its
     *     resting preview size restW x restH) to reveal a comfortable 4-side page-context halo.
     *  2) Moving any handle outward immediately and smoothly zooms out proportionally toward 1.0x
     *     across all 4 directions, even for tiny 3%-5% QR codes on full pages.
     */
    public static float computePreviewPreservingCropZoom(
            float[] rotNorm, float baseW, float baseH,
            float restW, float restH, float maxBoxW, float maxBoxH) {
        if (rotNorm == null || rotNorm.length < 4 || baseW <= 1f || baseH <= 1f) return 1.0f;
        float cw = Math.max(0.02f, Math.min(1.0f, rotNorm[2] - rotNorm[0]));
        float ch = Math.max(0.02f, Math.min(1.0f, rotNorm[3] - rotNorm[1]));
        float unzoomedW = Math.max(1f, cw * baseW);
        float unzoomedH = Math.max(1f, ch * baseH);

        float boxW = Math.max(1f, maxBoxW);
        float boxH = Math.max(1f, maxBoxH);
        float targetFrac = 0.82f;
        if (restW > 1f && restH > 1f) {
            float restRatio = Math.max(restW / boxW, restH / boxH);
            targetFrac = Math.max(0.72f, Math.min(0.90f, 0.82f * restRatio));
        }
        float targetBoxW = boxW * targetFrac;
        float targetBoxH = boxH * targetFrac;
        float zoom = Math.min(targetBoxW / unzoomedW, targetBoxH / unzoomedH);
        return Math.max(1.0f, Math.min(32.0f, zoom));
    }

    /**
     * Computes a smooth, linear, non-accelerating continuous edge-pull delta in normalized page
     * units for one axis. Requires the finger both to lie inside the outer edgeZonePx and to have
     * pulled outward past pullAnchorPx by at least deadzonePx; ramps linearly from 0 up to
     * maxHoldSpeedPxPerSec (no step jump or quadratic surge), subtracts active outward finger
     * velocity so crossing into the zone never double-counts, and scales by baseSpanPx * zoom^0.72
     * so zoom-out maintains a steady, non-startling pace from high zoom down to 1.0x.
     */
    public static float computeLinearEdgePullDelta(
            float touchPosPx, float pullAnchorPx, float viewSpanPx,
            boolean negativeEdge, float edgeZonePx, float deadzonePx, float rampSpanPx,
            float maxHoldSpeedPxPerSec, float outwardFingerSpeedPxPerSec,
            float baseSpanPx, float currentZoom, float dtSec) {
        if (viewSpanPx <= 1f || baseSpanPx <= 1f || rampSpanPx <= 1f || dtSec <= 0f) return 0f;
        float distIntoZone = negativeEdge
                ? (edgeZonePx - touchPosPx)
                : (touchPosPx - (viewSpanPx - edgeZonePx));
        if (distIntoZone <= 0f) return 0f;

        float pullPastAnchor = negativeEdge
                ? ((pullAnchorPx - deadzonePx) - touchPosPx)
                : (touchPosPx - (pullAnchorPx + deadzonePx));
        if (pullPastAnchor <= 0f) return 0f;

        float effPull = Math.min(distIntoZone, pullPastAnchor);
        float u = Math.max(0f, Math.min(1f, effPull / rampSpanPx));
        float targetSpeedPx = maxHoldSpeedPxPerSec * u;
        float netHoldSpeedPx = Math.max(0f, targetSpeedPx - Math.max(0f, outwardFingerSpeedPxPerSec));
        if (netHoldSpeedPx <= 0f) return 0f;

        float effSpanPx = Math.max(1f, baseSpanPx * (float) Math.pow(Math.max(1f, currentZoom), 0.72));
        float mag = (netHoldSpeedPx * dtSec) / effSpanPx;
        return negativeEdge ? -mag : mag;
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
        return refinePredictedLabelBox(lum, w, h, px0, py0, px1, py1, SourceHints.UNKNOWN);
    }

    public static int[] refinePredictedLabelBox(int[] lum, int w, int h,
                                                int px0, int py0, int px1, int py1,
                                                SourceHints hints) {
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
        if (isDigitalUiFrame(lum, w, h, hints)) {
            boolean allowPhoneOsd = (hints == null || hints.mayHavePhoneOsd());
            int[] cardSnap = refineDigitalCardCrop(lum, w, h, cx0, cy0, cx1, cy1, allowPhoneOsd);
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
        return scoreNeuralCandidate(lum, w, h, refined, rawConf, SourceHints.UNKNOWN);
    }

    public static float scoreNeuralCandidate(int[] lum, int w, int h, int[] refined, float rawConf,
                                             SourceHints hints) {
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
        } else if (isDigitalUiFrame(lum, w, h, hints) && !hasSym) {
            if (rawConf < 0.88f || detectFramedLabels(lum, w, h).isEmpty()) return -1f;
        }
        if (rawConf >= 0.68f) {
            return rawConf + (hasSym ? 0.18f : 0f);
        }
        return hasSym ? (rawConf + 0.20f) : -1f;
    }

    /**
     * Container-level check: true when the outer frame is a digital UI screen (screenshot/webpage)
     * rather than a physical camera photograph. Camera EXIF always returns false; confirmed
     * screenshot/webpage hints return true; stripped/unknown sources fall back to pixels.
     */
    public static boolean isDigitalUiFrame(int[] lum, int w, int h, SourceHints hints) {
        if (hints != null && hints.hasCameraExif) return false;
        if (hints != null && hints.isDigitalContainer()) return true;
        return isAxisAlignedDigitalScreen(lum, w, h);
    }

    /**
     * Content-level check evaluated on the detected label crop itself: true only when the label
     * content is flat, axis-aligned digital/vector graphics. Camera EXIF always returns false;
     * screenshots of tilted/curled parcel photos return false on the label crop so 3D dewarp,
     * deskew, and Sauvola still run, while flat modal QR cards and vector PDFs return true.
     */
    public static boolean isFlatAxisAlignedContent(int[] cropLum, int cw, int ch, SourceHints hints) {
        if (hints != null && hints.hasCameraExif) return false;
        return isAxisAlignedDigitalScreen(cropLum, cw, ch);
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
                                               int cx0, int cy0, int cx1, int cy1,
                                               boolean allowPhoneOsd) {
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
        int[] edgePill = allowPhoneOsd ? detectFloatingEdgeOverlayPill(lum, w, h, cardTop, cardBot) : null;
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
        return shouldKeepFullPhotoInSmartAuto(lum, w, h, candidateLabel, -1f, SourceHints.UNKNOWN);
    }

    public static boolean shouldKeepFullPhotoInSmartAuto(int[] lum, int w, int h,
                                                         int[] candidateLabel, float neuralConf) {
        return shouldKeepFullPhotoInSmartAuto(lum, w, h, candidateLabel, neuralConf, SourceHints.UNKNOWN);
    }

    public static boolean shouldKeepFullPhotoInSmartAuto(int[] lum, int w, int h,
                                                         int[] candidateLabel, float neuralConf,
                                                         SourceHints hints) {
        if (lum == null || w < 64 || h < 64 || lum.length < w * h) return false;
        boolean fullPhoto = isPredominantlyPhoto(lum, w, h);
        // Handle screenshots of normal photos (e.g. viewed inside dark/light gallery or chat bars):
        // check the central 60% viewport when the outer frame is known to be a digital container.
        if (!fullPhoto && hints != null && hints.isDigitalContainer() && h >= 160) {
            int vy0 = h / 5;
            int vy1 = (h * 4) / 5;
            int vh = vy1 - vy0;
            if (vh >= 64) {
                int[] center = new int[w * vh];
                System.arraycopy(lum, vy0 * w, center, 0, w * vh);
                fullPhoto = isPredominantlyPhoto(center, w, vh);
            }
        }
        if (!fullPhoto) return false;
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
