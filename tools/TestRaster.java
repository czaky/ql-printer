import org.qlprint.BrotherRaster;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * JVM test harness: reads pre-packed raster rows (from the Python reference)
 * and encodes a Brother QL print stream for byte-for-byte comparison.
 *
 * Usage: java -cp tools:build/classes TestRaster <rawfile> <rows> <pages> <output>
 */
public class TestRaster {
    public static void main(String[] args) throws Exception {
        byte[] raw = Files.readAllBytes(Paths.get(args[0]));
        int rows = Integer.parseInt(args[1]);
        int copies = Integer.parseInt(args[2]);
        List<byte[]> pages = new ArrayList<>();
        int[] rowsArr = new int[copies];
        for (int i = 0; i < copies; i++) {
            pages.add(raw);
            rowsArr[i] = rows;
        }
        byte[] out = BrotherRaster.encode(pages, rowsArr, "QL-1110NWB", 62, true, true);
        Files.write(Paths.get(args[3]), out);
        System.out.println("rows=" + rows + " pages=" + copies + " bytes=" + out.length);
    }
}
