package org.qlprint;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.qlprint.BrotherRaster.*;

/** Pure-Java Brother QL hardware specs, media geometry, measurement formatting, and ESC/P raster framing. */
public final class QlProtocol {
    private QlProtocol() {}

    /**
     * Model parameters:
     * [0] bytes per raster line, [1] right device offset (dots),
     * [2] invalidate bytes, [3] mode-switch command, [4] expanded mode, [5] auto-cut.
     */
    public static int[] modelParams(String model) {
        if (model == null) model = "";
        switch (model) {
            case "QL-500":
                return new int[]{90, 0, 200, 0, 0, 0}; // QL-500 has no cutter
            case "QL-550":
            case "QL-560":
            case "QL-570":
            case "QL-700":
                return new int[]{90, 0, 200, 0, 1, 1};
            case "QL-600":
                return new int[]{90, 0, 200, 1, 1, 0}; // Manual tear bar (no auto-cutter)
            case "QL-580N":
            case "QL-650TD":
            case "QL-710W":
            case "QL-720NW":
                return new int[]{90, 0, 200, 1, 1, 1};
            case "QL-800":
            case "QL-810W":
            case "QL-820NWB":
                return new int[]{90, 0, 400, 1, 1, 1};
            case "QL-1050":
            case "QL-1060N":
            case "QL-1100":
            case "QL-1110NWB":
            case "QL-1115NWB":
                return new int[]{162, 44, 200, 1, 1, 1};
            default:
                if (model.startsWith("QL-10") || model.startsWith("QL-11")) {
                    return new int[]{162, 44, 200, 1, 1, 1};
                }
                if (model.startsWith("QL-8")) {
                    return new int[]{90, 0, 400, 1, 1, 1};
                }
                return new int[]{90, 0, 200, 1, 1, 1};
        }
    }

    /** Hardware minimum continuous-roll length in 300-dpi dots for the given QL model. */
    public static int modelMinRows(String model) {
        if (model == null) return 301;
        switch (model) {
            case "QL-570":
            case "QL-580N":
            case "QL-600":
            case "QL-700":
            case "QL-710W":
            case "QL-720NW":
            case "QL-800":
            case "QL-810W":
            case "QL-820NWB":
                return 150;
            case "QL-500":
            case "QL-550":
            case "QL-560":
            case "QL-650TD":
            case "QL-1050":
            case "QL-1060N":
                return 295;
            default:
                return 301;
        }
    }

    /** Hardware maximum continuous-roll length in 300-dpi dots (3 m on 102mm models, 1 m on 62mm models). */
    public static int modelMaxRows(String model) {
        return modelParams(model)[0] == 162 ? 35433 : 11811;
    }

    /** Maximum supported physical media width in mm (104 mm on wide models, 62 mm on narrow models). */
    public static int maxMediaWidthMm(String model) {
        return modelParams(model)[0] == 162 ? 104 : 62;
    }

    /** Returns true if the selected roll or die-cut media physically fits the given Brother QL model. */
    public static boolean isMediaCompatibleWithModel(String model, boolean dieCut,
                                                     DieCutSpec spec, int rollMm) {
        int maxW = maxMediaWidthMm(model);
        int widthMm = dieCut ? (spec != null ? spec.tapeMm : 62) : rollMm;
        return widthMm <= maxW;
    }

    /** Returns true for Brother QL models that support DK-22251 2-color (Black/Red) 62 mm tape. */
    public static boolean supportsTwoColor(String model) {
        if (model == null) return false;
        return "QL-800".equals(model) || "QL-810W".equals(model) || "QL-820NWB".equals(model);
    }

    /** Converts raster rows (@300 dpi) to millimeters (for error messages). */
    public static String dotsToMm(int dots) {
        return String.format(Locale.US, "%.1f", dots / 300.0 * 25.4);
    }

