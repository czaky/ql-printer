import org.qlprint.BrotherRaster;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies localization completeness, format placeholder parity, and strict button
 * fit budgets across English, German, Polish, and Russian string resources.
 */
public class TestTranslationsAndFit {
    static int fails = 0;

    static void check(String name, boolean cond) {
        System.out.println((cond ? "OK   " : "FAIL ") + name);
        if (!cond) fails++;
    }

    static class LocaleRes {
        final String name;
        final Map<String, String> strings = new LinkedHashMap<>();
        final Map<String, List<String>> arrays = new LinkedHashMap<>();

        LocaleRes(String name) {
            this.name = name;
        }
    }

    static LocaleRes parse(String path, String label) throws Exception {
        LocaleRes res = new LocaleRes(label);
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new File(path));
        NodeList sNodes = doc.getElementsByTagName("string");
        for (int i = 0; i < sNodes.getLength(); i++) {
            Element el = (Element) sNodes.item(i);
            res.strings.put(el.getAttribute("name"), el.getTextContent().trim());
        }
        NodeList aNodes = doc.getElementsByTagName("string-array");
        for (int i = 0; i < aNodes.getLength(); i++) {
            Element el = (Element) aNodes.item(i);
            List<String> items = new ArrayList<>();
            NodeList iNodes = el.getElementsByTagName("item");
            for (int j = 0; j < iNodes.getLength(); j++) {
                items.add(iNodes.item(j).getTextContent().trim());
            }
            res.arrays.put(el.getAttribute("name"), items);
        }
        return res;
    }

    static List<String> placeholders(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("%\\d+\\$[sd]").matcher(s);
        while (m.find()) out.add(m.group());
        java.util.Collections.sort(out);
        return out;
    }

    public static void main(String[] args) throws Exception {
        LocaleRes en = parse("res/values/strings.xml", "en");
        LocaleRes de = parse("res/values-de/strings.xml", "de");
        LocaleRes es = parse("res/values-es/strings.xml", "es");
        LocaleRes pl = parse("res/values-pl/strings.xml", "pl");
        LocaleRes ru = parse("res/values-ru/strings.xml", "ru");
        LocaleRes[] all = {en, de, es, pl, ru};

        check("English base strings loaded (" + en.strings.size() + " strings, "
                + en.arrays.size() + " arrays)", en.strings.size() >= 120 && en.arrays.size() == 8);

        for (LocaleRes loc : new LocaleRes[]{de, es, pl, ru}) {
            int missing = 0, extra = 0, empty = 0, badFmt = 0;
            for (Map.Entry<String, String> e : en.strings.entrySet()) {
                String v = loc.strings.get(e.getKey());
                if (v == null) {
                    System.out.println("  MISSING [" + loc.name + "] " + e.getKey());
                    missing++;
                } else if (v.isEmpty()) {
                    System.out.println("  EMPTY [" + loc.name + "] " + e.getKey());
                    empty++;
                } else if (!placeholders(e.getValue()).equals(placeholders(v))) {
                    System.out.println("  FMT MISMATCH [" + loc.name + "] " + e.getKey()
                            + ": en=" + placeholders(e.getValue()) + " vs " + placeholders(v));
                    badFmt++;
                }
            }
            for (String k : loc.strings.keySet()) {
                if (!en.strings.containsKey(k)) extra++;
            }
            check("Locale [" + loc.name + "] 100% string parity & placeholder match (missing="
                    + missing + ", extra=" + extra + ", empty=" + empty + ", badFmt=" + badFmt + ")",
                    missing == 0 && extra == 0 && empty == 0 && badFmt == 0);

            boolean arraysOk = true;
            for (Map.Entry<String, List<String>> e : en.arrays.entrySet()) {
                List<String> other = loc.arrays.get(e.getKey());
                if (other == null || other.size() != e.getValue().size()) {
                    System.out.println("  ARRAY MISMATCH [" + loc.name + "] " + e.getKey());
                    arraysOk = false;
                }
            }
            check("Locale [" + loc.name + "] 100% string-array parity", arraysOk);
        }

        // Strict button & spinner fit budgets across ALL 4 languages
        String[] threeUp = {"btn_refresh", "btn_test_print", "btn_web_ui",
                "btn_view_log", "btn_share_log", "btn_clear_log"};
        String[] twoUp = {"btn_auto_discover", "btn_add_ip", "btn_mode_web", "btn_mode_text"};
        String[] inlineChips = {"btn_configure", "btn_paste"};
        String[] optionArrays = {"halftone_modes", "cut_modes", "orientation_modes", "fit_modes", "crop_modes", "print_scope_modes"};

        for (LocaleRes loc : all) {
            boolean ok3 = true, ok2 = true, okInline = true, okOpts = true;
            for (String k : threeUp) {
                String v = loc.strings.get(k);
                int len = v.codePointCount(0, v.length());
                if (len > 10) {
                    System.out.println("  3-UP TOO LONG [" + loc.name + "] " + k + "='" + v + "' (" + len + ")");
                    ok3 = false;
                }
            }
            for (String k : twoUp) {
                String v = loc.strings.get(k);
                int len = v.codePointCount(0, v.length());
                if (len > 13) {
                    System.out.println("  2-UP TOO LONG [" + loc.name + "] " + k + "='" + v + "' (" + len + ")");
                    ok2 = false;
                }
            }
            for (String k : inlineChips) {
                String v = loc.strings.get(k);
                int len = v.codePointCount(0, v.length());
                if (len > 10) {
                    System.out.println("  INLINE TOO LONG [" + loc.name + "] " + k + "='" + v + "' (" + len + ")");
                    okInline = false;
                }
            }
            for (String arr : optionArrays) {
                int maxLen = "fit_modes".equals(arr) ? 15 : 26;
                for (String item : loc.arrays.get(arr)) {
                    int len = item.codePointCount(0, item.length());
                    if (len > maxLen) {
                        System.out.println("  OPTION TOO LONG [" + loc.name + "] " + arr + "='" + item + "' (" + len + ")");
                        okOpts = false;
                    }
                }
            }
            String rp = loc.strings.get("btn_reprint_last");
            int rpLen = rp.codePointCount(0, rp.length());
            String[] pills = {"pill_checking", "pill_scanning", "pill_not_found", "pill_offline",
                    "pill_attention", "pill_printing", "pill_ready", "pill_cover", "pill_cooling",
                    "pill_size", "pill_no_roll", "pill_empty", "pill_feed", "pill_cutter",
                    "pill_jam", "pill_comm", "pill_error", "pill_system"};
            boolean okPills = true;
            for (String pk : pills) {
                String pv = loc.strings.get(pk);
                int plen = pv != null ? pv.codePointCount(0, pv.length()) : 99;
                if (plen > 10 || (pv != null && (pv.contains("\u25CF") || pv.contains("\u25B2") || pv.contains("\u2716")))) {
                    System.out.println("  PILL BAD [" + loc.name + "] " + pk + "='" + pv + "' (" + plen + ")");
                    okPills = false;
                }
            }
            check("Locale [" + loc.name + "] concise fit budgets (3-up<=10, 2-up<=13, inline<=10, pills<=10, reprint="
                    + rpLen + "<=16, opts<=26)",
                    ok3 && ok2 && okInline && okOpts && okPills && rpLen <= 16);
        }

        // Measurement & physical paper dimension helper tests
        int[] d29x90 = BrotherRaster.dieCutDimsMm(BrotherRaster.lookupDieCut("29x90"));
        check("dieCutDimsMm(29x90) == 29x90", d29x90[0] == 29 && d29x90[1] == 90);
        int[] d102x152 = BrotherRaster.dieCutDimsMm(BrotherRaster.lookupDieCut("102x152"));
        check("dieCutDimsMm(102x152) == 102x152", d102x152[0] == 102 && d102x152[1] == 152);
        int[] dRound24 = BrotherRaster.dieCutDimsMm(BrotherRaster.lookupDieCut("24x24"));
        check("dieCutDimsMm(24x24) == 24x24", dRound24[0] == 24 && dRound24[1] == 24);

        float contLen = BrotherRaster.continuousPaperLengthMm(1181);
        check("continuousPaperLengthMm(1181) ~= 105.9 mm (" + contLen + ")", Math.abs(contLen - 105.92f) < 0.2f);

        check("formatMeasure metric: 62 -> '62 mm'", "62 mm".equals(BrotherRaster.formatMeasure(62, false, true)));
        check("formatMeasure imperial dual: 62 -> '2.4\" (62 mm)'", "2.4\" (62 mm)".equals(BrotherRaster.formatMeasure(62, true, true)));
        check("formatMeasure imperial short: 62 -> '2.4\"'", "2.4\"".equals(BrotherRaster.formatMeasure(62, true, false)));
        check("formatAreaMeasure metric: 102x152 -> '102×152 mm'", "102\u00d7152 mm".equals(BrotherRaster.formatAreaMeasure(102, 152, false, true)));
        check("formatAreaMeasure imperial dual: 102x152 -> '4\"×6\" (102×152 mm)'",
                "4\"\u00d76\" (102\u00d7152 mm)".equals(BrotherRaster.formatAreaMeasure(102, 152, true, true)));
        check("formatAxisLabel horiz with unit: 62 -> '62mm' / '2.4\"', 102 -> '4\"'",
                "62mm".equals(BrotherRaster.formatAxisLabel(62, false, true))
                        && "2.4\"".equals(BrotherRaster.formatAxisLabel(62, true, true))
                        && "4\"".equals(BrotherRaster.formatAxisLabel(102, true, true)));
        check("formatAxisLabel vert without unit: 105.9 -> '106' / '4.2', 76.2 -> '3'",
                "106".equals(BrotherRaster.formatAxisLabel(105.9, false, false))
                        && "4.2".equals(BrotherRaster.formatAxisLabel(105.9, true, false))
                        && "3".equals(BrotherRaster.formatAxisLabel(76.2, true, false)));
        check("formatMeasure whole inch: 76.2 -> '3\"'", "3\"".equals(BrotherRaster.formatMeasure(76.2, true, false)));
        check("formatInches Brother DK rounding (12->0.47, 25.3->1, 29->1.1, 38->1.5, 50->2, 54->2.1, 62->2.4, 76.2->3, 102->4, 103->4.1)",
                "0.47".equals(BrotherRaster.formatInches(12))
                        && "1".equals(BrotherRaster.formatInches(25.3))
                        && "1.1".equals(BrotherRaster.formatInches(29))
                        && "1.5".equals(BrotherRaster.formatInches(38))
                        && "2".equals(BrotherRaster.formatInches(50))
                        && "2.1".equals(BrotherRaster.formatInches(54))
                        && "2.4".equals(BrotherRaster.formatInches(62))
                        && "3".equals(BrotherRaster.formatInches(76.2))
                        && "4".equals(BrotherRaster.formatInches(102))
                        && "4.1".equals(BrotherRaster.formatInches(103)));

        // Fixed-size media fit/fill scale calculations (e.g. 900x1200 image onto 696x1109 die-cut)
        float[] scFit = BrotherRaster.computeFixedFitScales(900f, 1200f, 696, 1109, BrotherRaster.FIT_BOTH);
        float[] scW = BrotherRaster.computeFixedFitScales(900f, 1200f, 696, 1109, BrotherRaster.FIT_WIDTH);
        float[] scH = BrotherRaster.computeFixedFitScales(900f, 1200f, 696, 1109, BrotherRaster.FIT_HEIGHT);
        float[] scS = BrotherRaster.computeFixedFitScales(900f, 1200f, 696, 1109, BrotherRaster.FIT_STRETCH);
        float expW = 696f / 900f;
        float expH = 1109f / 1200f;
        check("computeFixedFitScales FIT_BOTH == min(sx,sy)", Math.abs(scFit[0] - expW) < 1e-4f && Math.abs(scFit[1] - expW) < 1e-4f);
        check("computeFixedFitScales FIT_WIDTH == {sx,sx}", Math.abs(scW[0] - expW) < 1e-4f && Math.abs(scW[1] - expW) < 1e-4f);
        check("computeFixedFitScales FIT_HEIGHT == {sy,sy}", Math.abs(scH[0] - expH) < 1e-4f && Math.abs(scH[1] - expH) < 1e-4f);
        check("computeFixedFitScales FIT_STRETCH == {sx,sy}", Math.abs(scS[0] - expW) < 1e-4f && Math.abs(scS[1] - expH) < 1e-4f);

        System.out.println(fails == 0 ? "TestTranslationsAndFit: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
