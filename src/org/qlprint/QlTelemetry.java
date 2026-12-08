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

/** Pure-Java Brother QL telemetry decoders (32-byte status packet, SNMP/ASN.1, IPP, HTTP EWS, and LED/issue mapping). */
public final class QlTelemetry {
    private QlTelemetry() {}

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

    /** Decodes Brother QL model name from a 32-byte status packet (byte 4 model code), or null. */
    public static String decodeModelFromStatus(byte[] st) {
        if (!isValidStatus(st)) return null;
        int code = st[4] & 0xff;
        switch (code) {
            case 0x4F: return "QL-500";
            case 0x50: return "QL-550";
            case 0x51: return "QL-560";
            case 0x52: return "QL-570";
            case 0x53: return "QL-580N";
            case 0x54: return "QL-650TD";
            case 0x55: return "QL-700";
            case 0x47: return "QL-600";
            case 0x56: return "QL-1050";
            case 0x57:
            case 0x30: return "QL-1060N";
            case 0x35: return "QL-710W";
            case 0x36: return "QL-720NW";
            case 0x38: return "QL-800";
            case 0x39: return "QL-810W";
            case 0x41: return "QL-820NWB";
            case 0x43: return "QL-1100";
            case 0x44: return "QL-1110NWB";
            case 0x45: return "QL-1115NWB";
            default: return null;
        }
    }

