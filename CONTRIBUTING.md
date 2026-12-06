# Contributing

Contributions are very welcome!

## Bugs & feature requests
Please use the GitHub issue templates.

## Pull requests
1. Fork, branch, commit.
2. Make sure the reference & unit test suite passes:
   ```bash
   bash tools/run_tests.sh
   ```
   It verifies the Brother raster encoder **byte-for-byte** against `brother_ql`,
   tests region-adaptive dithering, status/mDNS parsing, measurement formatting,
   and 100% localization parity & button fit budgets across all 5 languages (`en`, `de`, `es`, `pl`, `ru`).
3. Keep the zero-dependency APK build working:
   ```bash
   BT=/path/to/build-tools AJ=/path/to/android.jar ./build.sh
   ```
   Do not introduce external libraries/Gradle without discussion — keeping the APK tiny and dependency-free is a core goal.
4. Sign-off your commits (`git commit -s`, DCO-style).

## Code layout (`org.qlprint`)
| Path | Content |
|---|---|
| `src/org/qlprint/BrotherRaster.java` | Pure-Java Brother ESC/P raster encoder, 2-color Black/Red encoder, 16×16 adaptive halftone classifier, IPP/HTTP/TCP-9100 status parser, & metric/imperial measurement formatters (JVM-testable, zero Android imports) |
| `src/org/qlprint/Rasterizer.java` | PDF / image / text rendering, auto-crop, 2-up multi-label splitting, best-fit orientation, & camera-photo auto-leveling |
| `src/org/qlprint/QlPrintService.java` | Android `PrintService` (live capabilities, media sizes, job pipeline, service-enabled check) |
| `src/org/qlprint/SharePrintActivity.java` | 1-tap Share / Open / `PROCESS_TEXT` / Quick Text `Print Label` UI |
| `src/org/qlprint/LabelPreviewView.java` | True-aspect physical thermal paper preview canvas with horizontal & vertically-stacked dimension rulers (dark green in light mode, bright red in dark mode) |
| `src/org/qlprint/SettingsActivity.java` | Main settings UI, live telemetry card, Reprint Last panel, printer management, self-test, & test print |
| `src/org/qlprint/AddPrinterActivity.java` | Android Print Service add-printer activity (Wi-Fi auto-scan & manual IP) |
| `src/org/qlprint/PrintOptionsActivity.java` | Per-job advanced print options activity |
| `src/org/qlprint/LanDiscovery.java` | Parallel mDNS + `/24` LAN discovery & DHCP IP self-healing |
| `src/org/qlprint/QlMdns.java` | Pure-Java zero-dependency mDNS packet builder & parser (JVM-testable) |
| `src/org/qlprint/QlNet.java` | Raw TCP-9100, IPP, & HTTP printer transport |
| `src/org/qlprint/PrinterStore.java` | SharedPreferences storage for printers, defaults, & Reprint Last cache |
| `src/org/qlprint/UiHelper.java` | Responsive DayNight UI builders, large-font helpers, & system Metric/Imperial locale detection |
| `src/org/qlprint/CrashLog.java` | On-device diagnostic log ring buffer & share helper |
| `res/values*/strings.xml` | Concise system-locale translations (`en`, `de`, `es`, `pl`, `ru`) verified by `TestTranslationsAndFit` |
| `tools/`, `tests/` | Reference test suite (`brother_ql` byte parity + unit tests) |