    /** Physical die-cut width & length in mm from spec ID (e.g. "103x164" -> {103, 164}). */
    public static int[] dieCutDimsMm(DieCutSpec spec) {
        if (spec == null) return new int[]{62, 100};
        if (spec.id != null) {
            int x = spec.id.indexOf('x');
            if (x > 0 && x + 1 < spec.id.length()) {
                try {
                    return new int[]{
                            Integer.parseInt(spec.id.substring(0, x)),
                            Integer.parseInt(spec.id.substring(x + 1))
                    };
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new int[]{spec.tapeMm == 104 ? 103 : spec.tapeMm, spec.lenMm};
    }

    /** Physical cut paper length in mm for a continuous roll (includes 35-dot top + bottom feed margins). */
    public static float continuousPaperLengthMm(int rasterRows) {
        return (Math.max(1, rasterRows) + 70) * 25.4f / 300.0f;
    }

    /** Formats millimeters as inches (e.g. 62 -> "2.4", 76.2 -> "3", 12 -> "0.47", 102 -> "4"). */
    public static String formatInches(double mm) {
        double in = Math.max(0.0, mm) / 25.4;
        String s;
        if (in < 0.995) {
            s = String.format(Locale.US, "%.2f", in);
            if (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        } else {
            s = String.format(Locale.US, "%.1f", in);
        }
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    /** Formats millimeters cleanly (whole number when >= 10 or near-integer, else 1 decimal). */
    public static String formatMetric(double mm) {
        long r = Math.round(mm);
        if (mm >= 10.0 || Math.abs(mm - r) < 0.05) return String.valueOf(r);
        return String.format(Locale.US, "%.1f", mm);
    }

    /** Formats a single dimension in metric (mm) or imperial (inches, optionally with mm in parentheses). */
    public static String formatMeasure(double mm, boolean imperial, boolean dualMetric) {
        if (!imperial) return formatMetric(mm) + " mm";
        String in = formatInches(mm) + "\"";
        return dualMetric ? (in + " (" + formatMetric(mm) + " mm)") : in;
    }

    /** Formats width x height in metric (mm) or imperial (inches, optionally with mm in parentheses). */
    public static String formatAreaMeasure(double wMm, double hMm, boolean imperial, boolean dualMetric) {
        if (!imperial) return formatMetric(wMm) + "\u00d7" + formatMetric(hMm) + " mm";
        String in = formatInches(wMm) + "\"\u00d7" + formatInches(hMm) + "\"";
        return dualMetric
                ? (in + " (" + formatMetric(wMm) + "\u00d7" + formatMetric(hMm) + " mm)")
                : in;
    }

    /** Compact ruler axis label, with or without unit suffix (e.g. "2.4\"" / "62mm" vs "4.2" / "106"). */
    public static String formatAxisLabel(double mm, boolean imperial, boolean withUnit) {
        String num = imperial ? formatInches(mm) : formatMetric(mm);
        if (!withUnit) return num;
        return imperial ? (num + "\"") : (num + "mm");
    }

    /** Roll parameters: [0] width mm, [1] printable dots @300 dpi, [2] right offset. */
    public static int[] rollParams(int mm) {
        switch (mm) {
            case 12:  return new int[]{12, 106, 29};
            case 29:  return new int[]{29, 306, 6};
            case 38:  return new int[]{38, 413, 12};
            case 50:  return new int[]{50, 554, 12};
            case 54:  return new int[]{54, 590, 0};
            case 102: return new int[]{102, 1164, 12};
            case 103:
            case 104: return new int[]{104, 1200, 12};
            case 62:
            default:
                return new int[]{62, 696, 12};
        }
    }

    /** Finds a die-cut format by ID (fallback: 62x100). */
    public static DieCutSpec lookupDieCut(String id) {
        if (id != null) {
            for (DieCutSpec s : DIE_CUTS) {
                if (s.id.equals(id)) return s;
            }
        }
        for (DieCutSpec s : DIE_CUTS) {
            if (s.id.equals("62x100")) return s;
        }
        return DIE_CUTS[0];
    }

    // ------------------------------------------------------------------ //
    // Sensor status request & response parsing
    // ------------------------------------------------------------------ //

    /** Maps a continuous-roll width reported by the printer sensor to a supported roll size, or -1. */
    public static int matchRollWidth(int sensorWidthMm) {
        switch (sensorWidthMm) {
            case 12:
            case 29:
            case 38:
            case 50:
            case 54:
            case 62:
            case 102:
            case 103:
                return sensorWidthMm;
            case 104:
                return 103;
            default:
                return -1;
        }
    }

    /**
     * Matches a sensor-reported die-cut width/length (mm) to a known {@link DieCutSpec}.
     * Checks exact matches first, then allows +/- 1 mm tolerance (e.g. 102x152 vs 102x153).
     */
    public static DieCutSpec matchDieCut(int widthMm, int lengthMm) {
        if (widthMm <= 0 || lengthMm <= 0) return null;
        for (DieCutSpec s : DIE_CUTS) {
            if (s.tapeMm == widthMm && s.lenMm == lengthMm) return s;
        }
        DieCutSpec best = null;
        int bestDist = Integer.MAX_VALUE;
        for (DieCutSpec s : DIE_CUTS) {
            int dw = Math.abs(s.tapeMm - widthMm);
            int dl = Math.abs(s.lenMm - lengthMm);
            if (dw <= 1 && dl <= 1) {
                int dist = dw + dl;
                if (dist < bestDist) {
                    bestDist = dist;
                    best = s;
                }
            }
        }
        return best;
    }

    /** Matches a die-cut width/length in either orientation (e.g. 51x102 -> 102x51). */
    public static DieCutSpec matchDieCutAnyOrder(int aMm, int bMm) {
        DieCutSpec spec = matchDieCut(aMm, bMm);
        return (spec != null || aMm == bMm) ? spec : matchDieCut(bMm, aMm);
    }

    /** Matches a supported Brother QL model name inside a descriptive string (longest match first). */
    public static String matchModel(String text) {
        if (text == null || text.isEmpty()) return null;
        String upper = text.toUpperCase(Locale.US);
        String best = null;
        for (String m : MODELS) {
            if (upper.contains(m.toUpperCase(Locale.US))) {
                if (best == null || m.length() > best.length()) best = m;
            }
        }
        return best;
    }

    /** Resolves device width, printable pixels, right margin, and fixed rows in one place. */
    public static TargetGeometry resolveGeometry(String model, boolean dieCut,
                                                 DieCutSpec spec, int rollMm) {
        int[] mp = modelParams(model);
        int devicePx = mp[0] * 8;
        int[] roll = rollParams(rollMm);
        DieCutSpec effSpec = dieCut ? (spec != null ? spec : lookupDieCut(null)) : null;
        int printablePx = dieCut ? effSpec.printablePx : roll[1];
        int rightMargin = dieCut ? effSpec.rightMargin(mp[1]) : (roll[2] + mp[1]);
        printablePx = Math.min(printablePx, Math.max(8, devicePx - rightMargin));
        int fixedRows = dieCut ? effSpec.rows : 0;
        return new TargetGeometry(devicePx, printablePx, rightMargin, fixedRows,
                dieCut, rollMm, effSpec);
    }

    /** Returns {scaleX, scaleY} in post-rotation label coordinates for a fixed-size target. */
    public static float[] computeFixedFitScales(float wDim, float hDim,
                                                int printablePx, int targetRows, int fitMode) {
        float sx = printablePx / Math.max(1f, wDim);
        float sy = targetRows / Math.max(1f, hDim);
        switch (fitMode) {
            case FIT_WIDTH:
                return new float[]{sx, sx};
            case FIT_HEIGHT:
                return new float[]{sy, sy};
            case FIT_STRETCH:
                return new float[]{sx, sy};
            case FIT_BOTH:
            default:
                float m = Math.min(sx, sy);
                return new float[]{m, m};
        }
    }

    /** Returns the shrunk percentage (1..64) when wide content is heavily shrunk on a narrow roll, or 0. */
    public static int computeShrinkPercent(float contentW, float contentH, float scale,
                                           int rollMm, boolean dieCut) {
        if (!dieCut && rollMm <= 62 && Math.min(contentW, contentH) >= 900f && scale < 0.65f) {
            return Math.max(1, Math.round(scale * 100f));
        }
        return 0;
    }

    /** Warns when wide content (e.g. 4x6 shipping label) is heavily shrunk onto a narrow roll. */
    public static String checkShrinkWarning(float contentW, float contentH, float scale,
                                            int rollMm, boolean dieCut) {
        int pct = computeShrinkPercent(contentW, contentH, scale, rollMm, dieCut);
        if (pct > 0) {
            return "Scaled to " + pct + "% on " + rollMm
                    + " mm roll \u2014 small barcodes may be hard to scan";
        }
        return null;
    }

    /**
     * Generates the complete print data stream for a list of pages.
     * QL series upper protocol limit: 35433 raster rows (approx. 3 m).
     */
    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, boolean cut, boolean hq) {
        return encode(pages, rows, model, rollMm, cut, hq, Integer.MAX_VALUE);
    }

    /**
     * Same as {@link #encode(List, int[], String, int, boolean, boolean)}, but with a
     * hard length cap: if ANY page exceeds {@code maxRows}, an exception is thrown
     * and NO data is sent to the printer (failsafe against runaway printing).
     *
     * @param maxRows maximum allowed raster rows per label
     *                (e.g. configured limit; protocol max: 35433)
     */
    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, boolean cut, boolean hq, int maxRows) {
        return encode(pages, rows, model, rollMm, cut ? CUT_EACH : CUT_NONE, hq, maxRows);
    }

    /** Encodes continuous-roll pages with explicit cut mode ({@link #CUT_EACH}, {@link #CUT_END}, {@link #CUT_NONE}). */
    public static byte[] encode(List<byte[]> pages, int[] rows, String model,
                                int rollMm, int cutMode, boolean hq, int maxRows) {
        return encodeCore(pages, null, rows, model, 0x0A, rollParams(rollMm)[0], 0,
                35, cutMode, hq, maxRows);
    }

    /**
     * Generates print data for DK die-cut labels. The size is fixed:
     * all pages must have exactly {@code spec.rows} raster rows
     * (content must be fitted beforehand via {@code Rasterizer.renderFixed}).
     *
     * @param spec selected die-cut label format (e.g. 62x100)
     */
    public static byte[] encodeDieCut(List<byte[]> pages, int[] rows, String model,
                                      DieCutSpec spec, boolean cut, boolean hq) {
        return encodeDieCut(pages, rows, model, spec, cut ? CUT_EACH : CUT_NONE, hq);
    }

    /** Encodes die-cut pages with explicit cut mode ({@link #CUT_EACH}, {@link #CUT_END}, {@link #CUT_NONE}). */
    public static byte[] encodeDieCut(List<byte[]> pages, int[] rows, String model,
                                      DieCutSpec spec, int cutMode, boolean hq) {
        if (spec == null) throw new IllegalArgumentException("No die-cut format selected");
        if (rows != null) {
            for (int r : rows) {
                if (r != spec.rows) {
                    throw new IllegalArgumentException("Die-cut label " + spec.id
                            + " requires exactly " + spec.rows + " rows, got: " + r);
                }
            }
        }
        return encodeCore(pages, null, rows, model, 0x0B, spec.tapeMm, spec.lenMm,
                spec.feedMargin, cutMode, hq, spec.rows);
    }

    /**
     * Encodes 2-color (Black + Red) continuous 62 mm (DK-22251) pages for QL-800/810W/820NWB.
     * Sets ESC i K bit 0 (0x01) and transmits 0x77 0x01 (black) + 0x77 0x02 (red) raster rows.
     */
    public static byte[] encodeTwoColor(List<byte[]> blackPages, List<byte[]> redPages,
                                        int[] rows, String model, int cutMode,
                                        boolean hq, int maxRows) {
        if (!supportsTwoColor(model)) {
            throw new IllegalArgumentException("Model " + model + " does not support 2-color DK-22251 tape");
        }
        if (blackPages == null || redPages == null || blackPages.size() != redPages.size()) {
            throw new IllegalArgumentException("Invalid 2-color page lists");
        }
        return encodeCore(blackPages, redPages, rows, model, 0x0A, 62, 0,
                35, cutMode, hq, maxRows);
    }

    /**
     * Core encoder. mediaType: 0x0A = continuous roll (mLengthMm = 0),
     * 0x0B = die-cut label (mLengthMm = label length in mm).
     * feedMargin: feed margin in dots (continuous: 35, die-cut: 0).
     * When {@code redPages != null}, encodes 2-color DK-22251 raster lines (0x77 0x01 / 0x77 0x02).
     */
    private static byte[] encodeCore(List<byte[]> pages, List<byte[]> redPages, int[] rows,
                                     String model, int mediaType, int mWidthMm, int mLengthMm,
                                     int feedMargin, int cutMode, boolean hq, int maxRows) {
        if (pages == null || pages.isEmpty()) {
            throw new IllegalArgumentException("No pages provided");
        }
        if (rows == null || rows.length != pages.size()) {
            throw new IllegalArgumentException("rows length does not match pages");
        }
        for (int r : rows) {
            if (r < 1) {
                throw new IllegalArgumentException("Invalid row count: " + r);
            }
            if (r > maxRows) {
                throw new IllegalArgumentException(
                        "Label length (" + dotsToMm(r) + " mm) exceeds limit ("
                                + dotsToMm(maxRows) + " mm) – print aborted");
            }
        }
        int[] mp = modelParams(model);
        int bpr = mp[0], nInv = mp[2];
        boolean modeSetting = mp[3] == 1, expanded = mp[4] == 1, cutting = mp[5] == 1;
        boolean twoColor = redPages != null;
        int n = pages.size();

        ByteArrayOutputStream o = new ByteArrayOutputStream(96 * 200 * n + 256);

        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01); // Raster mode
        }
        for (int i = 0; i < nInv; i++) o.write(0);                    // Clear buffer
        o.write(0x1b); o.write('@');                                   // Initialize
        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01);
        }