    /**
     * Decodes Error Information 1 (byte 8), 2 (byte 9), Status Type (18), and Notification (22)
     * into a human-readable English diagnostic string (for logs/CLI tests), or null.
     * UI code should use {@link #statusIssueCode(byte[])} / {@link DetectedMedia#issueCode}
     * for language-independent classification.
     */
    public static String statusErrors(byte[] st) {
        if (!isValidStatus(st)) return null;
        int e1 = st[8] & 0xff;
        int e2 = st[9] & 0xff;
        int rawMediaType = st[11] & 0xff;
        int statusType = st[18] & 0xff;
        int notif = st[22] & 0xff;
        StringBuilder sb = new StringBuilder();
        if ((e1 & 0x01) != 0) appendErr(sb, "No media loaded");
        if ((e1 & 0x02) != 0) appendErr(sb, "End of media");
        if ((e1 & 0x04) != 0) appendErr(sb, "Tape cutter jam");
        if ((e1 & 0x10) != 0) appendErr(sb, "Printer busy");
        if ((e1 & 0x20) != 0) appendErr(sb, "Printer turned off");
        if ((e1 & 0x40) != 0) appendErr(sb, "High-voltage adapter error");
        if ((e1 & 0x80) != 0) appendErr(sb, "Fan error");

        if ((e2 & 0x01) != 0 || rawMediaType == 0xFF) appendErrUnique(sb, "Wrong media loaded (replace media)");
        if ((e2 & 0x02) != 0 || (e2 & 0x08) != 0) appendErrUnique(sb, "Buffer full");
        if ((e2 & 0x04) != 0) appendErrUnique(sb, "Communication error");
        if ((e2 & 0x10) != 0 || (statusType == 0x05 && notif == 0x01)) appendErrUnique(sb, "Cover open");
        if ((e2 & 0x20) != 0 || (statusType == 0x05 && notif == 0x03)) appendErrUnique(sb, "Cooling down");
        if ((e2 & 0x40) != 0) appendErrUnique(sb, "Media cannot be fed");
        if ((e2 & 0x80) != 0) appendErrUnique(sb, "System / feed error");

        if (sb.length() == 0 && (e1 != 0 || e2 != 0)) {
            appendErr(sb, String.format(Locale.US, "Printer error (0x%02X/0x%02X)", e1, e2));
        } else if (sb.length() == 0 && statusType == 0x02) {
            appendErr(sb, "Printer error");
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * Extracts a language-independent {@code ISSUE_*} code directly from a 32-byte Brother QL
     * status frame (bytes 8, 9, 11, 18, 19, 22), avoiding fragile English string re-parsing.
     */
    public static int statusIssueCode(byte[] st) {
        if (!isValidStatus(st)) return ISSUE_NONE;
        int e1 = st[8] & 0xff;
        int e2 = st[9] & 0xff;
        int rawType = st[11] & 0xff;
        int statusType = st[18] & 0xff;
        int phaseType = st[19] & 0xff;
        int notif = st[22] & 0xff;

        if ((e1 & 0x20) != 0) return ISSUE_OFFLINE;
        if ((e1 & 0xC0) != 0) return ISSUE_SYSTEM_FAULT;
        if ((e2 & 0x10) != 0 || (statusType == 0x05 && notif == 0x01)) return ISSUE_COVER_OPEN;
        if ((e2 & 0x20) != 0 || (statusType == 0x05 && notif == 0x03)) return ISSUE_COOLING;
        if ((e1 & 0x04) != 0) return ISSUE_CUTTER_JAM;
        if ((e2 & 0x40) != 0) return ISSUE_FEED_ERROR;
        if ((e1 & 0x02) != 0) return ISSUE_END_OF_MEDIA;
        if ((e1 & 0x01) != 0) return ISSUE_NO_MEDIA;
        if ((e2 & 0x01) != 0 || rawType == 0xFF) return ISSUE_SIZE_MISMATCH;
        if ((e2 & 0x0E) != 0) return ISSUE_COMM_BUFFER;
        if ((e2 & 0x80) != 0 || statusType == 0x02 || ((e1 & ~0x10) != 0) || e2 != 0) {
            return ISSUE_PRINTER_ERROR;
        }
        if ((e1 & 0x10) != 0 || phaseType == 0x01 || statusType == 0x01
                || (statusType == 0x06 && phaseType == 0x01)) {
            return ISSUE_PRINTING;
        }
        if (rawType == 0x00) return ISSUE_NO_MEDIA;
        return ISSUE_NONE;
    }

    private static void appendErr(StringBuilder sb, String msg) {
        if (sb.length() > 0) sb.append(", ");
        sb.append(msg);
    }

    /** Parses a 32-byte Brother QL status reply (TCP-9100), or returns null if invalid. */
    public static DetectedMedia parseStatus(byte[] st) {
        return parseStatus(st, "TCP-9100");
    }

    /** Parses a 32-byte Brother QL status reply from the given transport source, or null if invalid. */
    public static DetectedMedia parseStatus(byte[] st, String source) {
        if (!isValidStatus(st)) return null;
        int widthMm = st[10] & 0xff;
        int rawType = st[11] & 0xff;
        // Support both modern (0x0A/0x0B) and legacy QL-500/550/650TD (0x4A 'J' / 0x4B 'K') media codes
        int mediaType = (rawType == 0x4A) ? 0x0A : ((rawType == 0x4B) ? 0x0B : rawType);
        int lengthMm = st[17] & 0xff;
        int statusType = st[18] & 0xff;
        int phaseType = st[19] & 0xff;
        String err = statusErrors(st);
        String model = decodeModelFromStatus(st);
        boolean dieCut = mediaType == 0x0B;
        int rollMm = (mediaType == 0x0A) ? matchRollWidth(widthMm) : -1;
        DieCutSpec spec = (mediaType == 0x0B) ? matchDieCut(widthMm, lengthMm) : null;
        boolean twoColor = (mediaType == 0x0A && rollMm == 62 && (st[24] & 0xff) == 0x81);
        int issueCode = statusIssueCode(st);
        if (issueCode == ISSUE_PRINTING && "Printer busy".equals(err)) {
            err = null;
        }
        int printerState;
        if (issueCode == ISSUE_PRINTING) {
            printerState = 4;
        } else if (statusType == 0x02 || err != null) {
            printerState = 5;
        } else if (phaseType == 0x01) {
            printerState = 4;
        } else {
            printerState = 3;
        }
        if (issueCode == ISSUE_NONE && ((mediaType == 0x0A && rollMm <= 0)
                || (mediaType == 0x0B && spec == null))) {
            issueCode = ISSUE_SIZE_MISMATCH;
        }
        return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, spec, err,
                model, source != null ? source : "TCP-9100",
                printerState, null, -1, null, -1, null, null, -1L, twoColor, issueCode);
    }

    private static byte[] encodeAsn1Len(int len) {
        if (len < 128) return new byte[]{(byte) len};
        int n = (32 - Integer.numberOfLeadingZeros(len) + 7) >>> 3;
        byte[] out = new byte[1 + n];
        out[0] = (byte) (0x80 | n);
        for (int i = n; i >= 1; i--) {
            out[i] = (byte) (len & 0xff);
            len >>>= 8;
        }
        return out;
    }

    private static byte[] asn1Tlv(int tag, byte[] val) {
        byte[] len = encodeAsn1Len(val.length);
        byte[] out = new byte[1 + len.length + val.length];
        out[0] = (byte) tag;
        System.arraycopy(len, 0, out, 1, len.length);
        System.arraycopy(val, 0, out, 1 + len.length, val.length);
        return out;
    }

    private static byte[] encodeOid(int[] oid) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(32);
        o.write(oid[0] * 40 + oid[1]);
        for (int i = 2; i < oid.length; i++) {
            int v = oid[i];
            if (v == 0) {
                o.write(0);
            } else {
                byte[] parts = new byte[5];
                int n = 0;
                while (v > 0) {
                    parts[n++] = (byte) (v & 0x7f);
                    v >>>= 7;
                }
                for (int j = n - 1; j > 0; j--) o.write(parts[j] | 0x80);
                o.write(parts[0]);
            }
        }
        return o.toByteArray();
    }

