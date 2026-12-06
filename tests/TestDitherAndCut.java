import org.qlprint.BrotherRaster;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Unit tests for Atkinson dithering, WYSIWYG raster unpacking, cut modes, and shrink warnings. */
public class TestDitherAndCut {
    static int fails = 0;

    static void check(String name, boolean cond) {
        System.out.println((cond ? "OK   " : "FAIL ") + name);
        if (!cond) fails++;
    }

    public static void main(String[] args) {
        // 1. Threshold packLuminance + unpackPrintablePixels round-trip
        int devW = 64;
        int rows = 8;
        int[] lum = new int[devW * rows];
        Arrays.fill(lum, 255); // white
        // Draw a vertical black bar at x=20 (inside printable area)
        int printableW = 40;
        int rightMargin = 8; // areaLeft = 64 - 8 - 40 = 16; x=20 -> px=4
        for (int y = 0; y < rows; y++) lum[y * devW + 20] = 0;

        byte[] packed = BrotherRaster.packLuminance(lum, devW, rows, 128, false);
        int[] argb = BrotherRaster.unpackPrintablePixels(packed, devW, printableW, rightMargin, rows);
        boolean roundTripOk = true;
        for (int y = 0; y < rows; y++) {
            for (int px = 0; px < printableW; px++) {
                int expect = (px == 4) ? 0xFF000000 : 0xFFFFFFFF;
                if (argb[y * printableW + px] != expect) roundTripOk = false;
            }
        }
        check("Threshold packLuminance + unpackPrintablePixels round-trip", roundTripOk);

        // 2. Atkinson dithering produces intermediate ink density on 50% gray gradient
        int gw = 64, gh = 16;
        int[] gray = new int[gw * gh];
        Arrays.fill(gray, 128);
        byte[] dithered = BrotherRaster.packLuminance(gray, gw, gh, 128, true);
        int[] dPixels = BrotherRaster.unpackPrintablePixels(dithered, gw, gw, 0, gh);
        int blackCount = 0;
        for (int p : dPixels) if (p == 0xFF000000) blackCount++;
        // 50% gray should have roughly 30%..70% black pixels (not 0% or 100%)
        check("Atkinson dither on 50% gray produces halftone (" + blackCount + "/" + dPixels.length + ")",
                blackCount > dPixels.length * 0.25 && blackCount < dPixels.length * 0.75);

        // 3. Cut modes: CUT_EACH == true, CUT_NONE == false, CUT_END differs cleanly on 2 pages
        int bpr = BrotherRaster.modelParams("QL-1110NWB")[0];
        byte[] rawPage = new byte[bpr * 10];
        List<byte[]> twoPages = Arrays.asList(rawPage, rawPage);
        int[] twoRows = new int[]{10, 10};

        byte[] bEach = BrotherRaster.encode(twoPages, twoRows, "QL-1110NWB", 62, true, true, 35433);
        byte[] mEach = BrotherRaster.encode(twoPages, twoRows, "QL-1110NWB", 62, BrotherRaster.CUT_EACH, true, 35433);
        check("CUT_EACH byte-identical to cut=true", Arrays.equals(bEach, mEach));

        byte[] bNone = BrotherRaster.encode(twoPages, twoRows, "QL-1110NWB", 62, false, true, 35433);
        byte[] mNone = BrotherRaster.encode(twoPages, twoRows, "QL-1110NWB", 62, BrotherRaster.CUT_NONE, true, 35433);
        check("CUT_NONE byte-identical to cut=false", Arrays.equals(bNone, mNone));

        byte[] mEnd = BrotherRaster.encode(twoPages, twoRows, "QL-1110NWB", 62, BrotherRaster.CUT_END, true, 35433);
        check("CUT_END produces valid non-empty stream distinct from CUT_EACH",
                mEnd.length == mEach.length && !Arrays.equals(mEnd, mEach));

        // 4. Narrow-roll shrink warning
        String warn = BrotherRaster.checkShrinkWarning(1200f, 1800f, 0.58f, 62, false);
        check("checkShrinkWarning fires for 4x6 on 62mm roll", warn != null && warn.contains("58%"));
        String noWarn = BrotherRaster.checkShrinkWarning(1200f, 1800f, 0.98f, 102, false);
        check("checkShrinkWarning silent on 102mm roll", noWarn == null);
        String noWarnDc = BrotherRaster.checkShrinkWarning(1200f, 1800f, 0.50f, 62, true);
        check("checkShrinkWarning silent for die-cut", noWarnDc == null);

        // 5. formatUptime helper
        check("formatUptime 196303s -> 2d 6h 31m",
                "2d 6h 31m".equals(BrotherRaster.DetectedMedia.formatUptime(196303)));
        check("formatUptime 3660s -> 1h 1m",
                "1h 1m".equals(BrotherRaster.DetectedMedia.formatUptime(3660)));

        // 6. Smart auto-dither heuristic (barcode vs photo/gradient)
        int[] barcode = new int[64 * 64];
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                barcode[y * 64 + x] = ((x / 4) % 2 == 0) ? 0 : 255;
            }
        }
        check("recommendDither false for crisp B/W barcode",
                !BrotherRaster.recommendDither(barcode, 64, 64));

        int[] photo = new int[64 * 64];
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                photo[y * 64 + x] = (x * 4) & 0xff; // smooth gradient 0..252
            }
        }
        check("recommendDither true for grayscale gradient/photo",
                BrotherRaster.recommendDither(photo, 64, 64));

        System.out.println(fails == 0 ? "TestDitherAndCut: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
