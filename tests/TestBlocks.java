import org.qlprint.BrotherRaster;
import java.nio.file.*;

/** Auto-crop content block detection on synthetic row-ink profile. */
public class TestBlocks {
    public static void main(String[] a) throws Exception {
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
        // Edge cases
        long[] empty = new long[100];
        long[] one = new long[100];
        for (int i = 10; i < 60; i++) one[i] = 7;
        int[] none = BrotherRaster.computeBlocks(empty, 150);
        boolean ok2 = none.length == 0
                && BrotherRaster.densestBlock(empty, none) == -1
                && BrotherRaster.computeBlocks(one, 150).length == 2;
        System.out.println((ok2 ? "OK   " : "FAIL ") + "Edge cases (empty / single block)");
        System.out.println(ok && ok2 ? "TestBlocks: ALL PASSED" : "TestBlocks: FAILED");
        if (!(ok && ok2)) System.exit(1);
    }
}
