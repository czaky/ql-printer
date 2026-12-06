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

        System.out.println(fails == 0 ? "TestBlocks: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
