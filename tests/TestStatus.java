import org.qlprint.BrotherRaster;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Unit tests for Brother QL 32-byte TCP, IPP, and HTTP status parsing and media matching. */
public class TestStatus {
    static int fails = 0;

    static void check(String name, boolean cond) {
        System.out.println((cond ? "OK   " : "FAIL ") + name);
        if (!cond) fails++;
    }

    static byte[] makeStatus(int mediaType, int widthMm, int lengthMm, int err1, int err2) {
        byte[] st = new byte[32];
        st[0] = (byte) 0x80;
        st[1] = 0x20;
        st[2] = 0x42; // 'B'
        st[8] = (byte) err1;
        st[9] = (byte) err2;
        st[10] = (byte) widthMm;
        st[11] = (byte) mediaType;
        st[17] = (byte) lengthMm;
        return st;
    }

    static void putBe16(ByteArrayOutputStream o, int v) {
        o.write((v >> 8) & 0xff);
        o.write(v & 0xff);
    }

    static void putBe32(ByteArrayOutputStream o, int v) {
        o.write((v >> 24) & 0xff);
        o.write((v >> 16) & 0xff);
        o.write((v >> 8) & 0xff);
        o.write(v & 0xff);
    }

    static void putAttrStr(ByteArrayOutputStream o, int tag, String name, String val) {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        byte[] vb = val.getBytes(StandardCharsets.UTF_8);
        o.write(tag);
        putBe16(o, nb.length);
        o.write(nb, 0, nb.length);
        putBe16(o, vb.length);
        o.write(vb, 0, vb.length);
    }

    static void putAttrInt(ByteArrayOutputStream o, int tag, String name, int val) {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        o.write(tag);
        putBe16(o, nb.length);
        o.write(nb, 0, nb.length);
        putBe16(o, 4);
        putBe32(o, val);
    }

    static void putAttrRange(ByteArrayOutputStream o, String name, int minVal, int maxVal) {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        o.write(0x33); // rangeOfInteger
        putBe16(o, nb.length);
        o.write(nb, 0, nb.length);
        putBe16(o, 8);
        putBe32(o, minVal);
        putBe32(o, maxVal);
    }

