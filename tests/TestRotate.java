import org.qlprint.BrotherRaster;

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

        System.out.println(fails == 0 ? "TestRotate: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
