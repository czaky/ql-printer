import org.qlprint.BrotherRaster;
import org.qlprint.QlLayout;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;

/** Best-fill orientation & rotated-stretched shipping-label detection unit tests. */
public class TestRotate {
    static int fails = 0;

    static void t(String name, float pw, float ph, float aw, float ah, boolean expect) {
        boolean got = BrotherRaster.shouldRotateToFill(pw, ph, aw, ah);
        System.out.println((got == expect ? "OK   " : "FAIL ") + name);
        if (got != expect) fails++;
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "OK   " : "FAIL ") + name);
        if (!ok) fails++;
    }

    /** Renders a synthetic 4x6 shipping label (800x1200) with text, divider rules, and 1D barcode. */
    private static BufferedImage makeShippingLabel(int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setColor(Color.BLACK);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);

        g.drawRect(20, 20, w - 41, h - 41);
        g.fillRect(20, 170, w - 40, 6);
        g.fillRect(20, 560, w - 40, 6);
        g.fillRect(20, 960, w - 40, 6);

        g.setFont(new Font("SansSerif", Font.BOLD, 56));
        g.drawString("PRIORITY MAIL", 55, 110);

        g.setFont(new Font("SansSerif", Font.BOLD, 34));
        g.drawString("SHIP TO:", 55, 240);
        g.setFont(new Font("SansSerif", Font.PLAIN, 36));
        g.drawString("JANE DOE", 55, 305);
        g.drawString("742 EVERGREEN TERRACE", 55, 365);
        g.drawString("SPRINGFIELD OR 97477", 55, 425);
        g.drawString("UNITED STATES", 55, 485);

        g.setFont(new Font("SansSerif", Font.BOLD, 32));
        g.drawString("RETURN ORDER 114-8392014", 55, 635);
        g.drawString("WEIGHT 2.4 LB  ZONE 04", 55, 700);
        g.drawString("HUB SEA-09  ROUTE C12", 55, 765);
        g.drawString("TRACKING TBA 9482 7710", 55, 830);
        g.drawString("AMAZON FULFILLMENT CTR", 55, 895);

        // 1D vertical-bar tracking barcode at bottom
        for (int x = 70; x < w - 70; x += 12) {
            int bw = ((x / 12) % 3 == 0) ? 7 : 4;
            g.fillRect(x, 995, bw, 150);
        }
        g.dispose();
        return img;
    }

    private static BufferedImage rotate90CCW(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        BufferedImage dst = new BufferedImage(h, w, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, h, w);
        AffineTransform at = new AffineTransform();
        at.translate(0, w);
        at.rotate(-Math.PI / 2.0);
        g.drawImage(src, at, null);
        g.dispose();
        return dst;
    }

    private static BufferedImage stretchTo(BufferedImage src, int dstW, int dstH) {
        BufferedImage dst = new BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, dstW, dstH);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, dstW, dstH, null);
        g.dispose();
        return dst;
    }

    private static int[] toLum(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        int[] lum = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = img.getRGB(x, y);
                lum[y * w + x] = (((rgb >> 16) & 0xff) * 30
                        + ((rgb >> 8) & 0xff) * 59 + (rgb & 0xff) * 11) / 100;
            }
        }
        return lum;
    }

    public static void main(String[] a) {
        t("Continuous + Landscape doc",     283, 177, 696, 99999, true);
        t("Continuous + Portrait doc",      177, 283, 696, 99999, false);
        t("DieCut 62x100 + Landscape doc",  283, 177, 696, 1109,  true);
        t("DieCut 62x100 + Portrait doc",   177, 283, 696, 1109,  false);
        t("DieCut 102x51 + Landscape doc",  291, 146, 1164, 526,  false);
        t("DieCut 102x51 + Portrait doc",   146, 291, 1164, 526,  true);
        t("DieCut 52x29 + Landscape doc",   147,  82, 578,  271,  false);
        t("Format 62x29 + Landscape doc",   255, 177, 696,  343,  false);
        t("Continuous + Banner 1000x200",   2835, 567, 696, 99999, true);

        // Rotated & aspect-stretched Amazon label detection (103x164 die-cut = 1200x1878 px)
        BufferedImage upright4x6 = makeShippingLabel(800, 1200);
        BrotherRaster.AutoLayoutTransform r1 = BrotherRaster.detectRotatedStretchedLabel(
                toLum(upright4x6), 800, 1200, 1200, 1878, true);
        check("Upright 4x6 label -> rotDeg=0, no stretch",
                !r1.detectedRotatedStretch && !r1.autoStretch && r1.rotDeg == 0);

        // Rotated 90 deg left to 6x4 WITHOUT stretching (1200x800): standard auto-rotate handles it cleanly
        BufferedImage rotUnstretched = rotate90CCW(upright4x6);
        BrotherRaster.AutoLayoutTransform r2 = BrotherRaster.detectRotatedStretchedLabel(
                toLum(rotUnstretched), 1200, 800, 1200, 1878, true);
        check("Unstretched 6x4 sideways label -> standard rotDeg=90, no stretch",
                !r2.detectedRotatedStretch && !r2.autoStretch && r2.rotDeg == 90);

        // Valid native sideways 4x6 carrier label (designed 6x4, rotated 90 CCW into 800x1200 WITHOUT stretch)
        BufferedImage landscape6x4 = makeShippingLabel(1200, 800);
        BufferedImage nativeSideways4x6 = rotate90CCW(landscape6x4);
        BrotherRaster.AutoLayoutTransform r3 = BrotherRaster.detectRotatedStretchedLabel(
                toLum(nativeSideways4x6), 800, 1200, 1200, 1878, true);
        check("Valid native sideways 4x6 carrier label (unstretched) -> rotDeg=0, no stretch",
                !r3.detectedRotatedStretch && !r3.autoStretch && r3.rotDeg == 0);

        // Amazon bug: 4x6 portrait label rotated 90 deg left AND stretched into 800x1200 portrait box!
        BufferedImage amazonStretched = stretchTo(rotUnstretched, 800, 1200);
        BrotherRaster.AutoLayoutTransform r4 = BrotherRaster.detectRotatedStretchedLabel(
                toLum(amazonStretched), 800, 1200, 1200, 1878, true);
        check("Amazon 90-deg left rotated + stretched into portrait -> rotDeg=90 + autoStretch=true",
                r4.detectedRotatedStretch && r4.autoStretch && r4.rotDeg == 90);

        // Same Amazon bug on continuous roll (62mm roll = 696px)
        BrotherRaster.AutoLayoutTransform r5 = BrotherRaster.detectRotatedStretchedLabel(
                toLum(amazonStretched), 800, 1200, 696, 1044, false);
        check("Amazon 90-deg left rotated + stretched on continuous roll -> rotDeg=90 + autoStretch=true",
                r5.detectedRotatedStretch && r5.autoStretch && r5.rotDeg == 90);

        // Near-square padded 90-deg left sideways label (960x1020, unstretched): auto-rotates 90 CW upright
        BufferedImage nearSqPadded = new BufferedImage(960, 1020, BufferedImage.TYPE_INT_RGB);
        Graphics2D gn = nearSqPadded.createGraphics();
        gn.setColor(Color.WHITE);
        gn.fillRect(0, 0, 960, 1020);
        gn.drawImage(rotUnstretched, 0, 110, 960, 640, null);
        gn.dispose();
        BrotherRaster.AutoLayoutTransform r6 = BrotherRaster.detectRotatedStretchedLabel(
                toLum(nearSqPadded), 960, 1020, 1200, 1822, true);
        check("Near-square padded 90-deg left sideways label -> rotDeg=90, no stretch",
                !r6.detectedRotatedStretch && !r6.autoStretch && r6.rotDeg == 90);

        // Landscape-squeezed upright 4x6 label (0 deg, 800x1200 squeezed into 1200x750 landscape!)
        BufferedImage landscapeSqueezed = stretchTo(upright4x6, 1200, 750);
        BrotherRaster.AutoLayoutTransform r7 = BrotherRaster.detectRotatedStretchedLabel(
                toLum(landscapeSqueezed), 1200, 750, 1200, 1878, true);
        check("Landscape-squeezed upright 4x6 -> rotDeg=0, autoStretch=true, aspectFix~2.1 ("
                + String.format(java.util.Locale.US, "%.2f", r7.aspectFix) + ")",
                r7.rotDeg == 0 && r7.autoStretch && r7.aspectFix >= 1.75f && r7.aspectFix <= 2.35f);

        // Squeezed QR finder pattern (1:1 square QR squeezed 1.75x wide, zero text!)
        BufferedImage qrSq = new BufferedImage(400, 400, BufferedImage.TYPE_INT_RGB);
        Graphics2D gq = qrSq.createGraphics();
        gq.setColor(Color.WHITE);
        gq.fillRect(0, 0, 400, 400);
        int mod = 10;
        int[][] finders = new int[][]{{60, 60}, {270, 60}, {60, 270}};
        for (int[] f : finders) {
            gq.setColor(Color.BLACK);
            gq.fillRect(f[0], f[1], 7 * mod, 7 * mod);
            gq.setColor(Color.WHITE);
            gq.fillRect(f[0] + mod, f[1] + mod, 5 * mod, 5 * mod);
            gq.setColor(Color.BLACK);
            gq.fillRect(f[0] + 2 * mod, f[1] + 2 * mod, 3 * mod, 3 * mod);
        }
        gq.dispose();
        float qrNormalFix = BrotherRaster.estimateGeometricAspectFix(toLum(qrSq), 400, 400);
        check("Unstretched 1:1 QR finder -> aspectFix == 1.00 (" + qrNormalFix + ")",
                Math.abs(qrNormalFix - 1.0f) < 0.05f);
        BufferedImage qrWide = stretchTo(qrSq, 700, 400); // 1.75x wide!
        float qrWideFix = BrotherRaster.estimateGeometricAspectFix(toLum(qrWide), 700, 400);
        check("1.75x wide squeezed QR finder (zero text) -> aspectFix ~ 1.75 ("
                + String.format(java.util.Locale.US, "%.2f", qrWideFix) + ")",
                qrWideFix >= 1.57f && qrWideFix <= 1.93f);

        // Squeezed concentric 3-ring UPS MaxiCode bullseye (1.65x wide ellipse) vs plain "OOOO 0000" text
        BufferedImage bullSq = new BufferedImage(360, 360, BufferedImage.TYPE_INT_RGB);
        Graphics2D gb = bullSq.createGraphics();
        gb.setColor(Color.WHITE);
        gb.fillRect(0, 0, 360, 360);
        gb.setColor(Color.BLACK);
        gb.fillOval(110, 110, 140, 140);
        gb.setColor(Color.WHITE);
        gb.fillOval(128, 128, 104, 104);
        gb.setColor(Color.BLACK);
        gb.fillOval(146, 146, 68, 68);
        gb.setColor(Color.WHITE);
        gb.fillOval(162, 162, 36, 36);
        gb.setColor(Color.BLACK);
        gb.fillOval(172, 172, 16, 16);
        gb.dispose();
        BufferedImage bullWide = stretchTo(bullSq, 594, 360); // 1.65x wide ellipse!
        float bullFix = BrotherRaster.estimateGeometricAspectFix(toLum(bullWide), 594, 360);
        check("1.65x wide squeezed MaxiCode bullseye ellipse -> aspectFix ~ 1.65 ("
                + String.format(java.util.Locale.US, "%.2f", bullFix) + ")",
                bullFix >= 1.47f && bullFix <= 1.83f);

        BufferedImage textO = new BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D go = textO.createGraphics();
        go.setColor(Color.WHITE);
        go.fillRect(0, 0, 400, 200);
        go.setColor(Color.BLACK);
        go.setFont(new Font("SansSerif", Font.BOLD, 42));
        go.drawString("OOOO 0000 OOOO", 20, 110);
        go.dispose();
        float oFix = BrotherRaster.estimateGeometricAspectFix(toLum(textO), 400, 200);
        check("Plain text 'OOOO 0000' never triggers bullseye aspectFix (" + oFix + ")",
                Math.abs(oFix - 1.0f) < 0.05f);

        // 3D Perspective Homography rectification: synthetically trapezoid-warped 1D barcode -> flat barcode
        int flatW = 360, flatH = 240;
        int[] flatBc = new int[flatW * flatH];
        java.util.Arrays.fill(flatBc, 255);
        for (int x = 36; x < flatW - 36; x += 10) {
            int bw = ((x / 10) % 3 == 0) ? 6 : 3;
            for (int y = 40; y < flatH - 40; y++) {
                for (int dx = 0; dx < bw && x + dx < flatW; dx++) {
                    flatBc[y * flatW + x + dx] = 0;
                }
            }
        }
        check("Flat synthetic 1D barcode baseline hasBarcode1D == true",
                BrotherRaster.hasBarcode1D(flatBc, flatW, flatH, 0, 0, flatW - 1, flatH - 1));

        // Forward-warp flatBc into a severe 3D trapezoid inside a 480x360 canvas
        int canW = 480, canH = 360;
        float[] trapQuad = new float[]{105f, 45f, 375f, 65f, 435f, 315f, 45f, 295f};
        check("isPerspectiveQuadNeeded true for 3D trapezoid quad",
                BrotherRaster.isPerspectiveQuadNeeded(trapQuad, 45, 45, 435, 315));
        float[] axisRect = new float[]{45f, 45f, 435f, 45f, 435f, 315f, 45f, 315f};
        check("isPerspectiveQuadNeeded false for axis-aligned rectangle",
                !BrotherRaster.isPerspectiveQuadNeeded(axisRect, 45, 45, 435, 315));

        double[] HdstToSrc = BrotherRaster.solveHomography3x3(trapQuad, flatW, flatH);
        check("solveHomography3x3 returns valid 9-element matrix", HdstToSrc != null && HdstToSrc.length == 9);

        // Build trapezoid-warped canvas by splatting with inverse of trapQuad -> flatBc
        int[] warped = new int[canW * canH];
        java.util.Arrays.fill(warped, 220);
        // Solve canvas -> flatBc by mapping trapQuad to [0..flatW-1, 0..flatH-1] via 3x3 matrix inverse
        double a00 = HdstToSrc[0], a01 = HdstToSrc[1], a02 = HdstToSrc[2];
        double a10 = HdstToSrc[3], a11 = HdstToSrc[4], a12 = HdstToSrc[5];
        double a20 = HdstToSrc[6], a21 = HdstToSrc[7], a22 = HdstToSrc[8];
        double det = a00 * (a11 * a22 - a12 * a21) - a01 * (a10 * a22 - a12 * a20) + a02 * (a10 * a21 - a11 * a20);
        double[] invH = new double[]{
                (a11 * a22 - a12 * a21) / det, (a02 * a21 - a01 * a22) / det, (a01 * a12 - a02 * a11) / det,
                (a12 * a20 - a10 * a22) / det, (a00 * a22 - a02 * a20) / det, (a02 * a10 - a00 * a12) / det,
                (a10 * a21 - a11 * a20) / det, (a01 * a20 - a00 * a21) / det, (a00 * a11 - a01 * a10) / det
        };
        for (int cy = 0; cy < canH; cy++) {
            for (int cx = 0; cx < canW; cx++) {
                double dn = invH[6] * cx + invH[7] * cy + invH[8];
                double fx = (invH[0] * cx + invH[1] * cy + invH[2]) / dn;
                double fy = (invH[3] * cx + invH[4] * cy + invH[5]) / dn;
                int ix = (int) Math.round(fx);
                int iy = (int) Math.round(fy);
                if (ix >= 0 && ix < flatW && iy >= 0 && iy < flatH) {
                    warped[cy * canW + cx] = flatBc[iy * flatW + ix];
                }
            }
        }
        int[] rectified = BrotherRaster.warpPerspectiveLuminance(warped, canW, canH, trapQuad, flatW, flatH);
        check("warpPerspectiveLuminance rectifies 3D trapezoid barcode back to hasBarcode1D == true",
                BrotherRaster.hasBarcode1D(rectified, flatW, flatH, 0, 0, flatW - 1, flatH - 1));

        // 9x9 Curved-cylinder backward mesh dewarper: bow a 1D barcode onto a cylindrical poly-mailer & rectify
        int cylW = 480, cylH = 360;
        int[] curvedLum = new int[cylW * cylH];
        int[] curvedArgb = new int[cylW * cylH];
        java.util.Arrays.fill(curvedLum, 220);
        java.util.Arrays.fill(curvedArgb, 0xFFDCDCDC);
        double cylCx = 240.0, cylCy = 180.0;
        double arcAmp = 34.0; // strong vertical cylinder bow across the barcode bars
        for (int cy = 0; cy < cylH; cy++) {
            for (int cx = 0; cx < cylW; cx++) {
                double uc = (cx - cylCx) / flatW; // [-0.5..+0.5]
                double lyFlat = (cy - cylCy) - arcAmp * (1.0 - 4.0 * uc * uc);
                double vc = lyFlat / flatH;
                if (uc >= -0.5 && uc <= 0.5 && vc >= -0.5 && vc <= 0.5) {
                    int fx = Math.max(0, Math.min(flatW - 1, (int) Math.round((uc + 0.5) * (flatW - 1))));
                    int fy = Math.max(0, Math.min(flatH - 1, (int) Math.round((vc + 0.5) * (flatH - 1))));
                    int v = flatBc[fy * flatW + fx];
                    curvedLum[cy * cylW + cx] = v;
                    curvedArgb[cy * cylW + cx] = 0xFF000000 | (v << 16) | (v << 8) | v;
                }
            }
        }
        float[] cylMesh = new float[9 * 9 * 2];
        for (int gy = 0; gy < 9; gy++) {
            double vc = gy / 8.0 - 0.5;
            for (int gx = 0; gx < 9; gx++) {
                double uc = gx / 8.0 - 0.5;
                int idx = (gy * 9 + gx) * 2;
                cylMesh[idx] = (float) (cylCx + uc * flatW);
                cylMesh[idx + 1] = (float) (cylCy + vc * flatH + arcAmp * (1.0 - 4.0 * uc * uc));
            }
        }
        int[] meshRectLum = BrotherRaster.warpMeshLuminance(curvedLum, cylW, cylH, cylMesh, flatW, flatH);
        check("warpMeshLuminance rectifies curved-cylinder 1D barcode back to hasBarcode1D == true",
                BrotherRaster.hasBarcode1D(meshRectLum, flatW, flatH, 0, 0, flatW - 1, flatH - 1));
        int[] meshRectArgb = BrotherRaster.warpMeshArgb(curvedArgb, cylW, cylH, cylMesh, flatW, flatH);
        int[] argbLum = new int[flatW * flatH];
        for (int i = 0; i < argbLum.length; i++) argbLum[i] = meshRectArgb[i] & 0xFF;
        check("warpMeshArgb rectifies curved-cylinder 1D barcode back to hasBarcode1D == true",
                BrotherRaster.hasBarcode1D(argbLum, flatW, flatH, 0, 0, flatW - 1, flatH - 1));

        // v3.3.4: Upright portrait QR return card (horizontal text + dense dashed-border QR code)
        // must stay at 0 deg even when neuralRot90Prob is falsely high (0.99f) and aspectFix ~ 1.0
        BufferedImage qrReturnCard = new BufferedImage(800, 1150, BufferedImage.TYPE_INT_RGB);
        Graphics2D grc = qrReturnCard.createGraphics();
        grc.setColor(Color.WHITE);
        grc.fillRect(0, 0, 800, 1150);
        grc.setColor(new Color(200, 200, 200));
        grc.drawRect(30, 30, 740, 560);
        grc.setColor(Color.BLACK);
        grc.setFont(new Font("SansSerif", Font.BOLD, 30));
        grc.drawString("Item Descriptions", 50, 76);
        grc.drawString("Quantity", 610, 76);
        grc.setFont(new Font("SansSerif", Font.PLAIN, 28));
        String[] descLines = {
            "Silicone Protective Case Pro -",
            "Durable Matte Black | Only",
            "compatible with standard",
            "accessories, 100% plastic-free",
            "packaging and drop-off ready"
        };
        for (int i = 0; i < descLines.length; i++) {
            grc.drawString(descLines[i], 150, 160 + i * 44);
        }
        grc.drawString("1", 630, 160);
        grc.setFont(new Font("SansSerif", Font.BOLD, 34));
        grc.drawString("QR Code Label", 40, 660);
        grc.setFont(new Font("SansSerif", Font.PLAIN, 28));
        grc.drawString("Scan the QR Code.", 40, 710);
        // Dashed border around dense 2D QR code
        java.awt.BasicStroke dashed = new java.awt.BasicStroke(
                4f, java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_MITER,
                10f, new float[]{10f, 8f}, 0f);
        grc.setStroke(dashed);
        grc.setColor(new Color(90, 90, 90));
        grc.drawRect(220, 750, 360, 360);
        grc.setColor(Color.BLACK);
        java.util.Random qrRnd = new java.util.Random(42L);
        int qMod = 10;
        for (int r = 0; r < 29; r++) {
            for (int c = 0; c < 29; c++) {
                boolean finder = (r < 7 && c < 7) || (r < 7 && c >= 22) || (r >= 22 && c < 7);
                boolean sep = !finder && ((r < 8 && c < 8) || (r < 8 && c >= 21) || (r >= 21 && c < 8));
                int lr = (r >= 22) ? (r - 22) : r;
                int lc = (c >= 22) ? (c - 22) : c;
                boolean dark = finder
                        ? (lr == 0 || lc == 0 || lr == 6 || lc == 6
                        || (lr >= 2 && lr <= 4 && lc >= 2 && lc <= 4))
                        : (!sep && qrRnd.nextBoolean());
                if (dark) grc.fillRect(255 + c * qMod, 785 + r * qMod, qMod, qMod);
            }
        }
        grc.dispose();
        BrotherRaster.AutoLayoutTransform rQrCard = BrotherRaster.detectDistortedLabelTransform(
                toLum(qrReturnCard), 800, 1150, 1200, 1822, true, 0.99f, 0.0f, 1.004f);
        check("v3.3.4 upright portrait QR return card stays 0 deg despite false neuralRot90Prob=0.99 ("
                + "rot=" + rQrCard.rotDeg + ", stretch=" + rQrCard.autoStretch + ")",
                rQrCard.rotDeg == 0 && !rQrCard.autoStretch && rQrCard.aspectFix == 1.0f);

        // v3.3.4: Minimal-text portrait QR card (textWinCount < 3) stays 0 deg despite false neuralRot90Prob=0.98
        BufferedImage minQrCard = new BufferedImage(640, 960, BufferedImage.TYPE_INT_RGB);
        Graphics2D gmq = minQrCard.createGraphics();
        gmq.setColor(Color.WHITE);
        gmq.fillRect(0, 0, 640, 960);
        gmq.setColor(Color.BLACK);
        gmq.setFont(new Font("SansSerif", Font.BOLD, 34));
        gmq.drawString("QR", 290, 140);
        for (int r = 0; r < 29; r++) {
            for (int c = 0; c < 29; c++) {
                boolean finder = (r < 7 && c < 7) || (r < 7 && c >= 22) || (r >= 22 && c < 7);
                boolean sep = !finder && ((r < 8 && c < 8) || (r < 8 && c >= 21) || (r >= 21 && c < 8));
                int lr = (r >= 22) ? (r - 22) : r;
                int lc = (c >= 22) ? (c - 22) : c;
                boolean dark = finder
                        ? (lr == 0 || lc == 0 || lr == 6 || lc == 6
                        || (lr >= 2 && lr <= 4 && lc >= 2 && lc <= 4))
                        : (!sep && qrRnd.nextBoolean());
                if (dark) gmq.fillRect(145 + c * 12, 260 + r * 12, 12, 12);
            }
        }
        gmq.dispose();
        BrotherRaster.AutoLayoutTransform rMinQr = BrotherRaster.detectDistortedLabelTransform(
                toLum(minQrCard), 640, 960, 1200, 1822, true, 0.98f, 0.0f, 1.0f);
        check("v3.3.4 minimal-text portrait QR card stays 0 deg despite false neuralRot90Prob=0.98 ("
                + "rot=" + rMinQr.rotDeg + ", stretch=" + rMinQr.autoStretch + ")",
                rMinQr.rotDeg == 0 && !rMinQr.autoStretch);

        // v3.3.6: Per-scope normalized crop handles & rotation round-trip math
        int[] srcRect = new int[]{100, 200, 499, 799};
        float[] nRect = BrotherRaster.cropToNormalized(srcRect, 1000, 1000);
        int[] rtRect = BrotherRaster.normalizedToCrop(nRect, 1000, 1000);
        check("v3.3.6 cropToNormalized / normalizedToCrop exact round-trip",
                rtRect[0] == 100 && rtRect[1] == 200 && rtRect[2] == 499 && rtRect[3] == 799);
        int[] rots = new int[]{0, 90, 180, 270};
        for (int deg : rots) {
            float[] rRot = BrotherRaster.rotateNormalizedCrop(nRect, deg);
            float[] rUnrot = BrotherRaster.unrotateNormalizedCrop(rRot, deg);
            check("v3.3.6 rotate/unrotate normalized crop round-trip deg=" + deg,
                    Math.abs(rUnrot[0] - nRect[0]) < 1e-4f
                    && Math.abs(rUnrot[1] - nRect[1]) < 1e-4f
                    && Math.abs(rUnrot[2] - nRect[2]) < 1e-4f
                    && Math.abs(rUnrot[3] - nRect[3]) < 1e-4f);
        }
        float[] shrunk = BrotherRaster.applyCropHandleDelta(
                new float[]{0.1f, 0.1f, 0.9f, 0.9f}, 0,
                BrotherRaster.CROP_HANDLE_LEFT | BrotherRaster.CROP_HANDLE_TOP,
                0.95f, 0.95f, 0.08f);
        check("v3.3.6 applyCropHandleDelta enforces minSpan and clamps inside [0,1]",
                shrunk[0] <= shrunk[2] - 0.079f && shrunk[1] <= shrunk[3] - 0.079f
                && shrunk[0] >= 0f && shrunk[1] >= 0f && shrunk[2] <= 1f && shrunk[3] <= 1f);

        // v3.7.6: Adaptive halfway crop zoom & whole-box pan (CROP_HANDLE_MOVE)
        float zQr = QlLayout.computeAdaptiveCropZoom(new float[]{0.40f, 0.40f, 0.52f, 0.52f});
        float zHalf = QlLayout.computeAdaptiveCropZoom(new float[]{0.25f, 0.25f, 0.73f, 0.73f});
        float zFull = QlLayout.computeAdaptiveCropZoom(new float[]{0.05f, 0.05f, 0.90f, 0.90f});
        check("v3.7.6 computeAdaptiveCropZoom meets small QR halfway (" + String.format("%.2f", zQr)
                        + "x > " + String.format("%.2f", zHalf) + "x > " + String.format("%.2f", zFull) + "x)",
                zQr >= 2.2f && zQr <= 4.0f && zHalf > 1.05f && zHalf < 1.8f && Math.abs(zFull - 1.0f) < 1e-4f);

        // v3.7.7: Preview-preserving isotropic crop zoom (~82% resting size on click, smooth zoom-out on expand)
        float z05 = QlLayout.computePreviewPreservingCropZoom(
                new float[]{0.45f, 0.45f, 0.50f, 0.50f}, 600f, 850f, 340f, 480f, 440f, 490f);
        float drawW05 = 0.05f * 600f * z05;
        float drawH05 = 0.05f * 850f * z05;
        check("v3.7.7 5% QR stays ~82% of resting preview on click ("
                        + String.format("%.1f%% x %.1f%%", 100f * drawW05 / 340f, 100f * drawH05 / 480f) + ")",
                drawW05 >= 0.76f * 340f && drawW05 <= 0.88f * 340f
                && drawH05 >= 0.76f * 480f && drawH05 <= 0.88f * 480f);

        float z03 = QlLayout.computePreviewPreservingCropZoom(
                new float[]{0.47f, 0.47f, 0.50f, 0.50f}, 600f, 850f, 340f, 480f, 440f, 490f);
        float drawW03 = 0.03f * 600f * z03;
        float drawH03 = 0.03f * 850f * z03;
        check("v3.7.7 tiny 3% QR stays >= 75% of resting preview on click ("
                        + String.format("%.1f%% x %.1f%%", 100f * drawW03 / 340f, 100f * drawH03 / 480f) + ")",
                drawW03 >= 0.75f * 340f && drawH03 >= 0.75f * 480f);

        float z15 = QlLayout.computePreviewPreservingCropZoom(
                new float[]{0.40f, 0.40f, 0.55f, 0.55f}, 600f, 850f, 340f, 480f, 440f, 490f);
        float z40 = QlLayout.computePreviewPreservingCropZoom(
                new float[]{0.30f, 0.30f, 0.70f, 0.70f}, 600f, 850f, 340f, 480f, 440f, 490f);
        float z100 = QlLayout.computePreviewPreservingCropZoom(
                new float[]{0.0f, 0.0f, 1.0f, 1.0f}, 600f, 850f, 340f, 480f, 440f, 490f);
        check("v3.7.7 outward expansion monotonically zooms out to 1.0x ("
                        + String.format("%.2fx > %.2fx > %.2fx > %.2fx", z05, z15, z40, z100) + ")",
                z05 > z15 && z15 > z40 && z40 > z100 && Math.abs(z100 - 1.0f) < 1e-4f);

        // v3.7.8: Linear non-accelerating edge-pull helper (no premature bottom-handle surge)
        float dTouch = QlLayout.computeLinearEdgePullDelta(
                358f, 358f, 376f, false, 38f, 8f, 36f, 125f, 0f, 320f, 10f, 0.016f);
        float dPull1 = QlLayout.computeLinearEdgePullDelta(
                375f, 358f, 376f, false, 38f, 8f, 36f, 125f, 0f, 320f, 10f, 0.016f);
        float dPull2 = QlLayout.computeLinearEdgePullDelta(
                384f, 358f, 376f, false, 38f, 8f, 36f, 125f, 0f, 320f, 10f, 0.016f);
        float dActiveFinger = QlLayout.computeLinearEdgePullDelta(
                384f, 358f, 376f, false, 38f, 8f, 36f, 125f, 120f, 320f, 10f, 0.016f);
        float dZoom1 = QlLayout.computeLinearEdgePullDelta(
                384f, 358f, 376f, false, 38f, 8f, 36f, 125f, 0f, 320f, 1f, 0.016f);
        check("v3.7.8 bottom-handle touch inside edgeZone produces 0 auto-expand & linear pull ramp ("
                        + String.format("touch=%.5f ratio=%.2f finger=%.5f zoomRatio=%.2f",
                        dTouch, dPull2 / Math.max(1e-6f, dPull1), dActiveFinger, dZoom1 / Math.max(1e-6f, dPull2)) + ")",
                dTouch == 0f && dPull1 > 0f && Math.abs((dPull2 / dPull1) - 2.0f) < 1e-3f
                && dActiveFinger == 0f
                && Math.abs((dZoom1 / dPull2) - (float) Math.pow(10.0, 0.72)) < 0.02f);

        boolean moveOk = true;
        float[] box0 = new float[]{0.20f, 0.30f, 0.40f, 0.60f};
        for (int deg : rots) {
            float[] moved = QlLayout.applyCropHandleDelta(box0, deg, BrotherRaster.CROP_HANDLE_MOVE, 0.12f, -0.08f, 0.04f);
            float w0 = box0[2] - box0[0], h0 = box0[3] - box0[1];
            float w1 = moved[2] - moved[0], h1 = moved[3] - moved[1];
            if (Math.abs(w1 - w0) > 1e-4f || Math.abs(h1 - h0) > 1e-4f
                    || moved[0] < -1e-4f || moved[1] < -1e-4f || moved[2] > 1.0001f || moved[3] > 1.0001f) {
                moveOk = false;
            }
        }
        check("v3.7.6 CROP_HANDLE_MOVE translates whole box preserving exact size across all 4 rotations", moveOk);

        // v3.5.1 regression 1: Dark-mode phone lockscreen screenshot (1080x2424 -> 401x900)
        // with tall white clock digits + album cover on 103x164 mm die-cut must NEVER auto-stretch
        BufferedImage darkLock = new BufferedImage(401, 900, BufferedImage.TYPE_INT_RGB);
        Graphics2D gdl = darkLock.createGraphics();
        gdl.setColor(new Color(18, 18, 22));
        gdl.fillRect(0, 0, 401, 900);
        gdl.setColor(new Color(242, 242, 245));
        gdl.setFont(new Font("SansSerif", Font.PLAIN, 96));
        gdl.drawString("19:48", 68, 180);
        for (int y = 260; y < 560; y++) {
            for (int x = 50; x < 350; x++) {
                int v = 70 + ((x + y) % 110);
                gdl.setColor(new Color(v, v, v));
                gdl.fillRect(x, y, 1, 1);
            }
        }
        gdl.setColor(new Color(225, 225, 230));
        gdl.setFont(new Font("SansSerif", Font.PLAIN, 22));
        gdl.drawString("Now Playing - Album Track", 64, 620);
        gdl.dispose();
        BrotherRaster.AutoLayoutTransform rDarkLock = BrotherRaster.detectDistortedLabelTransform(
                toLum(darkLock), 401, 900, 1200, 1822, true, -1f, -1f, 1.0f);
        check("v3.5.1 dark-mode phone lockscreen never auto-stretches (rot=" + rDarkLock.rotDeg
                + ", stretch=" + rDarkLock.autoStretch + ", fix=" + rDarkLock.aspectFix + ")",
                !rDarkLock.autoStretch && Math.abs(rDarkLock.aspectFix - 1.0f) < 1e-4f
                && rDarkLock.rotDeg == 0);

        // v3.5.1 regression 2: Continuous-tone portrait & landscape photos with bright sky + mid-tone
        // texture (no barcodes) must NEVER auto-stretch on die-cut labels
        int[][] photoDims = new int[][]{{600, 900}, {900, 600}};
        for (int[] pd : photoDims) {
            int pw = pd[0], ph = pd[1];
            int[] pLum = new int[pw * ph];
            for (int y = 0; y < ph; y++) {
                for (int x = 0; x < pw; x++) {
                    if (y < ph / 2) {
                        // Bright sky gradient (215..245)
                        pLum[y * pw + x] = 215 + (y * 30) / Math.max(1, ph / 2);
                    } else {
                        // Mid-tone continuous landscape gradient (90..175)
                        pLum[y * pw + x] = 90 + ((x * 55) / pw) + (((y - ph / 2) * 30) / Math.max(1, ph / 2));
                    }
                }
            }
            BrotherRaster.AutoLayoutTransform rPhoto = BrotherRaster.detectDistortedLabelTransform(
                    pLum, pw, ph, 1200, 1822, true, -1f, -1f, 1.0f);
            check("v3.5.1 continuous-tone photo " + pw + "x" + ph + " never auto-stretches ("
                    + "stretch=" + rPhoto.autoStretch + ", fix=" + rPhoto.aspectFix + ")",
                    !rPhoto.autoStretch && Math.abs(rPhoto.aspectFix - 1.0f) < 1e-4f);
            BrotherRaster.AutoLayoutTransform rPhotoCrop = BrotherRaster.resolveCustomCropTransform(
                    pLum, pw, ph, 1200, 1822, true, 0);
            check("v3.7.11 custom-crop photo " + pw + "x" + ph + " preserves locked rot=0 & no stretch",
                    rPhotoCrop.rotDeg == 0 && !rPhotoCrop.autoStretch && Math.abs(rPhotoCrop.aspectFix - 1.0f) < 1e-4f);
        }

        // v3.7.11 regression 1: Manual crop of sideways + squeezed Amazon label (lockedAutoRotDeg=0)
        // must recover both rotDeg=90 and aspectFix on die-cut and continuous rolls
        BrotherRaster.AutoLayoutTransform rCustomAmzDie = BrotherRaster.resolveCustomCropTransform(
                toLum(amazonStretched), 800, 1200, 1200, 1878, true, 0);
        check("v3.7.11 custom-crop sideways+squeezed Amazon (die-cut) -> rot=90 + autoStretch ("
                + String.format(java.util.Locale.US, "rot=%d stretch=%s fix=%.2f",
                rCustomAmzDie.rotDeg, rCustomAmzDie.autoStretch, rCustomAmzDie.aspectFix) + ")",
                rCustomAmzDie.rotDeg == 90 && rCustomAmzDie.autoStretch && rCustomAmzDie.aspectFix >= 1.35f);
        BrotherRaster.AutoLayoutTransform rCustomAmzCont = BrotherRaster.resolveCustomCropTransform(
                toLum(amazonStretched), 800, 1200, 696, 1044, false, 0);
        check("v3.7.11 custom-crop sideways+squeezed Amazon (continuous) -> rot=90 + autoStretch ("
                + String.format(java.util.Locale.US, "rot=%d stretch=%s fix=%.2f",
                rCustomAmzCont.rotDeg, rCustomAmzCont.autoStretch, rCustomAmzCont.aspectFix) + ")",
                rCustomAmzCont.rotDeg == 90 && rCustomAmzCont.autoStretch && rCustomAmzCont.aspectFix >= 1.35f);

        // v3.7.11 regression 2: Manual crop of sideways unstretched UPS label (1200x800, locked=0)
        // must unlock rotation to 90 deg without stretching
        BrotherRaster.AutoLayoutTransform rCustomSideways = BrotherRaster.resolveCustomCropTransform(
                toLum(rotUnstretched), 1200, 800, 1200, 1878, true, 0);
        check("v3.7.11 custom-crop sideways unstretched label -> unlocks rot=90, no stretch ("
                + "rot=" + rCustomSideways.rotDeg + ", stretch=" + rCustomSideways.autoStretch + ")",
                rCustomSideways.rotDeg == 90 && !rCustomSideways.autoStretch);

        // v3.7.11 regression 3: Manual crop safety — dark lockscreen (full + landscape slice) and
        // near-square QR card (800x760) must keep locked rot=0 and never stretch
        BrotherRaster.AutoLayoutTransform rLockCrop = BrotherRaster.resolveCustomCropTransform(
                toLum(darkLock), 401, 900, 1200, 1822, true, 0);
        BufferedImage darkLockLand = darkLock.getSubimage(0, 260, 401, 280);
        BrotherRaster.AutoLayoutTransform rLockLandCrop = BrotherRaster.resolveCustomCropTransform(
                toLum(darkLockLand), 401, 280, 1200, 1822, true, 0);
        check("v3.7.11 custom-crop dark lockscreen (full & landscape slice) stays rot=0, no stretch",
                rLockCrop.rotDeg == 0 && !rLockCrop.autoStretch && Math.abs(rLockCrop.aspectFix - 1.0f) < 1e-4f
                && rLockLandCrop.rotDeg == 0 && !rLockLandCrop.autoStretch && Math.abs(rLockLandCrop.aspectFix - 1.0f) < 1e-4f);

        BufferedImage nearSqQr = new BufferedImage(800, 760, BufferedImage.TYPE_INT_RGB);
        Graphics2D gns = nearSqQr.createGraphics();
        gns.setColor(Color.WHITE);
        gns.fillRect(0, 0, 800, 760);
        gns.setColor(Color.BLACK);
        gns.setFont(new Font("SansSerif", Font.BOLD, 34));
        gns.drawString("Drop off at any Staples", 80, 90);
        // Simple 2D QR pattern centered
        int qx = 220, qy = 170, cell = 12;
        for (int r = 0; r < 29; r++) {
            for (int c = 0; c < 29; c++) {
                boolean finder = (r < 7 && c < 7) || (r < 7 && c >= 22) || (r >= 22 && c < 7);
                boolean dark = finder
                        ? (r == 0 || r == 6 || c == 0 || c == 6 || c == 22 || c == 28 || r == 22 || r == 28
                        || ((r >= 2 && r <= 4) && (c >= 2 && c <= 4 || c >= 24 && c <= 26))
                        || ((r >= 24 && r <= 26) && (c >= 2 && c <= 4)))
                        : (((r * 7 + c * 13) % 3) == 0);
                if (dark) gns.fillRect(qx + c * cell, qy + r * cell, cell, cell);
            }
        }
        gns.dispose();
        BrotherRaster.AutoLayoutTransform rNearSq = BrotherRaster.resolveCustomCropTransform(
                toLum(nearSqQr), 800, 760, 1200, 1822, true, 0);
        check("v3.7.11 custom-crop near-square QR card (800x760) stays locked rot=0, no stretch",
                rNearSq.rotDeg == 0 && !rNearSq.autoStretch);

        // v3.7.11 regression 4: Dark-mode phone screenshot wrapping a sideways+squeezed white label
        // must not produce a fake dark-bar framed box, and full-frame distortion recovery still works
        BufferedImage darkShot = new BufferedImage(1080, 2400, BufferedImage.TYPE_INT_RGB);
        Graphics2D gds = darkShot.createGraphics();
        gds.setColor(new Color(0x14, 0x18, 0x1E));
        gds.fillRect(0, 0, 1080, 2400);
        gds.setColor(Color.WHITE);
        gds.fillRect(40, 420, 1000, 1500);
        gds.drawImage(amazonStretched, 60, 440, 960, 1460, null);
        gds.dispose();
        int[] darkShotLum = toLum(darkShot);
        int dsStep = 3, dsW = 1080 / dsStep, dsH = 2400 / dsStep;
        int[] dsSub = new int[dsW * dsH];
        for (int y = 0; y < dsH; y++) {
            for (int x = 0; x < dsW; x++) {
                dsSub[y * dsW + x] = darkShotLum[y * dsStep * 1080 + x * dsStep];
            }
        }
        java.util.List<int[]> dsFramed = BrotherRaster.detectFramedLabels(dsSub, dsW, dsH);
        boolean okNoDarkBar = true;
        for (int[] f : dsFramed) {
            if (f[1] * dsStep < 300 || f[3] * dsStep > 2050) okNoDarkBar = false;
        }
        check("v3.7.11 dark-mode screenshot never produces fake dark-bar framed box (count=" + dsFramed.size() + ")",
                okNoDarkBar);
        BrotherRaster.AutoLayoutTransform rDarkShot = BrotherRaster.detectDistortedLabelTransform(
                darkShotLum, 1080, 2400, 1200, 1822, true, -1f, -1f, 1.0f);
        check("v3.7.11 dark-chrome screenshot w/ sideways+squeezed label recovers rot=90 + autoStretch ("
                + String.format(java.util.Locale.US, "rot=%d stretch=%s fix=%.2f",
                rDarkShot.rotDeg, rDarkShot.autoStretch, rDarkShot.aspectFix) + ")",
                rDarkShot.rotDeg == 90 && rDarkShot.autoStretch);

        // v3.8.1 regression 1: Real ISO/IEC 16023 3-ring white-center UPS MaxiCode bullseye
        // (11 alternating runs D-L-D-L-D-[L]-D-L-D-L-D), both unstretched and 1.75x vertically squeezed
        BufferedImage mcCircle = new BufferedImage(320, 320, BufferedImage.TYPE_INT_RGB);
        Graphics2D gmc = mcCircle.createGraphics();
        gmc.setColor(Color.WHITE);
        gmc.fillRect(0, 0, 320, 320);
        gmc.setColor(Color.BLACK);
        gmc.setStroke(new BasicStroke(6f));
        gmc.drawOval(160 - 42, 160 - 42, 84, 84);
        gmc.drawOval(160 - 27, 160 - 27, 54, 54);
        gmc.drawOval(160 - 12, 160 - 12, 24, 24);
        gmc.dispose();
        float mcNormFix = BrotherRaster.estimateGeometricAspectFix(toLum(mcCircle), 320, 320);
        check("v3.8.1 unstretched 3-ring white-center MaxiCode bullseye -> aspectFix == 1.00 (" + mcNormFix + ")",
                Math.abs(mcNormFix - 1.0f) < 0.02f);

        BufferedImage mcVertOval = new BufferedImage(320, 420, BufferedImage.TYPE_INT_RGB);
        Graphics2D gmo = mcVertOval.createGraphics();
        gmo.setColor(Color.WHITE);
        gmo.fillRect(0, 0, 320, 420);
        gmo.setColor(Color.BLACK);
        gmo.setStroke(new BasicStroke(5f));
        // 1.75x taller than wide (matching sideways Amazon UPS screenshot: fw/fh ~ 0.57)
        gmo.drawOval(160 - 32, 210 - 56, 64, 112);
        gmo.drawOval(160 - 21, 210 - 37, 42, 74);
        gmo.drawOval(160 - 10, 210 - 17, 20, 34);
        gmo.dispose();
        float mcOvalFix = BrotherRaster.estimateGeometricAspectFix(toLum(mcVertOval), 320, 420);
        check("v3.8.1 1.75x vertically-squeezed 3-ring white-center MaxiCode -> rawFix ~ 0.57 ("
                + String.format(java.util.Locale.US, "%.3f", mcOvalFix) + ")",
                mcOvalFix >= 0.50f && mcOvalFix <= 0.65f);

        // v3.8.1 regression 2: Condensed-font sideways+squeezed barcode label (no MaxiCode, p60 ~ 1.00)
        // stretched into 1200x1512 must still recover rot=90 + autoStretch on 62mm roll & die-cut
        BufferedImage condLbl = new BufferedImage(1200, 1512, BufferedImage.TYPE_INT_RGB);
        Graphics2D gcl = condLbl.createGraphics();
        gcl.setColor(Color.WHITE);
        gcl.fillRect(0, 0, 1200, 1512);
        gcl.setColor(Color.BLACK);
        // Horizontal bars (vertical 1D barcode after 90-deg CCW rotation)
        for (int y = 260; y < 1260; y += 14) {
            int bh = ((y / 14) % 3 == 0) ? 7 : 4;
            gcl.fillRect(620, y, 220, bh);
        }
        // Rotated 90 CCW condensed text lines (squeezed horizontally so bw/bh ~ 0.95..1.02)
        AffineTransform saveAt = gcl.getTransform();
        gcl.translate(0, 1512);
        gcl.rotate(-Math.PI / 2.0);
        gcl.scale(1.45, 0.95);
        gcl.setFont(new Font("SansSerif", Font.BOLD, 34));
        for (int row = 0; row < 6; row++) {
            gcl.drawString("UPS GROUND TRACKING 1Z 196 1F4 90 3022", 80, 120 + row * 78);
        }
        gcl.setTransform(saveAt);
        gcl.dispose();
        BrotherRaster.AutoLayoutTransform rCond62 = BrotherRaster.detectDistortedLabelTransform(
                toLum(condLbl), 1200, 1512, 696, 1044, false, -1f, -1f, 1.0f);
        BrotherRaster.AutoLayoutTransform rCondDc = BrotherRaster.detectDistortedLabelTransform(
                toLum(condLbl), 1200, 1512, 1200, 1822, true, -1f, -1f, 1.0f);
        check("v3.8.1 condensed-font sideways+squeezed barcode label (no MaxiCode) recovers rot=90 + autoStretch ("
                + String.format(java.util.Locale.US, "62mm:rot=%d/str=%s/fix=%.2f dc:rot=%d/str=%s/fix=%.2f",
                rCond62.rotDeg, rCond62.autoStretch, rCond62.aspectFix,
                rCondDc.rotDeg, rCondDc.autoStretch, rCondDc.aspectFix) + ")",
                rCond62.rotDeg == 90 && rCond62.autoStretch && rCondDc.rotDeg == 90 && rCondDc.autoStretch);

        // v3.8.2 regression 1: Tight QR/MaxiCode crop (413x557, zero text) with 1.8x vertically squeezed
        // 3-ring white-center bullseye surrounded by dense hexagonal dots must NOT be hijacked by 5-run Cue B
        // and must rotate 90 deg based on un-distorted landscape dims (413x294) with aspectFix ~ 1.8
        BufferedImage mcTight = new BufferedImage(413, 557, BufferedImage.TYPE_INT_RGB);
        Graphics2D gmt = mcTight.createGraphics();
        gmt.setColor(Color.WHITE);
        gmt.fillRect(0, 0, 413, 557);
        gmt.setColor(Color.BLACK);
        // Dense staggered dot matrix surrounding the bullseye (matching real MaxiCode module density)
        for (int row = 0; row < 36; row++) {
            int dy = 60 + row * 12;
            int xOff = (row % 2 == 0) ? 0 : 4;
            for (int col = 0; col < 24; col++) {
                int dx = 85 + col * 8 + xOff;
                if (((row * 7 + col * 13) % 3) != 0) {
                    gmt.fillOval(dx - 3, dy - 6, 7, 12);
                }
            }
        }
        // Clear bullseye center zone and draw exact 1.8x vertically squeezed 3-ring white-center bullseye
        gmt.setColor(Color.WHITE);
        gmt.fillOval(180 - 34, 278 - 62, 68, 124);
        gmt.setColor(Color.BLACK);
        gmt.fillOval(180 - 29, 278 - 55, 58, 110);
        gmt.setColor(Color.WHITE);
        gmt.fillOval(180 - 24, 278 - 46, 48, 92);
        gmt.setColor(Color.BLACK);
        gmt.fillOval(180 - 19, 278 - 36, 38, 72);
        gmt.setColor(Color.WHITE);
        gmt.fillOval(180 - 14, 278 - 27, 28, 54);
        gmt.setColor(Color.BLACK);
        gmt.fillOval(180 - 9, 278 - 17, 18, 34);
        gmt.setColor(Color.WHITE);
        gmt.fillOval(180 - 4, 278 - 8, 8, 16);
        gmt.dispose();
        int[] mcTightLum = toLum(mcTight);
        float mcTightRaw = BrotherRaster.estimateGeometricAspectFix(mcTightLum, 413, 557);
        check("v3.8.2 tight MaxiCode+hex-dot crop rawGeom ~ 0.53 (not hijacked by 5-run Cue B: "
                + String.format(java.util.Locale.US, "%.3f", mcTightRaw) + ")",
                mcTightRaw >= 0.48f && mcTightRaw <= 0.62f);
        BrotherRaster.AutoLayoutTransform rMcTight62 = BrotherRaster.detectDistortedLabelTransform(
                mcTightLum, 413, 557, 696, 1044, false, -1f, -1f, 1.0f);
        BrotherRaster.AutoLayoutTransform rMcTightDc = BrotherRaster.detectDistortedLabelTransform(
                mcTightLum, 413, 557, 1164, 1800, true, -1f, -1f, 1.0f);
        check("v3.8.2 tight squeezed MaxiCode crop rotates 90 & un-squeezes on 62mm & die-cut ("
                + String.format(java.util.Locale.US, "62mm:rot=%d/str=%s/fix=%.2f dc:rot=%d/str=%s/fix=%.2f",
                rMcTight62.rotDeg, rMcTight62.autoStretch, rMcTight62.aspectFix,
                rMcTightDc.rotDeg, rMcTightDc.autoStretch, rMcTightDc.aspectFix) + ")",
                rMcTight62.rotDeg == 90 && rMcTight62.autoStretch
                        && rMcTight62.aspectFix >= 1.60f && rMcTight62.aspectFix <= 2.10f
                        && rMcTightDc.rotDeg == 90 && rMcTightDc.autoStretch
                        && rMcTightDc.aspectFix >= 1.60f && rMcTightDc.aspectFix <= 2.10f);

        // v3.8.2 regression 2: Wide-squeezed zero-text square QR (700x400 -> un-distorted 1:1 square)
        BrotherRaster.AutoLayoutTransform rQrWide = BrotherRaster.detectDistortedLabelTransform(
                toLum(qrWide), 700, 400, 696, 1044, false, -1f, -1f, 1.0f);
        float qrRestoredAsp = (rQrWide.rotDeg == 90 || rQrWide.rotDeg == 270)
                ? (400f / (700f * rQrWide.aspectFix))
                : (700f / (400f * rQrWide.aspectFix));
        check("v3.8.2 wide-squeezed zero-text QR recovers 1:1 square aspect ("
                + String.format(java.util.Locale.US, "rot=%d/str=%s/fix=%.2f/asp=%.2f",
                rQrWide.rotDeg, rQrWide.autoStretch, rQrWide.aspectFix, qrRestoredAsp) + ")",
                rQrWide.autoStretch && qrRestoredAsp >= 0.90f && qrRestoredAsp <= 1.10f);

        System.out.println(fails == 0 ? "TestRotate: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
