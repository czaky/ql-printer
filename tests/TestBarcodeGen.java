import org.qlprint.BrotherRaster;
import org.qlprint.QlBarcodeGen;

/** Verifies pure-Java ISO QR Code (Versions 1..16 ECC M) & Code-128B generator. */
public class TestBarcodeGen {
    private static int fails = 0;

    private static void check(String name, boolean cond) {
        if (cond) {
            System.out.println("OK   " + name);
        } else {
            System.out.println("FAIL " + name);
            fails++;
        }
    }

    public static void main(String[] args) {
        // 1. Short URL -> Version 2..3 QR
        String url = "https://github.com/czaky/ql-printer";
        QlBarcodeGen.Matrix2D mUrl = QlBarcodeGen.encodeQr(url);
        check("QR short URL size valid (" + mUrl.size + "x" + mUrl.size + ")",
                mUrl.size >= 21 && mUrl.size <= 37 && (mUrl.size - 17) % 4 == 0);
        int[] dims = new int[2];
        int[] lumUrl = QlBarcodeGen.renderMatrixLuminance(mUrl, 6, 20, dims);
        check("QR URL detected by BrotherRaster.hasMatrixCode2D",
                BrotherRaster.hasMatrixCode2D(lumUrl, dims[0], dims[1], 0, 0, dims[0] - 1, dims[1] - 1));
        float asp = BrotherRaster.estimateGeometricAspectFix(lumUrl, dims[0], dims[1]);
        check("QR URL has undistorted 1.00 aspect ratio (" + asp + ")",
                Math.abs(asp - 1.0f) < 0.05f);

        // 2. Wi-Fi & UTF-8 multi-line payload
        String wifi = "WIFI:T:WPA;S:Office-5G;P:S3cr3t-Pass!;H:false;;";
        QlBarcodeGen.Matrix2D mWifi = QlBarcodeGen.encodeQr(wifi);
        int[] lumWifi = QlBarcodeGen.renderMatrixLuminance(mWifi, 6, 20, dims);
        check("QR Wi-Fi detected by BrotherRaster.hasMatrixCode2D",
                BrotherRaster.hasMatrixCode2D(lumWifi, dims[0], dims[1], 0, 0, dims[0] - 1, dims[1] - 1));

        // 3. Long 320-byte payload (exercises V13+ with version info bits & multi-block RS interleaving)
        StringBuilder longSb = new StringBuilder();
        for (int i = 0; i < 16; i++) longSb.append("QL-PRINTER-ITEM-00").append(i).append(';');
        QlBarcodeGen.Matrix2D mLong = QlBarcodeGen.encodeQr(longSb.toString());
        check("QR 320-byte payload selects V13+ (" + mLong.size + "x" + mLong.size + ")",
                mLong.size >= 65 && mLong.size <= 81);
        int[] lumLong = QlBarcodeGen.renderMatrixLuminance(mLong, 4, 40, dims);
        check("QR 320-byte payload detected by BrotherRaster.hasMatrixCode2D",
                BrotherRaster.hasMatrixCode2D(lumLong, dims[0], dims[1], 0, 0, dims[0] - 1, dims[1] - 1));

        // 4. Code-128B encoder & 1D barcode detector check
        boolean[] bars = QlBarcodeGen.encodeCode128B("PKG-2026-98412");
        check("Code-128B width == (14+2)*11 + 13 = 189 modules (got " + bars.length + ")",
                bars.length == (14 + 2) * 11 + 13);
        int[] lum1d = QlBarcodeGen.renderCode128Luminance(bars, 3, 120, 10, dims);
        check("Code-128B detected by BrotherRaster.hasBarcode1D",
                BrotherRaster.hasBarcode1D(lum1d, dims[0], dims[1], 0, 0, dims[0] - 1, dims[1] - 1));

        // 5. Payload heuristic
        check("looksLikeQrPayload true for https:// and WIFI:",
                QlBarcodeGen.looksLikeQrPayload("https://example.com")
                        && QlBarcodeGen.looksLikeQrPayload("WIFI:T:WPA;S:Net;;")
                        && !QlBarcodeGen.looksLikeQrPayload("Box #4 - Winter Coats"));

        System.out.println(fails == 0 ? "TestBarcodeGen: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
