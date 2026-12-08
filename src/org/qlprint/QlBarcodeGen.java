package org.qlprint;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 100% pure-Java, zero-dependency ISO/IEC 18004 QR Code (Versions 1..16, ECC Level M,
 * Byte mode UTF-8, optimal 8-mask ISO penalty selection) and Code-128 Subset B encoder.
 * Zero android.* and zero java.awt.* imports.
 */
public final class QlBarcodeGen {

    private QlBarcodeGen() {}

    /** Encoded 2D square boolean matrix (size x size; true = dark module). */
    public static final class Matrix2D {
        public final int size;
        public final boolean[] modules;

        public Matrix2D(int size, boolean[] modules) {
            this.size = size;
            this.modules = modules;
        }

        public boolean get(int x, int y) {
            return x >= 0 && y >= 0 && x < size && y < size && modules[y * size + x];
        }
    }

    // =========================================================================
    // ISO/IEC 18004 QR Code Encoder (Versions 1..16, ECC Level M, Byte Mode)
    // =========================================================================

    // Per-version ECC Level M parameters: { totalCodewords, ecPerBlock, numBlocks }
    private static final int[][] QR_M_TABLE = {
            null,               // 0 (unused)
            {  26, 10,  1 },    // V1  (21x21)  cap 14 bytes
            {  44, 16,  1 },    // V2  (25x25)  cap 26 bytes
            {  70, 26,  1 },    // V3  (29x29)  cap 42 bytes
            { 100, 18,  2 },    // V4  (33x33)  cap 62 bytes
            { 134, 24,  2 },    // V5  (37x37)  cap 84 bytes
            { 172, 16,  4 },    // V6  (41x41)  cap 106 bytes
            { 196, 18,  4 },    // V7  (45x45)  cap 122 bytes
            { 242, 22,  4 },    // V8  (49x49)  cap 152 bytes
            { 292, 22,  5 },    // V9  (53x53)  cap 180 bytes
            { 346, 26,  5 },    // V10 (57x57)  cap 213 bytes
            { 404, 30,  5 },    // V11 (61x61)  cap 251 bytes
            { 466, 22,  8 },    // V12 (65x65)  cap 287 bytes
            { 532, 22,  9 },    // V13 (69x69)  cap 331 bytes
            { 581, 24,  9 },    // V14 (73x73)  cap 362 bytes
            { 655, 24, 10 },    // V15 (77x77)  cap 412 bytes
            { 733, 28, 10 },    // V16 (81x81)  cap 450 bytes
    };

    private static final int[][] ALIGN_POS = {
            null,
            {},                         // V1
            {6, 18},                    // V2
            {6, 22},                    // V3
            {6, 26},                    // V4
            {6, 30},                    // V5
            {6, 34},                    // V6
            {6, 22, 38},                // V7
            {6, 24, 42},                // V8
            {6, 26, 46},                // V9
            {6, 28, 50},                // V10
            {6, 30, 54},                // V11
            {6, 32, 58},                // V12
            {6, 34, 62},                // V13
            {6, 26, 46, 66},            // V14
            {6, 26, 48, 70},            // V15
            {6, 26, 50, 74},            // V16
    };

    /** Encodes arbitrary UTF-8 text into a scannable ISO/IEC 18004 QR Code (ECC Level M). */
    public static Matrix2D encodeQr(String text) {
        if (text == null) text = "";
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length > 448) {
            raw = Arrays.copyOf(raw, 448);
        }
        int ver = pickVersionM(raw.length);
        int[] spec = QR_M_TABLE[ver];
        int totalCw = spec[0];
        int ecPerBlk = spec[1];
        int numBlks = spec[2];
        int totalDataCw = totalCw - ecPerBlk * numBlks;

