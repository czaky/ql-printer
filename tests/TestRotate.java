import org.qlprint.BrotherRaster;

/** Best-fill orientation unit tests (9 cases). Pure logic, no fixtures required. */
public class TestRotate {
    static int fails = 0;

    static void t(String name, float pw, float ph, float aw, float ah, boolean expect) {
        boolean got = BrotherRaster.shouldRotateToFill(pw, ph, aw, ah);
        System.out.println((got == expect ? "OK   " : "FAIL ") + name);
        if (got != expect) fails++;
    }

    public static void main(String[] a) {
        t("Continuous + Landscape doc",     283, 177, 696, 99999, true);
        t("Continuous + Portrait doc",      177, 283, 696, 99999, false);
        t("DieCut 62x100 + Landscape doc",  283, 177, 696, 1109,  true);
        t("DieCut 62x100 + Portrait doc",   177, 283, 696, 1109,  false);
        t("DieCut 102x51 + Landscape doc",  291, 146, 1164, 526,  false);
        t("DieCut 102x51 + Portrait doc",   146, 291, 1164, 526,  true);
        t("DieCut 52x29 + Landscape doc",   147,  82, 578,  271,  false);
        t("Format 62x29 + Landscape doc",   255, 177, 696,  343,  false);
        t("Continuous + Banner 1000x200",   2835, 567, 696, 99999, true);
        System.out.println(fails == 0 ? "TestRotate: ALL PASSED" : fails + " FAILURES");
        if (fails > 0) System.exit(1);
    }
}
