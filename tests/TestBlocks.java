import org.qlprint.BrotherRaster;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.List;

/** Auto-crop content block & framed/dashed shipping-label detection unit tests. */
public class TestBlocks {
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

    public static void main(String[] a) throws Exception {
        int fails = 0;
        if (a.length > 0 && Files.exists(Paths.get(a[0]))) {
            String[] lines = new String(Files.readAllBytes(Paths.get(a[0]))).trim().split("\n");
            long[] rowInk = new long[lines.length];
            for (int i = 0; i < lines.length; i++) rowInk[i] = Long.parseLong(lines[i].trim());

            int[] blocks = BrotherRaster.computeBlocks(rowInk, 150);
            int bi = BrotherRaster.densestBlock(rowInk, blocks);
            boolean ok = blocks.length == 4
                    && blocks[0] == 100 && blocks[1] == 400
                    && blocks[2] == 700 && blocks[3] == 3507
                    && bi == 1;
            System.out.println((ok ? "OK   " : "FAIL ")
                    + "blocks=" + blocks.length / 2 + " densest=" + bi);
            if (!ok) fails++;
        }

        // Edge cases
        long[] empty = new long[100];
        long[] one = new long[100];
        for (int i = 10; i < 60; i++) one[i] = 7;
        int[] none = BrotherRaster.computeBlocks(empty, 150);
        boolean ok2 = none.length == 0
                && BrotherRaster.densestBlock(empty, none) == -1
                && BrotherRaster.computeBlocks(one, 150).length == 2;
        System.out.println((ok2 ? "OK   " : "FAIL ") + "Edge cases (empty / single block)");
        if (!ok2) fails++;

        // Synthetic Amazon full-page return sheet: thin top banner + instructions + dashed 960x672 UPS label + slip
        int pw = 1088, ph = 1758;
        BufferedImage sheet = new BufferedImage(pw, ph, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, pw, ph);
        g.setColor(Color.BLACK);
        g.setFont(new Font("SansSerif", Font.PLAIN, 22));
        g.drawString("Online Return Center   https://www.amazon.com/spr/returns/label/123", 20, 35);
        g.drawRect(68, 104, 950, 66); // thin banner box (must NOT be mistaken for shipping label!)
        g.drawString("All items must be sent by Feb 1, 2027.", 90, 145);
        g.drawString("Additional instructions for mailing your package", 70, 230);
        g.drawString("Cut this label and affix to the outside of the return package", 70, 505);

        // Dashed cut-line UPS label box at x=64..1023, y=534..1203 (960x670)
        g.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{8f, 7f}, 0f));
        g.drawRect(64, 534, 959, 669);
        g.setStroke(new BasicStroke(3f));
        g.drawLine(340, 534, 340, 1203);
        g.drawLine(540, 534, 540, 1203);
        g.drawLine(760, 534, 760, 1203);
        for (int y = 580; y < 1160; y += 12) g.fillRect(580, y, 140, 5);
        g.drawString("SHIP TO: AMAZON RETURNS", 100, 900);
        g.drawString("Return Authorization Slip", 70, 1265);
        g.drawString("Place this barcode and item description inside your return package.", 70, 1300);
        // Full-width fine dotted horizontal scissors tear-line 134 px below the dashed box (must NOT extend box!)
        g.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{2f, 9f}, 0f));
        g.drawLine(64, 1337, 1023, 1337);
        g.drawString("1 of 2", 20, 1730);
        g.dispose();

        List<int[]> dashedBoxes = BrotherRaster.detectFramedLabels(toLum(sheet), pw, ph);
        boolean okDashed = dashedBoxes.size() == 1
                && Math.abs(dashedBoxes.get(0)[0] - 64) <= 6
                && Math.abs(dashedBoxes.get(0)[1] - 534) <= 6
                && Math.abs(dashedBoxes.get(0)[2] - 1023) <= 6
                && Math.abs(dashedBoxes.get(0)[3] - 1203) <= 6;
        System.out.println((okDashed ? "OK   " : "FAIL ")
                + "Amazon dashed-border label extracted cleanly ("
                + (dashedBoxes.isEmpty() ? "none" : java.util.Arrays.toString(dashedBoxes.get(0))) + ")");
        if (!okDashed) fails++;

        // Solid-border 4x6 shipping label on Letter page
        BufferedImage solidSheet = new BufferedImage(1000, 1400, BufferedImage.TYPE_INT_RGB);
        Graphics2D gs = solidSheet.createGraphics();
        gs.setColor(Color.WHITE);
        gs.fillRect(0, 0, 1000, 1400);
        gs.setColor(Color.BLACK);
        gs.setStroke(new BasicStroke(3f));
        gs.drawRect(100, 120, 760, 500);
        for (int x = 150; x < 810; x += 10) gs.fillRect(x, 380, 4, 180);
        gs.setFont(new Font("SansSerif", Font.BOLD, 30));
        gs.drawString("USPS PRIORITY MAIL", 140, 220);
        gs.drawString("Instructions below label", 100, 700);
        // Dotted tear-off line 110 px below solid box (must NOT extend solid box downward!)
        gs.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{3f, 8f}, 0f));
        gs.drawLine(100, 730, 860, 730);
        gs.dispose();

        List<int[]> solidBoxes = BrotherRaster.detectFramedLabels(toLum(solidSheet), 1000, 1400);
        boolean okSolid = solidBoxes.size() == 1
                && Math.abs(solidBoxes.get(0)[0] - 100) <= 6
                && Math.abs(solidBoxes.get(0)[1] - 120) <= 6
                && Math.abs(solidBoxes.get(0)[2] - 860) <= 6
                && Math.abs(solidBoxes.get(0)[3] - 620) <= 6;
        System.out.println((okSolid ? "OK   " : "FAIL ")
                + "Solid-border shipping label extracted cleanly");
        if (!okSolid) fails++;

        // Plain document without a framed label -> returns empty list
        BufferedImage plain = new BufferedImage(800, 1200, BufferedImage.TYPE_INT_RGB);
        Graphics2D gp = plain.createGraphics();
        gp.setColor(Color.WHITE);
        gp.fillRect(0, 0, 800, 1200);
        gp.setColor(Color.BLACK);
        gp.setFont(new Font("SansSerif", Font.PLAIN, 28));
        gp.drawString("Just a plain text document", 60, 200);
        gp.drawString("with no shipping label frame.", 60, 260);
        gp.dispose();
        boolean okPlain = BrotherRaster.detectFramedLabels(toLum(plain), 800, 1200).isEmpty();
        System.out.println((okPlain ? "OK   " : "FAIL ") + "Plain document returns no framed label");
        if (!okPlain) fails++;

        // Running browser header/footer stripping
        int[] rawB = {10, 32, 120, 540, 1715, 1740};
        int[] stripped = BrotherRaster.stripRunningHeadersFooters(new long[1758], rawB, 1758);
        boolean okStrip = stripped.length == 2 && stripped[0] == 120 && stripped[1] == 540;
        System.out.println((okStrip ? "OK   " : "FAIL ") + "stripRunningHeadersFooters removes top/bottom URL lines");
        if (!okStrip) fails++;

        // Amazon Page 2/2 Return Authorization Slip: URL header only 55 px above slip (< 150 px gap!)
        long[] p2Ink = new long[1758];
        for (int y = 31; y <= 40; y++) p2Ink[y] = 280;     // "Online Return Center https://..."
        for (int y = 95; y <= 460; y++) p2Ink[y] = 420;    // RMA barcode + item description slip
        for (int y = 1720; y <= 1738; y++) p2Ink[y] = 160; // "2 of 2   12/6/26"
        long[] p2Clean = BrotherRaster.clearRunningHeadersFooters(p2Ink);
        int[] p2Blocks = BrotherRaster.computeBlocks(p2Clean, 150);
        boolean okP2 = p2Blocks.length == 2 && p2Blocks[0] == 95 && p2Blocks[1] == 460
                && BrotherRaster.shouldRotateToFill(920, 460 - 95 + 1, 1200, 1822);
        System.out.println((okP2 ? "OK   " : "FAIL ")
                + "Page 2/2 Return Authorization Slip strips URL/footer & auto-rotates to portrait");
        if (!okP2) fails++;

        // Same Page 2/2 test at 300-DPI Letter scale (2550x3300, 105 px URL gap < 150 px!)
        long[] p2Dpi = new long[3300];
        for (int y = 60; y <= 92; y++) p2Dpi[y] = 600;
        for (int y = 197; y <= 920; y++) p2Dpi[y] = 950;
        for (int y = 3210; y <= 3245; y++) p2Dpi[y] = 350;
        int[] p2DpiBlocks = BrotherRaster.computeBlocks(
                BrotherRaster.clearRunningHeadersFooters(p2Dpi), 150);
        boolean okP2Dpi = p2DpiBlocks.length == 2 && p2DpiBlocks[0] == 197 && p2DpiBlocks[1] == 920;
        System.out.println((okP2Dpi ? "OK   " : "FAIL ")
                + "300-DPI Letter Page 2/2 strips close URL header (105 px gap < 150 px)");
        if (!okP2Dpi) fails++;

        // Verify Page 1 orphaned heading (no barcode) & solidSheet instructions return null trailing slip
        boolean okNoTrailing = BrotherRaster.findTrailingBarcodeSlip(toLum(sheet), pw, ph, 1203) == null
                && BrotherRaster.findTrailingBarcodeSlip(toLum(solidSheet), 1000, 1400, 620) == null;
        System.out.println((okNoTrailing ? "OK   " : "FAIL ")
                + "findTrailingBarcodeSlip returns null when only plain text sits below label");
        if (!okNoTrailing) fails++;

        // 1-Page Combined Amazon Return Sheet: dashed UPS Mailing Label + scissors cut-line + RMA barcode slip
        BufferedImage combined = new BufferedImage(1088, 1758, BufferedImage.TYPE_INT_RGB);
        Graphics2D gc = combined.createGraphics();
        gc.setColor(Color.WHITE);
        gc.fillRect(0, 0, 1088, 1758);
        gc.setColor(Color.BLACK);
        gc.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{8f, 7f}, 0f));
        gc.drawRect(64, 240, 959, 669);
        gc.setStroke(new BasicStroke(3f));
        for (int y = 290; y < 860; y += 12) gc.fillRect(580, y, 140, 5);
        gc.setFont(new Font("SansSerif", Font.BOLD, 24));
        gc.drawString("SHIP TO: AMAZON RETURNS", 100, 600);
        // Horizontal dotted scissors cut-line at y=980
        gc.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{4f, 6f}, 0f));
        gc.drawLine(60, 980, 1020, 980);
        // Return Authorization Slip with vertical-bar 1D RMA barcode at y=1060..1360
        gc.setStroke(new BasicStroke(1f));
        gc.drawString("Return Authorization Slip", 80, 1075);
        for (int x = 140; x < 740; x += 10) {
            int bw = ((x / 10) % 3 == 0) ? 5 : 3;
            gc.fillRect(x, 1110, bw, 110);
        }
        gc.drawString("RMA ID: D09847261  Qty: 1  USB-C Hub", 80, 1300);
        gc.drawString("1 of 1", 20, 1730);
        gc.dispose();

        int[] combLum = toLum(combined);
        List<int[]> combFramed = BrotherRaster.detectFramedLabels(combLum, 1088, 1758);
        int[] combSlip = combFramed.isEmpty() ? null
                : BrotherRaster.findTrailingBarcodeSlip(combLum, 1088, 1758, combFramed.get(0)[3]);
        boolean okCombined = combFramed.size() == 1
                && combSlip != null && combSlip[1] >= 1020 && combSlip[3] <= 1360
                && BrotherRaster.shouldRotateToFill(
                        combSlip[2] - combSlip[0] + 1, combSlip[3] - combSlip[1] + 1, 1200, 1822);
        System.out.println((okCombined ? "OK   " : "FAIL ")
                + "1-page combined Amazon sheet extracts Label 1 + Label 2 RMA slip ("
                + java.util.Arrays.toString(combSlip) + ")");
        if (!okCombined) fails++;

        // Third-party website: Portrait 4x6 gray/dotted border label (42% page width) on 8.5x11 Letter
        BufferedImage portrait4x6 = new BufferedImage(1000, 1300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g4 = portrait4x6.createGraphics();
        g4.setColor(Color.WHITE);
        g4.fillRect(0, 0, 1000, 1300);
        g4.setColor(new Color(0x88, 0x88, 0x88));
        g4.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{3f, 7f}, 0f));
        g4.drawRect(80, 100, 420, 630);
        g4.setColor(Color.BLACK);
        g4.setFont(new Font("SansSerif", Font.BOLD, 24));
        g4.drawString("PIRATE SHIP / USPS", 110, 180);
        for (int x = 110; x < 470; x += 8) g4.fillRect(x, 520, 3, 140);
        g4.drawString("Order receipt & packing slip on right side", 540, 200);
        g4.dispose();
        List<int[]> p4Boxes = BrotherRaster.detectFramedLabels(toLum(portrait4x6), 1000, 1300);
        boolean okPortrait4x6 = p4Boxes.size() == 1
                && Math.abs(p4Boxes.get(0)[0] - 80) <= 6
                && Math.abs(p4Boxes.get(0)[2] - 500) <= 6
                && !BrotherRaster.shouldRotateToFill(
                        p4Boxes.get(0)[2] - p4Boxes.get(0)[0] + 1,
                        p4Boxes.get(0)[3] - p4Boxes.get(0)[1] + 1, 1200, 1822);
        System.out.println((okPortrait4x6 ? "OK   " : "FAIL ")
                + "Portrait 4x6 gray/dotted label (42% width) extracted & stays upright portrait");
        if (!okPortrait4x6) fails++;

        // Third-party website: Landscape 11x8.5 side-by-side 2-up framed 4x6 labels (Left -> Right order)
        BufferedImage twoUpLand = new BufferedImage(1300, 1000, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = twoUpLand.createGraphics();
        g2.setColor(Color.WHITE);
        g2.fillRect(0, 0, 1300, 1000);
        g2.setColor(Color.BLACK);
        g2.setStroke(new BasicStroke(3f));
        g2.drawRect(80, 140, 470, 700);
        g2.drawRect(740, 140, 470, 700);
        for (int x = 120; x < 510; x += 9) g2.fillRect(x, 600, 4, 150);
        for (int x = 780; x < 1170; x += 9) g2.fillRect(x, 600, 4, 150);
        g2.dispose();
        List<int[]> landBoxes = BrotherRaster.detectFramedLabels(toLum(twoUpLand), 1300, 1000);
        boolean okTwoUpLand = landBoxes.size() == 2
                && landBoxes.get(0)[0] < landBoxes.get(1)[0]
                && Math.abs(landBoxes.get(0)[0] - 80) <= 6
                && Math.abs(landBoxes.get(1)[0] - 740) <= 6;
        System.out.println((okTwoUpLand ? "OK   " : "FAIL ")
                + "Landscape 11x8.5 side-by-side 2-up framed labels extracted Left->Right");
        if (!okTwoUpLand) fails++;

        // Borderless half-sheet: shipping label + scissors tear-line + plain-text instructions (< 150 px gap)
        BufferedImage borderless = new BufferedImage(1000, 1400, BufferedImage.TYPE_INT_RGB);
        Graphics2D gb = borderless.createGraphics();
        gb.setColor(Color.WHITE);
        gb.fillRect(0, 0, 1000, 1400);
        gb.setColor(Color.BLACK);
        gb.setFont(new Font("SansSerif", Font.BOLD, 30));
        gb.drawString("USPS PRIORITY MAIL", 100, 140);
        gb.fillRect(80, 180, 840, 8);
        gb.setFont(new Font("SansSerif", Font.PLAIN, 26));
        gb.drawString("SHIP TO: JOHN DOE, 123 MAIN ST", 100, 250);
        gb.drawString("SEATTLE WA 98101", 100, 295);
        for (int x = 120; x < 860; x += 10) gb.fillRect(x, 340, 4, 180);
        // Isolated dashed tear-line at y=600 (only 80 px below barcode and 70 px above instructions!)
        gb.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                10f, new float[]{8f, 8f}, 0f));
        gb.drawLine(60, 600, 940, 600);
        gb.setFont(new Font("SansSerif", Font.PLAIN, 24));
        gb.drawString("Online Label Record — Fold along dashed line and keep for records.", 80, 690);
        gb.drawString("Do not affix this bottom half to your package.", 80, 740);
        gb.dispose();
        int[] blLum = toLum(borderless);
        int[] blCuts = BrotherRaster.findIsolatedHorizontalCutLines(blLum, 1000, 1400);
        long[] blRowInk = new long[1400];
        for (int y = 0; y < 1400; y++) {
            long c = 0;
            for (int x = 0; x < 1000; x++) if (blLum[y * 1000 + x] < 200) c++;
            blRowInk[y] = c >= 5 ? c : 0;
        }
        for (int c = 0; 2 * c + 1 < blCuts.length; c++) {
            for (int y = blCuts[2 * c]; y <= blCuts[2 * c + 1]; y++) blRowInk[y] = 0;
        }
        int[] blBlocks = BrotherRaster.splitBlocksAtCuts(
                BrotherRaster.computeBlocks(blRowInk, 150), blRowInk, blCuts);
        boolean okBorderless = blCuts.length == 2 && blBlocks.length == 4
                && BrotherRaster.hasBarcode1D(blLum, 1000, 1400, 0, blBlocks[0], 999, blBlocks[1])
                && !BrotherRaster.hasBarcode1D(blLum, 1000, 1400, 0, blBlocks[2], 999, blBlocks[3]);
        System.out.println((okBorderless ? "OK   " : "FAIL ")
                + "Borderless half-sheet splits at dashed tear-line & isolates barcode label from instructions");
        if (!okBorderless) fails++;

        System.out.println(fails == 0 ? "TestBlocks: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
