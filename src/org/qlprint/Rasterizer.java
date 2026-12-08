package org.qlprint;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.pdf.PdfRenderer;
import android.os.Build;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.style.StyleSpan;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Converts PDF pages and bitmaps into packed raster lines for the Brother protocol.
 *
 * Processing steps:
 *   1. Render PDF page at 300 dpi (or accept a Bitmap directly)
 *   2. Optional auto-crop: detects the densest content block (e.g. a shipping
 *      label on an A4 page) and trims it with a 2 mm margin
 *   3. Orientation: Best-Fill auto, or forced Portrait (0 deg) / Landscape (90 deg)
 *   4. Scaling (auto-length: follow document; fixed formats: fit inside)
 *   5. Sharp threshold (barcodes/text) or Atkinson dithering (photos/logos),
 *      horizontal mirror, MSB-first bit packing
 */
public final class Rasterizer {

    public static final int ROTATE_AUTO = 0;
    public static final int ROTATE_PORTRAIT = 1;  // 0 deg
    public static final int ROTATE_LANDSCAPE = 2; // 90 deg
    public static final int ROTATE_180 = 3;       // 180 deg
    public static final int ROTATE_270 = 4;       // 270 deg

    private Rasterizer() {
    }

    /** A rendered page: packed raster rows, optional red layer, row count, summary, and warning. */
    public static class PageRaster {
        public final byte[] data;
        public final byte[] redData;
        public final int rows;
        public final String info;
        public final String warning;
        public final int shrinkPct;
        public final boolean autoUnstretched;
        public final float[] normCrop;
        public final int rotDeg;
        public final float drawnFracW;
        public final float drawnFracH;

        PageRaster(byte[] data, byte[] redData, int rows, String info, String warning,
                   int shrinkPct, boolean autoUnstretched) {
            this(data, redData, rows, info, warning, shrinkPct, autoUnstretched,
                    new float[]{0f, 0f, 1f, 1f}, 0, 1f, 1f);
        }

        PageRaster(byte[] data, byte[] redData, int rows, String info, String warning,
                   int shrinkPct, boolean autoUnstretched,
                   float[] normCrop, int rotDeg, float drawnFracW, float drawnFracH) {
            this.data = data;
            this.redData = redData;
            this.rows = rows;
            this.info = info;
            this.warning = warning;
            this.shrinkPct = shrinkPct;
            this.autoUnstretched = autoUnstretched;
            this.normCrop = (normCrop != null && normCrop.length >= 4)
                    ? normCrop : new float[]{0f, 0f, 1f, 1f};
            this.rotDeg = ((rotDeg % 360) + 360) % 360;
            this.drawnFracW = Math.max(0.05f, Math.min(1f, drawnFracW));
            this.drawnFracH = Math.max(0.05f, Math.min(1f, drawnFracH));
        }
    }

    /** QL-series row limits in dots (approx. 25.5 mm to 3 m). */
    public static final int MIN_ROWS = 301;
    public static final int MAX_ROWS = 35433;

    // ---- Auto-crop detection parameters (300 dpi) ----
    private static final int CROP_DARK = 200;
    private static final int CROP_GAP_PX = 150;
    private static final int CROP_MARGIN_PX = 24;
    private static final int CROP_MIN_INK = 5;

    /** Converts a crop margin in millimeters (0..10 mm) to 300-dpi pixels (2 mm = 24 px). */
    public static int cropMarginMmToPx(int marginMm) {
        int clamped = Math.max(0, Math.min(10, marginMm));
        return Math.round(clamped * 300f / 25.4f);
    }

    private static final float RENDER_SCALE = 300f / 72f;

    private static int lum(int p) {
        return ((p >> 16 & 0xff) * 30 + (p >> 8 & 0xff) * 59 + (p & 0xff) * 11) / 100;
    }