    private static byte[] concatBytes(byte[]... arrays) {
        int total = 0;
        for (byte[] a : arrays) total += a.length;
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] a : arrays) {
            System.arraycopy(a, 0, out, pos, a.length);
            pos += a.length;
        }
        return out;
    }

    /** Builds a zero-dependency SNMPv1 GetRequest packet for Brother QL 32-byte hardware status. */
    public static byte[] snmpStatusRequestPacket(int requestId) {
        byte[] oidTlv = asn1Tlv(0x06, encodeOid(BROTHER_SNMP_STATUS_OID));
        byte[] varBind = asn1Tlv(0x30, concatBytes(oidTlv, new byte[]{0x05, 0x00}));
        byte[] varBindList = asn1Tlv(0x30, varBind);
        byte[] reqIdBytes = ByteBuffer.allocate(4).putInt(requestId).array();
        byte[] pdu = asn1Tlv(0xA0, concatBytes(
                asn1Tlv(0x02, reqIdBytes),
                new byte[]{0x02, 0x01, 0x00, 0x02, 0x01, 0x00},
                varBindList));
        return asn1Tlv(0x30, concatBytes(
                new byte[]{0x02, 0x01, 0x00},
                asn1Tlv(0x04, "public".getBytes(StandardCharsets.US_ASCII)),
                pdu));
    }

    /** Parses an ASN.1 BER TLV at {@code pos}; returns {tag, valOffset, valLen, nextPos} or null. */
    private static int[] readAsn1Tlv(byte[] buf, int pos, int end) {
        if (buf == null || pos + 2 > end) return null;
        int tag = buf[pos++] & 0xff;
        int lenByte = buf[pos++] & 0xff;
        int len;
        if ((lenByte & 0x80) == 0) {
            len = lenByte;
        } else {
            int nLen = lenByte & 0x7f;
            if (nLen == 0 || nLen > 4 || pos + nLen > end) return null;
            len = 0;
            for (int i = 0; i < nLen; i++) len = (len << 8) | (buf[pos++] & 0xff);
        }
        if (len < 0 || pos + len > end) return null;
        return new int[]{tag, pos, len, pos + len};
    }

    /** Parses an SNMPv1 GetResponse packet containing the 32-byte Brother QL status frame, or null. */
    public static DetectedMedia parseSnmpStatusResponse(byte[] packet) {
        if (packet == null || packet.length < 32) return null;
        int[] msg = readAsn1Tlv(packet, 0, packet.length);
        if (msg == null || msg[0] != 0x30) return null;
        int end = msg[1] + msg[2];
        int[] ver = readAsn1Tlv(packet, msg[1], end);
        if (ver == null || ver[0] != 0x02) return null;
        int[] comm = readAsn1Tlv(packet, ver[3], end);
        if (comm == null || comm[0] != 0x04) return null;
        int[] pdu = readAsn1Tlv(packet, comm[3], end);
        if (pdu == null || pdu[0] != 0xA2) return null;
        int pduEnd = pdu[1] + pdu[2];
        int[] reqId = readAsn1Tlv(packet, pdu[1], pduEnd);
        if (reqId == null) return null;
        int[] errStatus = readAsn1Tlv(packet, reqId[3], pduEnd);
        if (errStatus == null || errStatus[0] != 0x02) return null;
        for (int i = 0; i < errStatus[2]; i++) {
            if (packet[errStatus[1] + i] != 0) return null; // non-zero SNMP error
        }
        int[] errIndex = readAsn1Tlv(packet, errStatus[3], pduEnd);
        if (errIndex == null) return null;
        int[] vbl = readAsn1Tlv(packet, errIndex[3], pduEnd);
        if (vbl == null || vbl[0] != 0x30) return null;
        int[] vb = readAsn1Tlv(packet, vbl[1], vbl[1] + vbl[2]);
        if (vb == null || vb[0] != 0x30) return null;
        int[] oid = readAsn1Tlv(packet, vb[1], vb[1] + vb[2]);
        if (oid == null || oid[0] != 0x06) return null;
        int[] val = readAsn1Tlv(packet, oid[3], vb[1] + vb[2]);
        if (val == null || val[0] != 0x04 || val[2] < 32) return null;
        byte[] st = new byte[val[2]];
        System.arraycopy(packet, val[1], st, 0, val[2]);
        return parseStatus(st, "SNMP");
    }

    /** Specificity rank so specific hardware issues always beat generic fallback errors during fusion. */
    private static int issueSpecificityRank(int code) {
        if (code == ISSUE_NONE) return 0;
        if (code == ISSUE_PRINTING || code == ISSUE_SCANNING) return 1;
        if (code == ISSUE_PRINTER_ERROR) return 2;
        return 3;
    }

    /**
     * Merges IPP metadata ({@code primary}) with authoritative hardware status ({@code hw}, e.g. SNMP/TCP/HTTP)
     * so rich telemetry (firmware, uptime, queue, UUID) and exact 32-byte error/media flags are both preserved.
     * Specific issues (e.g. Cover Open, Feed Error) always outrank generic errors (e.g. IPP other-error / HTTP moniError).
     */
    public static DetectedMedia mergeDetectedMedia(DetectedMedia primary, DetectedMedia hw) {
        if (primary == null) return hw;
        if (hw == null) return primary;

        boolean hwHasMedia = hw.mediaType == 0x0A || hw.mediaType == 0x0B;
        int mediaType = (hw.mediaType == 0x00 || hwHasMedia) ? hw.mediaType : primary.mediaType;
        boolean dieCut = hwHasMedia ? hw.dieCut : (hw.mediaType == 0x00 ? false : primary.dieCut);
        int widthMm = hwHasMedia ? hw.widthMm : (hw.mediaType == 0x00 ? 0 : primary.widthMm);
        int lengthMm = hwHasMedia ? hw.lengthMm : (hw.mediaType == 0x00 ? 0 : primary.lengthMm);
        int rollMm = hwHasMedia ? hw.rollMm : (hw.mediaType == 0x00 ? -1 : primary.rollMm);
        DieCutSpec spec = hwHasMedia ? hw.dieCutSpec : (hw.mediaType == 0x00 ? null : primary.dieCutSpec);
        boolean twoColor = hw.twoColor || primary.twoColor;

        int rankHw = issueSpecificityRank(hw.issueCode);
        int rankPri = issueSpecificityRank(primary.issueCode);
        boolean hwIsRegister = "SNMP".equals(hw.source) || "TCP-9100".equals(hw.source);
        boolean hwClean = hw.issueCode == ISSUE_NONE || hw.issueCode == ISSUE_PRINTING;
        boolean priGenericOrUnconfirmedEmpty = primary.issueCode == ISSUE_PRINTER_ERROR
                || (primary.issueCode == ISSUE_NO_MEDIA && hwHasMedia);

        int issueCode;
        String err;
        if (hwIsRegister && hwClean && priGenericOrUnconfirmedEmpty) {
            // Authoritative 32-byte hardware registers confirm zero errors: ignore generic IPP/HTTP fallback noise
            issueCode = (hw.issueCode == ISSUE_PRINTING || primary.printerState == 4)
                    ? ISSUE_PRINTING : ISSUE_NONE;
            err = null;
        } else {
            boolean hwWinsIssue = (rankHw > rankPri) || (rankHw == rankPri && hwIsRegister && rankHw > 0);
            issueCode = hwWinsIssue ? hw.issueCode : primary.issueCode;
            err = hwWinsIssue
                    ? (hw.error != null && !hw.error.isEmpty() ? hw.error : primary.error)
                    : (primary.error != null && !primary.error.isEmpty() ? primary.error : hw.error);
            if (issueCode == ISSUE_NONE && (hw.issueCode == ISSUE_PRINTING || primary.issueCode == ISSUE_PRINTING
                    || hw.printerState == 4 || primary.printerState == 4)) {
                issueCode = ISSUE_PRINTING;
                err = null;
            }
        }

        if (issueCode == ISSUE_NONE && ((mediaType == 0x0A && rollMm <= 0)
                || (mediaType == 0x0B && spec == null))) {
            issueCode = ISSUE_SIZE_MISMATCH;
        }

        int state;
        if (issueCode != ISSUE_NONE && issueCode != ISSUE_PRINTING) {
            state = 5;
        } else if (hw.printerState == 4 || primary.printerState == 4 || issueCode == ISSUE_PRINTING) {
            state = 4;
        } else if (primary.printerState != 0) {
            state = primary.printerState;
        } else {
            state = hw.printerState;
        }

        String model = primary.model != null ? primary.model : hw.model;
        String src = primary.source != null && hw.source != null && !primary.source.equals(hw.source)
                ? (primary.source + "+" + hw.source)
                : (primary.source != null ? primary.source : hw.source);
        long latency = primary.latencyMs >= 0 ? primary.latencyMs : hw.latencyMs;

        return new DetectedMedia(mediaType, dieCut, widthMm, lengthMm, rollMm, spec, err,
                model, src, state, primary.stateReasons, primary.queuedJobs,
                primary.acceptingJobs, primary.upTimeSec, primary.firmware, primary.uuid,
                latency, twoColor, issueCode);
    }

    private static final Pattern PAT_IPP_MEDIAXFEED = Pattern.compile("mediaxfeed=(\\d+)", Pattern.CASE_INSENSITIVE);

    private static final Pattern PAT_IPP_MEDIAFEED = Pattern.compile("mediafeed=(\\d+)", Pattern.CASE_INSENSITIVE);

    private static final Pattern PAT_FIRST_INT = Pattern.compile("(\\d+)");

    private static final Pattern PAT_DIMS_X = Pattern.compile("(\\d+)\\s*[xX\u00d7]\\s*(\\d+)");

    private static final Pattern PAT_HTML_TITLE = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern PAT_HTML_DT_DD = Pattern.compile("<dt[^>]*>(.*?)</dt>\\s*<dd[^>]*>(.*?)</dd>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern PAT_MM_DIMS = Pattern.compile("(\\d+)\\s*mm\\s*[xX\u00d7]\\s*(\\d+)\\s*mm",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern PAT_MM_ROLL = Pattern.compile("(\\d+)\\s*mm", Pattern.CASE_INSENSITIVE);

    private static final Pattern PAT_HTML_TAG = Pattern.compile("<[^>]+>");

    private static final Pattern PAT_WHITESPACE = Pattern.compile("\\s+");

    /** Builds an IPP 1.1 Get-Printer-Attributes request for loaded media and printer state. */
    public static byte[] ippStatusRequest(String printerUri) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(256);
        try (DataOutputStream o = new DataOutputStream(raw)) {
            o.writeShort(0x0101);               // IPP 1.1
            o.writeShort(0x000B);               // Get-Printer-Attributes
            o.writeInt(1);                      // request-id = 1
            o.writeByte(0x01);                  // operation-attributes-tag
            writeIppAttr(o, 0x47, "attributes-charset", "utf-8");
            writeIppAttr(o, 0x48, "attributes-natural-language", "en");
            writeIppAttr(o, 0x45, "printer-uri", printerUri);
            String[] reqAttrs = {
                    "media-ready", "media-col-ready", "printer-input-tray",
                    "printer-state", "printer-state-reasons", "printer-make-and-model",
                    "queued-job-count", "printer-up-time",
                    "printer-firmware-string-version", "printer-is-accepting-jobs",
                    "printer-uuid"
            };
            for (int i = 0; i < reqAttrs.length; i++) {
                writeIppAttr(o, 0x44, i == 0 ? "requested-attributes" : "", reqAttrs[i]);
            }
            o.writeByte(0x03);                  // end-of-attributes-tag
        } catch (IOException impossible) {
            // ByteArrayOutputStream never throws IOException
        }
        return raw.toByteArray();
    }

    private static void writeIppAttr(DataOutputStream o, int tag, String name, String val) throws IOException {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        byte[] vb = val.getBytes(StandardCharsets.UTF_8);
        o.writeByte(tag);
        o.writeShort(nb.length);
        o.write(nb);
        o.writeShort(vb.length);
        o.write(vb);
    }

    private static int beUint16(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 2).getShort() & 0xffff;
    }

    private static int beInt32(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).getInt();
    }

    /** Parses an IPP Get-Printer-Attributes response into {@link DetectedMedia}, or null if invalid. */
    public static DetectedMedia parseIppStatus(byte[] ipp) {
        if (ipp == null || ipp.length < 8) return null;
        int statusCode = beUint16(ipp, 2);
        if (statusCode >= 0x0400) return null;

        String model = null;
        String mediaReady = null;
        String ippMediaType = null;
        String inputTray = null;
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
            } else if ("printer-input-tray".equals(curAttr) && tag == 0x30 && vlen > 0) {
                if (inputTray == null) {
                    inputTray = new String(ipp, voff, vlen, StandardCharsets.UTF_8);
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
                if (reason.contains("media-empty") || reason.contains("media-needed")
                        || reason.contains("input-tray-missing")) {
                    mediaEmpty = true;
                    appendErrUnique(errSb, "No media loaded");
                } else if (reason.contains("cover-open") || reason.contains("door-open")
                        || reason.contains("interlock-open")) {
                    appendErrUnique(errSb, "Cover open");
                } else if (reason.contains("cutter")) {
                    appendErrUnique(errSb, "Tape cutter jam");
                } else if (reason.contains("jam")) {
                    appendErrUnique(errSb, "Media / cutter jam");
                } else if (reason.contains("wrong-media") || reason.contains("media-type")
                        || reason.contains("media-size") || reason.contains("media-change")) {
                    appendErrUnique(errSb, "Wrong media loaded");
                } else if (reason.contains("cool") || reason.contains("over-temp")
                        || reason.contains("overheat") || reason.contains("thermistor")) {
                    appendErrUnique(errSb, "Cooling down");
                } else if (reason.contains("spool-area-full") || reason.contains("buffer")) {
                    appendErrUnique(errSb, "Buffer full");
                } else if (reason.contains("offline") || reason.contains("shutdown")) {
                    appendErrUnique(errSb, "Printer offline");
                } else if (reason.contains("error")) {
                    appendErrUnique(errSb, "Printer error");
                }
            }
        }

        if (!hasAnyAttr) return null;
        if (xDimMm <= 0 && inputTray != null) {
            Matcher mx = PAT_IPP_MEDIAXFEED.matcher(inputTray);
            if (mx.find()) {
                int rawX = Integer.parseInt(mx.group(1));
                if (rawX > 0) xDimMm = rawX >= 1000 ? Math.round(rawX / 100.0f) : rawX;
            }
            Matcher my = PAT_IPP_MEDIAFEED.matcher(inputTray);
            if (my.find()) {
                int rawY = Integer.parseInt(my.group(1));
                if (rawY > 0) yDimMm = rawY >= 1000 ? Math.round(rawY / 100.0f) : rawY;
            }
        }
        String err = errSb.length() == 0 ? null : errSb.toString();
        String reasons = reasonsSb.length() == 0 ? null : reasonsSb.toString();
        // Brother QL IPP temporarily sets printer-state=5 (stopped) with reasons="none" while
        // Raw TCP :9100 owns the print engine; genuine IPP errors always include an error reason token.
        if (printerState == 5 && err == null) {
            String rl = reasons != null ? reasons.toLowerCase(Locale.US) : "";
            printerState = (rl.isEmpty() || "none".equals(rl) || rl.contains("moving-to-paused")) ? 4 : 3;
        }
        int ippIssue = classifyIssue(true, err, printerState, reasons, false).code;

        if (mediaEmpty || (xDimMm <= 0 && (mediaReady == null || mediaReady.isEmpty()))) {
            int emptyIssue = (printerState == 4 && !mediaEmpty && err == null)
                    ? ISSUE_PRINTING
                    : (ippIssue != ISSUE_NONE ? ippIssue : ISSUE_NO_MEDIA);
            return new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "IPP",
                    printerState, reasons, queuedJobs, acceptingJobs, upTimeSec, firmware, uuid, -1L,
                    false, emptyIssue);
        }

        boolean isContinuous = "roll".equalsIgnoreCase(ippMediaType)
                || (ippMediaType != null && ippMediaType.toLowerCase(Locale.US).contains("continuous"))
                || yIsRange
                || (mediaReady != null && mediaReady.toLowerCase(Locale.US).startsWith("roll_"));

        if (isContinuous) {
            int w = xDimMm;
            if (w <= 0 && mediaReady != null) {
                Matcher m = PAT_FIRST_INT.matcher(mediaReady);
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
            Matcher m = PAT_DIMS_X.matcher(mediaReady);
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
        Matcher tm = PAT_HTML_TITLE.matcher(html);
        if (tm.find()) {
            model = matchModel(cleanHtmlText(tm.group(1)));
        }

        StringBuilder errSb = new StringBuilder();
        boolean mediaEmpty = false;
        boolean httpPrinting = false;
        String mediaTypeText = null;

        Matcher dm = PAT_HTML_DT_DD.matcher(html);
        while (dm.find()) {
            String k = cleanHtmlText(dm.group(1)).toLowerCase(Locale.US);
            String v = cleanHtmlText(dm.group(2));
            String vl = v.toLowerCase(Locale.US);
            if (k.contains("device status") || k.contains("gerätestatus") || k.contains("estado")) {
                if (vl.contains("cover") || vl.contains("abdeckung") || vl.contains("tapa")) {
                    appendErrUnique(errSb, "Cover open");
                } else if (vl.contains("cool") || vl.contains("kühl") || vl.contains("overheat")) {
                    appendErrUnique(errSb, "Cooling down");
                } else if (vl.contains("cutter") || vl.contains("messer")) {
                    appendErrUnique(errSb, "Tape cutter jam");
                } else if (vl.contains("jam") || vl.contains("stau") || vl.contains("atasco")) {
                    appendErrUnique(errSb, "Media / cutter jam");
                } else if (vl.contains("feed")) {
                    appendErrUnique(errSb, "Media cannot be fed");
                } else if (vl.contains("wrong") || vl.contains("replace")) {
                    appendErrUnique(errSb, "Wrong media loaded");
                } else if (vl.contains("error") || vl.contains("fehler") || vl.contains("ошибк")) {
                    appendErrUnique(errSb, "Printer error");
                } else if (vl.contains("printing") || vl.contains("receiving") || vl.contains("busy")
                        || vl.contains("processing") || vl.contains("druckt")
                        || vl.contains("imprimiendo") || vl.contains("drukowanie")
                        || vl.contains("печать")) {
                    httpPrinting = true;
                }
            } else if (k.contains("media status")) {
                if (vl.contains("empty") && !vl.contains("not empty")) {
                    mediaEmpty = true;
                    appendErrUnique(errSb, "No media loaded");
                }
            } else if (k.contains("media type")) {
                mediaTypeText = v;
            }
        }
        // Language-independent Brother EWS CSS status class fallback
        if (errSb.length() == 0 && html.contains("moniError")) {
            appendErrUnique(errSb, "Printer error");
        }

        String err = errSb.length() == 0 ? null : errSb.toString();
        int httpState = err != null ? 5 : (httpPrinting ? 4 : 3);
        if (mediaEmpty) {
            return new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "HTTP",
                    httpState, null, -1, null, -1, null, null, -1L, false);
        }
        if (mediaTypeText != null) {
            Matcher dc = PAT_MM_DIMS.matcher(mediaTypeText);
            if (dc.find()) {
                int w = Integer.parseInt(dc.group(1));
                int h = Integer.parseInt(dc.group(2));
                DieCutSpec spec = matchDieCutAnyOrder(w, h);
                return new DetectedMedia(0x0B, true,
                        spec != null ? spec.tapeMm : w,
                        spec != null ? spec.lenMm : h,
                        -1, spec, err, model, "HTTP",
                        httpState, null, -1, null, -1, null, null, -1L, false);
            }
            Matcher rc = PAT_MM_ROLL.matcher(mediaTypeText);
            if (rc.find()) {
                int w = Integer.parseInt(rc.group(1));
                int rollMm = matchRollWidth(w);
                boolean twoColor = rollMm == 62 && containsRedHint(mediaTypeText);
                return new DetectedMedia(0x0A, false, w, 0, rollMm, null, err, model, "HTTP",
                        httpState, null, -1, null, -1, null, null, -1L, twoColor);
            }
        }
        return err != null ? new DetectedMedia(0x00, false, 0, 0, -1, null, err, model, "HTTP",
                httpState, null, -1, null, -1, null, null, -1L, false) : null;
    }

    private static String cleanHtmlText(String s) {
        String noTags = PAT_HTML_TAG.matcher(s).replaceAll("");
        String unescaped = noTags.replace("&#32;", " ").replace("&nbsp;", " ");
        return PAT_WHITESPACE.matcher(unescaped).replaceAll(" ").trim();
    }

    private static void appendErrUnique(StringBuilder sb, String msg) {
        if (sb.indexOf(msg) < 0) appendErr(sb, msg);
    }

    private static boolean containsRedHint(String s) {
        if (s == null || s.isEmpty()) return false;
        String l = s.toLowerCase(Locale.US);
        return l.contains("red") || l.contains("2-color") || l.contains("two-color") || l.contains("dk-22251");
    }

    /** Maps a typed {@code ISSUE_*} code directly to its physical Brother QL LED color and blink cadence. */
    public static IssueInfo issueForCode(int code) {
        switch (code) {
            case ISSUE_PRINTING: return new IssueInfo(ISSUE_PRINTING, LED_GREEN, BLINK_SLOW);
            case ISSUE_SCANNING: return new IssueInfo(ISSUE_SCANNING, LED_BLUE, BLINK_SLOW);
            case ISSUE_COVER_OPEN: return new IssueInfo(ISSUE_COVER_OPEN, LED_ORANGE, BLINK_STEADY);
            case ISSUE_COOLING: return new IssueInfo(ISSUE_COOLING, LED_ORANGE, BLINK_SLOW);
            case ISSUE_OFFLINE: return new IssueInfo(ISSUE_OFFLINE, LED_ORANGE, BLINK_STEADY);
            case ISSUE_SIZE_MISMATCH: return new IssueInfo(ISSUE_SIZE_MISMATCH, LED_RED, BLINK_SLOW);
            case ISSUE_NO_MEDIA: return new IssueInfo(ISSUE_NO_MEDIA, LED_RED, BLINK_SLOW);
            case ISSUE_END_OF_MEDIA: return new IssueInfo(ISSUE_END_OF_MEDIA, LED_RED, BLINK_SLOW);
            case ISSUE_FEED_ERROR: return new IssueInfo(ISSUE_FEED_ERROR, LED_RED, BLINK_SLOW);
            case ISSUE_CUTTER_JAM: return new IssueInfo(ISSUE_CUTTER_JAM, LED_RED, BLINK_SLOW);
            case ISSUE_PAPER_JAM: return new IssueInfo(ISSUE_PAPER_JAM, LED_RED, BLINK_SLOW);
            case ISSUE_COMM_BUFFER: return new IssueInfo(ISSUE_COMM_BUFFER, LED_RED, BLINK_SLOW);
            case ISSUE_SYSTEM_FAULT: return new IssueInfo(ISSUE_SYSTEM_FAULT, LED_RED, BLINK_FAST);
            case ISSUE_PRINTER_ERROR: return new IssueInfo(ISSUE_PRINTER_ERROR, LED_RED, BLINK_SLOW);
            case ISSUE_NONE:
            default: return new IssueInfo(ISSUE_NONE, LED_GREEN, BLINK_STEADY);
        }
    }

    /** Classifies live printer telemetry using typed {@code issueCode} first, with raw string fallback. */
    public static IssueInfo classifyIssue(boolean online, int issueCode, String rawErr,
                                          int printerState, String stateReasons,
                                          boolean mediaMismatch) {
        if (!online) return issueForCode(ISSUE_OFFLINE);
        if (issueCode != ISSUE_NONE && issueCode != ISSUE_PRINTING) {
            return issueForCode(issueCode);
        }
        if (mediaMismatch) return issueForCode(ISSUE_SIZE_MISMATCH);
        if (issueCode == ISSUE_PRINTING) return issueForCode(ISSUE_PRINTING);
        return classifyIssue(true, rawErr, printerState, stateReasons, false);
    }

    /** Classifies live printer telemetry into the matching physical Brother QL LED indicator and issue code. */
    public static IssueInfo classifyIssue(boolean online, String rawErr, int printerState,
                                          String stateReasons, boolean mediaMismatch) {
        String errL = rawErr != null ? rawErr.toLowerCase(Locale.US) : "";
        String rsnL = stateReasons != null ? stateReasons.toLowerCase(Locale.US) : "";

        if (!online || errL.contains("offline") || errL.contains("unreachable")
                || errL.contains("turned off")) {
            return new IssueInfo(ISSUE_OFFLINE, LED_ORANGE, BLINK_STEADY);
        }
        if (errL.contains("cover") || rsnL.contains("cover-open") || rsnL.contains("door-open")) {
            return new IssueInfo(ISSUE_COVER_OPEN, LED_ORANGE, BLINK_STEADY);
        }
        if (errL.contains("cool") || errL.contains("overheat") || errL.contains("too hot")
                || rsnL.contains("cool") || rsnL.contains("over-temp")) {
            return new IssueInfo(ISSUE_COOLING, LED_ORANGE, BLINK_SLOW);
        }
        if (errL.contains("fan error") || errL.contains("high-voltage")) {
            return new IssueInfo(ISSUE_SYSTEM_FAULT, LED_RED, BLINK_FAST);
        }
        if (errL.contains("cutter") || rsnL.contains("cutter")) {
            return new IssueInfo(ISSUE_CUTTER_JAM, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("jam") || rsnL.contains("jam")) {
            return new IssueInfo(ISSUE_PAPER_JAM, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("cannot be fed") || errL.contains("cannot feed") || errL.contains("feed error")) {
            return new IssueInfo(ISSUE_FEED_ERROR, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("end of media")) {
            return new IssueInfo(ISSUE_END_OF_MEDIA, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("no media") || errL.contains("empty")
                || rsnL.contains("media-empty") || rsnL.contains("media-needed")) {
            return new IssueInfo(ISSUE_NO_MEDIA, LED_RED, BLINK_SLOW);
        }
        if (mediaMismatch || errL.contains("wrong media") || errL.contains("replace media")
                || errL.contains("unsupported") || rsnL.contains("wrong-media")) {
            return new IssueInfo(ISSUE_SIZE_MISMATCH, LED_RED, BLINK_SLOW);
        }
        if (errL.contains("buffer") || errL.contains("communication") || errL.contains("transmission")
                || rsnL.contains("spool-area-full")) {
            return new IssueInfo(ISSUE_COMM_BUFFER, LED_RED, BLINK_SLOW);
        }
        if (errL.equals("printer busy") || (errL.isEmpty() && printerState == 4)) {
            return new IssueInfo(ISSUE_PRINTING, LED_GREEN, BLINK_SLOW);
        }
        if (!errL.isEmpty() || printerState == 5 || rsnL.contains("error")) {
            return new IssueInfo(ISSUE_PRINTER_ERROR, LED_RED, BLINK_SLOW);
        }
        return new IssueInfo(ISSUE_NONE, LED_GREEN, BLINK_STEADY);
    }
}
