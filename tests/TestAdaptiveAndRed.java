import org.qlprint.BrotherRaster;

import java.util.Arrays;
import java.util.Collections;

/**
 * Unit tests for Stage 1 v2.2 features:
 *   1. Region-adaptive mixed-content segmentation (sharp barcode + dithered gradient on same label)
 *   2. Dim camera-photo paper auto-leveling (and gradient non-destruction)
 *   3. Multi-label A4 block splitting (significantBlocks)
 *   4. DK-22251 2-color (Black/Red) separation, raster protocol, and WYSIWYG unpack
 */
public class TestAdaptiveAndRed {
    static int fails = 0;

    static void check(String name, boolean cond) {
        System.out.println((cond ? "OK   " : "FAIL ") + name);
        if (!cond) fails++;
    }

    public static void main(String[] args) {
        // 1. Mixed-content label: top half = crisp 1D barcode (0/255), bottom half = smooth 0..255 gradient
        int w = 256, h = 128;
        int[] mixed = new int[w * h];
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < w; x++) {
                mixed[y * w + x] = ((x / 4) % 2 == 0) ? 0 : 255;
            }
        }
        for (int y = 64; y < 128; y++) {
            for (int x = 0; x < w; x++) {
                mixed[y * w + x] = x; // smooth horizontal gradient 0..255
            }
        }

        String desc = BrotherRaster.describeHalftoneRegions(mixed, w, h);
        check("describeHalftoneRegions detects mixed content (" + desc + ")",
                desc.contains("mixed"));

        byte[] packed = BrotherRaster.packAdaptive(mixed, w, h, 128);
        int[] argb = BrotherRaster.unpackPrintablePixels(packed, w, w, 0, h);

        // Verify top barcode rows (y = 8..48) are 100% binary crisp with zero dither speckles
        int barcodeErrors = 0;
        for (int y = 8; y < 48; y++) {
            for (int x = 0; x < w; x++) {
                int expect = ((x / 4) % 2 == 0) ? 0xFF000000 : 0xFFFFFFFF;
                if (argb[y * w + x] != expect) barcodeErrors++;
            }
        }
        check("Mixed label top barcode region 100% binary sharp (errors=" + barcodeErrors + ")",
                barcodeErrors == 0);

        // Verify bottom gradient mid-tone band (x = 96..160, y = 80..120) is smoothly halftoned (not all black/white)
        int midBlack = 0, midTotal = 0;
        for (int y = 80; y < 120; y++) {
            for (int x = 96; x < 160; x++) {
                midTotal++;
                if (argb[y * w + x] == 0xFF000000) midBlack++;
            }
        }
        check("Mixed label bottom gradient region is halftoned (" + midBlack + "/" + midTotal + ")",
                midBlack > midTotal * 0.25 && midBlack < midTotal * 0.75);

        // Verify transitions exist inside the mid-gray band (proving halftone pattern, not hard split)
        int transitions = 0;
        for (int y = 84; y < 116; y++) {
            for (int x = 97; x < 159; x++) {
                if (argb[y * w + x] != argb[y * w + x - 1]) transitions++;
            }
        }
        check("Mixed label bottom gradient has rich halftone dot transitions (" + transitions + ")",
                transitions > 300);

        // 2. Dim camera-photo auto-leveling: gray paper (192) + dark text (30) -> pure white background (255)
        int cw = 128, ch = 128;
        int[] camPhoto = new int[cw * ch];
        Arrays.fill(camPhoto, 192);
        for (int y = 32; y < 96; y++) {
            for (int x = 24; x < 104; x++) {
                if ((x % 16) < 4) camPhoto[y * cw + x] = 30;
            }
        }
        int[] leveled = BrotherRaster.autoLevelPaper(camPhoto, cw, ch);
        check("autoLevelPaper stretches dim gray paper (192) to pure white (255)",
                leveled[0] == 255 && leveled[10] == 255);
        check("autoLevelPaper stretches dark ink (30) to pure black (0)",
                leveled[40 * cw + 32] == 0);

        byte[] camPacked = BrotherRaster.packAdaptive(camPhoto, cw, ch, 128);
        int[] camArgb = BrotherRaster.unpackPrintablePixels(camPacked, cw, cw, 0, ch);
        int bgNoise = 0;
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < cw; x++) {
                if (camArgb[y * cw + x] != 0xFFFFFFFF) bgNoise++;
            }
        }
        check("packAdaptive produces zero background snow on dim camera photo (noise=" + bgNoise + ")",
                bgNoise == 0);

        // Verify uniform grayscale gradient is NOT destroyed by autoLevelPaper
        int[] pureGrad = new int[256 * 64];
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 256; x++) pureGrad[y * 256 + x] = x;
        }
        int[] leveledGrad = BrotherRaster.autoLevelPaper(pureGrad, 256, 64);
        check("autoLevelPaper preserves mid-tones in uniform gradient (128 -> " + leveledGrad[128] + ")",
                Math.abs(leveledGrad[128] - 128) <= 4);

        // 3. Multi-label A4 block splitting (significantBlocks)
        long[] rowInk = new long[3300];
        // Tiny 20-row page header (should be ignored)
        for (int y = 30; y < 50; y++) rowInk[y] = 120;
        // Label 1: 600 rows dense
        for (int y = 300; y < 900; y++) rowInk[y] = 450;
        // Label 2: 600 rows dense (separated by 300 white rows)
        for (int y = 1200; y < 1800; y++) rowInk[y] = 420;
        int[] allBlocks = BrotherRaster.computeBlocks(rowInk, 150);
        int[] sig = BrotherRaster.significantBlocks(rowInk, allBlocks, 180, 0.20);
        check("significantBlocks finds exactly 2 substantial labels (got " + (sig.length / 2) + ")",
                sig.length == 4 && sig[0] == 300 && sig[1] == 899 && sig[2] == 1200 && sig[3] == 1799);

        // 4. DK-22251 Two-Color support (QL-800/810W/820NWB)
        check("supportsTwoColor true for QL-800/810W/820NWB",
                BrotherRaster.supportsTwoColor("QL-800")
                        && BrotherRaster.supportsTwoColor("QL-810W")
                        && BrotherRaster.supportsTwoColor("QL-820NWB"));
        check("supportsTwoColor false for QL-1110NWB / QL-700",
                !BrotherRaster.supportsTwoColor("QL-1110NWB")
                        && !BrotherRaster.supportsTwoColor("QL-700"));

        int devW = 720; // QL-820NWB: 90 bytes/row * 8
        int rows = 32;
        int[] twoArgb = new int[devW * rows];
        Arrays.fill(twoArgb, 0xFFFFFFFF);
        // Black block inside printable area (areaLeft = 720 - 12 - 696 = 12)
        for (int y = 4; y < 28; y++) {
            for (int x = 20; x < 120; x++) twoArgb[y * devW + x] = 0xFF000000;
            for (int x = 200; x < 300; x++) twoArgb[y * devW + x] = 0xFFE01010; // bright red
        }
        byte[][] layers = BrotherRaster.packTwoColor(twoArgb, devW, rows, 128, BrotherRaster.HALFTONE_AUTO);
        int[] unpacked = BrotherRaster.unpackTwoColorPixels(layers[0], layers[1], devW, 696, 12, rows);
        // x=50 -> px=38 should be black; x=250 -> px=238 should be red; x=400 -> px=388 should be white
        check("unpackTwoColorPixels preserves Black, Red, and White cleanly",
                unpacked[16 * 696 + 38] == 0xFF000000
                        && unpacked[16 * 696 + 238] == 0xFFD32F2F
                        && unpacked[16 * 696 + 388] == 0xFFFFFFFF);

        byte[] stream = BrotherRaster.encodeTwoColor(
                Collections.singletonList(layers[0]),
                Collections.singletonList(layers[1]),
                new int[]{rows}, "QL-820NWB", BrotherRaster.CUT_EACH, true, 35433);
        check("encodeTwoColor sets ESC i K bit 0 (0x01) and uses 0x77 0x01 / 0x77 0x02 opcodes",
                containsSeq(stream, new byte[]{0x1b, 'i', 'K', 0x09})
                        && containsSeq(stream, new byte[]{0x77, 0x01, 90})
                        && containsSeq(stream, new byte[]{0x77, 0x02, 90}));

        // Status byte 24 == 0x81 detection for DK-22251
        byte[] st = new byte[32];
        st[0] = (byte) 0x80; st[1] = 0x20; st[2] = 0x42;
        st[10] = 62; st[11] = 0x0A; st[24] = (byte) 0x81;
        BrotherRaster.DetectedMedia detRed = BrotherRaster.parseStatus(st);
        check("parseStatus detects DK-22251 twoColor roll from st[24]==0x81",
                detRed != null && detRed.twoColor && detRed.describe().contains("Black/Red"));

        // 5. High-dynamic-range thermal photo dithering on a dark, low-contrast indoor photo (lum 40..170) at default 70% (thresholdByte=76)
        int pw = 256, ph = 96;
        int[] dimPhoto = new int[pw * ph];
        for (int y = 0; y < ph; y++) {
            for (int x = 0; x < pw; x++) {
                // Smooth low-contrast photo gradient spanning only 40..170
                dimPhoto[y * pw + x] = 40 + (x * 130) / (pw - 1);
            }
        }
        for (int mode : new int[]{BrotherRaster.HALFTONE_AUTO, BrotherRaster.HALFTONE_DITHER}) {
            String tag = mode == BrotherRaster.HALFTONE_AUTO ? "HALFTONE_AUTO" : "HALFTONE_DITHER";
            byte[] pData = BrotherRaster.packHalftone(dimPhoto, pw, ph, 76, mode);
            int[] pArgb = BrotherRaster.unpackPrintablePixels(pData, pw, pw, 0, ph);
            int totalBlk = 0, shBlk = 0, midBlk = 0, hiBlk = 0;
            int bandTotal = (ph - 16) * 48;
            for (int y = 8; y < ph - 8; y++) {
                for (int x = 0; x < pw; x++) {
                    boolean blk = pArgb[y * pw + x] == 0xFF000000;
                    if (blk) {
                        totalBlk++;
                        if (x >= 16 && x < 64) shBlk++;
                        else if (x >= 104 && x < 152) midBlk++;
                        else if (x >= 192 && x < 240) hiBlk++;
                    }
                }
            }
            double overallPct = 100.0 * totalBlk / ((ph - 16) * pw);
            double shPct = 100.0 * shBlk / bandTotal;
            double midPct = 100.0 * midBlk / bandTotal;
            double hiPct = 100.0 * hiBlk / bandTotal;
            check(tag + " dim photo (40..170 @ 70%) stays bright & open (overall="
                    + String.format("%.1f", overallPct) + "%, sh=" + String.format("%.1f", shPct)
                    + "%, mid=" + String.format("%.1f", midPct) + "%, hi=" + String.format("%.1f", hiPct) + "%)",
                    overallPct > 20.0 && overallPct < 52.0
                            && shPct > midPct + 12.0 && midPct > hiPct + 12.0 && hiPct < 20.0);
        }

        // 6. Full-photo detection: portrait/landscape photo with shadows, midtones, bright sky & sharp silhouette edge
        int fw = 192, fh = 192;
        int[] fullPhoto = new int[fw * fh];
        for (int y = 0; y < fh; y++) {
            for (int x = 0; x < fw; x++) {
                int v;
                if (y < 64) {
                    // Bright sky highlight gradient (200..235) with a sharp dark silhouette branch
                    v = 200 + (y * 35) / 64;
                    if (x >= 92 && x <= 100 && y >= 20) v = 25;
                } else if (y < 144) {
                    // Rich mid-tone skin / foliage (75..175)
                    v = 75 + ((x + y) % 100);
                } else {
                    // Smooth dark shadow / coat (20..48)
                    v = 20 + (x * 28) / fw;
                }
                fullPhoto[y * fw + x] = v;
            }
        }
        check("isPredominantlyPhoto true on full-frame photo with shadows/sky/silhouette",
                BrotherRaster.isPredominantlyPhoto(fullPhoto, fw, fh));
        check("describeHalftoneRegions reports 'photo dither' on full photo",
                "photo dither".equals(BrotherRaster.describeHalftoneRegions(fullPhoto, fw, fh)));
        check("detectOptimalHalftone returns HALFTONE_AUTO on mixed barcode+gradient label",
                BrotherRaster.detectOptimalHalftone(mixed, w, h) == BrotherRaster.HALFTONE_AUTO);
        check("isPredominantlySharp true on photographed text document",
                BrotherRaster.isPredominantlySharp(camPhoto, cw, ch));

        // Verify HALFTONE_SHARP also auto-levels dim gray paper (192) to zero background noise
        byte[] sharpCam = BrotherRaster.packHalftone(camPhoto, cw, ch, 76, BrotherRaster.HALFTONE_SHARP);
        int[] sharpCamArgb = BrotherRaster.unpackPrintablePixels(sharpCam, cw, cw, 0, ch);
        int sharpBgNoise = 0;
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < cw; x++) {
                if (sharpCamArgb[y * cw + x] != 0xFFFFFFFF) sharpBgNoise++;
            }
        }
        check("HALFTONE_SHARP auto-levels dim paper to zero background noise (noise=" + sharpBgNoise + ")",
                sharpBgNoise == 0);

        // 7. Symmetric full Sharp B/W detection: 97% crisp barcode/text label + 1 tiny isolated gray smudge tile
        int sw = 256, sh = 192;
        int[] mostlyBw = new int[sw * sh];
        Arrays.fill(mostlyBw, 255);
        for (int y = 16; y < 176; y++) {
            for (int x = 16; x < 240; x++) {
                if (((x / 4) % 2) == 0) mostlyBw[y * sw + x] = 0;
            }
        }
        // Add a single isolated 16x16 anti-aliased gray smudge tile (out of ~140 active tiles)
        for (int y = 16; y < 32; y++) {
            for (int x = 16; x < 32; x++) {
                mostlyBw[y * sw + x] = 128 + ((x + y) % 8);
            }
        }
        check("isPredominantlySharp true on 97%+ B/W label with 1 stray gray tile",
                BrotherRaster.isPredominantlySharp(mostlyBw, sw, sh));
        check("describeHalftoneRegions reports 'sharp B/W' on mostly B/W label",
                "sharp B/W".equals(BrotherRaster.describeHalftoneRegions(mostlyBw, sw, sh)));

        // Configurable HalftoneTuning gamma check: lower gamma = darker (more black dots), higher gamma = lighter
        int gw = 64, gh = 64;
        int[] midGray = new int[gw * gh];
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                midGray[y * gw + x] = 110 + ((x + y) % 16);
            }
        }
        byte[] gLow = BrotherRaster.packPhotoDither(midGray, gw, gh, 76,
                new BrotherRaster.HalftoneTuning(1.00, 25, false));
        byte[] gDef = BrotherRaster.packPhotoDither(midGray, gw, gh, 76,
                BrotherRaster.HalftoneTuning.DEFAULT);
        byte[] gHigh = BrotherRaster.packPhotoDither(midGray, gw, gh, 76,
                new BrotherRaster.HalftoneTuning(2.10, 25, false));
        int dotsLow = 0, dotsDef = 0, dotsHigh = 0;
        for (byte b : gLow) dotsLow += Integer.bitCount(b & 0xff);
        for (byte b : gDef) dotsDef += Integer.bitCount(b & 0xff);
        for (byte b : gHigh) dotsHigh += Integer.bitCount(b & 0xff);
        check("HalftoneTuning gamma monotonic (gamma 1.0=" + dotsLow + " > 1.55=" + dotsDef + " > 2.1=" + dotsHigh + ")",
                dotsLow > dotsDef && dotsDef > dotsHigh);

        // v3.7.1: Full-range continuous Darkness & widened Photo Gamma (0.55..2.60) response
        byte[] d15 = BrotherRaster.packPhotoDither(midGray, gw, gh, 216, BrotherRaster.HalftoneTuning.DEFAULT); // 15%
        byte[] d45 = BrotherRaster.packPhotoDither(midGray, gw, gh, 140, BrotherRaster.HalftoneTuning.DEFAULT); // 45%
        byte[] d70 = BrotherRaster.packPhotoDither(midGray, gw, gh, 76, BrotherRaster.HalftoneTuning.DEFAULT);  // 70%
        byte[] d92 = BrotherRaster.packPhotoDither(midGray, gw, gh, 20, BrotherRaster.HalftoneTuning.DEFAULT);  // 92%
        int b15 = 0, b45 = 0, b70 = 0, b92 = 0;
        for (byte b : d15) b15 += Integer.bitCount(b & 0xff);
        for (byte b : d45) b45 += Integer.bitCount(b & 0xff);
        for (byte b : d70) b70 += Integer.bitCount(b & 0xff);
        for (byte b : d92) b92 += Integer.bitCount(b & 0xff);
        int totalMidPx = gw * gh;
        check("v3.7.1 continuous Darkness monotonic across 15%..92% (" + b15 + " < " + b45 + " < " + b70 + " < " + b92
                        + ", span=" + ((b92 - b15) * 100 / totalMidPx) + "%)",
                b15 < b45 && b45 < b70 && b70 < b92 && (b92 - b15) * 100 >= totalMidPx * 35);

        byte[] g060 = BrotherRaster.packPhotoDither(midGray, gw, gh, 76,
                new BrotherRaster.HalftoneTuning(0.60, 25, false));
        byte[] g250 = BrotherRaster.packPhotoDither(midGray, gw, gh, 76,
                new BrotherRaster.HalftoneTuning(2.50, 25, false));
        int b060 = 0, b250 = 0;
        for (byte b : g060) b060 += Integer.bitCount(b & 0xff);
        for (byte b : g250) b250 += Integer.bitCount(b & 0xff);
        check("v3.7.1 widened Gamma (0.60..2.50) strong dynamic sweep (" + b060 + " > " + dotsDef + " > " + b250 + ")",
                b060 > dotsDef + totalMidPx / 5 && dotsDef > b250 + totalMidPx / 12);

        // 8. v3.3.1 Dark-mode chat screenshot: gray bubble (56) on dark bg (18) with white text (250)
        //    must NOT create 16x16 solid-black blocks around text and must keep white text 100% readable
        int dw = 256, dh = 192;
        int[] darkChat = new int[dw * dh];
        Arrays.fill(darkChat, 18);
        // Gray chat bubble spanning x=32..224, y=24..120 (lum=56)
        for (int y = 24; y < 120; y++) {
            for (int x = 32; x < 224; x++) darkChat[y * dw + x] = 56;
        }
        // Crisp 2-px white text strokes in left half of bubble (x=48..144, y=40..104)
        for (int row = 0; row < 3; row++) {
            int ry = 44 + row * 22;
            for (int x = 48; x < 144; x += 8) {
                for (int dy = 0; dy < 10; dy++) {
                    darkChat[(ry + dy) * dw + x] = 250;
                    darkChat[(ry + dy) * dw + x + 1] = 250;
                }
            }
        }
        // Embedded white card at bottom (y=136..184) with black text
        for (int y = 136; y < 184; y++) {
            for (int x = 32; x < 224; x++) darkChat[y * dw + x] = 255;
        }
        for (int x = 48; x < 160; x += 6) {
            for (int y = 148; y < 168; y++) darkChat[y * dw + x] = 15;
        }
        byte[] darkPacked = BrotherRaster.packAdaptive(darkChat, dw, dh, 76);
        int[] darkArgb = BrotherRaster.unpackPrintablePixels(darkPacked, dw, dw, 0, dh);
        int dcWhiteOk = 0, dcWhiteTot = 0;
        int dcTextBgBlk = 0, dcTextBgTot = 0;
        int dcEmptyBgBlk = 0, dcEmptyBgTot = 0;
        for (int y = 32; y < 112; y++) {
            for (int x = 40; x < 216; x++) {
                int orig = darkChat[y * dw + x];
                boolean isBlk = darkArgb[y * dw + x] == 0xFF000000;
                if (orig == 250) {
                    dcWhiteTot++;
                    if (!isBlk) dcWhiteOk++;
                } else if (orig == 56) {
                    if (x >= 48 && x < 144 && y >= 40 && y < 104) {
                        dcTextBgTot++;
                        if (isBlk) dcTextBgBlk++;
                    } else if (x >= 160 && x < 216) {
                        dcEmptyBgTot++;
                        if (isBlk) dcEmptyBgBlk++;
                    }
                }
            }
        }
        double dcTextBgPct = 100.0 * dcTextBgBlk / Math.max(1, dcTextBgTot);
        double dcEmptyBgPct = 100.0 * dcEmptyBgBlk / Math.max(1, dcEmptyBgTot);
        check("v3.3.1 dark-mode chat preserves 100% white text (" + dcWhiteOk + "/" + dcWhiteTot
                        + ") with zero 16x16 black blocks (textBg=" + String.format("%.1f", dcTextBgPct)
                        + "%, emptyBg=" + String.format("%.1f", dcEmptyBgPct) + "%)",
                dcWhiteOk == dcWhiteTot && dcTextBgPct < 82.0 && Math.abs(dcTextBgPct - dcEmptyBgPct) <= 18.0);

        // 9. v3.3.1 Light-mode colored-bubble chat: medium-blue bubble (105) + white text (252) and
        //    light-gray bubble (218) + black text (20) on white bg (255)
        int[] lightChat = new int[dw * dh];
        Arrays.fill(lightChat, 255);
        for (int y = 16; y < 88; y++) {
            for (int x = 24; x < 232; x++) lightChat[y * dw + x] = 105;
        }
        for (int x = 44; x < 180; x += 8) {
            for (int y = 36; y < 56; y++) {
                lightChat[y * dw + x] = 252;
                lightChat[y * dw + x + 1] = 252;
            }
        }
        for (int y = 104; y < 176; y++) {
            for (int x = 24; x < 232; x++) lightChat[y * dw + x] = 218;
        }
        for (int x = 44; x < 180; x += 8) {
            for (int y = 124; y < 144; y++) {
                lightChat[y * dw + x] = 20;
                lightChat[y * dw + x + 1] = 20;
            }
        }
        byte[] lightPacked = BrotherRaster.packAdaptive(lightChat, dw, dh, 76);
        int[] lightArgb = BrotherRaster.unpackPrintablePixels(lightPacked, dw, dw, 0, dh);
        int lcWOk = 0, lcWTot = 0, lcBlueBlk = 0, lcBlueTot = 0;
        int lcBOk = 0, lcBTot = 0, lcGrayBlk = 0, lcGrayTot = 0;
        for (int y = 24; y < 80; y++) {
            for (int x = 32; x < 224; x++) {
                int orig = lightChat[y * dw + x];
                boolean isBlk = lightArgb[y * dw + x] == 0xFF000000;
                if (orig == 252) { lcWTot++; if (!isBlk) lcWOk++; }
                else if (orig == 105) { lcBlueTot++; if (isBlk) lcBlueBlk++; }
            }
        }
        for (int y = 112; y < 168; y++) {
            for (int x = 32; x < 224; x++) {
                int orig = lightChat[y * dw + x];
                boolean isBlk = lightArgb[y * dw + x] == 0xFF000000;
                if (orig == 20) { lcBTot++; if (isBlk) lcBOk++; }
                else if (orig == 218) { lcGrayTot++; if (isBlk) lcGrayBlk++; }
            }
        }
        double lcBluePct = 100.0 * lcBlueBlk / Math.max(1, lcBlueTot);
        double lcGrayPct = 100.0 * lcGrayBlk / Math.max(1, lcGrayTot);
        check("v3.3.1 light-mode chat keeps white/black text crisp (" + lcWOk + "/" + lcWTot + ", "
                        + lcBOk + "/" + lcBTot + ") & bubbles halftoned (blue=" + String.format("%.1f", lcBluePct)
                        + "%, gray=" + String.format("%.1f", lcGrayPct) + "%)",
                lcWOk == lcWTot && lcBOk == lcBTot
                        && lcBluePct > 20.0 && lcBluePct < 75.0
                        && lcGrayPct > 3.0 && lcGrayPct < 35.0);

        // 10. v3.7.3 Anti-Moiré preview downsampling: eliminates Nyquist beat waves on dithered mid-tone
        //     while keeping 1D barcode contrast sharp and preserving 2-color Red+Black channels
        int mw = 696, mh = 320;
        int[] uniformLum = new int[mw * mh];
        Arrays.fill(uniformLum, 128);
        byte[] uniformPacked = BrotherRaster.packPhotoDither(uniformLum, mw, mh, 76);
        int[] uniformArgb = BrotherRaster.unpackPrintablePixels(uniformPacked, mw, mw, 0, mh);
        int mdw = 575, mdh = 264;
        int[] downGray = BrotherRaster.downsamplePreviewArgb(uniformArgb, mw, mh, mdw, mdh);
        double sum = 0.0, sumSq = 0.0;
        int cnt = 0;
        for (int y = 16; y < mdh - 16; y++) {
            for (int x = 16; x < mdw - 16; x++) {
                int v = downGray[y * mdw + x] & 0xff;
                sum += v;
                sumSq += (double) v * v;
                cnt++;
            }
        }
        double mean = sum / Math.max(1, cnt);
        double stdDev = Math.sqrt(Math.max(0.0, (sumSq / Math.max(1, cnt)) - mean * mean));

        int bw = 696, bh = 120;
        int[] bcArgb = new int[bw * bh];
        Arrays.fill(bcArgb, 0xFFFFFFFF);
        for (int y = 12; y < bh - 12; y++) {
            for (int x = 48; x < bw - 48; x++) {
                if (((x - 48) / 6) % 2 == 0) bcArgb[y * bw + x] = 0xFF000000;
            }
        }
        int bdw = 575, bdh = 99;
        int[] downBc = BrotherRaster.downsamplePreviewArgb(bcArgb, bw, bh, bdw, bdh);
        int bcMin = 255, bcMax = 0;
        for (int x = 50; x < bdw - 50; x++) {
            int v = downBc[50 * bdw + x] & 0xff;
            if (v < bcMin) bcMin = v;
            if (v > bcMax) bcMax = v;
        }
        int bcContrast = bcMax - bcMin;

        int[] twoColSrc = new int[120 * 120];
        Arrays.fill(twoColSrc, 0xFFD32F2F);
        int[] twoColDown = BrotherRaster.downsamplePreviewArgb(twoColSrc, 120, 120, 80, 80);
        int midRed = twoColDown[40 * 80 + 40];
        int redDelta = ((midRed >> 16) & 0xff) - ((midRed >> 8) & 0xff);

        check("v3.7.3 downsamplePreviewArgb removes Moiré (stdDev=" + String.format("%.2f", stdDev)
                        + ", mean=" + String.format("%.1f", mean) + "), keeps 1D barcode contrast ("
                        + bcContrast + ") & preserves red (" + redDelta + ")",
                stdDev < 6.0 && mean > 100.0 && mean < 210.0 && bcContrast > 140 && redDelta > 100);

        // 11. v3.7.4/v3.7.5 Calibrated direct-thermal forward S-curve (f0=0.27 dead-zone) & inverse + causal-neighbor photo dithering
        boolean lutMono = BrotherRaster.thermalPreviewTone(0) == 0
                && BrotherRaster.thermalPreviewTone(255) == 255
                && BrotherRaster.thermalPreviewTone(64) == 0
                && BrotherRaster.thermalPreviewTone(211) >= 236;
        for (int i = 1; i < 256; i++) {
            if (BrotherRaster.thermalPreviewTone(i) < BrotherRaster.thermalPreviewTone(i - 1)) {
                lutMono = false;
                break;
            }
        }
        check("v3.7.4 thermalPreviewTone S-curve is monotonic with realistic dot-gain shadow & highlight response ("
                        + BrotherRaster.thermalPreviewTone(64) + ", " + BrotherRaster.thermalPreviewTone(211) + ")",
                lutMono);

        int tw = 128, th = 64;
        int[] darkPatch = new int[tw * th];
        int[] hiPatch = new int[tw * th];
        Arrays.fill(darkPatch, 36);
        Arrays.fill(hiPatch, 205);
        byte[] darkDith = BrotherRaster.packPhotoDither(darkPatch, tw, th, 76, BrotherRaster.HalftoneTuning.DEFAULT);
        byte[] hiDith = BrotherRaster.packPhotoDither(hiPatch, tw, th, 76, BrotherRaster.HalftoneTuning.DEFAULT);
        int darkBlk = 0, hiBlk = 0;
        for (byte b : darkDith) darkBlk += Integer.bitCount(b & 0xff);
        for (byte b : hiDith) hiBlk += Integer.bitCount(b & 0xff);
        double darkWhitePct = 100.0 * (tw * th - darkBlk) / (tw * th);
        double hiBlkPct = 100.0 * hiBlk / (tw * th);
        check("v3.7.4 inverse S-curve + causal-neighbor dither keeps breathable shadow pores ("
                        + String.format("%.1f", darkWhitePct) + "% white) & facial highlight dots ("
                        + String.format("%.1f", hiBlkPct) + "% black)",
                darkWhitePct >= 18.0 && hiBlkPct >= 8.0 && hiBlkPct <= 35.0);

        System.out.println(fails == 0 ? "TestAdaptiveAndRed: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }

    private static boolean containsSeq(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