    static byte[] buildIppResp(String model, String mediaReady, String colMediaType,
                               int xDim, int yDim, boolean yRange, String[] reasons) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x01); o.write(0x01); // IPP 1.1
        putBe16(o, 0x0000);           // successful-ok
        putBe32(o, 1);                // request-id
        o.write(0x01);                // operation-attributes-tag
        putAttrStr(o, 0x47, "attributes-charset", "utf-8");
        putAttrStr(o, 0x48, "attributes-natural-language", "en");
        o.write(0x04);                // printer-attributes-tag
        if (model != null) putAttrStr(o, 0x41, "printer-make-and-model", model);
        if (mediaReady != null) putAttrStr(o, 0x44, "media-ready", mediaReady);
        if (colMediaType != null || xDim > 0 || yDim > 0) {
            putAttrStr(o, 0x34, "media-col-ready", "");
            if (colMediaType != null) {
                putAttrStr(o, 0x4a, "", "media-type");
                putAttrStr(o, 0x44, "", colMediaType);
            }
            if (xDim > 0 || yDim > 0) {
                putAttrStr(o, 0x4a, "", "media-size");
                putAttrStr(o, 0x34, "", "");
                if (xDim > 0) {
                    putAttrStr(o, 0x4a, "", "x-dimension");
                    putAttrInt(o, 0x21, "", xDim);
                }
                if (yRange) {
                    putAttrStr(o, 0x4a, "", "y-dimension");
                    putAttrRange(o, "", 1270, 100000);
                } else if (yDim > 0) {
                    putAttrStr(o, 0x4a, "", "y-dimension");
                    putAttrInt(o, 0x21, "", yDim);
                }
                putAttrStr(o, 0x37, "", "");
            }
            putAttrStr(o, 0x37, "", "");
        }
        if (reasons != null) {
            for (int i = 0; i < reasons.length; i++) {
                putAttrStr(o, 0x44, i == 0 ? "printer-state-reasons" : "", reasons[i]);
            }
        }
        o.write(0x03); // end-of-attributes-tag
        return o.toByteArray();
    }

    public static void main(String[] args) {
        // 1. Header validation (including regression check against 0x00 header)
        check("isValidStatus rejects null", !BrotherRaster.isValidStatus(null));
        check("isValidStatus rejects short", !BrotherRaster.isValidStatus(new byte[31]));
        byte[] oldBug = new byte[32]; // starts with 0x00
        check("isValidStatus rejects 0x00 header", !BrotherRaster.isValidStatus(oldBug));
        check("parseStatus rejects 0x00 header", BrotherRaster.parseStatus(oldBug) == null);
        check("isValidStatus accepts 0x80 0x20 0x42",
                BrotherRaster.isValidStatus(makeStatus(0x0A, 62, 0, 0, 0)));

        // 2. Continuous roll parsing & 104 mm -> 103 mm mapping
        int[] rolls = {12, 29, 38, 50, 54, 62, 102, 104};
        for (int w : rolls) {
            BrotherRaster.DetectedMedia d = BrotherRaster.parseStatus(makeStatus(0x0A, w, 0, 0, 0));
            int expectRoll = (w == 104) ? 103 : w;
            check("Roll " + w + "mm -> " + expectRoll,
                    d != null && d.isUsable() && !d.dieCut && d.rollMm == expectRoll);
        }
        int[] p104 = BrotherRaster.rollParams(104);
        check("rollParams(104) -> {104, 1200, 12}",
                p104[0] == 104 && p104[1] == 1200 && p104[2] == 12);

        // 3. Die-cut exact matches
        int[][] dcExact = {
                {62, 100}, {29, 90}, {102, 51}, {102, 153},
                {104, 164}, {60, 87}, {24, 24}, {58, 58}
        };
        String[] dcExpectIds = {
                "62x100", "29x90", "102x51", "102x152",
                "103x164", "60x86", "24x24", "58x58"
        };
        for (int i = 0; i < dcExact.length; i++) {
            BrotherRaster.DetectedMedia d = BrotherRaster.parseStatus(
                    makeStatus(0x0B, dcExact[i][0], dcExact[i][1], 0, 0));
            check("Die-cut exact " + dcExact[i][0] + "x" + dcExact[i][1] + " -> " + dcExpectIds[i],
                    d != null && d.isUsable() && d.dieCut
                            && d.dieCutSpec != null && dcExpectIds[i].equals(d.dieCutSpec.id));
        }

        // 4. Die-cut +/- 1 mm tolerance and unsupported size
        BrotherRaster.DetectedMedia tol1 = BrotherRaster.parseStatus(makeStatus(0x0B, 102, 152, 0, 0));
        check("Die-cut tol 102x152 -> 102x152",
                tol1 != null && tol1.isUsable() && "102x152".equals(tol1.dieCutSpec.id));
        BrotherRaster.DetectedMedia tol2 = BrotherRaster.parseStatus(makeStatus(0x0B, 39, 90, 0, 0));
        check("Die-cut tol 39x90 -> 38x90",
                tol2 != null && tol2.isUsable() && "38x90".equals(tol2.dieCutSpec.id));
        BrotherRaster.DetectedMedia unk = BrotherRaster.parseStatus(makeStatus(0x0B, 40, 80, 0, 0));
        check("Die-cut unknown 40x80 -> null spec & !isUsable",
                unk != null && unk.dieCut && unk.dieCutSpec == null && !unk.isUsable());

        // 5. No media loaded
        BrotherRaster.DetectedMedia none = BrotherRaster.parseStatus(makeStatus(0x00, 0, 0, 0, 0));
        check("No media (0x00) -> !isUsable",
                none != null && none.mediaType == 0x00 && !none.isUsable());

        // 6. Error bits in byte 8 and byte 9
        BrotherRaster.DetectedMedia e1_01 = BrotherRaster.parseStatus(makeStatus(0x00, 0, 0, 0x01, 0));
        check("Err1 0x01 (No media)",
                e1_01 != null && e1_01.error != null && e1_01.error.contains("No media"));
        BrotherRaster.DetectedMedia e1_02 = BrotherRaster.parseStatus(makeStatus(0x0B, 62, 100, 0x02, 0));
        check("Err1 0x02 (End of media)",
                e1_02 != null && e1_02.error != null && e1_02.error.contains("End of media"));
        BrotherRaster.DetectedMedia e1_04 = BrotherRaster.parseStatus(makeStatus(0x0A, 62, 0, 0x04, 0));
        check("Err1 0x04 (Cutter jam)",
                e1_04 != null && e1_04.error != null && e1_04.error.contains("cutter jam"));
        BrotherRaster.DetectedMedia e2_01 = BrotherRaster.parseStatus(makeStatus(0x0A, 62, 0, 0, 0x01));
        check("Err2 0x01 (Wrong media)",
                e2_01 != null && e2_01.error != null && e2_01.error.contains("Wrong media"));
        BrotherRaster.DetectedMedia e2_10 = BrotherRaster.parseStatus(makeStatus(0x0A, 62, 0, 0, 0x10));
        check("Err2 0x10 (Cover open)",
                e2_10 != null && e2_10.error != null && e2_10.error.contains("Cover open"));
        BrotherRaster.DetectedMedia e2_40 = BrotherRaster.parseStatus(makeStatus(0x0A, 62, 0, 0, 0x40));
        check("Err2 0x40 (Cannot feed)",
                e2_40 != null && e2_40.error != null && e2_40.error.contains("cannot be fed"));

        // 7. statusRequestPacket structure per model
        byte[] p500 = BrotherRaster.statusRequestPacket("QL-500");
        check("QL-500 statusRequestPacket length (205)", p500.length == 205);
        check("QL-500 ends with ESC @ ESC i S",
                p500[200] == 0x1b && p500[201] == '@'
                        && p500[202] == 0x1b && p500[203] == 'i' && p500[204] == 'S');

        byte[] p820 = BrotherRaster.statusRequestPacket("QL-820NWB");
        check("QL-820NWB statusRequestPacket length (413)", p820.length == 413);
        check("QL-820NWB starts with ESC i a 1",
                p820[0] == 0x1b && p820[1] == 'i' && p820[2] == 'a' && p820[3] == 0x01);
        check("QL-820NWB ends with ESC @ ESC i a 1 ESC i S",
                p820[404] == 0x1b && p820[405] == '@'
                        && p820[406] == 0x1b && p820[407] == 'i' && p820[408] == 'a' && p820[409] == 0x01
                        && p820[410] == 0x1b && p820[411] == 'i' && p820[412] == 'S');

        byte[] p1110 = BrotherRaster.statusRequestPacket("QL-1110NWB");
        check("QL-1110NWB statusRequestPacket length (213)", p1110.length == 213);
        check("QL-1110NWB ends with ESC i S",
                p1110[210] == 0x1b && p1110[211] == 'i' && p1110[212] == 'S');

        // 8. matchModel & matchDieCutAnyOrder
        check("matchModel QL-1110NWB", "QL-1110NWB".equals(BrotherRaster.matchModel("Brother QL-1110NWB")));
        check("matchModel QL-1100", "QL-1100".equals(BrotherRaster.matchModel("QL-1100")));
        check("matchModel lowercase ql-820nwb", "QL-820NWB".equals(BrotherRaster.matchModel("brother ql-820nwb")));
        check("matchModel unknown -> null", BrotherRaster.matchModel("Unknown Printer") == null);

        check("matchDieCutAnyOrder 51x102 -> 102x51",
                "102x51".equals(BrotherRaster.matchDieCutAnyOrder(51, 102).id));
        check("matchDieCutAnyOrder 29x62 -> 62x29",
                "62x29".equals(BrotherRaster.matchDieCutAnyOrder(29, 62).id));
        check("matchDieCutAnyOrder 29x52 -> 52x29",
                "52x29".equals(BrotherRaster.matchDieCutAnyOrder(29, 52).id));
        check("matchDieCutAnyOrder 103x164 -> 103x164",
                "103x164".equals(BrotherRaster.matchDieCutAnyOrder(103, 164).id));

        // 9. parseIppStatus
        byte[] ippReq = BrotherRaster.ippStatusRequest("ipp://192.168.1.198:631/ipp/print");
        check("ippStatusRequest starts with IPP 1.1 0x000B",
                ippReq.length > 20 && ippReq[0] == 0x01 && ippReq[1] == 0x01
                        && ippReq[2] == 0x00 && ippReq[3] == 0x0B);

        BrotherRaster.DetectedMedia ipp103 = BrotherRaster.parseIppStatus(buildIppResp(
                "Brother QL-1110NWB", "om_brother-label-103x164mm_103x164mm",
                "labels", 10300, 16400, false, new String[]{"none"}));
        check("IPP 103x164 die-cut + QL-1110NWB",
                ipp103 != null && ipp103.isUsable() && ipp103.dieCut
                        && "103x164".equals(ipp103.dieCutSpec.id)
                        && "QL-1110NWB".equals(ipp103.model)
                        && "IPP".equals(ipp103.source));

        BrotherRaster.DetectedMedia ipp51 = BrotherRaster.parseIppStatus(buildIppResp(
                "Brother QL-1110NWB", "om_brother-label-51x102mm_51x102mm",
                "labels", 5100, 10200, false, new String[]{"none"}));
        check("IPP swapped 51x102 -> 102x51",
                ipp51 != null && ipp51.isUsable() && ipp51.dieCut
                        && "102x51".equals(ipp51.dieCutSpec.id));

        BrotherRaster.DetectedMedia ippRoll = BrotherRaster.parseIppStatus(buildIppResp(
                "Brother QL-820NWB", "roll_current_62x100mm",
                "roll", 6200, 0, true, new String[]{"none"}));
        check("IPP continuous 62mm roll + QL-820NWB",
                ippRoll != null && ippRoll.isUsable() && !ippRoll.dieCut
                        && ippRoll.rollMm == 62
                        && "QL-820NWB".equals(ippRoll.model));

        BrotherRaster.DetectedMedia ippEmpty = BrotherRaster.parseIppStatus(buildIppResp(
                "Brother QL-1110NWB", null, null, 0, 0, false,
                new String[]{"media-empty-error"}));
        check("IPP media-empty-error -> !isUsable",
                ippEmpty != null && !ippEmpty.isUsable() && ippEmpty.mediaType == 0x00
                        && ippEmpty.error != null && ippEmpty.error.contains("No media"));

        BrotherRaster.DetectedMedia ippCover = BrotherRaster.parseIppStatus(buildIppResp(
                "Brother QL-1110NWB", "om_brother-label-103x164mm_103x164mm",
                "labels", 10300, 16400, false, new String[]{"cover-open-error"}));
        check("IPP cover-open-error -> !isUsable",
                ippCover != null && !ippCover.isUsable()
                        && ippCover.error != null && ippCover.error.contains("Cover open"));

        // 10. parseHttpStatus
        String html103 = "<html><head><title>Brother QL-1110NWB</title></head><body>"
                + "<dl class=\"items\"><dt>Device Status</dt><dd>READY</dd>"
                + "<dt>Media&#32;Status</dt><dd>Not&#32;Empty</dd>"
                + "<dt>Media&#32;Type</dt><dd>103mm x 164mm / 4.07&quot; x 6.4&quot;</dd>"
                + "</dl></body></html>";
        BrotherRaster.DetectedMedia http103 = BrotherRaster.parseHttpStatus(html103);
        check("HTTP 103x164 + QL-1110NWB",
                http103 != null && http103.isUsable() && http103.dieCut
                        && "103x164".equals(http103.dieCutSpec.id)
                        && "QL-1110NWB".equals(http103.model)
                        && "HTTP".equals(http103.source));

        String htmlRoll = "<html><head><title>Brother QL-820NWB</title></head><body>"
                + "<dl><dt>Device Status</dt><dd>READY</dd>"
                + "<dt>Media Status</dt><dd>Not Empty</dd>"
                + "<dt>Media Type</dt><dd>62mm / 2.4&quot;</dd></dl></body></html>";
        BrotherRaster.DetectedMedia httpRoll = BrotherRaster.parseHttpStatus(htmlRoll);
        check("HTTP continuous 62mm + QL-820NWB",
                httpRoll != null && httpRoll.isUsable() && !httpRoll.dieCut
                        && httpRoll.rollMm == 62
                        && "QL-820NWB".equals(httpRoll.model));

        String htmlEmpty = "<html><head><title>Brother QL-1110NWB</title></head><body>"
                + "<dl><dt>Device Status</dt><dd>READY</dd>"
                + "<dt>Media Status</dt><dd>Empty</dd></dl></body></html>";
        BrotherRaster.DetectedMedia httpEmpty = BrotherRaster.parseHttpStatus(htmlEmpty);
        check("HTTP Empty -> !isUsable",
                httpEmpty != null && !httpEmpty.isUsable() && httpEmpty.mediaType == 0x00
                        && httpEmpty.error != null && httpEmpty.error.contains("No media"));

        // 11. IPP 0x05 unsupported-attributes group must be ignored & telemetry parsed
        ByteArrayOutputStream ippTel = new ByteArrayOutputStream();
        ippTel.write(0x01); ippTel.write(0x01);
        putBe16(ippTel, 0x0000);
        putBe32(ippTel, 1);
        ippTel.write(0x01); // operation-attributes-tag
        putAttrStr(ippTel, 0x47, "attributes-charset", "utf-8");
        ippTel.write(0x05); // unsupported-attributes-tag (MUST BE IGNORED!)
        putAttrStr(ippTel, 0x44, "printer-state-reasons", "cover-open-error");
        ippTel.write(0x04); // printer-attributes-tag
        putAttrStr(ippTel, 0x41, "printer-make-and-model", "Brother QL-1110NWB");
        putAttrInt(ippTel, 0x23, "printer-state", 3);
        putAttrStr(ippTel, 0x44, "printer-state-reasons", "none");
        putAttrInt(ippTel, 0x21, "queued-job-count", 0);
        putAttrInt(ippTel, 0x21, "printer-up-time", 196303);
        putAttrStr(ippTel, 0x41, "printer-firmware-string-version", "2.20");
        putAttrStr(ippTel, 0x44, "media-ready", "om_brother-label-103x164mm_103x164mm");
        ippTel.write(0x03);
        BrotherRaster.DetectedMedia dt = BrotherRaster.parseIppStatus(ippTel.toByteArray());
        check("IPP 0x05 unsupported group ignored & telemetry parsed",
                dt != null && dt.isUsable() && dt.printerState == 3
                        && dt.queuedJobs == 0 && dt.upTimeSec == 196303
                        && "2.20".equals(dt.firmware) && "READY (Idle)".equals(dt.stateLabel()));

        System.out.println(fails == 0 ? "TestStatus: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
