package org.qlprint;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Generates print data streams in Brother Raster format (ESC/P) for QL label printers.
 *
 * Protocol logic is ported from brother_ql (GPLv3, github.com/pklaus/brother_ql)
 * and thoroughly tested against it. This class is intentionally pure Java
 * (no Android dependencies) so it can be tested on the JVM against the reference.
 */
public final class BrotherRaster {

    private BrotherRaster() {
    }

    /** Supported printer models (for the settings UI). */
    public static final String[] MODELS = {
            "QL-500", "QL-550", "QL-560", "QL-570", "QL-580N", "QL-650TD",
            "QL-700", "QL-710W", "QL-720NW", "QL-800", "QL-810W", "QL-820NWB",
            "QL-1050", "QL-1060N", "QL-1100", "QL-1110NWB", "QL-1115NWB"
    };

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
                return new int[]{90, 0, 200, 0, 0, 1};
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
                return new int[]{162, 44, 200, 1, 1, 1};
        }
    }

    /**
     * Chooses the page orientation that fills the printable area best:
     * rotates only when rotation increases the achievable scale factor.
     * (Continuous rolls are portrait -> landscape documents are rotated;
     * wide die-cut labels such as 102x51 stay landscape.)
     */
    public static boolean shouldRotateToFill(float pageW, float pageH,
                                             float areaW, float areaH) {
        if (pageW <= 0 || pageH <= 0 || areaW <= 0 || areaH <= 0) return false;
        float asIs = Math.min(areaW / pageW, areaH / pageH);
        float rotated = Math.min(areaW / pageH, areaH / pageW);
        return rotated > asIs;
    }

    /**
     * Detects content blocks from the per-row ink profile. A gap larger than
     * {@code gapPx} pixels ends the current block.
     *
     * @return [start0, end0, start1, end1, ...]
     */
    public static int[] computeBlocks(long[] rowInk, int gapPx) {
        java.util.ArrayList<int[]> blocks = new java.util.ArrayList<>();
        int h = rowInk.length;
        int start = -1;
        int gap = 0;
        for (int y = 0; y < h; y++) {
            if (rowInk[y] > 0) {
                if (start < 0) start = y;
                gap = 0;
            } else if (start >= 0) {
                if (++gap > gapPx) {
                    blocks.add(new int[]{start, y - gap});
                    start = -1;
                    gap = 0;
                }
            }
        }
        if (start >= 0) blocks.add(new int[]{start, h - 1});
        int[] out = new int[blocks.size() * 2];
        for (int i = 0; i < blocks.size(); i++) {
            out[2 * i] = blocks.get(i)[0];
            out[2 * i + 1] = blocks.get(i)[1];
        }
        return out;
    }

    /** Index of the densest block (highest total ink), or -1 if none. */
    public static int densestBlock(long[] rowInk, int[] blocks) {
        int best = -1;
        long bestInk = -1;
        for (int i = 0; 2 * i + 1 < blocks.length; i++) {
            long ink = 0;
            for (int y = blocks[2 * i]; y <= blocks[2 * i + 1]; y++) ink += rowInk[y];
            if (ink > bestInk) {
                bestInk = ink;
                best = i;
            }
        }
        return best;
    }

    /**
     * Returns all content blocks that represent substantial labels (height >= {@code minHeightPx}
     * and total ink >= {@code minInkRatio} of the densest block), in top-to-bottom order.
     * Used to split multi-label A4/Letter sheets (e.g. 2-up shipping or FBA labels).
     */
    public static int[] significantBlocks(long[] rowInk, int[] blocks,
                                          int minHeightPx, double minInkRatio) {
        if (rowInk == null || blocks == null || blocks.length < 2) return new int[0];
        int count = blocks.length / 2;
        long[] inks = new long[count];
        long maxInk = 0;
        for (int i = 0; i < count; i++) {
            int y0 = Math.max(0, blocks[2 * i]);
            int y1 = Math.min(rowInk.length - 1, blocks[2 * i + 1]);
            long sum = 0;
            for (int y = y0; y <= y1; y++) sum += rowInk[y];
            inks[i] = sum;
            if (sum > maxInk) maxInk = sum;
        }
        if (maxInk <= 0) return new int[0];
        double threshold = maxInk * minInkRatio;
        java.util.ArrayList<Integer> kept = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            int y0 = blocks[2 * i];
            int y1 = blocks[2 * i + 1];
            int h = y1 - y0 + 1;
            if (h >= minHeightPx && inks[i] >= threshold) {
                kept.add(y0);
                kept.add(y1);
            }
        }
        int[] out = new int[kept.size()];
        for (int i = 0; i < kept.size(); i++) out[i] = kept.get(i);
        return out;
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

    // ------------------------------------------------------------------ //
    // Die-cut labels. Values match brother_ql (DK catalog).
    // ------------------------------------------------------------------ //

    /** A DK die-cut label specification. */
    public static final class DieCutSpec {
        public final String id;          // Display ID, e.g. "62x100"
        public final int tapeMm;         // Media width (ESC i z, byte mwidth)
        public final int lenMm;          // Label length (ESC i z, byte mlength)
        public final int printablePx;    // Printable width @300 dpi
        public final int rows;           // Printable raster rows @300 dpi
        public final int rightOffset;    // Right offset (dots)

        DieCutSpec(String id, int tapeMm, int lenMm, int printablePx, int rows, int rightOffset) {
            this.id = id;
            this.tapeMm = tapeMm;
            this.lenMm = lenMm;
            this.printablePx = printablePx;
            this.rows = rows;
            this.rightOffset = rightOffset;
        }

        /** Total right margin including the printer model's hardware offset. */
        public int rightMargin(int modelOffset) {
            return rightOffset + modelOffset;
        }
    }

    /** DK die-cut label formats. */
    public static final DieCutSpec[] DIE_CUTS = {
            new DieCutSpec("17x54",   17,  54,  165,  566,  0),
            new DieCutSpec("17x87",   17,  87,  165,  956,  0),
            new DieCutSpec("23x23",   23,  23,  202,  202, 42),
            new DieCutSpec("29x42",   29,  42,  306,  425,  6),
            new DieCutSpec("29x90",   29,  90,  306,  991,  6),
            new DieCutSpec("38x90",   38,  90,  413,  991, 12),
            new DieCutSpec("39x48",   39,  48,  425,  495,  6),
            new DieCutSpec("52x29",   52,  29,  578,  271,  0),
            new DieCutSpec("60x86",   60,  87,  672,  954, 18),
            new DieCutSpec("62x29",   62,  29,  696,  271, 12),
            new DieCutSpec("62x100",  62, 100,  696, 1109, 12),
            new DieCutSpec("102x51", 102,  51, 1164,  526, 12),
            new DieCutSpec("102x152", 102, 153, 1164, 1660, 12),
            new DieCutSpec("103x164", 104, 164, 1200, 1822, 12),
            new DieCutSpec("24x24",   24,  24,  236,  236, 42),
            new DieCutSpec("58x58",   58,  58,  618,  618, 51),
    };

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

    /**
     * Builds a complete ESC i S status request packet for the given printer model,
     * including buffer-clear (invalidate) bytes, ESC @ initialize, and raster mode selection.
     */
    public static byte[] statusRequestPacket(String model) {
        int[] mp = modelParams(model);
        int nInv = mp[2];
        boolean modeSetting = mp[3] == 1;
        ByteArrayOutputStream o = new ByteArrayOutputStream(nInv + 16);
        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01);
        }
        for (int i = 0; i < nInv; i++) o.write(0);
        o.write(0x1b); o.write('@');
        if (modeSetting) {
            o.write(0x1b); o.write('i'); o.write('a'); o.write(0x01);
        }
        o.write(0x1b); o.write('i'); o.write('S');
        return o.toByteArray();
    }

    /** Validates the 32-byte Brother QL status header (0x80, 0x20, 'B'). */
    public static boolean isValidStatus(byte[] st) {
        return st != null && st.length >= 32
                && (st[0] & 0xff) == 0x80
                && (st[1] & 0xff) == 0x20
                && (st[2] & 0xff) == 0x42;
    }

    /** Decodes Error Information 1 (byte 8) and 2 (byte 9) from a valid status packet, or null. */
    public static String statusErrors(byte[] st) {
        if (!isValidStatus(st)) return null;
        int e1 = st[8] & 0xff;
        int e2 = st[9] & 0xff;
        StringBuilder sb = new StringBuilder();
        if ((e1 & 0x01) != 0) appendErr(sb, "No media loaded");
        if ((e1 & 0x02) != 0) appendErr(sb, "End of media");
        if ((e1 & 0x04) != 0) appendErr(sb, "Tape cutter jam");
        if ((e1 & 0x10) != 0) appendErr(sb, "Printer busy");
        if ((e1 & 0x20) != 0) appendErr(sb, "Printer turned off");
        if ((e1 & 0x80) != 0) appendErr(sb, "Fan error");

        if ((e2 & 0x01) != 0) appendErr(sb, "Wrong media loaded (replace media)");
        if ((e2 & 0x02) != 0) appendErr(sb, "Buffer full");
        if ((e2 & 0x04) != 0) appendErr(sb, "Communication error");
        if ((e2 & 0x10) != 0) appendErr(sb, "Cover open");
        if ((e2 & 0x40) != 0) appendErr(sb, "Media cannot be fed");
        if ((e2 & 0x80) != 0) appendErr(sb, "System error");
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void appendErr(StringBuilder sb, String msg) {
        if (sb.length() > 0) sb.append(", ");
        sb.append(msg);
    }

    /** Parsed media, model, error, and diagnostic telemetry from printer sensors (IPP / HTTP / TCP-9100). */
    public static final class DetectedMedia {
        public final int mediaType;         // 0x00 none, 0x0A continuous, 0x0B die-cut
        public final boolean dieCut;
        public final int widthMm;
        public final int lengthMm;
        public final int rollMm;            // matched roll width or -1
        public final DieCutSpec dieCutSpec; // matched die-cut spec or null
        public final String error;          // decoded error text or null
        public final String model;          // detected printer model or null
        public final String source;         // "IPP", "HTTP", or "TCP-9100"
        public final int printerState;      // 3=idle, 4=printing, 5=stopped, 0=unknown
        public final String stateReasons;   // raw IPP reasons or HTTP device status
        public final int queuedJobs;        // queued job count or -1
        public final Boolean acceptingJobs; // null if unknown
        public final int upTimeSec;         // printer uptime in seconds or -1
        public final String firmware;       // firmware version string or null
        public final String uuid;           // normalized UUID or null
        public final long latencyMs;        // query round-trip ms or -1
        public final boolean twoColor;      // true if DK-22251 62mm Black/Red roll detected

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    0, null, -1, null, -1, null, null, -1L, false);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs) {
            this(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec, error, model, source,
                    printerState, stateReasons, queuedJobs, acceptingJobs, upTimeSec,
                    firmware, uuid, latencyMs, false);
        }

        DetectedMedia(int mediaType, boolean dieCut, int widthMm, int lengthMm,
                      int rollMm, DieCutSpec dieCutSpec, String error,
                      String model, String source, int printerState, String stateReasons,
                      int queuedJobs, Boolean acceptingJobs, int upTimeSec,
                      String firmware, String uuid, long latencyMs, boolean twoColor) {
            this.mediaType = mediaType;
            this.dieCut = dieCut;
            this.widthMm = widthMm;
            this.lengthMm = lengthMm;
            this.rollMm = rollMm;
            this.dieCutSpec = dieCutSpec;
            this.error = error;
            this.model = model;
            this.source = source;
            this.printerState = printerState;
            this.stateReasons = stateReasons;
            this.queuedJobs = queuedJobs;
            this.acceptingJobs = acceptingJobs;
            this.upTimeSec = upTimeSec;
            this.firmware = firmware;
            this.uuid = uuid;
            this.latencyMs = latencyMs;
            this.twoColor = twoColor;
        }

        public DetectedMedia withLatency(long ms) {
            return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, dieCutSpec,
                    error, model, source, printerState, stateReasons, queuedJobs, acceptingJobs,
                    upTimeSec, firmware, uuid, ms, twoColor);
        }

        public boolean isUsable() {
            return error == null
                    && ((mediaType == 0x0A && rollMm > 0)
                    || (mediaType == 0x0B && dieCutSpec != null));
        }

        public String stateLabel() {
            if (error != null) return "ATTENTION";
            if (mediaType == 0x00) return "NO MEDIA";
            if (printerState == 4) return "PRINTING";
            if (printerState == 5) return "STOPPED";
            if (printerState == 3) return "READY (Idle)";
            return "ONLINE";
        }

        public static String formatUptime(int sec) {
            if (sec < 0) return "";
            int days = sec / 86400;
            int hours = (sec % 86400) / 3600;
            int mins = (sec % 3600) / 60;
            if (days > 0) return days + "d " + hours + "h " + mins + "m";
            if (hours > 0) return hours + "h " + mins + "m";
            return mins + "m";
        }

        public String describe() {
            if (mediaType == 0x00) {
                return error != null ? error : "No media loaded";
            }
            if (mediaType == 0x0A) {
                if (twoColor && rollMm == 62) return "62 mm Black/Red roll (DK-22251)";
                if (rollMm > 0) return rollMm + " mm continuous roll";
                return "Unsupported continuous roll (" + widthMm + " mm)";
            }
            if (mediaType == 0x0B) {
                if (dieCutSpec != null) return "Die-cut " + dieCutSpec.id + " mm";
                return "Unsupported die-cut (" + widthMm + "x" + lengthMm + " mm)";
            }
            return "Unknown media (type 0x" + Integer.toHexString(mediaType)
                    + ", " + widthMm + "x" + lengthMm + " mm)";
        }
    }

    /** Parses a 32-byte Brother QL status reply, or returns null if invalid. */
    public static DetectedMedia parseStatus(byte[] st) {
        if (!isValidStatus(st)) return null;
        int widthMm = st[10] & 0xff;
        int mediaType = st[11] & 0xff;
        int lengthMm = st[17] & 0xff;
        String err = statusErrors(st);
        boolean dieCut = mediaType == 0x0B;
        int rollMm = (mediaType == 0x0A) ? matchRollWidth(widthMm) : -1;
        DieCutSpec spec = (mediaType == 0x0B) ? matchDieCut(widthMm, lengthMm) : null;
        boolean twoColor = (mediaType == 0x0A && rollMm == 62 && (st[24] & 0xff) == 0x81);
        return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, spec, err,
                null, "TCP-9100", 0, null, -1, null, -1, null, null, -1L, twoColor);
    }

    /** Builds an IPP 1.1 Get-Printer-Attributes request for loaded media and printer state. */
    public static byte[] ippStatusRequest(String printerUri) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(256);
        o.write(0x01); o.write(0x01);           // IPP 1.1
        o.write(0x00); o.write(0x0B);           // Get-Printer-Attributes
        o.write(0x00); o.write(0x00); o.write(0x00); o.write(0x01); // request-id = 1
        o.write(0x01);                          // operation-attributes-tag
        writeIppAttr(o, 0x47, "attributes-charset", "utf-8");
        writeIppAttr(o, 0x48, "attributes-natural-language", "en");
        writeIppAttr(o, 0x45, "printer-uri", printerUri);
        String[] reqAttrs = {
                "media-ready", "media-col-ready",
                "printer-state", "printer-state-reasons", "printer-make-and-model",
                "queued-job-count", "printer-up-time",
                "printer-firmware-string-version", "printer-is-accepting-jobs",
                "printer-uuid"
        };
        for (int i = 0; i < reqAttrs.length; i++) {
            writeIppAttr(o, 0x44, i == 0 ? "requested-attributes" : "", reqAttrs[i]);
        }
        o.write(0x03);                          // end-of-attributes-tag
        return o.toByteArray();
    }

    private static void writeIppAttr(ByteArrayOutputStream o, int tag, String name, String val) {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        byte[] vb = val.getBytes(StandardCharsets.UTF_8);
        o.write(tag);
        o.write((nb.length >> 8) & 0xff); o.write(nb.length & 0xff);
        o.write(nb, 0, nb.length);
        o.write((vb.length >> 8) & 0xff); o.write(vb.length & 0xff);
        o.write(vb, 0, vb.length);
    }

    private static int beUint16(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    private static int beInt32(byte[] b, int off) {
        return ((b[off] & 0xff) << 24)
                | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8)
                | (b[off + 3] & 0xff);
    }

    /** Parses an IPP Get-Printer-Attributes response into {@link DetectedMedia}, or null if invalid. */
    public static DetectedMedia parseIppStatus(byte[] ipp) {
        if (ipp == null || ipp.length < 8) return null;
        int statusCode = beUint16(ipp, 2);
        if (statusCode >= 0x0400) return null;

        String model = null;
        String mediaReady = null;
        String ippMediaType = null;
        int xDimMm = 0;
        int yDimMm = 0;
        boolean yIsRange = false;
        boolean mediaEmpty = false;
        boolean hasAnyAttr = false;
        int printerState = 0;
        int queuedJobs = -1;
        Boolean acceptingJobs = null;
        int upTimeSec = -1;
        String firmware = null;
        String uuid = null;
        StringBuilder errSb = new StringBuilder();
        StringBuilder reasonsSb = new StringBuilder();

        int pos = 8;
        int groupTag = 0;
        String curAttr = "";
        int colDepth = 0;
        boolean inMediaColReady = false;
        String curMember = "";

        while (pos < ipp.length) {
            int tag = ipp[pos++] & 0xff;
            if (tag == 0x03) break;
            if (tag < 0x10) {
                groupTag = tag;
                curAttr = "";
                colDepth = 0;
                inMediaColReady = false;
                curMember = "";
                continue;
            }
            if (pos + 2 > ipp.length) break;
            int nlen = beUint16(ipp, pos);
            pos += 2;
            if (pos + nlen > ipp.length) break;
            String name = new String(ipp, pos, nlen, StandardCharsets.UTF_8);
            pos += nlen;
            if (!name.isEmpty()) {
                curAttr = name;
                if (colDepth == 0) curMember = "";
            }
            if (pos + 2 > ipp.length) break;
            int vlen = beUint16(ipp, pos);
            pos += 2;
            if (pos + vlen > ipp.length) break;
            int voff = pos;
            pos += vlen;

            // Ignore RFC 8011 unsupported-attributes-tag (0x05)
            if (groupTag == 0x05) continue;
            hasAnyAttr = true;

            if (tag == 0x34) { // begCollection
                colDepth++;
                if (colDepth == 1 && "media-col-ready".equals(curAttr)) {
                    inMediaColReady = true;
                    curMember = "";
                }
                continue;
            }
            if (tag == 0x37) { // endCollection
                if (colDepth == 1) {
                    inMediaColReady = false;
                    curMember = "";
                }
                if (colDepth > 0) colDepth--;
                continue;
            }
            if (tag == 0x4a) { // memberAttrName
                curMember = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                continue;
            }

            if (inMediaColReady) {
                if ("media-type".equals(curMember) && vlen > 0) {
                    ippMediaType = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                } else if ("x-dimension".equals(curMember)) {
                    if (tag == 0x21 && vlen == 4) {
                        xDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                    } else if (tag == 0x33 && vlen >= 4) {
                        xDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                    }
                } else if ("y-dimension".equals(curMember)) {
                    if (tag == 0x21 && vlen == 4) {
                        yDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                    } else if (tag == 0x33 && vlen >= 4) {
                        yDimMm = Math.round(beInt32(ipp, voff) / 100.0f);
                        yIsRange = true;
                    }
                }
                continue;
            }

            if ("printer-make-and-model".equals(curAttr) && vlen > 0) {
                String m = matchModel(new String(ipp, voff, vlen, StandardCharsets.UTF_8));
                if (m != null) model = m;
            } else if ("printer-state".equals(curAttr) && tag == 0x23 && vlen == 4) {
                printerState = beInt32(ipp, voff);
            } else if ("queued-job-count".equals(curAttr) && tag == 0x21 && vlen == 4) {
                queuedJobs = beInt32(ipp, voff);
            } else if ("printer-up-time".equals(curAttr) && tag == 0x21 && vlen == 4) {
                upTimeSec = beInt32(ipp, voff);
            } else if ("printer-is-accepting-jobs".equals(curAttr) && tag == 0x22 && vlen >= 1) {
                acceptingJobs = (ipp[voff] != 0);
            } else if ("printer-firmware-string-version".equals(curAttr) && vlen > 0) {
                firmware = new String(ipp, voff, vlen, StandardCharsets.UTF_8).trim();
            } else if ("printer-uuid".equals(curAttr) && vlen > 0) {
                String u = new String(ipp, voff, vlen, StandardCharsets.UTF_8).trim().toLowerCase(Locale.US);
                if (u.startsWith("urn:uuid:")) u = u.substring("urn:uuid:".length());
                if (!u.isEmpty()) uuid = u;
            } else if ("media-ready".equals(curAttr) && (tag == 0x44 || tag == 0x42) && vlen > 0) {
                if (mediaReady == null) {
                    mediaReady = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                }
            } else if ("printer-state-reasons".equals(curAttr) && tag == 0x44 && vlen > 0) {
                String rawReason = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
                appendErrUnique(reasonsSb, rawReason);
                String reason = rawReason.toLowerCase(Locale.US);
                if ("none".equals(reason) || reason.endsWith("-report")
                        || "paused".equals(reason)
                        || "moving-to-paused".equals(reason)
                        || "connecting-to-device".equals(reason)) {
                    continue;
                }
                if (reason.contains("media-empty") || reason.contains("media-needed")) {
                    mediaEmpty = true;
                    appendErrUnique(errSb, "No media loaded");
                } else if (reason.contains("cover-open") || reason.contains("door-open")) {
                    appendErrUnique(errSb, "Cover open");
                } else if (reason.contains("jam")) {
                    appendErrUnique(errSb, "Media / cutter jam");
                } else if (reason.contains("offline") || reason.contains("shutdown")) {
                    appendErrUnique(errSb, "Printer offline");
                }
            }
        }

        if (!hasAnyAttr) return null;
        String err = errSb.length() == 0 ? null : errSb.toString();
        String reasons = reasonsSb.length() == 0 ? null : reasonsSb.toString();

        if (mediaEmpty || (xDimMm <= 0 && (mediaReady == null || mediaReady.isEmpty()))) {
            return new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "IPP",
                    printerState, reasons, queuedJobs, acceptingJobs, upTimeSec, firmware, uuid, -1L);
        }

        boolean isContinuous = "roll".equalsIgnoreCase(ippMediaType)
                || (ippMediaType != null && ippMediaType.toLowerCase(Locale.US).contains("continuous"))
                || yIsRange
                || (mediaReady != null && mediaReady.toLowerCase(Locale.US).startsWith("roll_"));

        if (isContinuous) {
            int w = xDimMm;
            if (w <= 0 && mediaReady != null) {
                Matcher m = Pattern.compile("(\\d+)").matcher(mediaReady);
                if (m.find()) w = Integer.parseInt(m.group(1));
            }
            int rollMm = matchRollWidth(w);
            boolean twoColor = rollMm == 62 && (containsRedHint(mediaReady) || containsRedHint(ippMediaType));
            return new DetectedMedia(0x0A, false, w, 0, rollMm, null, err, model, "IPP",
                    printerState, reasons, queuedJobs, acceptingJobs, upTimeSec, firmware, uuid, -1L, twoColor);
        }

        int w = xDimMm;
        int h = yDimMm;
        if ((w <= 0 || h <= 0) && mediaReady != null) {
            Matcher m = Pattern.compile("(\\d+)\\s*[xX\u00d7]\\s*(\\d+)").matcher(mediaReady);
            if (m.find()) {
                w = Integer.parseInt(m.group(1));
                h = Integer.parseInt(m.group(2));
            }
        }
        DieCutSpec spec = matchDieCutAnyOrder(w, h);
        int outW = spec != null ? spec.tapeMm : w;
        int outH = spec != null ? spec.lenMm : h;
        return new DetectedMedia(0x0B, true, outW, outH, -1, spec, err, model, "IPP",
                printerState, reasons, queuedJobs, acceptingJobs, upTimeSec, firmware, uuid, -1L);
    }

    /** Parses the Brother embedded web server root HTML into {@link DetectedMedia}, or null. */
    public static DetectedMedia parseHttpStatus(String html) {
        if (html == null || html.isEmpty()) return null;

        String model = null;
        Matcher tm = Pattern.compile("<title[^>]*>(.*?)</title>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        if (tm.find()) {
            model = matchModel(cleanHtmlText(tm.group(1)));
        }

        StringBuilder errSb = new StringBuilder();
        boolean mediaEmpty = false;
        String mediaTypeText = null;

        Matcher dm = Pattern.compile("<dt[^>]*>(.*?)</dt>\\s*<dd[^>]*>(.*?)</dd>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(html);
        while (dm.find()) {
            String k = cleanHtmlText(dm.group(1)).toLowerCase(Locale.US);
            String v = cleanHtmlText(dm.group(2));
            String vl = v.toLowerCase(Locale.US);
            if (k.contains("device status")) {
                if (vl.contains("cover")) appendErrUnique(errSb, "Cover open");
                else if (vl.contains("jam")) appendErrUnique(errSb, "Media / cutter jam");
                else if (vl.contains("error")) appendErrUnique(errSb, "Printer error: " + v);
            } else if (k.contains("media status")) {
                if (vl.contains("empty") && !vl.contains("not empty")) {
                    mediaEmpty = true;
                    appendErrUnique(errSb, "No media loaded");
                }
            } else if (k.contains("media type")) {
                mediaTypeText = v;
            }
        }

        String err = errSb.length() == 0 ? null : errSb.toString();
        if (mediaEmpty) {
            return new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "HTTP");
        }
        if (mediaTypeText != null) {
            Matcher dc = Pattern.compile("(\\d+)\\s*mm\\s*[xX\u00d7]\\s*(\\d+)\\s*mm",
                    Pattern.CASE_INSENSITIVE).matcher(mediaTypeText);
            if (dc.find()) {
                int w = Integer.parseInt(dc.group(1));
                int h = Integer.parseInt(dc.group(2));
                DieCutSpec spec = matchDieCutAnyOrder(w, h);
                return new DetectedMedia(0x0B, true,
                        spec != null ? spec.tapeMm : w,
                        spec != null ? spec.lenMm : h,
                        -1, spec, err, model, "HTTP");
            }
            Matcher rc = Pattern.compile("(\\d+)\\s*mm", Pattern.CASE_INSENSITIVE)
                    .matcher(mediaTypeText);
            if (rc.find()) {
                int w = Integer.parseInt(rc.group(1));
                int rollMm = matchRollWidth(w);
                boolean twoColor = rollMm == 62 && containsRedHint(mediaTypeText);
                return new DetectedMedia(0x0A, false, w, 0, rollMm, null, err, model, "HTTP",
                        0, null, -1, null, -1, null, null, -1L, twoColor);
            }
        }
        return err != null ? new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "HTTP") : null;
    }

    private static String cleanHtmlText(String s) {
        return s.replaceAll("<[^>]+>", "")
                .replace("&#32;", " ")
                .replace("&nbsp;", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static void appendErrUnique(StringBuilder sb, String msg) {
        if (sb.indexOf(msg) < 0) appendErr(sb, msg);
    }

    private static boolean containsRedHint(String s) {
        if (s == null || s.isEmpty()) return false;
        String l = s.toLowerCase(Locale.US);
        return l.contains("red") || l.contains("2-color") || l.contains("two-color") || l.contains("dk-22251");
    }

    // ------------------------------------------------------------------ //
    // Cut modes, adaptive halftoning, 2-color & WYSIWYG unpack (pure Java)
    // ------------------------------------------------------------------ //

    public static final int CUT_EACH = 0;
    public static final int CUT_END = 1;
    public static final int CUT_NONE = 2;

    public static final int HALFTONE_AUTO = 0;   // Smart region B/W + photo dither
    public static final int HALFTONE_SHARP = 1;  // Crisp binary threshold everywhere
    public static final int HALFTONE_DITHER = 2; // Full photo error-diffusion everywhere

    public static final int FIT_BOTH = 0;    // Fit inside both width & height (keep aspect, no crop)
    public static final int FIT_WIDTH = 1;   // Fill width proportionally (center-crop top/bottom)
    public static final int FIT_HEIGHT = 2;  // Fill height proportionally (center-crop left/right)
    public static final int FIT_STRETCH = 3; // Stretch X & Y independently to fill 100% of width & height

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

    private static final byte TILE_BG = 0;
    private static final byte TILE_SHARP = 1;
    private static final byte TILE_PHOTO = 2;

    /**
     * Automatically stretches dim camera-photo paper backgrounds (gray paper ~150..244)
     * to pure white (255) and dark ink to pure black (0), while leaving clean digital
     * documents and continuous grayscale gradients untouched.
     */
    public static int[] autoLevelPaper(int[] lum, int w, int h) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int total = w * h;
        int[] out = new int[total];
        int[] hist = new int[256];
        int step = total > 4096 ? 2 : 1;
        long samples = 0;
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                int v = lum[row + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                hist[v]++;
                samples++;
            }
        }
        if (samples == 0) {
            System.arraycopy(lum, 0, out, 0, total);
            return out;
        }
        int p02 = percentileFromHist(hist, samples, 2);
        int p88 = percentileFromHist(hist, samples, 88);
        int p90 = percentileFromHist(hist, samples, 90);
        int p95 = percentileFromHist(hist, samples, 95);

        if (p90 >= 245) {
            // Already clean digital white: only snap near-white (>= 250) to pure 255
            for (int i = 0; i < total; i++) {
                int v = lum[i];
                if (v >= 250) out[i] = 255;
                else if (v < 0) out[i] = 0;
                else out[i] = v;
            }
            return out;
        }

        // Verify a strong paper-background mode exists (prevents false-stretching smooth gradients)
        int lo = Math.max(0, p90 - 28);
        int hi = Math.min(255, p95 + 10);
        long paperCluster = 0;
        for (int v = lo; v <= hi; v++) paperCluster += hist[v];

        if (p90 >= 150 && (p90 - p02) >= 65 && p02 <= 110 && paperCluster * 100L >= samples * 35L) {
            int whitePt = Math.max(150, p88 - 6);
            int blackPt = Math.min(45, p02 + 8);
            int span = Math.max(1, whitePt - blackPt);
            for (int i = 0; i < total; i++) {
                int v = lum[i];
                if (v <= blackPt) out[i] = 0;
                else if (v >= whitePt) out[i] = 255;
                else out[i] = ((v - blackPt) * 255) / span;
            }
            return out;
        }

        for (int i = 0; i < total; i++) {
            int v = lum[i];
            out[i] = v < 0 ? 0 : (v > 255 ? 255 : v);
        }
        return out;
    }

    private static int percentileFromHist(int[] hist, long total, int pct) {
        long target = (total * pct + 99L) / 100L;
        if (target < 1) target = 1;
        long acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= target) return i;
        }
        return 255;
    }

    private static byte[] classifyAdaptiveTiles(int[] work, int w, int h) {
        int tw = (w + 15) >> 4;
        int th = (h + 15) >> 4;
        byte[] rawClass = new byte[tw * th];
        short[] edgeCount = new short[tw * th];

        for (int ty = 0; ty < th; ty++) {
            int y0 = ty << 4;
            int y1 = Math.min(h, y0 + 16);
            for (int tx = 0; tx < tw; tx++) {
                int x0 = tx << 4;
                int x1 = Math.min(w, x0 + 16);
                int minV = 255;
                int maxV = 0;
                int nonWhite = 0;
                int mid = 0;
                int sharpEdges = 0;
                int smoothSteps = 0;

                for (int y = y0; y < y1; y++) {
                    int row = y * w;
                    int nextRow = (y + 1 < y1) ? (row + w) : -1;
                    for (int x = x0; x < x1; x++) {
                        int v = work[row + x];
                        if (v < minV) minV = v;
                        if (v > maxV) maxV = v;
                        if (v < 242) {
                            nonWhite++;
                            if (v >= 24 && v <= 232) mid++;
                        }
                        if (x + 1 < x1) {
                            int vr = work[row + x + 1];
                            int d = v >= vr ? (v - vr) : (vr - v);
                            if (d >= 55) sharpEdges++;
                            else if (d >= 1 && d <= 32 && (v < 242 || vr < 242)) smoothSteps++;
                        }
                        if (nextRow >= 0) {
                            int vd = work[nextRow + x];
                            int d = v >= vd ? (v - vd) : (vd - v);
                            if (d >= 55) sharpEdges++;
                            else if (d >= 1 && d <= 32 && (v < 242 || vd < 242)) smoothSteps++;
                        }
                    }
                }

                int idx = ty * tw + tx;
                edgeCount[idx] = (short) Math.min(Short.MAX_VALUE, sharpEdges);
                if (nonWhite == 0 || ((maxV - minV) < 18 && minV >= 235)) {
                    rawClass[idx] = TILE_BG;
                } else if (sharpEdges >= 6 && mid * 100 <= nonWhite * 42) {
                    rawClass[idx] = TILE_SHARP;
                } else if ((nonWhite >= 16 && mid * 100 >= nonWhite * 45 && sharpEdges <= 10)
                        || (smoothSteps >= 20 && sharpEdges * 2 <= smoothSteps)
                        || (nonWhite >= 16 && (maxV - minV) <= 45 && maxV > 12 && sharpEdges <= 3)) {
                    rawClass[idx] = TILE_PHOTO;
                } else {
                    rawClass[idx] = TILE_SHARP;
                }
            }
        }

        // Spatial neighborhood cleanup: remove isolated speckles & protect dense barcode/text halos
        byte[] tileClass = new byte[tw * th];
        for (int ty = 0; ty < th; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                int idx = ty * tw + tx;
                byte raw = rawClass[idx];
                if (raw == TILE_BG) {
                    tileClass[idx] = TILE_BG;
                    continue;
                }
                int pNbr = 0;
                int maxSharpNbr = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = ty + dy;
                    if (ny < 0 || ny >= th) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = tx + dx;
                        if (nx < 0 || nx >= tw) continue;
                        int nIdx = ny * tw + nx;
                        if (rawClass[nIdx] == TILE_PHOTO) pNbr++;
                        if (rawClass[nIdx] == TILE_SHARP && edgeCount[nIdx] > maxSharpNbr) {
                            maxSharpNbr = edgeCount[nIdx];
                        }
                    }
                }
                if (raw == TILE_PHOTO) {
                    if ((pNbr == 0 && tw * th > 4) || (maxSharpNbr >= 36 && pNbr <= 3)) {
                        tileClass[idx] = TILE_SHARP;
                    } else {
                        tileClass[idx] = TILE_PHOTO;
                    }
                } else {
                    if (pNbr >= 5 && edgeCount[idx] < 12) {
                        tileClass[idx] = TILE_PHOTO;
                    } else {
                        tileClass[idx] = TILE_SHARP;
                    }
                }
            }
        }
        return tileClass;
    }

    /**
     * Unified symmetric 3-way halftone mode detector:
     *   - {@link #HALFTONE_DITHER}: predominantly photographic (>= 92% photo tiles with <= 1 bimodal
     *     text tile, or a full-frame continuous-tone photo with rich histogram & <= 3% bimodal text).
     *   - {@link #HALFTONE_SHARP}: predominantly crisp B/W (after paper auto-leveling: >= 93% sharp
     *     tiles with <= 1 clustered photo tile, or a document/barcode page with >= 85% sharp tiles,
     *     zero photo clusters, and bimodal ink distribution).
     *   - {@link #HALFTONE_AUTO}: genuinely mixed content (sharp text/barcodes + embedded photo/logo).
     */
    public static int detectOptimalHalftone(int[] lum, int w, int h) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h || (long) w * h < 256) {
            return HALFTONE_SHARP;
        }
        int tw = (w + 15) >> 4;
        int th = (h + 15) >> 4;

        // 1. Photo check on raw luminance (avoids clipping bright outdoor photo highlights)
        byte[] rawTiles = classifyAdaptiveTiles(lum, w, h);
        int totalTiles = rawTiles.length;
        int rawPhoto = 0, rawSharp = 0, rawBg = 0;
        for (byte t : rawTiles) {
            if (t == TILE_PHOTO) rawPhoto++;
            else if (t == TILE_SHARP) rawSharp++;
            else rawBg++;
        }
        int rawActive = rawPhoto + rawSharp;
        if (rawActive >= 4) {
            boolean[] seenBin = new boolean[256];
            int distinctBins = 0;
            int bimodalTextTiles = 0;
            for (int ty = 0; ty < th; ty++) {
                int y0 = ty << 4;
                int y1 = Math.min(h, y0 + 16);
                for (int tx = 0; tx < tw; tx++) {
                    int x0 = tx << 4;
                    int x1 = Math.min(w, x0 + 16);
                    int minV = 255, maxV = 0, extreme = 0, count = 0, sharpEdges = 0;
                    for (int y = y0; y < y1; y++) {
                        int row = y * w;
                        int nextRow = (y + 1 < y1) ? (row + w) : -1;
                        for (int x = x0; x < x1; x++) {
                            int v = lum[row + x];
                            if (v < 0) v = 0;
                            else if (v > 255) v = 255;
                            if (!seenBin[v]) {
                                seenBin[v] = true;
                                distinctBins++;
                            }
                            if (v < minV) minV = v;
                            if (v > maxV) maxV = v;
                            if (v <= 35 || v >= 225) extreme++;
                            count++;
                            if (x + 1 < x1) {
                                int vr = lum[row + x + 1];
                                int d = v >= vr ? (v - vr) : (vr - v);
                                if (d >= 55) sharpEdges++;
                            }
                            if (nextRow >= 0) {
                                int vd = lum[nextRow + x];
                                int d = v >= vd ? (v - vd) : (vd - v);
                                if (d >= 55) sharpEdges++;
                            }
                        }
                    }
                    if (count > 0 && minV <= 45 && maxV >= 220 && sharpEdges >= 10
                            && extreme * 100 >= count * 70) {
                        bimodalTextTiles++;
                    }
                }
            }
            if (rawPhoto * 100 >= rawActive * 92 && bimodalTextTiles <= 1) {
                return HALFTONE_DITHER;
            }
            if (totalTiles >= 9
                    && rawBg * 100 <= totalTiles * 25
                    && rawActive >= 6
                    && rawPhoto * 100 >= rawActive * 72
                    && bimodalTextTiles * 100 <= totalTiles * 3
                    && distinctBins >= 48) {
                return HALFTONE_DITHER;
            }
        }

        // 2. Symmetric Sharp B/W check on paper-leveled luminance
        int[] leveled = autoLevelPaper(lum, w, h);
        byte[] tiles = classifyAdaptiveTiles(leveled, w, h);
        int photoTiles = 0, sharpTiles = 0, bgTiles = 0;
        for (byte t : tiles) {
            if (t == TILE_PHOTO) photoTiles++;
            else if (t == TILE_SHARP) sharpTiles++;
            else bgTiles++;
        }
        int activeTiles = photoTiles + sharpTiles;
        if (activeTiles == 0) return HALFTONE_SHARP;

        int photoClusterTiles = 0;
        for (int ty = 0; ty < th; ty++) {
            for (int tx = 0; tx < tw; tx++) {
                if (tiles[ty * tw + tx] != TILE_PHOTO) continue;
                int pNbr = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = ty + dy;
                    if (ny < 0 || ny >= th) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = tx + dx;
                        if (nx >= 0 && nx < tw && tiles[ny * tw + nx] == TILE_PHOTO) pNbr++;
                    }
                }
                if (pNbr >= 3) photoClusterTiles++;
            }
        }

        if (sharpTiles * 100 >= activeTiles * 93 && photoClusterTiles <= 1) {
            return HALFTONE_SHARP;
        }
        if (bgTiles * 100 >= totalTiles * 25 && sharpTiles * 100 >= activeTiles * 85
                && photoClusterTiles == 0) {
            long nonWhite = 0, bimodalInk = 0;
            int total = w * h;
            for (int i = 0; i < total; i++) {
                int v = leveled[i];
                if (v < 242) {
                    nonWhite++;
                    if (v <= 55 || v >= 210) bimodalInk++;
                }
            }
            if (nonWhite > 0 && bimodalInk * 100L >= nonWhite * 78L) {
                return HALFTONE_SHARP;
            }
        }

        return HALFTONE_AUTO;
    }

    /** Returns true when {@link #detectOptimalHalftone} selects full {@link #HALFTONE_DITHER}. */
    public static boolean isPredominantlyPhoto(int[] lum, int w, int h) {
        return detectOptimalHalftone(lum, w, h) == HALFTONE_DITHER;
    }

    /** Returns true when {@link #detectOptimalHalftone} selects full {@link #HALFTONE_SHARP}. */
    public static boolean isPredominantlySharp(int[] lum, int w, int h) {
        return detectOptimalHalftone(lum, w, h) == HALFTONE_SHARP;
    }

    /** Thermal dot-gain compensation LUT (gamma = 1.55) to prevent 300-dpi heated dots from crushing mid-tones. */
    private static final int[] PHOTO_GAMMA_LUT = new int[256];
    static {
        for (int i = 0; i < 256; i++) {
            PHOTO_GAMMA_LUT[i] = Math.min(255, Math.max(0,
                    (int) Math.round(255.0 * Math.pow(i / 255.0, 1.0 / 1.55))));
        }
    }

    /**
     * Enhances photo dynamic range for direct thermal printing:
     *   1. Percentile auto-contrast stretch (p01..p99 -> 0..255) on low-contrast / dim photos
     *   2. Subtle 4-neighbor unsharp micro-contrast so 300-dpi details stay crisp
     *   3. Thermal dot-gain gamma lift (1.55) + gentle user darkness adjustment
     * Only touches photo pixels (all pixels when tileClass == null, else TILE_PHOTO tiles).
     */
    private static void enhancePhotoTone(int[] work, byte[] tileClass, int w, int h, int thresholdByte) {
        int tw = (w + 15) >> 4;
        int[] hist = new int[256];
        long photoCount = 0;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                if (tileClass != null && tileClass[tyRow + (x >> 4)] != TILE_PHOTO) continue;
                int v = work[rowOff + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                hist[v]++;
                photoCount++;
            }
        }
        if (photoCount == 0) return;

        int p01 = percentileFromHist(hist, photoCount, 1);
        int p02 = percentileFromHist(hist, photoCount, 2);
        int p98 = percentileFromHist(hist, photoCount, 98);
        int p99 = percentileFromHist(hist, photoCount, 99);
        boolean doStretch = (p98 - p02) >= 24 && (p02 > 10 || p98 < 245);
        int blackPt = doStretch ? Math.max(0, p01) : 0;
        int whitePt = doStretch ? Math.min(255, p99) : 255;
        int span = Math.max(1, whitePt - blackPt);

        // Step 1: linear contrast stretch into a scratch copy for clean 4-neighbor sharpening
        int[] stretched = new int[w * h];
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                int v = work[rowOff + x];
                if (v < 0) v = 0;
                else if (v > 255) v = 255;
                if (doStretch && (tileClass == null || tileClass[tyRow + (x >> 4)] == TILE_PHOTO)) {
                    if (v <= blackPt) v = 0;
                    else if (v >= whitePt) v = 255;
                    else v = ((v - blackPt) * 255) / span;
                }
                stretched[rowOff + x] = v;
            }
        }

        // Step 2 & 3: subtle micro-contrast + thermal dot-gain gamma LUT + gentle user darkness offset
        // Default threshold=70% -> thresholdByte=76 -> darknessBias=0
        int darknessBias = (thresholdByte - 76) / 4;
        if (darknessBias < -16) darknessBias = -16;
        else if (darknessBias > 16) darknessBias = 16;

        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                if (tileClass != null && tileClass[tyRow + (x >> 4)] != TILE_PHOTO) continue;
                int v = stretched[rowOff + x];
                if (x > 0 && x + 1 < w && y > 0 && y + 1 < h) {
                    boolean allPhoto = tileClass == null
                            || (tileClass[tyRow + ((x - 1) >> 4)] == TILE_PHOTO
                            && tileClass[tyRow + ((x + 1) >> 4)] == TILE_PHOTO
                            && tileClass[((y - 1) >> 4) * tw + (x >> 4)] == TILE_PHOTO
                            && tileClass[((y + 1) >> 4) * tw + (x >> 4)] == TILE_PHOTO);
                    if (allPhoto) {
                        int avg4 = (stretched[rowOff + x - 1] + stretched[rowOff + x + 1]
                                + stretched[rowOff - w + x] + stretched[rowOff + w + x]) >> 2;
                        v = v + ((v - avg4) >> 2);
                        if (v < 0) v = 0;
                        else if (v > 255) v = 255;
                    }
                }
                int mapped = PHOTO_GAMMA_LUT[v];
                if (mapped > 0 && mapped < 255 && darknessBias != 0) {
                    mapped += darknessBias;
                    if (mapped < 1) mapped = 1;
                    else if (mapped > 254) mapped = 254;
                }
                work[rowOff + x] = mapped;
            }
        }
    }

    /**
     * 100% error-conserving serpentine Floyd-Steinberg diffusion on a luminance buffer.
     * When tileClass != null, diffuses ONLY into TILE_PHOTO pixels (zero bleed into sharp text/barcodes).
     */
    private static void ditherPhotoSerpentine(int[] work, byte[] tileClass, int w, int h, byte[] out) {
        int bpr = w / 8;
        int tw = (w + 15) >> 4;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            int tyRow = (y >> 4) * tw;
            int tyNext = ((y + 1) >> 4) * tw;
            boolean ltr = (y & 1) == 0;
            int xStart = ltr ? 0 : (w - 1);
            int xEnd = ltr ? w : -1;
            int dx = ltr ? 1 : -1;

            for (int x = xStart; x != xEnd; x += dx) {
                if (tileClass != null && tileClass[tyRow + (x >> 4)] != TILE_PHOTO) continue;
                int oldVal = work[rowOff + x];
                if (oldVal < 0) oldVal = 0;
                else if (oldVal > 255) oldVal = 255;
                int newVal;
                if (oldVal < 128) {
                    newVal = 0;
                    int fx = w - 1 - x;
                    out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                } else {
                    newVal = 255;
                }
                int err = oldVal - newVal;
                if (err == 0) continue;

                int xFwd = x + dx;
                int xBack = x - dx;
                boolean canFwd = xFwd >= 0 && xFwd < w
                        && (tileClass == null || tileClass[tyRow + (xFwd >> 4)] == TILE_PHOTO);
                boolean hasNext = y + 1 < h;
                boolean canBelowBack = hasNext && xBack >= 0 && xBack < w
                        && (tileClass == null || tileClass[tyNext + (xBack >> 4)] == TILE_PHOTO);
                boolean canBelow = hasNext
                        && (tileClass == null || tileClass[tyNext + (x >> 4)] == TILE_PHOTO);
                boolean canBelowFwd = hasNext && xFwd >= 0 && xFwd < w
                        && (tileClass == null || tileClass[tyNext + (xFwd >> 4)] == TILE_PHOTO);

                int wSum = (canFwd ? 7 : 0) + (canBelowBack ? 3 : 0)
                        + (canBelow ? 5 : 0) + (canBelowFwd ? 1 : 0);
                if (wSum == 0) continue;

                if (canFwd) work[rowOff + xFwd] += (err * 7) / wSum;
                if (canBelowBack) work[rowOff + w + xBack] += (err * 3) / wSum;
                if (canBelow) work[rowOff + w + x] += (err * 5) / wSum;
                if (canBelowFwd) work[rowOff + w + xFwd] += err / wSum;
            }
        }
    }

    /** Full-image high-dynamic-range thermal photo dithering (auto-contrast + gamma 1.55 + serpentine FS). */
    public static byte[] packPhotoDither(int[] lum, int w, int h, int thresholdByte) {
        if (lum == null || w <= 0 || h <= 0 || (w & 7) != 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int[] work = new int[w * h];
        System.arraycopy(lum, 0, work, 0, w * h);
        enhancePhotoTone(work, null, w, h, thresholdByte);
        byte[] out = new byte[h * (w / 8)];
        ditherPhotoSerpentine(work, null, w, h, out);
        return out;
    }

    /**
     * Region-adaptive mixed-content thermal halftoning:
     *   - Auto-levels dim gray-paper camera photos to clean white
     *   - Classifies 16x16 tiles into Background, Sharp (text/barcodes), and Photo/Gradient
     *   - Quantizes Sharp tiles with crisp binary threshold (zero stray dither dots)
     *   - Enhances Photo tiles (auto-contrast + thermal dot-gain gamma) and quantizes with
     *     masked serpentine Floyd-Steinberg error diffusion (full dynamic range, zero cross-bleed)
     */
    public static byte[] packAdaptive(int[] lum, int w, int h, int thresholdByte) {
        if (lum == null || w <= 0 || h <= 0 || (w & 7) != 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int detected = detectOptimalHalftone(lum, w, h);
        if (detected == HALFTONE_DITHER) {
            return packPhotoDither(lum, w, h, thresholdByte);
        }
        int[] work = autoLevelPaper(lum, w, h);
        if (detected == HALFTONE_SHARP) {
            return packLuminance(work, w, h, thresholdByte, false);
        }
        int tw = (w + 15) >> 4;
        byte[] tileClass = classifyAdaptiveTiles(work, w, h);

        int bpr = w / 8;
        byte[] out = new byte[h * bpr];
        int sharpCutoff = 255 - thresholdByte;

        // Pass 1: crisp binary threshold on TILE_SHARP tiles
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            int tyRow = (y >> 4) * tw;
            for (int x = 0; x < w; x++) {
                if (tileClass[tyRow + (x >> 4)] == TILE_SHARP && work[rowOff + x] <= sharpCutoff) {
                    int fx = w - 1 - x;
                    out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                }
            }
        }

        // Pass 2: high-dynamic-range tone enhancement + masked serpentine Floyd-Steinberg on TILE_PHOTO
        enhancePhotoTone(work, tileClass, w, h, thresholdByte);
        ditherPhotoSerpentine(work, tileClass, w, h, out);
        return out;
    }

    /** Packs grayscale luminance using {@link #HALFTONE_AUTO}, {@link #HALFTONE_SHARP}, or {@link #HALFTONE_DITHER}. */
    public static byte[] packHalftone(int[] lum, int w, int h, int thresholdByte, int halftoneMode) {
        if (halftoneMode == HALFTONE_SHARP) {
            return packLuminance(autoLevelPaper(lum, w, h), w, h, thresholdByte, false);
        }
        if (halftoneMode == HALFTONE_DITHER) return packPhotoDither(lum, w, h, thresholdByte);
        return packAdaptive(lum, w, h, thresholdByte);
    }

    /** Describes the detected regions for user feedback in preview/logs. */
    public static String describeHalftoneRegions(int[] lum, int w, int h) {
        int mode = detectOptimalHalftone(lum, w, h);
        if (mode == HALFTONE_DITHER) return "photo dither";
        if (mode == HALFTONE_SHARP) return "sharp B/W";
        return "mixed sharp text/barcode + photo dither";
    }

    /** Returns true if an RGB pixel should print in Red on DK-22251 2-color tape. */
    public static boolean isRedPixel(int r, int g, int b) {
        return r >= 110 && (r - Math.max(g, b)) >= 45 && g <= 165 && b <= 165;
    }

    /**
     * Separates an ARGB image (w*h) into horizontally-mirrored MSB-first [blackPacked, redPacked]
     * layers for QL-800/810W/820NWB DK-22251 2-color tape. Red pixels are excluded from the black
     * layer so black does not overprint red.
     */
    public static byte[][] packTwoColor(int[] argb, int w, int h,
                                        int thresholdByte, int halftoneMode) {
        if (argb == null || w <= 0 || h <= 0 || (w & 7) != 0 || argb.length < w * h) {
            throw new IllegalArgumentException("Invalid ARGB buffer dimensions");
        }
        int bpr = w / 8;
        byte[] redOut = new byte[h * bpr];
        int[] blackLum = new int[w * h];
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            for (int x = 0; x < w; x++) {
                int p = argb[rowOff + x];
                int r = (p >> 16) & 0xff;
                int g = (p >> 8) & 0xff;
                int b = p & 0xff;
                if (isRedPixel(r, g, b)) {
                    int fx = w - 1 - x;
                    redOut[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                    blackLum[rowOff + x] = 255; // exclude from black layer
                } else {
                    blackLum[rowOff + x] = (r * 30 + g * 59 + b * 11) / 100;
                }
            }
        }
        byte[] blackOut = packHalftone(blackLum, w, h, thresholdByte, halftoneMode);
        return new byte[][]{blackOut, redOut};
    }

    /**
     * Unpacks 2-color [blackPacked, redPacked] raster rows into ARGB pixels
     * (0xFF000000 black, 0xFFD32F2F red, 0xFFFFFFFF white) for WYSIWYG preview.
     */
    public static int[] unpackTwoColorPixels(byte[] blackPacked, byte[] redPacked,
                                             int devicePx, int printablePx,
                                             int rightMargin, int rows) {
        int[] argb = unpackPrintablePixels(blackPacked, devicePx, printablePx, rightMargin, rows);
        if (redPacked == null) return argb;
        int bpr = devicePx / 8;
        if (redPacked.length < rows * bpr) {
            throw new IllegalArgumentException("Red packed raster too short");
        }
        int areaLeft = Math.max(0, devicePx - rightMargin - printablePx);
        for (int y = 0; y < rows; y++) {
            int base = y * bpr;
            int outRow = y * printablePx;
            for (int px = 0; px < printablePx; px++) {
                int x = areaLeft + px;
                if (x >= devicePx) continue;
                int fx = devicePx - 1 - x;
                boolean red = (redPacked[base + (fx >> 3)] & (0x80 >> (fx & 7))) != 0;
                if (red && argb[outRow + px] == 0xFFFFFFFF) {
                    argb[outRow + px] = 0xFFD32F2F;
                }
            }
        }
        return argb;
    }

    /**
     * Packs an array of grayscale luminance values (0=black..255=white, size w*h) into
     * horizontally-mirrored, MSB-first Brother raster rows.
     *
     * @param dither false = sharp threshold (best for text/barcodes);
     *               true  = Atkinson error-diffusion dithering (best for photos/logos).
     */
    public static byte[] packLuminance(int[] lum, int w, int h, int thresholdByte, boolean dither) {
        if (lum == null || w <= 0 || h <= 0 || (w & 7) != 0 || lum.length < w * h) {
            throw new IllegalArgumentException("Invalid luminance buffer dimensions");
        }
        int bpr = w / 8;
        byte[] out = new byte[h * bpr];
        if (!dither) {
            for (int y = 0; y < h; y++) {
                int rowOff = y * w;
                int base = y * bpr;
                for (int x = 0; x < w; x++) {
                    int g = lum[rowOff + x];
                    if (255 - g >= thresholdByte) {
                        int fx = w - 1 - x;
                        out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                    }
                }
            }
            return out;
        }

        // Atkinson error-diffusion dithering (diffuses 6/8 of quantization error)
        int[] work = new int[w * h];
        System.arraycopy(lum, 0, work, 0, w * h);
        int cutoff = 255 - thresholdByte;
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            int base = y * bpr;
            for (int x = 0; x < w; x++) {
                int oldVal = work[rowOff + x];
                if (oldVal < 0) oldVal = 0;
                else if (oldVal > 255) oldVal = 255;
                int newVal;
                if (oldVal <= cutoff) {
                    newVal = 0;
                    int fx = w - 1 - x;
                    out[base + (fx >> 3)] |= (byte) (0x80 >> (fx & 7));
                } else {
                    newVal = 255;
                }
                int err = (oldVal - newVal) >> 3; // 1/8
                if (err != 0) {
                    if (x + 1 < w) work[rowOff + x + 1] += err;
                    if (x + 2 < w) work[rowOff + x + 2] += err;
                    if (y + 1 < h) {
                        int r1 = rowOff + w;
                        if (x - 1 >= 0) work[r1 + x - 1] += err;
                        work[r1 + x] += err;
                        if (x + 1 < w) work[r1 + x + 1] += err;
                    }
                    if (y + 2 < h) {
                        work[rowOff + w + w + x] += err;
                    }
                }
            }
        }
        return out;
    }

    /**
     * Unpacks packed Brother raster rows into ARGB pixels (0xFF000000 black, 0xFFFFFFFF white)
     * for the printable area, un-mirroring horizontally for WYSIWYG preview.
     */
    public static int[] unpackPrintablePixels(byte[] packed, int devicePx,
                                              int printablePx, int rightMargin, int rows) {
        if (packed == null || devicePx <= 0 || (devicePx & 7) != 0
                || printablePx <= 0 || rows <= 0) {
            throw new IllegalArgumentException("Invalid unpack dimensions");
        }
        int bpr = devicePx / 8;
        if (packed.length < rows * bpr) {
            throw new IllegalArgumentException("Packed raster too short");
        }
        int areaLeft = Math.max(0, devicePx - rightMargin - printablePx);
        int[] argb = new int[printablePx * rows];
        for (int y = 0; y < rows; y++) {
            int base = y * bpr;
            int outRow = y * printablePx;
            for (int px = 0; px < printablePx; px++) {
                int x = areaLeft + px;
                if (x >= devicePx) {
                    argb[outRow + px] = 0xFFFFFFFF;
                    continue;
                }
                int fx = devicePx - 1 - x;
                boolean black = (packed[base + (fx >> 3)] & (0x80 >> (fx & 7))) != 0;
                argb[outRow + px] = black ? 0xFF000000 : 0xFFFFFFFF;
            }
        }
        return argb;
    }

    /** Warns when wide content (e.g. 4x6 shipping label) is heavily shrunk onto a narrow roll. */
    public static String checkShrinkWarning(float contentW, float contentH, float scale,
                                            int rollMm, boolean dieCut) {
        if (!dieCut && rollMm <= 62 && Math.min(contentW, contentH) >= 900f && scale < 0.65f) {
            return "Scaled to " + Math.round(scale * 100f) + "% on " + rollMm
                    + " mm roll \u2014 small barcodes may be hard to scan";
        }
        return null;
    }

    /**
     * Heuristic photo vs. barcode/text detector: returns true when >= 18% of non-white
     * pixels fall in the mid-tone grayscale band (48..208), indicating a photo or shaded
     * graphic that benefits from Atkinson dithering rather than hard thresholding.
     */
    public static boolean recommendDither(int[] lum, int w, int h) {
        if (lum == null || w <= 0 || h <= 0 || lum.length < w * h) return false;
        long nonWhite = 0;
        long midTone = 0;
        for (int y = 0; y < h; y += 2) {
            int row = y * w;
            for (int x = 0; x < w; x += 2) {
                int v = lum[row + x];
                if (v < 240) {
                    nonWhite++;
                    if (v >= 48 && v <= 208) midTone++;
                }
            }
        }
        return nonWhite >= 100 && (midTone * 100L / nonWhite) >= 18L;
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
                0, cutMode, hq, spec.rows);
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
            o.write(feedMargin & 0xff); o.write(0x00);                 // Continuous: 35, die-cut: 0

            if (twoColor) {
                for (int rowIdx = 0; rowIdx < r; rowIdx++) {
                    int off = rowIdx * bpr;
                    o.write(0x77); o.write(0x01); o.write(bpr);        // Black raster line
                    o.write(raw, off, bpr);
                    o.write(0x77); o.write(0x02); o.write(bpr);        // Red raster line
                    o.write(redRaw != null ? redRaw : emptyRow, redRaw != null ? off : 0, bpr);
                }
            } else {
                for (int off = 0; off + bpr <= raw.length; off += bpr) {
                    o.write('g'); o.write(0x00); o.write(bpr);         // Raster line
                    o.write(raw, off, bpr);
                }
            }

            o.write(0x1a);                                             // Print page (same as brother_ql)
        }
        return o.toByteArray();
    }
}
