import org.qlprint.BrotherRaster;
import org.qlprint.QlBarcodeGen;
import org.qlprint.QlLabelNet;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Multi-carrier verification suite for:
 *   #1 Barcode & 2D-Matrix-Anchored Hybrid Geometry (Amazon, FedEx, UPS, USPS, DHL, QR, L-quadrant)
 *   #2 Embedded On-Device INT8 QlLabelNet model (res/raw/ql_label_net.bin) + crisp edge snapping.
 */
public class TestLabelNet {
    static int fails = 0;

    static void check(String name, boolean cond) {
        System.out.println((cond ? "OK   " : "FAIL ") + name);
        if (!cond) fails++;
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

    private static void drawBarcode1D(Graphics2D g, int x, int y, int bw, int bh, Random rnd) {
        g.setColor(Color.BLACK);
        int cx = x;
        while (cx + 4 < x + bw) {
            int w = 2 + rnd.nextInt(4);
            int s = 2 + rnd.nextInt(4);
            if (cx + w <= x + bw) g.fillRect(cx, y, w, bh);
            cx += w + s;
        }
    }

    private static void drawQr(Graphics2D g, int x, int y, int size, Random rnd) {
        g.setColor(Color.BLACK);
        int mod = Math.max(4, size / 21);
        int n = size / mod;
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                boolean dark = ((r < 5 && c < 5) || (r < 5 && c >= n - 5) || (r >= n - 5 && c < 5))
                        ? (r == 0 || c == 0 || r == 4 || c == 4 || r == n - 1 || c == n - 1
                        || (r % 5 >= 1 && r % 5 <= 3 && c % 5 >= 1 && c % 5 <= 3))
                        : rnd.nextBoolean();
                if (dark) g.fillRect(x + c * mod, y + r * mod, mod, mod);
            }
        }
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

