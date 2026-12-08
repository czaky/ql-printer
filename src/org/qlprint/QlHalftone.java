package org.qlprint;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.qlprint.BrotherRaster.*;

/** Pure-Java illumination normalization, Sauvola shadow recovery, adaptive tile halftoning, Atkinson dithering, and 2-color packing. */
public final class QlHalftone {
    private QlHalftone() {}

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

    static int percentileFromHist(int[] hist, long total, int pct) {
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

        // Step 2 & 3: configurable micro-contrast + combined thermal dot-gain gamma & continuous darkness LUT
        // Default threshold=70% -> thresholdByte=76 -> delta=0 (neutral, bit-identical to default gamma LUT)
        int delta = thresholdByte - 76;
        int sharpPct = cfg.sharpenPct;
        int[] lut = cfg.gammaLut;
        int[] toneLut = new int[256];
        if (delta == 0) {
            System.arraycopy(lut, 0, toneLut, 0, 256);
        } else if (delta > 0) {
            // Lighter (percent < 70%, delta up to +153 at 10%): smooth continuous highlight-safe lift
            double lightFrac = 0.78 * Math.pow(Math.min(1.0, delta / 153.0), 1.35);
            for (int i = 0; i < 256; i++) {
                int m = lut[i];
                if (m > 0 && m < 255) {
                    m = Math.min(254, m + (int) Math.round((255 - m) * lightFrac));
                }
                toneLut[i] = m;
            }
        } else {
            // Darker (percent > 70%, -delta up to 64 at 95%): rich midtone/shadow darkening, pure paper white stays clean
            double darkFrac = Math.min(0.75, ((-delta) / 64.0) * 0.72);
            for (int i = 0; i < 256; i++) {
                int m = lut[i];
                if (m > 0 && m < 252) {
                    m = Math.max(1, (int) Math.round(m * (1.0 - darkFrac)));
                } else if (m >= 252 && m < 255) {
                    m = Math.max(1, m - (int) Math.round((255 - m) * 6.0 * darkFrac));
                }
                toneLut[i] = m;
            }
        }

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
                work[rowOff + x] = toneLut[v];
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
                int blkNeighbors = 0;
                int prevX = x - dx;
                if (prevX >= 0 && prevX < w
                        && (tileClass == null || tileClass[tyRow + (prevX >> 4)] == TILE_PHOTO)) {
                    int pfx = w - 1 - prevX;
                    if ((out[base + (pfx >> 3)] & (0x80 >> (pfx & 7))) != 0) blkNeighbors++;
                }
                if (y > 0) {
                    int prevBase = (y - 1) * bpr;
                    int tyPrev = ((y - 1) >> 4) * tw;
                    for (int nx = Math.max(0, x - 1); nx <= Math.min(w - 1, x + 1); nx++) {
                        if (tileClass == null || tileClass[tyPrev + (nx >> 4)] == TILE_PHOTO) {
                            int nfx = w - 1 - nx;
                            if ((out[prevBase + (nfx >> 3)] & (0x80 >> (nfx & 7))) != 0) blkNeighbors++;
                        }
                    }
                }
                int newVal;
                if (oldVal < 128) {
                    int fx = w - 1 - x;
                    out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                    newVal = (blkNeighbors == 0 && oldVal > 32) ? 22 : 0;
                } else {
                    newVal = (blkNeighbors >= 3 && oldVal < 245)
                            ? (255 - (blkNeighbors - 2) * 22) : 255;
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
            if (tuning != null && Math.abs(tuning.gamma - HalftoneTuning.DEFAULT_GAMMA) > 0.01) {
                int[] glut = tuning.gammaLut;
                for (int i = 0, n = w * h; i < n; i++) {
                    int v = work[i];
                    if (v > 0 && v < 255) work[i] = glut[v];
                }
            }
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

    private static final int[] THERMAL_PREVIEW_LUT = buildThermalPreviewLut();

    private static int[] buildThermalPreviewLut() {
        int[] lut = new int[256];
        lut[0] = 0;
        lut[255] = 255;
        final double f0 = 0.27;
        final double p = 1.70;
        final double k = 0.60;
        for (int i = 1; i < 255; i++) {
            double fw = i / 255.0;
            if (fw <= f0) {
                lut[i] = 0;
            } else {
                double u = (fw - f0) / (1.0 - f0);
                double a = Math.pow(u, p);
                double b = Math.pow((1.0 - u) * k, p);
                int v = (int) Math.round(255.0 * (a / (a + b)));
                lut[i] = v < 0 ? 0 : (v > 255 ? 255 : v);
            }
        }
        return lut;
    }

    /** Forward physical direct-thermal tone transfer curve T(fw) calibrated on QL-1110NWB DK media. */
    public static int thermalPreviewTone(int v) {
        return THERMAL_PREVIEW_LUT[v < 0 ? 0 : (v > 255 ? 255 : v)];
    }

    /**
     * Anti-aliased preview downsampler for 1-bit dithered / 2-color thermal bitmaps.
     *
     * <p>A 1-bit Floyd-Steinberg dithered bitmap concentrates quantization energy at the Nyquist
     * checkerboard frequency (f = 0.5 cycles/px). Standard GPU bilinear or mipmap downsampling at
     * fractional ratios (e.g. 696 px -> 575 px, scale ~0.83x) aliases that checkerboard into a
     * strong Moiré beat pattern. Applying a separable [1, 2, 1] / 4 binomial pre-filter
     * (whose frequency response H(w) = cos^2(w/2) has an exact zero at Nyquist H(pi) = 0 while
     * preserving 100% of DC tone H(0) = 1) followed by continuous box-area resampling and the
     * calibrated direct-thermal S-curve eliminates Moiré while matching physical paper tone.
     */
    public static int[] downsamplePreviewArgb(int[] srcArgb, int srcW, int srcH,
                                              int dstW, int dstH) {
        if (srcArgb == null || srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0
                || srcArgb.length < srcW * srcH) {
            throw new IllegalArgumentException("Invalid preview downsample dimensions");
        }
        int srcLen = srcW * srcH;

        boolean hasColor = false;
        for (int i = 0; i < srcLen; i++) {
            int p = srcArgb[i];
            int r = (p >> 16) & 0xff;
            int g = (p >> 8) & 0xff;
            int b = p & 0xff;
            if (r != g || g != b) {
                hasColor = true;
                break;
            }
        }

        float maxRatio = Math.max((float) srcW / (float) dstW, (float) srcH / (float) dstH);
        int binomialPasses = (maxRatio <= 1.0f) ? 1 : (maxRatio <= 1.8f ? 4 : 2);

        if (!hasColor) {
            int[] gray = new int[srcLen];
            for (int i = 0; i < srcLen; i++) {
                gray[i] = srcArgb[i] & 0xff;
            }
            applyBinomialFilter(gray, srcW, srcH, binomialPasses);
            int[] resampled = (dstW == srcW && dstH == srcH)
                    ? gray : boxAreaResamplePlane(gray, srcW, srcH, dstW, dstH);
            int[] out = new int[dstW * dstH];
            for (int i = 0; i < out.length; i++) {
                int v = thermalPreviewTone(resampled[i]);
                out[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
            return out;
        }

        int[] rPlane = new int[srcLen];
        int[] gPlane = new int[srcLen];
        int[] bPlane = new int[srcLen];
        for (int i = 0; i < srcLen; i++) {
            int p = srcArgb[i];
            rPlane[i] = (p >> 16) & 0xff;
            gPlane[i] = (p >> 8) & 0xff;
            bPlane[i] = p & 0xff;
        }
        applyBinomialFilter(rPlane, srcW, srcH, binomialPasses);
        applyBinomialFilter(gPlane, srcW, srcH, binomialPasses);
        applyBinomialFilter(bPlane, srcW, srcH, binomialPasses);
        int[] rOut = (dstW == srcW && dstH == srcH)
                ? rPlane : boxAreaResamplePlane(rPlane, srcW, srcH, dstW, dstH);
        int[] gOut = (dstW == srcW && dstH == srcH)
                ? gPlane : boxAreaResamplePlane(gPlane, srcW, srcH, dstW, dstH);
        int[] bOut = (dstW == srcW && dstH == srcH)
                ? bPlane : boxAreaResamplePlane(bPlane, srcW, srcH, dstW, dstH);
        int[] out = new int[dstW * dstH];
        for (int i = 0; i < out.length; i++) {
            int r = rOut[i];
            int g = gOut[i];
            int b = bOut[i];
            int gb = (g + b) >> 1;
            double fRed = Math.max(0.0, Math.min(1.0, (r - gb) / 164.0));
            if (fRed >= 0.995) {
                out[i] = 0xFFD32F2F;
            } else {
                double rem = 1.0 - fRed;
                int whiteIdx = (int) Math.round(Math.max(0.0, Math.min(255.0, (gb - 47.0 * fRed) / rem)));
                double fWhite = thermalPreviewTone(whiteIdx) / 255.0;
                double w = rem * fWhite;
                int ro = Math.max(0, Math.min(255, (int) Math.round(255.0 * w + 211.0 * fRed)));
                int go = Math.max(0, Math.min(255, (int) Math.round(255.0 * w + 47.0 * fRed)));
                int bo = Math.max(0, Math.min(255, (int) Math.round(255.0 * w + 47.0 * fRed)));
                out[i] = 0xFF000000 | (ro << 16) | (go << 8) | bo;
            }
        }
        return out;
    }

    /** Separable [1, 2, 1] / 4 binomial low-pass filter (exact Nyquist null, DC gain = 1). */
    private static void applyBinomialFilter(int[] plane, int w, int h, int passes) {
        int[] tmp = new int[w * h];
        for (int pass = 0; pass < passes; pass++) {
            // Horizontal pass: plane -> tmp
            for (int y = 0; y < h; y++) {
                int row = y * w;
                if (w == 1) {
                    tmp[row] = plane[row];
                    continue;
                }
                tmp[row] = (plane[row] * 3 + plane[row + 1] + 2) >> 2;
                for (int x = 1; x < w - 1; x++) {
                    tmp[row + x] = (plane[row + x - 1] + (plane[row + x] << 1)
                            + plane[row + x + 1] + 2) >> 2;
                }
                tmp[row + w - 1] = (plane[row + w - 2] + plane[row + w - 1] * 3 + 2) >> 2;
            }
            // Vertical pass: tmp -> plane
            if (h == 1) {
                System.arraycopy(tmp, 0, plane, 0, w);
                continue;
            }
            for (int x = 0; x < w; x++) {
                plane[x] = (tmp[x] * 3 + tmp[w + x] + 2) >> 2;
            }
            for (int y = 1; y < h - 1; y++) {
                int rPrev = (y - 1) * w;
                int rCur = y * w;
                int rNext = (y + 1) * w;
                for (int x = 0; x < w; x++) {
                    plane[rCur + x] = (tmp[rPrev + x] + (tmp[rCur + x] << 1)
                            + tmp[rNext + x] + 2) >> 2;
                }
            }
            int last = (h - 1) * w;
            int prevLast = (h - 2) * w;
            for (int x = 0; x < w; x++) {
                plane[last + x] = (tmp[prevLast + x] + tmp[last + x] * 3 + 2) >> 2;
            }
        }
    }

    /** Separable continuous box-area resampling of a single 0..255 channel plane. */
    private static int[] boxAreaResamplePlane(int[] src, int srcW, int srcH, int dstW, int dstH) {
        // Horizontal resample: srcW x srcH -> dstW x srcH (float intermediate preserves fractional tone)
        float[] horiz = new float[dstW * srcH];
        int[] xStart = new int[dstW];
        int[] xEnd = new int[dstW];
        float[] xFirstW = new float[dstW];
        float[] xLastW = new float[dstW];
        float[] xInvSpan = new float[dstW];
        double scaleX = (double) srcW / (double) dstW;
        for (int dx = 0; dx < dstW; dx++) {
            double sx0 = dx * scaleX;
            double sx1 = (dx + 1) * scaleX;
            int ix0 = (int) Math.floor(sx0);
            int ix1 = (int) Math.ceil(sx1) - 1;
            if (ix0 < 0) ix0 = 0;
            if (ix1 >= srcW) ix1 = srcW - 1;
            if (ix1 < ix0) ix1 = ix0;
            xStart[dx] = ix0;
            xEnd[dx] = ix1;
            if (ix0 == ix1) {
                xFirstW[dx] = (float) (sx1 - sx0);
                xLastW[dx] = 0f;
            } else {
                xFirstW[dx] = (float) ((ix0 + 1) - sx0);
                xLastW[dx] = (float) (sx1 - ix1);
            }
            xInvSpan[dx] = (float) (1.0 / Math.max(1e-6, sx1 - sx0));
        }

        for (int y = 0; y < srcH; y++) {
            int srcRow = y * srcW;
            int hRow = y * dstW;
            for (int dx = 0; dx < dstW; dx++) {
                int ix0 = xStart[dx];
                int ix1 = xEnd[dx];
                if (ix0 == ix1) {
                    horiz[hRow + dx] = src[srcRow + ix0];
                } else {
                    float sum = src[srcRow + ix0] * xFirstW[dx]
                            + src[srcRow + ix1] * xLastW[dx];
                    for (int ix = ix0 + 1; ix < ix1; ix++) {
                        sum += src[srcRow + ix];
                    }
                    horiz[hRow + dx] = sum * xInvSpan[dx];
                }
            }
        }

        // Vertical resample: dstW x srcH -> dstW x dstH
        int[] out = new int[dstW * dstH];
        double scaleY = (double) srcH / (double) dstH;
        for (int dy = 0; dy < dstH; dy++) {
            double sy0 = dy * scaleY;
            double sy1 = (dy + 1) * scaleY;
            int iy0 = (int) Math.floor(sy0);
            int iy1 = (int) Math.ceil(sy1) - 1;
            if (iy0 < 0) iy0 = 0;
            if (iy1 >= srcH) iy1 = srcH - 1;
            if (iy1 < iy0) iy1 = iy0;
            int outRow = dy * dstW;
            if (iy0 == iy1) {
                int hRow = iy0 * dstW;
                for (int dx = 0; dx < dstW; dx++) {
                    int v = Math.round(horiz[hRow + dx]);
                    out[outRow + dx] = v < 0 ? 0 : (v > 255 ? 255 : v);
                }
            } else {
                float wFirst = (float) ((iy0 + 1) - sy0);
                float wLast = (float) (sy1 - iy1);
                float invSpan = (float) (1.0 / Math.max(1e-6, sy1 - sy0));
                int row0 = iy0 * dstW;
                int row1 = iy1 * dstW;
                for (int dx = 0; dx < dstW; dx++) {
                    float sum = horiz[row0 + dx] * wFirst + horiz[row1 + dx] * wLast;
                    for (int iy = iy0 + 1; iy < iy1; iy++) {
                        sum += horiz[iy * dstW + dx];
                    }
                    int v = Math.round(sum * invSpan);
                    out[outRow + dx] = v < 0 ? 0 : (v > 255 ? 255 : v);
                }
            }
        }
        return out;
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
}