    private static long[] rowInkProfile(Bitmap bmp) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        long[] rowInk = new long[h];
        int[] line = new int[w];
        for (int y = 0; y < h; y++) {
            bmp.getPixels(line, 0, w, 0, y, w, 1);
            long c = 0;
            for (int x = 0; x < w; x++) {
                if (lum(line[x]) < CROP_DARK) c++;
            }
            rowInk[y] = (c >= CROP_MIN_INK) ? c : 0;
        }
        return rowInk;
    }

    private static int[] xExtent(Bitmap bmp, int y0, int y1) {
        int w = bmp.getWidth();
        int minX = Integer.MAX_VALUE;
        int maxX = -1;
        int[] line = new int[w];
        for (int y = y0; y <= y1; y++) {
            bmp.getPixels(line, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                if (lum(line[x]) < CROP_DARK) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                }
            }
        }
        return (maxX < 0) ? null : new int[]{minX, maxX};
    }

    private static int[] cropRectForRows(Bitmap bmp, int y0, int y1, boolean rejectFullPage, int marginPx) {
        int[] xe = xExtent(bmp, y0, y1);
        if (xe == null) return null;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int m = Math.max(0, marginPx);
        int cx0 = Math.max(0, xe[0] - m);
        int cx1 = Math.min(w - 1, xe[1] + m);
        int cy0 = Math.max(0, y0 - m);
        int cy1 = Math.min(h - 1, y1 + m);
        if (rejectFullPage && cx0 == 0 && cy0 == 0 && cx1 >= w - 1 && cy1 >= h - 1) return null;
        return new int[]{cx0, cy0, cx1, cy1};
    }

    private static final class PageLum {
        final int[] lum;
        final int w;
        final int h;
        final int step;

        PageLum(int[] lum, int w, int h, int step) {
            this.lum = lum;
            this.w = w;
            this.h = h;
            this.step = step;
        }
    }

    /** Subsamples a 300-dpi page bitmap to <= 1800 px max dim (~150 dpi) so 1D barcodes stay crisp. */
    private static PageLum subsampleForLayout(Bitmap page300) {
        int w = page300.getWidth();
        int h = page300.getHeight();
        int maxDim = Math.max(w, h);
        int step = maxDim > 1800 ? (maxDim + 1799) / 1800 : 1;
        int sw = Math.max(1, w / step);
        int sh = Math.max(1, h / step);
        int[] lum = new int[sw * sh];
        int[] line = new int[w];
        for (int y = 0; y < sh; y++) {
            int sy = Math.min(h - 1, y * step);
            page300.getPixels(line, 0, w, 0, sy, w, 1);
            int base = y * sw;
            for (int x = 0; x < sw; x++) {
                lum[base + x] = lum(line[Math.min(w - 1, x * step)]);
            }
        }
        return new PageLum(lum, sw, sh, step);
    }

    private static int[] mapSubRect(int[] box, int step, int w, int h, int pad) {
        int fx0 = Math.max(0, box[0] * step - pad);
        int fy0 = Math.max(0, box[1] * step - pad);
        int fx1 = Math.min(w - 1, box[2] * step + step - 1 + pad);
        int fy1 = Math.min(h - 1, box[3] * step + step - 1 + pad);
        return new int[]{fx0, fy0, fx1, fy1};
    }

    private static int[] mapCutLines(int[] subCuts, int step, int h) {
        if (subCuts == null || subCuts.length < 2) return new int[0];
        int[] out = new int[subCuts.length];
        for (int i = 0; 2 * i + 1 < subCuts.length; i++) {
            out[2 * i] = Math.max(0, subCuts[2 * i] * step);
            out[2 * i + 1] = Math.min(h - 1, subCuts[2 * i + 1] * step + step - 1);
        }
        return out;
    }

    private static long rectInk(PageLum pl, int[] r) {
        long ink = 0;
        for (int y = Math.max(0, r[1]); y <= Math.min(pl.h - 1, r[3]); y++) {
            int base = y * pl.w;
            for (int x = Math.max(0, r[0]); x <= Math.min(pl.w - 1, r[2]); x++) {
                if (pl.lum[base + x] < CROP_DARK) ink++;
            }
        }
        return ink;
    }

    private static int pickBestRowBlock(long[] rowInk, int[] blocks, PageLum pl) {
        int count = blocks.length / 2;
        if (count == 0) return -1;
        if (count == 1) return 0;
        long[] inks = new long[count];
        boolean[] hasBc = new boolean[count];
        long maxInk = 0;
        boolean anyBc = false;
        for (int i = 0; i < count; i++) {
            int y0 = blocks[2 * i], y1 = blocks[2 * i + 1];
            long s = 0;
            for (int y = y0; y <= y1; y++) s += rowInk[y];
            inks[i] = s;
            if (s > maxInk) maxInk = s;
            if (pl != null) {
                int sy0 = Math.max(0, y0 / pl.step);
                int sy1 = Math.min(pl.h - 1, y1 / pl.step);
                hasBc[i] = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, 0, sy0, pl.w - 1, sy1);
                if (hasBc[i]) anyBc = true;
            }
        }
        if (anyBc && maxInk > 0) {
            int best = -1;
            long bestInk = -1;
            for (int i = 0; i < count; i++) {
                if (hasBc[i] && inks[i] * 4 >= maxInk && inks[i] > bestInk) {
                    bestInk = inks[i];
                    best = i;
                }
            }
            if (best >= 0) return best;
        }
        return BrotherRaster.densestBlock(rowInk, blocks);
    }

    private static volatile QlLabelNet cachedLabelNet = null;
    private static volatile boolean labelNetTried = false;

    /** Loads the embedded INT8 QlLabelNet model from res/raw/ql_label_net.bin once (zero setup). */
    public static void initLabelNet(Context c) {
        if (cachedLabelNet != null || labelNetTried || c == null) return;
        synchronized (Rasterizer.class) {
            if (cachedLabelNet != null || labelNetTried) return;
            labelNetTried = true;
            try {
                java.io.InputStream in = c.getApplicationContext().getResources()
                        .openRawResource(R.raw.ql_label_net);
                try {
                    cachedLabelNet = QlLabelNet.load(in);
                } finally {
                    in.close();
                }
                final QlLabelNet loaded = cachedLabelNet;
                if (loaded != null) {
                    Thread t = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                loaded.warmup();
                            } catch (Throwable ignored) {
                            }
                        }
                    }, "qln7-warmup");
                    t.setDaemon(true);
                    t.setPriority(Thread.MIN_PRIORITY);
                    t.start();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** Returns the loaded on-device QlLabelNet instance, or null if unavailable. */
    public static QlLabelNet getLabelNet() {
        return cachedLabelNet;
    }

    /** Summary of detected printable regions on a page or photo for interactive UI choice chips. */
    public static final class ScopeInspection {
        public final boolean isPhoto;
        public final boolean hasLabel;
        public final boolean hasQr;
        public final boolean hasBarcode;
        public final boolean keepPhoto;
        public final boolean qrDominant;
        public final int labelW300;
        public final int labelH300;
        public final int recommendedScope;

        public ScopeInspection(boolean isPhoto, boolean hasLabel, boolean hasQr,
                               boolean hasBarcode, int recommendedScope) {
            this(isPhoto, hasLabel, hasQr, hasBarcode,
                    isPhoto && recommendedScope == BrotherRaster.SCOPE_FULL_PAGE,
                    false, 0, 0, recommendedScope);
        }

        public ScopeInspection(boolean isPhoto, boolean hasLabel, boolean hasQr,
                               boolean hasBarcode, boolean keepPhoto, int recommendedScope) {
            this(isPhoto, hasLabel, hasQr, hasBarcode, keepPhoto,
                    false, 0, 0, recommendedScope);
        }

        public ScopeInspection(boolean isPhoto, boolean hasLabel, boolean hasQr,
                               boolean hasBarcode, boolean keepPhoto,
                               boolean qrDominant, int labelW300, int labelH300,
                               int recommendedScope) {
            this.isPhoto = isPhoto;
            this.hasLabel = hasLabel;
            this.hasQr = hasQr;
            this.hasBarcode = hasBarcode;
            this.keepPhoto = keepPhoto;
            this.qrDominant = qrDominant;
            this.labelW300 = labelW300;
            this.labelH300 = labelH300;
            this.recommendedScope = recommendedScope;
        }

        public int recommendedScopeForMedia(int printablePx, int areaRows,
                                            boolean dieCut, boolean autoLength) {
            boolean small = BrotherRaster.isSmallPrintMedium(printablePx, areaRows, dieCut, autoLength);
            boolean heavyShrink = hasLabel && BrotherRaster.wouldHeavilyShrinkLabel(
                    labelW300, labelH300, printablePx, areaRows, dieCut, autoLength);
            return BrotherRaster.recommendSmartScope(
                    keepPhoto, hasLabel, hasQr, small, qrDominant, heavyShrink);
        }
    }

    /** Inspects an image/page to determine available choices (Photo/Full Page, Label, QR/Barcode). */
    public static ScopeInspection inspectScopes(Bitmap src, int cropMarginPx, int cropMode) {
        return inspectScopes(src, cropMarginPx, cropMode, 1200, 1822, true, true);
    }

    /** Media-aware scope inspection: prefers QR Code over full Label on small tapes / compact media. */
    public static ScopeInspection inspectScopes(Bitmap src, int cropMarginPx, int cropMode,
                                                int printablePx, int areaRows,
                                                boolean dieCut, boolean autoLength) {
        if (src == null || src.isRecycled() || src.getWidth() < 64 || src.getHeight() < 64) {
            return new ScopeInspection(false, false, false, false, false,
                    false, 0, 0, BrotherRaster.SCOPE_FULL_PAGE);
        }
        PageLum pl = subsampleForLayout(src);
        boolean isPhoto = BrotherRaster.isPredominantlyPhoto(pl.lum, pl.w, pl.h);
        List<int[]> qrs = BrotherRaster.findMatrixCodes2D(pl.lum, pl.w, pl.h, 0, 0, pl.w - 1, pl.h - 1);
        List<int[]> syms = BrotherRaster.findSymbologyAnchors(pl.lum, pl.w, pl.h);
        boolean hasQr = !qrs.isEmpty();
        boolean hasBarcode = syms.size() > qrs.size();

        QlLabelNet.Detection[] hArr = new QlLabelNet.Detection[1];
        int[] lbl = detectCrop(src, cropMarginPx, cropMode, hArr, cropMode == BrotherRaster.CROP_CLASSIC);
        long imgArea = (long) src.getWidth() * src.getHeight();
        boolean hasLabel = false;
        int labelW300 = src.getWidth();
        int labelH300 = src.getHeight();
        int[] subCand = null;
        if (lbl != null) {
            int lw = lbl[2] - lbl[0] + 1;
            int lh = lbl[3] - lbl[1] + 1;
            long lArea = (long) lw * lh;
            hasLabel = lArea * 100L < imgArea * 92L;
            labelW300 = lw;
            labelH300 = lh;
            subCand = new int[]{
                    Math.max(0, lbl[0] / pl.step),
                    Math.max(0, lbl[1] / pl.step),
                    Math.min(pl.w - 1, lbl[2] / pl.step),
                    Math.min(pl.h - 1, lbl[3] / pl.step)
            };
        }
        float neuralConf = (hArr[0] != null) ? hArr[0].confidence : -1f;
        boolean keepPhoto = BrotherRaster.shouldKeepFullPhotoInSmartAuto(
                pl.lum, pl.w, pl.h, subCand, neuralConf);
        boolean qrDom = hasQr && BrotherRaster.isQrDominantPrint(pl.lum, pl.w, pl.h, subCand);
        boolean smallMedium = BrotherRaster.isSmallPrintMedium(printablePx, areaRows, dieCut, autoLength);
        boolean heavyShrink = hasLabel && BrotherRaster.wouldHeavilyShrinkLabel(
                labelW300, labelH300, printablePx, areaRows, dieCut, autoLength);
        int rec = BrotherRaster.recommendSmartScope(
                keepPhoto, hasLabel, hasQr, smallMedium, qrDom, heavyShrink);
        return new ScopeInspection(isPhoto, hasLabel, hasQr, hasBarcode, keepPhoto,
                qrDom, labelW300, labelH300, rec);
    }

    /** Detects a tight crop around only the primary 2D QR/Matrix code or 1D barcode (+ quiet zone). */
    public static int[] detectSymbologyCrop(Bitmap page300, int marginPx, boolean prefer2D) {
        if (page300 == null || page300.getWidth() < 64 || page300.getHeight() < 64) return null;
        PageLum pl = subsampleForLayout(page300);
        int[] sym = BrotherRaster.detectSymbologyOnlyCrop(pl.lum, pl.w, pl.h, prefer2D);
        if (sym == null) return null;
        return mapSubRect(sym, pl.step, page300.getWidth(), page300.getHeight(), Math.max(0, marginPx));
    }

    /** Determines automatic crop bounds: framed shipping label or densest content block, or null. */
    public static int[] detectCrop(Bitmap page300) {
        return detectCrop(page300, CROP_MARGIN_PX, BrotherRaster.CROP_HYBRID);
    }

    /** Determines automatic crop bounds with an explicit pixel margin. */
    public static int[] detectCrop(Bitmap page300, int marginPx) {
        return detectCrop(page300, marginPx, BrotherRaster.CROP_HYBRID);
    }

    /** Determines automatic crop bounds using the selected detection mode (Hybrid, Neural, Classic). */
    public static int[] detectCrop(Bitmap page300, int marginPx, int cropMode) {
        return detectCrop(page300, marginPx, cropMode, null);
    }

    private static QlLabelNet.Detection scaleDetectionToFull(QlLabelNet.Detection d, int step, int w, int h) {
        if (d == null) return null;
        if (step <= 1) return d;
        float[] scaledQuad = null;
        if (d.quadXY != null && d.quadXY.length >= 8) {
            scaledQuad = new float[8];
            for (int i = 0; i < 4; i++) {
                scaledQuad[i * 2] = Math.max(0f, Math.min(w - 1f, d.quadXY[i * 2] * step));
                scaledQuad[i * 2 + 1] = Math.max(0f, Math.min(h - 1f, d.quadXY[i * 2 + 1] * step));
            }
        }
        float[] scaledMesh = null;
        if (d.meshXY != null && d.meshXY.length >= 162) {
            scaledMesh = new float[162];
            for (int i = 0; i < 81; i++) {
                scaledMesh[i * 2] = Math.max(0f, Math.min(w - 1f, d.meshXY[i * 2] * step));
                scaledMesh[i * 2 + 1] = Math.max(0f, Math.min(h - 1f, d.meshXY[i * 2 + 1] * step));
            }
        }
        int sx0 = Math.max(0, Math.min(w - 2, d.x0 * step));
        int sy0 = Math.max(0, Math.min(h - 2, d.y0 * step));
        int sx1 = Math.max(sx0 + 1, Math.min(w - 1, d.x1 * step + step - 1));
        int sy1 = Math.max(sy0 + 1, Math.min(h - 1, d.y1 * step + step - 1));
        return new QlLabelNet.Detection(sx0, sy0, sx1, sy1, d.kind, d.confidence,
                d.rot90Prob, d.rot180Prob, d.angleDeg, d.aspectFix,
                d.illuminationNeed, d.sharpenNeed, scaledQuad, d.orientQuadrant,
                scaledMesh, d.maxMeshCurvature);
    }

    private static int[] detectCrop(Bitmap page300, int marginPx, int cropMode,
                                    QlLabelNet.Detection[] outHint) {
        return detectCrop(page300, marginPx, cropMode, outHint, true);
    }

    /**
     * In Smart Auto on digital phone/webpage screenshots, reject non-label framed UI cards/dialogs
     * that have neither a 1D/2D symbology nor an overlapping on-device QlLabelNet detection.
     */
    private static List<int[]> filterFramedForSmartAuto(PageLum pl, List<int[]> framed,
                                                        int cropMode, boolean allowGenericBlockFallback) {
        if (allowGenericBlockFallback || cropMode == BrotherRaster.CROP_CLASSIC
                || framed == null || framed.isEmpty() || pl == null
                || (!BrotherRaster.isAxisAlignedDigitalScreen(pl.lum, pl.w, pl.h)
                        && !BrotherRaster.isPredominantlyPhoto(pl.lum, pl.w, pl.h))) {
            return framed;
        }
        List<int[]> kept = new ArrayList<>();
        List<QlLabelNet.Detection> neuralDets = null;
        for (int[] f : framed) {
            if (BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, f[0], f[1], f[2], f[3])
                    || BrotherRaster.hasMatrixCode2D(pl.lum, pl.w, pl.h, f[0], f[1], f[2], f[3])
                    || cachedLabelNet == null) {
                kept.add(f);
                continue;
            }
            if (neuralDets == null) {
                neuralDets = cachedLabelNet.predict(pl.lum, pl.w, pl.h, 0.36f);
            }
            boolean matched = false;
            for (QlLabelNet.Detection d : neuralDets) {
                if (BrotherRaster.boxIou(d.x0, d.y0, d.x1, d.y1, f[0], f[1], f[2], f[3]) >= 0.25f) {
                    matched = true;
                    break;
                }
            }
            if (matched) kept.add(f);
        }
        return kept;
    }

    private static int[] detectCrop(Bitmap page300, int marginPx, int cropMode,
                                    QlLabelNet.Detection[] outHint,
                                    boolean allowGenericBlockFallback) {
        int w = page300.getWidth();
        int h = page300.getHeight();
        PageLum pl = (w >= 120 && h >= 120) ? subsampleForLayout(page300) : null;
        if (pl != null) {
            if (cropMode == BrotherRaster.CROP_NEURAL && cachedLabelNet != null) {
                List<QlLabelNet.Detection> dets = cachedLabelNet.predict(pl.lum, pl.w, pl.h, 0.42f);
                if (!dets.isEmpty()) {
                    QlLabelNet.Detection d = dets.get(0);
                    if (outHint != null && outHint.length > 0) {
                        outHint[0] = scaleDetectionToFull(d, pl.step, w, h);
                    }
                    int[] refined = BrotherRaster.refinePredictedLabelBox(
                            pl.lum, pl.w, pl.h, d.x0, d.y0, d.x1, d.y1);
                    int pad = Math.min(Math.max(0, marginPx), 10);
                    return mapSubRect(refined, pl.step, w, h, pad);
                }
            }
            // On camera photos / angled scans (!isAxisAlignedDigitalScreen), run QlLabelNet FIRST in
            // CROP_HYBRID so camera labels always get full quad/mesh rectification & Sauvola hints!
            boolean isDigital = BrotherRaster.isAxisAlignedDigitalScreen(pl.lum, pl.w, pl.h);
            if (!isDigital && cropMode == BrotherRaster.CROP_HYBRID && cachedLabelNet != null) {
                List<QlLabelNet.Detection> dets = cachedLabelNet.predict(pl.lum, pl.w, pl.h, 0.36f);
                if (!dets.isEmpty()) {
                    int[] bestRefined = null;
                    QlLabelNet.Detection bestDet = null;
                    float bestScore = -1f;
                    for (QlLabelNet.Detection d : dets) {
                        int[] refined = BrotherRaster.refinePredictedLabelBox(
                                pl.lum, pl.w, pl.h, d.x0, d.y0, d.x1, d.y1);
                        float sc = BrotherRaster.scoreNeuralCandidate(
                                pl.lum, pl.w, pl.h, refined, d.confidence);
                        if (sc > bestScore) {
                            bestScore = sc;
                            bestRefined = refined;
                            bestDet = d;
                        }
                    }
                    if (bestRefined != null) {
                        if (outHint != null && outHint.length > 0) {
                            outHint[0] = scaleDetectionToFull(bestDet, pl.step, w, h);
                        }
                        return mapSubRect(bestRefined, pl.step, w, h, Math.max(0, marginPx));
                    }
                }
            }
            List<int[]> framed = filterFramedForSmartAuto(
                    pl, BrotherRaster.detectFramedLabels(pl.lum, pl.w, pl.h),
                    cropMode, allowGenericBlockFallback);
            if (!framed.isEmpty()) {
                int pad = Math.min(Math.max(0, marginPx), 8);
                return mapSubRect(framed.get(0), pl.step, w, h, pad);
            }
            // Hybrid fusion on digital screens/PDFs: combine On-Device AI model + symbology verification.
            if (isDigital && cropMode == BrotherRaster.CROP_HYBRID && cachedLabelNet != null) {
                List<QlLabelNet.Detection> dets = cachedLabelNet.predict(pl.lum, pl.w, pl.h, 0.36f);
                if (!dets.isEmpty()) {
                    int[] bestRefined = null;
                    QlLabelNet.Detection bestDet = null;
                    float bestScore = -1f;
                    for (QlLabelNet.Detection d : dets) {
                        int[] refined = BrotherRaster.refinePredictedLabelBox(
                                pl.lum, pl.w, pl.h, d.x0, d.y0, d.x1, d.y1);
                        float sc = BrotherRaster.scoreNeuralCandidate(
                                pl.lum, pl.w, pl.h, refined, d.confidence);
                        if (sc > bestScore) {
                            bestScore = sc;
                            bestRefined = refined;
                            bestDet = d;
                        }
                    }
                    if (bestRefined != null) {
                        if (outHint != null && outHint.length > 0) {
                            outHint[0] = scaleDetectionToFull(bestDet, pl.step, w, h);
                        }
                        return mapSubRect(bestRefined, pl.step, w, h, Math.max(0, marginPx));
                    }
                }
            }
            List<int[]> anchored = BrotherRaster.detectAnchoredLabels(pl.lum, pl.w, pl.h);
            if (!anchored.isEmpty()) {
                int[] best = BrotherRaster.enforceBarcodeQuietZoneUnion(
                        pl.lum, pl.w, pl.h, anchored.get(0));
                long bw = best[2] - best[0] + 1;
                long bh = best[3] - best[1] + 1;
                // Only use anchored box when it meaningfully trims the page (< 88% of page area)
                if (bw * bh * 100L < (long) pl.w * pl.h * 88L) {
                    return mapSubRect(best, pl.step, w, h, Math.max(0, marginPx));
                }
            }
        }
        long[] rowInk = BrotherRaster.clearRunningHeadersFooters(rowInkProfile(page300));
        int[] cutYs = (pl != null)
                ? mapCutLines(BrotherRaster.findIsolatedHorizontalCutLines(pl.lum, pl.w, pl.h), pl.step, h)
                : new int[0];
        for (int c = 0; 2 * c + 1 < cutYs.length; c++) {
            for (int y = cutYs[2 * c]; y <= cutYs[2 * c + 1]; y++) rowInk[y] = 0;
        }
        int[] blocks = BrotherRaster.splitBlocksAtCuts(
                BrotherRaster.computeBlocks(rowInk, CROP_GAP_PX), rowInk, cutYs);
        blocks = BrotherRaster.stripRunningHeadersFooters(rowInk, blocks, h);
        if (blocks.length == 0) return null;

        if (!allowGenericBlockFallback && cutYs.length == 0 && !(pl != null && blocks.length == 2 && w > (h * 112) / 100)) {
            return null;
        }

        // Landscape 2-column half-sheet (e.g. PayPal / eBay / Pirate Ship 11"x8.5")
        if (pl != null && blocks.length == 2 && w > (h * 112) / 100) {
            List<int[]> cols = BrotherRaster.detectSideBySideColumns(
                    pl.lum, pl.w, pl.h, blocks[0] / pl.step, blocks[1] / pl.step);
            if (cols.size() == 2) {
                int[] c0 = cols.get(0), c1 = cols.get(1);
                boolean bc0 = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, c0[0], c0[1], c0[2], c0[3])
                        || BrotherRaster.hasMatrixCode2D(pl.lum, pl.w, pl.h, c0[0], c0[1], c0[2], c0[3]);
                boolean bc1 = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, c1[0], c1[1], c1[2], c1[3])
                        || BrotherRaster.hasMatrixCode2D(pl.lum, pl.w, pl.h, c1[0], c1[1], c1[2], c1[3]);
                int[] pick = (bc0 && !bc1) ? c0 : ((bc1 && !bc0) ? c1
                        : (rectInk(pl, c0) >= rectInk(pl, c1) ? c0 : c1));
                return mapSubRect(pick, pl.step, w, h, Math.max(0, marginPx));
            }
        }

        if (!allowGenericBlockFallback && cutYs.length == 0) {
            return null;
        }
        int bi = pickBestRowBlock(rowInk, blocks, pl);
        return bi < 0 ? null : cropRectForRows(page300, blocks[2 * bi], blocks[2 * bi + 1], true, marginPx);
    }

    /** Detects multiple substantial label blocks stacked vertically with default 2 mm margin. */
    public static List<int[]> detectMultiCrops(Bitmap page300) {
        return detectMultiCrops(page300, CROP_MARGIN_PX, BrotherRaster.CROP_HYBRID);
    }

    public static List<int[]> detectMultiCrops(Bitmap page300, int marginPx) {
        return detectMultiCrops(page300, marginPx, BrotherRaster.CROP_HYBRID);
    }

    /**
     * Detects framed shipping labels (plus any trailing RMA barcode slip), on-device neural
     * detections, symbology-anchored regions, side-by-side landscape 2-up sheets, or stacked blocks.
     */
    public static List<int[]> detectMultiCrops(Bitmap page300, int marginPx, int cropMode) {
        return detectMultiCrops(page300, marginPx, cropMode, null);
    }

    private static List<int[]> detectMultiCrops(Bitmap page300, int marginPx, int cropMode,
                                                List<QlLabelNet.Detection> outHints) {
        return detectMultiCrops(page300, marginPx, cropMode, outHints, true);
    }

    private static List<int[]> detectMultiCrops(Bitmap page300, int marginPx, int cropMode,
                                                List<QlLabelNet.Detection> outHints,
                                                boolean allowGenericBlockFallback) {
        List<int[]> crops = new ArrayList<>();
        int w = page300.getWidth();
        int h = page300.getHeight();
        PageLum pl = (w >= 120 && h >= 120) ? subsampleForLayout(page300) : null;
        if (pl != null) {
            if (cropMode == BrotherRaster.CROP_NEURAL && cachedLabelNet != null) {
                List<QlLabelNet.Detection> dets = cachedLabelNet.predict(pl.lum, pl.w, pl.h, 0.42f);
                if (!dets.isEmpty()) {
                    int pad = Math.min(Math.max(0, marginPx), 10);
                    for (QlLabelNet.Detection d : dets) {
                        int[] refined = BrotherRaster.refinePredictedLabelBox(
                                pl.lum, pl.w, pl.h, d.x0, d.y0, d.x1, d.y1);
                        crops.add(mapSubRect(refined, pl.step, w, h, pad));
                        if (outHints != null) outHints.add(scaleDetectionToFull(d, pl.step, w, h));
                    }
                    return crops;
                }
            }
            boolean isDigital = BrotherRaster.isAxisAlignedDigitalScreen(pl.lum, pl.w, pl.h);
            if (!isDigital && cropMode == BrotherRaster.CROP_HYBRID && cachedLabelNet != null) {
                List<QlLabelNet.Detection> dets = cachedLabelNet.predict(pl.lum, pl.w, pl.h, 0.36f);
                if (!dets.isEmpty()) {
                    for (QlLabelNet.Detection d : dets) {
                        int[] refined = BrotherRaster.refinePredictedLabelBox(
                                pl.lum, pl.w, pl.h, d.x0, d.y0, d.x1, d.y1);
                        if (BrotherRaster.scoreNeuralCandidate(
                                pl.lum, pl.w, pl.h, refined, d.confidence) > 0f) {
                            crops.add(mapSubRect(refined, pl.step, w, h, Math.max(0, marginPx)));
                            if (outHints != null) outHints.add(scaleDetectionToFull(d, pl.step, w, h));
                        }
                    }
                    if (!crops.isEmpty()) {
                        if (crops.size() >= 2) {
                            List<int[]> keptCrops = BrotherRaster.suppressContainedBoxes(crops, h);
                            if (outHints != null && keptCrops.size() != crops.size()) {
                                List<QlLabelNet.Detection> keptHints = new ArrayList<>(keptCrops.size());
                                for (int[] kc : keptCrops) {
                                    for (int ci = 0; ci < crops.size(); ci++) {
                                        if (crops.get(ci) == kc && ci < outHints.size()) {
                                            keptHints.add(outHints.get(ci));
                                            break;
                                        }
                                    }
                                }
                                outHints.clear();
                                outHints.addAll(keptHints);
                            }
                            return keptCrops;
                        }
                        return crops;
                    }
                }
            }
            List<int[]> framed = filterFramedForSmartAuto(
                    pl, BrotherRaster.detectFramedLabels(pl.lum, pl.w, pl.h),
                    cropMode, allowGenericBlockFallback);
            if (!framed.isEmpty()) {
                int pad = Math.min(Math.max(0, marginPx), 8);
                for (int[] b : framed) {
                    crops.add(mapSubRect(b, pl.step, w, h, pad));
                }
                if (framed.size() == 1) {
                    int[] slip = BrotherRaster.findTrailingBarcodeSlip(pl.lum, pl.w, pl.h, framed.get(0)[3]);
                    if (slip != null) {
                        crops.add(mapSubRect(slip, pl.step, w, h, Math.max(0, marginPx)));
                    }
                }
                return crops;
            }
            if (isDigital && cropMode == BrotherRaster.CROP_HYBRID && cachedLabelNet != null) {
                List<QlLabelNet.Detection> dets = cachedLabelNet.predict(pl.lum, pl.w, pl.h, 0.36f);
                if (!dets.isEmpty()) {
                    for (QlLabelNet.Detection d : dets) {
                        int[] refined = BrotherRaster.refinePredictedLabelBox(
                                pl.lum, pl.w, pl.h, d.x0, d.y0, d.x1, d.y1);
                        if (BrotherRaster.scoreNeuralCandidate(
                                pl.lum, pl.w, pl.h, refined, d.confidence) > 0f) {
                            crops.add(mapSubRect(refined, pl.step, w, h, Math.max(0, marginPx)));
                            if (outHints != null) outHints.add(scaleDetectionToFull(d, pl.step, w, h));
                        }
                    }
                    if (!crops.isEmpty()) {
                        if (crops.size() >= 2) {
                            List<int[]> keptCrops = BrotherRaster.suppressContainedBoxes(crops, h);
                            if (outHints != null && keptCrops.size() != crops.size()) {
                                List<QlLabelNet.Detection> keptHints = new ArrayList<>(keptCrops.size());
                                for (int[] kc : keptCrops) {
                                    for (int ci = 0; ci < crops.size(); ci++) {
                                        if (crops.get(ci) == kc && ci < outHints.size()) {
                                            keptHints.add(outHints.get(ci));
                                            break;
                                        }
                                    }
                                }
                                outHints.clear();
                                outHints.addAll(keptHints);
                            }
                            return keptCrops;
                        }
                        return crops;
                    }
                }
            }
            List<int[]> anchored = BrotherRaster.detectAnchoredLabels(pl.lum, pl.w, pl.h);
            if (!anchored.isEmpty()) {
                for (int[] rawB : anchored) {
                    int[] b = BrotherRaster.enforceBarcodeQuietZoneUnion(pl.lum, pl.w, pl.h, rawB);
                    long bw = b[2] - b[0] + 1;
                    long bh = b[3] - b[1] + 1;
                    if (bw * bh * 100L < (long) pl.w * pl.h * 88L) {
                        crops.add(mapSubRect(b, pl.step, w, h, Math.max(0, marginPx)));
                    }
                }
                if (!crops.isEmpty()) {
                    return crops.size() >= 2 ? BrotherRaster.suppressContainedBoxes(crops, h) : crops;
                }
            }
        }

        long[] rowInk = BrotherRaster.clearRunningHeadersFooters(rowInkProfile(page300));
        int[] cutYs = (pl != null)
                ? mapCutLines(BrotherRaster.findIsolatedHorizontalCutLines(pl.lum, pl.w, pl.h), pl.step, h)
                : new int[0];
        for (int c = 0; 2 * c + 1 < cutYs.length; c++) {
            for (int y = cutYs[2 * c]; y <= cutYs[2 * c + 1]; y++) rowInk[y] = 0;
        }
        int[] blocks = BrotherRaster.splitBlocksAtCuts(
                BrotherRaster.computeBlocks(rowInk, CROP_GAP_PX), rowInk, cutYs);
        blocks = BrotherRaster.stripRunningHeadersFooters(rowInk, blocks, h);
        if (blocks.length == 0) return crops;

        if (!allowGenericBlockFallback && cutYs.length == 0 && !(pl != null && blocks.length == 2 && w > (h * 112) / 100)) {
            return crops;
        }

        // Landscape 2-column half-sheet (either 2 labels, label + RMA slip, or label + receipt)
        if (pl != null && blocks.length == 2 && w > (h * 112) / 100) {
            List<int[]> cols = BrotherRaster.detectSideBySideColumns(
                    pl.lum, pl.w, pl.h, blocks[0] / pl.step, blocks[1] / pl.step);
            if (cols.size() == 2) {
                int[] c0 = cols.get(0), c1 = cols.get(1);
                long i0 = rectInk(pl, c0), i1 = rectInk(pl, c1);
                long maxI = Math.max(1L, Math.max(i0, i1));
                boolean bc0 = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, c0[0], c0[1], c0[2], c0[3]);
                boolean bc1 = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, c1[0], c1[1], c1[2], c1[3]);
                boolean keepBoth = (bc0 && bc1 && Math.min(i0, i1) * 100 >= maxI * 12)
                        || (!bc0 && !bc1 && Math.min(i0, i1) * 100 >= maxI * 45);
                if (keepBoth) {
                    crops.add(mapSubRect(c0, pl.step, w, h, Math.max(0, marginPx)));
                    crops.add(mapSubRect(c1, pl.step, w, h, Math.max(0, marginPx)));
                } else {
                    int[] pick = (bc0 && !bc1) ? c0 : ((bc1 && !bc0) ? c1 : (i0 >= i1 ? c0 : c1));
                    crops.add(mapSubRect(pick, pl.step, w, h, Math.max(0, marginPx)));
                }
                return crops;
            }
        }

        if (!allowGenericBlockFallback && cutYs.length == 0) {
            return crops;
        }

        if (blocks.length >= 4) {
            int count = blocks.length / 2;
            long[] inks = new long[count];
            boolean[] hasBc = new boolean[count];
            long maxInk = 0;
            boolean anyBc = false;
            boolean hasCut = cutYs.length >= 2;
            for (int i = 0; i < count; i++) {
                int y0 = blocks[2 * i], y1 = blocks[2 * i + 1];
                long s = 0;
                for (int y = y0; y <= y1; y++) s += rowInk[y];
                inks[i] = s;
                if (s > maxInk) maxInk = s;
                if (pl != null) {
                    int sy0 = Math.max(0, y0 / pl.step);
                    int sy1 = Math.min(pl.h - 1, y1 / pl.step);
                    hasBc[i] = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, 0, sy0, pl.w - 1, sy1);
                    if (hasBc[i]) anyBc = true;
                }
            }
            int minH = Math.min(180, Math.max(60, h / 10));
            for (int i = 0; i < count; i++) {
                int y0 = blocks[2 * i], y1 = blocks[2 * i + 1];
                if (y1 - y0 + 1 < minH || maxInk <= 0) continue;
                boolean keep = (hasBc[i] && inks[i] * 100 >= maxInk * 12)
                        || (!hasCut && !anyBc && inks[i] * 100 >= maxInk * 20)
                        || (inks[i] * 100 >= maxInk * 60 && (!hasCut || hasBc[i] || !anyBc));
                if (keep) {
                    int[] rect = cropRectForRows(page300, y0, y1, false, marginPx);
                    if (rect != null) crops.add(rect);
                }
            }
            if (crops.size() >= 2) return crops;
            crops.clear();
        }

        int bi = pickBestRowBlock(rowInk, blocks, pl);
        if (bi >= 0) {
            int[] single = cropRectForRows(page300, blocks[2 * bi], blocks[2 * bi + 1], true, marginPx);
            if (single != null) crops.add(single);
        }
        return crops;
    }

    /** Renders a PDF page into a 300 dpi ARGB_8888 bitmap. Caller owns and must recycle it. */
    public static Bitmap render300(PdfRenderer.Page page) {
        int bw = Math.max(1, Math.round(page.getWidth() * RENDER_SCALE));
        int bh = Math.max(1, Math.round(page.getHeight() * RENDER_SCALE));
        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        Matrix m = new Matrix();
        m.setScale(RENDER_SCALE, RENDER_SCALE);
        page.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
        return bmp;
    }

    /**
     * Generalized renderer supporting region-adaptive halftoning ({@code halftoneMode})
     * and optional DK-22251 2-color Black+Red output ({@code twoColor}).
     */
    public static PageRaster renderBitmap(Bitmap src, int devicePx, int printablePx,
                                          int rightMargin, int targetRows, int fixedRows,
                                          boolean dieCut, int thresholdByte,
                                          boolean autoLength, boolean autoCrop,
                                          int halftoneMode, int rotationMode, int rollMm,
                                          boolean twoColor) {
        return renderBitmap(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, halftoneMode, rotationMode,
                rollMm, twoColor, BrotherRaster.FIT_BOTH);
    }

    public static PageRaster renderBitmap(Bitmap src, int devicePx, int printablePx,
                                          int rightMargin, int targetRows, int fixedRows,
                                          boolean dieCut, int thresholdByte,
                                          boolean autoLength, boolean autoCrop,
                                          int halftoneMode, int rotationMode, int rollMm,
                                          boolean twoColor, int fitMode) {
        return renderBitmap(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, halftoneMode, rotationMode,
                rollMm, twoColor, fitMode, CROP_MARGIN_PX, BrotherRaster.HalftoneTuning.DEFAULT);
    }

    public static PageRaster renderBitmap(Bitmap src, int devicePx, int printablePx,
                                          int rightMargin, int targetRows, int fixedRows,
                                          boolean dieCut, int thresholdByte,
                                          boolean autoLength, boolean autoCrop,
                                          int halftoneMode, int rotationMode, int rollMm,
                                          boolean twoColor, int fitMode, int cropMarginPx,
                                          BrotherRaster.HalftoneTuning tuning) {
        return renderBitmap(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, halftoneMode, rotationMode,
                rollMm, twoColor, fitMode, cropMarginPx, tuning, BrotherRaster.CROP_HYBRID);
    }

    public static PageRaster renderBitmap(Bitmap src, int devicePx, int printablePx,
                                          int rightMargin, int targetRows, int fixedRows,
                                          boolean dieCut, int thresholdByte,
                                          boolean autoLength, boolean autoCrop,
                                          int halftoneMode, int rotationMode, int rollMm,
                                          boolean twoColor, int fitMode, int cropMarginPx,
                                          BrotherRaster.HalftoneTuning tuning, int cropMode) {
        int[] crop = autoCrop ? detectCrop(src, cropMarginPx, cropMode) : null;
        return renderBitmapWithCrop(src, crop, null, devicePx, printablePx, rightMargin, targetRows,
                fixedRows, dieCut, thresholdByte, autoLength, halftoneMode, rotationMode,
                rollMm, twoColor, fitMode, tuning);
    }

    /**
     * Renders a bitmap, splitting it into multiple labels if {@code autoCrop && splitMulti}
     * detects 2+ substantial stacked label blocks on the page.
     */
    public static List<PageRaster> renderBitmapMulti(Bitmap src, int devicePx, int printablePx,
                                                     int rightMargin, int targetRows, int fixedRows,
                                                     boolean dieCut, int thresholdByte,
                                                     boolean autoLength, boolean autoCrop,
                                                     boolean splitMulti, int halftoneMode,
                                                     int rotationMode, int rollMm,
                                                     boolean twoColor) {
        return renderBitmapMulti(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, BrotherRaster.FIT_BOTH,
                CROP_MARGIN_PX, BrotherRaster.HalftoneTuning.DEFAULT);
    }

    public static List<PageRaster> renderBitmapMulti(Bitmap src, int devicePx, int printablePx,
                                                     int rightMargin, int targetRows, int fixedRows,
                                                     boolean dieCut, int thresholdByte,
                                                     boolean autoLength, boolean autoCrop,
                                                     boolean splitMulti, int halftoneMode,
                                                     int rotationMode, int rollMm,
                                                     boolean twoColor, int fitMode) {
        return renderBitmapMulti(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode,
                CROP_MARGIN_PX, BrotherRaster.HalftoneTuning.DEFAULT);
    }

    public static List<PageRaster> renderBitmapMulti(Bitmap src, int devicePx, int printablePx,
                                                     int rightMargin, int targetRows, int fixedRows,
                                                     boolean dieCut, int thresholdByte,
                                                     boolean autoLength, boolean autoCrop,
                                                     boolean splitMulti, int halftoneMode,
                                                     int rotationMode, int rollMm,
                                                     boolean twoColor, int fitMode,
                                                     int cropMarginPx,
                                                     BrotherRaster.HalftoneTuning tuning) {
        return renderBitmapMulti(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode, cropMarginPx, tuning,
                BrotherRaster.CROP_HYBRID);
    }

    public static List<PageRaster> renderBitmapMulti(Bitmap src, int devicePx, int printablePx,
                                                     int rightMargin, int targetRows, int fixedRows,
                                                     boolean dieCut, int thresholdByte,
                                                     boolean autoLength, boolean autoCrop,
                                                     boolean splitMulti, int halftoneMode,
                                                     int rotationMode, int rollMm,
                                                     boolean twoColor, int fitMode,
                                                     int cropMarginPx,
                                                     BrotherRaster.HalftoneTuning tuning,
                                                     int cropMode) {
        return renderBitmapMulti(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode, cropMarginPx, tuning, cropMode,
                BrotherRaster.SCOPE_SMART_AUTO);
    }

    public static List<PageRaster> renderBitmapMulti(Bitmap src, int devicePx, int printablePx,
                                                     int rightMargin, int targetRows, int fixedRows,
                                                     boolean dieCut, int thresholdByte,
                                                     boolean autoLength, boolean autoCrop,
                                                     boolean splitMulti, int halftoneMode,
                                                     int rotationMode, int rollMm,
                                                     boolean twoColor, int fitMode,
                                                     int cropMarginPx,
                                                     BrotherRaster.HalftoneTuning tuning,
                                                     int cropMode, int printScope) {
        List<PageRaster> out = new ArrayList<>();
        if (printScope == BrotherRaster.SCOPE_FULL_PAGE || !autoCrop) {
            boolean allowDist = true;
            if (printScope == BrotherRaster.SCOPE_FULL_PAGE && src.getWidth() >= 64 && src.getHeight() >= 64) {
                PageLum pl = subsampleForLayout(src);
                allowDist = !BrotherRaster.isPredominantlyPhoto(pl.lum, pl.w, pl.h)
                        && (BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, 0, 0, pl.w - 1, pl.h - 1)
                        || BrotherRaster.hasMatrixCode2D(pl.lum, pl.w, pl.h, 0, 0, pl.w - 1, pl.h - 1));
            }
            out.add(renderBitmapWithCrop(src, null, null, devicePx, printablePx, rightMargin,
                    targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                    halftoneMode, rotationMode, rollMm, twoColor, fitMode, tuning,
                    false, allowDist, -1));
            return out;
        }
        if (printScope == BrotherRaster.SCOPE_BARCODE_QR_ONLY) {
            int[] symCrop = detectSymbologyCrop(src, cropMarginPx, true);
            int effHalftone = (halftoneMode == BrotherRaster.HALFTONE_AUTO)
                    ? BrotherRaster.HALFTONE_SHARP : halftoneMode;
            out.add(renderBitmapWithCrop(src, symCrop, null, devicePx, printablePx, rightMargin,
                    targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                    effHalftone, rotationMode, rollMm, twoColor, fitMode, tuning));
            return out;
        }
        boolean allowBlockFallback = (printScope != BrotherRaster.SCOPE_SMART_AUTO)
                || (cropMode == BrotherRaster.CROP_CLASSIC);
        List<QlLabelNet.Detection> hints = new ArrayList<>();
        List<int[]> crops = splitMulti
                ? detectMultiCrops(src, cropMarginPx, cropMode, hints, allowBlockFallback)
                : new ArrayList<int[]>();
        if (!splitMulti) {
            QlLabelNet.Detection[] hArr = new QlLabelNet.Detection[1];
            int[] single = detectCrop(src, cropMarginPx, cropMode, hArr, allowBlockFallback);
            if (single != null) {
                crops.add(single);
                hints.add(hArr[0]);
            }
        }
        if (printScope == BrotherRaster.SCOPE_SMART_AUTO && src.getWidth() >= 64 && src.getHeight() >= 64) {
            PageLum pl = subsampleForLayout(src);
            int[] subCand = null;
            if (!crops.isEmpty()) {
                int[] c0 = crops.get(0);
                subCand = new int[]{
                        Math.max(0, c0[0] / pl.step), Math.max(0, c0[1] / pl.step),
                        Math.min(pl.w - 1, c0[2] / pl.step), Math.min(pl.h - 1, c0[3] / pl.step)
                };
            }
            float neuralConf = (!hints.isEmpty() && hints.get(0) != null) ? hints.get(0).confidence : -1f;
            if (BrotherRaster.shouldKeepFullPhotoInSmartAuto(pl.lum, pl.w, pl.h, subCand, neuralConf)) {
                out.add(renderBitmapWithCrop(src, null, null, devicePx, printablePx, rightMargin,
                        targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                        halftoneMode, rotationMode, rollMm, twoColor, fitMode, tuning,
                        false, false, -1));
                return out;
            }
            int effAreaRows = dieCut ? fixedRows : targetRows;
            boolean hasQr2d = BrotherRaster.hasMatrixCode2D(pl.lum, pl.w, pl.h, 0, 0, pl.w - 1, pl.h - 1);
            boolean smallMed = BrotherRaster.isSmallPrintMedium(printablePx, effAreaRows, dieCut, autoLength);
            boolean qrDom = hasQr2d && BrotherRaster.isQrDominantPrint(pl.lum, pl.w, pl.h, subCand);
            int lblW = (!crops.isEmpty() && crops.get(0) != null)
                    ? (crops.get(0)[2] - crops.get(0)[0] + 1) : src.getWidth();
            int lblH = (!crops.isEmpty() && crops.get(0) != null)
                    ? (crops.get(0)[3] - crops.get(0)[1] + 1) : src.getHeight();
            boolean heavyShrink = !crops.isEmpty() && BrotherRaster.wouldHeavilyShrinkLabel(
                    lblW, lblH, printablePx, effAreaRows, dieCut, autoLength);
            if (hasQr2d && (smallMed || qrDom || heavyShrink)) {
                int[] sym = BrotherRaster.detectSymbologyOnlyCrop(pl.lum, pl.w, pl.h, true);
                if (sym != null) {
                    int[] symCrop = mapSubRect(sym, pl.step, src.getWidth(), src.getHeight(), Math.max(0, cropMarginPx));
                    int effHt = (halftoneMode == BrotherRaster.HALFTONE_AUTO)
                            ? BrotherRaster.HALFTONE_SHARP : halftoneMode;
                    out.add(renderBitmapWithCrop(src, symCrop, null, devicePx, printablePx, rightMargin,
                            targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                            effHt, rotationMode, rollMm, twoColor, fitMode, tuning));
                    return out;
                }
            }
        }
        if (crops.size() >= 2) {
            for (int i = 0; i < crops.size(); i++) {
                QlLabelNet.Detection hDet = (i < hints.size()) ? hints.get(i) : null;
                out.add(renderBitmapWithCrop(src, crops.get(i), hDet, devicePx, printablePx, rightMargin,
                        targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                        halftoneMode, rotationMode, rollMm, twoColor, fitMode, tuning));
            }
            return out;
        }
        int[] single = crops.isEmpty() ? null : crops.get(0);
        QlLabelNet.Detection singleHint = hints.isEmpty() ? null : hints.get(0);
        out.add(renderBitmapWithCrop(src, single, singleHint, devicePx, printablePx, rightMargin,
                targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                halftoneMode, rotationMode, rollMm, twoColor, fitMode, tuning));
        return out;
    }

    private static PageRaster renderBitmapWithCrop(Bitmap src, int[] crop,
                                                   QlLabelNet.Detection neuralHint,
                                                   int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor, int fitMode,
                                                   BrotherRaster.HalftoneTuning tuning) {
        return renderBitmapWithCrop(src, crop, neuralHint, devicePx, printablePx, rightMargin,
                targetRows, fixedRows, dieCut, thresholdByte, autoLength, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode, tuning, false, true, -1);
    }

    private static PageRaster renderBitmapWithCrop(Bitmap src, int[] crop,
                                                   QlLabelNet.Detection neuralHint,
                                                   int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor, int fitMode,
                                                   BrotherRaster.HalftoneTuning tuning,
                                                   boolean customCrop,
                                                   boolean allowDistortionFix,
                                                   int lockedAutoRotDeg) {
        boolean digitalScreen = false;
        int[] sDims = new int[2];
        int[] sLum = null;
        if (src.getWidth() >= 80 && src.getHeight() >= 80) {
            sLum = subsampleCropLuminance(src, null, 720, sDims);
            digitalScreen = BrotherRaster.isAxisAlignedDigitalScreen(sLum, sDims[0], sDims[1]);
        }

        boolean useMesh = (!customCrop && !digitalScreen && neuralHint != null && neuralHint.meshXY != null && neuralHint.meshXY.length >= 162);
        boolean usePerspective = (!customCrop && !digitalScreen && !useMesh && neuralHint != null && neuralHint.quadXY != null && crop != null
                && BrotherRaster.isPerspectiveQuadNeeded(
                        neuralHint.quadXY, crop[0], crop[1], crop[2], crop[3]));

        // Camera parcel sticker rectification (perspective quad or 9x9 curved mesh + residual deskew + backdrop trim)
        if ((useMesh || usePerspective) && neuralHint != null && neuralHint.quadXY != null && neuralHint.quadXY.length >= 8) {
            float[] qDims = BrotherRaster.intrinsicQuadDims(neuralHint.quadXY);
            float qW = Math.max(32f, qDims[0]);
            float qH = Math.max(32f, qDims[1]);
            int rectRot;
            if (rotationMode == ROTATE_PORTRAIT) rectRot = 0;
            else if (rotationMode == ROTATE_LANDSCAPE) rectRot = 90;
            else if (rotationMode == ROTATE_180) rectRot = 180;
            else if (rotationMode == ROTATE_270) rectRot = 270;
            else {
                float areaH = dieCut ? fixedRows : (autoLength ? MAX_ROWS : targetRows);
                boolean needSwap = BrotherRaster.shouldRotateToFill(qW, qH, printablePx, areaH);
                boolean nearSqQuad = (qW >= qH * 0.85f && qW <= qH * 1.18f);
                int oq = neuralHint.orientQuadrant & 3;
                if (nearSqQuad) {
                    rectRot = oq * 90;
                } else if (needSwap) {
                    rectRot = (oq == 3 || (oq != 1 && neuralHint.rot180Prob >= 0.68f)) ? 270 : 90;
                } else {
                    rectRot = (oq == 2 || neuralHint.rot180Prob >= 0.68f) ? 180 : 0;
                }
            }
            Bitmap rectified = rectifyCameraStickerBitmap(src, sLum, sDims[0], sDims[1],
                    neuralHint, useMesh, rectRot, 1600);
            if (rectified != null) {
                try {
                    float rawW = rectified.getWidth();
                    float rawH = rectified.getHeight();
                    float postRot = 0f;
                    if (rotationMode == ROTATE_AUTO) {
                        float areaH2 = dieCut ? fixedRows : (autoLength ? MAX_ROWS : targetRows);
                        boolean postNearSq = (rawW >= rawH * 0.85f && rawW <= rawH * 1.18f);
                        if (!postNearSq && BrotherRaster.shouldRotateToFill(rawW, rawH, printablePx, areaH2)) {
                            postRot = 90f;
                        }
                    }
                    float rcw = (postRot == 90f) ? rawH : rawW;
                    float rch = (postRot == 90f) ? rawW : rawH;
                    int finalRectRot = (rectRot + (int) postRot) % 360;
                    float rScaleX, rScaleY;
                    int rRows;
                    if (dieCut) {
                        float[] sc = BrotherRaster.computeFixedFitScales(rcw, rch, printablePx, fixedRows, fitMode);
                        rScaleX = sc[0]; rScaleY = sc[1]; rRows = fixedRows;
                    } else if (autoLength) {
                        rScaleX = printablePx / rcw;
                        rRows = Math.max(MIN_ROWS, Math.min(MAX_ROWS, Math.round(rch * rScaleX)));
                        rScaleY = rScaleX;
                    } else {
                        rRows = Math.max(MIN_ROWS, Math.min(targetRows, MAX_ROWS));
                        float[] sc = BrotherRaster.computeFixedFitScales(rcw, rch, printablePx, rRows, BrotherRaster.FIT_BOTH);
                        rScaleX = sc[0]; rScaleY = sc[1];
                    }
                    Bitmap dst = placeOnCanvas(rectified, null, postRot, rScaleX, rScaleY,
                            devicePx, printablePx, rightMargin, rRows);
                    try {
                        float[] rNorm = BrotherRaster.cropToNormalized(crop, src.getWidth(), src.getHeight());
                        float rDfW = (rcw * rScaleX) / Math.max(1f, printablePx);
                        float rDfH = (rch * rScaleY) / Math.max(1f, rRows);
                        if (twoColor) {
                            byte[][] layers = packTwoColor(dst, thresholdByte, halftoneMode, tuning);
                            return new PageRaster(layers[0], layers[1], rRows,
                                    describe(crop, finalRectRot, halftoneMode, true, false),
                                    null, 0, false, rNorm, finalRectRot, rDfW, rDfH);
                        }
                        byte[] data = packHalftone(dst, thresholdByte, halftoneMode, tuning, neuralHint);
                        return new PageRaster(data, null, rRows,
                                describe(crop, finalRectRot, halftoneMode, false, false),
                                null, 0, false, rNorm, finalRectRot, rDfW, rDfH);
                    } finally {
                        dst.recycle();
                    }
                } finally {
                    rectified.recycle();
                }
            }
        }

        float cw = (crop != null) ? crop[2] - crop[0] + 1 : src.getWidth();
        float ch = (crop != null) ? crop[3] - crop[1] + 1 : src.getHeight();

        int rotDeg;
        int effFitMode = fitMode;
        boolean autoUnstretched = false;
        float aspectFix = 1.0f;
        float fineSkew = 0f;
        if (rotationMode == ROTATE_PORTRAIT) {
            rotDeg = 0;
        } else if (rotationMode == ROTATE_LANDSCAPE) {
            rotDeg = 90;
        } else if (rotationMode == ROTATE_180) {
            rotDeg = 180;
        } else if (rotationMode == ROTATE_270) {
            rotDeg = 270;
        } else if (customCrop) {
            if (lockedAutoRotDeg == 0 || lockedAutoRotDeg == 90
                    || lockedAutoRotDeg == 180 || lockedAutoRotDeg == 270) {
                rotDeg = lockedAutoRotDeg;
            } else {
                float areaH = dieCut ? fixedRows : (autoLength ? MAX_ROWS : targetRows);
                rotDeg = BrotherRaster.shouldRotateToFill(cw, ch, printablePx, areaH) ? 90 : 0;
            }
        } else {
            float areaH = dieCut ? fixedRows : (autoLength ? MAX_ROWS : targetRows);
            rotDeg = BrotherRaster.shouldRotateToFill(cw, ch, printablePx, areaH) ? 90 : 0;
            if (fitMode == BrotherRaster.FIT_BOTH && allowDistortionFix) {
                int[] cDims = new int[2];
                int[] cropLum = subsampleCropLuminance(src, crop, 900, cDims);
                int probeTargetRows = dieCut ? fixedRows
                        : (autoLength ? Math.round(printablePx * 1.5f) : targetRows);
                BrotherRaster.AutoLayoutTransform tf = BrotherRaster.detectDistortedLabelTransform(
                        cropLum, cDims[0], cDims[1], printablePx, probeTargetRows, dieCut,
                        neuralHint != null ? neuralHint.rot90Prob : -1f,
                        neuralHint != null ? neuralHint.rot180Prob : -1f,
                        neuralHint != null ? neuralHint.aspectFix : 1.0f);
                rotDeg = tf.rotDeg;
                if (tf.autoStretch) {
                    effFitMode = BrotherRaster.FIT_STRETCH;
                    autoUnstretched = true;
                    aspectFix = tf.aspectFix;
                } else if (!digitalScreen) {
                    fineSkew = BrotherRaster.estimateFineSkewDeg(
                            cropLum, cDims[0], cDims[1], 0, 0, cDims[0] - 1, cDims[1] - 1);
                    if (fineSkew == 0f && neuralHint != null && Math.abs(neuralHint.angleDeg) >= 3.5f) {
                        fineSkew = neuralHint.angleDeg;
                    }
                }
            }
        }
        boolean swapAxes = (rotDeg == 90 || rotDeg == 270);
        float wDim = swapAxes ? ch : cw;
        float hDim = swapAxes ? cw : ch;
        float trueHDim = hDim * aspectFix;

        float scaleX;
        float scaleY;
        int rows;
        if (dieCut) {
            if (autoUnstretched && fitMode == BrotherRaster.FIT_BOTH) {
                float targetAsp = fixedRows / (float) Math.max(1, printablePx);
                float trueAsp = trueHDim / Math.max(1f, wDim);
                if (Math.abs(trueAsp - targetAsp) <= targetAsp * 0.12f) {
                    scaleX = printablePx / wDim;
                    scaleY = fixedRows / hDim;
                } else {
                    float fit = Math.min(printablePx / wDim, fixedRows / trueHDim);
                    scaleX = fit;
                    scaleY = fit * aspectFix;
                }
                rows = fixedRows;
            } else {
                float[] sc = BrotherRaster.computeFixedFitScales(wDim, hDim, printablePx, fixedRows, effFitMode);
                scaleX = sc[0];
                scaleY = sc[1];
                rows = fixedRows;
            }
        } else if (autoLength) {
            scaleX = printablePx / wDim;
            rows = Math.max(MIN_ROWS, Math.min(MAX_ROWS, Math.round(trueHDim * scaleX)));
            scaleY = autoUnstretched ? (rows / hDim) : scaleX;
        } else {
            rows = Math.max(MIN_ROWS, Math.min(targetRows, MAX_ROWS));
            if (autoUnstretched) {
                float fit = Math.min(printablePx / wDim, rows / trueHDim);
                scaleX = fit;
                scaleY = fit * aspectFix;
            } else {
                float[] sc = BrotherRaster.computeFixedFitScales(wDim, hDim, printablePx, rows, BrotherRaster.FIT_BOTH);
                scaleX = sc[0];
                scaleY = sc[1];
            }
        }
        if (rows > MAX_ROWS) {
            throw new IllegalArgumentException("Label longer than 3 m");
        }

        Bitmap dst = useMesh
                ? placeOnCanvasMesh(src, neuralHint.meshXY, rotDeg, wDim * scaleX, hDim * scaleY,
                        devicePx, printablePx, rightMargin, rows)
                : (usePerspective
                        ? placeOnCanvasPerspective(src, neuralHint.quadXY, rotDeg, wDim * scaleX, hDim * scaleY,
                                devicePx, printablePx, rightMargin, rows)
                        : placeOnCanvas(src, crop, rotDeg + fineSkew, scaleX, scaleY, devicePx, printablePx,
                                rightMargin, rows));
        try {
            float[] bNorm = BrotherRaster.cropToNormalized(crop, src.getWidth(), src.getHeight());
            float bDfW = (wDim * scaleX) / Math.max(1f, printablePx);
            float bDfH = (hDim * scaleY) / Math.max(1f, rows);
            if (twoColor) {
                byte[][] layers = packTwoColor(dst, thresholdByte, halftoneMode, tuning);
                return new PageRaster(layers[0], layers[1], rows,
                        describe(crop, rotDeg, halftoneMode, true, autoUnstretched),
                        null, 0, autoUnstretched, bNorm, rotDeg, bDfW, bDfH);
            }
            byte[] data = packHalftone(dst, thresholdByte, halftoneMode, tuning, digitalScreen ? null : neuralHint);
            return new PageRaster(data, null, rows,
                    describe(crop, rotDeg, halftoneMode, false, autoUnstretched),
                    null, 0, autoUnstretched, bNorm, rotDeg, bDfW, bDfH);
        } finally {
            dst.recycle();
        }
    }

    /** Renders a bitmap using an explicit user-adjusted normalized crop [nx0, ny0, nx1, ny1]. */
    public static PageRaster renderBitmapCustomCrop(Bitmap src, float[] normCrop, int devicePx,
                                                    int printablePx, int rightMargin,
                                                    int targetRows, int fixedRows, boolean dieCut,
                                                    int thresholdByte, boolean autoLength,
                                                    int halftoneMode, int rotationMode, int rollMm,
                                                    boolean twoColor, int fitMode,
                                                    BrotherRaster.HalftoneTuning tuning,
                                                    int effectiveScope) {
        return renderBitmapCustomCrop(src, normCrop, devicePx, printablePx, rightMargin,
                targetRows, fixedRows, dieCut, thresholdByte, autoLength, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode, tuning, effectiveScope, -1);
    }

    public static PageRaster renderBitmapCustomCrop(Bitmap src, float[] normCrop,
                                                    int devicePx, int printablePx, int rightMargin,
                                                    int targetRows, int fixedRows, boolean dieCut,
                                                    int thresholdByte, boolean autoLength,
                                                    int halftoneMode, int rotationMode, int rollMm,
                                                    boolean twoColor, int fitMode,
                                                    BrotherRaster.HalftoneTuning tuning,
                                                    int effectiveScope,
                                                    int lockedAutoRotDeg) {
        int[] customCrop = BrotherRaster.normalizedToCrop(normCrop, src.getWidth(), src.getHeight());
        int effHt = (effectiveScope == BrotherRaster.SCOPE_BARCODE_QR_ONLY
                && halftoneMode == BrotherRaster.HALFTONE_AUTO)
                ? BrotherRaster.HALFTONE_SHARP : halftoneMode;
        return renderBitmapWithCrop(src, customCrop, null, devicePx, printablePx, rightMargin,
                targetRows, fixedRows, dieCut, thresholdByte, autoLength, effHt, rotationMode,
                rollMm, twoColor, fitMode, tuning, true, false, lockedAutoRotDeg);
    }

    /** Renders a PDF page directly from vectors using an explicit normalized crop [nx0, ny0, nx1, ny1]. */
    public static PageRaster renderPageCustomCrop(PdfRenderer.Page page, float[] normCrop,
                                                  int devicePx, int printablePx, int rightMargin,
                                                  int targetRows, int fixedRows, boolean dieCut,
                                                  int thresholdByte, boolean autoLength,
                                                  int halftoneMode, int rotationMode, int rollMm,
                                                  boolean twoColor, int fitMode,
                                                  BrotherRaster.HalftoneTuning tuning,
                                                  int effectiveScope) {
        return renderPageCustomCrop(page, normCrop, devicePx, printablePx, rightMargin,
                targetRows, fixedRows, dieCut, thresholdByte, autoLength, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode, tuning, effectiveScope, -1);
    }

    public static PageRaster renderPageCustomCrop(PdfRenderer.Page page, float[] normCrop,
                                                  int devicePx, int printablePx, int rightMargin,
                                                  int targetRows, int fixedRows, boolean dieCut,
                                                  int thresholdByte, boolean autoLength,
                                                  int halftoneMode, int rotationMode, int rollMm,
                                                  boolean twoColor, int fitMode,
                                                  BrotherRaster.HalftoneTuning tuning,
                                                  int effectiveScope,
                                                  int lockedAutoRotDeg) {
        int ptW = Math.max(1, page.getWidth());
        int ptH = Math.max(1, page.getHeight());
        int w300 = Math.max(1, Math.round(ptW * RENDER_SCALE));
        int h300 = Math.max(1, Math.round(ptH * RENDER_SCALE));
        int proxyDiv = (Math.max(ptW, ptH) > 500) ? 2 : 1;
        float proxyScale = RENDER_SCALE / proxyDiv;
        int pw = Math.max(1, Math.round(ptW * proxyScale));
        int ph = Math.max(1, Math.round(ptH * proxyScale));
        Bitmap proxyBmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
        proxyBmp.eraseColor(Color.WHITE);
        Matrix pm = new Matrix();
        pm.setScale(proxyScale, proxyScale);
        page.render(proxyBmp, null, pm, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
        try {
            int[] pCrop = BrotherRaster.normalizedToCrop(normCrop, pw, ph);
            int effHt = (effectiveScope == BrotherRaster.SCOPE_BARCODE_QR_ONLY
                    && halftoneMode == BrotherRaster.HALFTONE_AUTO)
                    ? BrotherRaster.HALFTONE_SHARP : halftoneMode;
            return renderPdfCropDirect(page, proxyBmp, pCrop, null, proxyDiv, w300, h300,
                    devicePx, printablePx, rightMargin, targetRows, fixedRows, dieCut,
                    thresholdByte, autoLength, effHt, rotationMode, rollMm, twoColor, fitMode,
                    tuning, true, false, lockedAutoRotDeg);
        } finally {
            proxyBmp.recycle();
        }
    }

    /** Renders a PDF page into 1 or more labels (splitting multi-label sheets when enabled). */
    public static List<PageRaster> renderPageMulti(PdfRenderer.Page page, int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, boolean autoCrop,
                                                   boolean splitMulti, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor) {
        return renderPageMulti(page, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, BrotherRaster.FIT_BOTH);
    }

    public static List<PageRaster> renderPageMulti(PdfRenderer.Page page, int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, boolean autoCrop,
                                                   boolean splitMulti, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor, int fitMode) {
        return renderPageMulti(page, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode,
                CROP_MARGIN_PX, BrotherRaster.HalftoneTuning.DEFAULT);
    }

    public static List<PageRaster> renderPageMulti(PdfRenderer.Page page, int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, boolean autoCrop,
                                                   boolean splitMulti, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor, int fitMode,
                                                   int cropMarginPx,
                                                   BrotherRaster.HalftoneTuning tuning) {
        return renderPageMulti(page, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode, cropMarginPx, tuning,
                BrotherRaster.CROP_HYBRID);
    }

    public static List<PageRaster> renderPageMulti(PdfRenderer.Page page, int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, boolean autoCrop,
                                                   boolean splitMulti, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor, int fitMode,
                                                   int cropMarginPx,
                                                   BrotherRaster.HalftoneTuning tuning,
                                                   int cropMode) {
        return renderPageMulti(page, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, splitMulti, halftoneMode,
                rotationMode, rollMm, twoColor, fitMode, cropMarginPx, tuning, cropMode,
                BrotherRaster.SCOPE_SMART_AUTO);
    }

    public static List<PageRaster> renderPageMulti(PdfRenderer.Page page, int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, boolean autoCrop,
                                                   boolean splitMulti, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor, int fitMode,
                                                   int cropMarginPx,
                                                   BrotherRaster.HalftoneTuning tuning,
                                                   int cropMode, int printScope) {
        int ptW = Math.max(1, page.getWidth());
        int ptH = Math.max(1, page.getHeight());
        int w300 = Math.max(1, Math.round(ptW * RENDER_SCALE));
        int h300 = Math.max(1, Math.round(ptH * RENDER_SCALE));
        // Two-pass vector PDF workflow: use a fast 150-dpi proxy on Letter/A4 pages (4x less RAM),
        // then render each detected crop directly from PDF vectors at native 300-dpi printer pitch.
        int proxyDiv = (Math.max(ptW, ptH) > 500) ? 2 : 1;
        float proxyScale = RENDER_SCALE / proxyDiv;
        int pw = Math.max(1, Math.round(ptW * proxyScale));
        int ph = Math.max(1, Math.round(ptH * proxyScale));
        Bitmap proxyBmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
        proxyBmp.eraseColor(Color.WHITE);
        Matrix pm = new Matrix();
        pm.setScale(proxyScale, proxyScale);
        page.render(proxyBmp, null, pm, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
        try {
            List<int[]> proxyCrops = new ArrayList<>();
            List<QlLabelNet.Detection> proxyHints = new ArrayList<>();
            int pMargin = Math.max(0, cropMarginPx / proxyDiv);
            int effHalftone = halftoneMode;
            boolean allowPdfDistortionFix = true;
            if (!autoCrop || printScope == BrotherRaster.SCOPE_FULL_PAGE) {
                proxyCrops.add(null);
                if (printScope == BrotherRaster.SCOPE_FULL_PAGE && pw >= 64 && ph >= 64) {
                    PageLum plFull = subsampleForLayout(proxyBmp);
                    allowPdfDistortionFix = !BrotherRaster.isPredominantlyPhoto(plFull.lum, plFull.w, plFull.h)
                            && (BrotherRaster.hasBarcode1D(plFull.lum, plFull.w, plFull.h, 0, 0, plFull.w - 1, plFull.h - 1)
                            || BrotherRaster.hasMatrixCode2D(plFull.lum, plFull.w, plFull.h, 0, 0, plFull.w - 1, plFull.h - 1));
                }
            } else if (printScope == BrotherRaster.SCOPE_BARCODE_QR_ONLY) {
                proxyCrops.add(detectSymbologyCrop(proxyBmp, pMargin, true));
                if (effHalftone == BrotherRaster.HALFTONE_AUTO) {
                    effHalftone = BrotherRaster.HALFTONE_SHARP;
                }
            } else {
                PageLum pl = (pw >= 80 && ph >= 80) ? subsampleForLayout(proxyBmp) : null;
                boolean nativeLbl = (pl != null) && BrotherRaster.isNativeLabelPage(
                        pl.lum, pl.w, pl.h, ptW / 72f, ptH / 72f);
                boolean allowBlockFallback = (printScope != BrotherRaster.SCOPE_SMART_AUTO)
                        || (cropMode == BrotherRaster.CROP_CLASSIC);
                if (nativeLbl) {
                    long[] ri = rowInkProfile(proxyBmp);
                    int[] bl = BrotherRaster.computeBlocks(ri, Math.max(12, CROP_GAP_PX / proxyDiv));
                    int[] tight = (bl.length >= 2)
                            ? cropRectForRows(proxyBmp, bl[0], bl[bl.length - 1], true, pMargin)
                            : null;
                    proxyCrops.add(tight);
                } else if (splitMulti) {
                    List<int[]> mc = detectMultiCrops(proxyBmp, pMargin, cropMode, proxyHints, allowBlockFallback);
                    if (mc.isEmpty()) proxyCrops.add(null);
                    else proxyCrops.addAll(mc);
                } else {
                    QlLabelNet.Detection[] hArr = new QlLabelNet.Detection[1];
                    proxyCrops.add(detectCrop(proxyBmp, pMargin, cropMode, hArr, allowBlockFallback));
                    proxyHints.add(hArr[0]);
                }
                if (printScope == BrotherRaster.SCOPE_SMART_AUTO && pl != null) {
                    int[] subCand = null;
                    if (!proxyCrops.isEmpty() && proxyCrops.get(0) != null) {
                        int[] c0 = proxyCrops.get(0);
                        subCand = new int[]{
                                Math.max(0, c0[0] / pl.step), Math.max(0, c0[1] / pl.step),
                                Math.min(pl.w - 1, c0[2] / pl.step), Math.min(pl.h - 1, c0[3] / pl.step)
                        };
                    }
                    float pNeuralConf = (!proxyHints.isEmpty() && proxyHints.get(0) != null)
                            ? proxyHints.get(0).confidence : -1f;
                    if (BrotherRaster.shouldKeepFullPhotoInSmartAuto(pl.lum, pl.w, pl.h, subCand, pNeuralConf)) {
                        proxyCrops.clear();
                        proxyHints.clear();
                        proxyCrops.add(null);
                        allowPdfDistortionFix = false;
                    } else if (!(nativeLbl && Math.min(ptW, ptH) <= 72f * 2.7f)) {
                        int effAreaRows = dieCut ? fixedRows : targetRows;
                        boolean hasQr2d = BrotherRaster.hasMatrixCode2D(pl.lum, pl.w, pl.h, 0, 0, pl.w - 1, pl.h - 1);
                        boolean smallMed = BrotherRaster.isSmallPrintMedium(printablePx, effAreaRows, dieCut, autoLength);
                        boolean qrDom = hasQr2d && BrotherRaster.isQrDominantPrint(pl.lum, pl.w, pl.h, subCand);
                        int pLblW = (!proxyCrops.isEmpty() && proxyCrops.get(0) != null)
                                ? (proxyCrops.get(0)[2] - proxyCrops.get(0)[0] + 1) * proxyDiv : w300;
                        int pLblH = (!proxyCrops.isEmpty() && proxyCrops.get(0) != null)
                                ? (proxyCrops.get(0)[3] - proxyCrops.get(0)[1] + 1) * proxyDiv : h300;
                        boolean heavyShrink = !proxyCrops.isEmpty() && proxyCrops.get(0) != null
                                && BrotherRaster.wouldHeavilyShrinkLabel(
                                        pLblW, pLblH, printablePx, effAreaRows, dieCut, autoLength);
                        if (hasQr2d && (smallMed || qrDom || heavyShrink)) {
                            int[] sym = BrotherRaster.detectSymbologyOnlyCrop(pl.lum, pl.w, pl.h, true);
                            if (sym != null) {
                                proxyCrops.clear();
                                proxyHints.clear();
                                proxyCrops.add(mapSubRect(sym, pl.step, pw, ph, pMargin));
                                if (effHalftone == BrotherRaster.HALFTONE_AUTO) {
                                    effHalftone = BrotherRaster.HALFTONE_SHARP;
                                }
                            }
                        }
                    }
                }
            }
            List<PageRaster> out = new ArrayList<>(proxyCrops.size());
            for (int i = 0; i < proxyCrops.size(); i++) {
                QlLabelNet.Detection hDet = (i < proxyHints.size()) ? proxyHints.get(i) : null;
                out.add(renderPdfCropDirect(page, proxyBmp, proxyCrops.get(i), hDet, proxyDiv, w300, h300,
                        devicePx, printablePx, rightMargin, targetRows, fixedRows, dieCut,
                        thresholdByte, autoLength, effHalftone, rotationMode, rollMm,
                        twoColor, fitMode, tuning, false, allowPdfDistortionFix, -1));
            }
            return out;
        } finally {
            proxyBmp.recycle();
        }
    }

    private static PageRaster renderPdfCropDirect(PdfRenderer.Page page, Bitmap proxyBmp,
                                                  int[] pCrop, QlLabelNet.Detection neuralHint,
                                                  int proxyDiv, int w300, int h300,
                                                  int devicePx, int printablePx, int rightMargin,
                                                  int targetRows, int fixedRows, boolean dieCut,
                                                  int thresholdByte, boolean autoLength,
                                                  int halftoneMode, int rotationMode, int rollMm,
                                                  boolean twoColor, int fitMode,
                                                  BrotherRaster.HalftoneTuning tuning,
                                                  boolean customCrop,
                                                  boolean allowDistortionFix,
                                                  int lockedAutoRotDeg) {
        int[] crop300 = null;
        if (pCrop != null) {
            int x0 = Math.max(0, Math.min(w300 - 2, pCrop[0] * proxyDiv));
            int y0 = Math.max(0, Math.min(h300 - 2, pCrop[1] * proxyDiv));
            int x1 = Math.max(x0 + 1, Math.min(w300 - 1, pCrop[2] * proxyDiv + proxyDiv - 1));
            int y1 = Math.max(y0 + 1, Math.min(h300 - 1, pCrop[3] * proxyDiv + proxyDiv - 1));
            crop300 = new int[]{x0, y0, x1, y1};
        }
        float cw = (crop300 != null) ? crop300[2] - crop300[0] + 1 : w300;
        float ch = (crop300 != null) ? crop300[3] - crop300[1] + 1 : h300;
        boolean digitalScreen = false;
        if (proxyBmp != null && proxyBmp.getWidth() >= 80 && proxyBmp.getHeight() >= 80) {
            int[] pDims = new int[2];
            int[] pLum = subsampleCropLuminance(proxyBmp, null, 720, pDims);
            digitalScreen = BrotherRaster.isAxisAlignedDigitalScreen(pLum, pDims[0], pDims[1]);
        }

        int rotDeg;
        int effFitMode = fitMode;
        boolean autoUnstretched = false;
        float aspectFix = 1.0f;
        float fineSkew = 0f;
        if (rotationMode == ROTATE_PORTRAIT) {
            rotDeg = 0;
        } else if (rotationMode == ROTATE_LANDSCAPE) {
            rotDeg = 90;
        } else if (rotationMode == ROTATE_180) {
            rotDeg = 180;
        } else if (rotationMode == ROTATE_270) {
            rotDeg = 270;
        } else if (customCrop) {
            if (lockedAutoRotDeg == 0 || lockedAutoRotDeg == 90
                    || lockedAutoRotDeg == 180 || lockedAutoRotDeg == 270) {
                rotDeg = lockedAutoRotDeg;
            } else {
                float areaH = dieCut ? fixedRows : (autoLength ? MAX_ROWS : targetRows);
                rotDeg = BrotherRaster.shouldRotateToFill(cw, ch, printablePx, areaH) ? 90 : 0;
            }
        } else {
            float areaH = dieCut ? fixedRows : (autoLength ? MAX_ROWS : targetRows);
            rotDeg = BrotherRaster.shouldRotateToFill(cw, ch, printablePx, areaH) ? 90 : 0;
            if (fitMode == BrotherRaster.FIT_BOTH && allowDistortionFix) {
                int[] cDims = new int[2];
                int[] cropLum = subsampleCropLuminance(proxyBmp, pCrop, 900, cDims);
                int probeTargetRows = dieCut ? fixedRows
                        : (autoLength ? Math.round(printablePx * 1.5f) : targetRows);
                BrotherRaster.AutoLayoutTransform tf = BrotherRaster.detectDistortedLabelTransform(
                        cropLum, cDims[0], cDims[1], printablePx, probeTargetRows, dieCut,
                        neuralHint != null ? neuralHint.rot90Prob : -1f,
                        neuralHint != null ? neuralHint.rot180Prob : -1f,
                        neuralHint != null ? neuralHint.aspectFix : 1.0f);
                rotDeg = tf.rotDeg;
                if (tf.autoStretch) {
                    effFitMode = BrotherRaster.FIT_STRETCH;
                    autoUnstretched = true;
                    aspectFix = tf.aspectFix;
                } else if (!digitalScreen) {
                    fineSkew = BrotherRaster.estimateFineSkewDeg(
                            cropLum, cDims[0], cDims[1], 0, 0, cDims[0] - 1, cDims[1] - 1);
                    if (fineSkew == 0f && neuralHint != null && Math.abs(neuralHint.angleDeg) >= 3.5f) {
                        fineSkew = neuralHint.angleDeg;
                    }
                }
            }
        }
        boolean swapAxes = (rotDeg == 90 || rotDeg == 270);
        float wDim = swapAxes ? ch : cw;
        float hDim = swapAxes ? cw : ch;
        float trueHDim = hDim * aspectFix;

        float scaleX;
        float scaleY;
        int rows;
        if (dieCut) {
            if (autoUnstretched && fitMode == BrotherRaster.FIT_BOTH) {
                float targetAsp = fixedRows / (float) Math.max(1, printablePx);
                float trueAsp = trueHDim / Math.max(1f, wDim);
                if (Math.abs(trueAsp - targetAsp) <= targetAsp * 0.12f) {
                    scaleX = printablePx / wDim;
                    scaleY = fixedRows / hDim;
                } else {
                    float fit = Math.min(printablePx / wDim, fixedRows / trueHDim);
                    scaleX = fit;
                    scaleY = fit * aspectFix;
                }
                rows = fixedRows;
            } else {
                float[] sc = BrotherRaster.computeFixedFitScales(wDim, hDim, printablePx, fixedRows, effFitMode);
                scaleX = sc[0];
                scaleY = sc[1];
                rows = fixedRows;
            }
        } else if (autoLength) {
            scaleX = printablePx / wDim;
            rows = Math.max(MIN_ROWS, Math.min(MAX_ROWS, Math.round(trueHDim * scaleX)));
            scaleY = autoUnstretched ? (rows / hDim) : scaleX;
        } else {
            rows = Math.max(MIN_ROWS, Math.min(targetRows, MAX_ROWS));
            if (autoUnstretched) {
                float fit = Math.min(printablePx / wDim, rows / trueHDim);
                scaleX = fit;
                scaleY = fit * aspectFix;
            } else {
                float[] sc = BrotherRaster.computeFixedFitScales(wDim, hDim, printablePx, rows, BrotherRaster.FIT_BOTH);
                scaleX = sc[0];
                scaleY = sc[1];
            }
        }
        if (rows > MAX_ROWS) {
            throw new IllegalArgumentException("Label longer than 3 m");
        }

        RectF srcRect300 = (crop300 != null)
                ? new RectF(crop300[0], crop300[1], crop300[2] + 1, crop300[3] + 1)
                : new RectF(0, 0, w300, h300);
        int drawW = Math.max(1, Math.round(wDim * scaleX));
        int drawH = Math.max(1, Math.round(hDim * scaleY));

        float[] pdfMesh300 = null;
        if (!customCrop && !digitalScreen && neuralHint != null && neuralHint.meshXY != null && neuralHint.meshXY.length >= 162 && crop300 != null) {
            pdfMesh300 = new float[162];
            for (int i = 0; i < 81; i++) {
                pdfMesh300[i * 2] = Math.max(0f, Math.min(w300 - 1f, neuralHint.meshXY[i * 2] * proxyDiv));
                pdfMesh300[i * 2 + 1] = Math.max(0f, Math.min(h300 - 1f, neuralHint.meshXY[i * 2 + 1] * proxyDiv));
            }
        }
        float[] pdfQuad300 = null;
        if (!customCrop && !digitalScreen && pdfMesh300 == null && neuralHint != null && neuralHint.quadXY != null
                && neuralHint.quadXY.length >= 8 && crop300 != null) {
            float[] q300 = new float[8];
            for (int i = 0; i < 4; i++) {
                q300[i * 2] = Math.max(0f, Math.min(w300 - 1f, neuralHint.quadXY[i * 2] * proxyDiv));
                q300[i * 2 + 1] = Math.max(0f, Math.min(h300 - 1f, neuralHint.quadXY[i * 2 + 1] * proxyDiv));
            }
            if (BrotherRaster.isPerspectiveQuadNeeded(q300, crop300[0], crop300[1], crop300[2], crop300[3])) {
                pdfQuad300 = q300;
            }
        }

        Bitmap dst;
        if (pdfMesh300 != null || pdfQuad300 != null) {
            int rawW = Math.max(1, Math.round(srcRect300.width()));
            int rawH = Math.max(1, Math.round(srcRect300.height()));
            Matrix rawM = new Matrix();
            rawM.setScale(RENDER_SCALE, RENDER_SCALE);
            rawM.postTranslate(-srcRect300.left, -srcRect300.top);
            Bitmap rawCropBmp = Bitmap.createBitmap(rawW, rawH, Bitmap.Config.ARGB_8888);
            rawCropBmp.eraseColor(Color.WHITE);
            try {
                page.render(rawCropBmp, null, rawM, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                if (pdfMesh300 != null) {
                    float[] localMesh = new float[162];
                    for (int i = 0; i < 81; i++) {
                        localMesh[i * 2] = pdfMesh300[i * 2] - srcRect300.left;
                        localMesh[i * 2 + 1] = pdfMesh300[i * 2 + 1] - srcRect300.top;
                    }
                    dst = placeOnCanvasMesh(rawCropBmp, localMesh, rotDeg, wDim * scaleX, hDim * scaleY,
                            devicePx, printablePx, rightMargin, rows);
                } else {
                    float[] localQuad = new float[8];
                    for (int i = 0; i < 4; i++) {
                        localQuad[i * 2] = pdfQuad300[i * 2] - srcRect300.left;
                        localQuad[i * 2 + 1] = pdfQuad300[i * 2 + 1] - srcRect300.top;
                    }
                    dst = placeOnCanvasPerspective(rawCropBmp, localQuad, rotDeg, wDim * scaleX, hDim * scaleY,
                            devicePx, printablePx, rightMargin, rows);
                }
            } finally {
                rawCropBmp.recycle();
            }
        } else {
            Matrix pdfM = new Matrix();
            pdfM.setScale(RENDER_SCALE, RENDER_SCALE);
            pdfM.postTranslate(-srcRect300.centerX(), -srcRect300.centerY());
            float totalAngle = rotDeg + fineSkew;
            if (Math.abs(totalAngle) >= 0.30f) pdfM.postRotate(totalAngle);
            pdfM.postScale(scaleX, scaleY);
            pdfM.postTranslate(drawW / 2f, drawH / 2f);

            Bitmap labelBmp = Bitmap.createBitmap(drawW, drawH, Bitmap.Config.ARGB_8888);
            labelBmp.eraseColor(Color.WHITE);
            page.render(labelBmp, null, pdfM, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);

            int areaLeft = devicePx - rightMargin - printablePx;
            dst = Bitmap.createBitmap(devicePx, rows, Bitmap.Config.ARGB_8888);
            dst.eraseColor(Color.WHITE);
            try {
                Canvas c = new Canvas(dst);
                c.save();
                c.clipRect(areaLeft, 0, areaLeft + printablePx, rows);
                c.drawBitmap(labelBmp, areaLeft + (printablePx - drawW) / 2f,
                        (rows - drawH) / 2f, null);
                c.restore();
            } finally {
                labelBmp.recycle();
            }
        }
        try {
            float[] pNorm = BrotherRaster.cropToNormalized(crop300, w300, h300);
            float pDfW = drawW / (float) Math.max(1, printablePx);
            float pDfH = drawH / (float) Math.max(1, rows);
            if (twoColor) {
                byte[][] layers = packTwoColor(dst, thresholdByte, halftoneMode, tuning);
                return new PageRaster(layers[0], layers[1], rows,
                        describe(crop300, rotDeg, halftoneMode, true, autoUnstretched),
                        null, 0, autoUnstretched, pNorm, rotDeg, pDfW, pDfH);
            }
            byte[] data = packHalftone(dst, thresholdByte, halftoneMode, tuning, digitalScreen ? null : neuralHint);
            return new PageRaster(data, null, rows,
                    describe(crop300, rotDeg, halftoneMode, false, autoUnstretched),
                    null, 0, autoUnstretched, pNorm, rotDeg, pDfW, pDfH);
        } finally {
            dst.recycle();
        }
    }

    /** Unpacks a rendered {@link PageRaster} into a WYSIWYG preview Bitmap (B/W or Black+Red). */
    public static Bitmap previewBitmap(PageRaster pr, int devicePx,
                                       int printablePx, int rightMargin) {
        int[] pixels = (pr.redData != null)
                ? BrotherRaster.unpackTwoColorPixels(
                        pr.data, pr.redData, devicePx, printablePx, rightMargin, pr.rows)
                : BrotherRaster.unpackPrintablePixels(
                        pr.data, devicePx, printablePx, rightMargin, pr.rows);
        int rows = pr.rows;
        Bitmap full = Bitmap.createBitmap(pixels, printablePx, rows, Bitmap.Config.ARGB_8888);
        full.setHasMipMap(true);
        int maxDim = 2400;
        if (rows <= maxDim && printablePx <= maxDim) {
            return full;
        }
        float scale = maxDim / (float) Math.max(rows, printablePx);
        int sw = Math.max(1, Math.round(printablePx * scale));
        int sh = Math.max(1, Math.round(rows * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(full, sw, sh, true);
        if (scaled != full) {
            scaled.setHasMipMap(true);
            full.recycle();
        }
        return scaled;
    }

    private static String describe(int[] crop, int rotDeg, int halftoneMode,
                                   boolean twoColor, boolean autoUnstretched) {
        StringBuilder sb = new StringBuilder();
        if (crop != null) {
            float w = (crop[2] - crop[0] + 1) / 300f * 25.4f;
            float h = (crop[3] - crop[1] + 1) / 300f * 25.4f;
            sb.append("auto-cropped to ").append(String.format(
                    java.util.Locale.US, "%.0f x %.0f mm", w, h));
        } else {
            sb.append("no crop");
        }
        if (rotDeg != 0) sb.append(", rotated ").append(rotDeg).append("\u00b0");
        if (autoUnstretched) sb.append(", auto-unrotated + aspect-restored");
        if (halftoneMode == BrotherRaster.HALFTONE_AUTO) sb.append(", smart region B/W+dither");
        else if (halftoneMode == BrotherRaster.HALFTONE_DITHER) sb.append(", Atkinson dither");
        else sb.append(", sharp B/W");
        if (twoColor) sb.append(", Black+Red");
        return sb.toString();
    }

    private static Bitmap placeOnCanvas(Bitmap src, int[] crop, float rotDeg,
                                        float scaleX, float scaleY,
                                        int devicePx, int printablePx, int rightMargin,
                                        int rows) {
        RectF srcRect = (crop != null)
                ? new RectF(crop[0], crop[1], crop[2] + 1, crop[3] + 1)
                : new RectF(0, 0, src.getWidth(), src.getHeight());
        int areaLeft = devicePx - rightMargin - printablePx;

        Matrix tm = new Matrix();
        tm.setTranslate(-srcRect.centerX(), -srcRect.centerY());
        if (rotDeg != 0f) tm.postRotate(rotDeg);
        tm.postScale(scaleX, scaleY);
        tm.postTranslate(areaLeft + printablePx / 2f, rows / 2f);

        RectF mapped = new RectF();
        tm.mapRect(mapped, srcRect);

        Bitmap dst = Bitmap.createBitmap(devicePx, rows, Bitmap.Config.ARGB_8888);
        dst.eraseColor(Color.WHITE);
        Canvas c = new Canvas(dst);
        c.save();
        c.clipRect(areaLeft, 0, areaLeft + printablePx, rows);
        c.clipRect(mapped);
        c.drawBitmap(src, tm, new Paint(Paint.FILTER_BITMAP_FLAG));
        c.restore();
        return dst;
    }

    /**
     * Full camera-parcel sticker rectification: expands quad/mesh by +6.5% on dark backdrops,
     * warps to intrinsic aspect ratio + quadrant orientation, removes residual fine skew with
     * lossless expanded canvas, and flood-cleans exterior desk/cardboard backdrop & trims tight.
     */
    private static Bitmap rectifyCameraStickerBitmap(Bitmap src, int[] subLum, int subW, int subH,
                                                     QlLabelNet.Detection hint, boolean useMesh,
                                                     int rotDeg, int maxSide) {
        int ow = src.getWidth(), oh = src.getHeight();
        float[] quadFull = new float[8];
        System.arraycopy(hint.quadXY, 0, quadFull, 0, 8);
        float[] meshFull = null;
        if (useMesh && hint.meshXY != null && hint.meshXY.length >= 162) {
            meshFull = new float[162];
            System.arraycopy(hint.meshXY, 0, meshFull, 0, 162);
        }
        if (subLum != null && subW >= 32 && subH >= 32) {
            float sx = subW / (float) Math.max(1, ow);
            float sy = subH / (float) Math.max(1, oh);
            if (meshFull != null) {
                float[] mSub = new float[162];
                for (int i = 0; i < 81; i++) {
                    mSub[i * 2] = meshFull[i * 2] * sx;
                    mSub[i * 2 + 1] = meshFull[i * 2 + 1] * sy;
                }
                float[] mExp = BrotherRaster.expandMeshIfDarkBackdrop(subLum, subW, subH, mSub, 1.065f);
                for (int i = 0; i < 81; i++) {
                    meshFull[i * 2] = Math.max(0f, Math.min(ow - 1f, mExp[i * 2] / sx));
                    meshFull[i * 2 + 1] = Math.max(0f, Math.min(oh - 1f, mExp[i * 2 + 1] / sy));
                }
            }
            float[] qSub = new float[8];
            for (int i = 0; i < 4; i++) {
                qSub[i * 2] = quadFull[i * 2] * sx;
                qSub[i * 2 + 1] = quadFull[i * 2 + 1] * sy;
            }
            float[] qExp = BrotherRaster.expandQuadIfDarkBackdrop(subLum, subW, subH, qSub, 1.065f);
            for (int i = 0; i < 4; i++) {
                quadFull[i * 2] = Math.max(0f, Math.min(ow - 1f, qExp[i * 2] / sx));
                quadFull[i * 2 + 1] = Math.max(0f, Math.min(oh - 1f, qExp[i * 2 + 1] / sy));
            }
        }

        float[] dims = BrotherRaster.intrinsicQuadDims(quadFull);
        float scaleCap = Math.min(1f, maxSide / Math.max(1f, Math.max(dims[0], dims[1])));
        int intrW = Math.max(64, Math.round(dims[0] * scaleCap));
        int intrH = Math.max(64, Math.round(dims[1] * scaleCap));

        int normRot = ((rotDeg % 360) + 360) % 360;
        boolean swap = (normRot == 90 || normRot == 270);
        int rw = swap ? intrH : intrW;
        int rh = swap ? intrW : intrH;

        Bitmap rBmp;
        if (meshFull != null) {
            float minX = ow - 1f, minY = oh - 1f, maxX = 0f, maxY = 0f;
            for (int i = 0; i < 81; i++) {
                float x = meshFull[i * 2], y = meshFull[i * 2 + 1];
                if (x < minX) minX = x;
                if (y < minY) minY = y;
                if (x > maxX) maxX = x;
                if (y > maxY) maxY = y;
            }
            int rx0 = Math.max(0, (int) Math.floor(minX) - 2);
            int ry0 = Math.max(0, (int) Math.floor(minY) - 2);
            int rx1 = Math.min(ow - 1, (int) Math.ceil(maxX) + 2);
            int ry1 = Math.min(oh - 1, (int) Math.ceil(maxY) + 2);
            int mw = Math.max(1, rx1 - rx0 + 1);
            int mh = Math.max(1, ry1 - ry0 + 1);
            int[] srcPx = new int[mw * mh];
            src.getPixels(srcPx, 0, mw, rx0, ry0, mw, mh);
            float[] localMesh = new float[162];
            for (int i = 0; i < 81; i++) {
                localMesh[i * 2] = meshFull[i * 2] - rx0;
                localMesh[i * 2 + 1] = meshFull[i * 2 + 1] - ry0;
            }
            int[] warped = BrotherRaster.warpMeshArgb(srcPx, mw, mh, localMesh, intrW, intrH);
            Bitmap wBmp = Bitmap.createBitmap(intrW, intrH, Bitmap.Config.ARGB_8888);
            wBmp.setPixels(warped, 0, intrW, 0, 0, intrW, intrH);
            if (normRot == 0) {
                rBmp = wBmp;
            } else {
                rBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
                rBmp.eraseColor(0xFF1E1E1E);
                Canvas c = new Canvas(rBmp);
                Matrix rm = new Matrix();
                rm.setTranslate(-intrW / 2f, -intrH / 2f);
                rm.postRotate(normRot);
                rm.postTranslate(rw / 2f, rh / 2f);
                c.drawBitmap(wBmp, rm, new Paint(Paint.FILTER_BITMAP_FLAG));
                wBmp.recycle();
            }
        } else {
            float[] dstQuad;
            if (normRot == 90) dstQuad = new float[]{rw, 0f, rw, rh, 0f, rh, 0f, 0f};
            else if (normRot == 180) dstQuad = new float[]{rw, rh, 0f, rh, 0f, 0f, rw, 0f};
            else if (normRot == 270) dstQuad = new float[]{0f, rh, 0f, 0f, rw, 0f, rw, rh};
            else dstQuad = new float[]{0f, 0f, rw, 0f, rw, rh, 0f, rh};
            Matrix pm = new Matrix();
            if (!pm.setPolyToPoly(quadFull, 0, dstQuad, 0, 4)) return null;
            rBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
            rBmp.eraseColor(0xFF1E1E1E);
            Canvas c = new Canvas(rBmp);
            c.drawBitmap(src, pm, new Paint(Paint.FILTER_BITMAP_FLAG));
        }

        int[] rArgb = new int[rw * rh];
        rBmp.getPixels(rArgb, 0, rw, 0, 0, rw, rh);
        int[] probeArgb = rArgb.clone();
        BrotherRaster.cleanExteriorBackdropOnArgb(probeArgb, rw, rh);
        int[] probeLum = new int[rw * rh];
        for (int i = 0; i < probeLum.length; i++) probeLum[i] = lum(probeArgb[i]);
        float resSkew = BrotherRaster.estimateResidualStickerSkewDeg(probeLum, rw, rh);

        if (Math.abs(resSkew) >= 0.5f) {
            double rad = Math.toRadians(resSkew);
            double ac = Math.abs(Math.cos(rad)), as = Math.abs(Math.sin(rad));
            int nw = Math.max(rw, (int) Math.ceil(rw * ac + rh * as));
            int nh = Math.max(rh, (int) Math.ceil(rw * as + rh * ac));
            Bitmap skBmp = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888);
            skBmp.eraseColor(0xFF1E1E1E);
            Canvas c = new Canvas(skBmp);
            Matrix sm = new Matrix();
            sm.setTranslate(-rw / 2f, -rh / 2f);
            sm.postRotate(resSkew);
            sm.postTranslate(nw / 2f, nh / 2f);
            c.drawBitmap(rBmp, sm, new Paint(Paint.FILTER_BITMAP_FLAG));
            rBmp.recycle();
            rBmp = skBmp;
            rw = nw;
            rh = nh;
            rArgb = new int[rw * rh];
            rBmp.getPixels(rArgb, 0, rw, 0, 0, rw, rh);
        }

        int[] tb = BrotherRaster.cleanExteriorBackdropOnArgb(rArgb, rw, rh);
        rBmp.setPixels(rArgb, 0, rw, 0, 0, rw, rh);
        int tw = Math.max(1, tb[2] - tb[0] + 1);
        int th = Math.max(1, tb[3] - tb[1] + 1);
        if (tb[0] == 0 && tb[1] == 0 && tw == rw && th == rh) {
            return rBmp;
        }
        Bitmap cropped = Bitmap.createBitmap(rBmp, tb[0], tb[1], tw, th);
        rBmp.recycle();
        return cropped;
    }

    /** Perspective-rectifies a 4-corner quad (TL, TR, BR, BL) onto the printable canvas via Matrix.setPolyToPoly. */
    private static Bitmap placeOnCanvasPerspective(Bitmap src, float[] srcQuad8, int rotDeg,
                                                   float drawW, float drawH,
                                                   int devicePx, int printablePx, int rightMargin,
                                                   int rows) {
        int areaLeft = devicePx - rightMargin - printablePx;
        float cx = areaLeft + printablePx / 2f;
        float cy = rows / 2f;
        float l = cx - drawW / 2f;
        float t = cy - drawH / 2f;
        float r = cx + drawW / 2f;
        float b = cy + drawH / 2f;

        float[] dstQuad;
        int normRot = ((rotDeg % 360) + 360) % 360;
        if (normRot == 90) {
            dstQuad = new float[]{r, t, r, b, l, b, l, t};
        } else if (normRot == 180) {
            dstQuad = new float[]{r, b, l, b, l, t, r, t};
        } else if (normRot == 270) {
            dstQuad = new float[]{l, b, l, t, r, t, r, b};
        } else {
            dstQuad = new float[]{l, t, r, t, r, b, l, b};
        }

        Matrix pm = new Matrix();
        pm.setPolyToPoly(srcQuad8, 0, dstQuad, 0, 4);

        Bitmap dst = Bitmap.createBitmap(devicePx, rows, Bitmap.Config.ARGB_8888);
        dst.eraseColor(Color.WHITE);
        Canvas c = new Canvas(dst);
        c.save();
        c.clipRect(areaLeft, 0, areaLeft + printablePx, rows);
        c.clipRect(l, t, r, b);
        c.drawBitmap(src, pm, new Paint(Paint.FILTER_BITMAP_FLAG));
        c.restore();
        return dst;
    }

    /** Dewarps a curved 9x9 backward mesh via BrotherRaster.warpMeshArgb before rotating/placing on thermal canvas. */
    private static Bitmap placeOnCanvasMesh(Bitmap src, float[] meshXY162, int rotDeg,
                                            float drawW, float drawH,
                                            int devicePx, int printablePx, int rightMargin,
                                            int rows) {
        int sw = src.getWidth();
        int sh = src.getHeight();
        float minX = sw - 1f, minY = sh - 1f, maxX = 0f, maxY = 0f;
        for (int i = 0; i < 81; i++) {
            float x = meshXY162[i * 2];
            float y = meshXY162[i * 2 + 1];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
        }
        int rx0 = Math.max(0, (int) Math.floor(minX) - 2);
        int ry0 = Math.max(0, (int) Math.floor(minY) - 2);
        int rx1 = Math.min(sw - 1, (int) Math.ceil(maxX) + 2);
        int ry1 = Math.min(sh - 1, (int) Math.ceil(maxY) + 2);
        int mw = Math.max(1, rx1 - rx0 + 1);
        int mh = Math.max(1, ry1 - ry0 + 1);

        int[] srcPixels = new int[mw * mh];
        src.getPixels(srcPixels, 0, mw, rx0, ry0, mw, mh);

        float[] localMesh = new float[162];
        for (int i = 0; i < 81; i++) {
            localMesh[i * 2] = meshXY162[i * 2] - rx0;
            localMesh[i * 2 + 1] = meshXY162[i * 2 + 1] - ry0;
        }

        int normRot = ((rotDeg % 360) + 360) % 360;
        boolean swapAxes = (normRot == 90 || normRot == 270);
        int rectW = Math.max(16, Math.min(2400, Math.round(swapAxes ? drawH : drawW)));
        int rectH = Math.max(16, Math.min(2400, Math.round(swapAxes ? drawW : drawH)));
        int[] dewarpedPx = BrotherRaster.warpMeshArgb(srcPixels, mw, mh, localMesh, rectW, rectH);

        Bitmap dewarped = Bitmap.createBitmap(rectW, rectH, Bitmap.Config.ARGB_8888);
        dewarped.setPixels(dewarpedPx, 0, rectW, 0, 0, rectW, rectH);
        try {
            float sx = drawW / Math.max(1f, swapAxes ? rectH : rectW);
            float sy = drawH / Math.max(1f, swapAxes ? rectW : rectH);
            return placeOnCanvas(dewarped, null, normRot, sx, sy, devicePx, printablePx, rightMargin, rows);
        } finally {
            dewarped.recycle();
        }
    }

    /** Packs a full device-width bitmap into raster rows (sharp threshold). */
    public static byte[] pack(Bitmap bmp, int thresholdByte) {
        return pack(bmp, thresholdByte, false);
    }

    /** Packs a full device-width bitmap into raster rows (threshold or Atkinson dithering). */
    public static byte[] pack(Bitmap bmp, int thresholdByte, boolean dither) {
        return packHalftone(bmp, thresholdByte,
                dither ? BrotherRaster.HALFTONE_DITHER : BrotherRaster.HALFTONE_SHARP);
    }

    /** Packs a full device-width bitmap using {@link BrotherRaster#HALFTONE_AUTO}, SHARP, or DITHER. */
    public static byte[] packHalftone(Bitmap bmp, int thresholdByte, int halftoneMode) {
        return packHalftone(bmp, thresholdByte, halftoneMode, BrotherRaster.HalftoneTuning.DEFAULT);
    }

    /** Packs a full device-width bitmap with custom {@link BrotherRaster.HalftoneTuning}. */
    public static byte[] packHalftone(Bitmap bmp, int thresholdByte, int halftoneMode,
                                      BrotherRaster.HalftoneTuning tuning) {
        return packHalftone(bmp, thresholdByte, halftoneMode, tuning, null);
    }

    private static byte[] packHalftone(Bitmap bmp, int thresholdByte, int halftoneMode,
                                       BrotherRaster.HalftoneTuning tuning,
                                       QlLabelNet.Detection neuralHint) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] lum = new int[w * h];
        int[] line = new int[w];
        for (int y = 0; y < h; y++) {
            bmp.getPixels(line, 0, w, 0, y, w, 1);
            int base = y * w;
            for (int x = 0; x < w; x++) {
                lum[base + x] = lum(line[x]);
            }
        }
        if (neuralHint != null && halftoneMode != BrotherRaster.HALFTONE_DITHER
                && (neuralHint.illuminationNeed >= 0.55f || neuralHint.sharpenNeed >= 0.42f)) {
            lum = BrotherRaster.restoreLabelLuminance(
                    lum, w, h, neuralHint.illuminationNeed, neuralHint.sharpenNeed);
        }
        return BrotherRaster.packHalftone(lum, w, h, thresholdByte, halftoneMode, tuning);
    }

    /** Packs a full device-width bitmap into [blackPacked, redPacked] layers for DK-22251. */
    public static byte[][] packTwoColor(Bitmap bmp, int thresholdByte, int halftoneMode) {
        return packTwoColor(bmp, thresholdByte, halftoneMode, BrotherRaster.HalftoneTuning.DEFAULT);
    }

    /** Packs a full device-width bitmap into [blackPacked, redPacked] layers with custom tuning. */
    public static byte[][] packTwoColor(Bitmap bmp, int thresholdByte, int halftoneMode,
                                        BrotherRaster.HalftoneTuning tuning) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] argb = new int[w * h];
        bmp.getPixels(argb, 0, w, 0, 0, w, h);
        return BrotherRaster.packTwoColor(argb, w, h, thresholdByte, halftoneMode, tuning);
    }

    private static int[] subsampleCropLuminance(Bitmap bmp, int[] crop, int maxDim, int[] outDims) {
        int x0 = (crop != null) ? Math.max(0, crop[0]) : 0;
        int y0 = (crop != null) ? Math.max(0, crop[1]) : 0;
        int x1 = (crop != null) ? Math.min(bmp.getWidth() - 1, crop[2]) : bmp.getWidth() - 1;
        int y1 = (crop != null) ? Math.min(bmp.getHeight() - 1, crop[3]) : bmp.getHeight() - 1;
        int cw = Math.max(1, x1 - x0 + 1);
        int ch = Math.max(1, y1 - y0 + 1);
        int step = Math.max(1, (Math.max(cw, ch) + maxDim - 1) / maxDim);
        int sw = Math.max(1, cw / step);
        int sh = Math.max(1, ch / step);
        int[] lum = new int[sw * sh];
        int[] line = new int[cw];
        for (int y = 0; y < sh; y++) {
            int sy = Math.min(y1, y0 + y * step);
            bmp.getPixels(line, 0, cw, x0, sy, cw, 1);
            int base = y * sw;
            for (int x = 0; x < sw; x++) {
                lum[base + x] = lum(line[Math.min(cw - 1, x * step)]);
            }
        }
        outDims[0] = sw;
        outDims[1] = sh;
        return lum;
    }

    private static int[] subsampleLuminance(Bitmap bmp, int[] outDims) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int step = Math.max(1, Math.min(w, h) / 300);
        int sw = Math.max(1, w / step);
        int sh = Math.max(1, h / step);
        int[] lum = new int[sw * sh];
        int[] line = new int[w];
        for (int y = 0; y < sh; y++) {
            int sy = Math.min(h - 1, y * step);
            bmp.getPixels(line, 0, w, 0, sy, w, 1);
            int base = y * sw;
            for (int x = 0; x < sw; x++) {
                lum[base + x] = lum(line[Math.min(w - 1, x * step)]);
            }
        }
        outDims[0] = sw;
        outDims[1] = sh;
        return lum;
    }

    /** Detects the optimal graphics mode: HALFTONE_SHARP, HALFTONE_DITHER, or HALFTONE_AUTO (mixed). */
    public static int detectOptimalHalftone(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return BrotherRaster.HALFTONE_SHARP;
        int[] dims = new int[2];
        int[] lum = subsampleLuminance(bmp, dims);
        return BrotherRaster.detectOptimalHalftone(lum, dims[0], dims[1]);
    }

    /**
     * Expands rendered pages by {@code copies}, validates label count & continuous length caps,
     * and encodes into the final Brother raster stream (Die-Cut, 2-Color DK-22251, or Roll).
     */
    public static byte[] encodePages(List<PageRaster> rendered, int copies, String model,
                                     boolean dieCut, BrotherRaster.DieCutSpec spec,
                                     int rollMm, boolean twoColor, int cutMode, boolean hq,
                                     int maxLenMm, boolean allowLong) throws IOException {
        if (rendered == null || rendered.isEmpty()) {
            throw new IOException("Document contains no printable pages");
        }
        int safeCopies = Math.max(1, Math.min(99, copies));
        int totalLabels = rendered.size() * safeCopies;
        if (totalLabels > 500) {
            throw new IOException("Print job rejected: " + totalLabels + " labels (maximum 500)");
        }
        List<byte[]> blackPages = new ArrayList<>(totalLabels);
        List<byte[]> redPages = twoColor ? new ArrayList<byte[]>(totalLabels) : null;
        int[] rows = new int[totalLabels];
        int idx = 0;
        for (PageRaster pr : rendered) {
            for (int c = 0; c < safeCopies; c++) {
                blackPages.add(pr.data);
                if (redPages != null) redPages.add(pr.redData);
                rows[idx++] = pr.rows;
            }
        }
        if (dieCut) {
            return BrotherRaster.encodeDieCut(blackPages, rows, model, spec, cutMode, hq);
        }
        int hwMaxRows = BrotherRaster.modelMaxRows(model);
        int limitRows = Math.round(maxLenMm / 25.4f * 300f);
        if (!allowLong) {
            for (int i = 0; i < rows.length; i++) {
                if (rows[i] > limitRows) {
                    throw new IOException("Label " + (i + 1) + " would be "
                            + BrotherRaster.dotsToMm(rows[i]) + " mm long \u2013 limit: "
                            + maxLenMm + " mm. Enable \"Allow long labels\" in Settings or raise the limit.");
                }
            }
        }
        int hardCapRows = allowLong ? hwMaxRows : Math.min(limitRows, hwMaxRows);
        for (int i = 0; i < rows.length; i++) {
            if (rows[i] > hwMaxRows) {
                throw new IOException("Label " + (i + 1) + " (" + BrotherRaster.dotsToMm(rows[i])
                        + " mm) exceeds " + model + " hardware maximum ("
                        + BrotherRaster.dotsToMm(hwMaxRows) + " mm).");
            }
        }
        if (twoColor && BrotherRaster.supportsTwoColor(model)) {
            return BrotherRaster.encodeTwoColor(blackPages, redPages, rows, model,
                    cutMode, hq, hardCapRows);
        }
        return BrotherRaster.encode(blackPages, rows, model, rollMm, cutMode, hq, hardCapRows);
    }

    /**
     * Renders plain multi-line text into a crisp, auto-sized white-background label Bitmap.
     *
     * @param text          text to print (trimmed; blank input renders a minimal placeholder)
     * @param printablePx   printable width in dots @ 300 dpi
     * @param fixedRows     > 0 for die-cut fixed height, or 0 for continuous auto-height
     * @param boldFirstLine bold the first line (great for headings / recipient names)
     */
    public static Bitmap renderTextBitmap(String text, int printablePx,
                                          int fixedRows, boolean boldFirstLine) {
        String clean = text != null ? text.trim() : "";
        if (clean.isEmpty()) clean = " ";
        String normalized = clean.replace("\r\n", "\n").replace("\r", "\n");
        String[] rawLines = normalized.split("\n", -1);
        int width = Math.max(200, printablePx);
        int pad = Math.max(18, width / 24);
        int innerW = Math.max(80, width - 2 * pad);

        SpannableStringBuilder ssb = new SpannableStringBuilder(normalized);
        if (boldFirstLine) {
            int nl = normalized.indexOf('\n');
            int firstEnd = nl >= 0 ? nl : normalized.length();
            if (firstEnd > 0) {
                ssb.setSpan(new StyleSpan(Typeface.BOLD), 0, firstEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }

        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);

        int maxFont = Math.min(180, Math.max(40, width / 4));
        StaticLayout chosenLayout = null;
        int chosenHeight = Math.max(MIN_ROWS, fixedRows);

        for (int sz = maxFont; sz >= 22; sz -= 4) {
            paint.setTextSize(sz);
            StaticLayout probe = buildStaticLayout(ssb, paint, innerW, Layout.Alignment.ALIGN_NORMAL);
            int totalH = probe.getHeight() + 2 * pad;
            if (fixedRows > 0) {
                if (totalH <= fixedRows || sz <= 24) {
                    chosenLayout = probe;
                    chosenHeight = fixedRows;
                    break;
                }
            } else {
                if (probe.getLineCount() <= Math.max(rawLines.length + 2, 8) || sz <= 44) {
                    chosenLayout = probe;
                    chosenHeight = Math.max(MIN_ROWS, Math.min(MAX_ROWS, totalH));
                    break;
                }
            }
        }
        if (chosenLayout == null) {
            paint.setTextSize(24);
            chosenLayout = buildStaticLayout(ssb, paint, innerW, Layout.Alignment.ALIGN_NORMAL);
            chosenHeight = fixedRows > 0
                    ? fixedRows
                    : Math.max(MIN_ROWS, Math.min(MAX_ROWS, chosenLayout.getHeight() + 2 * pad));
        }

        boolean centerSingle = rawLines.length == 1 && chosenLayout.getLineCount() <= 2;
        if (centerSingle) {
            chosenLayout = buildStaticLayout(ssb, paint, innerW, Layout.Alignment.ALIGN_CENTER);
        }

        Bitmap bmp = Bitmap.createBitmap(width, chosenHeight, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        Canvas c = new Canvas(bmp);
        float topY = Math.max(pad, (chosenHeight - chosenLayout.getHeight()) / 2f);
        c.save();
        c.translate(pad, topY);
        chosenLayout.draw(c);
        c.restore();
        return bmp;
    }

    public static final int GEN_TEXT_ONLY = 0;
    public static final int GEN_QR_ONLY = 1;
    public static final int GEN_QR_AND_TEXT = 2;
    public static final int GEN_CODE128 = 3;

    /**
     * Renders a crisp generated label bitmap from plain text in one of 4 modes:
     *   - {@link #GEN_TEXT_ONLY}: auto-sized text label
     *   - {@link #GEN_QR_ONLY}: centered ISO QR Code (ECC M) with 4-module quiet zone
     *   - {@link #GEN_QR_AND_TEXT}: ISO QR Code paired with readable text caption
     *   - {@link #GEN_CODE128}: Code-128B 1D barcode with human-readable caption below
     */
    public static Bitmap renderGeneratedLabelBitmap(String text, int genMode,
                                                    int printablePx, int fixedRows,
                                                    boolean boldFirstLine) {
        if (genMode == GEN_TEXT_ONLY) {
            return renderTextBitmap(text, printablePx, fixedRows, boldFirstLine);
        }
        String clean = (text == null || text.trim().isEmpty()) ? "QL-Printer" : text.trim();
        int width = Math.max(200, printablePx);
        int pad = Math.max(18, width / 24);
        Paint p = new Paint();
        p.setColor(Color.BLACK);
        p.setStyle(Paint.Style.FILL);
        p.setAntiAlias(false);

        if (genMode == GEN_CODE128) {
            boolean[] bars = QlBarcodeGen.encodeCode128B(clean);
            int totalMods = bars.length + 20; // 10-module quiet zones on each side
            int modPx = Math.max(1, (width - 2 * pad) / Math.max(1, totalMods));
            int bcW = bars.length * modPx;
            int barH = fixedRows > 0
                    ? Math.max(80, Math.min(fixedRows - 2 * pad - 60, Math.round(fixedRows * 0.56f)))
                    : Math.max(140, Math.min(340, width / 3));
            TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            tp.setColor(Color.BLACK);
            tp.setTypeface(Typeface.MONOSPACE);
            tp.setTextSize(Math.max(24, Math.min(44, width / 18f)));
            StaticLayout capLayout = buildStaticLayout(clean.replace('\n', ' '), tp,
                    Math.max(80, width - 2 * pad), Layout.Alignment.ALIGN_CENTER);
            int contentH = barH + Math.max(12, pad / 2) + capLayout.getHeight();
            int height = fixedRows > 0 ? fixedRows
                    : Math.max(MIN_ROWS, Math.min(MAX_ROWS, contentH + 2 * pad));
            Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            Canvas c = new Canvas(bmp);
            int startY = Math.max(pad, (height - contentH) / 2);
            int startX = (width - bcW) / 2;
            for (int i = 0; i < bars.length; i++) {
                if (bars[i]) {
                    c.drawRect(startX + i * modPx, startY,
                            startX + (i + 1) * modPx, startY + barH, p);
                }
            }
            c.save();
            c.translate(pad, startY + barH + Math.max(12, pad / 2));
            capLayout.draw(c);
            c.restore();
            return bmp;
        }

        // QR Code (GEN_QR_ONLY or GEN_QR_AND_TEXT)
        QlBarcodeGen.Matrix2D qr = QlBarcodeGen.encodeQr(clean);
        int quiet = 4;
        int totalMods = qr.size + quiet * 2;
        if (genMode == GEN_QR_ONLY) {
            int maxQrBox = fixedRows > 0
                    ? Math.min(width - 2 * pad, fixedRows - 2 * pad)
                    : (width - 2 * pad);
            int modPx = Math.max(2, maxQrBox / Math.max(1, totalMods));
            int drawW = qr.size * modPx;
            int quietPx = quiet * modPx;
            int boxSize = drawW + 2 * quietPx;
            int height = fixedRows > 0 ? fixedRows
                    : Math.max(MIN_ROWS, Math.min(MAX_ROWS, boxSize + 2 * pad));
            Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            Canvas c = new Canvas(bmp);
            int ox = (width - drawW) / 2;
            int oy = Math.max(quietPx, (height - drawW) / 2);
            drawQrMatrix(c, qr, ox, oy, modPx, p);
            return bmp;
        }

        // GEN_QR_AND_TEXT: side-by-side on wide short die-cut, stacked vertically on continuous / tall labels
        boolean sideBySide = (fixedRows > 0 && width > fixedRows * 1.35f);
        TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        tp.setColor(Color.BLACK);
        if (sideBySide) {
            int maxQr = Math.min(fixedRows - 2 * pad, Math.round((width - 3 * pad) * 0.45f));
            int modPx = Math.max(2, maxQr / Math.max(1, totalMods));
            int drawW = qr.size * modPx;
            int qrBlockW = drawW + 2 * Math.min(pad, quiet * modPx);
            int textW = Math.max(80, width - qrBlockW - 3 * pad);
            StaticLayout tl = fitTextLayout(clean, boldFirstLine, tp, textW, fixedRows - 2 * pad);
            Bitmap bmp = Bitmap.createBitmap(width, fixedRows, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            Canvas c = new Canvas(bmp);
            int qx = pad + (qrBlockW - drawW) / 2;
            int qy = (fixedRows - drawW) / 2;
            drawQrMatrix(c, qr, qx, qy, modPx, p);
            c.save();
            c.translate(pad + qrBlockW + pad, Math.max(pad, (fixedRows - tl.getHeight()) / 2f));
            tl.draw(c);
            c.restore();
            return bmp;
        } else {
            int maxQr = fixedRows > 0
                    ? Math.min(width - 2 * pad, Math.round((fixedRows - 3 * pad) * 0.60f))
                    : Math.round((width - 2 * pad) * 0.78f);
            int modPx = Math.max(2, maxQr / Math.max(1, totalMods));
            int drawW = qr.size * modPx;
            int innerW = Math.max(80, width - 2 * pad);
            int maxTextH = fixedRows > 0 ? Math.max(48, fixedRows - drawW - 3 * pad) : Math.max(120, width);
            StaticLayout tl = fitTextLayout(clean, boldFirstLine, tp, innerW, maxTextH);
            int contentH = drawW + pad + tl.getHeight();
            int height = fixedRows > 0 ? fixedRows
                    : Math.max(MIN_ROWS, Math.min(MAX_ROWS, contentH + 2 * pad));
            Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            Canvas c = new Canvas(bmp);
            int topY = Math.max(pad, (height - contentH) / 2);
            int qx = (width - drawW) / 2;
            drawQrMatrix(c, qr, qx, topY, modPx, p);
            c.save();
            c.translate(pad, topY + drawW + pad);
            tl.draw(c);
            c.restore();
            return bmp;
        }
    }

    private static void drawQrMatrix(Canvas c, QlBarcodeGen.Matrix2D qr, int ox, int oy, int modPx, Paint p) {
        for (int my = 0; my < qr.size; my++) {
            int py = oy + my * modPx;
            for (int mx = 0; mx < qr.size; mx++) {
                if (qr.get(mx, my)) {
                    c.drawRect(ox + mx * modPx, py, ox + (mx + 1) * modPx, py + modPx, p);
                }
            }
        }
    }

    private static StaticLayout fitTextLayout(String text, boolean boldFirst, TextPaint tp,
                                              int width, int maxH) {
        String norm = text.replace("\r\n", "\n").replace("\r", "\n");
        SpannableStringBuilder ssb = new SpannableStringBuilder(norm);
        if (boldFirst) {
            int nl = norm.indexOf('\n');
            int end = nl >= 0 ? nl : norm.length();
            if (end > 0) {
                ssb.setSpan(new StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        int startSz = Math.min(64, Math.max(24, width / 10));
        for (int sz = startSz; sz >= 20; sz -= 4) {
            tp.setTextSize(sz);
            StaticLayout sl = buildStaticLayout(ssb, tp, width, Layout.Alignment.ALIGN_CENTER);
            if (sl.getHeight() <= maxH || sz <= 22) return sl;
        }
        tp.setTextSize(20);
        return buildStaticLayout(ssb, tp, width, Layout.Alignment.ALIGN_CENTER);
    }

    @SuppressWarnings("deprecation")
    private static StaticLayout buildStaticLayout(CharSequence text, TextPaint paint,
                                                  int width, Layout.Alignment align) {
        if (Build.VERSION.SDK_INT >= 23) {
            return StaticLayout.Builder.obtain(text, 0, text.length(), paint, width)
                    .setAlignment(align)
                    .setLineSpacing(0f, 1.15f)
                    .setIncludePad(false)
                    .build();
        }
        return new StaticLayout(text, paint, width, align, 1.15f, 0f, false);
    }

    /** brother_ql-compatible threshold: percent (1-99) -> byte value. */
    public static int thresholdPercentToByte(int percent) {
        if (percent < 1) percent = 1;
        if (percent > 99) percent = 99;
        return (int) Math.min(255, Math.max(0, ((100 - percent) / 100.0) * 255));
    }
}