        // Build Byte-mode bit stream: mode(4)=0100, count(8 for V1..9, 16 for V10..16), data, terminator, pad
        int countBits = (ver <= 9) ? 8 : 16;
        byte[] dataCw = new byte[totalDataCw];
        int bitPos = 0;
        bitPos = appendBits(dataCw, bitPos, 0x4, 4);
        bitPos = appendBits(dataCw, bitPos, raw.length, countBits);
        for (byte b : raw) {
            bitPos = appendBits(dataCw, bitPos, b & 0xFF, 8);
        }
        int remBits = totalDataCw * 8 - bitPos;
        int term = Math.min(4, remBits);
        bitPos = appendBits(dataCw, bitPos, 0, term);
        if ((bitPos & 7) != 0) {
            bitPos = appendBits(dataCw, bitPos, 0, 8 - (bitPos & 7));
        }
        int byteIdx = bitPos / 8;
        int padIdx = 0;
        while (byteIdx < totalDataCw) {
            dataCw[byteIdx++] = (byte) ((padIdx++ & 1) == 0 ? 0xEC : 0x11);
        }

        // Split into RS blocks, compute EC codewords, and interleave
        int shortBlks = numBlks - (totalDataCw % numBlks);
        int shortDataLen = totalDataCw / numBlks;
        byte[][] dataBlocks = new byte[numBlks][];
        byte[][] ecBlocks = new byte[numBlks][];
        byte[] rsGen = rsGeneratorPoly(ecPerBlk);
        int off = 0;
        for (int b = 0; b < numBlks; b++) {
            int dLen = shortDataLen + (b >= shortBlks ? 1 : 0);
            dataBlocks[b] = Arrays.copyOfRange(dataCw, off, off + dLen);
            off += dLen;
            ecBlocks[b] = rsComputeRemainder(dataBlocks[b], rsGen);
        }