        byte[] emptyRow = twoColor ? new byte[bpr] : null;
        for (int p = 0; p < n; p++) {
            byte[] raw = pages.get(p);
            int r = rows[p];
            if (raw == null || raw.length < r * bpr) {
                throw new IllegalArgumentException("Page " + (p + 1) + ": raster data too short");
            }
            byte[] redRaw = twoColor ? redPages.get(p) : null;
            if (twoColor && redRaw != null && redRaw.length < r * bpr) {
                throw new IllegalArgumentException("Page " + (p + 1) + ": red raster data too short");
            }

            o.write(0x1b); o.write('i'); o.write('S');                 // Request status

            int flags = 0x80 | 0x02 | 0x04 | 0x08 | (hq ? 0x40 : 0);
            o.write(0x1b); o.write('i'); o.write('z');                 // Media + quality
            o.write(flags);
            o.write(mediaType);                                        // 0x0A continuous / 0x0B die-cut
            o.write(mWidthMm);                                         // Media width in mm
            o.write(mLengthMm);                                        // 0 = variable, else fixed length
            o.write(r & 0xff);                                         // Row count (LE)
            o.write((r >> 8) & 0xff);
            o.write((r >> 16) & 0xff);
            o.write((r >>> 24) & 0xff);
            o.write(0);                                                // Flag 0 (same as brother_ql)
            o.write(0);

            if (cutting) {
                if (cutMode == CUT_EACH) {
                    o.write(0x1b); o.write('i'); o.write('M'); o.write(0x40); // Auto-cut on
                    o.write(0x1b); o.write('i'); o.write('A'); o.write(0x01); // Cut every page
                } else if (cutMode == CUT_END) {
                    if (expanded) {
                        o.write(0x1b); o.write('i'); o.write('M'); o.write(0x40);
                        o.write(0x1b); o.write('i'); o.write('A'); o.write(Math.min(99, n));
                    } else if (p == n - 1) {
                        o.write(0x1b); o.write('i'); o.write('M'); o.write(0x40);
                        o.write(0x1b); o.write('i'); o.write('A'); o.write(0x01);
                    }
                }
            }
            if (expanded) {
                o.write(0x1b); o.write('i'); o.write('K');
                boolean cutEndBit = (cutMode == CUT_EACH) || (cutMode == CUT_END && p == n - 1);
                o.write((cutEndBit ? 0x08 : 0x00) | (twoColor ? 0x01 : 0x00));
            }
            o.write(0x1b); o.write('i'); o.write('d');                 // Feed margin
            o.write(feedMargin & 0xff); o.write((feedMargin >> 8) & 0xff); // Continuous: 35, die-cut: 0

            if (twoColor) {
                for (int rowIdx = 0; rowIdx < r; rowIdx++) {
                    int off = rowIdx * bpr;
                    o.write(0x77); o.write(0x01); o.write(bpr);        // Black raster line
                    o.write(raw, off, bpr);
                    o.write(0x77); o.write(0x02); o.write(bpr);        // Red raster line
                    o.write(redRaw != null ? redRaw : emptyRow, redRaw != null ? off : 0, bpr);
                }
            } else {
                for (int rowIdx = 0; rowIdx < r; rowIdx++) {
                    int off = rowIdx * bpr;
                    o.write('g'); o.write(0x00); o.write(bpr);         // Raster line
                    o.write(raw, off, bpr);
                }
            }

            o.write(0x1a);                                             // Print page (same as brother_ql)
        }
        return o.toByteArray();
    }

    // ------------------------------------------------------------------ //
    // Multi-transport (Wi-Fi + Classic Bluetooth) deduplication & priority
    // ------------------------------------------------------------------ //

    private static final Pattern BT_MODEL_PREFIX_RE =
            Pattern.compile("(?i)^(?:brother\\s+)?ql[-\\s_]*\\d{3,4}[a-z]*[-\\s_]*");

    /** Normalizes a printer serial, mDNS hostname (BRW...), or BT name (QL-1110NWB1234) into an uppercase token. */
    public static String normalizeSerialToken(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        int dot = s.indexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        s = BT_MODEL_PREFIX_RE.matcher(s).replaceFirst("");
        if ((s.startsWith("BRW") || s.startsWith("BRN") || s.startsWith("brw") || s.startsWith("brn"))
                && s.length() >= 9) {
            s = s.substring(3);
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
                sb.append(Character.toUpperCase(c));
            }
        }
        String out = sb.toString();
        return out.length() >= 4 ? out : "";
    }

    private static String normalizeModelKey(String model) {
        if (model == null) return "";
        String matched = BrotherRaster.matchModel(model);
        if (matched != null) return matched.toUpperCase(Locale.US);
        return model.trim().toUpperCase(Locale.US);
    }

    private static String bestSerialToken(String serial, String host, String btName) {
        String s = normalizeSerialToken(serial);
        if (!s.isEmpty()) return s;
        String b = normalizeSerialToken(btName);
        if (!b.isEmpty()) return b;
        return normalizeSerialToken(host);
    }

    /**
     * Returns true when two printer records (e.g. Wi-Fi mDNS and Classic Bluetooth) represent the
     * same physical Brother QL printer and should be merged into a single deduplicated entry.
     */
    public static boolean isSamePhysicalPrinter(String modelA, String serialA, String hostA,
                                                String btNameA, String ipA, String btAddrA,
                                                String modelB, String serialB, String hostB,
                                                String btNameB, String ipB, String btAddrB) {
        String aIp = ipA != null ? ipA.trim() : "";
        String bIp = ipB != null ? ipB.trim() : "";
        if (!aIp.isEmpty() && aIp.equals(bIp)) return true;

        String aBt = btAddrA != null ? btAddrA.trim() : "";
        String bBt = btAddrB != null ? btAddrB.trim() : "";
        if (!aBt.isEmpty() && aBt.equalsIgnoreCase(bBt)) return true;

        String mA = normalizeModelKey(modelA);
        String mB = normalizeModelKey(modelB);
        if (!mA.isEmpty() && !mB.isEmpty() && !mA.equals(mB)) return false;

        String tA = bestSerialToken(serialA, hostA, btNameA);
        String tB = bestSerialToken(serialB, hostB, btNameB);
        if (!tA.isEmpty() && !tB.isEmpty()) {
            if (tA.equals(tB)) return true;
            String shorter = tA.length() <= tB.length() ? tA : tB;
            String longer = tA.length() <= tB.length() ? tB : tA;
            if (shorter.length() >= 4 && longer.endsWith(shorter)) return true;
            return false;
        }

        if (!aIp.isEmpty() && !bIp.isEmpty() && !aIp.equals(bIp)) return false;
        if (!aBt.isEmpty() && !bBt.isEmpty() && !aBt.equalsIgnoreCase(bBt)) return false;

        boolean aWifiOnly = !aIp.isEmpty() && aBt.isEmpty();
        boolean bWifiOnly = !bIp.isEmpty() && bBt.isEmpty();
        boolean aBtOnly = aIp.isEmpty() && !aBt.isEmpty();
        boolean bBtOnly = bIp.isEmpty() && !bBt.isEmpty();
        return !mA.isEmpty() && mA.equals(mB) && ((aWifiOnly && bBtOnly) || (aBtOnly && bWifiOnly));
    }

    /** Picks the best verified live transport in strict priority order: Wi-Fi > Bluetooth > None. */
    public static int pickBestVerifiedTransport(boolean wifiVerifiedOk, boolean btVerifiedOk) {
        if (wifiVerifiedOk) return TRANSPORT_WIFI;
        if (btVerifiedOk) return TRANSPORT_BT;
        return TRANSPORT_NONE;
    }

    /** Human-readable transport label for telemetry/status display. */
    public static String transportLabel(int transport) {
        if (transport == TRANSPORT_WIFI) return "Wi-Fi";
        if (transport == TRANSPORT_BT) return "Bluetooth";
        return "Offline";
    }

    /**
     * Evaluates the live state of a print job that was already delivered into the printer's
     * hardware buffer and paused on a recoverable fault (e.g. Feed error, Cover open, End of media).
     */
    public static int evaluateBufferedPrintRecovery(boolean reachable, boolean hasFault,
                                                    boolean isPrinting, long printingElapsedMs,
                                                    int idleClearPolls) {
        if (!reachable) return BrotherRaster.RECOVERY_CANCELLED_OR_LOST;
        if (hasFault) return BrotherRaster.RECOVERY_KEEP_WAITING;
        if (isPrinting) {
            return printingElapsedMs >= 2000L
                    ? BrotherRaster.RECOVERY_PRINT_COMPLETED_OK
                    : BrotherRaster.RECOVERY_PRINT_COMMENCED;
        }
        if (printingElapsedMs >= 0L) return BrotherRaster.RECOVERY_PRINT_COMPLETED_OK;
        if (idleClearPolls >= 4) return BrotherRaster.RECOVERY_CANCELLED_OR_LOST;
        return BrotherRaster.RECOVERY_KEEP_WAITING;
    }
}
