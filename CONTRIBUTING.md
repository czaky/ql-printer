# Contributing

Contributions are very welcome! See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the software architecture and [docs/QLNET.md](docs/QLNET.md) for the on-device neural detector and training workflow.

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
3. Keep the zero-dependency APK build working and pure-Java core free of `android.*` / `java.awt.*` imports:
   ```bash
   BT=/path/to/build-tools AJ=/path/to/android.jar ./build.sh
   ```
   Do not introduce external libraries, native `.so` files, or Gradle without discussion — keeping the APK self-contained and dependency-free is a core goal.
4. Sign-off your commits (`git commit -s`, DCO-style).

## Code layout (`org.qlprint`)
| Path | Content |
|---|---|
| `src/org/qlprint/BrotherRaster.java` | Pure-Java Brother ESC/P & 2-color Black/Red raster encoder, `16×16` adaptive halftone classifier, `7×7` ring-buffer glyph pinning, Sauvola shadow recovery, `3×3` homography & `9×9` scanline mesh dewarper, IPP/SNMP/HTTP/TCP status parsers & 22-LED fusion, and metric/imperial formatters (zero Android/AWT imports) |
| `src/org/qlprint/QlLabelNet.java` | Pure-Java flat-NHWC `QLN8` two-stage neural label & restoration engine with native `byte[]` ART ARMv8.2 `SDOT` INT8 execution (zero Android/AWT imports) |
| `src/org/qlprint/QlMdns.java` | Pure-Java zero-dependency RFC 6762/6763 mDNS query builder & parser (zero Android/AWT imports) |
| `src/org/qlprint/Rasterizer.java` | PDF / image / `StaticLayout` text rendering, Smart Auto scope inspection, camera sticker rectification, 2-up multi-label splitting, best-fit orientation, & WYSIWYG preview unpacking |
| `src/org/qlprint/QlPrintService.java` | Android `PrintService` (live capabilities, media sizes, 3-tier preview handoff, job pipeline, & service-enabled check) |
| `src/org/qlprint/PrintActionReceiver.java` | Non-exported `BroadcastReceiver` handling `Print Now` and `Dismiss` actions on pending preview notifications |
| `src/org/qlprint/SharePrintActivity.java` | 1-tap Share / Open / `PROCESS_TEXT` / Quick Text `Print Label` UI with EXIF-aware bounded image decoding & offscreen `WebView` capture |
| `src/org/qlprint/LabelPreviewView.java` | True-aspect physical thermal paper preview canvas with horizontal & vertically-stacked dimension rulers (dark green in light mode, bright red in dark mode) |
| `src/org/qlprint/SettingsActivity.java` | Main settings UI, live telemetry card, Reprint Last panel, printer management, & test print |
| `src/org/qlprint/AddPrinterActivity.java` | Android Print Service add-printer activity (Wi-Fi auto-scan & manual IP) |
| `src/org/qlprint/PrintOptionsActivity.java` | Per-job advanced print options activity |
| `src/org/qlprint/LanDiscovery.java` | Parallel mDNS + `/24` LAN discovery & UUID-matched DHCP IP self-healing |
| `src/org/qlprint/QlNet.java` | Raw TCP-9100, IPP, SNMPv1, & HTTP printer transport |
| `src/org/qlprint/PrinterStore.java` | `SharedPreferences` printer registry & `AtomicFile` Reprint Last cache |
| `src/org/qlprint/UiHelper.java` | Responsive `DayNight` UI builders, large-font helpers, & ICU Metric/Imperial locale detection |
| `src/org/qlprint/CrashLog.java` | Thread-safe UTF-8 diagnostic log with 256 KB rotation |
| `res/values*/strings.xml` | Concise system-locale translations (`en`, `de`, `es`, `pl`, `ru`) verified by `TestTranslationsAndFit` |
| `docs/` | Architecture guide ([ARCHITECTURE.md](docs/ARCHITECTURE.md)), neural engine & training guide ([QLNET.md](docs/QLNET.md)), and SVG/PNG illustrations |
| `tools/`, `tests/` | Reference test suite (`brother_ql` byte parity + unit tests) and PyTorch QAT training pipeline |
