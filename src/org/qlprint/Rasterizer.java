package org.qlprint;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.pdf.PdfRenderer;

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

        PageRaster(byte[] data, byte[] redData, int rows, String info, String warning,
                   int shrinkPct, boolean autoUnstretched) {
            this.data = data;
            this.redData = redData;
            this.rows = rows;
            this.info = info;
            this.warning = warning;
            this.shrinkPct = shrinkPct;
            this.autoUnstretched = autoUnstretched;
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

    /** Determines automatic crop bounds: framed shipping label or densest content block, or null. */
    public static int[] detectCrop(Bitmap page300) {
        return detectCrop(page300, CROP_MARGIN_PX);
    }

    /** Determines automatic crop bounds with an explicit pixel margin. */
    public static int[] detectCrop(Bitmap page300, int marginPx) {
        int w = page300.getWidth();
        int h = page300.getHeight();
        PageLum pl = (w >= 120 && h >= 120) ? subsampleForLayout(page300) : null;
        if (pl != null) {
            List<int[]> framed = BrotherRaster.detectFramedLabels(pl.lum, pl.w, pl.h);
            if (!framed.isEmpty()) {
                int pad = Math.min(Math.max(0, marginPx), 8);
                return mapSubRect(framed.get(0), pl.step, w, h, pad);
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

        // Landscape 2-column half-sheet (e.g. PayPal / eBay / Pirate Ship 11"x8.5")
        if (pl != null && blocks.length == 2 && w > (h * 112) / 100) {
            List<int[]> cols = BrotherRaster.detectSideBySideColumns(
                    pl.lum, pl.w, pl.h, blocks[0] / pl.step, blocks[1] / pl.step);
            if (cols.size() == 2) {
                int[] c0 = cols.get(0), c1 = cols.get(1);
                boolean bc0 = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, c0[0], c0[1], c0[2], c0[3]);
                boolean bc1 = BrotherRaster.hasBarcode1D(pl.lum, pl.w, pl.h, c1[0], c1[1], c1[2], c1[3]);
                int[] pick = (bc0 && !bc1) ? c0 : ((bc1 && !bc0) ? c1
                        : (rectInk(pl, c0) >= rectInk(pl, c1) ? c0 : c1));
                return mapSubRect(pick, pl.step, w, h, Math.max(0, marginPx));
            }
        }

        int bi = pickBestRowBlock(rowInk, blocks, pl);
        return bi < 0 ? null : cropRectForRows(page300, blocks[2 * bi], blocks[2 * bi + 1], true, marginPx);
    }

    /** Detects multiple substantial label blocks stacked vertically with default 2 mm margin. */
    public static List<int[]> detectMultiCrops(Bitmap page300) {
        return detectMultiCrops(page300, CROP_MARGIN_PX);
    }

    /**
     * Detects framed shipping labels (plus any trailing RMA barcode slip), side-by-side landscape
     * 2-up sheets, or multiple substantial label blocks stacked vertically on a single page.
     */
    public static List<int[]> detectMultiCrops(Bitmap page300, int marginPx) {
        List<int[]> crops = new ArrayList<>();
        int w = page300.getWidth();
        int h = page300.getHeight();
        PageLum pl = (w >= 120 && h >= 120) ? subsampleForLayout(page300) : null;
        if (pl != null) {
            List<int[]> framed = BrotherRaster.detectFramedLabels(pl.lum, pl.w, pl.h);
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
        int[] crop = autoCrop ? detectCrop(src, cropMarginPx) : null;
        return renderBitmapWithCrop(src, crop, devicePx, printablePx, rightMargin, targetRows,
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
        List<PageRaster> out = new ArrayList<>();
        if (autoCrop && splitMulti) {
            List<int[]> crops = detectMultiCrops(src, cropMarginPx);
            if (crops.size() >= 2) {
                for (int[] crop : crops) {
                    out.add(renderBitmapWithCrop(src, crop, devicePx, printablePx, rightMargin,
                            targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                            halftoneMode, rotationMode, rollMm, twoColor, fitMode, tuning));
                }
                return out;
            }
            int[] single = crops.isEmpty() ? null : crops.get(0);
            out.add(renderBitmapWithCrop(src, single, devicePx, printablePx, rightMargin,
                    targetRows, fixedRows, dieCut, thresholdByte, autoLength,
                    halftoneMode, rotationMode, rollMm, twoColor, fitMode, tuning));
            return out;
        }
        out.add(renderBitmap(src, devicePx, printablePx, rightMargin, targetRows, fixedRows,
                dieCut, thresholdByte, autoLength, autoCrop, halftoneMode, rotationMode,
                rollMm, twoColor, fitMode, cropMarginPx, tuning));
        return out;
    }

    private static PageRaster renderBitmapWithCrop(Bitmap src, int[] crop, int devicePx,
                                                   int printablePx, int rightMargin,
                                                   int targetRows, int fixedRows,
                                                   boolean dieCut, int thresholdByte,
                                                   boolean autoLength, int halftoneMode,
                                                   int rotationMode, int rollMm,
                                                   boolean twoColor, int fitMode,
                                                   BrotherRaster.HalftoneTuning tuning) {
        float cw = (crop != null) ? crop[2] - crop[0] + 1 : src.getWidth();
        float ch = (crop != null) ? crop[3] - crop[1] + 1 : src.getHeight();

        int rotDeg;
        int effFitMode = fitMode;
        boolean autoUnstretched = false;
        if (rotationMode == ROTATE_PORTRAIT) {
            rotDeg = 0;
        } else if (rotationMode == ROTATE_LANDSCAPE) {
            rotDeg = 90;
        } else if (rotationMode == ROTATE_180) {
            rotDeg = 180;
        } else if (rotationMode == ROTATE_270) {
            rotDeg = 270;
        } else {
            float areaH = dieCut ? fixedRows : (autoLength ? MAX_ROWS : targetRows);
            rotDeg = BrotherRaster.shouldRotateToFill(cw, ch, printablePx, areaH) ? 90 : 0;
            if (fitMode == BrotherRaster.FIT_BOTH) {
                int[] cDims = new int[2];
                int[] cropLum = subsampleCropLuminance(src, crop, 900, cDims);
                int probeTargetRows = dieCut ? fixedRows
                        : (autoLength ? Math.round(printablePx * 1.5f) : targetRows);
                BrotherRaster.AutoLayoutTransform tf = BrotherRaster.detectRotatedStretchedLabel(
                        cropLum, cDims[0], cDims[1], printablePx, probeTargetRows, dieCut);
                rotDeg = tf.rotDeg;
                if (tf.autoStretch) {
                    effFitMode = BrotherRaster.FIT_STRETCH;
                    autoUnstretched = true;
                }
            }
        }
        boolean swapAxes = (rotDeg == 90 || rotDeg == 270);
        float wDim = swapAxes ? ch : cw;
        float hDim = swapAxes ? cw : ch;

        float scaleX;
        float scaleY;
        int rows;
        if (dieCut) {
            float[] sc = BrotherRaster.computeFixedFitScales(wDim, hDim, printablePx, fixedRows, effFitMode);
            scaleX = sc[0];
            scaleY = sc[1];
            rows = fixedRows;
        } else if (autoLength) {
            if (autoUnstretched) {
                scaleX = printablePx / wDim;
                float aspect = Math.max(cw, ch) / Math.max(1f, Math.min(cw, ch));
                rows = Math.max(MIN_ROWS, Math.min(MAX_ROWS, Math.round(printablePx * aspect)));
                scaleY = rows / hDim;
            } else {
                scaleX = printablePx / wDim;
                scaleY = scaleX;
                rows = Math.max(MIN_ROWS, Math.round(hDim * scaleX));
            }
        } else {
            rows = Math.max(MIN_ROWS, Math.min(targetRows, MAX_ROWS));
            float[] sc = BrotherRaster.computeFixedFitScales(wDim, hDim, printablePx, rows,
                    autoUnstretched ? BrotherRaster.FIT_STRETCH : BrotherRaster.FIT_BOTH);
            scaleX = sc[0];
            scaleY = sc[1];
        }
        if (rows > MAX_ROWS) {
            throw new IllegalArgumentException("Label longer than 3 m");
        }

        int shrinkPct = BrotherRaster.computeShrinkPercent(cw, ch, Math.min(scaleX, scaleY), rollMm, dieCut);
        String warning = BrotherRaster.checkShrinkWarning(cw, ch, Math.min(scaleX, scaleY), rollMm, dieCut);
        Bitmap dst = placeOnCanvas(src, crop, rotDeg, scaleX, scaleY, devicePx, printablePx,
                rightMargin, rows);
        try {
            if (twoColor) {
                byte[][] layers = packTwoColor(dst, thresholdByte, halftoneMode, tuning);
                return new PageRaster(layers[0], layers[1], rows,
                        describe(crop, rotDeg, halftoneMode, true, autoUnstretched),
                        warning, shrinkPct, autoUnstretched);
            }
            byte[] data = packHalftone(dst, thresholdByte, halftoneMode, tuning);
            return new PageRaster(data, null, rows,
                    describe(crop, rotDeg, halftoneMode, false, autoUnstretched),
                    warning, shrinkPct, autoUnstretched);
        } finally {
            dst.recycle();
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
        Bitmap src = render300(page);
        try {
            return renderBitmapMulti(src, devicePx, printablePx, rightMargin, targetRows,
                    fixedRows, dieCut, thresholdByte, autoLength, autoCrop, splitMulti,
                    halftoneMode, rotationMode, rollMm, twoColor, fitMode, cropMarginPx, tuning);
        } finally {
            src.recycle();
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
        int maxDim = 2400;
        if (rows <= maxDim && printablePx <= maxDim) {
            Bitmap out = Bitmap.createBitmap(printablePx, rows, Bitmap.Config.ARGB_8888);
            out.setPixels(pixels, 0, printablePx, 0, 0, printablePx, rows);
            return out;
        }
        int step = Math.max(1, (Math.max(rows, printablePx) + maxDim - 1) / maxDim);
        int sw = Math.max(1, printablePx / step);
        int sh = Math.max(1, rows / step);
        int[] small = new int[sw * sh];
        for (int y = 0; y < sh; y++) {
            int sy = Math.min(rows - 1, y * step);
            for (int x = 0; x < sw; x++) {
                int sx = Math.min(printablePx - 1, x * step);
                small[y * sw + x] = pixels[sy * printablePx + sx];
            }
        }
        Bitmap out = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
        out.setPixels(small, 0, sw, 0, 0, sw, sh);
        return out;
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

    private static Bitmap placeOnCanvas(Bitmap src, int[] crop, int rotDeg,
                                        float scaleX, float scaleY,
                                        int devicePx, int printablePx, int rightMargin,
                                        int rows) {
        RectF srcRect = (crop != null)
                ? new RectF(crop[0], crop[1], crop[2] + 1, crop[3] + 1)
                : new RectF(0, 0, src.getWidth(), src.getHeight());
        int areaLeft = devicePx - rightMargin - printablePx;

        Matrix tm = new Matrix();
        tm.setTranslate(-srcRect.centerX(), -srcRect.centerY());
        if (rotDeg != 0) tm.postRotate(rotDeg);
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
        int width = Math.max(200, printablePx);
        int pad = Math.max(18, width / 24);
        int innerW = Math.max(80, width - 2 * pad);
        String[] rawLines = clean.replace("\r\n", "\n").replace("\r", "\n").split("\n");

        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);

        int maxFont = Math.min(180, Math.max(40, width / 4));
        int chosenSize = 24;
        List<String> chosenLines = new ArrayList<>();
        int chosenHeight = Math.max(MIN_ROWS, fixedRows);

        for (int sz = maxFont; sz >= 22; sz -= 4) {
            paint.setTextSize(sz);
            List<String> wrapped = new ArrayList<>();
            for (int li = 0; li < rawLines.length; li++) {
                paint.setTypeface(boldFirstLine && li == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                wrapLine(rawLines[li], paint, innerW, wrapped);
            }
            float lineH = sz * 1.28f;
            int totalH = Math.round(wrapped.size() * lineH) + 2 * pad;
            if (fixedRows > 0) {
                if (totalH <= fixedRows || sz <= 24) {
                    chosenSize = sz;
                    chosenLines = wrapped;
                    chosenHeight = fixedRows;
                    break;
                }
            } else {
                // For continuous rolls, target a clean proportional size (at most ~6x width unless long text)
                if (wrapped.size() <= Math.max(rawLines.length + 2, 8) || sz <= 44) {
                    chosenSize = sz;
                    chosenLines = wrapped;
                    chosenHeight = Math.max(MIN_ROWS, Math.min(MAX_ROWS, totalH));
                    break;
                }
            }
        }

        Bitmap bmp = Bitmap.createBitmap(width, chosenHeight, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        Canvas c = new Canvas(bmp);
        float lineH = chosenSize * 1.28f;
        float contentH = chosenLines.size() * lineH;
        float startY = Math.max(pad, (chosenHeight - contentH) / 2f) + chosenSize * 0.85f;
        boolean centerSingle = rawLines.length == 1 && chosenLines.size() <= 2;

        for (int i = 0; i < chosenLines.size(); i++) {
            String ln = chosenLines.get(i);
            paint.setTextSize(chosenSize);
            paint.setTypeface(boldFirstLine && i == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            paint.setTextAlign(centerSingle ? Paint.Align.CENTER : Paint.Align.LEFT);
            float x = centerSingle ? (width / 2f) : pad;
            c.drawText(ln, x, startY + i * lineH, paint);
        }
        return bmp;
    }

    private static void wrapLine(String line, Paint paint, int maxW, List<String> out) {
        if (line == null || line.isEmpty()) {
            out.add("");
            return;
        }
        String[] words = line.split("\\s+");
        StringBuilder cur = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) continue;
            String cand = cur.length() == 0 ? w : (cur + " " + w);
            if (paint.measureText(cand) <= maxW) {
                cur.setLength(0);
                cur.append(cand);
            } else {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                if (paint.measureText(w) <= maxW) {
                    cur.append(w);
                } else {
                    // Break long token (e.g. URL or tracking number) across lines
                    int start = 0;
                    while (start < w.length()) {
                        int count = paint.breakText(w, start, w.length(), true, maxW, null);
                        if (count < 1) count = 1;
                        out.add(w.substring(start, start + count));
                        start += count;
                    }
                }
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
    }

    /** brother_ql-compatible threshold: percent (1-99) -> byte value. */
    public static int thresholdPercentToByte(int percent) {
        if (percent < 1) percent = 1;
        if (percent > 99) percent = 99;
        return (int) Math.min(255, Math.max(0, ((100 - percent) / 100.0) * 255));
    }
}