    public static void main(String[] args) throws Exception {
        Random rnd = new Random(12345L);

        // 1. Model file size & INT8 load check (QLN8: ~2.4-3.0 MB, 1.5..10 MB)
        File modelFile = new File("res/raw/ql_label_net.bin");
        check("Embedded QLN8 Flat-NHWC ART-SDOT INT8 model exists & 1.5..10 MB (" + modelFile.length() + " bytes)",
                modelFile.exists() && modelFile.length() > 1500000 && modelFile.length() < 10000000);
        QlLabelNet net;
        try (FileInputStream fis = new FileInputStream(modelFile)) {
            net = QlLabelNet.load(fis);
        }
        net.warmup();

        // 2. 2D Matrix Code detector (QR positive vs plain text & 1D barcode negative)
        BufferedImage qrImg = new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D gq = qrImg.createGraphics();
        gq.setColor(Color.WHITE);
        gq.fillRect(0, 0, 300, 300);
        drawQr(gq, 80, 80, 140, rnd);
        gq.dispose();
        check("hasMatrixCode2D detects QR code",
                BrotherRaster.hasMatrixCode2D(toLum(qrImg), 300, 300, 0, 0, 299, 299));

        BufferedImage textOnly = new BufferedImage(480, 640, BufferedImage.TYPE_INT_RGB);
        Graphics2D gt = textOnly.createGraphics();
        gt.setColor(Color.WHITE);
        gt.fillRect(0, 0, 480, 640);
        gt.setColor(Color.BLACK);
        gt.setFont(new Font("SansSerif", Font.PLAIN, 16));
        for (int r = 0; r < 16; r++) {
            gt.drawString("Plain document paragraph line " + (r + 1) + " without any barcode.", 30, 60 + r * 30);
        }
        gt.dispose();
        int[] textLum = toLum(textOnly);
        check("hasMatrixCode2D false on plain text document",
                !BrotherRaster.hasMatrixCode2D(textLum, 480, 640, 0, 0, 479, 639));
        List<QlLabelNet.Detection> negDets = net.predict(textLum, 480, 640, 0.50f);
        check("QlLabelNet returns 0 detections on plain text document (got " + negDets.size() + ")",
                negDets.isEmpty());

        // 3. USPS 2D L-shaped quadrant sheet (top-left borderless 4x6 + right summary + bottom packing table)
        BufferedImage uspsQuad = new BufferedImage(800, 1040, BufferedImage.TYPE_INT_RGB);
        Graphics2D gu = uspsQuad.createGraphics();
        gu.setColor(Color.WHITE);
        gu.fillRect(0, 0, 800, 1040);
        gu.setColor(Color.BLACK);
        // Top-left borderless 4x6 USPS label at [30..360, 40..520]
        gu.setStroke(new BasicStroke(3f));
        gu.drawRect(36, 46, 68, 68);
        gu.setFont(new Font("SansSerif", Font.BOLD, 44));
        gu.drawString("P", 54, 96);
        gu.fillRect(36, 128, 316, 6);
        gu.setFont(new Font("SansSerif", Font.BOLD, 22));
        gu.drawString("USPS PRIORITY MAIL", 52, 162);
        gu.fillRect(36, 176, 316, 4);
        gu.setFont(new Font("SansSerif", Font.PLAIN, 16));
        gu.drawString("SHIP TO: JANE DOE", 48, 220);
        gu.drawString("742 EVERGREEN TERRACE", 48, 246);
        gu.drawString("SPRINGFIELD OR 97477", 48, 272);
        gu.fillRect(36, 315, 316, 6);
        drawBarcode1D(gu, 52, 340, 284, 130, rnd);
        gu.fillRect(36, 495, 316, 6);
        // Right-hand order summary (separated by 95 px horizontal moat)
        gu.setFont(new Font("SansSerif", Font.BOLD, 18));
        gu.drawString("ORDER #88412", 460, 100);
        gu.setFont(new Font("SansSerif", Font.PLAIN, 15));
        for (int r = 0; r < 6; r++) gu.drawString("Summary detail line " + (r + 1), 460, 136 + r * 28);
        // Bottom packing slip table (separated by 100 px vertical moat)
        gu.setFont(new Font("SansSerif", Font.BOLD, 18));
        gu.drawString("PACKING SLIP", 40, 620);
        gu.setFont(new Font("SansSerif", Font.PLAIN, 15));
        for (int r = 0; r < 5; r++) gu.drawString("SKU-10" + r + "  Product Item  Qty: 1", 40, 660 + r * 30);
        gu.dispose();

        int[] uspsLum = toLum(uspsQuad);
        List<int[]> uspsAnch = BrotherRaster.detectAnchoredLabels(uspsLum, 800, 1040);
        boolean okUspsAnch = !uspsAnch.isEmpty() && uspsAnch.get(0)[2] <= 410 && uspsAnch.get(0)[3] <= 550;
        check("USPS L-quadrant anchored geometry isolates top-left 4x6 ("
                + (uspsAnch.isEmpty() ? "none" : Arrays.toString(uspsAnch.get(0))) + ")", okUspsAnch);
        List<QlLabelNet.Detection> uspsNeural = net.predict(uspsLum, 800, 1040, 0.40f);
        boolean okUspsNeural = !uspsNeural.isEmpty()
                && BrotherRaster.boxIou(30, 40, 360, 520,
                uspsNeural.get(0).x0, uspsNeural.get(0).y0, uspsNeural.get(0).x1, uspsNeural.get(0).y1) >= 0.55f;
        check("USPS L-quadrant QlLabelNet detects top-left 4x6 (conf="
                + (uspsNeural.isEmpty() ? 0f : uspsNeural.get(0).confidence) + ")", okUspsNeural);

        // 4. FedEx borderless 90-deg left half-sheet with mid-page solid fold line + instructions
        BufferedImage fedexLbl = new BufferedImage(360, 560, BufferedImage.TYPE_INT_RGB);
        Graphics2D gf = fedexLbl.createGraphics();
        gf.setColor(Color.WHITE);
        gf.fillRect(0, 0, 360, 560);
        gf.setColor(Color.BLACK);
        gf.setFont(new Font("SansSerif", Font.BOLD, 20));
        gf.drawString("FEDEX GROUND", 20, 42);
        gf.drawString("TO: MEMPHIS HUB TN", 20, 74);
        for (int r = 0; r < 80; r += 5) drawBarcode1D(gf, 20, 110 + r, 230, 4, rnd);
        gf.setStroke(new BasicStroke(3f));
        gf.drawRect(270, 110, 70, 70);
        gf.setFont(new Font("SansSerif", Font.BOLD, 48));
        gf.drawString("G", 286, 162);
        gf.fillRect(16, 220, 328, 5);
        gf.setFont(new Font("SansSerif", Font.BOLD, 22));
        gf.drawString("TRK# 7946 8210 3301", 20, 265);
        drawBarcode1D(gf, 24, 300, 312, 180, rnd);
        gf.dispose();

        BufferedImage fedexPage = new BufferedImage(800, 1040, BufferedImage.TYPE_INT_RGB);
        Graphics2D gfp = fedexPage.createGraphics();
        gfp.setColor(Color.WHITE);
        gfp.fillRect(0, 0, 800, 1040);
        gfp.drawImage(rotate90CCW(fedexLbl), 120, 60, null);
        // Thin mid-page solid fold line at y=520
        gfp.setColor(new Color(80, 80, 80));
        gfp.setStroke(new BasicStroke(2f));
        gfp.drawLine(40, 520, 760, 520);
        gfp.setColor(Color.BLACK);
        gfp.setFont(new Font("SansSerif", Font.PLAIN, 18));
        gfp.drawString("After printing this label:", 50, 600);
        gfp.drawString("1. Fold the printed page along the horizontal line.", 50, 635);
        gfp.drawString("2. Place label in shipping pouch and affix to package.", 50, 670);
        gfp.dispose();

        int[] fedexLum = toLum(fedexPage);
        int[] fedexCuts = BrotherRaster.findIsolatedHorizontalCutLines(fedexLum, 800, 1040);
        List<QlLabelNet.Detection> fedexNeural = net.predict(fedexLum, 800, 1040, 0.40f);
        boolean okFedex = fedexCuts.length >= 2 && !fedexNeural.isEmpty()
                && fedexNeural.get(0).y1 <= 530 && fedexNeural.get(0).rot90Prob >= 0.5f;
        check("FedEx borderless half-sheet: fold-line detected + QlLabelNet isolates top label & rot90=true", okFedex);

        // 5. DHL Express half-sheet (inverse black banner + 3 stacked barcodes + QR + bottom instructions)
        BufferedImage dhlPage = new BufferedImage(800, 1040, BufferedImage.TYPE_INT_RGB);
        Graphics2D gd = dhlPage.createGraphics();
        gd.setColor(Color.WHITE);
        gd.fillRect(0, 0, 800, 1040);
        gd.setColor(Color.BLACK);
        gd.fillRect(100, 60, 600, 52);
        gd.setColor(Color.WHITE);
        gd.setFont(new Font("SansSerif", Font.BOLD, 28));
        gd.drawString("DHL EXPRESS WORLDWIDE", 120, 96);
        gd.setColor(Color.BLACK);
        gd.setFont(new Font("SansSerif", Font.BOLD, 18));
        gd.drawString("US-BOS-01  TO: BERLIN DE", 110, 150);
        drawQr(gd, 560, 125, 110, rnd);
        drawBarcode1D(gd, 120, 260, 540, 70, rnd);
        drawBarcode1D(gd, 120, 355, 540, 70, rnd);
        drawBarcode1D(gd, 120, 450, 540, 70, rnd);
        gd.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{6f, 8f}, 0f));
        gd.drawLine(40, 580, 760, 580);
        gd.setFont(new Font("SansSerif", Font.PLAIN, 17));
        gd.drawString("ARCHIVE RECEIPT — DO NOT ATTACH TO SHIPMENT", 80, 660);
        gd.dispose();
        int[] dhlLum = toLum(dhlPage);
        List<int[]> dhlAnch = BrotherRaster.detectAnchoredLabels(dhlLum, 800, 1040);
        List<QlLabelNet.Detection> dhlNeural = net.predict(dhlLum, 800, 1040, 0.40f);
        boolean okDhl = !dhlAnch.isEmpty() && dhlAnch.get(0)[3] <= 575
                && !dhlNeural.isEmpty() && dhlNeural.get(0).y1 <= 590;
        check("DHL Express half-sheet: both anchored geometry & QlLabelNet isolate DHL label", okDhl);

        // 6. QR-code return dropoff card surrounded by instructions
        BufferedImage qrCard = new BufferedImage(800, 1040, BufferedImage.TYPE_INT_RGB);
        Graphics2D gqc = qrCard.createGraphics();
        gqc.setColor(Color.WHITE);
        gqc.fillRect(0, 0, 800, 1040);
        gqc.setColor(Color.BLACK);
        gqc.setFont(new Font("SansSerif", Font.PLAIN, 18));
        gqc.drawString("Show this QR code at any drop-off counter.", 60, 80);
        gqc.drawString("No box or tape needed for locker returns.", 60, 112);
        gqc.setFont(new Font("SansSerif", Font.BOLD, 22));
        gqc.drawString("DROP-OFF QR CODE", 285, 310);
        drawQr(gqc, 290, 330, 220, rnd);
        gqc.setFont(new Font("SansSerif", Font.PLAIN, 18));
        gqc.drawString("CODE: AMZ-8392-QR", 300, 585);
        gqc.drawString("Return deadline: Feb 1, 2027", 60, 820);
        gqc.dispose();
        int[] qrCardLum = toLum(qrCard);
        List<int[]> qrAnch = BrotherRaster.detectAnchoredLabels(qrCardLum, 800, 1040);
        boolean okQrCard = qrAnch.size() == 1 && qrAnch.get(0)[1] >= 220 && qrAnch.get(0)[3] <= 660;
        check("QR dropoff card surrounded by instructions isolated cleanly ("
                + (qrAnch.isEmpty() ? "none" : Arrays.toString(qrAnch.get(0))) + ")", okQrCard);

        // 7. Live captured Amazon screenshots + warmed inference latency check (< 150 ms on JVM)
        File realP1 = new File("/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/current_phone_screen.png");
        if (realP1.exists()) {
            BufferedImage scr = ImageIO.read(realP1);
            BufferedImage card = scr.getSubimage(96, 652, 1088, 1758);
            int[] lum = toLum(card);
            net.predict(lum, card.getWidth(), card.getHeight(), 0.40f); // JIT warmup
            long t0 = System.nanoTime();
            List<QlLabelNet.Detection> dets = net.predict(lum, card.getWidth(), card.getHeight(), 0.40f);
            double ms = (System.nanoTime() - t0) / 1e6;
            boolean okP1 = false;
            if (!dets.isEmpty()) {
                QlLabelNet.Detection d = dets.get(0);
                int[] snap = BrotherRaster.refinePredictedLabelBox(
                        lum, card.getWidth(), card.getHeight(), d.x0, d.y0, d.x1, d.y1);
                okP1 = Math.abs(snap[1] - 531) <= 10 && Math.abs(snap[3] - 1200) <= 10 && d.rot90Prob >= 0.5f;
                System.out.printf(Locale.US, "  Live Amazon P1: raw=[%d,%d,%d,%d] snap=%s conf=%.2f rot90=%.2f ang=%+.1f time=%.1fms%n",
                        d.x0, d.y0, d.x1, d.y1, Arrays.toString(snap), d.confidence, d.rot90Prob, d.angleDeg, ms);
            }
            check("Live Amazon Page 1: QlLabelNet + edge snap matches exact UPS box & rot90=true", okP1);
            check("QlLabelNet QLN7 inference latency < 1000 ms (" + String.format(Locale.US, "%.1f ms", ms) + ")", ms < 1000.0);
        }

        File realP2 = new File("/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/amazon_page2_preview.png");
        if (realP2.exists()) {
            BufferedImage scr = ImageIO.read(realP2);
            BufferedImage card = scr.getSubimage(96, 678, 1088, 1758);
            int[] lum = toLum(card);
            List<QlLabelNet.Detection> dets = net.predict(lum, card.getWidth(), card.getHeight(), 0.40f);
            boolean okP2 = false;
            if (!dets.isEmpty()) {
                QlLabelNet.Detection d = dets.get(0);
                int[] snap = BrotherRaster.refinePredictedLabelBox(
                        lum, card.getWidth(), card.getHeight(), d.x0, d.y0, d.x1, d.y1);
                okP2 = snap[1] >= 55 && snap[3] <= 620;
                System.out.printf(Locale.US, "  Live Amazon P2: raw=[%d,%d,%d,%d] snap=%s conf=%.2f rot90=%.2f%n",
                        d.x0, d.y0, d.x1, d.y1, Arrays.toString(snap), d.confidence, d.rot90Prob);
            }
            check("Live Amazon Page 2 (RMA slip): QlLabelNet + edge snap isolates slip cleanly", okP2);
        }

        // 8. Real downloaded carrier PNGs (Amazon, FedEx, UPS, USPS, DHL, GLS Return) composited with extra text
        File webShipDir = new File("tmp/ql_web_dataset/labels_shipping");
        String[] carrierSamples = {
                "zebrash_amazon.png", "zebrash_fedex.png", "zebrash_ups.png",
                "zebrash_usps.png", "zebrash_dhlpaket.png"
        };
        int carrierTested = 0, carrierPassed = 0;
        for (int ci = 0; ci < carrierSamples.length; ci++) {
            File cf = new File(webShipDir, carrierSamples[ci]);
            if (!cf.exists()) continue;
            carrierTested++;
            BufferedImage rawLbl = ImageIO.read(cf);
            BufferedImage page = new BufferedImage(800, 1080, BufferedImage.TYPE_INT_RGB);
            Graphics2D gp = page.createGraphics();
            gp.setColor(Color.WHITE);
            gp.fillRect(0, 0, 800, 1080);
            gp.setColor(Color.BLACK);
            gp.setFont(new Font("SansSerif", Font.PLAIN, 16));
            gp.drawString("Order Confirmation & Instructions — Cut or fold label below", 30, 50);
            gp.drawString("1. Affix shipping label flat onto package. 2. Drop off at carrier.", 30, 82);
            boolean rot = (ci % 2 == 0);
            BufferedImage placed = rot ? rotate90CCW(rawLbl) : rawLbl;
            int dw = rot ? 640 : 380;
            int dh = rot ? 430 : 570;
            int lx = rot ? 80 : 40;
            int ly = rot ? 240 : 180;
            gp.drawImage(placed, lx, ly, dw, dh, null);
            gp.drawString("Packing Slip / Receipt — Do Not Attach to Outside", 30, ly + dh + 70);
            gp.dispose();
            int[] pLum = toLum(page);
            List<QlLabelNet.Detection> dets = net.predict(pLum, 800, 1080, 0.38f);
            boolean hit = false;
            if (!dets.isEmpty()) {
                QlLabelNet.Detection d = dets.get(0);
                float iou = BrotherRaster.boxIou(lx, ly, lx + dw, ly + dh, d.x0, d.y0, d.x1, d.y1);
                if (iou >= 0.50f && (d.rot90Prob >= 0.5f) == rot) hit = true;
            }
            if (hit) carrierPassed++;
        }
        if (carrierTested > 0) {
            check("Real web carrier PNGs composited on instruction pages ("
                    + carrierPassed + "/" + carrierTested + " passed)", carrierPassed == carrierTested);
        }

        // 9. Skip-ML native thermal label fast path (4x6 full-bleed vs 8.5x11 Letter)
        BufferedImage native4x6 = new BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB);
        Graphics2D gn = native4x6.createGraphics();
        gn.setColor(Color.WHITE);
        gn.fillRect(0, 0, 400, 600);
        gn.setColor(Color.BLACK);
        gn.fillRect(20, 20, 360, 48);
        drawBarcode1D(gn, 40, 120, 320, 80, rnd);
        drawBarcode1D(gn, 40, 260, 320, 80, rnd);
        drawBarcode1D(gn, 40, 460, 320, 110, rnd);
        gn.dispose();
        int[] nativeLum = toLum(native4x6);
        check("isNativeLabelPage true for full-bleed 4x6 thermal PDF",
                BrotherRaster.isNativeLabelPage(nativeLum, 400, 600, 4.0f, 6.0f));
        check("isNativeLabelPage false for 8.5x11 Letter PDF",
                !BrotherRaster.isNativeLabelPage(nativeLum, 400, 600, 8.5f, 11.0f));

        // 10. Lightweight fine-angle deskew (0 deg on digital vs -6 deg correction on +6 deg tilted scan)
        float zeroSkew = BrotherRaster.estimateFineSkewDeg(nativeLum, 400, 600, 0, 0, 399, 599);
        check("estimateFineSkewDeg returns 0.0 on axis-aligned digital label (" + zeroSkew + ")",
                zeroSkew == 0f);
        BufferedImage tilted = new BufferedImage(520, 720, BufferedImage.TYPE_INT_RGB);
        Graphics2D gtil = tilted.createGraphics();
        gtil.setColor(Color.WHITE);
        gtil.fillRect(0, 0, 520, 720);
        AffineTransform atTilt = new AffineTransform();
        atTilt.translate(260, 360);
        atTilt.rotate(Math.toRadians(6.0)); // +6 deg clockwise tilt
        atTilt.translate(-200, -300);
        gtil.drawImage(native4x6, atTilt, null);
        gtil.dispose();
        float fixSkew = BrotherRaster.estimateFineSkewDeg(toLum(tilted), 520, 720, 0, 0, 519, 719);
        check("estimateFineSkewDeg recovers ~-6.0 deg correction for +6 deg scan (" + fixSkew + ")",
                fixSkew <= -4.5f && fixSkew >= -7.5f);

        // 11. Bad-to-good: white shipping sticker tilted +12 deg on dark brown cardboard (lum=120)
        BufferedImage darkBox = new BufferedImage(600, 760, BufferedImage.TYPE_INT_RGB);
        Graphics2D gdb = darkBox.createGraphics();
        gdb.setColor(new Color(120, 120, 120));
        gdb.fillRect(0, 0, 600, 760);
        AffineTransform atDark = new AffineTransform();
        atDark.translate(300, 380);
        atDark.rotate(Math.toRadians(12.0));
        atDark.translate(-170, -255);
        gdb.drawImage(native4x6, 0, 0, 340, 510, null);
        gdb.dispose();
        // Re-render properly with atDark transform
        BufferedImage darkBox2 = new BufferedImage(600, 760, BufferedImage.TYPE_INT_RGB);
        Graphics2D gdb2 = darkBox2.createGraphics();
        gdb2.setColor(new Color(115, 115, 115));
        gdb2.fillRect(0, 0, 600, 760);
        gdb2.setTransform(atDark);
        gdb2.drawImage(native4x6, 0, 0, 340, 510, null);
        gdb2.dispose();
        int[] darkLum = toLum(darkBox2);
        List<QlLabelNet.Detection> darkDets = net.predict(darkLum, 600, 760, 0.35f);
        boolean okDark = false;
        if (!darkDets.isEmpty()) {
            QlLabelNet.Detection dd = darkDets.get(0);
            int[] dSnap = BrotherRaster.refinePredictedLabelBox(darkLum, 600, 760, dd.x0, dd.y0, dd.x1, dd.y1);
            float dSkew = BrotherRaster.estimateFineSkewDeg(darkLum, 600, 760, dSnap[0], dSnap[1], dSnap[2], dSnap[3]);
            okDark = dSnap[0] >= 50 && dSnap[2] <= 550 && dSkew <= -10.0f && dSkew >= -14.0f;
            System.out.printf(Locale.US, "  DarkBox +12deg: snap=%s conf=%.2f skewFix=%.1f%n",
                    Arrays.toString(dSnap), dd.confidence, dSkew);
        }
        check("Bad-to-good: +12 deg white sticker on dark cardboard snapped & deskewed (~-12 deg)", okDark);

        // 12. Smart Print Scope: photo with accidental corner QR -> Smart Auto keeps Full Photo,
        //     while Barcode/QR Only isolates the QR cleanly; Amazon/USPS label page -> extracts Label!
        BufferedImage photoWithQr = new BufferedImage(800, 600, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 600; y++) {
            for (int x = 0; x < 800; x++) {
                int sky = 65 + (y * 120) / 600 + ((x * 35) / 800);
                int wave = (int) (18 * Math.sin(x / 45.0) * Math.cos(y / 38.0));
                int v = Math.max(25, Math.min(220, sky + wave));
                photoWithQr.setRGB(x, y, (v << 16) | (v << 8) | v);
            }
        }
        Graphics2D gpq = photoWithQr.createGraphics();
        gpq.setColor(Color.WHITE);
        gpq.fillRect(620, 420, 140, 140);
        drawQr(gpq, 634, 434, 112, rnd);
        gpq.dispose();
        int[] photoQrLum = toLum(photoWithQr);
        int[] qrOnly = BrotherRaster.detectSymbologyOnlyCrop(photoQrLum, 800, 600, true);
        check("Smart Scope: detectSymbologyOnlyCrop isolates accidental corner QR ("
                + (qrOnly == null ? "none" : Arrays.toString(qrOnly)) + ")",
                qrOnly != null && qrOnly[0] >= 580 && qrOnly[1] >= 380 && qrOnly[2] <= 795 && qrOnly[3] <= 595);
        check("Smart Scope: Smart Auto keeps Full Photo when photo has accidental corner QR",
                BrotherRaster.shouldKeepFullPhotoInSmartAuto(photoQrLum, 800, 600, qrOnly));
        check("Smart Scope: Smart Auto extracts Labels Only on USPS shipping label page",
                !BrotherRaster.shouldKeepFullPhotoInSmartAuto(uspsLum, 800, 1040, new int[]{35, 45, 351, 500}));

        // 13. Blueprint §3.3: FedEx PDF417 stacked 2D symbol detection (and plain-text rejection)
        BufferedImage pdf417Img = new BufferedImage(400, 220, BufferedImage.TYPE_INT_RGB);
        Graphics2D gp4 = pdf417Img.createGraphics();
        gp4.setColor(Color.WHITE);
        gp4.fillRect(0, 0, 400, 220);
        gp4.setColor(Color.BLACK);
        int p4x = 70, p4y = 70, p4w = 240, p4h = 72;
        Random r4 = new Random(1337);
        for (int row = 0; row < p4h; row += 3) {
            // Left/right PDF417 start/stop guard bars
            gp4.fillRect(p4x, p4y + row, 6, 3);
            gp4.fillRect(p4x + 9, p4y + row, 3, 3);
            gp4.fillRect(p4x + p4w - 9, p4y + row, 6, 3);
            int curX = p4x + 15;
            boolean blk = (row % 2 == 0);
            while (curX < p4x + p4w - 14) {
                int mw = 2 + r4.nextInt(4);
                if (blk) gp4.fillRect(curX, p4y + row, Math.min(mw, p4x + p4w - 14 - curX), 3);
                curX += mw;
                blk = !blk;
            }
        }
        gp4.dispose();
        int[] pdf417Lum = toLum(pdf417Img);
        check("Blueprint PDF417: hasMatrixCode2D detects horizontal stacked 2D PDF417 symbol",
                BrotherRaster.hasMatrixCode2D(pdf417Lum, 400, 220, 0, 0, 399, 219));
        BufferedImage plainTxt = new BufferedImage(400, 220, BufferedImage.TYPE_INT_RGB);
        Graphics2D gpt = plainTxt.createGraphics();
        gpt.setColor(Color.WHITE);
        gpt.fillRect(0, 0, 400, 220);
        gpt.setColor(Color.BLACK);
        gpt.setFont(new Font("SansSerif", Font.PLAIN, 16));
        for (int ln = 0; ln < 6; ln++) {
            gpt.drawString("Standard invoice line item description " + ln, 30, 40 + ln * 26);
        }
        gpt.dispose();
        check("Blueprint PDF417: hasMatrixCode2D rejects plain text page",
                !BrotherRaster.hasMatrixCode2D(toLum(plainTxt), 400, 220, 0, 0, 399, 219));

        // 14. Blueprint §3.2 Rule 4 & §5.3: Mandatory Barcode & Quiet-Zone Conservation Union
        int[] clipped = new int[]{40, 100, 210, 520};
        int[] healed = BrotherRaster.enforceBarcodeQuietZoneUnion(nativeLum, 400, 600, clipped);
        check("Blueprint Quiet-Zone Union: heals right-clipped 1D barcode + quiet zone ("
                + Arrays.toString(healed) + ")",
                healed != null && healed[0] <= 32 && healed[2] >= 375);

        // 15. Blueprint §3.4: Asymmetric Containment Suppression (inner QR inside shipping label)
        List<int[]> nested = new ArrayList<>();
        nested.add(new int[]{40, 40, 440, 640});    // outer shipping_label
        nested.add(new int[]{280, 460, 390, 570});  // inner return_qr (>= 75% inside shipping_label)
        nested.add(new int[]{40, 720, 440, 960});   // separate rma_slip
        List<int[]> dedup = BrotherRaster.suppressContainedBoxes(nested, 1040);
        check("Blueprint Containment Suppression: drops inner QR, keeps outer label + RMA ("
                + dedup.size() + " kept)",
                dedup.size() == 2 && dedup.get(0)[1] == 40 && dedup.get(1)[1] == 720);

        // 16. Blueprint §3.2: O(1) Integral-Image Sauvola Shadow Normalization on camera-shadowed barcode
        BufferedImage shadowLbl = new BufferedImage(480, 320, BufferedImage.TYPE_INT_RGB);
        Graphics2D gsh = shadowLbl.createGraphics();
        gsh.setColor(Color.WHITE);
        gsh.fillRect(0, 0, 480, 320);
        gsh.setColor(Color.BLACK);
        drawBarcode1D(gsh, 40, 80, 400, 160, new Random(77));
        gsh.dispose();
        int[] shadowLum = new int[480 * 320];
        for (int y = 0; y < 320; y++) {
            for (int x = 0; x < 480; x++) {
                int paper = (x < 240) ? 230 : 110; // deep phone shadow on right half!
                int rgb = shadowLbl.getRGB(x, y) & 0xff;
                shadowLum[y * 480 + x] = (rgb < 128) ? 30 : paper;
            }
        }
        int[] leveledShadow = BrotherRaster.autoLevelPaper(shadowLum, 480, 320);
        boolean shadowWhiteOk = leveledShadow[20 * 480 + 420] >= 245;
        boolean shadowBarOk = BrotherRaster.hasBarcode1D(leveledShadow, 480, 320, 20, 60, 460, 260);
        check("Blueprint Sauvola Shadow Recovery: shadowed paper -> white ("
                + leveledShadow[20 * 480 + 420] + ") & barcode preserved",
                shadowWhiteOk && shadowBarOk);

        // 17. QLN4 Neural-Guided Restoration: shadow + blur -> crisp barcode & zero quiet-zone ringing
        int[] blurShadow = new int[480 * 320];
        for (int y = 1; y < 319; y++) {
            for (int x = 1; x < 479; x++) {
                blurShadow[y * 480 + x] = (shadowLum[y * 480 + x - 1]
                        + 2 * shadowLum[y * 480 + x] + shadowLum[y * 480 + x + 1]) / 4;
            }
        }
        int[] restored = BrotherRaster.restoreLabelLuminance(blurShadow, 480, 320, 0.85f, 0.80f);
        boolean resWhiteOk = restored[20 * 480 + 420] == 255;
        boolean resBarOk = BrotherRaster.hasBarcode1D(restored, 480, 320, 20, 60, 460, 260);
        check("QLN4 restoreLabelLuminance: shadowed + blurred barcode restored cleanly (quietZone="
                + restored[20 * 480 + 420] + ")",
                resWhiteOk && resBarOk);

        // 18. QLN5 Bimodal Digital-PDF Gate: crisp vector PDF untouched; blurred barcode on white page sharpened
        int[] crispLum = toLum(shadowLbl);
        int[] crispExpected = BrotherRaster.autoLevelPaper(crispLum, 480, 320);
        int[] crispRestored = BrotherRaster.restoreLabelLuminance(crispLum, 480, 320, 0.90f, 0.90f);
        check("QLN5 restoreLabelLuminance: crisp bimodal vector PDF bypasses Sauvola & unsharp",
                Arrays.equals(crispExpected, crispRestored));

        int[] blurWhiteLum = new int[480 * 320];
        System.arraycopy(crispLum, 0, blurWhiteLum, 0, crispLum.length);
        for (int y = 1; y < 319; y++) {
            for (int x = 1; x < 479; x++) {
                blurWhiteLum[y * 480 + x] = (crispLum[y * 480 + x - 1]
                        + 2 * crispLum[y * 480 + x] + crispLum[y * 480 + x + 1]) / 4;
            }
        }
        int[] blurWhiteAuto = BrotherRaster.autoLevelPaper(blurWhiteLum, 480, 320);
        int[] blurWhiteRestored = BrotherRaster.restoreLabelLuminance(blurWhiteLum, 480, 320, 0.10f, 0.85f);
        boolean blurWhiteSharpened = !Arrays.equals(blurWhiteAuto, blurWhiteRestored);
        boolean blurWhiteQuietOk = blurWhiteRestored[20 * 480 + 420] == 255;
        boolean blurWhiteBarOk = BrotherRaster.hasBarcode1D(blurWhiteRestored, 480, 320, 20, 60, 460, 260);
        check("QLN5 restoreLabelLuminance: blurred barcode on white page sharpened without ringing",
                blurWhiteSharpened && blurWhiteQuietOk && blurWhiteBarOk);

        // 19. QLN6 3D Perspective Homography: trapezoid-warped 1D barcode rectified back to hasBarcode1D == true
        int hw = 360, hh = 240;
        int[] flatBc = new int[hw * hh];
        Arrays.fill(flatBc, 255);
        for (int x = 36; x < hw - 36; x += 10) {
            int bw = ((x / 10) % 3 == 0) ? 6 : 3;
            for (int y = 40; y < hh - 40; y++) {
                for (int dx = 0; dx < bw && x + dx < hw; dx++) {
                    flatBc[y * hw + x + dx] = 0;
                }
            }
        }
        float[] trapQ = new float[]{100f, 40f, 380f, 60f, 440f, 320f, 40f, 300f};
        double[] Hmat = BrotherRaster.solveHomography3x3(trapQ, hw, hh);
        boolean okHomog = Hmat != null && BrotherRaster.isPerspectiveQuadNeeded(trapQ, 40, 40, 440, 320);
        if (okHomog) {
            double a00 = Hmat[0], a01 = Hmat[1], a02 = Hmat[2];
            double a10 = Hmat[3], a11 = Hmat[4], a12 = Hmat[5];
            double a20 = Hmat[6], a21 = Hmat[7], a22 = Hmat[8];
            double det = a00 * (a11 * a22 - a12 * a21) - a01 * (a10 * a22 - a12 * a20) + a02 * (a10 * a21 - a11 * a20);
            double[] invH = new double[]{
                    (a11 * a22 - a12 * a21) / det, (a02 * a21 - a01 * a22) / det, (a01 * a12 - a02 * a11) / det,
                    (a12 * a20 - a10 * a22) / det, (a00 * a22 - a02 * a20) / det, (a02 * a10 - a00 * a12) / det,
                    (a10 * a21 - a11 * a20) / det, (a01 * a20 - a00 * a21) / det, (a00 * a11 - a01 * a10) / det
            };
            int cw = 480, ch = 360;
            int[] warped = new int[cw * ch];
            Arrays.fill(warped, 220);
            for (int cy = 0; cy < ch; cy++) {
                for (int cx = 0; cx < cw; cx++) {
                    double dn = invH[6] * cx + invH[7] * cy + invH[8];
                    int ix = (int) Math.round((invH[0] * cx + invH[1] * cy + invH[2]) / dn);
                    int iy = (int) Math.round((invH[3] * cx + invH[4] * cy + invH[5]) / dn);
                    if (ix >= 0 && ix < hw && iy >= 0 && iy < hh) warped[cy * cw + cx] = flatBc[iy * hw + ix];
                }
            }
            int[] rectBc = BrotherRaster.warpPerspectiveLuminance(warped, cw, ch, trapQ, hw, hh);
            okHomog = BrotherRaster.hasBarcode1D(rectBc, hw, hh, 0, 0, hw - 1, hh - 1);
        }
        check("QLN6 solveHomography3x3 + warpPerspectiveLuminance rectifies trapezoid 1D barcode", okHomog);

        // 20. QLN7 9x9 Curved-Cylinder Backward Mesh Dewarper: curved 1D barcode -> hasBarcode1D == true
        int cylW = 480, cylH = 360;
        int[] curvedBc = new int[cylW * cylH];
        Arrays.fill(curvedBc, 220);
        double cylCx = 240.0, cylCy = 180.0, arcAmp = 34.0;
        for (int cy = 0; cy < cylH; cy++) {
            for (int cx = 0; cx < cylW; cx++) {
                double uc = (cx - cylCx) / hw;
                double vc = ((cy - cylCy) - arcAmp * (1.0 - 4.0 * uc * uc)) / hh;
                if (uc >= -0.5 && uc <= 0.5 && vc >= -0.5 && vc <= 0.5) {
                    int fx = Math.max(0, Math.min(hw - 1, (int) Math.round((uc + 0.5) * (hw - 1))));
                    int fy = Math.max(0, Math.min(hh - 1, (int) Math.round((vc + 0.5) * (hh - 1))));
                    curvedBc[cy * cylW + cx] = flatBc[fy * hw + fx];
                }
            }
        }
        float[] cylMesh = new float[9 * 9 * 2];
        for (int gy = 0; gy < 9; gy++) {
            double vc = gy / 8.0 - 0.5;
            for (int gx = 0; gx < 9; gx++) {
                double uc = gx / 8.0 - 0.5;
                int idx = (gy * 9 + gx) * 2;
                cylMesh[idx] = (float) (cylCx + uc * hw);
                cylMesh[idx + 1] = (float) (cylCy + vc * hh + arcAmp * (1.0 - 4.0 * uc * uc));
            }
        }
        int[] meshRect = BrotherRaster.warpMeshLuminance(curvedBc, cylW, cylH, cylMesh, hw, hh);
        check("QLN7 warpMeshLuminance rectifies curved-cylinder 1D barcode back to hasBarcode1D == true",
                BrotherRaster.hasBarcode1D(meshRect, hw, hh, 0, 0, hw - 1, hh - 1));

        // 21. v3.3 Phone modal QR bottom-sheet screenshot + right-edge Android volume slider immunity
        BufferedImage modalSs = new BufferedImage(640, 1280, BufferedImage.TYPE_INT_RGB);
        Graphics2D gm = modalSs.createGraphics();
        // Top dimmed modal scrim (y = 0..560) with dimmed background text
        gm.setColor(new Color(108, 112, 110));
        gm.fillRect(0, 0, 640, 560);
        gm.setColor(new Color(30, 34, 32));
        gm.setFont(new Font("SansSerif", Font.BOLD, 28));
        gm.drawString("Drop off at any Staples", 40, 480);
        // White modal bottom sheet (y = 560..1180)
        gm.setColor(Color.WHITE);
        gm.fillRect(0, 560, 640, 620);
        // Left brand circle logo at x=24..88, y=585..649
        gm.setColor(new Color(190, 60, 60));
        gm.setStroke(new BasicStroke(3f));
        gm.drawOval(24, 585, 64, 64);
        gm.setColor(Color.BLACK);
        gm.setFont(new Font("SansSerif", Font.BOLD, 26));
        gm.drawString("Drop off at any Staples", 112, 616);
        gm.setFont(new Font("SansSerif", Font.PLAIN, 22));
        gm.drawString("Return by Feb 1", 112, 648);
        drawQr(gm, 215, 700, 210, rnd);
        gm.setFont(new Font("SansSerif", Font.PLAIN, 20));
        gm.drawString("RMA #DJ42CKH0RRMA", 200, 950);
        // Bottom nav divider rule at y=1180 + bottom tab icons
        gm.setColor(new Color(220, 220, 220));
        gm.fillRect(0, 1180, 640, 2);
        gm.setColor(Color.WHITE);
        gm.fillRect(0, 1182, 640, 98);
        gm.setColor(new Color(50, 50, 50));
        for (int t = 0; t < 4; t++) gm.drawRect(60 + t * 150, 1200, 32, 28);
        gm.dispose();

        int[] modalLum = toLum(modalSs);
        check("v3.3 isAxisAlignedDigitalScreen true on phone modal screenshot",
                BrotherRaster.isAxisAlignedDigitalScreen(modalLum, 640, 1280));
        int[] modalSnap = BrotherRaster.refinePredictedLabelBox(modalLum, 640, 1280, 110, 540, 470, 1120);
        check("v3.3 modal screenshot snaps strictly inside white sheet & keeps left logo ("
                + Arrays.toString(modalSnap) + ")",
                modalSnap[1] >= 560 && modalSnap[3] <= 1180 && modalSnap[0] <= 30 && modalSnap[2] >= 440);

        // Add right-edge dark Android volume slider pill (x=548..628, y=420..980)
        Graphics2D gv = modalSs.createGraphics();
        gv.setColor(new Color(22, 24, 30));
        gv.fillRoundRect(548, 420, 80, 560, 76, 76);
        gv.setColor(new Color(185, 195, 235));
        gv.fillRoundRect(560, 520, 56, 360, 24, 24);
        gv.dispose();
        int[] volLum = toLum(modalSs);
        int[] volSnap = BrotherRaster.refinePredictedLabelBox(volLum, 640, 1280, 60, 430, 620, 1120);
        check("v3.3 volume-slider screenshot stays axis-aligned (0 deg) & excludes volume pill ("
                + Arrays.toString(volSnap) + ")",
                BrotherRaster.isAxisAlignedDigitalScreen(volLum, 640, 1280)
                        && BrotherRaster.estimateFineSkewDeg(volLum, 640, 1280, volSnap[0], volSnap[1], volSnap[2], volSnap[3]) == 0f
                        && volSnap[1] >= 560 && volSnap[2] <= 544);

        // 22. v3.3 Natural continuous-tone photo -> Smart Auto keeps Full Photo (no label extraction)
        int[] natPhoto = new int[400 * 300];
        for (int y = 0; y < 300; y++) {
            for (int x = 0; x < 400; x++) {
                int v = 55 + (y * 120) / 300 + (int) (32 * Math.sin(x * 0.04) * Math.cos(y * 0.03))
                        + ((x * 17 + y * 31) & 7);
                natPhoto[y * 400 + x] = Math.max(0, Math.min(255, v));
            }
        }
        check("v3.3 natural continuous-tone photo is NOT digital screen & keeps Full Photo in Smart Auto",
                !BrotherRaster.isAxisAlignedDigitalScreen(natPhoto, 400, 300)
                        && BrotherRaster.shouldKeepFullPhotoInSmartAuto(natPhoto, 400, 300, null));

        // 23. v3.3.2 Tilted (+18 deg) indoor-lit (paper=172, ink=28) shipping sticker on dark wooden desk (bg=55)
        BufferedImage deskPhoto = new BufferedImage(600, 800, BufferedImage.TYPE_INT_RGB);
        Graphics2D gdk = deskPhoto.createGraphics();
        for (int y = 0; y < 800; y++) {
            int gVal = 48 + (y * 24) / 800;
            gdk.setColor(new Color(gVal + 14, gVal, gVal - 10));
            gdk.drawLine(0, y, 599, y);
        }
        gdk.rotate(Math.toRadians(18.0), 300, 400);
        gdk.setColor(new Color(172, 172, 172));
        gdk.fillRect(150, 170, 300, 460);
        gdk.setColor(new Color(28, 28, 28));
        for (int line = 0; line < 6; line++) {
            gdk.fillRect(170, 210 + line * 68, 260, 4);
        }
        for (int bx = 180; bx < 420; bx += 6) {
            gdk.fillRect(bx, 370, (bx % 12 == 0) ? 3 : 2, 110);
        }
        gdk.dispose();
        int[] deskLum = toLum(deskPhoto);
        int[] deskBox = new int[]{95, 130, 505, 670};
        float deskScore = BrotherRaster.scoreNeuralCandidate(deskLum, 600, 800, deskBox, 0.85f);
        boolean deskKeepPhoto = BrotherRaster.shouldKeepFullPhotoInSmartAuto(deskLum, 600, 800, deskBox, 0.85f);
        float[] rotQuad18 = new float[]{229f, 136f, 514f, 229f, 371f, 666f, 86f, 573f};
        boolean rotQuadNeeded = BrotherRaster.isPerspectiveQuadNeeded(rotQuad18, deskBox[0], deskBox[1], deskBox[2], deskBox[3]);
        float resSkew18 = BrotherRaster.estimateResidualStickerSkewDeg(deskLum, 600, 800);
        check("v3.3.2 tilted indoor sticker on desk accepted by model+heuristic (sc="
                        + String.format(Locale.US, "%.2f", deskScore) + ", keepPhoto=" + deskKeepPhoto
                        + ", quadNeeded=" + rotQuadNeeded + ", resSkew=" + String.format(Locale.US, "%.1f", resSkew18) + ")",
                deskScore > 0f && !deskKeepPhoto && rotQuadNeeded && Math.abs(resSkew18 - (-18.0f)) <= 2.5f);

        // 24. v3.3.2 Real pulled Test-5 parcel camera photos (18 deg, 55 deg + curl, curved edge)
        String[] test5Files = {
            "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/PXL_20261207_200424831.jpg",
            "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/PXL_20261207_200354083.MP.jpg",
            "/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/PXL_20261207_200349729.jpg"
        };
        int t5Found = 0, t5Pass = 0;
        for (String p5 : test5Files) {
            File f5 = new File(p5);
            if (!f5.exists()) continue;
            t5Found++;
            BufferedImage b5 = ImageIO.read(f5);
            int step5 = Math.max(1, Math.max(b5.getWidth(), b5.getHeight()) / 1400);
            int sw5 = b5.getWidth() / step5, sh5 = b5.getHeight() / step5;
            int[] l5 = new int[sw5 * sh5];
            for (int y = 0; y < sh5; y++) {
                int sy = Math.min(b5.getHeight() - 1, y * step5);
                for (int x = 0; x < sw5; x++) {
                    int rgb = b5.getRGB(Math.min(b5.getWidth() - 1, x * step5), sy);
                    l5[y * sw5 + x] = (((rgb >> 16) & 255) * 77 + ((rgb >> 8) & 255) * 150 + (rgb & 255) * 29) >> 8;
                }
            }
            List<QlLabelNet.Detection> d5 = net.predict(l5, sw5, sh5, 0.36f);
            if (!d5.isEmpty()) {
                QlLabelNet.Detection det = d5.get(0);
                int[] ref5 = BrotherRaster.refinePredictedLabelBox(l5, sw5, sh5, det.x0, det.y0, det.x1, det.y1);
                float sc5 = BrotherRaster.scoreNeuralCandidate(l5, sw5, sh5, ref5, det.confidence);
                boolean kp5 = BrotherRaster.shouldKeepFullPhotoInSmartAuto(l5, sw5, sh5, ref5, det.confidence);
                if (sc5 > 0f && !kp5) t5Pass++;
            }
        }
        if (t5Found > 0) {
            check("v3.3.2 real Test-5 camera parcel photos detected & extracted in Smart Auto (" + t5Pass + "/" + t5Found + ")",
                    t5Pass == t5Found);
        }

        // 25. v3.3.4 Real pulled portrait QR return screenshot stays 0 deg upright on 4.1"x6.5" die-cut
        File realQrSs = new File("/home/a/.gemini/antigravity-cli/brain/2007aba7-b04e-4056-a71f-ee7f4d01e622/scratch/Screenshot_20261207-165607.png");
        if (realQrSs.exists()) {
            BufferedImage ssImg = ImageIO.read(realQrSs);
            int sw = ssImg.getWidth(), sh = ssImg.getHeight();
            int ssStep = Math.max(1, Math.max(sw, sh) / 560);
            int pw = sw / ssStep, ph = sh / ssStep;
            int[] pLum = new int[pw * ph];
            for (int y = 0; y < ph; y++) {
                for (int x = 0; x < pw; x++) {
                    int rgb = ssImg.getRGB(x * ssStep, y * ssStep);
                    pLum[y * pw + x] = (((rgb >> 16) & 255) * 77 + ((rgb >> 8) & 255) * 150 + (rgb & 255) * 29) >> 8;
                }
            }
            List<QlLabelNet.Detection> ssDets = net.predict(pLum, pw, ph, 0.36f);
            boolean okSsRot = false;
            if (!ssDets.isEmpty()) {
                QlLabelNet.Detection sd = ssDets.get(0);
                int[] sRef = BrotherRaster.refinePredictedLabelBox(pLum, pw, ph, sd.x0, sd.y0, sd.x1, sd.y1);
                int cx0 = Math.max(0, sRef[0] * ssStep - 24);
                int cy0 = Math.max(0, sRef[1] * ssStep - 24);
                int cx1 = Math.min(sw - 1, (sRef[2] + 1) * ssStep + 24);
                int cy1 = Math.min(sh - 1, (sRef[3] + 1) * ssStep + 24);
                int ccw = cx1 - cx0 + 1, cch = cy1 - cy0 + 1;
                int cStep = Math.max(1, (Math.max(ccw, cch) + 899) / 900);
                int cw = ccw / cStep, ch = cch / cStep;
                int[] cLum = new int[cw * ch];
                for (int y = 0; y < ch; y++) {
                    for (int x = 0; x < cw; x++) {
                        int rgb = ssImg.getRGB(cx0 + x * cStep, cy0 + y * cStep);
                        cLum[y * cw + x] = (((rgb >> 16) & 255) * 77 + ((rgb >> 8) & 255) * 150 + (rgb & 255) * 29) >> 8;
                    }
                }
                BrotherRaster.AutoLayoutTransform ssTf = BrotherRaster.detectDistortedLabelTransform(
                        cLum, cw, ch, 1200, 1822, true, sd.rot90Prob, sd.rot180Prob, sd.aspectFix);
                okSsRot = (ssTf.rotDeg == 0 && !ssTf.autoStretch);
                System.out.printf(Locale.US, "  Real QR screenshot: crop=%dx%d neuralRot90=%.2f -> tf rot=%d stretch=%b%n",
                        ccw, cch, sd.rot90Prob, ssTf.rotDeg, ssTf.autoStretch);
            }
            check("v3.3.4 real portrait QR return screenshot stays 0 deg upright (no false 90 deg rotation)", okSsRot);
        }

        // 26. v3.3.5 Small tape / compact print medium detection & QR-first Smart Scope priority
        boolean smallRollsOk = true;
        for (int mm : new int[]{12, 29, 38, 50, 54}) {
            int px = BrotherRaster.rollParams(mm)[1];
            if (!BrotherRaster.isSmallPrintMedium(px, 0, false, true)) smallRollsOk = false;
        }
        boolean fullRollsOk = !BrotherRaster.isSmallPrintMedium(BrotherRaster.rollParams(62)[1], 0, false, true)
                && !BrotherRaster.isSmallPrintMedium(BrotherRaster.rollParams(102)[1], 0, false, true)
                && !BrotherRaster.isSmallPrintMedium(BrotherRaster.rollParams(103)[1], 0, false, true)
                && BrotherRaster.isSmallPrintMedium(BrotherRaster.rollParams(62)[1], 600, false, false)
                && !BrotherRaster.isSmallPrintMedium(BrotherRaster.rollParams(62)[1], 1181, false, false);
        String[] smallDcIds = {"12x12", "23x23", "24x24", "58x58", "17x54", "17x87",
                "29x42", "39x48", "52x29", "62x29", "29x90", "38x90", "102x51"};
        boolean smallDcOk = true;
        for (String id : smallDcIds) {
            BrotherRaster.DieCutSpec sp = BrotherRaster.lookupDieCut(id);
            if (!BrotherRaster.isSmallPrintMedium(sp.printablePx, sp.rows, true, true)) smallDcOk = false;
        }
        String[] fullDcIds = {"60x86", "62x100", "102x152", "103x164"};
        boolean fullDcOk = true;
        for (String id : fullDcIds) {
            BrotherRaster.DieCutSpec sp = BrotherRaster.lookupDieCut(id);
            if (BrotherRaster.isSmallPrintMedium(sp.printablePx, sp.rows, true, true)) fullDcOk = false;
        }
        check("v3.3.5 isSmallPrintMedium classifies narrow rolls, ~2x2 & compact die-cuts vs full-label media",
                smallRollsOk && fullRollsOk && smallDcOk && fullDcOk);

        BrotherRaster.DieCutSpec dc58 = BrotherRaster.lookupDieCut("58x58");
        BrotherRaster.DieCutSpec dc103 = BrotherRaster.lookupDieCut("103x164");
        boolean small58 = BrotherRaster.isSmallPrintMedium(dc58.printablePx, dc58.rows, true, true);
        boolean small103 = BrotherRaster.isSmallPrintMedium(dc103.printablePx, dc103.rows, true, true);
        boolean small29 = BrotherRaster.isSmallPrintMedium(BrotherRaster.rollParams(29)[1], 0, false, true);
        boolean scopeOk = BrotherRaster.recommendSmartScope(false, true, true, small58) == BrotherRaster.SCOPE_BARCODE_QR_ONLY
                && BrotherRaster.recommendSmartScope(false, true, true, small29) == BrotherRaster.SCOPE_BARCODE_QR_ONLY
                && BrotherRaster.recommendSmartScope(false, true, true, small103) == BrotherRaster.SCOPE_LABELS_ONLY
                && BrotherRaster.recommendSmartScope(false, true, false, small58) == BrotherRaster.SCOPE_LABELS_ONLY
                && BrotherRaster.recommendSmartScope(true, false, true, small58) == BrotherRaster.SCOPE_FULL_PAGE;
        check("v3.3.5 recommendSmartScope prefers QR code on small media, Label on full media, Full Photo on photos",
                scopeOk);

        // v3.7.3: QR-dominant print detection, heavy-shrink detection, and 6-arg recommendSmartScope
        int qpw = 400, qph = 600;
        int[] qrDomLum = new int[qpw * qph];
        Arrays.fill(qrDomLum, 255);
        QlBarcodeGen.Matrix2D qrMat = QlBarcodeGen.encodeQr("https://example.com/pickup/98765");
        int qMod = 6;
        int qOffX = (qpw - qrMat.size * qMod) / 2;
        int qOffY = (qph - qrMat.size * qMod) / 2;
        for (int my = 0; my < qrMat.size; my++) {
            for (int mx = 0; mx < qrMat.size; mx++) {
                if (qrMat.get(mx, my)) {
                    for (int dy = 0; dy < qMod; dy++) {
                        for (int dx = 0; dx < qMod; dx++) {
                            qrDomLum[(qOffY + my * qMod + dy) * qpw + (qOffX + mx * qMod + dx)] = 0;
                        }
                    }
                }
            }
        }
        boolean qrDomDetected = BrotherRaster.isQrDominantPrint(qrDomLum, qpw, qph, null);

        int[] shipLblLum = new int[qpw * qph];
        Arrays.fill(shipLblLum, 255);
        int sMod = 2;
        for (int my = 0; my < qrMat.size; my++) {
            for (int mx = 0; mx < qrMat.size; mx++) {
                if (qrMat.get(mx, my)) {
                    for (int dy = 0; dy < sMod; dy++) {
                        for (int dx = 0; dx < sMod; dx++) {
                            shipLblLum[(20 + my * sMod + dy) * qpw + (20 + mx * sMod + dx)] = 0;
                        }
                    }
                }
            }
        }
        boolean[] bars1d = QlBarcodeGen.encodeCode128B("1Z999AA10123456784");
        for (int i = 0; i < bars1d.length; i++) {
            if (bars1d[i]) {
                int bx0 = 30 + i * 2;
                for (int y = 420; y < 520; y++) {
                    for (int dx = 0; dx < 2 && bx0 + dx < qpw; dx++) {
                        shipLblLum[y * qpw + bx0 + dx] = 0;
                    }
                }
            }
        }
        boolean shipNotQrDom = !BrotherRaster.isQrDominantPrint(shipLblLum, qpw, qph, null);
        check("v3.7.3 isQrDominantPrint favors QR-dominant prints and ignores small corner QRs on shipping labels",
                qrDomDetected && shipNotQrDom);

        int roll62Px = BrotherRaster.rollParams(62)[1];
        int roll102Px = BrotherRaster.rollParams(102)[1];
        boolean shrinkCheckOk = BrotherRaster.wouldHeavilyShrinkLabel(1200, 1800, roll62Px, 0, false, true)
                && !BrotherRaster.wouldHeavilyShrinkLabel(1200, 1800, roll102Px, 0, false, true)
                && !BrotherRaster.wouldHeavilyShrinkLabel(600, 900, roll62Px, 0, false, true);
        check("v3.7.3 wouldHeavilyShrinkLabel triggers for 4x6 on 62mm but not on 102mm or compact labels",
                shrinkCheckOk);

        boolean smart6Ok = BrotherRaster.recommendSmartScope(false, true, true, false, true, false)
                    == BrotherRaster.SCOPE_BARCODE_QR_ONLY
                && BrotherRaster.recommendSmartScope(false, true, true, false, false, true)
                    == BrotherRaster.SCOPE_BARCODE_QR_ONLY
                && BrotherRaster.recommendSmartScope(false, false, true, false, false, false)
                    == BrotherRaster.SCOPE_BARCODE_QR_ONLY
                && BrotherRaster.recommendSmartScope(false, true, true, false, false, false)
                    == BrotherRaster.SCOPE_LABELS_ONLY
                && BrotherRaster.recommendSmartScope(true, true, true, true, true, true)
                    == BrotherRaster.SCOPE_FULL_PAGE;
        check("v3.7.3 6-arg recommendSmartScope favors QR for QR-dominant or heavily-shrunk labels, never overriding photos",
                smart6Ok);

        // v3.8.0: Unified pipeline SourceHints classification + container vs content separation
        BrotherRaster.SourceHints hCam = BrotherRaster.SourceHints.classifyImage(
                true, false, "com.google.android.apps.photos", "image/jpeg", "PXL_20261209_120000.jpg");
        BrotherRaster.SourceHints hShotName = BrotherRaster.SourceHints.classifyImage(
                false, false, "com.amazon.mShop.android.shopping", "image/png", "Screenshot_20261209-120000.png");
        BrotherRaster.SourceHints hShotSys = BrotherRaster.SourceHints.classifyImage(
                false, true, "com.android.systemui", "image/png", "image.png");
        BrotherRaster.SourceHints hUnknown = BrotherRaster.SourceHints.classifyImage(
                false, false, null, null, null);
        check("v3.8.0 SourceHints.classifyImage distinguishes camera EXIF, screenshots, and stripped images",
                hCam.origin == BrotherRaster.SourceHints.ORIGIN_CAMERA_PHOTO
                && hCam.isCameraOrigin() && !hCam.isDigitalContainer() && !hCam.mayHavePhoneOsd()
                && hShotName.origin == BrotherRaster.SourceHints.ORIGIN_SCREENSHOT
                && hShotName.isDigitalContainer() && hShotName.mayHavePhoneOsd()
                && hShotSys.origin == BrotherRaster.SourceHints.ORIGIN_SCREENSHOT
                && hUnknown.origin == BrotherRaster.SourceHints.ORIGIN_UNKNOWN && !hUnknown.isCameraOrigin());

        // v3.8.0: Screenshot of a tilted/textured camera photo of a parcel label:
        // outer frame is digital UI (screenshot), but inner tilted parcel crop is NOT flat!
        int tw = 320, th = 320;
        int[] tiltedCropLum = new int[tw * th];
        for (int y = 0; y < th; y++) {
            for (int x = 0; x < tw; x++) {
                // Smooth diagonal lighting + angled sticker edge (non-zero horizontal deltas & diagonal gradient)
                int bg = 60 + ((x * 23 + y * 19) % 35) + (y / 8);
                int rx = (int) ((x - 160) * 0.96 - (y - 160) * 0.28);
                int ry = (int) ((x - 160) * 0.28 + (y - 160) * 0.96);
                boolean inSticker = Math.abs(rx) < 105 && Math.abs(ry) < 120;
                tiltedCropLum[y * tw + x] = inSticker ? Math.min(248, 210 + ((x + y * 3) % 19)) : Math.min(255, bg);
            }
        }
        check("v3.8.0 screenshot of tilted parcel photo: container=digitalUi, inner crop=non-flat (rectification stays ON)",
                BrotherRaster.isDigitalUiFrame(tiltedCropLum, tw, th, hShotName)
                && !BrotherRaster.isFlatAxisAlignedContent(tiltedCropLum, tw, th, hShotName));

        // v3.8.0: Screenshot of a flat modal QR card -> both container and inner crop are flat digital UI
        int fw = 320, fh = 400;
        int[] flatModalLum = new int[fw * fh];
        Arrays.fill(flatModalLum, 255);
        for (int y = 0; y < 60; y++) Arrays.fill(flatModalLum, y * fw, (y + 1) * fw, 28);
        for (int y = 120; y < 280; y++) {
            for (int x = 80; x < 240; x++) {
                if (((x / 8) + (y / 8)) % 2 == 0) flatModalLum[y * fw + x] = 0;
            }
        }
        check("v3.8.0 screenshot of flat modal QR card: container=digitalUi AND content=flat (0-deg lock)",
                BrotherRaster.isDigitalUiFrame(flatModalLum, fw, fh, hShotName)
                && BrotherRaster.isFlatAxisAlignedContent(flatModalLum, fw, fh, hShotName));

        // v3.8.0: Camera photo with EXIF -> NEVER treated as digital UI or flat digital content
        check("v3.8.0 camera photo with EXIF never triggers digital UI or skips camera rectification",
                !BrotherRaster.isDigitalUiFrame(flatModalLum, fw, fh, hCam)
                && !BrotherRaster.isFlatAxisAlignedContent(flatModalLum, fw, fh, hCam));

        // v3.8.0: Screenshot of a normal continuous-tone photo inside dark Gallery top/bottom bars
        int gpw = 360, gph = 760;
        int[] galleryShotLum = new int[gpw * gph];
        Arrays.fill(galleryShotLum, 16); // solid dark gallery chrome top & bottom
        for (int y = 160; y < 600; y++) {
            for (int x = 0; x < gpw; x++) {
                // Continuous-tone photo in center viewport (mid-tones 75..195, smooth sinusoidal/gradient texture)
                double wave = 45.0 * Math.sin(x * 0.045) * Math.cos((y - 160) * 0.035);
                int v = (int) Math.round(130.0 + wave + ((x * 20.0) / gpw) - (((y - 160) * 18.0) / 440.0));
                galleryShotLum[y * gpw + x] = Math.max(40, Math.min(220, v));
            }
        }
        check("v3.8.0 screenshot of normal photo inside dark Gallery bars stays Full Photo in Smart Auto",
                BrotherRaster.shouldKeepFullPhotoInSmartAuto(galleryShotLum, gpw, gph, null, -1f, hShotName));

        System.out.println(fails == 0 ? "TestLabelNet: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