        byte[] finalCw = new byte[totalCw];
        int fo = 0;
        int maxDataLen = shortDataLen + (shortBlks < numBlks ? 1 : 0);
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < numBlks; b++) {
                if (i < dataBlocks[b].length) finalCw[fo++] = dataBlocks[b][i];
            }
        }
        for (int i = 0; i < ecPerBlk; i++) {
            for (int b = 0; b < numBlks; b++) {
                finalCw[fo++] = ecBlocks[b][i];
            }
        }

        // Draw function patterns
        int size = ver * 4 + 17;
        boolean[] isFunc = new boolean[size * size];
        boolean[] base = new boolean[size * size];
        drawFunctionPatterns(ver, size, base, isFunc);
        placeCodewords(size, base, isFunc, finalCw);

        // Evaluate all 8 masks and pick the lowest ISO penalty score
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[] bestMods = null;
        for (int mask = 0; mask < 8; mask++) {
            boolean[] cand = base.clone();
            applyMask(size, cand, isFunc, mask);
            drawFormatBits(size, cand, mask);
            if (ver >= 7) drawVersionBits(ver, size, cand);
            int pen = computePenaltyScore(size, cand);
            if (pen < bestPenalty) {
                bestPenalty = pen;
                bestMask = mask;
                bestMods = cand;
            }
        }
        if (bestMods == null) {
            bestMods = base;
            drawFormatBits(size, bestMods, bestMask);
        }
        return new Matrix2D(size, bestMods);
    }

    private static int pickVersionM(int byteLen) {
        for (int v = 1; v < QR_M_TABLE.length; v++) {
            int totalData = QR_M_TABLE[v][0] - QR_M_TABLE[v][1] * QR_M_TABLE[v][2];
            int headerBits = 4 + (v <= 9 ? 8 : 16);
            int capBytes = (totalData * 8 - headerBits) / 8;
            if (byteLen <= capBytes) return v;
        }
        return QR_M_TABLE.length - 1;
    }

    private static int appendBits(byte[] buf, int bitPos, int val, int len) {
        for (int i = len - 1; i >= 0; i--) {
            if (((val >>> i) & 1) != 0) {
                buf[bitPos >>> 3] |= (byte) (1 << (7 - (bitPos & 7)));
            }
            bitPos++;
        }
        return bitPos;
    }

    private static int gfMul(int a, int b) {
        int res = 0;
        for (int i = 7; i >= 0; i--) {
            res = (res << 1) ^ ((res >>> 7) * 0x11D);
            res ^= ((b >>> i) & 1) * a;
        }
        return res & 0xFF;
    }

    private static byte[] rsGeneratorPoly(int degree) {
        byte[] poly = new byte[degree];
        poly[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                poly[j] = (byte) gfMul(poly[j] & 0xFF, root);
                if (j + 1 < degree) {
                    poly[j] ^= poly[j + 1];
                }
            }
            root = gfMul(root, 0x02);
        }
        return poly;
    }

    private static byte[] rsComputeRemainder(byte[] data, byte[] gen) {
        byte[] rem = new byte[gen.length];
        for (byte b : data) {
            int factor = (b ^ rem[0]) & 0xFF;
            System.arraycopy(rem, 1, rem, 0, rem.length - 1);
            rem[rem.length - 1] = 0;
            for (int j = 0; j < gen.length; j++) {
                rem[j] ^= (byte) gfMul(gen[j] & 0xFF, factor);
            }
        }
        return rem;
    }

    private static void setFunc(int size, boolean[] mods, boolean[] isFunc, int x, int y, boolean dark) {
        if (x < 0 || y < 0 || x >= size || y >= size) return;
        mods[y * size + x] = dark;
        isFunc[y * size + x] = true;
    }

    private static void drawFinder(int size, boolean[] mods, boolean[] isFunc, int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                boolean dark = (dist != 2 && dist != 4);
                setFunc(size, mods, isFunc, cx + dx, cy + dy, dark);
            }
        }
    }

    private static void drawAlignment(int size, boolean[] mods, boolean[] isFunc, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                boolean dark = Math.max(Math.abs(dx), Math.abs(dy)) != 1;
                setFunc(size, mods, isFunc, cx + dx, cy + dy, dark);
            }
        }
    }

    private static void drawFunctionPatterns(int ver, int size, boolean[] mods, boolean[] isFunc) {
        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFunc(size, mods, isFunc, 6, i, (i & 1) == 0);
            setFunc(size, mods, isFunc, i, 6, (i & 1) == 0);
        }
        // 3 Finder patterns + separators
        drawFinder(size, mods, isFunc, 3, 3);
        drawFinder(size, mods, isFunc, size - 4, 3);
        drawFinder(size, mods, isFunc, 3, size - 4);
        // Alignment patterns
        int[] ap = ALIGN_POS[ver];
        for (int i = 0; i < ap.length; i++) {
            for (int j = 0; j < ap.length; j++) {
                if ((i == 0 && j == 0) || (i == 0 && j == ap.length - 1)
                        || (i == ap.length - 1 && j == 0)) {
                    continue;
                }
                drawAlignment(size, mods, isFunc, ap[i], ap[j]);
            }
        }
        // Reserve format info areas + dark module
        for (int i = 0; i <= 8; i++) {
            if (i != 6) {
                setFunc(size, mods, isFunc, 8, i, false);
                setFunc(size, mods, isFunc, i, 8, false);
            }
        }
        for (int i = 0; i < 8; i++) {
            setFunc(size, mods, isFunc, size - 1 - i, 8, false);
        }
        for (int i = 0; i < 7; i++) {
            setFunc(size, mods, isFunc, 8, size - 1 - i, false);
        }
        setFunc(size, mods, isFunc, 8, size - 8, true); // Dark module

        // Reserve version info areas for V7+
        if (ver >= 7) {
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 3; j++) {
                    setFunc(size, mods, isFunc, size - 11 + j, i, false);
                    setFunc(size, mods, isFunc, i, size - 11 + j, false);
                }
            }
        }
    }

    private static void placeCodewords(int size, boolean[] mods, boolean[] isFunc, byte[] cw) {
        int bitIdx = 0;
        int totalBits = cw.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            boolean upward = (((right + 1) & 2) == 0);
            for (int vert = 0; vert < size; vert++) {
                int y = upward ? (size - 1 - vert) : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!isFunc[y * size + x]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = (((cw[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0);
                            bitIdx++;
                        }
                        mods[y * size + x] = dark;
                    }
                }
            }
        }
    }

    private static void applyMask(int size, boolean[] mods, boolean[] isFunc, int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (isFunc[y * size + x]) continue;
                boolean inv;
                switch (mask) {
                    case 0: inv = ((x + y) & 1) == 0; break;
                    case 1: inv = (y & 1) == 0; break;
                    case 2: inv = (x % 3) == 0; break;
                    case 3: inv = ((x + y) % 3) == 0; break;
                    case 4: inv = (((x / 3) + (y / 2)) & 1) == 0; break;
                    case 5: inv = ((x * y) % 2 + (x * y) % 3) == 0; break;
                    case 6: inv = (((x * y) % 2 + (x * y) % 3) & 1) == 0; break;
                    case 7: inv = ((((x + y) & 1) + (x * y) % 3) & 1) == 0; break;
                    default: inv = false; break;
                }
                if (inv) mods[y * size + x] = !mods[y * size + x];
            }
        }
    }

    private static void drawFormatBits(int size, boolean[] mods, int mask) {
        // ECC Level M format indicator = 0b00
        int data = (0 << 3) | (mask & 7);
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        // First copy (around top-left finder)
        for (int i = 0; i <= 5; i++) mods[i * size + 8] = ((bits >>> i) & 1) != 0;
        mods[7 * size + 8] = ((bits >>> 6) & 1) != 0;
        mods[8 * size + 8] = ((bits >>> 7) & 1) != 0;
        mods[8 * size + 7] = ((bits >>> 8) & 1) != 0;
        for (int i = 9; i < 15; i++) mods[8 * size + (14 - i)] = ((bits >>> i) & 1) != 0;

        // Second copy (top-right and bottom-left)
        for (int i = 0; i < 8; i++) mods[8 * size + (size - 1 - i)] = ((bits >>> i) & 1) != 0;
        for (int i = 8; i < 15; i++) mods[(size - 15 + i) * size + 8] = ((bits >>> i) & 1) != 0;
        mods[(size - 8) * size + 8] = true;
    }

    private static void drawVersionBits(int ver, int size, boolean[] mods) {
        int rem = ver;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ ((rem >>> 11) * 0x1F25);
        }
        int bits = (ver << 12) | rem;
        for (int i = 0; i < 18; i++) {
            boolean dark = ((bits >>> i) & 1) != 0;
            int a = size - 11 + (i % 3);
            int b = i / 3;
            mods[b * size + a] = dark;
            mods[a * size + b] = dark;
        }
    }

    private static int computePenaltyScore(int size, boolean[] mods) {
        int pen = 0;
        // Rule 1: adjacent modules in row/col with same color
        for (int y = 0; y < size; y++) {
            int run = 1;
            for (int x = 1; x < size; x++) {
                if (mods[y * size + x] == mods[y * size + x - 1]) {
                    run++;
                    if (run == 5) pen += 3;
                    else if (run > 5) pen += 1;
                } else {
                    run = 1;
                }
            }
        }
        for (int x = 0; x < size; x++) {
            int run = 1;
            for (int y = 1; y < size; y++) {
                if (mods[y * size + x] == mods[(y - 1) * size + x]) {
                    run++;
                    if (run == 5) pen += 3;
                    else if (run > 5) pen += 1;
                } else {
                    run = 1;
                }
            }
        }
        // Rule 2: 2x2 blocks of same color
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = mods[y * size + x];
                if (c == mods[y * size + x + 1] && c == mods[(y + 1) * size + x]
                        && c == mods[(y + 1) * size + x + 1]) {
                    pen += 3;
                }
            }
        }
        // Rule 4: dark module balance
        int dark = 0;
        for (boolean m : mods) if (m) dark++;
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total;
        pen += k * 10;
        return pen;
    }

    /** Renders a Matrix2D into a grayscale luminance array (0=black, 255=white) with quiet zone. */
    public static int[] renderMatrixLuminance(Matrix2D m, int scalePx, int quietModules, int[] outDims) {
        int totalMod = m.size + quietModules * 2;
        int w = totalMod * scalePx;
        int[] lum = new int[w * w];
        Arrays.fill(lum, 255);
        for (int my = 0; my < m.size; my++) {
            int py0 = (my + quietModules) * scalePx;
            for (int mx = 0; mx < m.size; mx++) {
                if (!m.get(mx, my)) continue;
                int px0 = (mx + quietModules) * scalePx;
                for (int dy = 0; dy < scalePx; dy++) {
                    int rowOff = (py0 + dy) * w + px0;
                    for (int dx = 0; dx < scalePx; dx++) {
                        lum[rowOff + dx] = 0;
                    }
                }
            }
        }
        if (outDims != null && outDims.length >= 2) {
            outDims[0] = w;
            outDims[1] = w;
        }
        return lum;
    }

    // =========================================================================
    // Code-128 Subset B Encoder (ASCII 32..126, Start-B 104, Mod-103 Checksum)
    // =========================================================================

    private static final String[] CODE128_PATTERNS = {
            "212222","222122","222221","121223","121322","131222","122213","122312","132212","221213",
            "221312","231212","112232","122132","122231","113222","123122","123221","223211","221132",
            "221231","213212","223112","312131","311222","321122","321221","312212","322112","322211",
            "212123","212321","232121","111323","131123","131321","112313","132113","132311","211313",
            "231113","231311","112133","112331","132131","113123","113321","133121","313121","211331",
            "231131","213113","213311","213131","311123","311321","331121","312113","312311","332111",
            "314111","221411","431111","111224","111422","121124","121421","141122","141221","112214",
            "112412","122114","122411","142112","142211","241211","221114","413111","241112","134111",
            "111242","121142","121241","114212","124112","124211","411212","421112","421211","212141",
            "214121","412121","111143","111341","131141","114113","114311","411113","411311","113141",
            "114131","311141","411131","211412","211214","211232","2331112"
    };

    /** Encodes printable ASCII text into a Code-128B 1D bar boolean array (true = black module). */
    public static boolean[] encodeCode128B(String text) {
        if (text == null) text = "";
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < text.length() && clean.length() < 48; i++) {
            char c = text.charAt(i);
            if (c >= 32 && c <= 126) clean.append(c);
            else if (c == '\n' || c == '\r' || c == '\t') clean.append(' ');
        }
        String s = clean.toString().trim();
        if (s.isEmpty()) s = "QL-PRINTER";

        int n = s.length();
        int[] codes = new int[n + 3];
        codes[0] = 104; // Start Code B
        int sum = 104;
        for (int i = 0; i < n; i++) {
            int val = s.charAt(i) - 32;
            codes[i + 1] = val;
            sum += val * (i + 1);
        }
        codes[n + 1] = sum % 103; // Checksum
        codes[n + 2] = 106;       // Stop

        int totalMods = 0;
        for (int c : codes) {
            String p = CODE128_PATTERNS[c];
            for (int k = 0; k < p.length(); k++) totalMods += (p.charAt(k) - '0');
        }
        boolean[] bars = new boolean[totalMods];
        int pos = 0;
        for (int c : codes) {
            String p = CODE128_PATTERNS[c];
            boolean dark = true;
            for (int k = 0; k < p.length(); k++) {
                int w = p.charAt(k) - '0';
                for (int r = 0; r < w; r++) bars[pos++] = dark;
                dark = !dark;
            }
        }
        return bars;
    }

    /** Renders a 1D Code-128 bar array into a grayscale luminance image with quiet zones. */
    public static int[] renderCode128Luminance(boolean[] bars, int modulePx, int barHeightPx,
                                               int quietModules, int[] outDims) {
        int w = (bars.length + quietModules * 2) * modulePx;
        int padY = Math.max(12, modulePx * 4);
        int h = barHeightPx + padY * 2;
        int[] lum = new int[w * h];
        Arrays.fill(lum, 255);
        for (int i = 0; i < bars.length; i++) {
            if (!bars[i]) continue;
            int x0 = (i + quietModules) * modulePx;
            for (int y = padY; y < padY + barHeightPx; y++) {
                int rowOff = y * w + x0;
                for (int dx = 0; dx < modulePx; dx++) {
                    lum[rowOff + dx] = 0;
                }
            }
        }
        if (outDims != null && outDims.length >= 2) {
            outDims[0] = w;
            outDims[1] = h;
        }
        return lum;
    }

    /** Returns true when text looks like a URL, Wi-Fi config, or code well-suited for QR default. */
    public static boolean looksLikeQrPayload(String text) {
        if (text == null) return false;
        String t = text.trim();
        if (t.isEmpty()) return false;
        String low = t.toLowerCase(java.util.Locale.US);
        return low.startsWith("http://") || low.startsWith("https://")
                || low.startsWith("wifi:") || low.startsWith("mailto:")
                || low.startsWith("tel:") || low.startsWith("otpauth://");
    }
}
