# QL-Printer

**Zero-cloud Android Print Service & 1-Tap Share-to-Print for Brother QL thermal label printers — automatic neural label extraction, any roll length, live multi-protocol telemetry, and region-adaptive halftoning.**

[![Tests & Build](https://github.com/czaky/ql-printer/actions/workflows/tests.yml/badge.svg)](https://github.com/czaky/ql-printer/actions/workflows/tests.yml)
[![Code Quality](https://github.com/czaky/ql-printer/actions/workflows/code-quality.yml/badge.svg)](https://github.com/czaky/ql-printer/actions/workflows/code-quality.yml)
[![Protocol: brother_ql byte-verified](https://img.shields.io/badge/protocol-brother__ql%20byte--verified-brightgreen)](tools/run_tests.sh)
[![Dependencies: 0](https://img.shields.io/badge/dependencies-0-success)](build.sh)
[![QLNet: Pure-Java INT8](https://img.shields.io/badge/QLNet-Pure--Java%20INT8-blue)](docs/QLNET.md)
[![i18n: 5 languages](https://img.shields.io/badge/i18n-EN%20%7C%20DE%20%7C%20ES%20%7C%20PL%20%7C%20RU-informational)](res/xml/locales_config.xml)
[![Android 5.0+](https://img.shields.io/badge/Android-5.0%2B-3DDC84?logo=android&logoColor=white)](AndroidManifest.xml)
[![GitHub Release](https://img.shields.io/github/v/release/czaky/ql-printer?label=release)](https://github.com/czaky/ql-printer/releases/latest)
[![Get it on Obtainium](https://img.shields.io/badge/Obtainium-add%20to%20app-8A2BE2)](https://apps.obtainium.imranr.dev/redirect.html?r=obtainium://add/https://github.com/czaky/ql-printer)
[![F-Droid: submission prepared](https://img.shields.io/badge/F--Droid-submission%20prepared-lightgrey)](docs/FDROID.md)
[![License: GPL v3](https://img.shields.io/badge/license-GPLv3-blue.svg)](LICENSE)

[Releases](https://github.com/czaky/ql-printer/releases/latest) · [Architecture](docs/ARCHITECTURE.md) · [QLNet Neural Engine](docs/QLNET.md) · [Changelog](releases/RELEASE_NOTES.md) · [Contributing](CONTRIBUTING.md)

---

## Overview

Brother QL printers are *continuous-roll* thermal printers designed to cut labels to any length. **QL-Printer** (`org.qlprint`) unlocks the full hardware natively on Android—with **zero external dependencies**, **zero native `.so` libraries**, and **zero cloud relays** (`~3.0 MB` self-contained APK including the embedded `2.73 MiB` pure-Java `QLN8` neural label detector).

![End-to-End Architecture](docs/architecture.svg)

---

## App Interface & Live Engine Showcase

### Android Share-to-Print & Live Telemetry UI
Real Android screenshots captured on a Pixel 10 Pro showing live multi-protocol telemetry, 4-port health, true-aspect physical paper rulers, Smart Scope chips, and the pinned **Copies + Print** bar (all network IDs, addresses, and barcodes sanitized with synthetic placeholders):

![Android App Screenshots](docs/phone-screenshots.png)

### Real-Time `QLN8` Extraction, Rectification, Adaptive Halftoning & 2-Color Output
Rendered directly by `org.qlprint.QlLabelNet` and `BrotherRaster` on synthetic demo inputs with randomized non-routable barcodes (zero PII):

![Smart Auto Extraction and Halftoning Demo](docs/smart-extraction-demo.png)

---

## Why QL-Printer?

| Capability | Official Brother Print Service Plugin | **QL-Printer (`org.qlprint`)** |
|---|---|---|
| **Continuous roll length** | Rigid preset list (`62 × 29`, `62 × 100`, `62 × 1 m` …) | **Any length**: `29–250 mm` selectable (or auto-fitted to exact content), up to `3 m` opt-in |
| **Untrimmed A4 / Letter shipping PDFs** | Shrunk to tiny unreadable miniatures | **Automatic extraction & 2-up splitting**: isolates carrier labels & RMA slips with `2 mm` margin and auto-rotates to fill the roll |
| **Tilted / curled camera parcel photos** | Prints the entire crooked photo | **On-device `QLN8` + homography / `9×9` mesh dewarp**: extracts, straightens, removes desk backdrop, and levels shadows while leaving natural non-label photos untouched |
| **Phone modal QR / return screenshots** | Prints status bars, dimmed backdrop, and volume sliders | **`0.0°` pixel-exact modal card crop** excluding floating Android volume OSD pills and dimmed scrims |
| **Share-to-Print & Preview** | Separate companion app | **Built-in `Print Label` sheet** for PDFs, photos, screenshots, webpages, URLs, selected text (`PROCESS_TEXT`), and Quick Text with live millimeter/inch rulers |
| **Graphics & Mixed Text + Photo** | All-or-nothing threshold or fuzzy text | **Symmetric 3-way engine**: `Sharp B/W`, `Photo Dither`, and `16×16` `Auto (Text + Photo)` with `7×7` glyph-pinned serpentine Floyd-Steinberg dithering |
| **Live Media & Fault Telemetry** | Manual / limited | **Fused `IPP :631` + `SNMPv1 :161` + `HTTP :80` + `TCP :9100`** sensors: live roll/die-cut detection, 22-state LED & cover/jam/empty alerts, and UUID DHCP self-healing |
| **2-Color Black + Red (`DK-22251`)** | Limited | **Automatic** on QL-800 / QL-810W / QL-820NWB |
| **Units, Languages & Themes** | Fixed / limited | **Metric (`mm`) & Imperial (`in`)** auto-detected from Android locale; **EN, DE, ES, PL, RU**; **Light & Dark (`DayNight`)** with large-font layout |
| **Transparency & Footprint** | ~44 MB, closed source | **~3.0 MB** (incl. `2.73 MiB` neural model), **GPLv3**, 0 third-party JARs, byte-verified against `brother_ql` |

---

## Key Capabilities

- **Two Seamless Print Paths:** Print from any app's standard **Android System Print Dialog** (`QlPrintService`, with optional instant preview popup or `Print Now` notification) *or* tap **Share → Print Label** (`SharePrintActivity`) for PDFs, single/multiple photos, screenshots, live webpages, URLs, selected text, and Quick Text labels.
- **Smart Auto Neural + Geometric Extraction:** Embedded pure-Java [`QLN8`](docs/QLNET.md) fuses with 1D/2D symbology and layout checks to isolate shipping labels, RMA slips, and modal return QR cards—while keeping ordinary camera photos, chats, and plain documents as **Full Photo / Full Page** with 1-tap override chips (`Label`, `QR code`, `Photo`).
- **Zero-Config Discovery & DHCP Self-Healing:** Concurrent mDNS (`:5353`) + `/24` LAN TCP sweep discovers Brother QL printers automatically and heals DHCP IP changes by hardware UUID before printing.
- **1-Tap Reprint Last:** Re-sends the last printed job straight from the home screen using a crash-safe `AtomicFile` cache and pre-flight sensor check.
- **Runaway Protection:** Default `250 mm` per-label cap (extendable up to `3 m` via explicit switch) plus encoder-level failsafes.

---

## Install

1. Get the latest APK from [GitHub Releases](https://github.com/czaky/ql-printer/releases/latest) (SHA-256 checksum attached), **or** track it with [Obtainium](https://github.com/ImranR98/Obtainium) for automatic updates:
   - [**Add QL-Printer to Obtainium**](https://apps.obtainium.imranr.dev/redirect.html?r=obtainium://add/https://github.com/czaky/ql-printer) (one tap, if Obtainium is installed), or in Obtainium choose **Add App** and paste `https://github.com/czaky/ql-printer`.
   - Releases are signed with a fixed key, so updates install over any earlier sideloaded build.
2. Install on your Android device (**Android 5.0+**).
3. Open **QL-Printer** — it automatically scans your Wi-Fi for Brother QL printers (or tap **Auto-Scan** / **+ By IP**) and lets you run a **Test Print**.
4. Tap **Print Settings** (or Android *Settings → Connected devices → Connection preferences → Printing*) and enable **QL-Printer**.
5. Print from any app's **Print** menu or use **Share → Print Label**.

**Requirements:** Brother QL printer reachable over Wi-Fi/LAN (TCP port `9100`), Android 5.0+ (API 21+).

---

## Supported Brother QL Printers

- **Hardware-verified:** Brother **QL-1110NWB** (continuous rolls and die-cut labels).
- **Supported models (18):** QL-500, QL-550, QL-560, QL-570, **QL-580N**, QL-600, QL-650TD, QL-700, **QL-710W**, **QL-720NW**, QL-800, **QL-810W**, **QL-820NWB**, QL-1050, **QL-1060N**, QL-1100, **QL-1110NWB**, **QL-1115NWB** *(bold = built-in Wi-Fi/Ethernet)*.
- **Media:** Continuous rolls `12–62 mm` (`102`/`103 mm` on wide-format models), `16` Brother DK die-cut sizes (including square & round labels), and `DK-22251` 2-color Black/Red rolls on QL-800/810W/820NWB.

---

## Documentation

- **[F-Droid submission notes](docs/FDROID.md)** — unsigned reproducible build mode, fastlane metadata and the fdroiddata recipe.
- **[Software Design & Architecture](docs/ARCHITECTURE.md)** — Strict pure-Java core boundary, module map, dual print pipelines, Smart Scope rectification, `16×16` adaptive halftoning, multi-protocol telemetry fusion, and streaming memory architecture.
- **[QLNet (`QLN8`) Neural Engine & Training Guide](docs/QLNET.md)** — Two-stage architecture, pure-Java ART ARMv8.2 `SDOT` INT8 runtime, binary format, permissibly licensed public datasets, and reproducible PyTorch QAT training instructions.
- **[Contributing](CONTRIBUTING.md)** — Code layout, CI verification gates, and pull-request guidelines.

---

## Building & Testing

```bash
# Protocol byte-parity & unit test suites (JDK 11+ and Python 3 required):
bash tools/run_tests.sh

# Full zero-dependency APK build (JDK 11+, Android build-tools 34.0.0, android-35 android.jar):
BT=/path/to/build-tools AJ=/path/to/android.jar ./build.sh
```

---

## Security Note

Keep `keystore.jks` private: anyone holding the signing key can sign updates accepted by Android for your installed app. It is excluded via `.gitignore`; `build.sh` generates a local keystore if none exists.

---

## Acknowledgements & License

- [`networxnet/Brother-QL-Printservice-for-Android`](https://github.com/networxnet/Brother-QL-Printservice-for-Android) (GPLv3) by **networxnet** — the zero-dependency Android Print Service foundation.
- [`pklaus/brother_ql`](https://github.com/pklaus/brother_ql) (GPLv3) by **Philipp Klaus and contributors** — the Python Brother QL raster protocol implementation against which the encoder is verified byte-for-byte.
- [snake-label](https://snake-label.de) by MaxWinterstein — shipping-label workflow inspiration (not affiliated).

Copyright (c) 2026 czaky.  
Licensed under the [GNU General Public License v3.0](LICENSE).
